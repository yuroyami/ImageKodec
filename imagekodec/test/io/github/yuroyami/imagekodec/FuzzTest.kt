package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import io.github.yuroyami.imagekodec.codec.JpegRepack
import io.github.yuroyami.imagekodec.codec.JpxDecoder
import io.github.yuroyami.imagekodec.codec.avif.Av1BitReader
import io.github.yuroyami.imagekodec.codec.avif.Av1Decoder
import io.github.yuroyami.imagekodec.codec.avif.Av1FrameHeader
import io.github.yuroyami.imagekodec.codec.avif.Av1RefSlots
import io.github.yuroyami.imagekodec.codec.avif.Av1SequenceHeader
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.fourcc
import io.github.yuroyami.imagekodec.codec.avif.fourccName
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every decoder here parses bytes it did not write, so the contract that matters
 * most is the one about *failure*: malformed input must surface as an
 * [ImageDecodeException] naming the problem, never as an index-out-of-bounds, a
 * negative-array-size, an arithmetic fault, or a hang.
 *
 * This harness takes a valid file of each format and corrupts it thousands of
 * ways: single-bit flips, whole-byte replacements, truncation at every scale,
 * length-field tampering, and splices of one format into another. The generator
 * is a seeded PRNG with no platform dependency, so a failure here reproduces
 * byte-for-byte on every target and in CI, which is what makes it a regression
 * test rather than a lottery.
 *
 * A decode that *succeeds* on corrupt input is fine: plenty of mutations land in
 * pixel data and simply produce a different picture. What fails is the escape of a
 * wrong exception type, a decode past its deadline and, on the JVM, one that
 * allocates or computes far more than its picture needs.
 */
class FuzzTest {

    private companion object {
        /**
         * Far past what any mutant needs, so only a loop reaches it. The slowest mutant, an AVIF with a
         * large picture, takes 36 s in a debug binary on a CI runner. On the JVM [withinCost] holds each
         * decode to far less.
         */
        const val DEADLINE_MILLIS = 120_000L
    }

    /** xorshift32: tiny, deterministic, and identical on every Kotlin target. */
    private class Rng(private var state: Int) {
        fun next(): Int {
            var x = state
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            state = x
            return x
        }

        fun nextInt(bound: Int): Int = ((next().toLong() and 0xFFFFFFFFL) % bound).toInt()
    }

    private fun sample(w: Int, h: Int) = KiteBitmap(w, h, IntArray(w * h) { i ->
        argb(if (i % 5 == 0) 0x80 else 0xFF, (i * 7) and 0xFF, (i * 13) and 0xFF, (i * 29) and 0xFF)
    })

