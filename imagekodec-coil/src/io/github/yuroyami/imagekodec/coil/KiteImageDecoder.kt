package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.ImageBitmap
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.maxBitmapSize
import io.github.yuroyami.imagekodec.ColorTarget
import io.github.yuroyami.imagekodec.ImageFormat
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.compose.toImageBitmap
import io.github.yuroyami.imagekodec.downscaledTo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.use

/**
 * A [coil3.decode.Decoder] backed by ImageKodec's pure-Kotlin codecs.
 *
 * Register the [Factory] on your ImageLoader and Coil keeps doing everything it
 * is good at (network fetch, disk + memory cache, request lifecycle) while
 * decoding runs through ImageKodec with identical behavior on every target:
 *
 * ```kotlin
 * ImageLoader.Builder(context)
 *     .components { add(KiteImageDecoder.Factory()) }
 *     .build()
 * ```
 *
 * The factory uses `ImageKodec.probe` and a complete WebP chunk-header walk to
 * decide whether this build can decode the bytes. It claims PNG and APNG, JPEG,
 * GIF, BMP, lossy and lossless WebP (including animations), TIFF, JP2, AVIF,
 * JPEG XL and JPEG XR, and HEIC once a codec for its items is installed: HEVC needs the
 * `imagekodec-heic` module and a call to `ImageKodecHeic.install()` at startup,
 * which this module does not make. Without it a HEIC file falls through to the
 * platform decoder. A HEIF file whose `meta` box runs past the first 64 KiB is
 * read up to the end of that box to decide, and a JPEG XL or JPEG XR whose header
 * is past it is claimed as it is. A JPEG whose frame header is past it goes to the
 * platform decoder.
 * Unsupported formats such as SVG, and the features `probe` names as not decodable, fall
 * through to Coil's platform decoders.
 *
 * Static results honor the request's size, FIT/FILL scale, single defined side
 * and maximum bitmap size (box-filter downscale, never up), and memory-cache
 * normally. A still passes that size down to `ImageKodec.decodeDownscaledTo`: a
 * JPEG, JPEG 2000 or JPEG XR reduces inside its inverse transform, and a HEIC or
 * AVIF grid one row of tiles at a time, so a photo shown as an avatar never
 * exists at full size. Animated results come back as
 * [KiteAnimationImage.Display] with **every frame downscaled** to the target size: that
 * is where animated memory goes: and are marked shareable (memory-cacheable)
 * when their pixel bytes fit under [Factory.maxCacheableAnimationBytes]. Each frame
 * becomes a bitmap as it is decoded; a request with [decodedAnimation] gets the
 * decoded pixels instead, as a [KiteAnimationImage.Decoded].
 * A cancelled request (fast scroll) stops a still at the decoder's next step,
 * such as a row of JPEG blocks or a HEIC tile, and a multi-frame decode at the
 * next frame boundary, instead of finishing the whole file, and a request with
 * [maxFrames] decodes only that many frames.
 *
 * The colours are converted to sRGB by default, through the ICC profile or the
 * colour chunks the file carries, as Coil's platform decoders and browsers do. A
 * file that declares nothing, or sRGB, is not touched. Pass [ColorTarget.Source]
 * to [Factory] to keep the samples as stored.
 */
