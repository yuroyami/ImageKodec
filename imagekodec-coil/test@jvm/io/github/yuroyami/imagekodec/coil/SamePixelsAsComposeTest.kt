package io.github.yuroyami.imagekodec.coil

import coil3.BitmapImage
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.compose.toImageBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.compose.toPixelBuffer
import io.github.yuroyami.kitecanvas.pixels.skia.toPixelBuffer
import io.github.yuroyami.kitecanvas.pixels.testkit.TestPattern
import io.github.yuroyami.kitecanvas.pixels.testkit.assertSamePixels
import kotlin.test.Test
import kotlin.test.assertIs

/** The Coil image and the Compose image of one decoded bitmap have the same pixels, alpha included. */
class SamePixelsAsComposeTest {

    @Test
    fun coilAndComposeGiveTheSamePixels() {
        val pattern = TestPattern.create(PixelLayout.ArgbInt, AlphaKind.Straight)
        val bitmap = KiteBitmap(pattern.width, pattern.height, pattern.ints)
        val fromCompose = bitmap.toImageBitmap().toPixelBuffer()
        val fromCoil = assertIs<BitmapImage>(bitmap.toCoilImage(shareable = true)).bitmap.toPixelBuffer()
        assertSamePixels(fromCompose, fromCoil)
    }
}
