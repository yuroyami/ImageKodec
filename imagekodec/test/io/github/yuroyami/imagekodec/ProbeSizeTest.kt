package io.github.yuroyami.imagekodec

import kotlin.test.Test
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
            "webp" to ImageKodec.encodeWebp(picture),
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
