package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import coil3.BitmapImage
import coil3.Extras
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.DataSource
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.size.Size
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.compose.toImageBitmap
import io.github.yuroyami.kitecanvas.pixels.compose.toPixelBuffer
import io.github.yuroyami.kitecanvas.pixels.testkit.assertSamePixels
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.InternalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** The two forms of an animated result: frames ready to draw, each held once, and the decoded pixels (#198). */
class KiteAnimationImageFormsTest {

    private val context = PlatformContext.INSTANCE

    private val source = KiteAnimation(24, 16, List(3) { t ->
        KiteFrame(KiteBitmap(24, 16, IntArray(24 * 16) { i -> ((i * 5 + t * 40 and 0xFF) shl 24) or (i * 7919 * (t + 1) and 0xFFFFFF) }), 40 + 30 * t, 4 + 3 * t)
    }, loopCount = 5)
    private val png = ImageKodec.encodePng(source)

    private fun loader() = ImageLoader.Builder(context).components { add(KiteImageDecoder.Factory()) }.build()

    private fun request() = ImageRequest.Builder(context).data(png).memoryCacheKey("moving")

    private fun ImageLoader.load(request: ImageRequest) = assertIs<SuccessResult>(runBlocking { execute(request) })

    @Test
    fun theFramesAreReadyToDrawByDefaultAndCountOnce() {
        val loader = loader()
        try {
            for (size in listOf(Size.ORIGINAL, Size(12, 8))) {
                val image = assertIs<KiteAnimationImage.Display>(loader.load(ImageRequest.Builder(context).data(png).size(size).build()).image)
                val want = ImageKodec.decodeAnimationDownscaledTo(png, image.width, image.height)
                assertEquals(if (size == Size.ORIGINAL) 24 to 16 else 12 to 8, image.width to image.height)
                assertEquals(3L * image.width * image.height * 4, image.size)
                assertEquals(want.frames.map { it.delayMillis }, image.delaysMillis)
                assertEquals(5L, image.loopCount)
                assertEquals(3, image.frameCount)
                want.frames.zip(image.frames).forEach { (decoded, drawn) ->
                    assertSamePixels(decoded.bitmap.toImageBitmap().toPixelBuffer(), drawn.toPixelBuffer())
                }
            }
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun aRequestForTheDecodedPixelsHasItsOwnCacheEntry() {
        val loader = loader()
        try {
            val ready = loader.load(request().build())
            assertIs<KiteAnimationImage.Display>(ready.image)

            val decoded = loader.load(request().decodedAnimation().build())
            assertNotEquals(DataSource.MEMORY_CACHE, decoded.dataSource)
            val image = assertIs<KiteAnimationImage.Decoded>(decoded.image)
            assertTrue(decoded.request.decodedAnimation)
            assertEquals(source.frames.map { it.bitmap.argb.toList() }, image.animation.frames.map { it.bitmap.argb.toList() })
            assertEquals(4L * 24 * 16 * 4, image.size)
            assertEquals(listOf(40, 70, 100), image.delaysMillis)
            assertEquals(5L, image.loopCount)

            for ((again, want) in listOf(
                request().build() to ready, request().decodedAnimation(false).build() to ready,
                request().decodedAnimation().build() to decoded,
            )) {
                val result = loader.load(again)
                assertEquals(DataSource.MEMORY_CACHE, result.dataSource)
                assertSame(want.image, result.image)
            }
            // One frame is a still, whatever the request asks for.
            assertIs<BitmapImage>(loader.load(request().maxFrames(1).decodedAnimation().build()).image)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun aWrappingFactoryAsksForTheDecodedPixelsThroughTheOptions() {
        val inner = KiteImageDecoder.Factory()
        val wrapping = Decoder.Factory { result, options, imageLoader ->
            inner.create(result, options.copy(extras = Extras.Builder(options.extras).decodedAnimation().build()), imageLoader)
        }
        val loader = ImageLoader.Builder(context).components { add(wrapping) }.build()
        try {
            assertIs<KiteAnimationImage.Decoded>(loader.load(request().build()).image)
        } finally {
            loader.shutdown()
        }
    }

    private fun ImageComposeScene.renderUntil(what: String, done: () -> Boolean) {
        repeat(2_000) {
            render().close()
            if (done()) return
            Thread.sleep(5)
        }
        fail("never saw $what")
    }

    @Test
    fun aCachedAnimationShowsAgainWithTheSameFrames() {
        val loader = loader()
        val successes = CopyOnWriteArrayList<SuccessResult>()
        try {
            // What a prefetch stores, the composable finds.
            val prefetched = assertIs<KiteAnimationImage.Display>(loader.load(request().size(24, 16).build()).image)
            val frames: List<ImageBitmap> = prefetched.frames.toList()
            var shown by mutableStateOf(true)
            ImageComposeScene(width = 24, height = 16) {
                if (shown) KiteAsyncImage(request().build(), null, imageLoader = loader, modifier = Modifier.size(24.dp, 16.dp), onSuccess = { successes += it })
            }.use { scene ->
                for (time in 1..2) {
                    shown = true
                    scene.renderUntil("load $time") { successes.size == time }
                    val image = assertIs<KiteAnimationImage.Display>(successes[time - 1].image)
                    assertEquals(DataSource.MEMORY_CACHE, successes[time - 1].dataSource)
                    repeat(5) { scene.render().close() }
                    shown = false
                    scene.render().close()
                    // The last player has left, and every frame is still the one that was decoded.
                    assertEquals(3, image.frames.size)
                    frames.zip(image.frames).forEach { (first, now) -> assertSame(first, now) }
                }
            }
        } finally {
            loader.shutdown()
        }
    }

    /** A job that cancels itself when it is asked for the [cancelAt]th time whether it is active. */
    @OptIn(InternalCoroutinesApi::class, InternalForInheritanceCoroutinesApi::class)
    private class CountingJob(private val real: Job, private val cancelAt: Int) : Job by real {
        var checks = 0

        // The context hands out this job, not the one behind it.
        @Suppress("UNCHECKED_CAST")
        override fun <E : CoroutineContext.Element> get(key: CoroutineContext.Key<E>): E? = if (key === Job) this as E else null

        override val isActive: Boolean
            get() {
                if (++checks == cancelAt) real.cancel()
                return real.isActive
            }
    }

    private fun decodeUnder(job: CountingJob): Result<Any> {
        var outcome: Result<Any>? = null
        val decoder = KiteImageDecoder(ImageSource(Buffer().write(png), FileSystem.SYSTEM), Options(context))
        suspend { decoder.decode() }.startCoroutine(Continuation(job) { outcome = it })
        return outcome ?: fail("the decode did not end")
    }

    @Test
    fun aCancelledRequestStopsAtTheNextFrame() {
        val whole = CountingJob(Job(), cancelAt = Int.MAX_VALUE)
        assertTrue(decodeUnder(whole).isSuccess)
        assertTrue(whole.checks >= 3, "each of the three frames checks before it converts, saw ${whole.checks} checks")
        for (at in 1..whole.checks) {
            val job = CountingJob(Job(), cancelAt = at)
            assertIs<CancellationException>(decodeUnder(job).exceptionOrNull(), "cancelled at check $at")
            assertEquals(at, job.checks, "the decode went on after it was cancelled")
        }
    }
}
