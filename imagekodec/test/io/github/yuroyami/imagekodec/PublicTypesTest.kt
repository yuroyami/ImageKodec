package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Checks on the public value types that use sizes a caller supplies. */
class PublicTypesTest {

    @Test
    fun aBitmapWhoseSidesOverflowAnIntIsRejected() {
        // 65536 * 65536 wraps to 0 in an Int, so an empty array used to pass the check.
        assertFailsWith<IllegalArgumentException> { KiteBitmap(65536, 65536, IntArray(0)) }
        // 65537 * 65537 wraps to 131073, so an array of that size passed too.
        assertFailsWith<IllegalArgumentException> { KiteBitmap(65537, 65537, IntArray(131073)) }
    }

    @Test
    fun theDurationOfALongAnimationSaturatesInsteadOfWrappingNegative() {
        val bitmap = KiteBitmap(1, 1, IntArray(1))
        // A GIF can state 655.35 s for a frame, so 4000 frames pass Int.MAX_VALUE milliseconds.
        val long = KiteAnimation(1, 1, List(4000) { KiteFrame(bitmap, 655_350, 65_535) }, loopCount = 0)
        assertEquals(Int.MAX_VALUE, long.durationMillis)

        val short = KiteAnimation(1, 1, List(3) { KiteFrame(bitmap, 100, 10) }, loopCount = 0)
        assertEquals(300, short.durationMillis)
    }

    /** What the encoders, scaled and cropped each found later in their own way, or not at all (#236). */
    @Test
    fun anAnimationRefusesAFrameOfAnotherSizeOrANegativeDelay() {
        fun frame(w: Int, h: Int, delay: Int) = KiteFrame(KiteBitmap(w, h, IntArray(w * h)), delay, 0)
        fun refusal(vararg frames: KiteFrame) = assertFailsWith<IllegalArgumentException> { KiteAnimation(16, 16, frames.toList(), 0) }.message!!
        assertTrue("frame 0 is 8x8 " in refusal(frame(8, 8, -50)))
        assertTrue("frame 1 is 16x15 " in refusal(frame(16, 16, 0), frame(16, 15, 10)))
        assertTrue("frame 2 is 15x16 " in refusal(frame(16, 16, 0), frame(16, 16, 0), frame(15, 16, 10)))
        assertTrue("frame 1 has a delay of -50 ms" in refusal(frame(16, 16, 0), frame(16, 16, -50)))
        assertEquals(0, KiteAnimation(16, 16, listOf(frame(16, 16, 0)), 0).durationMillis)
    }

    @Test
    fun theListsOfACallerAreCopied() {
        val list = mutableListOf(KiteFrame(KiteBitmap(4, 4, IntArray(16)), 100, 10))
        val animation = KiteAnimation(4, 4, list, 0)
        val frame = list[0]
        list.clear()
        assertEquals(1, animation.frames.size)
        // The frame itself is the caller's, and so are its pixels.
        assertSame(frame, animation.frames[0])

        val ratios = mutableListOf(20.0, 10.0)
        val options = Jp2EncodeOptions(ratios = ratios)
        ratios[1] = 40.0
        assertEquals(listOf(20.0, 10.0), options.ratios)

        val qualities = mutableListOf(50, 60)
        val jxr = JxrEncodeOptions(tileQualities = qualities)
        qualities[0] = 500
        assertEquals(listOf(50, 60), jxr.tileQualities)
    }
}