    /** One small, valid file per format the library decodes. */
    private fun validCorpus(): List<Pair<String, ByteArray>> = listOf(
        "png" to ImageKodec.encodePng(sample(9, 7)),
        "png-opaque" to ImageKodec.encodePng(KiteBitmap(8, 8, IntArray(64) { argb(0xFF, it, 255 - it, 128) })),
        "png-flushed" to (PNG_SIGNATURE + pngHeader(16, 2, 8, 0) +
            pngChunk("IDAT", hex(FLUSHED_ZLIB)) + pngChunk("IEND", ByteArray(0))),
        "jpeg" to ImageKodec.encodeJpeg(sample(16, 16), quality = 70),
        "jpeg-exif" to jpegWithTiffHeader(
            ImageKodec.encodeJpeg(sample(16, 16), quality = 70),
            tiffHeaderWithOffset(8, true) + hex("010012010300010000000600000000000000"),
        ),
        "gif" to ImageKodec.encodeGif(sample(12, 9)),
        "bmp24" to ImageKodec.encodeBmp(KiteBitmap(7, 5, IntArray(35) { argb(0xFF, it * 3, it * 5, it * 7) })),
        "bmp32" to ImageKodec.encodeBmp(sample(6, 4)),
        "bmp-png" to embeddedBmp(5, ImageKodec.encodePng(sample(9, 7)), width = 3, height = 2),
        "bmp-jpeg" to embeddedBmp(4, ImageKodec.encodeJpeg(sample(16, 16), quality = 70)),
        "gif-animated" to ImageKodec.encodeGif(
            KiteAnimation(
                4, 4,
                List(3) { i -> KiteFrame(sample(4, 4), delayMillis = 40 + i * 10, delayRawCentiseconds = 4) },
                loopCount = 0,
            ),
        ),
        "webp-lossless" to hex(WEBP_LOSSLESS),
        "webp-lossy" to hex(WEBP_LOSSY),
        "webp-lossy-alpha" to hex(WEBP_LOSSY_ALPHA),
        "webp-lossy-libvpx" to hex(WEBP_LOSSY_LIBVPX),
        "webp-lossy-animation" to hex(WEBP_LOSSY_ANIMATION),
        "webp-singleton" to hex(WEBP_UNIFORM_HISTOGRAM),
        "webp-constant-extended" to constantExtendedWebp(8, 8, listOf(-1), false),
        "png-bilevel" to packedBlankPng(16, 8, 1),
        "tiff-bilevel-deflate" to faxTiff(Zlib.compress(ByteArray(8)), 8, width = 8, height = 8),
        "webp-long-codes" to longCodeWebp(),
        "webp-normal-prefix" to prefixWebp(intArrayOf(1, 1)),
        "webp-animation" to hex(WEBP_ANIMATION),
        "webp-partial-animation" to Base64.decode(PARTIAL_WEBP_ANIMATION),
        "tiff" to hex(TIFF_RGB),
        "tiff-packbits" to tiffBlock(32773, byteArrayOf(31) + ByteArray(32) { it.toByte() }),
        "tiff-ycbcr" to hex(buildTiff(ycbcr = true)),
        "tiff-ycbcr-tiled" to TiffExtendedTest().tiledYcbcr(2, 2),
        "tiff-predictor-tiled" to predictorTiff(),
        "jp2" to hex(JP2),
        "jp2-tile-cod" to Jp2HeaderProbeTest().tileOverrideSeed(),
        // Seeds for the paths a mutation cannot reach from the ones above: each needs several chunks or
        // fields to agree, so a random edit of a plain file stops at the first check.
        "apng" to apngSeed(),
        "png-palette" to paletteSeed(),
        "png-cgbi" to PngCgbiTest().seed(),
        "png-exif-last" to ExifOrientationTest().exifLast(ImageKodec.encodePng(sample(6, 4), ImageMetadata(exif = MetadataFixtures.exif(6)))),
        "webp-exif" to ImageKodec.encodeWebpLossless(sample(6, 4), ImageMetadata(exif = MetadataFixtures.exif(6))),
        "gif-subrect" to hex(GIF_SUBRECT),
        "gif-no-screen" to GifFiles.gif(0, 0, listOf(GifFiles.Frame(1, 0, 4, 3, IntArray(12) { it / 4 }, transparent = 2, delay = 3))),
        "gif-code-size-1" to GifFiles.gif(12, 9, listOf(GifFiles.Frame(0, 0, 12, 9, IntArray(108) { (it * it / 5) and 1 })), intArrayOf(gray(0), gray(255)), codeSize = 1),
        "tiff-zstd" to ImageKodec.encodeTiff(PhotoScenes.city(20, 12).bitmap, TiffEncodeOptions { compression = TiffCompression.Zstd; tileWidth = 16; tileLength = 16 }),
        "tiff-lzma" to ImageKodec.encodeTiff(PhotoScenes.city(20, 12).bitmap, TiffEncodeOptions { compression = TiffCompression.Lzma; rowsPerStrip = 5 }),
        "tiff-deflate" to hex(buildTiff(compression = 8)),
        "tiff-tiled" to hex(buildTiff(tiled = true)),
        "tiff-pages" to TiffPagesTest().let { it.tiff(it.pages) },
        "tiff-jpeg" to TiffJpegTest().seed(),
        "tiff-old-jpeg" to TiffOldJpegTest().interchangeFormat(),
        *ColorProfileTest().seeds().toTypedArray(),
        "tiff-cmyk-icc" to CmykTiffs.tiff(3, 2, IntArray(24) { it * 10 }, icc = ColorConversionTest().cmykV2),
        "jpeg-ycck-icc" to ColorProfileTest().withIcc(JpegCmykFixtures.blocksAdobeYcck, ColorConversionTest().cmykV4),
        "png-pq" to PngColorFiles.png(4, 3, 3, 16, IntArray(36) { it * 1800 }, PngColorFiles.cicp(9, 16), PngColorFiles.clli(4000.0, 400.0), PngColorFiles.mdcv(1000.0, 0.005)),
        "png-gama-chrm" to PngColorFiles.png(4, 3, 1, 8, IntArray(12) { it * 20 }, PngColorFiles.gama(45455), PngColorFiles.chrm(0.3127, 0.3290, 0.64, 0.33, 0.30, 0.60, 0.15, 0.06)),
        "tiff-pages-be" to TiffPagesTest().let {
            it.tiff(listOf(TiffPagesTest.Page(3, 2, 40), TiffPagesTest.Page(2, 5, 90, orientation = 6)), littleEndian = false)
        },
        "jpeg-progressive" to hex(JPEG_PROGRESSIVE),
        "jpeg-restart" to restartIntervalJpeg(),
        "jpeg-no-dht" to withoutSegments(ImageKodec.encodeJpeg(sample(10, 6), quality = 85), 0xC4),
        "jpeg-restart-lost" to restartIntervalJpeg(lost = true),
        // A gain map found through MPF, and videos named by XMP and by a trailer (#295).
        "jpeg-ultra-hdr" to ultraHdrJpeg(),
        "jpeg-motion-google" to (withXmp(ultraHdrJpeg(), motionPhotoXmp(40)) + motionVideo(40)),
        "jpeg-motion-samsung" to (ultraHdrJpeg() + samsungTrailer(motionVideo(40))),
        "jpeg-thumbnail" to ThumbnailTest().jpegWithThumbnail(sample(16, 16), ImageKodec.encodeJpeg(sample(8, 6), 80)),
        "tiff-ccitt-g4" to faxTiff(faxBits("001000111010".repeat(4) + "11111111"), 4),
        "tiff-ccitt-g4-vertical" to faxTiff(faxBits("0011011011" + "0000010" + "1"), 4),
        "tiff-ccitt-g3" to faxTiff(group3EolStream(true), 3, width = 7, t4Options = 4),
        "tiff-sample-format" to TiffExtendedTest().sampleFormatTiff(intArrayOf(1, 1, 1), samples = 3),
        "tiff-fill-order" to withFillOrder(packedFillTiff(4, 8), 2),
        "tiff-associated-rgb" to alphaTiff(bits = 16),
        "tiff-associated-gray" to alphaTiff(photo = 0),
        "tiff-associated-palette" to alphaTiff(photo = 3),
        "tiff-reference-ycbcr" to withReferences(referenceTiff(),
            longArrayOf(1,2,511,2,257,2,511,2,257,2,511,2)),
        "tiff-reference-rgb" to withReferences(referenceTiff(ycbcr = false),
            longArrayOf(255,1,0,1,0,1,255,1,0,1,255,1)),
        "tiff-ccitt-mixed" to faxTiff(CcittMixedTest().stream(fill = 3), 3, height = 6, t4Options = 5),
        // Samples of other depths and formats, both predictors over them, 12-bit and separate-plane JPEG,
        // and CCITT's uncompressed mode (#189).
        *TiffSamplesTest().seeds().toTypedArray(),
        "tiff-ccitt-uncompressed" to CcittUncompressedTest().seed(),
        "tiff-ycbcr-strips" to TiffBlocksTest.Subsampled(11, 9, 2, 2, rows = 5).file,
        "tiff-lzma-padded" to TiffBlocksTest().paddedStrips(34925),
        "tiff-zstd-padded" to TiffBlocksTest().paddedStrips(50000),
        "tiff-no-counts" to TiffBlocksTest().withoutCounts(),
        "tiff-big" to TiffBlocksTest().bigPages(le = true),
        "tiff-big-be" to TiffBlocksTest().bigPages(le = false),
        "jp2-small-irreversible" to Jp2SingletonTest().encoded("corner"),
        "jp2-partial-reversible" to Jp2ReconstructionTest().encoded(),
        "jp2-derived-quantization" to Jp2DerivedQuantTest().encoded(),
        "jp2-signed-gray" to Jp2SignedTest().gray(8),
        "jp2-signed-rgb" to Jp2SignedTest().rgb(mct = true, signedMask = 5),
        "jp2-signed-opacity" to Jp2SignedTest().grayAlpha(),
        "jp2-signed-irreversible" to Jp2SignedTest().irreversible("rgb-ict", 5),
        // Files other encoders wrote, for the features #102 found without a seed: ffmpeg's LZW TIFF with
        // a predictor, libtiff's tiled LZW with a 16-bit predictor, cjpeg's 4:2:2, libjpeg's YCCK,
        // OpenJPEG's multi-precinct RPCL and CPRL, and JP2 palette, CMYK and premultiplied opacity.
        "tiff-lzw-predictor" to hex(TIFF_LZW_PREDICTOR),
        "tiff-libtiff-tiled-lzw16" to hex(TIFF_LIBTIFF_TILED_LZW16),
        "jpeg-422" to JpegSamplingFixtures.all.first { it.first == "2x1" }.second,
        "jpeg-ycck" to JpegCmykFixtures.blocksAdobeYcck,
        "jpeg-arithmetic" to JpegArithmeticTest().sequential,
        "jpeg-arithmetic-progressive" to JpegArithmeticTest().progressive,
        "jpeg-lossless" to losslessJpeg(IntArray(48) { it * 5 }, 4, 4, 3, 8, predictor = 7, restartInterval = 8),
        "jpeg-lossless-arithmetic" to JpegLosslessTest().gray12,
        "jpeg-hierarchical-lossless" to hierarchicalLosslessJpeg(IntArray(7 * 5 * 3) { it * 11 % 256 }, 7, 5, 3, 8, levels = 2, refinements = 1),
        "jpeg-hierarchical-dct" to JpegHierarchicalTest().dctRgbProgressive,
        "jpeg-12bit" to JpegTwelveBitTest().progressiveArithmetic,
        "jp2-rpcl" to Jp2ProgressionTest().rpcl,
        "jp2-cprl" to Jp2ProgressionTest().cprl,
        "jp2-palette" to Jp2ColorFixtures.palette,
        "jp2-cmyk" to Jp2ColorFixtures.cmyk,
        "jp2-premultiplied" to Jp2ColorFixtures.premultiplied,
        // Every Part 1 code-block style, an ROI shift, POC with PPT, and PPM over interleaved tile-parts (#5).
        "jp2-styles" to Jp2FeatureFixtures.styles,
        "jp2-bypass-vsc" to Jp2FeatureFixtures.bypassVsc,
        "jp2-roi" to Jp2FeatureFixtures.roi,
        "jp2-poc-ppt" to Jp2FeatureFixtures.pocPpt,
        "jp2-ppm" to Jp2FeatureFixtures.ppm,
        // The encoder's own output: two layers, SOP and EPH, a pass a segment, and a cdef opacity channel (#180).
        "jp2-encoded" to ImageKodec.encodeJp2(
            KiteBitmap(9, 7, IntArray(63) { (((it * 37) and 0xFF) shl 24) or (it * 0x030507) }),
            Jp2EncodeOptions(layers = 2, levels = 2, sopMarkers = true, ephMarkers = true, terminateEachPass = true),
        ),
        // A tile of 2^31 samples over an image that ends near 2^31 on the reference grid (#256).
        "jp2-far-out" to Jp2GeometryTest().farOutSeed(),
        // Subsampled three by two in an image that starts off the grid of its samples (#258).
        "jp2-subsampled-origin" to JpxComponentsTest().subsampled(3, 2, 4, 1),
        // A COC ahead of the COD it overrides (#317).
        "jp2-coc-first" to Jp2HeaderProbeTest().componentFirstSeed(),
        // HTJ2K from the encoder: lossy with SigProp and MagRef passes, and lossless with alpha and stripe-causal blocks (#187).
        "jp2-ht" to ImageKodec.encodeJp2(
            KiteBitmap(11, 9, IntArray(99) { 0xFF000000.toInt() or (it * 0x0A0503) }),
            Jp2EncodeOptions(levels = 1, quality = 85, codeBlockWidth = 8, codeBlockHeight = 8, highThroughput = true),
        ),
        "jp2-ht-lossless" to ImageKodec.encodeJp2(
            KiteBitmap(7, 6, IntArray(42) { (((it * 41) and 0xFF) shl 24) or (it * 0x050307) }),
            Jp2EncodeOptions(lossless = true, levels = 1, verticalCausal = true, codestreamOnly = true, highThroughput = true),
        ),
        // AVIF from libavif: alpha, premultiplied 10-bit, a grid, a crop with orientation, 12-bit gray and a sequence (#41).
        *AvifFixtures.all.map { (name, data) -> "avif-$name" to data }.toTypedArray(),
        // Overlay, identity and sample transform items, of inputs with transforms and alpha of their own (#255).
        *HeifDerivedFiles.all.map { (name, data) -> "avif-$name" to data }.toTypedArray(),
        // Constant luminance and ICtCp, which convert through light (#189).
        "avif-constant-luminance" to AvifMatrixFixtures.m10t14,
        "avif-ictcp-hlg" to AvifMatrixFixtures.m14t18,
        // A picture of 256 by 256 that is never shown, before the one of 12 by 10 that is (#274).
        "avif-hidden" to AvifHiddenPictures.before(256),
        "avif-hidden-grid" to AvifHiddenPictures.grid(rows = 1, columns = 2, hidden = 2, side = 128),
        // An AVIF the core's own encoder writes: 4:4:4 with alpha, palette blocks among intra ones, CDEF and restoration (#176).
        "avif-encoded" to ImageKodec.encodeAvif(
            KiteBitmap(24, 16, IntArray(24 * 16) { i -> (((i % 24) * 9 + (i / 24) * 40) shl 24) or (if ((i % 24) / 6 % 2 == 0) 0x1080E0 else 0xF0F020) or ((i % 7) * 3) }),
            HeifEncodeOptions(quality = 60, chroma = HeifChroma.Yuv444, thumbnailSize = 12),
        ),
        // An animated AVIF the core's own encoder writes: a key frame, then inter frames with an alpha track (#177).
        "avif-sequence-encoded" to ImageKodec.encodeAvif(
            KiteAnimation(12, 8, (0 until 3).map { t ->
                KiteFrame(KiteBitmap(12, 8, IntArray(96) { i -> ((((i % 12) * 20) and 0xFF) shl 24) or (((i % 12 + t) * 19) shl 16) or ((i / 12) * 30 shl 8) or 0x40 }), 40, 4)
            }, loopCount = 2),
            HeifEncodeOptions(quality = 60),
        ),
        // A tmap with its gain map, and alpha and depth auxiliary images (#153, #154).
        "heif-aux-tmap" to AuxiliaryFiles.everything(),
        // JPEG XL from libjxl: both coding modes, the container, an ICC profile, passes, an LF frame, patches,
        // splines, noise, upsampling, a recompressed JPEG, float samples and a blended animation (#42).
        *JxlFixtures.all.map { (name, data) -> "jxl-$name" to data }.toTypedArray(),
        // One plane of gray through the filters, the upsampling and, widened to three, the noise (#303).
        "jxl-gray-upsampled" to JxlGrayTest.upsampled,
        "jxl-gray-noise" to JxlGrayTest.noisy,
        // ImageKodec's own JPEG XL encoder: a small lossy VarDCT frame with Modular alpha beside it (#179).
        "jxl-encoder" to ImageKodec.encodeJxl(
            KiteBitmap(16, 12, IntArray(192) { ((it * 21) and 0xFF shl 24) or (it * 1311 and 0xFFFFFF) }),
            JxlEncodeOptions(quality = 80, effort = 1),
        ),
        // A lossy JPEG XL picture whose only colour is a profile of lookup tables, which the decoder writes
        // through the profile's B2A0 (#189).
        "jxl-table-profile" to ImageKodec.encodeJxl(
            KiteBitmap(16, 12, IntArray(192) { (0xFF shl 24) or (it * 1311 and 0xFFFFFF) }),
            JxlEncodeOptions(quality = 80, effort = 1),
            ImageMetadata(icc = TableProfile.build()),
        ),
        // JPEG XR from jxrlib: both bitstream orders, every subsampling, tiles soft and hard, planar and
        // interleaved alpha, 16-bit, half and packed samples, and HD Photo's codec subversion (#125).
        *JxrFixtures.all.map { (name, data) -> "jxr-$name" to data }.toTypedArray(),
        // A hard tile row that starts at the number of the column past the last one.
        "jxr-hard-tiles" to JxrHardTiles.file(1, 2, tile = 16, overlap = 2, chroma = JxrChroma.Half),
        "tiff-reference-12" to DamagedHeaderCostTest().referenced(12, 1000, 3000),
        "avif-sample-transform" to DamagedHeaderCostTest().sampleTransform(16, byteArrayOf(2, 1, 1), 8),
        "avif-alpha-sequence" to DamagedHeaderCostTest().alphaSequence(),
        // JPEG XR's 32bppRGBE (#189).
        "jxr-rgbe" to JxrFixtures.rgbe,
        // The passes of Adam7, alone and in the frames of an APNG (#296).
        "png-adam7" to ImageKodec.encodePng(sample(9, 7), PngEncodeOptions(interlace = true)),
        "apng-adam7" to ImageKodec.encodePng(
            KiteAnimation(9, 7, listOf(KiteFrame(sample(9, 7), 40, 4), KiteFrame(KiteBitmap(9, 7, sample(9, 7).argb.reversedArray()), 50, 5)), loopCount = 0),
            PngEncodeOptions(interlace = true),
        ),
        // Run-length BMP, a bilevel palette and 16-bit fields (#297).
        "bmp-rle8" to ImageKodec.encodeBmp(runs(), BmpEncodeOptions(bitsPerPixel = 8, rle = true)),
        "bmp-rle4" to ImageKodec.encodeBmp(runs(), BmpEncodeOptions(bitsPerPixel = 4, rle = true)),
        "bmp-bilevel" to ImageKodec.encodeBmp(KiteBitmap(11, 3, IntArray(33) { if (it % 3 == 0) -1 else 0xFF shl 24 }), BmpEncodeOptions(bitsPerPixel = 1)),
        "bmp-bitfields16" to bitfieldsSeed(),
    )

