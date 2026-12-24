package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The frame checks of #199 on files too large for the other targets' test runs. */
class FrameLimitsJvmTest {

    @Test
    fun aScaledDecodeKeepsLongAnimationsThatTheFullDecodeRefuses() {
        // 300 frames of 1024 by 1024 decode 300 x 2^20 pixels, which 76,800 bytes allow at 4,096 pixels a byte.
        for ((w, h, frames, bytes) in listOf(Quad(1024, 1024, 300, 76_800), Quad(1920, 1080, 200, 101_250))) {
            val data = sparseGif(w, h, frames, bytes)
            assertFailsWith<ImageTooLargeException>("${w}x$h") { ImageKodec.decodeAnimation(data) }
            val scaled = ImageKodec.decodeAnimationDownscaledTo(data, 64, 36)
            assertEquals(frames, scaled.frames.size)
            assertEquals(frames, ImageKodec.framesThatFit(data, 64, 36))
            // One byte less is just over the work cap.
            val short = sparseGif(w, h, frames, bytes - 1)
            assertFailsWith<ImageTooLargeException>("${w}x$h short") { ImageKodec.decodeAnimationDownscaledTo(short, 64, 36) }
            assertTrue(ImageKodec.framesThatFit(short, 64, 36) < frames)
        }
    }

    private data class Quad(val w: Int, val h: Int, val frames: Int, val bytes: Int)

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    @Test
    fun aTurnedAnimationScalesAsTheFullDecodeDoes() {
        val w = 128
        val h = 64
        val frames = 12
        val source = KiteAnimation(w, h, (0 until frames).map { t ->
            KiteFrame(KiteBitmap(w, h, IntArray(w * h) { i -> if ((i / w + t + i % w / 16) % 8 < 4) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }), 50, 5)
        }, loopCount = 0)
        val data = ImageKodec.encodeAvif(source, HeifEncodeOptions(quality = 70, effort = 1, orientation = Orientation.Rotate90))
        assertEquals(Orientation.Rotate90, ImageKodec.probe(data).orientation)
        val upright = ImageKodec.decodeAnimation(data, applyOrientation = true)
        assertEquals(h to w, upright.width to upright.height)
        assertEquals(h to w, upright.frames[0].bitmap.width to upright.frames[0].bitmap.height)
        val expected = upright.downscaledTo(16, 32)
        val actual = ImageKodec.decodeAnimationDownscaledTo(data, 16, 32, applyOrientation = true)
        assertEquals(16 to 32, actual.width to actual.height)
        for (i in 0 until frames) assertTrue(expected.frames[i].bitmap.argb.contentEquals(actual.frames[i].bitmap.argb), "frame $i")
    }

    @Test
    fun aConvertedAnimationHoldsOneSetOfFrames() {
        val side = 256
        val frames = 30
        val source = KiteAnimation(side, side, (0 until frames).map { t ->
            KiteFrame(KiteBitmap(side, side, IntArray(side * side) { i -> if ((i / side + t) % 8 < 4) 0xFFC02040.toInt() else 0xFF2040C0.toInt() }), 50, 5)
        }, loopCount = 0)
        val data = ImageKodec.encodePng(source, PngEncodeOptions(), ImageMetadata(icc = ColorConversionTest().displayP3))
        // A decode allocates several sets of frames more until the JIT has compiled it, which can happen at any run on a
        // busy machine. So the two paths alternate, and the closest pair counts. The converted decode goes first: a
        // compilation between the two then only widens their difference, and cannot hide a second set.
        val pairs = List(6) {
            allocated { ImageKodec.decodeAnimation(data, colorTarget = ColorTarget.Srgb()) } to allocated { ImageKodec.decodeAnimation(data) }
        }
        val (converted, plain) = pairs.minBy { (converted, plain) -> converted - plain }
        val oneSet = frames.toLong() * side * side * 4
        // Before #199 the canvas was copied into a set of frames, then converted into a second set.
        assertTrue(converted - plain < oneSet / 2, "a converted decode allocated $converted bytes, a plain one $plain, for $oneSet bytes of frames")
    }
}
