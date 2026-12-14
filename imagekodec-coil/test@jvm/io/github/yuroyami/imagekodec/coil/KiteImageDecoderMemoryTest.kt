package io.github.yuroyami.imagekodec.coil

import coil3.PlatformContext
import coil3.decode.ImageSource
import coil3.request.Options
import coil3.size.Size
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.downscaledTo
import java.lang.management.ManagementFactory
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A small slot decodes an animated GIF frame by frame, never all its frames at full size (#193). */
class KiteImageDecoderMemoryTest {

    private val context = PlatformContext.INSTANCE

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    @Test
    fun aSmallSlotNeverHoldsTheFullFrames() {
        val frames = 40
        val side = 256
        val gif = ImageKodec.encodeGif(KiteAnimation(side, side, (0 until frames).map { t ->
            KiteFrame(KiteBitmap(side, side, IntArray(side * side) { i -> if ((i / side + t) % 8 < 4) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }), 50, 5)
        }, loopCount = 0), dither = false)
        val fullFrames = frames.toLong() * side * side * 4
        // The decoder runs on this thread, where the JVM counts what it allocates.
        fun load() = runBlocking {
            KiteImageDecoder(ImageSource(Buffer().write(gif), FileSystem.SYSTEM), Options(context, size = Size(32, 32))).decode()
        }

        // Warm both paths, so class loading does not count.
        load()
        ImageKodec.decodeAnimation(gif).downscaledTo(32, 32)
        var image: KiteAnimationImage? = null
        val viaCoil = allocated { image = assertIs<KiteAnimationImage>(load().image) }
        val full = allocated { ImageKodec.decodeAnimation(gif).downscaledTo(32, 32) }

        assertEquals(32 to 32, image!!.width to image!!.height)
        assertEquals(frames, image!!.animation.frames.size)
        assertTrue(full - viaCoil > fullFrames * 9 / 10, "the decoder allocated $viaCoil bytes, a full decode $full")
    }
}
