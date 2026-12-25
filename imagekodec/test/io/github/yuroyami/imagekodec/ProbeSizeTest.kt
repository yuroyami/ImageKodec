package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A caller lays out a view and refuses hostile uploads by the size [ImageKodec.probe] gives, so it has to be one a decode can give (#224). */
class ProbeSizeTest {

    private val picture = KiteBitmap(20, 15, IntArray(300) { argb(255, it % 251, it * 7 and 255, it * 13 and 255) })

    private fun le(v: Int, n: Int) = ByteArray(n) { (v ushr (8 * it)).toByte() }
    private fun be(v: Int, n: Int) = le(v, n).reversedArray()
    private fun ByteArray.with(at: Int, bytes: ByteArray) = copyOf().also { bytes.copyInto(it, at) }

    private fun find(data: ByteArray, vararg wanted: Int): Int =
        (0..data.size - wanted.size).first { at -> wanted.indices.all { data[at + it] == wanted[it].toByte() } }

    /** One file with a size its header should not give, and the message of a decode, or null where only its type counts. */
    private class Case(val name: String, val bytes: ByteArray, val message: String? = null)

    private fun impossible(): List<Case> = buildList {
        val bmp = ImageKodec.encodeBmp(picture)
        add(Case("bmp width 0", bmp.with(18, le(0, 4)), "BMP: bad dimensions 0x15"))
        add(Case("bmp width -20", bmp.with(18, le(-20, 4)), "BMP: bad dimensions -20x15"))
        add(Case("bmp height 0", bmp.with(22, le(0, 4)), "BMP: bad dimensions 20x0"))
        add(Case("bmp least height", bmp.with(22, le(Int.MIN_VALUE, 4)), "BMP: bad dimensions 20x-2147483648"))
        val gif = ImageKodec.encodeGif(picture)
        // A screen without a size takes the edge of the first frame, so that has none either.
        val frame = find(gif, 0x2C, 0, 0, 0, 0, 20, 0, 15, 0)
        add(Case("gif width 0", gif.with(6, le(0, 2)).with(frame + 5, le(0, 2)), "GIF: zero dimension 0x15"))
        add(Case("gif height 0", gif.with(8, le(0, 2)).with(frame + 7, le(0, 2)), "GIF: zero dimension 20x0"))
        val jpeg = ImageKodec.encodeJpeg(picture)
        val sof = find(jpeg, 0xFF, 0xC0)
        add(Case("jpeg width 0", jpeg.with(sof + 7, be(0, 2)), "JPEG: zero width"))
        add(Case("jpeg height 0", jpeg.with(sof + 5, be(0, 2)), "JPEG with its height deferred to a DNL marker is not supported"))
        add(Case("lossless jpeg depth 0", jpeg.with(sof + 1, byteArrayOf(0xC3.toByte())).with(sof + 4, be(0, 1)), "JPEG: bad lossless precision 0"))
        val tiff = ImageKodec.encodeTiff(picture)
        for ((tag, name) in listOf(256 to "width", 257 to "height", 258 to "depth")) {
            val entry = tiffEntry(tiff, tag)
            // One LONG for each: a depth is three SHORTs elsewhere in the file.
            for (v in if (tag == 258) listOf(0) else listOf(0, -1)) {
                add(Case("tiff $name $v", tiff.with(entry + 2, le(4, 2) + le(1, 4) + le(v, 4))))
            }
        }
        val png = ImageKodec.encodePng(picture)
        for ((at, name) in listOf(16 to "width", 20 to "height")) for (v in listOf(0, -1)) add(Case("png $name $v", png.with(at, be(v, 4))))
        for (depth in listOf(0, 3, 5, 9, 32, 255)) add(Case("png depth $depth", png.with(24, be(depth, 1))))
        for (type in listOf(1, 5, 7, 255)) add(Case("png colour type $type", png.with(25, be(type, 1))))
        val webp = hex(LOSSY_WEBP)
        add(Case("webp width 0", webp.with(26, le(0, 2))))
        add(Case("webp height 0", webp.with(28, le(0, 2))))
        val jp2 = ImageKodec.encodeJp2(picture)
        val siz = find(jp2, 0xFF, 0x4F, 0xFF, 0x51) + 4
        add(Case("jp2 width 0", jp2.with(siz + 4, be(0, 4))))
        add(Case("jp2 height 0", jp2.with(siz + 8, be(0, 4))))
    }

    private fun tooLarge(): List<Case> = buildList {
        val bmp = ImageKodec.encodeBmp(picture)
        add(Case("bmp width", bmp.with(18, le(Int.MAX_VALUE, 4)), "BMP: 2147483647x15 exceeds safety limits"))
        add(Case("bmp height", bmp.with(22, le(Int.MAX_VALUE, 4)), "BMP: 20x2147483647 exceeds safety limits"))
        add(Case("bmp top down", bmp.with(22, le(Int.MIN_VALUE + 1, 4)), "BMP: 20x2147483647 exceeds safety limits"))
        add(Case("bmp for its bytes", bmp.with(18, le(8000, 4) + le(8000, 4)), "BMP: 8000x8000 cannot come from ${bmp.size} bytes"))
        val gif = ImageKodec.encodeGif(picture)
        add(Case("gif", gif.with(6, le(-1, 4)), "GIF: 65535x65535 exceeds safety limits"))
        add(Case("gif for its bytes", gif.with(6, le(8000, 2) + le(8000, 2)), "GIF: 8000x8000 cannot come from ${gif.size} bytes"))
        val jpeg = ImageKodec.encodeJpeg(picture)
        val sof = find(jpeg, 0xFF, 0xC0)
        add(Case("jpeg", jpeg.with(sof + 5, be(-1, 4)), "JPEG: 65535x65535 exceeds safety limits"))
        add(Case("jpeg for its bytes", jpeg.with(sof + 5, be(8000, 2) + be(8000, 2)), "JPEG: 8000x8000 cannot come from ${jpeg.size} bytes"))
        val tiff = ImageKodec.encodeTiff(picture)
        for (tag in listOf(256, 257)) {
            add(Case("tiff $tag", tiff.with(tiffEntry(tiff, tag) + 2, le(4, 2) + le(1, 4) + le(Int.MAX_VALUE, 4))))
        }
        val png = ImageKodec.encodePng(picture)
        for (at in listOf(16, 20)) add(Case("png $at", png.with(at, be(Int.MAX_VALUE, 4))))
        val canvas = constantExtendedWebp(6, 4, listOf(argb(255, 1, 2, 3), argb(255, 4, 5, 6)), animated = true)
        val vp8x = find(canvas, 'V'.code, 'P'.code, '8'.code, 'X'.code)
        add(Case("webp canvas", canvas.with(vp8x + 12, ByteArray(6) { -1 }), "WebP: 16777216x16777216 exceeds safety limits"))
        val still = constantExtendedWebp(6, 4, listOf(argb(0x40, 1, 2, 3)), animated = false)
        add(Case("webp canvas of another size", still.with(vp8x + 12, le(6, 3)), "WebP: frame dimensions do not match the VP8L header"))
    }

    /** Where the entry of [tag] starts in the first directory of the little-endian [tiff]. */
    private fun tiffEntry(tiff: ByteArray, tag: Int): Int {
        fun u16(at: Int) = (tiff[at].toInt() and 255) or ((tiff[at + 1].toInt() and 255) shl 8)
        assertEquals('I'.code, tiff[0].toInt(), "a little-endian file")
        val ifd = u16(4) or (u16(6) shl 16)
        return (0 until u16(ifd)).map { ifd + 2 + it * 12 }.first { u16(it) == tag }
    }

    @Test
    fun aSizeThatNoImageHasIsAMalformedHeader() {
        for (case in impossible()) {
            val probed = assertFailsWith<ImageDecodeException>(case.name) { ImageKodec.probe(case.bytes) }
            assertFailsWith<ImageDecodeException>(case.name) { ImageKodec.framesThatFit(case.bytes) }
            assertFailsWith<ImageDecodeException>(case.name) { ImageKodec.framesThatFit(case.bytes, 4, 4) }
            val decoded = assertFailsWith<ImageDecodeException>(case.name) { ImageKodec.decode(case.bytes) }
            if (case.message != null) {
                assertEquals(case.message, probed.message, case.name)
                assertEquals(case.message, decoded.message, case.name)
            }
        }
    }

    @Test
    fun aSizePastTheLimitsIsNotDecodable() {
        for (case in tooLarge()) {
            val info = ImageKodec.probe(case.bytes)
            assertFalse(info.isDecodable, case.name)
            assertNotNull(info.unsupportedReason, case.name)
            assertTrue(info.width > 0 && info.height > 0, case.name)
            val decoded = assertFailsWith<ImageDecodeException>(case.name) { ImageKodec.decode(case.bytes) }
            if (case.message != null) {
                assertEquals(case.message, info.unsupportedReason, case.name)
                assertEquals(case.message, decoded.message, case.name)
            }
        }
    }

    /** A page of three samples a pixel over which decoders and probes read [fields] in place of the usual ones. */
    private fun tiffWith(vararg fields: TiffSamplesTest.Field, width: Int = 4, height: Int = 3, strip: ByteArray = ByteArray(36) { (it * 7).toByte() }): ByteArray {
        val files = TiffSamplesTest()
        val usual = listOf(
            files.long(256, width.toLong()), files.long(257, height.toLong()), files.short(258, 8, 8, 8), files.short(259, 1),
            files.short(262, 2), files.short(274, 6), files.short(277, 3), files.long(278, height.toLong()), files.short(284, 1), files.short(317, 1),
        )
        return files.tiff(usual.filter { u -> fields.none { it.tag == u.tag } } + fields, listOf(strip))
    }

    /** What stands for a field of one value: several, one of another type, or none, which leaves the default. */
    @Test
    fun theProbeReadsTheFieldsOfATiffAsADecodeDoes() {
        val plain = ImageKodec.decode(tiffWith())
        for ((tag, value) in listOf(256 to 4, 257 to 3, 258 to 8, 259 to 1, 262 to 2, 274 to 6, 277 to 3, 284 to 1, 317 to 1)) {
            for (type in listOf(3, 4)) for (count in listOf(1, 2, 3, 5)) {
                val name = "tag $tag, $count values of type $type"
                val file = tiffWith(TiffSamplesTest.Field(tag, type, LongArray(count) { value.toLong() }))
                assertContentEquals(plain.argb, ImageKodec.decode(file).argb, name)
                val info = ImageKodec.probe(file)
                assertTrue(info.isDecodable, name)
                assertEquals(listOf(4, 3, 8), listOf(info.width, info.height, info.bitDepth), name)
                assertEquals(Orientation.fromExif(6), info.orientation, name)
                assertEquals(3, ImageKodec.decode(file, applyOrientation = true).width, name)
            }
        }
        // One sample a pixel is the default, so a gray page may give no value at all.
        val none = TiffSamplesTest.Field(277, 3, LongArray(0))
        val gray = tiffWith(none, TiffSamplesTest().short(258, 8), TiffSamplesTest().short(262, 1), strip = ByteArray(12))
        assertEquals(4, ImageKodec.decode(gray).width)
        assertTrue(ImageKodec.probe(gray).isDecodable)
        // Text and floats are damage in a field the decoder reads. It does not read the orientation.
        for (tag in listOf(256, 257, 258, 259, 262, 274, 277, 284, 317)) for (type in listOf(2, 9)) {
            val file = tiffWith(TiffSamplesTest.Field(tag, type, longArrayOf(3)))
            if (tag == 274) {
                assertEquals(Orientation.Normal, ImageKodec.probe(file).orientation)
                assertContentEquals(plain.argb, ImageKodec.decode(file, applyOrientation = true).argb)
            } else {
                assertFailsWith<ImageDecodeException>("tag $tag of type $type") { ImageKodec.decode(file) }
                assertFailsWith<ImageDecodeException>("tag $tag of type $type") { ImageKodec.probe(file) }
            }
        }
        // A count past an Int in a field that nobody reads.
        val unread = tiffWith(TiffSamplesTest.Field(50000, 1, longArrayOf(1)))
        val counted = unread.with(tiffEntry(unread, 50000) + 4, le(-1, 4))
        assertContentEquals(plain.argb, ImageKodec.decode(counted).argb)
        assertTrue(ImageKodec.probe(counted).isDecodable)
    }

    /** Samples that the decoder lays out at 16 bits count at 16, and it refuses them before it reads a strip. */
    @Test
    fun aTiffCountsItsSamplesAsTheyAreLaidOut() {
        val files = TiffSamplesTest()
        val strip = ByteArray(50_000)
        fun page(bits: Int, compression: Int, format: Int = 1, planar: Int = 1) = tiffWith(
            files.short(258, bits, bits, bits), files.short(259, compression), files.short(339, format, format, format), files.short(284, planar),
            width = 15000, height = 13000, strip = strip,
        )
        for ((name, file) in listOf(
            "12-bit JPEG" to page(12, 7), "12-bit Deflate" to page(12, 8), "12-bit in planes" to page(12, 8, planar = 2),
            "3-bit LZW" to page(3, 5), "signed 8-bit" to page(8, 8, format = 2), "16-bit" to page(16, 8),
        )) {
            val message = "TIFF: sample buffer of 1170000000 bytes exceeds safety limits"
            assertEquals(message, ImageKodec.probe(file).unsupportedReason, name)
            assertEquals(message, assertFailsWith<ImageDecodeException>(name) { ImageKodec.decode(file) }.message, name)
        }
        assertTrue(ImageKodec.probe(page(8, 8)).isDecodable)
    }

    /** A page whose pixels take another number of samples than the first value says is refused by both, or by neither. */
    @Test
    fun theProbeCountsTheSamplesOfAPixelAsADecodeDoes() {
        for (count in listOf(0, 1, 2, 3, 5)) for (first in listOf(3, 122)) {
            val file = tiffWith(TiffSamplesTest.Field(277, 3, LongArray(count) { if (it == 0) first.toLong() else 3 }))
            val decodes = try { ImageKodec.decode(file); true } catch (_: ImageDecodeException) { false }
            assertEquals(decodes, ImageKodec.probeOrNull(file)?.isDecodable == true, "$count values, the first $first")
        }
    }

    /** The first frame of a GIF and the tiles of a TIFF are unpacked whole, whatever the size of the picture. */
    @Test
    fun aFrameOrATilePastTheLimitsIsNotDecodable() {
        val gif = ImageKodec.encodeGif(picture)
        val frame = find(gif, 0x2C, 0, 0, 0, 0, 20, 0, 15, 0)
        val files = TiffSamplesTest()
        fun tiled(w: Int, h: Int) = files.tiff(
            listOf(
                files.long(256, 4), files.long(257, 3), files.short(258, 8, 8, 8), files.short(259, 1), files.short(262, 2),
                files.short(277, 3), files.long(322, w.toLong()), files.long(323, h.toLong()),
            ),
            listOf(ByteArray(16 * 16 * 3)), tiled = true,
        )
        assertTrue(ImageKodec.probe(tiled(16, 16)).isDecodable)
        assertEquals(4, ImageKodec.decode(tiled(16, 16)).width)
        for ((message, file) in listOf(
            "GIF: frame 8000x8000 cannot come from ${gif.size} bytes" to gif.with(frame + 5, le(8000, 2) + le(8000, 2)),
            "GIF: empty frame rect" to gif.with(frame + 5, le(0, 2)),
            "TIFF: tile 16777232x16 too large" to tiled((1 shl 24) + 16, 16),
            "TIFF: bad tile size 16x0" to tiled(16, 0),
            "TIFF: a 8000x8000 tile cannot come from ${tiled(16, 16).size} bytes at 24 bits per pixel" to tiled(8000, 8000),
        )) {
            assertEquals(message, ImageKodec.probe(file).unsupportedReason)
            assertEquals(message, assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }.message)
        }
        // decode reads the first frame alone, so a later one past the limits leaves the file decodable.
        val later = gif.copyOf(gif.size - 1) + byteArrayOf(0x2C, 0, 0, 0, 0) + le(8000, 2) + le(8000, 2) + byteArrayOf(0, 2, 0, 0x3B)
        assertTrue(ImageKodec.probe(later).isDecodable)
        assertEquals(20, ImageKodec.decode(later).width)
    }

    @Test
    fun anAnimatedPngWithoutADepthIsMalformed() {
        val frame = KiteFrame(picture, 100, 10)
        val apng = ImageKodec.encodePng(KiteAnimation(20, 15, listOf(frame, frame), 0))
        assertEquals(2, ImageKodec.framesThatFit(apng))
        val broken = apng.with(24, be(0, 1))
        assertFailsWith<ImageDecodeException> { ImageKodec.probe(broken) }
        assertFailsWith<ImageDecodeException> { ImageKodec.framesThatFit(broken) }
        assertFailsWith<ImageDecodeException> { ImageKodec.framesThatFit(broken, 4, 4) }
    }

    @Test
    fun theProbeNeverPromisesASizeThatADecodeRefuses() {
        val files = listOf(
            "bmp" to ImageKodec.encodeBmp(picture),
            "gif" to ImageKodec.encodeGif(picture),
            "jpeg" to ImageKodec.encodeJpeg(picture),
            "tiff" to ImageKodec.encodeTiff(picture),
            "webp" to ImageKodec.encodeWebpLossless(picture),
            "lossy webp" to hex(LOSSY_WEBP),
            "extended webp" to constantExtendedWebp(6, 4, listOf(argb(0x40, 1, 2, 3)), animated = false),
            "jp2" to ImageKodec.encodeJp2(picture),
            "avif" to ImageKodec.encodeAvif(picture),
            "jxl" to ImageKodec.encodeJxl(picture),
            "jxr" to ImageKodec.encodeJxr(picture),
        )
        val wrong = ArrayList<String>()
        for ((name, file) in files) {
            for (at in 0 until minOf(file.size, 400)) for (value in listOf(0, 0x7F, 0xFF)) {
                val bytes = file.with(at, byteArrayOf(value.toByte()))
                val info = ImageKodec.probeOrNull(bytes) ?: continue
                if (info.width < 1 || info.height < 1) wrong += "$name byte $at = $value: probed as ${info.width}x${info.height}"
                if (!info.isDecodable) continue
                val pixels = info.width.toLong() * info.height
                if (pixels > 1L shl 28) wrong += "$name byte $at = $value: ${info.width}x${info.height} is past the ceiling"
                // A size that fits would only fill memory with a picture of the damaged file.
                if (pixels > 1L shl 22) continue
                val message = try {
                    ImageKodec.decode(bytes)
                    continue
                } catch (e: ImageDecodeException) {
                    e.message.orEmpty()
                }
                if (SIZE_WORDS.any { it in message }) wrong += "$name byte $at = $value: decodable, but $message"
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    private companion object {
        val SIZE_WORDS = listOf("dimension", "exceeds safety limits", "cannot come from", "pixel ceiling", "image size", "zero width", "dimensions do not match")

        /** A 16x16 lossy WebP of one colour, by libwebp. */
        const val LOSSY_WEBP = "52494646340000005745425056503820280000009001009d012a1000100002c04c25a00274ba00039800feed4ddebbc5a51affe7a67f5b7f1ff8c800"
    }
}
