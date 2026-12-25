package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** A 2000 by 2000 file of each format stops at the third check, whatever decodes it (#227). */
class LargeCancellationTest {

    private class Stop : RuntimeException()

    @Test
    fun everyEntryPointStopsALargeFile() {
        val size = 2000
        val b = KiteBitmap(size, size, IntArray(size * size) { i -> argb(255, i % size / 8, i / size / 8, (i * 31 ushr 7) and 15) })
        val alpha = KiteBitmap(size, size, IntArray(size * size) { i -> (b.argb[i] and 0xFFFFFF) or ((i / size / 8) shl 24) })
        val files = listOf(
            "PNG" to ImageKodec.encodePng(b), "JPEG" to ImageKodec.encodeJpeg(b), "GIF" to ImageKodec.encodeGif(b),
            "BMP" to ImageKodec.encodeBmp(b), "TIFF" to ImageKodec.encodeTiff(b), "BigTIFF" to bigTiff(b),
            "JPEG 2000" to ImageKodec.encodeJp2(b),
            "WebP" to ImageKodec.encodeWebp(b, WebpEncodeOptions(lossless = true, effort = 1)),
            "lossy WebP" to ImageKodec.encodeWebp(b, WebpEncodeOptions(effort = 1)),
            "lossy WebP with alpha" to ImageKodec.encodeWebp(alpha, WebpEncodeOptions(effort = 1)),
            "AVIF" to ImageKodec.encodeAvif(b, HeifEncodeOptions(effort = 1)),
            "JPEG XL" to ImageKodec.encodeJxl(b, JxlEncodeOptions(effort = 1)), "JPEG XR" to ImageKodec.encodeJxr(b),
        )
        for ((format, data) in files) for ((name, decode) in decodeEntryPoints(200, 200)) {
            val stop = Stop()
            var calls = 0
            val thrown = assertFailsWith<Stop>("$format: $name") { decode(data) { if (++calls == 3) throw stop } }
            assertSame(stop, thrown, "$format: $name")
            assertEquals(3, calls, "$format: $name")
        }
    }

    /** [b] as an uncompressed RGB BigTIFF in strips of 64 rows. */
    private fun bigTiff(b: KiteBitmap): ByteArray {
        val strips = (0 until b.height step 64).map { y ->
            ByteArray(minOf(64, b.height - y) * b.width * 3) { i -> (b.argb[y * b.width + i / 3] ushr (16 - 8 * (i % 3))).toByte() }
        }
        val tags = mapOf(
            256 to listOf(b.width), 257 to listOf(b.height), 258 to listOf(8, 8, 8), 259 to listOf(1), 262 to listOf(2), 277 to listOf(3), 278 to listOf(64),
        )
        return tiffFile(TiffPage(tags, strips), big = true)
    }
}
