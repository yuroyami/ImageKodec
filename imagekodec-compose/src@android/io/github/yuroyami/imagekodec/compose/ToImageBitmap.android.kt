package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.compose.toImageBitmap

/** Android path: KiteCanvas copies the straight ARGB ints into an `android.graphics.Bitmap`. */
public actual fun KiteBitmap.toImageBitmap(): ImageBitmap =
    PixelBuffer.ofInts(argb, width, height, AlphaKind.Straight).toImageBitmap()
