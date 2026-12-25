package io.github.yuroyami.imagekodec.coil

import coil3.PlatformContext
import coil3.decode.ImageSource
import coil3.request.Options
import coil3.size.Size
import io.github.yuroyami.imagekodec.GifEncodeOptions
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.ImageTooLargeException
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.compose.toImageBitmap
import io.github.yuroyami.imagekodec.downscaledTo
import java.lang.management.ManagementFactory
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        }, loopCount = 0), GifEncodeOptions { dither = false })
        val fullFrames = frames.toLong() * side * side * 4
        // The decoder runs on this thread, where the JVM counts what it allocates.
        fun load() = runBlocking {
            KiteImageDecoder(ImageSource(Buffer().write(gif), FileSystem.SYSTEM), Options(context, size = Size(32, 32))).decode()
        }

        // Warm both paths, so class loading does not count.
        load()
        fun loadInFull() = ImageKodec.decodeAnimation(gif).downscaledTo(32, 32).frames.map { it.bitmap.toImageBitmap() }
        loadInFull()
        var image: KiteAnimationImage.Display? = null
        val viaCoil = allocated { image = assertIs<KiteAnimationImage.Display>(load().image) }
        val full = allocated { loadInFull() }

        assertEquals(32 to 32, image!!.width to image!!.height)
        assertEquals(frames, image!!.frames.size)
        assertTrue(full - viaCoil > fullFrames * 9 / 10, "the decoder allocated $viaCoil bytes, a full decode $full")
    }

    @Test
    fun aSmallSlotPlaysAnAnimationThatIsTooLongToKeepAtFullSize() {
        // 300 one-pixel frames on a 1024 by 1024 screen, padded to the 76,800 bytes their decode work needs.
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
        val frame = byteArrayOf(0x2C) + le16(0) + le16(0) + le16(1) + le16(1) + byteArrayOf(0, 2, 2, 0x44, 0x01, 0)
        val head = "GIF89a".encodeToByteArray() + le16(1024) + le16(1024) + byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 0, -1, -1, -1)
        val frames = ByteArray(300 * frame.size) { frame[it % frame.size] }
        val padding = 76_800 - head.size - frames.size - 1
        val comment = byteArrayOf(0x21, 0xFE.toByte()) + (0 until padding - 3 - (padding + 251) / 256).chunked(255).flatMap { block ->
            listOf(block.size.toByte()) + List(block.size) { 'x'.code.toByte() }
        }.toByteArray() + byteArrayOf(0)
        val gif = head + comment + frames + byteArrayOf(0x3B)
        assertEquals(76_800, gif.size)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(gif) }
        val image = runBlocking {
            KiteImageDecoder(ImageSource(Buffer().write(gif), FileSystem.SYSTEM), Options(context, size = Size(64, 64))).decode()
        }.image
        assertEquals(300, assertIs<KiteAnimationImage.Display>(image).frames.size)
    }
}
