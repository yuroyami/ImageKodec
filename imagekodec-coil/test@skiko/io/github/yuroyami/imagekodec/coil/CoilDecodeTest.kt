package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.asComposeImageBitmap
import coil3.BitmapImage
import coil3.PlatformContext
import coil3.decode.ImageSource
import coil3.request.Options
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.compose.toPixelBuffer
import kotlinx.coroutines.test.runTest
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A still and an animation through the Coil decoder on every Skiko platform; the JVM's tests check more (#240). */
class CoilDecodeTest {

    private val width = 37
    private val height = 19

    private fun picture(seed: Int) = KiteBitmap(width, height, IntArray(width * height) { 0xFF000000.toInt() or ((it + seed) * 7919 and 0xFFFFFF) })

    private suspend fun decoded(bytes: ByteArray) = Options(PlatformContext.INSTANCE).let {
        KiteImageDecoder(ImageSource(Buffer().write(bytes), it.fileSystem), it).decode().image
    }

    private fun assertHolds(expected: KiteBitmap, actual: PixelBuffer) {
        assertEquals(width to height, actual.width to actual.height)
        assertContentEquals(expected.argb, IntArray(width * height) { actual.argbAt(it % width, it / width) })
    }

    @Test
    fun aStillDecodesToItsPixels() = runTest {
        val still = assertIs<BitmapImage>(decoded(ImageKodec.encodePng(picture(0))))
        assertHolds(picture(0), still.bitmap.asComposeImageBitmap().toPixelBuffer())
    }

    @Test
    fun anAnimationDecodesToItsFrames() = runTest {
        val frames = List(3) { KiteFrame(picture(it * 1000), 40 + 30 * it, 4 + 3 * it) }
        val image = assertIs<KiteAnimationImage.Display>(decoded(ImageKodec.encodePng(KiteAnimation(width, height, frames, loopCount = 5))))
        assertEquals(listOf(40, 70, 100), image.delaysMillis)
        assertEquals(5L, image.loopCount)
        assertEquals(3, image.frameCount)
        frames.zip(image.frames).forEach { (frame, drawn) -> assertHolds(frame.bitmap, drawn.toPixelBuffer()) }
    }
}
