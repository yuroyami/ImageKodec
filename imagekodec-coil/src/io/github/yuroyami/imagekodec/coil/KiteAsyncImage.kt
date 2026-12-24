package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import coil3.Image
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.compose.AsyncImageModelEqualityDelegate
import coil3.compose.LocalAsyncImageModelEqualityDelegate
import coil3.compose.LocalPlatformContext
import coil3.compose.asPainter
import coil3.compose.rememberConstraintsSizeResolver
import coil3.memory.MemoryCache
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.transformations
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import coil3.size.SizeResolver
import io.github.yuroyami.imagekodec.compose.KiteAnimatedImage

/**
 * `AsyncImage`, but animations actually play: on every target.
 *
 * Coil does what Coil is for: [model] goes through its full pipeline (network
 * fetchers, disk cache, memory cache, request lifecycle) via [imageLoader].
 * Rendering is ours. When the result is a [KiteAnimationImage] (produced by a
 * registered [KiteImageDecoder]), this composable plays it with
 * `KiteAnimatedImage`'s elapsed-time frame loop: per-frame delays, loop count,
 * last-frame hold and no drift. That composable lives in `imagekodec-compose`,
 * which this module depends on as `implementation`, so declare it yourself if
 * you want to call it directly. Any other result renders exactly as `AsyncImage`
 * would, via `Image.asPainter`.
 *
 * The request carries this composable's **layout constraints** as its target
 * size, while [ContentScale.None] requests the original pixels. Drawing scales
 * map to Coil's FIT/FILL policy; an [ImageRequest]'s explicit size and scale
 * take precedence, so
 * [KiteImageDecoder] downscales still images *and every animation frame* to
 * what will actually be drawn. A still JPEG, JPEG 2000 or JPEG XR also decodes
 * at a reduced size inside its inverse transform, and a HEIC or AVIF grid one row
 * of tiles at a time, so a photo in an avatar slot never exists at wallpaper
 * size; other formats decode in full first and keep only the downscaled pixels.
 * HEIC (HEVC) needs the `imagekodec-heic` module and a call to
 * `ImageKodecHeic.install()` at startup; without it Coil's platform decoder gets
 * the file.
 *
 * [model] may be anything Coil accepts as data, or a prebuilt [ImageRequest]
 * (with size and scale inferred from [contentScale] when not explicitly set).
 * As in `AsyncImage`, `LocalAsyncImageModelEqualityDelegate` decides whether a new
 * [model] is another picture. By default the listener of a request does not count, so
 * a request built in composition loads once, and its newest listener hears the result.
 * [animate] pins animated results to their first frame when false, and then the
 * request asks for that frame alone through [maxFrames] unless [model] sets its
 * own, so a grid of paused thumbnails decodes one frame of each. Turning it on
 * requests every frame while the pinned one stays up; turning it off once every
 * frame is there pins the first without another request. [placeholder]
 * shows while the request is in flight and overrides the request's placeholder
 * image; when absent, that image is displayed. On failure, [error] overrides the
 * request's error image in the same way. The image replaces the placeholder at once:
 * the `crossfade` of a request is not used. [onSuccess] /
 * [onError] fire once per completed request.
 *
 * An image already in the memory cache draws in the first frame. To find it, the
 * loader's mappers and keyers run in composition as well as in the request, so
 * keep them fast. A request with a `memoryCacheKey` skips them.
 */
