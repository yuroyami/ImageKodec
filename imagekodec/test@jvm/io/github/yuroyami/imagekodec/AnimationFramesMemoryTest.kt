package io.github.yuroyami.imagekodec

import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertTrue

/** decodeAnimationFrames keeps no frame that it has handed out (#200). */
class AnimationFramesMemoryTest {

    private val source = KiteAnimation(64, 64, (0 until 12).map { t ->
        KiteFrame(KiteBitmap(64, 64, IntArray(64 * 64) { i -> 0xFF000000.toInt() or (i * (t + 1)) }), 50, 5)
    }, loopCount = 0)

    private fun held(frames: List<WeakReference<IntArray>>): Int {
        repeat(20) {
            System.gc()
            if (frames.count { it.get() != null } <= 1) return frames.count { it.get() != null }
            Thread.sleep(10)
        }
        return frames.count { it.get() != null }
    }

    @Test
    fun aFrameIsFreeOnceItIsHandedOut() {
        for ((name, data) in listOf(
            "GIF" to ImageKodec.encodeGif(source, GifEncodeOptions { dither = false }),
            "APNG" to ImageKodec.encodePng(source),
            "WebP" to ImageKodec.encodeWebp(source, WebpEncodeOptions(lossless = true)),
            "AVIF" to ImageKodec.encodeAvif(source, HeifEncodeOptions(lossless = true, effort = 1)),
            "JXL" to ImageKodec.encodeJxl(source, JxlEncodeOptions(lossless = true)),
        )) {
            for (scaled in listOf(false, true)) {
                val frames = ArrayList<WeakReference<IntArray>>()
                val onFrame: (KiteFrame) -> Unit = { frame ->
                    // Only the frame that is being handed out can still be in use.
                    frames += WeakReference(frame.bitmap.argb)
                    if (frames.size == source.frames.size) {
                        val held = held(frames)
                        assertTrue(held <= 1, "$name, scaled $scaled: $held of ${frames.size} frames are still held")
                    }
                }
                if (scaled) ImageKodec.decodeAnimationFrames(data, 32, 32, onFrame = onFrame) else ImageKodec.decodeAnimationFrames(data, onFrame = onFrame)
                assertTrue(frames.size == source.frames.size, "$name gave ${frames.size} frames")
            }
        }
    }
}
