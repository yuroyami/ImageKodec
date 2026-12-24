package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import coil3.Canvas
import coil3.Image
import coil3.asImage
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.toAndroidBitmap

internal actual fun KiteBitmap.toCoilImage(shareable: Boolean): Image =
    PixelBuffer.ofInts(argb, width, height, AlphaKind.Straight).toAndroidBitmap().asImage(shareable)

internal actual fun ImageBitmap.drawer(): (Canvas) -> Unit {
    val bitmap = asAndroidBitmap()
    return { canvas -> canvas.drawBitmap(bitmap, 0f, 0f, null) }
}

// Coil checks a hardware bitmap against the request first, in internal code, so the peek leaves it to Coil.
internal actual fun Image.isPeekable(): Boolean =
    !(this is coil3.BitmapImage && android.os.Build.VERSION.SDK_INT >= 26 && bitmap.config == android.graphics.Bitmap.Config.HARDWARE)
