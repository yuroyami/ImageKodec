package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** An image in the memory cache draws in the first frame (#191), also when it is smaller than its slot (#195). */
class KiteAsyncImageCacheTest {

    private val context = PlatformContext.INSTANCE

    private fun gif(side: Int): ByteArray {
        val red = KiteBitmap(side, side, IntArray(side * side) { 0xFFFF0000.toInt() })
        val blue = KiteBitmap(side, side, IntArray(side * side) { 0xFF0000FF.toInt() })
        return ImageKodec.encodeGif(KiteAnimation(side, side, listOf(KiteFrame(red, 1000, 100), KiteFrame(blue, 1000, 100)), 0))
    }

    private fun loader() = ImageLoader.Builder(context).components { add(KiteImageDecoder.Factory()) }.build()

    private fun ImageComposeScene.pixel(): Color = render().toComposeImageBitmap().toPixelMap()[32, 32]

    private fun ImageComposeScene.renderUntil(what: String, done: () -> Boolean) {
        repeat(2_000) {
            pixel()
            if (done()) return
            Thread.sleep(5)
        }
        fail("never saw $what")
    }

    /** Shows [model], hides it, shows it again, and returns the first pixel drawn after that. */
    private fun firstPixelOnReturn(model: Any, loader: ImageLoader, successes: MutableList<SuccessResult>): Color {
        var shown by mutableStateOf(true)
        return ImageComposeScene(width = 64, height = 64) {
            if (shown) KiteAsyncImage(model, null, imageLoader = loader, modifier = Modifier.size(64.dp), onSuccess = { successes += it })
        }.use { scene ->
            scene.renderUntil("the first load") { successes.size == 1 }
            assertTrue(scene.pixel().red > 0.5f, "the image never drew")
            shown = false
            scene.render()
            shown = true
            scene.pixel()
        }
    }

    @Test
    fun aCachedImageDrawsInItsFirstFrame() {
        // Larger than the slot, so the cached copy is sampled and Coil accepts it at any precision.
        val loader = loader()
        try {
            val model = ImageRequest.Builder(context).data(gif(128)).memoryCacheKey("cached").build()
            val pixel = firstPixelOnReturn(model, loader, CopyOnWriteArrayList())
            assertTrue(pixel.red > 0.5f && pixel.alpha > 0.5f, "the first frame after the return drew $pixel, not the cached image")
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun aCachedFileDrawsInItsFirstFrame() {
        // A file path has no explicit key, so the peek maps and keys it as Coil does.
        val file = File.createTempFile("kite-cached", ".gif").apply { writeBytes(gif(128)); deleteOnExit() }
        val loader = loader()
        try {
            val pixel = firstPixelOnReturn(file.absolutePath, loader, CopyOnWriteArrayList())
            assertTrue(pixel.red > 0.5f && pixel.alpha > 0.5f, "the first frame after the return drew $pixel, not the cached image")
        } finally {
            loader.shutdown()
            file.delete()
        }
    }

    @Test
    fun aSmallImageComesBackFromTheMemoryCache() {
        val loader = loader()
        val successes = CopyOnWriteArrayList<SuccessResult>()
        try {
            val model = ImageRequest.Builder(context).data(gif(8)).memoryCacheKey("small").build()
            var shown by mutableStateOf(true)
            ImageComposeScene(width = 64, height = 64) {
                if (shown) KiteAsyncImage(model, null, imageLoader = loader, modifier = Modifier.size(64.dp), onSuccess = { successes += it })
            }.use { scene ->
                scene.renderUntil("the first load") { successes.size == 1 }
                shown = false
                scene.render()
                shown = true
                scene.renderUntil("the second load") { successes.size == 2 }
            }
            assertEquals(DataSource.MEMORY_CACHE, successes[1].dataSource)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun aParentThatMeasuresIntrinsicsStillWorks() {
        val loader = loader()
        try {
            ImageComposeScene(width = 64, height = 64) {
                Row(Modifier.height(IntrinsicSize.Min)) {
                    KiteAsyncImage(gif(8), null, imageLoader = loader, modifier = Modifier.size(64.dp))
                }
            }.use { scene -> repeat(3) { scene.render() } }
        } finally {
            loader.shutdown()
        }
    }
}
