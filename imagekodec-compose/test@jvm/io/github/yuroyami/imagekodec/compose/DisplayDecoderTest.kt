package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.oriented
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [KiteImage] decodes an animation at the size of its slot, as it does a still (#196). */
class DisplayDecoderTest {

    private val gif = ImageKodec.encodeGif(
        KiteAnimation(96, 96, List(3) { t ->
            KiteFrame(KiteBitmap(96, 96, IntArray(96 * 96) { if (t % 2 == 0) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() }), 100, 10)
        }, loopCount = 0),
    )

    @Test
    fun anAnimationInASmallSlotDecodesEachFrameAtTheSlotSize() {
        val shown = decodeForDisplay(gif, Int.MAX_VALUE, DrawBounds(32, 32, ContentScale.Fit)) {}
        assertTrue(shown.reduced, "the frames should be smaller than the image")
        assertEquals(3, shown.frames.frameCount)
        assertEquals(32 to 32, shown.frames.width to shown.frames.height)
        assertEquals(3, shown.frames.ready, "every frame is ready to draw")
        for (i in 0 until 3) assertEquals(32 to 32, shown.frames[i]?.let { it.width to it.height })
        // The scaled frames keep their colours.
        assertEquals(Color.Blue, shown.frames[1]!!.toPixelMap()[16, 16])
    }

    @Test
    fun anAnimationInALargeSlotDecodesAtFullSize() {
        val shown = decodeForDisplay(gif, Int.MAX_VALUE, DrawBounds(200, 200, ContentScale.Fit)) {}
        assertFalse(shown.reduced)
        assertEquals(96 to 96, shown.frames.width to shown.frames.height)
    }

    @Test
    fun aPinnedAnimationInASmallSlotDecodesOneScaledFrame() {
        val shown = decodeForDisplay(gif, 1, DrawBounds(32, 32, ContentScale.Fit)) {}
        assertTrue(shown.reduced)
        assertEquals(1, shown.frames.frameCount)
        assertEquals(32, shown.frames[0]?.width)
    }

    /** An EXIF block that holds only the orientation [value] (#213). */
    private fun tagged(value: Int) = ImageMetadata(
        exif = "II".encodeToByteArray() + byteArrayOf(42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, value.toByte(), 0, 0, 0, 0, 0, 0, 0),
    )

    @Test
    fun aTaggedPngOrWebpIsTurnedOnce() {
        val picture = KiteBitmap(40, 20, IntArray(800) { (0xFF shl 24) or (it * 0x050B07 and 0xFFFFFF) })
        val upright = picture.oriented(Orientation.Rotate90)
        for ((name, bytes) in listOf(
            "PNG" to ImageKodec.encodePng(picture, tagged(6)),
            "WebP" to ImageKodec.encodeWebpLossless(picture, tagged(6)),
            "upright PNG" to ImageKodec.encodePng(upright, tagged(6).upright()),
            "upright WebP" to ImageKodec.encodeWebpLossless(upright, tagged(6).upright()),
        )) {
            val shown = decodeForDisplay(bytes, Int.MAX_VALUE, DrawBounds(200, 200, ContentScale.Fit)) {}
            assertEquals(20 to 40, shown.frames.width to shown.frames.height, name)
            val pixels = shown.frames[0]!!.toPixelMap()
            for ((x, y) in listOf(0 to 0, 19 to 0, 0 to 39, 7 to 23)) assertEquals(Color(upright[x, y]), pixels[x, y], "$name at $x, $y")
        }
    }
}