public class KiteImageDecoder internal constructor(
    private val source: ImageSource,
    private val options: Options,
    private val maxCacheableAnimationBytes: Long,
    private val colorTarget: ColorTarget,
    // The permits that the decoders of one factory share (#221).
    private val permits: Semaphore,
) : Decoder {

    public constructor(
        source: ImageSource,
        options: Options,
        maxCacheableAnimationBytes: Long = Factory.DEFAULT_MAX_CACHEABLE_ANIMATION_BYTES,
        colorTarget: ColorTarget = ColorTarget.Srgb(),
    ) : this(source, options, maxCacheableAnimationBytes, colorTarget, Semaphore(1))

    override suspend fun decode(): DecodeResult {
        // The read can wait for the disk, so it holds no permit.
        val bytes = source.source().use { it.readByteArray() }
        return permits.withPermit { decode(bytes) }
    }

    private suspend fun decode(bytes: ByteArray): DecodeResult {
        val ctx = currentCoroutineContext()
        // EXIF orientation is applied, matching what Coil's own platform decoders
        // do: a decoder that quietly showed every portrait photo on its side would
        // be a regression against a stock ImageLoader, not a neutral swap.
        val info = ImageKodec.probeOrNull(bytes)
        val check = { ctx.ensureActive() }
        if (info != null && info.frameCount == 1 && info.format != ImageFormat.PNG) {
            // A still goes to the decoder at the size it is drawn at. A JPEG, JPEG 2000, JPEG XR and a
            // HEIC or AVIF grid reduce while they decode, so the full-size pixels never exist; the other
            // formats decode in full and scale, as before. A PNG keeps the frame path, where a
            // one-frame APNG shows its animation frame rather than its default image.
            val (width, height) = targetSize(info.displayWidth, info.displayHeight)
            val bitmap = ImageKodec.decodeDownscaledTo(
                bytes, width, height, applyOrientation = true, colorTarget = colorTarget, cancellationCheck = check,
            )
            val sampled = width < info.displayWidth || height < info.displayHeight
            return DecodeResult(image = bitmap.toCoilImage(shareable = true), isSampled = sampled)
        }
        // A request for fewer frames, such as a paused thumbnail's, decodes no more than those.
        if (info != null) {
            // Each frame scales as it decodes, so the full-size frames never all exist (#193).
            val (width, height) = targetSize(info.displayWidth, info.displayHeight)
            val sampled = width < info.displayWidth || height < info.displayHeight
            try {
                if (options.decodedAnimation) {
                    val scaled = ImageKodec.decodeAnimationDownscaledTo(
                        bytes, width, height, applyOrientation = true, maxFrames = options.maxFrames,
                        colorTarget = colorTarget, cancellationCheck = check,
                    )
                    return result(scaled, sampled)
                }
                // Each frame converts as it comes and its decoded pixels go, so no frame exists twice (#198).
                val frames = DisplayFrames(check)
                val timing = ImageKodec.decodeAnimationFrames(
                    bytes, width, height, applyOrientation = true, maxFrames = options.maxFrames,
                    colorTarget = colorTarget, cancellationCheck = check, onFrame = { frames.add(it.bitmap) },
                )
                return result(frames, timing.delaysMillis, timing.loopCount, sampled)
            } catch (_: IllegalArgumentException) {
                // The header promises a larger picture than the file holds: decode it in full.
            }
        }
        val whole = ImageKodec.decodeAnimation(
            bytes, applyOrientation = true, maxFrames = options.maxFrames, colorTarget = colorTarget, cancellationCheck = check,
        )
        val (width, height) = targetSize(whole.width, whole.height)
        val sampled = width < whole.width || height < whole.height
        val animation = if (sampled) whole.downscaledTo(width, height) else whole
        if (options.decodedAnimation) return result(animation, sampled)
        val frames = DisplayFrames(check)
        animation.frames.forEach { frames.add(it.bitmap) }
        return result(frames, animation.frames.map { it.delayMillis }, animation.loopCount, sampled)
    }

    /** The frames of an animation as bitmaps, or its only frame as it was decoded, which becomes a still. */
    private class DisplayFrames(private val check: () -> Unit) {
        var only: KiteBitmap? = null
            private set
        val bitmaps = ArrayList<ImageBitmap>()

        fun add(frame: KiteBitmap) {
            check()
            if (only == null && bitmaps.isEmpty()) {
                only = frame
                return
            }
            only?.let { bitmaps += it.toImageBitmap() }
            only = null
            bitmaps += frame.toImageBitmap()
        }
    }

    /** [frames], already at their drawn size, as Coil's result: a still for one frame. */
    private fun result(frames: DisplayFrames, delaysMillis: List<Int>, loopCount: Long, sampled: Boolean): DecodeResult {
        frames.only?.let { return DecodeResult(image = it.toCoilImage(shareable = true), isSampled = sampled) }
        val first = frames.bitmaps[0]
        // It draws next. The player prepares each later frame before its turn.
        first.prepareToDraw()
        val shareable = fitsCache(frames.bitmaps.size, first.width, first.height)
        return DecodeResult(KiteAnimationImage.Display(frames.bitmaps, delaysMillis, loopCount, shareable), isSampled = sampled)
    }

    /** [animation], already at its drawn size, as the result of a request for the decoded pixels. */
    private fun result(animation: KiteAnimation, sampled: Boolean): DecodeResult {
        if (!animation.isAnimated) {
            return DecodeResult(image = animation.frames.first().bitmap.toCoilImage(shareable = true), isSampled = sampled)
        }
        val shareable = fitsCache(animation.frames.size, animation.width, animation.height)
        return DecodeResult(KiteAnimationImage.Decoded(animation, shareable), isSampled = sampled)
    }

    private fun fitsCache(frames: Int, width: Int, height: Int): Boolean =
        frames.toLong() * width * height * 4 <= maxCacheableAnimationBytes

    /**
     * The size Coil draws a [sourceWidth] by [sourceHeight] image at for this request: its size, FIT
     * or FILL scale, single defined side and maximum bitmap size, never larger than the source.
     */
    @OptIn(ExperimentalCoilApi::class)
    private fun targetSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        val target = DecodeUtils.computeDstSize(sourceWidth, sourceHeight,
            options.size, options.scale, options.maxBitmapSize)
        val multiplier = DecodeUtils.computeSizeMultiplier(sourceWidth, sourceHeight,
            target.first, target.second, options.scale, options.maxBitmapSize).coerceAtMost(1.0)
        // Coil's Skia conversion floors the scaled sides independently. Fitting
        // that output box again would shrink non-integral ratios a second time.
        val width = (sourceWidth * multiplier).toInt().coerceAtLeast(1)
        val height = (sourceHeight * multiplier).toInt().coerceAtLeast(1)
        return width to height
    }

    /**
     * [maxCacheableAnimationBytes]: animations whose decoded pixel bytes
     * (frames × width × height × 4) fit under this threshold are marked
     * shareable, so Coil's memory cache keeps them and revisits skip the
     * re-decode entirely. Animations above it stay unshareable (decode again
     * from the disk cache on revisit) so a single huge GIF cannot evict
     * everything else. `0` restores the old always-skip behavior;
     * [Long.MAX_VALUE] caches unconditionally.
     *
     * [colorTarget]: the colour space every image of this factory decodes to.
     * sRGB by default; [ColorTarget.Source] keeps the samples as stored.
     *
     * [maxParallelism]: how many images this factory's decoders decode at the same
     * time. Coil starts a decode for each request, up to 64 at once, and most formats
     * hold the full-size pixels while they decode, so without a limit a grid of photos
     * runs out of memory. A request over the limit waits, and leaves the queue when it
     * is cancelled.
     *
     * @throws IllegalArgumentException if [maxParallelism] is less than 1
     */
    public class Factory @Throws(IllegalArgumentException::class) public constructor(
        private val maxCacheableAnimationBytes: Long = DEFAULT_MAX_CACHEABLE_ANIMATION_BYTES,
        private val colorTarget: ColorTarget = ColorTarget.Srgb(),
        maxParallelism: Int = DEFAULT_MAX_PARALLELISM,
    ) : Decoder.Factory {

        init {
            require(maxParallelism >= 1) { "maxParallelism must be at least 1, was $maxParallelism" }
        }

        private val permits = Semaphore(maxParallelism)

        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader,
        ): Decoder? {
            val peek = result.source.source().peek()
            // Whether the file goes on past the peek, so that a failed probe can be the peek's fault.
            val cut = peek.request(PEEK_BYTES + 1)
            val header = peek.buffer.readByteArray(minOf(PEEK_BYTES, peek.buffer.size))

            val sniffed = ImageFormat.sniff(header)
            // A HEIF file whose `meta` box runs past the peek reads further, to the end of that box.
            val info = ImageKodec.probeOrNull(header)
                ?: if (sniffed == ImageFormat.HEIC || sniffed == ImageFormat.AVIF) {
                    result.source.source().peek().use { it.heifLeadingBoxes(MAX_HEIF_HEADER_BYTES) }?.let(ImageKodec::probeOrNull)
                } else {
                    null
                }
            val claimed = when {
                // A lossless first frame does not prove that later frames use
                // a supported codec; an initial peek may miss all image chunks.
                sniffed == ImageFormat.WEBP ->
                    result.source.source().peek().use { it.hasOnlyDecodableWebpImages() }
                info != null -> info.isDecodable
                // The probe walks every block and fails when the peek ends inside a colour table (#215).
                // The decoder reads every GIF feature, so nothing past the screen descriptor matters.
                sniffed == ImageFormat.GIF -> header.size >= GIF_SCREEN_BYTES
                // A box of metadata longer than the peek can come before a JPEG XL's codestream, and a
                // JPEG XR's directory can be anywhere. No platform decoder reads either.
                sniffed == ImageFormat.JXL || sniffed == ImageFormat.JXR -> cut
                // A probe can legitimately fail on a truncated peek: TIFF in
                // particular often puts its IFD at the *end* of the file. Those
                // two formats have no platform decoder to fall back to anyway
                // (no TIFF in BitmapFactory, no JP2 in Skia), so claim them and
                // let the real decode produce a real error if they are broken.
                else -> sniffed == ImageFormat.TIFF || sniffed == ImageFormat.JP2
            }
            return if (claimed) {
                KiteImageDecoder(result.source, options, maxCacheableAnimationBytes, colorTarget, permits)
            } else {
                null
            }
        }

        public companion object {
            /**
             * Initial probe window, covering ordinary JPEG metadata and small
             * TIFF directories. WebP's chunk-header walk continues beyond this
             * window to check every frame's codec.
             */
            private const val PEEK_BYTES = 64L * 1024

            /** The signature of a GIF and its logical screen descriptor. */
            private const val GIF_SCREEN_BYTES = 13

            /**
             * How far the factory reads a HEIF file whose `meta` box runs past [PEEK_BYTES], so that a
             * box size from a damaged file cannot make it buffer more than that before the decode.
             */
            private const val MAX_HEIF_HEADER_BYTES = 16L * 1024 * 1024

            /**
             * Default [maxCacheableAnimationBytes]: 64 MiB of decoded frames.
             * Reaction-GIF-sized animations (a few MB decoded) cache freely;
             * screen-recording monsters fall back to re-decode-on-revisit.
             */
            public const val DEFAULT_MAX_CACHEABLE_ANIMATION_BYTES: Long = 64L * 1024 * 1024

            /** Default [maxParallelism]: 4, as in Coil's own `BitmapFactoryDecoder`. */
            public const val DEFAULT_MAX_PARALLELISM: Int = 4
        }
    }
}
