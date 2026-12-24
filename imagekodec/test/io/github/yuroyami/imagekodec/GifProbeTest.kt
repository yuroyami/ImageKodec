package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.GifFiles.Frame
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What [ImageKodec.probe] says of a GIF, held to what the decoder gives. */
class GifProbeTest {

    private fun solid(w: Int, h: Int, x: Int = 0, y: Int = 0, disposal: Int = 0, transparent: Int = -1, index: Int = 1) =
        Frame(x, y, w, h, IntArray(w * h) { index }, disposal, transparent, delay = 5)

    private fun decodesClear(gif: ByteArray) = ImageKodec.decodeAnimation(gif).frames.any { it.bitmap.hasTransparency() }

    // --- alpha (#239) -----------------------------------------------------------

    @Test
    fun aFrameThatLeavesAPartOfTheScreenClearDeclaresAlpha() {
        for ((name, gif, clear) in listOf(
            Triple("4x4 on 4x4", GifFiles.gif(4, 4, listOf(solid(4, 4))), 0),
            Triple("4x4 on 8x8", GifFiles.gif(8, 8, listOf(solid(4, 4, 2, 2))), 48),
            Triple("4x4 on 8x4", GifFiles.gif(8, 4, listOf(solid(4, 4))), 16),
            Triple("past the edge", GifFiles.gif(4, 4, listOf(solid(9, 9, 1, 0))), 4),
        )) {
            assertEquals(clear, ImageKodec.decode(gif).argb.count { it == 0 }, name)
            assertEquals(clear > 0, ImageKodec.probe(gif).hasAlpha, name)
        }
    }

    @Test
    fun aDisposalThatClearsWhatTheNextFrameDoesNotCoverDeclaresAlpha() {
        val full = solid(6, 6)
        for ((name, frames, alpha) in listOf(
            Triple("kept", listOf(full, solid(2, 2, 1, 1)), false),
            Triple("cleared", listOf(solid(6, 6, disposal = 2), solid(2, 2, 1, 1)), true),
            Triple("cleared and covered", listOf(solid(6, 6, disposal = 2), full), false),
            Triple("a part cleared and covered", listOf(full, solid(2, 2, 1, 1, disposal = 2), solid(3, 3, 1, 0)), false),
            Triple("a part cleared", listOf(full, solid(3, 2, 1, 1, disposal = 2), solid(2, 3, 1, 1)), true),
            Triple("cleared after the last frame", listOf(solid(6, 6, disposal = 2)), false),
            Triple("a hole over the frame before", listOf(full, solid(6, 6, transparent = 1)), false),
            Triple("a hole over a cleared screen", listOf(solid(6, 6, disposal = 2), solid(6, 6, transparent = 1)), true),
            Triple("a hole in the first frame", listOf(solid(6, 6, transparent = 1), full), true),
            Triple("restored to the cleared screen", listOf(solid(6, 6, disposal = 3), solid(6, 5)), true),
        )) {
            val gif = GifFiles.gif(6, 6, frames)
            assertEquals(alpha, decodesClear(gif), "$name, decoded")
            assertEquals(alpha, ImageKodec.probe(gif).hasAlpha, name)
        }
    }

    @Test
    fun noFrameIsClearWhereTheProbeSaysOpaque() {
        val random = Random(239)
        var opaque = 0
        repeat(3000) { n ->
            // Half of the frames cover the screen, or few files would ever be opaque.
            val gif = GifFiles.gif(4, 3, List(1 + random.nextInt(4)) {
                val whole = random.nextBoolean()
                val x = if (whole) 0 else random.nextInt(4)
                val y = if (whole) 0 else random.nextInt(3)
                val w = if (whole) 4 else 1 + random.nextInt(5)
                val h = if (whole) 3 else 1 + random.nextInt(4)
                Frame(x, y, w, h, IntArray(w * h) { random.nextInt(4) }, random.nextInt(4), if (random.nextInt(3) == 0) 2 else -1, 3)
            })
            if (!ImageKodec.probe(gif).hasAlpha) {
                opaque++
                assertTrue(!decodesClear(gif), "file $n")
            }
        }
        assertTrue(opaque > 300, "only $opaque files probe as opaque")
    }