@Composable
public fun KiteAsyncImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    imageLoader: ImageLoader = SingletonImageLoader.get(LocalPlatformContext.current),
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Fit,
    alpha: Float = DefaultAlpha,
    colorFilter: ColorFilter? = null,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
    animate: Boolean = true,
    placeholder: Painter? = null,
    error: Painter? = null,
    onSuccess: ((SuccessResult) -> Unit)? = null,
    onError: ((ErrorResult) -> Unit)? = null,
) {
    val context = LocalPlatformContext.current
    val sizeResolver = rememberConstraintsSizeResolver()
    val currentOnSuccess by rememberUpdatedState(onSuccess)
    val currentOnError by rememberUpdatedState(onError)

    // The resolver doubles as a layout modifier feeding measured constraints to
    // the in-flight request; every branch below must keep it in the chain.
    val chainedModifier = modifier.then(sizeResolver)

    // A request built in composition has new listeners each time, and is still the same model (#216).
    val key = ModelKey(model, LocalAsyncImageModelEqualityDelegate.current)
    val currentListener = rememberUpdatedState((model as? ImageRequest)?.listener)

    // Both outlive a request that only changes how many frames it decodes, so the
    // pinned frame stays up while the rest decode.
    var result by remember(key, context, sizeResolver, contentScale, imageLoader) { mutableStateOf<ImageResult?>(null) }
    var hasEveryFrame by remember(key, context, sizeResolver, contentScale, imageLoader) { mutableStateOf(false) }
    val firstFrameOnly = !animate && !hasEveryFrame

    val request = remember(key, context, sizeResolver, contentScale, firstFrameOnly) {
        val setSize = model !is ImageRequest || model.defined.sizeResolver == null
        val setScale = model !is ImageRequest || model.defined.scale == null
        val setFrames = firstFrameOnly && (model !is ImageRequest || model.maxFrames == Int.MAX_VALUE)
        // As in AsyncImage: a cached image smaller than the slot still serves it (#195).
        val setPrecision = model !is ImageRequest || model.defined.precision == null
        val builder = if (model is ImageRequest) model.newBuilder().listener(NewestListener(currentListener)) else ImageRequest.Builder(context).data(model)
        if (setSize) builder.size(if (contentScale == ContentScale.None) SizeResolver.ORIGINAL else sizeResolver)
        if (setScale) {
            builder.scale(if (contentScale == ContentScale.Fit || contentScale == ContentScale.Inside) Scale.FIT else Scale.FILL)
        }
        if (setFrames) builder.maxFrames(1)
        if (setPrecision) builder.precision(Precision.INEXACT)
        builder.build()
    }
    // An image already in the memory cache draws in the first frame, not after the request (#191).
    val cached = remember(request, imageLoader) { imageLoader.cachedImage(request) }

    LaunchedEffect(request, imageLoader) {
        val r = imageLoader.execute(request)
        // A failure to decode the rest takes nothing away from the frame already showing.
        if (r is SuccessResult || result !is SuccessResult) result = r
        if (r is SuccessResult && r.request.maxFrames == Int.MAX_VALUE) hasEveryFrame = true
        when (r) {
            is SuccessResult -> currentOnSuccess?.invoke(r)
            is ErrorResult -> currentOnError?.invoke(r)
        }
    }

    val r = result
    val image = when (r) {
        is SuccessResult -> r.image
        null -> cached
        else -> null
    }
    when {
        image != null -> {
            if (image is KiteAnimationImage) {
                KiteAnimatedImage(
                    bitmaps = image.bitmaps,
                    contentDescription = contentDescription,
                    modifier = chainedModifier,
                    alignment = alignment,
                    contentScale = contentScale,
                    alpha = alpha,
                    colorFilter = colorFilter,
                    filterQuality = filterQuality,
                    animate = animate,
                )
            } else {
                Image(
                    painter = rememberPainter(image, context, filterQuality),
                    contentDescription = contentDescription,
                    modifier = chainedModifier,
                    alignment = alignment,
                    contentScale = contentScale,
                    alpha = alpha,
                    colorFilter = colorFilter,
                )
            }
        }
        r is ErrorResult -> PainterOrEmpty(
            error ?: r.image?.let { rememberPainter(it, context, filterQuality) },
            contentDescription, chainedModifier, alignment, contentScale, alpha, colorFilter,
        )
        else -> PainterOrEmpty(
            placeholder ?: remember(request, imageLoader) { imageLoader.placeholder(request) }?.let { rememberPainter(it, context, filterQuality) },
            contentDescription, chainedModifier, alignment, contentScale, alpha, colorFilter,
        )
    }
}

