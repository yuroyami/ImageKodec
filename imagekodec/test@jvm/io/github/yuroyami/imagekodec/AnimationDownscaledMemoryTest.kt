package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * An animation scaled while it decodes never copies its frames at full size (#193). The JVM counts
 * the bytes each thread allocates, so the test compares the two paths over the same file.
 */
class AnimationDownscaledMemoryTest {

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    private val frames = 40
    private val side = 256

    private val source = KiteAnimation(side, side, (0 until frames).map { t ->
        KiteFrame(KiteBitmap(side, side, IntArray(side * side) { i -> if ((i / side + t) % 8 < 4) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }), 50, 5)
    }, loopCount = 0)

    @Test
    fun scalingWhileDecodingSavesTheFullFrames() {
        val fullFrames = frames.toLong() * side * side * 4
        for ((name, data) in listOf(
            "GIF" to ImageKodec.encodeGif(source, GifEncodeOptions { dither = false }),
            "APNG" to ImageKodec.encodePng(source),
            "WebP" to ImageKodec.encodeWebp(source, WebpEncodeOptions(lossless = true)),
        )) {
            // Warm both paths, so class loading does not count.
            ImageKodec.decodeAnimationDownscaledTo(data, 32, 32)
            ImageKodec.decodeAnimation(data).downscaledTo(32, 32)
            val scaled = allocated { ImageKodec.decodeAnimationDownscaledTo(data, 32, 32) }
            val full = allocated { ImageKodec.decodeAnimation(data).downscaledTo(32, 32) }
            assertTrue(full >= fullFrames, "$name: the full path allocated $full bytes, under its $fullFrames bytes of frames")
            // A decoder's own buffers for one frame come and go in both paths; the full frames do not.
            assertTrue(full - scaled > fullFrames * 9 / 10, "$name: scaling while decoding allocated $scaled bytes, the full path $full")
        }
    }
}