    /** The features of the AV1 stream [data] that a decoder turns on from several fields that agree. */
    private fun av1Features(data: ByteArray): Set<String> {
        val out = HashSet<String>()
        var seq: Av1SequenceHeader? = null
        var pos = 0
        while (pos < data.size) {
            val r = Av1BitReader(data, pos, data.size)
            r.bit()
            val type = r.f(4)
            val extension = r.flag()
            r.flag()
            r.bit()
            if (extension) r.f(8)
            val size = r.leb128().toInt()
            val payload = r.bytePosition
            val body = Av1BitReader(data, payload, payload + size)
            when (type) {
                Av1Decoder.OBU_SEQUENCE_HEADER -> seq = Av1SequenceHeader.parse(body)
                Av1Decoder.OBU_TILE_GROUP -> out += "tile group OBU"
                Av1Decoder.OBU_FRAME, Av1Decoder.OBU_FRAME_HEADER -> {
                    val fh = Av1FrameHeader.parse(body, seq!!, Av1RefSlots(), 0, 0)
                    if (fh.filmGrain.applyGrain) out += "film grain"
                    if (fh.tileCols * fh.tileRows > 1) out += "tiles"
                    if (fh.useSuperres) out += "superres"
                    if (fh.segmentationEnabled) out += "segmentation"
                }
            }
            pos = payload + size
        }
        return out
    }