/**
 * The painter of [image], kept from one composition to the next: on Android the painter of a
 * drawable attaches to it and starts its animation once `remember` keeps it.
 */
@Composable
internal fun rememberPainter(image: Image, context: PlatformContext, filterQuality: FilterQuality): Painter =
    remember(image, context, filterQuality) { image.asPainter(context, filterQuality) }

/**
 * What Coil shows for [request] while it loads, which it hands only to a request with a target: the
 * image of its placeholder cache key, or its placeholder. One that throws gives nothing to draw.
 */
private fun ImageLoader.placeholder(request: ImageRequest): Image? = try {
    val r = request.newBuilder().defaults(defaults).build()
    r.placeholderMemoryCacheKey?.let { memoryCache?.get(it) }?.image ?: r.placeholder()
} catch (_: Throwable) {
    null
}

/** [model] as a key of `remember`, equal to another when [equality] says that both give the same picture. */
private class ModelKey(private val model: Any?, private val equality: AsyncImageModelEqualityDelegate) {
    override fun equals(other: Any?): Boolean =
        other is ModelKey && equality == other.equality && equality.equals(model, other.model)

    override fun hashCode(): Int = equality.hashCode(model)
}

/** Passes the events of a request to the listener of the newest model, which can change while the request runs. */
private class NewestListener(private val newest: State<ImageRequest.Listener?>) : ImageRequest.Listener {
    override fun onStart(request: ImageRequest) { newest.value?.onStart(request) }
    override fun onCancel(request: ImageRequest) { newest.value?.onCancel(request) }
    override fun onError(request: ImageRequest, result: ErrorResult) { newest.value?.onError(request, result) }
    override fun onSuccess(request: ImageRequest, result: SuccessResult) { newest.value?.onSuccess(request, result) }
}

/**
 * The image the memory cache holds for [request], read as Coil reads it before a decode, or null.
 * It skips Coil's size check, so the request still runs and replaces it when Coil decodes again.
 * A key built wrongly only misses, and so does a mapper or keyer that throws: the request runs both
 * again and reports what they throw (#217).
 */
private fun ImageLoader.cachedImage(request: ImageRequest): Image? = try {
    lookUp(request)
} catch (_: Throwable) {
    null
}

private fun ImageLoader.lookUp(request: ImageRequest): Image? {
    val cache = memoryCache ?: return null
    val r = request.newBuilder().defaults(defaults).build()
    if (!r.memoryCachePolicy.readEnabled) return null
    val key = r.memoryCacheKey?.let { MemoryCache.Key(it, r.memoryCacheKeyExtras) } ?: run {
        // A transformed image is keyed by the size that layout has not given yet.
        if (r.transformations.isNotEmpty()) return null
        val options = Options(
            r.context, Size.ORIGINAL, r.scale, r.precision, r.diskCacheKey, r.fileSystem,
            r.memoryCachePolicy, r.diskCachePolicy, r.networkCachePolicy, r.extras,
        )
        val data = components.map(r.data, options)
        MemoryCache.Key(components.key(data, options) ?: return null, r.memoryCacheKeyExtras)
    }
    return cache[key]?.image?.takeIf { it.isPeekable() }
}

@Composable
private fun PainterOrEmpty(
    painter: Painter?,
    contentDescription: String?,
    modifier: Modifier,
    alignment: Alignment,
    contentScale: ContentScale,
    alpha: Float,
    colorFilter: ColorFilter?,
) {
    if (painter != null) {
        Image(
            painter = painter,
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale,
            alpha = alpha,
            colorFilter = colorFilter,
        )
    } else {
        Box(modifier)
    }
}
