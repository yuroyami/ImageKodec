package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteBitmap
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** The placeholder of a request draws while it loads, unless the composable has its own (#222). */
class KiteAsyncImagePlaceholderTest {

    private val context = PlatformContext.INSTANCE

    private fun solid(color: Int) = KiteBitmap(8, 8, IntArray(64) { color })

    private val red = solid(0xFFFF0000.toInt()).toCoilImage(shareable = true)

    private fun ImageComposeScene.pixel(): Color = render().toComposeImageBitmap().toPixelMap()[32, 32]

    /** The pixel drawn while a green image loads. Checks that the image follows. */
    private fun pixelWhileLoading(
        placeholder: Painter? = null,
        loaderOptions: ImageLoader.Builder.() -> Unit = {},
        options: ImageRequest.Builder.(ImageLoader) -> Unit = {},
    ): Color {
        val hold = CompletableDeferred<Unit>()
        val loader = ImageLoader.Builder(context).components {
            add(Interceptor { chain -> hold.await(); chain.proceed() })
            add(KiteImageDecoder.Factory())
        }.apply(loaderOptions).build()
        val request = ImageRequest.Builder(context).data(ImageKodec.encodePng(solid(0xFF00FF00.toInt())))
            .apply { options(loader) }.build()
        try {
            ImageComposeScene(width = 64, height = 64) {
                KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp), placeholder = placeholder)
            }.use { scene ->
                repeat(3) { scene.pixel() }
                val loading = scene.pixel()
                hold.complete(Unit)
                repeat(2_000) {
                    if (scene.pixel() == Color.Green) return loading
                    Thread.sleep(5)
                }
                fail("never saw the image")
            }
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun thePlaceholderOfTheRequestDrawsWhileItLoads() {
        assertEquals(Color.Red, pixelWhileLoading { placeholder(red) })
    }

    @Test
    fun thePlaceholderOfTheLoaderDrawsWhileItLoads() {
        assertEquals(Color.Red, pixelWhileLoading(loaderOptions = { placeholder(red) }))
    }

    @Test
    fun aCachedPlaceholderDrawsBeforeThePlaceholderOfTheRequest() {
        val blue = solid(0xFF0000FF.toInt()).toCoilImage(shareable = true)
        assertEquals(Color.Red, pixelWhileLoading { loader ->
            loader.memoryCache!![MemoryCache.Key("thumbnail")] = MemoryCache.Value(red)
            placeholderMemoryCacheKey("thumbnail").placeholder(blue)
        })
    }

    @Test
    fun thePlaceholderOfTheComposableWins() {
        assertEquals(Color.Blue, pixelWhileLoading(ColorPainter(Color.Blue)) { placeholder(red) })
    }

    @Test
    fun aPlaceholderThatThrowsLeavesTheImageToLoad() {
        // Coil asks the factory only when the request has a target, so the request itself goes on.
        assertEquals(Color.Transparent, pixelWhileLoading { placeholder { error("no placeholder") } })
    }
}