    /** What a mutation cannot turn on by itself has to be in a seed (#255). */
    @Test
    fun theAvifSeedsUseEveryPartThatNeedsASeed() {
        val used = HashSet<String>()
        for ((name, data) in validCorpus()) {
            if (!name.startsWith("avif-")) continue
            val c = AvifContainer.parse(data)
            for (item in c.items.values) {
                used += fourccName(item.type)
                if (item.type == fourcc("av01")) used += av1Features(c.itemData(item))
            }
            assertTrue(ImageKodec.probe(data).isDecodable, name)
            ImageKodec.decode(data)
        }
        val needed = setOf("grid", "iovl", "sato", "iden", "film grain", "tiles", "tile group OBU", "superres", "segmentation")
        assertEquals(emptySet(), needed - used)
    }

    /** Runs and mixed pixels in seven opaque colours, for both kinds of run-length record. */
    private fun runs() = KiteBitmap(19, 6, IntArray(114) { argb(0xFF, if (it % 19 < 8) 40 else (it * it % 7) * 36, 80, 120) })

    /** A 5 by 3 BMP of 16 bits a pixel, 5-6-5 by the masks after its 40-byte header. */
    private fun bitfieldsSeed(): ByteArray {
        fun le(vararg v: Int) = ByteArray(v.size * 4) { (v[it / 4] ushr (it % 4 * 8)).toByte() }
        return byteArrayOf('B'.code.toByte(), 'M'.code.toByte()) + le(66 + 36, 0, 66, 40, 5, 3, 1 or (16 shl 16), 3, 36, 0, 0, 0, 0, 0xF800, 0x07E0, 0x001F) +
            ByteArray(36) { (it * 53).toByte() }
    }

    private fun malformedCorpus(): List<Pair<String, ByteArray>> = listOf(
        "jp2-short-cod" to jp2ShortCodSeed(),
        "jp2-oversize-siz" to jp2OversizeSeed(),
        // A BMP that declares BI_PNG and holds another BMP must be refused, not read recursively (#17).
        "bmp-nested" to embeddedBmp(5, ImageKodec.encodeBmp(sample(6, 4))),
        // Grids that name one grid 256 times, three deep: 16.7 million visits without a memo (#166).
        "heif-nested-grids" to nestedGridSeed(),
        // A HEIC Motion Photo. The core has no HEVC decoder, so only its container is read here (#232).
        "heic-motion" to HeifMotionPhotoTest().heicWithVideo(),
    )

    private fun nestedGridSeed(): ByteArray = HeifBuilder().apply {
        fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun ispe(w: Int) = (be32(20) + "ispe".encodeToByteArray() + ByteArray(4) + be32(w) + be32(w)) to false
        add(100, "av01", ByteArray(4), listOf(ispe(1)), hidden = true)
        var below = 100L
        var size = 1
        for (level in 1..3) {
            size *= 16
            add(level, "grid", byteArrayOf(0, 0, 15, 15, (size ushr 8).toByte(), size.toByte(), (size ushr 8).toByte(), size.toByte()), listOf(ispe(size)), hidden = level < 3)
            references += Triple("dimg", level.toLong(), LongArray(256) { below })
            below = level.toLong()
        }
        primary = 3
    }.build()

    private fun corpus(): List<Pair<String, ByteArray>> = validCorpus() + malformedCorpus()

    /** Two frames: the default image doubles as frame 0, then a 2 by 2 frame that disposes to background. */
    private fun apngSeed(): ByteArray {
        fun rgba(w: Int, h: Int, tint: Int): ByteArray {
            val raw = ByteArray(h * (1 + w * 4))
            var o = 0
            for (y in 0 until h) {
                raw[o++] = 0
                for (x in 0 until w) {
                    raw[o++] = (x * 40 + tint).toByte(); raw[o++] = (y * 60).toByte(); raw[o++] = tint.toByte(); raw[o++] = 0xFF.toByte()
                }
            }
            return Zlib.compress(raw)
        }
        fun fctl(seq: Int, w: Int, h: Int, x: Int, y: Int, dispose: Int, blend: Int) =
            pngChunk(
                "fcTL",
                beBytes(seq) + beBytes(w) + beBytes(h) + beBytes(x) + beBytes(y) +
                    byteArrayOf(0, 10, 0, 100, dispose.toByte(), blend.toByte()),
            )
        return PNG_SIGNATURE + pngHeader(4, 4, bitDepth = 8, colorType = 6) +
            pngChunk("acTL", beBytes(2) + beBytes(0)) +
            fctl(0, 4, 4, 0, 0, dispose = 0, blend = 0) + pngChunk("IDAT", rgba(4, 4, 50)) +
            fctl(1, 2, 2, 1, 1, dispose = 1, blend = 1) + pngChunk("fdAT", beBytes(2) + rgba(2, 2, 130)) +
            pngChunk("IEND", ByteArray(0))
    }

