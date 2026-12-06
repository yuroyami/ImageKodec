package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.compose.toImageBitmap

/**
 * Skiko path (JVM, iOS, macOS, JS, WASM): KiteCanvas premultiplies the straight ARGB ints into
 * Skia's N32 raster in one pass, rounding as Skia does.
 */
public actual fun KiteBitmap.toImageBitmap(): ImageBitmap =
    PixelBuffer.ofInts(argb, width, height, AlphaKind.Straight).toImageBitmap()
