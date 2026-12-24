package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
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
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteBitmap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** A request built again in composition, with a new listener each time, is the same model (#216). */
class KiteAsyncImageModelTest {

    private val context = PlatformContext.INSTANCE
    private val started = AtomicInteger()

    private fun png(color: Int) = ImageKodec.encodePng(KiteBitmap(8, 8, IntArray(64) { color }))
    private val red = png(0xFFFF0000.toInt())
    private val blue = png(0xFF0000FF.toInt())

    // Without a memory cache, so that no cached image hides a second load.
    private fun loader(hold: CompletableDeferred<Unit>? = null) = ImageLoader.Builder(context)
        .components {
            if (hold != null) add(Interceptor { chain -> hold.await(); chain.proceed() })
            add(KiteImageDecoder.Factory())
        }
        .memoryCachePolicy(CachePolicy.DISABLED)
        .eventListener(object : EventListener() {
            override fun onStart(request: ImageRequest) {
                started.incrementAndGet()
            }
        })
        .build()

    private fun ImageComposeScene.pixel(): Color = render().toComposeImageBitmap().toPixelMap()[32, 32]

    private fun ImageComposeScene.renderUntil(what: String, done: (Color) -> Boolean) {
        repeat(2_000) {
            if (done(pixel())) return
            Thread.sleep(5)
        }
        fail("never saw $what")
    }

    @Test
    fun aListenerThatChangesStateStartsOneRequest() {
        val loader = loader()
        var count by mutableStateOf(0)
        try {
            ImageComposeScene(width = 64, height = 64) {
                val request = ImageRequest.Builder(context).data(red).listener(onSuccess = { _, _ -> count++ }).build()
                Box(Modifier.size(64.dp)) {
                    if (count >= 0) KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.fillMaxSize())
                }
            }.use { scene ->
                scene.renderUntil("the image") { it.red > 0.5f }
                repeat(50) { scene.render(); Thread.sleep(5) }
            }
            assertEquals(1, started.get(), "requests started")
            assertEquals(1, count, "successes heard")
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun recompositionsWithNewListenersKeepThePicture() {
        val loader = loader()
        var turn by mutableStateOf(0)
        try {
            ImageComposeScene(width = 64, height = 64) {
                val now = turn
                val request = ImageRequest.Builder(context).data(red).listener(onStart = { check(now >= 0) }).build()
                KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp))
            }.use { scene ->
                scene.renderUntil("the image") { it.red > 0.5f }
                repeat(10) {
                    turn++
                    repeat(3) {
                        assertTrue(scene.pixel().red > 0.5f, "the picture went away at recomposition $turn")
                        Thread.sleep(5)
                    }
                }
            }
            assertEquals(1, started.get(), "requests started")
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun theNewestListenerHearsTheResultOfARunningRequest() {
        val hold = CompletableDeferred<Unit>()
        val loader = loader(hold)
        val heard = CopyOnWriteArrayList<Int>()
        var turn by mutableStateOf(0)
        try {
            ImageComposeScene(width = 64, height = 64) {
                val now = turn
                val request = ImageRequest.Builder(context).data(red).listener(
                    onStart = { turn = 1 },
                    onSuccess = { _, _ -> heard += now },
                ).build()
                KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp))
                // The request ends only once composition has the second listener.
                SideEffect { if (now == 1) hold.complete(Unit) }
            }.use { scene -> scene.renderUntil("the success") { heard.isNotEmpty() } }
            assertEquals(listOf(1), heard.toList())
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun newDataStillLoads() {
        val loader = loader()
        var data by mutableStateOf(red)
        try {
            ImageComposeScene(width = 64, height = 64) {
                val request = ImageRequest.Builder(context).data(data).listener(onStart = {}).build()
                KiteAsyncImage(request, null, imageLoader = loader, modifier = Modifier.size(64.dp))
            }.use { scene ->
                scene.renderUntil("the first image") { it.red > 0.5f }
                data = blue
                scene.renderUntil("the second image") { it.blue > 0.5f }
            }
            assertEquals(2, started.get(), "requests started")
        } finally {
            loader.shutdown()
        }
    }
}
