package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import io.github.yuroyami.imagekodec.codec.JpxDecoder
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The cancellation check of the still decodes (#123): it runs during the decode, a check that never
 * throws changes no pixel, and one that throws stops the decode with its own exception, whatever
 * the decoder catches on the way.
 */
class CancellationTest {

    private class Stop : RuntimeException("stop")

    /** A picture big enough to give each decoder many steps: 256 by 256 of gradients. */
    private val picture = KiteBitmap(256, 256, IntArray(256 * 256) { i ->
        val x = i % 256
        val y = i / 256
        (0xFF shl 24) or (x shl 16) or (y shl 8) or ((x xor y) and 0xFF)
    })

    /**
     * Runs [decode] with a counting check, then with one that throws halfway through that count,
     * and gives the count. The throw must come out as it is, and no check may run after it.
     */
    private fun stops(name: String, decode: (check: () -> Unit) -> Unit): Int {
        var calls = 0
        decode { calls++ }
        assertTrue(calls > 0, "$name: the check never ran")
        val stopAt = (calls + 1) / 2
        val stop = Stop()
        var after = 0
        val thrown = assertFailsWith<Stop>(name) {
            decode {
                after++
                if (after == stopAt) throw stop
                assertTrue(after < stopAt, "$name: the decode went on after the check threw")
            }
        }
        assertSame(stop, thrown, name)
        assertEquals(stopAt, after, name)
        return calls
    }

    @Test
    fun eachFormatStopsWhereTheCheckThrows() {
        val png = ImageKodec.encodePng(picture)
        val jpeg = ImageKodec.encodeJpeg(picture)
        val tiff = ImageKodec.encodeTiff(picture)
        val sources = listOf(
            "PNG" to png, "JPEG" to jpeg, "TIFF" to tiff,
            "JPEG 2000" to Jp2ColorFixtures.palette, "AVIF" to AvifFixtures.plain, "JPEG XL" to JxlFixtures.lossless,
        )
        for ((name, data) in sources) {
            val plain = ImageKodec.decode(data)
            var calls = 0
            val checked = ImageKodec.decode(data, cancellationCheck = { calls++ })
            assertContentEquals(plain.argb, checked.argb, "$name: a check that never throws changed the pixels")
            assertTrue(calls > 0, "$name: the check never ran")
            stops(name) { check -> ImageKodec.decode(data, cancellationCheck = check) }
        }
        // A 256-row JPEG checks once a row of MCUs, and a PNG every 64 rows and every block.
        assertTrue(stops("JPEG rows") { ImageKodec.decode(jpeg, cancellationCheck = it) } >= 16)
        assertTrue(stops("PNG rows") { ImageKodec.decode(png, cancellationCheck = it) } >= 4)
    }

    @Test
    fun webpGifAndBmpStopInsideTheDecode() {
        // They ran the check once and then decoded to the end (#227).
        val alpha = KiteBitmap(256, 256, IntArray(65536) { (picture.argb[it] and 0xFFFFFF) or ((it and 0xFF) shl 24) })
        val palette = KiteBitmap(256, 256, IntArray(65536) { argb(255, (it shr 3) and 0xF0, (it shr 9) and 0xF0, 0) })
        val sources = listOf(
            Triple("lossy WebP", ImageKodec.encodeWebp(picture, 75), 32),
            Triple("lossy WebP with alpha", ImageKodec.encodeWebp(alpha, 75), 36),
            Triple("lossless WebP", ImageKodec.encodeWebpLossless(picture), 8),
            Triple("palette WebP", ImageKodec.encodeWebpLossless(palette), 4),
            Triple("GIF", ImageKodec.encodeGif(picture), 4),
            Triple("BMP", ImageKodec.encodeBmp(picture), 5),
            Triple("RLE BMP", ImageKodec.encodeBmp(palette, BmpEncodeOptions(8, rle = true)), 2),
        )
        for ((name, data, least) in sources) {
            var calls = 0
            val checked = ImageKodec.decode(data, cancellationCheck = { calls++ })
            assertContentEquals(ImageKodec.decode(data).argb, checked.argb, "$name: a check that never throws changed the pixels")
            assertTrue(calls >= least, "$name: $calls checks")
            stops(name) { check -> ImageKodec.decode(data, cancellationCheck = check) }
            stops("$name as an animation") { check -> ImageKodec.decodeAnimation(data, cancellationCheck = check) }
        }
    }

    @Test
    fun anAnimationStopsInsideAFrame() {
        val animation = KiteAnimation(
            256, 256,
            List(2) { f -> KiteFrame(KiteBitmap(256, 256, IntArray(65536) { picture.argb[(it + f * 7) and 0xFFFF] }), 100, 10) }, 0,
        )
        val files = listOf(
            "GIF" to ImageKodec.encodeGif(animation), "APNG" to ImageKodec.encodePng(animation),
            "WebP" to ImageKodec.encodeWebp(animation, WebpEncodeOptions(effort = 1)),
            "AVIF" to ImageKodec.encodeAvif(animation, HeifEncodeOptions(effort = 1)),
            "16-bit APNG" to deepApng(), "10-bit AVIF" to deepAvif(),
        )
        for ((name, data) in files) for (color in listOf(ColorTarget.Source, ColorTarget.Srgb())) {
            stops(name) { check -> ImageKodec.decodeAnimation(data, colorTarget = color, cancellationCheck = check) }
            // The third check comes before the first frame is whole, however the frames are converted.
            var calls = 0
            var frames = 0
            assertFailsWith<Stop>(name) {
                ImageKodec.decodeAnimationFrames(data, colorTarget = color, cancellationCheck = { if (++calls == 3) throw Stop() }) { frames++ }
            }
            assertEquals(0, frames, name)
        }
    }

    /** Two 16-bit frames in BT.2100 PQ, which convert to sRGB before they narrow to 8 bits (#326). */
    private fun deepApng(): ByteArray {
        val w = picture.width
        val h = picture.height
        val rows = ByteArray(h * (1 + w * 8))
        for (y in 0 until h) for (x in 0 until w) for (k in 0 until 4) {
            rows[y * (1 + w * 8) + 1 + x * 8 + k * 2] = (if (k == 3) 255 else picture.argb[y * w + x] ushr (16 - 8 * k)).toByte()
        }
        val frame = Zlib.compress(rows)
        fun control(sequence: Int) = pngChunk("fcTL", beBytes(sequence) + beBytes(w) + beBytes(h) + ByteArray(8) + byteArrayOf(0, 1, 0, 10, 0, 0))
        return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            pngChunk("IHDR", beBytes(w) + beBytes(h) + byteArrayOf(16, 6, 0, 0, 0)) + PngColorFiles.cicp(9, 16) + pngChunk("acTL", beBytes(2) + beBytes(0)) +
            control(0) + pngChunk("IDAT", frame) + control(1) + pngChunk("fdAT", beBytes(2) + frame) + pngChunk("IEND", ByteArray(0))
    }

    /** The same for a 10-bit AVIF sequence. */
    private fun deepAvif(): ByteArray {
        val wide = KiteBitmap16(256, 256, 3, ShortArray(3 * 65536) { i -> (((picture.argb[i / 3] ushr (16 - 8 * (i % 3))) and 0xFF) * 257).toShort() })
        val coded = HeifParts.coded(ImageKodec.encodeAvif16(wide, HeifEncodeOptions(effort = 1, bitDepth = 10)))
        return HeifBuilder("avis", listOf("avis", "msf1", "miaf")).apply {
            primary = null
            addTrack(1, "av01", 256, 256, coded.properties[0].first + HeifParts.nclx(9, 16, 9, true).first, listOf(coded.data, coded.data))
        }.build()
    }

    @Test
    fun noEntryPointStartsForACallerThatHasGone() {
        val small = KiteBitmap(8, 8, IntArray(64) { argb(255, it, 0, 0) })
        val files = listOf(
            ImageKodec.encodePng(small), ImageKodec.encodeJpeg(small), ImageKodec.encodeGif(small), ImageKodec.encodeBmp(small),
            ImageKodec.encodeTiff(small), ImageKodec.encodeJp2(small), ImageKodec.encodeWebpLossless(small), ImageKodec.encodeWebp(small, 75),
            ImageKodec.encodeAvif(small), ImageKodec.encodeJxl(small), ImageKodec.encodeJxr(small),
        )
        for (data in files) for ((name, decode) in decodeEntryPoints(4, 4)) {
            val stop = Stop()
            var calls = 0
            val thrown = assertFailsWith<Stop>("${ImageKodec.detect(data)} $name") { decode(data) { calls++; throw stop } }
            assertSame(stop, thrown)
            assertEquals(1, calls)
        }
    }

    @Test
    fun everyStillEntryPointTakesTheCheck() {
        val jpeg = ImageKodec.encodeJpeg(picture)
        val png = ImageKodec.encodePng(picture)
        stops("decodePage") { ImageKodec.decodePage(ImageKodec.encodeTiff(picture), 0, cancellationCheck = it) }
        stops("decode16") { ImageKodec.decode16(png, cancellationCheck = it) }
        stops("decodeReduced") { ImageKodec.decodeReduced(jpeg, 2, cancellationCheck = it) }
        stops("decodeScaled") { ImageKodec.decodeScaled(jpeg, 100, 100, cancellationCheck = it) }
        stops("decodeDownscaledTo") { ImageKodec.decodeDownscaledTo(png, 100, 100, cancellationCheck = it) }
        for (file in listOf(jpeg, png)) stops("decodeRegion") { ImageKodec.decodeRegion(file, 1, 2, 100, 100, cancellationCheck = it) }
        stops("decodeJpegComponents") { ImageKodec.decodeJpegComponents(jpeg, cancellationCheck = it) }
        stops("srgb") { ImageKodec.decode(jpeg, colorTarget = ColorTarget.Srgb(), cancellationCheck = it) }
    }

    @Test
    fun everyEncoderTakesTheCheckWithoutOptions() {
        val wide = KiteBitmap16(256, 256, 3, ShortArray(3 * 65536) { (it * 31).toShort() })
        val moving = KiteAnimation(256, 256, listOf(KiteFrame(picture, 50, 5), KiteFrame(picture.oriented(Orientation.FlipHorizontal), 50, 5)), 0)
        val metadata = ImageMetadata { xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"/>" }
        val encoders = listOf<Pair<String, (check: (() -> Unit)?) -> ByteArray>>(
            "PNG" to { ImageKodec.encodePng(picture, it) },
            "PNG metadata" to { ImageKodec.encodePng(picture, metadata, it) },
            "APNG" to { ImageKodec.encodePng(moving, it) },
            "TIFF" to { ImageKodec.encodeTiff(picture, it) },
            "TIFF pages" to { ImageKodec.encodeTiff(listOf(picture, picture), it) },
            "TIFF 16" to { ImageKodec.encodeTiff16(wide, it) },
            "TIFF 16 pages" to { ImageKodec.encodeTiff16(listOf(wide, wide), it) },
            "WebP" to { ImageKodec.encodeWebp(picture, 75, it) },
            "JPEG" to { ImageKodec.encodeJpeg(picture, 80, it) },
            "JPEG metadata" to { ImageKodec.encodeJpeg(picture, 80, metadata, it) },
            "Jpegli" to { ImageKodec.encodeJpeg(picture, 80, JpegEncoderKind.Jpegli, it) },
            "Jpegli metadata" to { ImageKodec.encodeJpeg(picture, 80, metadata, JpegEncoderKind.Jpegli, it) },
            "GIF" to { ImageKodec.encodeGif(picture, cancellationCheck = it) },
            "GIF exact" to { ImageKodec.encodeGif(picture, GifEncodeOptions { dither = false }, cancellationCheck = it) },
            "GIF animation" to { ImageKodec.encodeGif(moving, cancellationCheck = it) },
            "BMP" to { ImageKodec.encodeBmp(picture, cancellationCheck = it) },
            "BMP 16" to { ImageKodec.encodeBmp(picture, BmpEncodeOptions { bitsPerPixel = 16 }, cancellationCheck = it) },
            "JPEG 2000" to { ImageKodec.encodeJp2(picture, 75, it) },
            "JPEG 2000 16" to { ImageKodec.encodeJp2_16(wide, cancellationCheck = it) },
            "JPEG XL" to { ImageKodec.encodeJxl(picture, 90, it) },
            "JPEG XR" to { ImageKodec.encodeJxr(picture, 90, it) },
            "AVIF" to { ImageKodec.encodeAvif(picture, 50, it) },
            "CCITT" to { ImageKodec.encodeCcitt(picture, it) },
            "JBIG2" to { ImageKodec.encodeJbig2(picture, it) },
        )
        for ((name, encode) in encoders) {
            assertContentEquals(encode(null), encode {}, "$name: a check that never throws changed the file")
            assertTrue(stops(name) { encode(it) } > 2, "$name: the check runs too rarely")
        }
    }

    private fun assertAtLeast(least: Int, calls: Int, name: String) = assertTrue(calls >= least, "$name: $calls checks")

    @Test
    fun theOtherLongCallsTakeTheCheck() {
        val jpeg = ImageKodec.encodeJpeg(picture)
        assertContentEquals(ImageKodec.repackJpeg(jpeg), ImageKodec.repackJpeg(jpeg, cancellationCheck = {}))
        assertAtLeast(16, stops("repackJpeg") { ImageKodec.repackJpeg(jpeg, cancellationCheck = it) }, "repackJpeg")
        assertAtLeast(16, stops("ssimulacra2") { ImageKodec.ssimulacra2(picture, ImageKodec.decode(jpeg), it) }, "ssimulacra2")
        val profile = ColorProfile { cicp = intArrayOf(12, 13, 0, 1) }
        assertAtLeast(8, stops("convertToSrgb") { ImageKodec.convertToSrgb(picture, profile, cancellationCheck = it) }, "convertToSrgb")
        // A search of the bytes, which only a file of megabytes makes long.
        val film = jpeg + ByteArray(1 shl 20)
        assertAtLeast(8, stops("motionPhoto") { ImageKodec.motionPhoto(film, it) }, "motionPhoto")
        assertAtLeast(8, stops("removeMotion") { ImageKodec.removeMotion(film, it) }, "removeMotion")
    }

    /** [ImageKodec.decodeReduced] turns the reduced image as [ImageKodec.decode] turns the full one (#235). */
    @Test
    fun aReducedDecodeAppliesTheOrientation() {
        val turned = ImageKodec.encodeJpeg(
            KiteBitmap(64, 32, IntArray(64 * 32) { argb(255, it % 64 * 4, it / 64 * 8, 0) }),
            JpegEncodeOptions { quality = 95 },
            ImageMetadata { exif = byteArrayOf(0x49, 0x49, 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0) },
        )
        val plain = ImageKodec.decodeReduced(turned, 2)
        val shown = ImageKodec.decodeReduced(turned, 2, applyOrientation = true)
        assertEquals(listOf(32, 16, 16, 32), listOf(plain.width, plain.height, shown.width, shown.height))
        assertContentEquals(plain.oriented(Orientation.Rotate90).argb, shown.argb)
    }

    @Test
    fun aStillThroughDecodeAnimationTakesTheCheck() {
        // The still path of decodeAnimation ran no check for a HEIF still or a format that cannot animate (#170).
        val jpeg = ImageKodec.encodeJpeg(picture)
        stops("decodeAnimation JPEG") { ImageKodec.decodeAnimation(jpeg, cancellationCheck = it) }
        stops("decodeAnimation AVIF") { ImageKodec.decodeAnimation(AvifFixtures.plain, cancellationCheck = it) }
        stops("decodeAnimation AVIF to sRGB") { ImageKodec.decodeAnimation(AvifFixtures.plain, colorTarget = ColorTarget.Srgb(), cancellationCheck = it) }
        assertContentEquals(
            ImageKodec.decode(AvifFixtures.plain).argb,
            ImageKodec.decodeAnimation(AvifFixtures.plain, cancellationCheck = {}).frames.single().bitmap.argb,
        )
    }

    @Test
    fun theDirectDecodersPassTheExceptionThroughTheirCatch() {
        // Both return null for any failure of their own, so the check's exception must get past that.
        val jp2 = Jp2ColorFixtures.palette
        val full = assertNotNull(JpxDecoder.decode(jp2))
        val checked = assertNotNull(JpxDecoder.decode(jp2, cancellationCheck = {}))
        assertContentEquals(full.pixelBytes, checked.pixelBytes)
        stops("JpxDecoder") { JpxDecoder.decode(jp2, cancellationCheck = it) }
        stops("JpxDecoder reduced") { JpxDecoder.decode(jp2, 2, cancellationCheck = it) }

        val generic = hex(GENERIC)
        val page = assertNotNull(Jbig2Decoder.decode(generic, null, Jbig2Page.WIDTH, Jbig2Page.HEIGHT, cancellationCheck = {}))
        assertContentEquals(Jbig2Page.packed(), page)
        stops("Jbig2Decoder") { Jbig2Decoder.decode(generic, null, Jbig2Page.WIDTH, Jbig2Page.HEIGHT, cancellationCheck = it) }
    }
}

/** Every way to decode an image of any format, scaled ones to [width] by [height]. */
internal fun decodeEntryPoints(width: Int, height: Int): List<Pair<String, (data: ByteArray, check: () -> Unit) -> Unit>> = listOf(
    "decode" to { d, c -> ImageKodec.decode(d, cancellationCheck = c) },
    "decode to sRGB" to { d, c -> ImageKodec.decode(d, colorTarget = ColorTarget.Srgb(), cancellationCheck = c) },
    "decodePage" to { d, c -> ImageKodec.decodePage(d, 0, cancellationCheck = c) },
    "decode16" to { d, c -> ImageKodec.decode16(d, cancellationCheck = c) },
    "decodeReduced" to { d, c -> ImageKodec.decodeReduced(d, 2, cancellationCheck = c) },
    "decodeScaled" to { d, c -> ImageKodec.decodeScaled(d, width, height, cancellationCheck = c) },
    "decodeDownscaledTo" to { d, c -> ImageKodec.decodeDownscaledTo(d, width, height, cancellationCheck = c) },
    "decodeRegion" to { d, c -> ImageKodec.decodeRegion(d, 0, 0, width, height, cancellationCheck = c) },
    "decodeAnimation" to { d, c -> ImageKodec.decodeAnimation(d, cancellationCheck = c) },
    "decodeAnimationDownscaledTo" to { d, c -> ImageKodec.decodeAnimationDownscaledTo(d, width, height, cancellationCheck = c) },
    "decodeAnimationFrames" to { d, c -> ImageKodec.decodeAnimationFrames(d, cancellationCheck = c) {} },
    "decodeAnimationFrames scaled" to { d, c -> ImageKodec.decodeAnimationFrames(d, width, height, cancellationCheck = c) {} },
)
