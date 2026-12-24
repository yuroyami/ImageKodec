package io.github.yuroyami.imagekodec.coil

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.decode.ImageSource
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.Options
import coil3.request.SuccessResult
import io.github.yuroyami.imagekodec.ColorTarget
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteBitmap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okio.Buffer
import okio.FileSystem

/** The decoders of one factory share a limit on the decodes that run at once (#221). */
class KiteImageDecoderParallelismTest {

    private val context = PlatformContext.INSTANCE

    /** How many threads are inside a decode of [ImageKodec] now. */
    private fun decodesRunning(): Int = Thread.getAllStackTraces().values.count { stack ->
        stack.any { it.className == "io.github.yuroyami.imagekodec.ImageKodec" && it.methodName.startsWith("decode") }
    }

    @Test
    fun aGridOfRequestsDecodesOnlySoManyAtOnce() {
        val side = 1000
        val webp = ImageKodec.encodeWebp(KiteBitmap(side, side, IntArray(side * side) { 0xFF000000.toInt() or it }), quality = 80)
        val loader = ImageLoader.Builder(context).components { add(KiteImageDecoder.Factory(maxParallelism = 2)) }.build()
        val most = AtomicInteger()
        val done = AtomicInteger()
        val sampler = thread {
            while (done.get() == 0) {
                most.accumulateAndGet(decodesRunning(), ::maxOf)
                Thread.sleep(1)
            }
        }
        try {
            val results = runBlocking {
                List(16) {
                    async(Dispatchers.Default) {
                        loader.execute(ImageRequest.Builder(context).data(webp).size(100).memoryCachePolicy(CachePolicy.DISABLED).build())
                    }
                }.awaitAll()
            }
            for (result in results) assertEquals(100, assertIs<SuccessResult>(result).image.width)
        } finally {
            done.set(1)
            sampler.join()
            loader.shutdown()
        }
        assertTrue(most.get() in 1..2, "${most.get()} decodes ran at once")
    }

    @Test
    fun aCancelledRequestLeavesTheQueue() {
        val png = ImageKodec.encodePng(KiteBitmap(2, 2, IntArray(4) { -1 }))
        val permits = Semaphore(1, acquiredPermits = 1)
        fun decoder() = KiteImageDecoder(
            ImageSource(Buffer().write(png), FileSystem.SYSTEM), Options(context), 0, ColorTarget.Srgb(), permits,
        )
        runBlocking {
            val waiting = launch { decoder().decode() }
            yield()
            assertTrue(waiting.isActive, "the decode did not wait for a permit")
            waiting.cancelAndJoin()
            permits.release()
            assertEquals(1, permits.availablePermits, "the cancelled request took the permit")
            assertEquals(2, withTimeout(10_000) { decoder().decode() }.image.width)
        }
        assertEquals(1, permits.availablePermits)
    }

    @Test
    fun aLimitBelowOneIsRefused() {
        assertFailsWith<IllegalArgumentException> { KiteImageDecoder.Factory(maxParallelism = 0) }
    }
}