    /** A 4 by 2 palette image whose two first entries are partly transparent. */
    private fun paletteSeed(): ByteArray =
        PNG_SIGNATURE + pngHeader(4, 2, bitDepth = 8, colorType = 3) +
            pngChunk("PLTE", byteArrayOf(-1, 0, 0, 0, -1, 0, 0, 0, -1, -1, -1, 0)) +
            pngChunk("tRNS", byteArrayOf(0, 128.toByte())) +
            pngChunk("IDAT", Zlib.compress(byteArrayOf(0, 0, 1, 2, 3, 0, 3, 2, 1, 0))) +
            pngChunk("IEND", ByteArray(0))

    /** From GifDecoderTest: a 2 by 2 screen, with frames that are 2 by 2 and 1 by 1 sub-rectangles and disposal 3. */
    private val GIF_SUBRECT = "47494638396102000200910000ff000000ff000000ffffff0021f904040a0000002c0000000002000200000204044110050021f9040c0a0000002c000000000100010000020254010021f904040a0000002c01000100010001000002024c01003b"

    /** From JpegProgressiveTest: a 9 by 7 progressive JPEG with spectral selection and refinement scans. */
    private val JPEG_PROGRESSIVE = "ffd8ffe000104a46494600010200000100010000ffdb004300100b0c0e0c0a100e0d0e1211101318281a181616183123251d283a333d3c3933383740485c4e404457453738506d51575f626768673e4d71797064785c656763ffdb0043011112121815182f1a1a2f634238426363636363636363636363636363636363636363636363636363636363636363636363636363636363636363636363636363ffc20011080007000903012200021101031101ffc400160001010100000000000000000000000000000205ffc4001501010100000000000000000000000000000104ffda000c03010002100310000001d6b223ffc400161001010100000000000000000000000000000111ffda000801010001050295afffc40017110003010000000000000000000000000000010321ffda0008010301013f019ac3ffc4001811000203000000000000000000000000000001020311ffda0008010201013f01b64f4fffc40014100100000000000000000000000000000010ffda0008010100063f023fffc400161001010100000000000000000000000000000111ffda0008010100013f21830fffda000c030100020003000000108fffc4001511010100000000000000000000000000000001ffda0008010301013f1093ffc4001511010100000000000000000000000000000041ffda0008010201013f10a2ffc40017100100030000000000000000000000000000113161ffda0008010100013f108b4c5fffd9"

    private val WEBP_LOSSLESS = "524946462e000000574542505650384c220000002f0fc00200b93244f43f7651ffe87f8048dba622eedfeed8f13c4c404c005c07eb3f"
    private val WEBP_ANIMATION = "52494646f200000057454250565038580a00000002000000070000070000414e494d06000000ffffffff0000414e4d4638000000000000000000070000070000640000025650384c200000002f07c00100b93244f43f7611d1ff0061b65149ce1f74af23188f8809c01efa0f414e4d463e000000000000000000070000070000640000005650384c260000002f07c00100b93244f43f7611d1ff0061b65149ce1f74af231008a43892991ead9800971ee83f414e4d4640000000000000000000070000070000640000005650384c270000002f07c00100b93244f43f7611d1ff0061b65149ce1f74af2310082491cc3eead0c604b8f440ff0100"

    /** 4x3 uncompressed RGB TIFF, little-endian, one strip. */
    private val TIFF_RGB = buildTiff()

