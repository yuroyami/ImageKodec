package io.github.yuroyami.imagekodec.compose

import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.compose.toPixelBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** A decoded picture as an ImageBitmap and back, on every Skiko platform; the JVM's `ToImageBitmapTest` checks more (#240). */
class BitmapRoundTripTest {

    @Test
    fun anOpaquePictureComesBackAsItWas() {
        val pixels = IntArray(37 * 19) { 0xFF000000.toInt() or (it * 7919 and 0xFFFFFF) }
        val drawn = ImageKodec.decode(ImageKodec.encodePng(KiteBitmap(37, 19, pixels))).toImageBitmap()
        assertEquals(37 to 19, drawn.width to drawn.height)
        val back = drawn.toPixelBuffer()
        assertContentEquals(pixels, IntArray(pixels.size) { back.argbAt(it % 37, it / 37) })
    }
}
