package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.CcittOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** The options and metadata that a caller builds, and the constructors of 0.5.0 that they replace (#237). */
class OptionsBuilderTest {

    /** Every value set through the builder and through the old constructor, each to something other than its default. */
    @Test
    @Suppress("DEPRECATION")
    fun aBuilderSetsWhatTheOldConstructorSets() {
        val pairs = listOf(
            CcittEncodeOptions { k = 4; encodedByteAlign = true; blackIs1 = true; endOfLine = true; endOfBlock = false } to
                CcittEncodeOptions(4, true, true, true, false) to
                "CcittEncodeOptions(k=4, encodedByteAlign=true, blackIs1=true, endOfLine=true, endOfBlock=false)",
            Jbig2EncodeOptions { template = 2; typicalPrediction = false; mmr = true; standalone = true } to
                Jbig2EncodeOptions(2, false, true, true) to
                "Jbig2EncodeOptions(template=2, typicalPrediction=false, mmr=true, standalone=true)",
            BmpEncodeOptions { bitsPerPixel = 4; rle = true } to BmpEncodeOptions(4, true) to "BmpEncodeOptions(bitsPerPixel=4, rle=true)",
            HeifEncodeOptions {
                quality = 7; lossless = true; chroma = HeifChroma.Yuv422; bitDepth = 10; effort = 3; tileSize = 128
                thumbnailSize = 32; orientation = Orientation.Rotate90; keyFrameInterval = 5
            } to HeifEncodeOptions(7, true, HeifChroma.Yuv422, 10, 3, 128, 32, Orientation.Rotate90, 5) to
                "HeifEncodeOptions(quality=7, lossless=true, chroma=Yuv422, bitDepth=10, effort=3, " +
                "tileSize=128, thumbnailSize=32, orientation=Rotate90, keyFrameInterval=5)",
            Jp2EncodeOptions {
                quality = 7; lossless = true; ratios = listOf(9.5, 4.25); layers = 2; codestreamOnly = true; tileWidth = 11
                tileHeight = 12; levels = 3; codeBlockWidth = 16; codeBlockHeight = 32; precinctSize = 128
                progression = Jp2Progression.RPCL; effort = 3; bypass = true; resetContexts = true; terminateEachPass = true
                verticalCausal = true; segmentationSymbols = true; sopMarkers = true; ephMarkers = true; bitsPerSample = 12
            } to Jp2EncodeOptions(
                7, true, listOf(9.5, 4.25), 2, true, 11, 12, 3, 16, 32, 128, Jp2Progression.RPCL, 3, true, true, true, true, true, true, true, 12,
            ) to "Jp2EncodeOptions(quality=7, lossless=true, ratios=[9.5, 4.25], layers=2, codestreamOnly=true, tile=11x12, levels=3, " +
                "codeBlock=16x32, precinctSize=128, progression=RPCL, effort=3, bypass=true, resetContexts=true, terminateEachPass=true, " +
                "verticalCausal=true, segmentationSymbols=true, sopMarkers=true, ephMarkers=true, bitsPerSample=12, highThroughput=false)",
            JpegEncodeOptions {
                quality = 7; subsampling = JpegSubsampling.S444; arithmetic = true; arithmeticDcLower = 2; arithmeticDcUpper = 3
                arithmeticAcThreshold = 6; grayscale = JpegGrayscale.Always; restartInterval = 8; precision = 9; lossless = true
                predictor = 4; pointTransform = 1
            } to JpegEncodeOptions(
                7, JpegSubsampling.S444, false, false, true, 2, 3, 6, JpegGrayscale.Always, 8, JpegEncoderKind.Fast, 9, true, 4, 1,
            ) to "JpegEncodeOptions(quality=7, subsampling=S444, progressive=false, optimizeHuffman=false, arithmetic=true, " +
                "arithmeticDcLower=2, arithmeticDcUpper=3, arithmeticAcThreshold=6, grayscale=Always, restartInterval=8, " +
                "encoder=Fast, precision=9, lossless=true, predictor=4, pointTransform=1)",
            JpegEncodeOptions { progressive = true; optimizeHuffman = true; encoder = JpegEncoderKind.Jpegli } to
                JpegEncodeOptions(progressive = true, optimizeHuffman = true, encoder = JpegEncoderKind.Jpegli) to
                "JpegEncodeOptions(quality=90, subsampling=Auto, progressive=true, optimizeHuffman=true, arithmetic=false, " +
                "arithmeticDcLower=0, arithmeticDcUpper=1, arithmeticAcThreshold=5, grayscale=Auto, restartInterval=0, " +
                "encoder=Jpegli, precision=8, lossless=false, predictor=1, pointTransform=0)",
            PngEncodeOptions { colorType = PngColorType.Gray; bitDepth = 4; interlace = true; effort = 3 } to
                PngEncodeOptions(PngColorType.Gray, 4, true, 3) to
                "PngEncodeOptions(colorType=Gray, bitDepth=4, interlace=true, effort=3)",
            WebpEncodeOptions {
                lossless = true; quality = 7; effort = 3; sharpYuv = true; alphaQuality = 8; alphaFilter = WebpAlphaFilter.Best; background = 0x1f
            } to WebpEncodeOptions(true, 7, 3, true, 8, WebpAlphaFilter.Best, 0x1f) to
                "WebpEncodeOptions(lossless=true, quality=7, effort=3, sharpYuv=true, alphaQuality=8, alphaFilter=Best, background=1f)",
        )
        for ((both, expected) in pairs) {
            assertEquals(expected, both.first.toString())
            assertEquals(expected, both.second.toString())
        }
        for (jxr in listOf(
            JxrEncodeOptions {
                quality = 7; chroma = JxrChroma.Half; overlap = 2; chromaQuality = 8; planarAlpha = false
                alphaLossless = false; alphaQuality = 9; tileSize = 32; tileQualities = listOf(1, 2); frequencyOrder = true
            },
            JxrEncodeOptions(7, false, JxrChroma.Half, 2, 8, false, false, 9, 32, listOf(1, 2), true),
        )) {
            assertEquals(
                listOf(7, false, JxrChroma.Half, 2, 8, false, false, 9, 32, listOf(1, 2), true),
                with(jxr) {
                    listOf(
                        quality, lossless, chroma, overlap, chromaQuality, planarAlpha, alphaLossless, alphaQuality, tileSize, tileQualities, frequencyOrder,
                    )
                },
            )
        }
    }

    /** The constructors of 0.5.0 take what 0.5.0 took, and the builders the options that came since (#319, #214). */
    @Test
    @Suppress("DEPRECATION")
    fun aNewOptionIsInTheBuilderOnly() {
        val tiff = "TiffEncodeOptions(compression=Lzw, photometric=Gray, predictor=false, quality=7, rowsPerStrip=0, tileWidth=16, tileLength=32, effort="
        assertEquals(tiff + "2)", TiffEncodeOptions(TiffCompression.Lzw, TiffPhotometric.Gray, false, 7, 0, 16, 32).toString())
        assertEquals(
            tiff + "3)",
            TiffEncodeOptions {
                compression = TiffCompression.Lzw; photometric = TiffPhotometric.Gray; predictor = false; quality = 7
                tileWidth = 16; tileLength = 32; effort = 3
            }.toString(),
        )
        assertEquals(9, TiffEncodeOptions { rowsPerStrip = 9 }.rowsPerStrip)
        assertEquals(9, TiffEncodeOptions(rowsPerStrip = 9).rowsPerStrip)
        val jxl = "JxlEncodeOptions(quality=7, distance=2.5, lossless=true, effort=3, container=true, orientation="
        assertEquals(jxl + "null, compressMetadata=true)", JxlEncodeOptions(7, 2.5, true, 3, true).toString())
        assertEquals(
            jxl + "Rotate90, compressMetadata=false)",
            JxlEncodeOptions { quality = 7; distance = 2.5; lossless = true; effort = 3; container = true; orientation = Orientation.Rotate90; compressMetadata = false }.toString(),
        )
    }

    @Test
    fun aBuilderRefusesWhatTheOptionsRefuse() {
        val failure = assertFailsWith<IllegalArgumentException> { JpegEncodeOptions { quality = 101 } }
        assertEquals("quality must be 0 to 100, was 101", failure.message)
        assertFailsWith<IllegalArgumentException> { JpegEncodeOptions.Builder().apply { quality = -1 }.build() }
        assertFailsWith<IllegalArgumentException> { CcittEncodeOptions { endOfLine = true } }
    }

    @Test
    fun aBuilderCanBeUsedAgain() {
        val layers = mutableListOf(20.0, 10.0)
        val builder = Jp2EncodeOptions.Builder()
        builder.ratios = layers
        val first = builder.build()
        layers[0] = 0.5
        builder.ratios = emptyList()
        builder.quality = 30
        val second = builder.build()
        assertEquals(listOf(20.0, 10.0), first.ratios)
        assertEquals(75, first.quality)
        assertEquals(30, second.quality)
        assertEquals(emptyList(), second.ratios)
    }

    @Test
    @Suppress("DEPRECATION")
    fun metadataAndProfilesAreBuiltTheSameWay() {
        val block = byteArrayOf(1)
        val profile = byteArrayOf(2)
        for (metadata in listOf(ImageMetadata { exif = block; xmp = "x"; icc = profile }, ImageMetadata(block, "x", profile))) {
            assertSame(block, metadata.exif)
            assertEquals("x", metadata.xmp)
            assertSame(profile, metadata.icc)
        }
        assertEquals(true, ImageMetadata().isEmpty)
        val numbers = List(4) { intArrayOf(it) }
        for (color in listOf(
            ColorProfile {
                icc = profile; iccName = "n"; srgbIntent = 1; gamma = 2; chromaticities = numbers[0]; cicp = numbers[1]
                contentLight = numbers[2]; masteringDisplay = numbers[3]
            },
            ColorProfile(profile, "n", 1, 2, numbers[0], numbers[1], numbers[2], numbers[3]),
        )) {
            assertContentEquals(listOf(profile, "n", 1, 2) + numbers, with(color) { listOf(icc, iccName, srgbIntent, gamma, chromaticities, cicp, contentLight, masteringDisplay) })
        }
    }

    /** What a caller has of its own, under the names the builders use. */
    private class Page(
        val quality: Int, val tileWidth: Int, val exif: ByteArray, val xmp: String, val icc: ByteArray, val cicp: IntArray, val gamma: Int,
    ) {
        fun jpeg() = JpegEncodeOptions { quality = quality }
        fun jpegThis() = JpegEncodeOptions { this.quality = quality }
        fun jp2() = Jp2EncodeOptions { quality = quality; this.tileWidth = tileWidth }
        fun metadata() = ImageMetadata { exif = exif; xmp = xmp; icc = icc }
        fun metadataThis() = ImageMetadata { this.exif = exif; this.xmp = xmp; this.icc = icc }
        fun profile() = ColorProfile { icc = icc; cicp = cicp; gamma = gamma }
        fun profileThis() = ColorProfile { this.icc = icc; this.cicp = cicp; this.gamma = gamma }
    }

    /** A builder that could be read would give its own value back here, and leave every default in place. */
    @Test
    fun aNameToTheRightIsTheCallersOwn() {
        val page = Page(55, 64, byteArrayOf(1), "x", byteArrayOf(2), intArrayOf(1, 13, 0, 1), 45455)
        assertEquals(55, page.jpeg().quality)
        assertEquals(55, page.jpegThis().quality)
        assertEquals(55 to 64, page.jp2().let { it.quality to it.tileWidth })
        for (metadata in listOf(page.metadata(), page.metadataThis())) {
            assertSame(page.exif, metadata.exif)
            assertEquals("x", metadata.xmp)
            assertSame(page.icc, metadata.icc)
        }
        for (profile in listOf(page.profile(), page.profileThis())) {
            assertSame(page.icc, profile.icc)
            assertContentEquals(page.cicp, profile.cicp)
            assertEquals(45455, profile.gamma)
        }
    }

    /** Neither is a data class any more, and both are still compared by their values. */
    @Test
    fun valuesCompareByWhatTheyHold() {
        assertEquals(ColorTarget.Srgb(), ColorTarget.Srgb(RenderingIntent.Perceptual))
        assertEquals(ColorTarget.Srgb().hashCode(), ColorTarget.Srgb(RenderingIntent.Perceptual).hashCode())
        assertNotEquals(ColorTarget.Srgb(), ColorTarget.Srgb(RenderingIntent.Saturation))
        assertEquals("Srgb(intent=Saturation)", ColorTarget.Srgb(RenderingIntent.Saturation).toString())

        val options = CcittOptions(8, 2, endOfBlock = false, blackIs1 = false, encodedByteAlign = false, endOfLine = false)
        val same = CcittOptions(8, 2, endOfBlock = false, blackIs1 = false, encodedByteAlign = false, endOfLine = false)
        assertEquals(options, same)
        assertEquals(options.hashCode(), same.hashCode())
        assertEquals("CcittOptions(columns=8, rows=2, endOfBlock=false, blackIs1=false, encodedByteAlign=false, endOfLine=false)", options.toString())
        for (other in listOf(
            CcittOptions(9, 2, false, false, false, false), CcittOptions(8, 3, false, false, false, false),
            CcittOptions(8, 2, true, false, false, false), CcittOptions(8, 2, false, true, false, false),
            CcittOptions(8, 2, false, false, true, false), CcittOptions(8, 2, false, false, false, true),
        )) {
            assertNotEquals(options, other)
        }
    }
}
