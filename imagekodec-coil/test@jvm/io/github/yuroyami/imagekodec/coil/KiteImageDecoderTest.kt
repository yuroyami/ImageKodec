package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import coil3.BitmapImage
import coil3.Extras
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import coil3.decode.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * End-to-end through a real Coil pipeline: ImageLoader → ByteArrayFetcher →
 * component registry → our decoder (or Coil's own fallback when we decline).
 */
class KiteImageDecoderTest {

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> ((s[i * 2].digitToInt(16) shl 4) or s[i * 2 + 1].digitToInt(16)).toByte() }

    // Vectors from gen_gif_vectors.py / gen_png_vectors.py (same as core commonTest).
    private val ANIM_KEEP_2F = "47494638396102000200910000ff000000ff000000ffffff0021ff0b4e45545343415045322e30030103000021f90404050000002c0000000002000200000204044110050021f90404000000002c000000000200020000020414455105003b"
    private val STATIC_GIF_3X2 = "47494638396103000200910000ff000000ff000000ffffff002c00000000030002000002050443710453003b"
    private val RGBA8_2X2_PNG = "89504e470d0a1a0a0000000d494844520000000200000002080600000072b60d24000000174944415478da63f8cfc0f01f081b1881b4c3ffff0c07003ee3077ce9dbb2f80000000049454e44ae426082"
    private val INTERLACED_PNG_1X1 = "89504e470d0a1a0a0000000d49484452000000010000000108000000014d79abc30000000a49444154789c636000000002000148afa4710000000049454e44ae426082"

    private val context: PlatformContext = PlatformContext.INSTANCE

    private fun loader(): ImageLoader = ImageLoader.Builder(context)
        .components { add(KiteImageDecoder.Factory()) }
        .build()

    private fun execute(bytes: ByteArray) = runBlocking {
        loader().execute(ImageRequest.Builder(context).data(bytes).build())
    }

    @Test
    fun animatedGifComesBackAsKiteAnimationImage() {
        val result = execute(hex(ANIM_KEEP_2F))
        val success = assertIs<SuccessResult>(result)
        val image = assertIs<KiteAnimationImage.Display>(success.image)
        assertEquals(2, image.frames.size)
        assertEquals(4L, image.loopCount)
        assertEquals(2, image.width)
        assertEquals(2, image.height)
        // KiteAnimationImage is stateless (playback state lives in the
        // composable), so small animations are memory-cacheable: a scroll-back
        // is a cache hit, not a full re-decode.
        assertTrue(image.shareable, "small animations must be memory-cacheable")
        // Frame pixels survived the whole pipeline.
        assertEquals(Color.Red, image.frames[0].toPixelMap()[0, 0])
        assertEquals(Color.Blue, image.frames[1].toPixelMap()[0, 0])
    }

    @Test
    fun cacheableAnimationHitsMemoryCacheOnRevisit() {
        // One loader, one cache key ("juju"): the whole animation is a single
        // cache entry: there are no per-frame keys anywhere: and the second
        // request must come back from the memory cache, not a re-decode.
        val loader = loader()
        fun request() = ImageRequest.Builder(context)
            .data(hex(ANIM_KEEP_2F))
            .memoryCacheKey("juju")
            .build()

        val first = assertIs<SuccessResult>(runBlocking { loader.execute(request()) })
        assertIs<KiteAnimationImage.Display>(first.image)

        val second = assertIs<SuccessResult>(runBlocking { loader.execute(request()) })
        val image = assertIs<KiteAnimationImage.Display>(second.image)
        assertEquals(coil3.decode.DataSource.MEMORY_CACHE, second.dataSource)
        assertEquals(2, image.frames.size)
    }

    @Test
    fun maxFramesDecodesThatManyAndKeepsItsOwnCacheEntry() {
        val loader = loader()
        fun request(maxFrames: Int?) = ImageRequest.Builder(context)
            .data(hex(ANIM_KEEP_2F))
            .memoryCacheKey("juju")
            .apply { if (maxFrames != null) maxFrames(maxFrames) }
            .build()

        // One frame of an animation is a still: the first frame, red.
        val paused = assertIs<SuccessResult>(runBlocking { loader.execute(request(1)) })
        assertEquals(1, paused.request.maxFrames)
        val still = assertIs<BitmapImage>(paused.image)
        assertEquals(0xFFFF0000.toInt(), still.bitmap.getColor(0, 0))

        // The full request must not get that still from the memory cache.
        val playing = assertIs<SuccessResult>(runBlocking { loader.execute(request(null)) })
        assertNotEquals(DataSource.MEMORY_CACHE, playing.dataSource)
        assertEquals(2, assertIs<KiteAnimationImage.Display>(playing.image).frames.size)

        // Each keeps its own entry.
        val pausedAgain = assertIs<SuccessResult>(runBlocking { loader.execute(request(1)) })
        assertEquals(DataSource.MEMORY_CACHE, pausedAgain.dataSource)
        assertIs<BitmapImage>(pausedAgain.image)
        val playingAgain = assertIs<SuccessResult>(runBlocking { loader.execute(request(Int.MAX_VALUE)) })
        assertEquals(DataSource.MEMORY_CACHE, playingAgain.dataSource)
        assertIs<KiteAnimationImage.Display>(playingAgain.image)

        assertFailsWith<IllegalArgumentException> { ImageRequest.Builder(context).maxFrames(0) }
    }

    @Test
    fun aWrappingFactoryLowersTheFrameCountThroughTheOptions() {
        // An app's own factory picks the frame count per file and hands the decode to ours (#194).
        val inner = KiteImageDecoder.Factory()
        val seen = mutableListOf<Int>()
        val wrapping = coil3.decode.Decoder.Factory { result, options, imageLoader ->
            val fewer = options.copy(extras = Extras.Builder(options.extras).maxFrames(1).build())
            seen += fewer.maxFrames
            inner.create(result, fewer, imageLoader)
        }
        val loader = ImageLoader.Builder(context).components { add(wrapping) }.build()

        val result = assertIs<SuccessResult>(runBlocking {
            loader.execute(ImageRequest.Builder(context).data(hex(ANIM_KEEP_2F)).build())
        })
        assertEquals(listOf(1), seen)
        // One frame of the animation comes back as a still: the first frame, red.
        assertEquals(0xFFFF0000.toInt(), assertIs<BitmapImage>(result.image).bitmap.getColor(0, 0))

        assertFailsWith<IllegalArgumentException> { Extras.Builder().maxFrames(0) }
    }

    @Test
    fun animationsOverCacheLimitStayUnshareable() {
        val loader = ImageLoader.Builder(context)
            .components { add(KiteImageDecoder.Factory(maxCacheableAnimationBytes = 0)) }
            .build()
        val result = runBlocking {
            loader.execute(ImageRequest.Builder(context).data(hex(ANIM_KEEP_2F)).build())
        }
        val success = assertIs<SuccessResult>(result)
        val image = assertIs<KiteAnimationImage.Display>(success.image)
        assertTrue(!image.shareable, "over-limit animations must skip the memory cache")
    }

    @Test
    fun targetSizeDownscalesAnimationFrames() {
        // 2x2 2-frame GIF requested at 1x1: every frame box-filters down, and
        // the animation survives as an animation.
        val result = runBlocking {
            loader().execute(
                ImageRequest.Builder(context).data(hex(ANIM_KEEP_2F)).size(1, 1).build(),
            )
        }
        val success = assertIs<SuccessResult>(result)
        val image = assertIs<KiteAnimationImage.Display>(success.image)
        assertEquals(1, image.width)
        assertEquals(1, image.height)
        assertEquals(2, image.frames.size)
        assertEquals(1, image.frames[0].width)
    }

    @Test
    fun staticGifBecomesPlainBitmapImage() {
        val success = assertIs<SuccessResult>(execute(hex(STATIC_GIF_3X2)))
        // Single-frame GIF: no animation wrapper, normal shareable bitmap.
        val image = assertIs<BitmapImage>(success.image)
        assertEquals(3, image.width)
        assertTrue(image.shareable)
    }

    @Test
    fun pngDecodesThroughKiteImage() {
        val success = assertIs<SuccessResult>(execute(hex(RGBA8_2X2_PNG)))
        assertIs<BitmapImage>(success.image)
        assertEquals(2, success.image.width)
    }

    @Test
    fun interlacedPngNowClaimedAndDecoded() {
        // Adam7 landed: the factory claims interlaced PNGs and ImageKodec
        // decodes them; the request succeeds either way.
        val success = assertIs<SuccessResult>(execute(hex(INTERLACED_PNG_1X1)))
        assertTrue(success.image !is KiteAnimationImage)
        assertEquals(1, success.image.width)
    }

    @Test
    fun baselineJpegDecodesThroughPipeline() {
        val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 4) for (x in 0 until 4) img.setRGB(x, y, 0xFF336699.toInt())
        val out = ByteArrayOutputStream()
        check(ImageIO.write(img, "jpg", out))

        val success = assertIs<SuccessResult>(execute(out.toByteArray()))
        assertTrue(success.image !is KiteAnimationImage)
        assertEquals(4, success.image.width)
    }

    @Test
    fun targetSizeDownscalesStaticResults() {
        // 64x64 PNG requested at 16x16 → decoder box-filters and flags isSampled.
        val img = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 64) for (x in 0 until 64) img.setRGB(x, y, (0xFF shl 24) or (x * 4 shl 16) or (y * 4))
        val out = ByteArrayOutputStream()
        check(ImageIO.write(img, "png", out))
        val result = runBlocking {
            loader().execute(
                ImageRequest.Builder(context).data(out.toByteArray()).size(16, 16).build(),
            )
        }
        val success = assertIs<SuccessResult>(result)
        assertEquals(16, success.image.width)
        assertEquals(16, success.image.height)
    }

    @Test
    fun jpegClaimLogicBaselineAndProgressiveYes() {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 16) for (x in 0 until 16) img.setRGB(x, y, (x * 16) shl 16 or (y * 16))

        fun encode(progressive: Boolean): ByteArray {
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            val param = writer.defaultWriteParam.apply {
                if (progressive) progressiveMode = javax.imageio.ImageWriteParam.MODE_DEFAULT
            }
            val out = ByteArrayOutputStream()
            javax.imageio.stream.MemoryCacheImageOutputStream(out).use { s ->
                writer.output = s
                writer.write(null, javax.imageio.IIOImage(img, null, null), param)
            }
            writer.dispose()
            return out.toByteArray()
        }

        // The factory now asks the probe rather than walking markers itself, so
        // "would we claim this?" is exactly "does the probe say it's decodable?".
        fun claim(bytes: ByteArray): Boolean =
            io.github.yuroyami.imagekodec.ImageKodec.probeOrNull(bytes)?.isDecodable == true

        assertTrue(claim(encode(progressive = false)), "baseline must be claimed")
        assertTrue(claim(encode(progressive = true)), "progressive must be claimed too")
        // and a corrupt not-really-a-JPEG stays declined
        assertTrue(!claim(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x00)), "junk after SOI declined")
        val success = assertIs<SuccessResult>(execute(encode(progressive = true)))
        assertEquals(16, success.image.width)
    }
}
