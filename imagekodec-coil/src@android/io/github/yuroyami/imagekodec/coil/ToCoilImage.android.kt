package io.github.yuroyami.imagekodec.coil

import coil3.Image
import coil3.asImage
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.toAndroidBitmap

internal actual fun KiteBitmap.toCoilImage(shareable: Boolean): Image =
    PixelBuffer.ofInts(argb, width, height, AlphaKind.Straight).toAndroidBitmap().asImage(shareable)
