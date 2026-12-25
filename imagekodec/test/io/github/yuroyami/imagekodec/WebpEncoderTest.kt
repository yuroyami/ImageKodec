package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.imagekodec.codec.Vp8lEncoder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The lossless WebP writer (#12): every image reads back exactly, through every path the encoder can choose. */
class WebpEncoderTest {

    private fun roundTrip(name: String, b: KiteBitmap): ByteArray {
        val data = ImageKodec.encodeWebpLossless(b)
        assertEquals(ImageFormat.WEBP, ImageKodec.detect(data), name)
        assertContentEquals(b.argb, ImageKodec.decode(data).argb, name)
        assertEquals(b.width to b.height, ImageKodec.probe(data).let { it.width to it.height }, name)
        return data
    }

    private fun photo(w: Int, h: Int, alpha: Boolean): KiteBitmap {
        var state = 0x2545F491
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
            val n = state and 7
            argb(
                if (alpha) (x * 5 + y * 3 + n) and 0xFF else 0xFF,
                (x * 255 / maxOf(1, w - 1) + n) and 0xFF, (y * 255 / maxOf(1, h - 1) + n) and 0xFF, ((x + y) * 2 + n) and 0xFF,
            )
        })
    }

    @Test
    fun photographsReadBackExactly() {
        roundTrip("opaque", photo(97, 61, alpha = false))
        roundTrip("alpha", photo(64, 80, alpha = true))
        roundTrip("wide", photo(700, 3, alpha = false))
        roundTrip("tall", photo(2, 300, alpha = true))
    }

    @Test
    fun palettesOfEverySizeReadBackExactly() {
        for (colors in listOf(1, 2, 3, 4, 5, 16, 17, 200, 256)) {
            val w = 37
            val h = 21
            val b = KiteBitmap(w, h, IntArray(w * h) { i ->
                val c = ((i % w) / 3 + (i / w) * 7) % colors
                argb(if (c % 3 == 0) 0x80 else 0xFF, c * 37 and 0xFF, c * 91 and 0xFF, c * 13 and 0xFF)
            })
            roundTrip("$colors colours", b)
        }
    }

    @Test
    fun tinyAndRepetitiveImagesReadBackExactly() {
        roundTrip("one pixel", KiteBitmap(1, 1, intArrayOf(argb(0x12, 0x34, 0x56, 0x78))))
        roundTrip("one row", KiteBitmap(5, 1, IntArray(5) { argb(0xFF, it * 50, 0, 0) }))
        roundTrip("one column", KiteBitmap(1, 9, IntArray(9) { argb(0xFF, 0, it * 20, 0) }))
        val flat = roundTrip("flat", KiteBitmap(300, 200, IntArray(300 * 200) { argb(0xFF, 10, 20, 30) }))
        assertTrue(flat.size < 100, "a flat image took ${flat.size} bytes")
        // Long runs and repeats far apart exercise copies at every distance code.
        val tile = photo(64, 1, alpha = false).argb
        roundTrip("repeating rows", KiteBitmap(64, 300, IntArray(64 * 300) { i -> tile[(i + (i / 64) * 3) % 64] }))
    }

    @Test
    fun aDetailedImageIsSmallerThanItsPng() {
        val b = photo(200, 150, alpha = false)
        assertTrue(roundTrip("detailed", b).size < ImageKodec.encodePng(b).size)
    }

    @Test
    fun aSideBeyondWebpsLimitIsRefused() {
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeWebpLossless(KiteBitmap(16385, 1, IntArray(16385))) }
    }

    /** The file stores the entropy image's tile size less 2 in three bits (#292). */
    @Test
    fun theTileSizeOfTheEntropyImageFitsItsField() {
        assertEquals(listOf(9), Vp8lEncoder.metaBitsFor(16384, 4097))
        assertEquals(listOf(9), Vp8lEncoder.metaBitsFor(16384, 16384))
        assertEquals(listOf(9), Vp8lEncoder.metaBitsFor(10241, 6145))
        assertEquals(listOf(8, 9), Vp8lEncoder.metaBitsFor(10240, 6144))
        assertEquals(listOf(3), Vp8lEncoder.metaBitsFor(9, 3))
        assertEquals(emptyList(), Vp8lEncoder.metaBitsFor(8, 8))
    }

    @Test
    fun aValueThatDoesNotFitItsBitsIsNotWritten() {
        val out = Vp8lEncoder.BitWriter()
        out.write(7, 3)
        out.write(0, 0)
        assertFailsWith<IllegalStateException> { out.write(8, 3) }
        assertFailsWith<IllegalStateException> { out.write(1, 0) }
        assertEquals(3L, out.bitCount)
    }

    /** Bars, a grid and repeated marks: flat areas and long copies, in few colours. */
    private fun drawing(w: Int, h: Int): KiteBitmap = KiteBitmap(w, h, IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        when {
            y % 20 in 4..12 && (x * 7 + y % 20 * 3) % 11 < 4 -> argb(0xFF, 20 + x / 9 % 12 * 9, 30, 60)
            y > h / 2 && x % 50 in 8..41 -> argb(0xFF, 200, x / 50 * 20, 90)
            else -> argb(0xFF, 250, 250, 245)
        }
    })

    /** The estimate picks among the transforms past 16384 pixels, so each kind of picture has more than that (#294). */
    private val larger = listOf(
        "photo" to photo(200, 150, alpha = false),
        "photo with alpha" to photo(180, 121, alpha = true),
        "drawing" to drawing(300, 160),
        "smooth palette" to KiteBitmap(256, 90, IntArray(256 * 90) { i -> argb(0xFF, 0, (i % 256 + i / 256) / 2, 40) }),
        "two colours" to KiteBitmap(203, 131, IntArray(203 * 131) { i -> argb(0xFF, 0, 0, if (i * 31 % 7 < 3) 255 else 0) }),
        "noise" to photo(200, 150, alpha = false).let { b -> KiteBitmap(200, 150, IntArray(30000) { b.argb[it] * 0x1e35a7bd or (0xFF shl 24) }) },
    )

    @Test
    fun everyEffortReadsBackExactly() {
        for ((name, b) in larger) {
            val sizes = (1..3).map { effort ->
                val data = ImageKodec.encodeWebp(b, WebpEncodeOptions(lossless = true, effort = effort))
                assertContentEquals(b.argb, ImageKodec.decode(data).argb, "$name at effort $effort")
                data.size
            }
            // Longer hash chains now and then lead the greedy matcher to a slightly larger file.
            assertTrue(sizes[2] * 100L <= sizes[1] * 102L, "$name: effort 3 is larger than effort 2, $sizes")
            // Only in the drawing are there copies that the short chains of effort 2 miss.
            if (name != "drawing") assertTrue(sizes[1] * 100L <= sizes[2] * 105L, "$name: the estimate costs too much, $sizes")
        }
    }

    /** The estimates and costs are whole numbers, so no target rounds its way to another choice. */
    @Test
    fun theOutputIsTheSameOnEveryTarget() {
        val hashes = larger.map { (_, b) ->
            Crc32.of(ImageKodec.encodeWebp(b, WebpEncodeOptions(lossless = true, effort = 1)) + ImageKodec.encodeWebpLossless(b)).toString(16)
        }
        assertEquals(listOf("ba7a3169", "95be8129", "4f82de67", "c11788f7", "a15be266", "2d3721ed"), hashes)
    }

    @Test
    fun theCheckRunsDuringALosslessEncode() {
        class Stop : RuntimeException()
        val b = photo(300, 260, alpha = true)
        for (options in listOf(WebpEncodeOptions(lossless = true), WebpEncodeOptions(lossless = true, effort = 3))) {
            var calls = 0
            ImageKodec.encodeWebp(b, options, cancellationCheck = { calls++ })
            assertTrue(calls > 30, "$calls checks")
            val stopAt = calls / 2
            calls = 0
            assertFailsWith<Stop> { ImageKodec.encodeWebp(b, options, cancellationCheck = { if (++calls == stopAt) throw Stop() }) }
            assertEquals(stopAt, calls)
        }
    }
}
