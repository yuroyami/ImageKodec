package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import coil3.Canvas
import coil3.Image
import coil3.asImage
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.skia.toSkiaBitmap

/** Skiko path (JVM, iOS, macOS, JS, WASM): the same premultiplied pixels as imagekodec-compose's toImageBitmap. */
internal actual fun KiteBitmap.toCoilImage(shareable: Boolean): Image =
    PixelBuffer.ofInts(argb, width, height, AlphaKind.Straight).toSkiaBitmap().asImage(shareable)

internal actual fun ImageBitmap.drawer(): (Canvas) -> Unit {
    val image = org.jetbrains.skia.Image.makeFromBitmap(asSkiaBitmap())
    return { canvas -> canvas.drawImage(image, 0f, 0f) }
}

internal actual fun Image.isPeekable(): Boolean = true
