package io.github.yuroyami.imagekodec.compose

import androidx.compose.runtime.MonotonicFrameClock
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The player sleeps while a frame stays up (#197). A fake display clock ticks at a fixed
 * rate and the fake sleep moves it, so the test counts every display frame the player asks for.
 */
class PlaybackWakeTest {

    /** A display that ticks every [periodNanos] and counts the frames asked of it. */
    private class Display(val periodNanos: Long) : MonotonicFrameClock {
        var now = 0L
        var requests = 0

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            now = (now / periodNanos + 1) * periodNanos
            requests++
            return onFrame(now)
        }
    }

    /** [count] frames of 100 ms, played [plays] times. */
    private fun animation(count: Int, plays: Long) = KiteAnimation(
        8, 8, List(count) { KiteFrame(KiteBitmap(8, 8, IntArray(64) { it }), 100, 10) }, plays,
    )

    /** Plays [animation] on [display] and gives each change of frame as (time in ns, frame). */
    private fun playOn(display: Display, animation: KiteAnimation): List<Pair<Long, Int>> {
        val frames = KiteAnimationBitmaps(animation)
        runBlocking { frames.fill(animation.frames.size) }
        val changes = ArrayList<Pair<Long, Int>>()
        runBlocking(display + PlaybackDelay { millis -> display.now += millis * 1_000_000 }) {
            play(frames) { if (changes.lastOrNull()?.second != it) changes += display.now to it }
        }
        return changes
    }

    /** Each frame shows on the first display frame at or after the time it is due, as before #197. */
    private fun expected(display: Display, count: Int, plays: Long): List<Pair<Long, Int>> {
        val start = display.periodNanos
        fun firstTickFrom(t: Long) = (t + display.periodNanos - 1) / display.periodNanos * display.periodNanos
        val out = ArrayList<Pair<Long, Int>>()
        for (play in 0 until plays) for (frame in 0 until count) {
            // The clock starts on one display frame and the first frame draws on the next.
            val due = if (play == 0L && frame == 0) start + 1 else start + (play * count + frame) * 100_000_000L
            if (out.lastOrNull()?.second != frame) out += firstTickFrom(due) to frame
        }
        return out
    }

    private fun check(periodNanos: Long) {
        val count = 10
        val plays = 3L
        val display = Display(periodNanos)
        val changes = playOn(display, animation(count, plays))
        assertEquals(expected(Display(periodNanos), count, plays), changes, "frame changes at $periodNanos ns a frame")
        // Before #197 the player asked for every display frame: 3 s at 120 Hz is 360 of them, 12 a change.
        // Now it wakes a margin early and watches the last few display frames before each change.
        assertTrue(
            display.requests <= 4 * changes.size,
            "${display.requests} display frames for ${changes.size} frame changes at $periodNanos ns a frame",
        )
    }

    @Test
    fun at120HzEachFrameShowsOnTimeAndTheLoopSleepsBetween() = check(8_333_333)

    @Test
    fun at60HzEachFrameShowsOnTimeAndTheLoopSleepsBetween() = check(16_666_667)
}