    // --- cut files (#300) -------------------------------------------------------

    @Test
    fun everyCutThatDecodesAlsoProbes() {
        val frames = List(4) { i -> KiteFrame(KiteBitmap(20, 20, IntArray(400) { p -> 0xFF000000.toInt() or ((p * 7919 * (i + 1)) and 0xFCFCFC) }), 100, 10) }
        val encoded = ImageKodec.encodeGif(KiteAnimation(20, 20, frames, 0))
        // A local colour table and an application extension between frames are headers a cut can fall in too.
        val end = 13 + 3 * 4
        val one = GifFiles.gif(3, 2, listOf(Frame(0, 0, 3, 2, intArrayOf(0, 1, 2, 3, 0, 1), delay = 4))).let { it.copyOfRange(end, it.size - 1) }
        val local = one.copyOf(17) + byteArrayOf(0x81.toByte()) + ByteArray(12) { (it * 20).toByte() } + one.copyOfRange(18, one.size)
        val loop = byteArrayOf(0x21, 0xFF.toByte(), 11) + "NETSCAPE2.0".encodeToByteArray() + byteArrayOf(3, 1, 2, 0, 0)
        val mixed = GifFiles.gif(3, 2, emptyList()).copyOf(end) + one + loop + local + one + byteArrayOf(0x3B)
        assertEquals(3, ImageKodec.decodeAnimation(mixed).frames.size)
        for ((name, gif) in listOf("encoded" to encoded, "mixed" to mixed)) {
            val whole = ImageKodec.probe(gif)
            var read = 0
            for (n in 13 until gif.size) {
                val cut = gif.copyOf(n)
                val bitmap = try { ImageKodec.decode(cut) } catch (_: ImageDecodeException) { continue }
                read++
                val info = ImageKodec.probe(cut)
                assertEquals(bitmap.width, info.width, "$name cut at $n")
                assertTrue(info.frameCount in 1..whole.frameCount, "$name cut at $n: ${info.frameCount} frames")
            }
            assertTrue(read > gif.size / 4, "$name: decode reads $read cuts of ${gif.size}")
        }
    }

    @Test
    fun aCutBeforeTheFirstFrameHeaderIsCompleteStillThrows() {
        val gif = GifFiles.gif(3, 2, listOf(Frame(0, 0, 3, 2, intArrayOf(0, 1, 2, 3, 0, 1), delay = 4)))
        // Inside the screen descriptor, the colour table, the graphic control and the image descriptor.
        for (n in listOf(8, 12, 20, 27, 34, 42)) assertFailsWith<ImageDecodeException>("cut at $n") { ImageKodec.probe(gif.copyOf(n)) }
        assertEquals(1, ImageKodec.probe(gif.copyOf(gif.size - 4)).frameCount)
    }

    // --- the ICC profile (#311) -------------------------------------------------

    @Test
    fun theFirstProfileIsKept() {
        fun profile(size: Int, seed: Int) = ByteArray(size) { (it * seed + (it shr 8)).toByte() }
        fun extension(name: String, data: ByteArray) = byteArrayOf(0x21, 0xFF.toByte(), 11) + name.encodeToByteArray() + GifFiles.subBlocks(data)
        val gif = GifFiles.gif(4, 4, listOf(solid(4, 4)))
        val at = 13 + 3 * 4
        for (size in listOf(1, 255, 256, 3000)) {
            val first = profile(size, 7)
            val file = gif.copyOf(at) + extension("ICCRGBG1012", first) + extension("ICCRGBG1012", profile(900, 11)) + gif.copyOfRange(at, gif.size)
            assertContentEquals(first, ImageKodec.probe(file).colorProfile?.icc, "$size bytes")
            assertContentEquals(first, ImageKodec.readMetadata(file).icc, "$size bytes, metadata")
        }
    }
}
