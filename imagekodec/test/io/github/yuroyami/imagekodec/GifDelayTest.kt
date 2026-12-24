package io.github.yuroyami.imagekodec

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A GIF counts delays in hundredths of a second, and an animation of another format in milliseconds (#218). */
class GifDelayTest {

    private fun animation(frames: List<KiteFrame>) = KiteAnimation(4, 4, frames, 0)

    private fun bitmap(i: Int) = KiteBitmap(4, 4, IntArray(16) { argb(0xFF, it * i, i, 255 - it) })

    /** The delays in centiseconds that the GIF of frames of [millis] states, each frame with the rounded raw figure decoders give. */
    private fun written(millis: List<Int>, raw: (Int) -> Int = { (it + 5) / 10 }): List<Int> {
        val source = animation(millis.mapIndexed { i, d -> KiteFrame(bitmap(i), d, raw(d)) })
        return ImageKodec.decodeAnimation(ImageKodec.encodeGif(source)).frames.map { it.delayRawCentiseconds }
    }

    private fun rate(fps: Int, frames: Int = 60) =
        List(frames) { i -> ((i + 1) * 2000 + fps) / (2 * fps) - (i * 2000 + fps) / (2 * fps) }

    @Test
    fun aLoopKeepsItsLength() {
        for (fps in listOf(10, 12, 15, 24, 25, 30, 48, 50)) {
            val source = rate(fps)
            val delays = written(source)
            assertTrue(abs(delays.sum() * 10 - source.sum()) <= 10, "$fps fps: ${delays.sum() * 10} ms for ${source.sum()}")
            for ((i, d) in delays.withIndex()) assertTrue(abs(d * 10 - source[i]) < 10, "$fps fps, frame $i: $d cs for ${source[i]} ms")
        }
    }

    @Test
    fun aFrameTooShortForAGifTakesTheShortestDelayThatPlaysAsStated() {
        // 0 and 1 centisecond play as 100 ms, so 2 is the least.
        for (fps in listOf(60, 75, 90, 200)) assertEquals(List(60) { 2 }, written(rate(fps)), "$fps fps")
        assertEquals(listOf(2, 2), written(listOf(0, 0)))
    }

    @Test
    fun longerFramesTakeBackWhatShortOnesOverran() {
        // 14 ms can only be 20, and 26 ms may be 20 or 30.
        assertEquals(List(10) { 2 }, written(List(10) { if (it % 2 == 0) 14 else 26 }))
        // A frame never loses a whole centisecond of its own delay to that, however many went before it.
        assertEquals(List(50) { 2 } + 100, written(List(50) { 11 } + 1000))
        assertEquals(List(50) { 2 } + 2, written(List(50) { 11 } + 29))
    }

    @Test
    fun delayMillisDecides() {
        assertEquals(listOf(4, 4), written(listOf(40, 40)) { 100 })
        assertEquals(listOf(100, 20), written(listOf(1000, 200)) { 2 })
    }

    @Test
    fun aGifKeepsItsOwnDelays() {
        val stated = listOf(0, 1, 2, 3, 10, 0, 7, 1, 65535)
        val gif = GifFiles.gif(2, 2, stated.map { GifFiles.Frame(0, 0, 2, 2, intArrayOf(0, 1, 2, 3), delay = it) })
        val decoded = ImageKodec.decodeAnimation(gif)
        assertEquals(stated, decoded.frames.map { it.delayRawCentiseconds })
        val again = ImageKodec.decodeAnimation(ImageKodec.encodeGif(decoded))
        assertEquals(stated, again.frames.map { it.delayRawCentiseconds })
        assertEquals(decoded.durationMillis, again.durationMillis)
    }

    @Test
    fun aDelayPastTheFieldDoesNotRunOnIntoTheNextFrame() {
        assertEquals(listOf(65535, 5), written(listOf(Int.MAX_VALUE, 50)))
    }
}
