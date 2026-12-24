package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.GifFiles.Frame
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
