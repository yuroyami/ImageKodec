package io.github.yuroyami.imagekodec.coil

import android.graphics.Bitmap
import android.graphics.Canvas
import coil3.BitmapImage
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The Android path of the Coil conversion (#90): a decoded bitmap becomes a Coil image of the
 * same size and pixels, opaque ones exact and semi-transparent ones within one level, and keeps
 * the shareable flag Coil caches by.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [29, 35])
class CoilImageAndroidTest {

    @Test
    fun an_animation_draws_its_first_frame_through_the_canvas_matrix() {
        val red = KiteBitmap(2, 2, IntArray(4) { 0xFFFF0000.toInt() })
        val blue = KiteBitmap(2, 2, IntArray(4) { 0xFF0000FF.toInt() })
        val image = KiteAnimationImage.Decoded(KiteAnimation(2, 2, listOf(KiteFrame(red, 100, 10), KiteFrame(blue, 100, 10)), 0))
        val target = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target)
        canvas.translate(3f, 4f)
        image.draw(canvas)
        for (y in 0 until 8) for (x in 0 until 8) {
            val expected = if (x in 3..4 && y in 4..5) 0xFFFF0000.toInt() else 0
            assertEquals(expected, target.getPixel(x, y), "pixel $x, $y")
        }
    }

    @Test
    fun a_bitmap_becomes_a_coil_image_of_the_same_pixels() {
        val px = intArrayOf(0xFFFF0000.toInt(), 0x80C86432.toInt(), 0xFF123456.toInt(), 0x00FFFFFF)
        for (shareable in listOf(true, false)) {
            val image = assertIs<BitmapImage>(KiteBitmap(2, 2, px).toCoilImage(shareable))
            assertEquals(shareable, image.shareable)
            assertEquals(2, image.width)
            assertEquals(2, image.height)
            val bitmap = image.bitmap
            for (i in px.indices) {
                val expected = px[i]
                val actual = bitmap.getPixel(i % 2, i / 2)
                assertEquals(expected ushr 24, actual ushr 24, "pixel $i alpha")
                when (expected ushr 24) {
                    0 -> {}
                    0xFF -> assertEquals(expected, actual, "pixel $i")
                    else -> for (shift in intArrayOf(16, 8, 0)) {
                        assertTrue(abs(((expected ushr shift) and 0xFF) - ((actual ushr shift) and 0xFF)) <= 1, "pixel $i channel $shift")
                    }
                }
            }
        }
    }
}
