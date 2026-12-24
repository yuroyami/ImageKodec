package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.key.Keyer
import coil3.map.Mapper
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import io.github.yuroyami.imagekodec.KiteBitmap
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KiteAsyncImageErrorTest {
    private fun renderError(stock: Boolean, explicitBlue: Boolean): Color {
        val context = PlatformContext.INSTANCE
        val loader = ImageLoader.Builder(context).build()
        val missing = File.createTempFile("imagekodec-missing", ".png")
        assertTrue(missing.delete())
        val red = KiteBitmap(1, 1, intArrayOf(0xffff0000.toInt())).toCoilImage(shareable = true)
        val request = ImageRequest.Builder(context).data(missing).error(red).build()
        val received = AtomicReference<ErrorResult>()
        try {
            ImageComposeScene(width = 64, height = 64) {
                val error = if (explicitBlue) ColorPainter(Color.Blue) else null
                if (stock) AsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp),
                    error = error, onError = { received.set(it.result) })
                else KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp),
                    error = error, onError = { received.set(it) })
            }.use { scene ->
                var time = 0L
                val deadline = System.nanoTime() + 10_000_000_000L
                while (received.get() == null && System.nanoTime() < deadline) {
                    scene.render(time)
                    time += 16_000_000
                    Thread.sleep(5)
                }
                assertNotNull(assertNotNull(received.get(), "request did not fail").image, "request error image")
                repeat(10) { scene.render(time); time += 16_000_000; Thread.sleep(5) }
                return scene.render(time).toComposeImageBitmap().toPixelMap()[32, 32]
            }
        } finally { loader.shutdown() }
    }

    @Test
    fun requestErrorImageRendersLikeStockAsyncImage() {
        for (stock in listOf(true, false)) {
            val pixel = renderError(stock, false)
            assertTrue(pixel.alpha > 0.9f && pixel.red > 0.9f && pixel.green < 0.1f && pixel.blue < 0.1f,
                "$stock: expected the request's red error image, got $pixel")
        }
    }

    @Test
    fun explicitErrorPainterOverridesTheRequestErrorImage() {
        for (stock in listOf(true, false)) {
            val pixel = renderError(stock, true)
            assertTrue(pixel.alpha > 0.9f && pixel.blue > 0.9f && pixel.red < 0.1f && pixel.green < 0.1f,
                "$stock: expected the explicit blue painter, got $pixel")
        }
    }

    private class Photo

    /** Loads a [Photo] with [components], and checks that the failure reaches `onError` once and draws `error`. */
    private fun assertReportsTheFailure(message: String, components: ComponentRegistry.Builder.() -> Unit) {
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE).components(components).build()
        val errors = CopyOnWriteArrayList<ErrorResult>()
        val model = Photo()
        try {
            ImageComposeScene(width = 64, height = 64) {
                KiteAsyncImage(model, null, imageLoader = loader, modifier = Modifier.size(64.dp),
                    error = ColorPainter(Color.Blue), onError = { errors += it })
            }.use { scene ->
                val deadline = System.nanoTime() + 10_000_000_000L
                while (errors.isEmpty() && System.nanoTime() < deadline) { scene.render(); Thread.sleep(5) }
                repeat(10) { scene.render(); Thread.sleep(5) }
                assertEquals(listOf<String?>(message), errors.map { it.throwable.message })
                assertTrue(scene.render().toComposeImageBitmap().toPixelMap()[32, 32].blue > 0.9f, "the error painter should draw")
            }
        } finally { loader.shutdown() }
    }

    @Test
    fun aMapperThatThrowsReachesOnError() = assertReportsTheFailure("mapper failed") {
        add(Mapper<Photo, String> { _, _ -> error("mapper failed") })
    }

    @Test
    fun aKeyerThatThrowsReachesOnError() = assertReportsTheFailure("keyer failed") {
        add(Keyer<Photo> { _, _ -> error("keyer failed") })
    }
}
