package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.ContentScale
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.oriented
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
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

    /** The probe gives the size of a damaged header as it stands, which is no size to decode at. */
    @OptIn(ExperimentalStdlibApi::class)
    @Test
    fun aSideOfZeroOrBelowIsADecodeError() {
        val files = mapOf(
            "JPEG of width 0" to "ffd8ffc0000b08001e000001011100ffd9".hexToByteArray(),
            "BMP of width -20" to ("424d3a000000000000003600000028000000ecffffff0f000000010018000000000004000000" + "00".repeat(20)).hexToByteArray(),
        )
        for ((name, data) in files) for (scale in listOf(ContentScale.Fit, ContentScale.Crop, ContentScale.None)) {
            for (box in listOf(1, 50)) {
                val e = assertFails(name) { decodeForDisplay(data, Int.MAX_VALUE, DrawBounds(box, box, scale)) {} }
                assertTrue(e is ImageDecodeException, "$name: $e")
            }
        }
        // A GIF with a screen of width 0 takes the width of its first frame, as the core decode does.
        val screenless = gif.copyOf().also { it[6] = 0; it[7] = 0 }
        val shown = decodeForDisplay(screenless, Int.MAX_VALUE, DrawBounds(50, 50, ContentScale.None)) {}
        assertEquals(ImageKodec.decode(screenless).width, shown.frames[0]?.width)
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