    /** [compression] is the TIFF code: 1 raw, 8 deflate. [tiled] stores one padded 16 by 16 tile in place of a strip. */
    private fun buildTiff(compression: Int = 1, tiled: Boolean = false, ycbcr: Boolean = false): String {
        val w = 4
        val h = 3
        val raw = ByteArray((if (tiled) 16 * 16 else w * h) * 3) { (it * 11).toByte() }
        val px = if (compression == 8) Zlib.compress(raw) else raw
        val fields = mutableListOf(
            intArrayOf(256, 4, 1, w), intArrayOf(257, 4, 1, h),
            intArrayOf(258, 3, 3, 0), intArrayOf(259, 3, 1, compression),
            intArrayOf(262, 3, 1, if (ycbcr) 6 else 2), intArrayOf(277, 3, 1, 3), intArrayOf(284, 3, 1, 1),
        )
        if (ycbcr) fields += intArrayOf(530, 3, 2, 1 or (1 shl 16))
        if (tiled) {
            fields += listOf(intArrayOf(322, 4, 1, 16), intArrayOf(323, 4, 1, 16), intArrayOf(324, 4, 1, 0), intArrayOf(325, 4, 1, px.size))
        } else {
            fields += listOf(intArrayOf(273, 4, 1, 0), intArrayOf(278, 4, 1, h), intArrayOf(279, 4, 1, px.size))
        }
        fields.sortBy { it[0] }                            // a TIFF directory lists its tags in ascending order
        val ifdAt = 8
        val bitsAt = ifdAt + 2 + fields.size * 12 + 4
        val pixelsAt = bitsAt + 6
        val out = ByteArray(pixelsAt + px.size)
        var at = 0
        fun u8(v: Int) { out[at++] = (v and 0xFF).toByte() }
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Int) { u16(v); u16(v ushr 16) }
        u8('I'.code); u8('I'.code); u16(42); u32(ifdAt)
        u16(fields.size)
        for (f in fields) {
            u16(f[0]); u16(f[1]); u32(f[2])
            val slot = at
            when {
                f[0] == 258 -> u32(bitsAt)
                f[0] == 273 || f[0] == 324 -> u32(pixelsAt)
                f[1] == 3 -> { u16(f[3]); u16(f[3] ushr 16) }
                else -> u32(f[3])
            }
            at = slot + 4
        }
        u32(0)
        at = bitsAt
        u16(8); u16(8); u16(8)
        at = pixelsAt
        px.copyInto(out, at)
        return out.joinToString("") { b ->
            val v = b.toInt() and 0xFF
            "0123456789abcdef"[v shr 4].toString() + "0123456789abcdef"[v and 15]
        }
    }

    /**
     * Run [body] and fail the test unless it either returns or throws an
     * [ImageDecodeException], at a cost in proportion to [pictureBytes], the ARGB output that
     * the file declares. Anything else means a decoder let a raw runtime
     * fault out of the library.
     */
    private fun mustFailCleanly(label: String, pictureBytes: Long, body: () -> Unit) = withinCost(label + FuzzSettings.replay, pictureBytes) {
        try {
            body()
        } catch (_: ImageDecodeException) {
            // The contract: malformed input is a decode error.
        } catch (t: Throwable) {
            fail("$label${FuzzSettings.replay} leaked ${t::class.simpleName}: ${t.message}")
        }
    }

    /**
     * One of three variants for [label], the same on every target: Kotlin's own string hash is
     * not promised to be.
     */
    private fun variantOf(label: String): Int {
        var hash = 0
        for (c in label) hash = hash * 31 + c.code
        return (hash and 0x7FFFFFFF) % 3
    }

    /** Which mutants this process runs; all of them unless CI splits the suite (see [FuzzShard]). */
    private val shard = FuzzShard.fromEnvironment()

    private fun exercise(label: String, bytes: ByteArray) {
        if (shard.takesNext()) withDeadline(label + FuzzSettings.replay, DEADLINE_MILLIS) {
            exerciseEveryPath(label, bytes)
            exerciseSmallPaths(label, bytes)
        }
    }

    /**
     * The functions that read the header alone, the thumbnail, and the two decodes whose path mostly
     * runs in [exerciseEveryPath] too, so that every function that takes a file's bytes meets the
     * damage (#232). `FuzzCoverageTest` finds one that neither names.
     */
    private fun exerciseSmallPaths(label: String, bytes: ByteArray) {
        val picture = ImageKodec.probeOrNull(bytes)?.let { argbBytes(it.width, it.height) } ?: 0L
        fun check(name: String, body: () -> Unit) = mustFailCleanly("$label $name", picture, body)
        check("detect") { ImageKodec.detect(bytes) }
        check("framesThatFit") { ImageKodec.framesThatFit(bytes) }
        check("framesThatFit 1x1") { ImageKodec.framesThatFit(bytes, 1, 1) }
        val format = ImageFormat.sniff(bytes)
        val variant = variantOf(label)
        if (variant == 0) check("decodeThumbnail") { ImageKodec.decodeThumbnail(bytes, 6, 6, applyOrientation = true) }
        if (format == ImageFormat.JP2 && variant == 1) check("decodeJpxComponents") { ImageKodec.decodeJpxComponents(bytes) }
        // The other formats decode whole and then scale, or, in HEIF, take the path of decodeScaled.
        if (variant == 2 && (format == ImageFormat.JPEG || format == ImageFormat.JP2 || format == ImageFormat.JXR)) {
            check("decodeDownscaledTo") { ImageKodec.decodeDownscaledTo(bytes, 1, 1, applyOrientation = true) }
        }
    }

    /**
     * [exercise] for the mutant number [i] of a seed. Every second PNG mutant first gets the right
     * checksum for each chunk, so that its damage reaches the chunk parser, the inflater and the
     * filters instead of stopping at the checksum (#296).
     */
    private fun exercise(label: String, bytes: ByteArray, i: Int) {
        if (i % 2 == 1 && ImageFormat.sniff(bytes) == ImageFormat.PNG) exercise("$label repaired", withPngChecksums(bytes)) else exercise(label, bytes)
    }

    /** [png] with the checksum of every chunk that is whole made to match its type and data. */
    private fun withPngChecksums(png: ByteArray): ByteArray {
        val out = png.copyOf()
        fun u32(at: Int) = (0..3).fold(0L) { v, i -> (v shl 8) or (out[at + i].toLong() and 0xFF) }
        var at = 8
        while (at + 12 <= out.size) {
            val length = u32(at)
            if (length > out.size - at - 12) break
            val end = at + 8 + length.toInt()
            beBytes(Crc32().apply { update(out.copyOfRange(at + 4, end)) }.value().toInt()).copyInto(out, end)
            at = end + 4
        }
        return out
    }

    /** The mutants with repaired checksums do meet the checks behind them (#296). */
    @Test
    fun repairedPngMutantsGetPastTheChecksum() {
        val rng = Rng(0x0296_0296)
        val refusals = HashSet<String>()
        for (seed in listOf(ImageKodec.encodePng(sample(9, 7)), paletteSeed(), apngSeed())) {
            repeat(400) {
                val bytes = seed.copyOf()
                bytes[8 + rng.nextInt(bytes.size - 8)] = (rng.next() and 0xFF).toByte()
                try {
                    ImageKodec.decode(withPngChecksums(bytes))
                } catch (e: ImageDecodeException) {
                    refusals += e.message!!
                }
            }
        }
        assertTrue(refusals.none { "CRC" in it }, "$refusals")
        for (check in listOf("inflate failed", "inflated to", "filter type", "palette index", "color type", "bit depth", "bad dimensions")) {
            assertTrue(refusals.any { check in it }, "no mutant met \"$check\": $refusals")
        }
    }

    private fun exerciseEveryPath(label: String, bytes: ByteArray) {
        val info = ImageKodec.probeOrNull(bytes)
        val picture = if (info == null) 0L else argbBytes(info.width, info.height)
        val frames = picture * (info?.frameCount ?: 1)
        mustFailCleanly("$label decode", picture) { ImageKodec.decode(bytes, applyOrientation = true) }
        // The reduced paths allocate and index their own planes, so they get the same abuse. Each
        // mutant takes one reduction, and every third one the sized decode, so every path sees
        // thousands of mutants while the suite costs about what it did.
        val variant = variantOf(label)
        val reduction = 2 shl variant
        if (ImageFormat.sniff(bytes) == ImageFormat.JP2) {
            // The facade reports any exception from the JPEG 2000 decoder as a decode error, so only
            // the decoder's own entry point shows a fault as a fault (#102).
            mustFailCleanly("$label JpxDecoder 1/$reduction", picture) { JpxDecoder.decodeChecked(bytes, reduction) }
        } else {
            mustFailCleanly("$label decodeReduced 1/$reduction", picture) { ImageKodec.decodeReduced(bytes, reduction) }
        }
        if (variant == 0) mustFailCleanly("$label decodeScaled", picture) { ImageKodec.decodeScaled(bytes, 7, 5, applyOrientation = true) }
        mustFailCleanly("$label decodeAnimation", frames) { ImageKodec.decodeAnimation(bytes, applyOrientation = true) }
        // The frame-by-frame scale runs the decoders with a hook on their live canvas (#193).
        if (variant == 1) mustFailCleanly("$label decodeAnimationDownscaledTo", frames) { ImageKodec.decodeAnimationDownscaledTo(bytes, 1, 1, applyOrientation = true) }
        // Handing frames out leaves the decoder without them, so what follows the last frame runs on stand-ins (#200).
        if (variant == 2) mustFailCleanly("$label decodeAnimationFrames", frames) { ImageKodec.decodeAnimationFrames(bytes, applyOrientation = true) {} }
        mustFailCleanly("$label probe", picture) { ImageKodec.probe(bytes) }
        // Metadata is read apart from the pixels, and a damaged block is left out, never an error (#186).
        mustFailCleanly("$label readMetadata", picture) { ImageKodec.readMetadata(bytes) }
        // The 16-bit paths read their own samples; the others widen what decode gives.
        val format = ImageFormat.sniff(bytes)
        if (format == ImageFormat.PNG || format == ImageFormat.TIFF || format == ImageFormat.AVIF || format == ImageFormat.HEIC || format == ImageFormat.JXL || format == ImageFormat.JXR) {
            mustFailCleanly("$label decode16", picture) { ImageKodec.decode16(bytes, applyOrientation = true) }
        }
        // These go on past a fault that ends the plain decode (#201).
        if (format == ImageFormat.PNG || format == ImageFormat.GIF || format == ImageFormat.BMP || format == ImageFormat.WEBP || format == ImageFormat.TIFF) {
            mustFailCleanly("$label decodePartial", picture) { ImageKodec.decodePartial(bytes) }
        }
        // These leave out what lies outside the region (#334); the others decode whole and then crop.
        if (info != null && variant == 1 && (format == ImageFormat.PNG || format == ImageFormat.TIFF)) {
            mustFailCleanly("$label decodeRegion", picture) { ImageKodec.decodeRegion(bytes, info.displayWidth / 2, info.displayHeight / 2, 1, 1, applyOrientation = true) }
        }
        // A file that declares its colour converts through it when asked, so a profile's tables
        // and the chunks' values take the damage too.
        if (info?.colorProfile != null) {
            mustFailCleanly("$label decode to sRGB", picture) { ImageKodec.decode(bytes, colorTarget = ColorTarget.Srgb()) }
            if (format == ImageFormat.PNG || format == ImageFormat.TIFF || format == ImageFormat.JPEG) {
                mustFailCleanly("$label decode16 to sRGB", picture) { ImageKodec.decode16(bytes, colorTarget = ColorTarget.Srgb()) }
            }
        }
        // The repack has a JPEG reader of its own. Its facade answers any exception with the file as it
        // is, so its checked entry point runs too, where a fault shows (#295).
        if (format == ImageFormat.JPEG) {
            val progressive = variant == 1
            mustFailCleanly("$label repackJpeg", picture) { ImageKodec.repackJpeg(bytes, progressive) }
            mustFailCleanly("$label JpegRepack", picture) { JpegRepack.rewriteChecked(bytes, progressive) }
            mustFailCleanly("$label decodeJpegComponents 1/$reduction", picture) { ImageKodec.decodeJpegComponents(bytes, reduction) }
        }
        if (format == ImageFormat.JPEG || format == ImageFormat.AVIF || format == ImageFormat.HEIC) {
            mustFailCleanly("$label motionPhoto", picture) { ImageKodec.motionPhoto(bytes) }
            mustFailCleanly("$label removeMotion", picture) { ImageKodec.removeMotion(bytes) }
        }
        // The auxiliary images and the gain map of a HEIF file read their own items (#153, #154).
        if (format == ImageFormat.AVIF || format == ImageFormat.HEIC) {
            mustFailCleanly("$label auxiliaryImages", picture) { ImageKodec.auxiliaryImages(bytes) }
            val auxiliary = try {
                ImageKodec.auxiliaryImages(bytes).size
            } catch (_: ImageDecodeException) {
                0
            }
            for (i in 0 until minOf(auxiliary, 2)) mustFailCleanly("$label decodeAuxiliaryImage $i", picture) { ImageKodec.decodeAuxiliaryImage(bytes, i) }
            mustFailCleanly("$label decodeGainMap", picture) { ImageKodec.decodeGainMap(bytes) }
        }
        // A damaged chain of TIFF pages: the last page the probe counts must be reachable.
        val pages = info?.pageCount ?: 1
        if (pages > 1) {
            mustFailCleanly("$label decodePage", picture) { ImageKodec.decodePage(bytes, pages - 1, applyOrientation = true) }
            mustFailCleanly("$label probePage", picture) { ImageKodec.probePage(bytes, pages - 1) }
        }
        // probeOrNull promises never to throw on unreadable input at all.
        try {
            ImageKodec.probeOrNull(bytes)
        } catch (t: Throwable) {
            fail("$label probeOrNull leaked ${t::class.simpleName}: ${t.message}")
        }
    }

    /**
     * JBIG2 never comes through the facade, and its public entry point returns null for any
     * exception, so its checked entry point takes the same kinds of damage here (#102).
     */
    @Test
    fun jbig2MutantsFailOnlyByRefusal() {
        val rng = Rng(FuzzSettings.mix(0x7B16_2002))
        val streams = listOf(
            Triple("jbig2-generic", hex(GENERIC), null),
            Triple("jbig2-generic-tpgd", hex(GENERIC_TPGD), null),
            Triple("jbig2-text", hex(TEXT_PAGE), hex(SYMBOL_DICT)),
            Triple("jbig2-mmr", hex(JBIG2_MMR), null),
            // A dictionary that refines and aggregates, and a region of unknown length (#189).
            Triple("jbig2-aggregate", Jbig2AggregateTest().aggregates(2).stream, null),
            Triple("jbig2-unknown-length", Jbig2AggregateTest().unknownLength(mmr = false, unknownHeight = true).stream, null),
        )
        // The paths no encoder reaches come in many small pages, so each takes fewer mutants (#273).
        val fixtures = Jbig2Fixtures.all.associateBy { "jbig2 ${it.name}" }
        for ((name, data, globals) in streams + fixtures.map { (name, f) -> Triple(name, f.stream, f.globals) }) {
            val fixture = fixtures[name]
            val (width, height) = when {
                fixture != null -> fixture.width to fixture.height
                name == "jbig2-mmr" -> 64 to 24
                name == "jbig2-aggregate" -> 64 to 40
                name == "jbig2-unknown-length" -> 37 to 23
                else -> Jbig2Page.WIDTH to Jbig2Page.HEIGHT
            }
            val cuts = if (fixture == null) 150 else 30
            val mutants = if (fixture == null) 600 else 100
            fun run(label: String, stream: ByteArray, dictionary: ByteArray?) {
                if (!shard.takesNext()) return
                withDeadline(label + FuzzSettings.replay, DEADLINE_MILLIS) {
                    mustFailCleanly(label, 4L * width * height) { Jbig2Decoder.decodeChecked(stream, dictionary, width, height) }
                }
            }
            run("$name whole", data, globals)
            for (cut in 0 until data.size step maxOf(1, data.size / cuts)) run("$name cut@$cut", data.copyOf(cut), globals)
            fun damaged(source: ByteArray, i: Int): ByteArray = source.copyOf().also { bytes ->
                when (i % 3) {
                    0 -> bytes[rng.nextInt(bytes.size)] = (rng.next() and 0xFF).toByte()
                    1 -> rng.nextInt(bytes.size).let { at -> bytes[at] = (bytes[at].toInt() xor (1 shl rng.nextInt(8))).toByte() }
                    else -> repeat(1 + rng.nextInt(8)) { bytes[rng.nextInt(bytes.size)] = (rng.next() and 0xFF).toByte() }
                }
            }
            repeat(mutants * FuzzSettings.rounds) { run("$name mutant $it", damaged(data, it), globals) }
            if (globals != null) repeat(mutants / 2 * FuzzSettings.rounds) { run("$name dictionary mutant $it", data, damaged(globals, it)) }
        }
    }

    /**
     * A TIFF refuses damaged fax data, so the facade never goes on after damage. The public fax decoder
     * does, and only a page past the pixel ceiling may make it throw, which these small ones are not (#203).
     */
    @Test
    fun ccittMutantsNeverThrow() {
        val rng = Rng(FuzzSettings.mix(0x7403_0203))
        val page = ByteArray(24 * 8) { if (it % 5 == 0) (it * 37 xor it / 24 * 91).toByte() else 0 }
        for (k in listOf(-1, 0, 4)) for (eol in if (k < 0) listOf(false) else listOf(false, true)) for (aligned in listOf(false, true)) {
            fun options(rows: Int, endOfBlock: Boolean) = CcittOptions(64, rows, endOfBlock, blackIs1 = true, encodedByteAlign = aligned, endOfLine = eol)
            val data = CcittFax.encode(page, k, options(24, endOfBlock = true))
            val name = "ccitt k=$k eol=$eol aligned=$aligned"
            fun run(label: String, stream: ByteArray, i: Int) {
                if (!shard.takesNext()) return
                withDeadline(label + FuzzSettings.replay, DEADLINE_MILLIS) {
                    CcittFax.decode(stream, k, options(if (i % 2 == 0) 24 else 0, endOfBlock = i % 4 < 2))
                }
            }
            for (cut in 0..data.size step maxOf(1, data.size / 100)) run("$name cut@$cut", data.copyOf(cut), cut)
            repeat(400 * FuzzSettings.rounds) { i ->
                val bytes = data.copyOf()
                repeat(1 + rng.nextInt(8)) { bytes[rng.nextInt(bytes.size)] = (rng.next() and 0xFF).toByte() }
                run("$name mutant $i", bytes, i)
            }
        }
    }

    @Test
    fun everySeedFileStillDecodes() {
        for ((name, bytes) in validCorpus()) {
            val bm = ImageKodec.decode(bytes)
            assertTrue(bm.width > 0 && bm.height > 0, "$name seed should decode")
        }
    }

    @Test
    fun malformedSeedsHaveTypedFailures() {
        for ((name, bytes) in malformedCorpus()) {
            assertFailsWith<ImageDecodeException>("$name decode") { ImageKodec.decode(bytes) }
            assertFailsWith<ImageDecodeException>("$name decodeReduced") { ImageKodec.decodeReduced(bytes, 8) }
            assertFailsWith<ImageDecodeException>("$name decodeAnimation") { ImageKodec.decodeAnimation(bytes) }
            exercise(name, bytes)
        }
    }

    @Test
    fun singleByteCorruptionNeverLeaksARuntimeFault() {
        val rng = Rng(FuzzSettings.mix(0x5EED_1234))
        for ((name, seed) in corpus()) {
            repeat(400 * FuzzSettings.rounds) {
                val bytes = seed.copyOf()
                val at = rng.nextInt(bytes.size)
                bytes[at] = (rng.next() and 0xFF).toByte()
                exercise("$name byte@$at", bytes, it)
            }
        }
    }

    @Test
    fun bitFlipsNeverLeakARuntimeFault() {
        val rng = Rng(FuzzSettings.mix(0x1BADB002))
        for ((name, seed) in corpus()) {
            repeat(300 * FuzzSettings.rounds) {
                val bytes = seed.copyOf()
                val at = rng.nextInt(bytes.size)
                bytes[at] = (bytes[at].toInt() xor (1 shl rng.nextInt(8))).toByte()
                exercise("$name bit@$at", bytes, it)
            }
        }
    }

    @Test
    fun truncationAtEveryOffsetNeverLeaksARuntimeFault() {
        for ((name, seed) in corpus()) {
            // Every offset for small files, a stride for larger ones, and always
            // the pathological tail.
            val step = maxOf(1, seed.size / 200)
            var cut = 0
            while (cut < seed.size) {
                exercise("$name cut@$cut", seed.copyOf(cut))
                cut += step
            }
            exercise("$name empty", ByteArray(0))
            exercise("$name seed-1", seed.copyOf(seed.size - 1))
        }
    }

    @Test
    fun multiByteCorruptionNeverLeaksARuntimeFault() {
        val rng = Rng(FuzzSettings.mix(0x0DEFACED))
        for ((name, seed) in corpus()) {
            repeat(300 * FuzzSettings.rounds) {
                val bytes = seed.copyOf()
                repeat(1 + rng.nextInt(8)) {
                    bytes[rng.nextInt(bytes.size)] = (rng.next() and 0xFF).toByte()
                }
                exercise("$name multi", bytes, it)
            }
        }
    }

    @Test
    fun corruptedLengthAndDimensionFieldsNeverLeakARuntimeFault() {
        // Header fields are where a decoder is most likely to trust the file:
        // sizes, counts and offsets all live in the first bytes.
        val rng = Rng(FuzzSettings.mix(0x600DF00D))
        val nasty = intArrayOf(0x00, 0x01, 0x7F, 0x80, 0xFE, 0xFF)
        for ((name, seed) in corpus()) {
            val headerEnd = minOf(seed.size, 64)
            repeat(400 * FuzzSettings.rounds) {
                val bytes = seed.copyOf()
                val at = rng.nextInt(headerEnd)
                bytes[at] = nasty[rng.nextInt(nasty.size)].toByte()
                if (at + 1 < bytes.size) bytes[at + 1] = nasty[rng.nextInt(nasty.size)].toByte()
                exercise("$name header@$at", bytes, it)
            }
        }
    }

    @Test
    fun extremeFourByteHeaderFieldsNeverLeakARuntimeFault() {
        val values = intArrayOf(0, 1, 0x7FFFFFF7, 0x7FFFFFF8, 0x7FFFFFF9, 0x7FFFFFFE, Int.MAX_VALUE, Int.MIN_VALUE, -1)
        for ((name, seed) in corpus().filter { it.first == "jpeg-exif" || it.first == "tiff" }) {
            for (at in 0 until minOf(seed.size - 3, 64)) {
                for (value in values) {
                    for (littleEndian in listOf(true, false)) {
                        val bytes = seed.copyOf()
                        for (i in 0..3) bytes[at + i] = (value ushr (8 * if (littleEndian) i else 3 - i)).toByte()
                        exercise("$name u32@$at=$value", bytes)
                    }
                }
            }
        }
    }

    @Test
    fun splicedFilesNeverLeakARuntimeFault() {
        // A header of one format followed by the body of another: the classic way
        // to walk a decoder into someone else's data.
        val files = corpus()
        for ((nameA, a) in files) {
            for ((nameB, b) in files) {
                if (nameA == nameB) continue
                val cut = minOf(a.size / 2, b.size)
                exercise("$nameA+$nameB", a.copyOf(cut) + b.copyOfRange(0, minOf(b.size, 512)))
            }
        }
    }

    @Test
    fun repeatedAndZeroFilledInputNeverLeaksARuntimeFault() {
        // Degenerate inputs that are valid magic followed by nothing useful.
        val magics = listOf(
            hex("89504e470d0a1a0a"),
            hex("ffd8ff"),
            hex("474946383961"),
            hex("424d"),
            hex("49492a00"),
            hex("52494646000000005745425000000000"),
            hex("0000000c6a5020200d0a870a"),
        )
        for (magic in magics) {
            for (tail in intArrayOf(0, 1, 16, 256)) {
                exercise("magic+$tail", magic + ByteArray(tail))
                exercise("magic+ff$tail", magic + ByteArray(tail) { 0xFF.toByte() })
            }
        }
    }
}
