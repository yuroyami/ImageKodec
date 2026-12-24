package io.github.yuroyami.imagekodec.coil

import androidx.compose.ui.graphics.ImageBitmap
import coil3.Canvas
import coil3.Image
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.compose.KiteAnimationBitmaps
import io.github.yuroyami.imagekodec.compose.toImageBitmap

/**
 * A [coil3.Image] carrying every frame of an animation. Coil's own machinery
 * treats it as a static image (drawing the first composited frame), which keeps
 * plain `AsyncImage` working everywhere; [KiteAsyncImage] detects this type in a
 * successful result and takes over playback with its own frame loop.
 *
 * [KiteImageDecoder] returns a [Display], whose frames are ready to draw. A request
 * with [decodedAnimation] gets a [Decoded], which has the decoded pixels.
 *
 * Unlike coil-gif's `AnimatedImageDrawable` wrapper, this image is **stateless**:
 * the frames are immutable and playback position lives in the composable, so
 * sharing one instance between targets and the memory cache is safe. [shareable]
 * therefore *may* be true: [KiteImageDecoder] sets it for animations whose
 * pixel bytes fit under its `maxCacheableAnimationBytes` threshold, which turns
 * a scroll-back in a list into a memory-cache hit instead of a full re-decode.
 * Oversized animations stay unshareable so one huge GIF can't evict the whole
 * cache.
 */
public sealed class KiteAnimationImage : Image {

    /** How many frames the animation has. */
    public val frameCount: Int get() = delaysMillis.size

    /** How long each frame stays up, in milliseconds. */
    public abstract val delaysMillis: List<Int>

    /** Total plays: 0 means forever, as in `KiteAnimation.loopCount`. */
    public abstract val loopCount: Long

    /** The bitmaps that every player of this image shares (#192). */
    internal abstract val bitmaps: KiteAnimationBitmaps

    /** The bitmap of the first frame, for a caller that treats this as a static image. */
    internal abstract fun firstFrame(): ImageBitmap

    private val drawer: (Canvas) -> Unit by lazy { firstFrame().drawer() }

    final override fun draw(canvas: Canvas) {
        drawer(canvas)
    }

    /**
     * An animation whose [frames] are ready to draw, the default result of [KiteImageDecoder].
     * Each frame exists once and never converts again, so [size] is what it holds (#198).
     * The frames are shared with the memory cache: do not draw into them.
     */
    public class Display internal constructor(
        frames: List<ImageBitmap>,
        override val delaysMillis: List<Int>,
        override val loopCount: Long,
        override val shareable: Boolean,
    ) : KiteAnimationImage() {

        public val frames: List<ImageBitmap> = frames.toList()

        override val width: Int = frames[0].width
        override val height: Int = frames[0].height
        override val size: Long = frames.size.toLong() * width * height * 4

        override val bitmaps: KiteAnimationBitmaps by lazy { KiteAnimationBitmaps(this.frames, delaysMillis, loopCount) }

        override fun firstFrame(): ImageBitmap = frames[0]
    }

    /**
     * An animation with its decoded pixels, the result of a request with [decodedAnimation].
     * While a [KiteAsyncImage] plays it, its frames exist a second time as bitmaps, and only
     * the first of those stays when no player shows it. [size] counts the decoded pixels and
     * that one bitmap.
     */
    public class Decoded(
        public val animation: KiteAnimation,
        override val shareable: Boolean = false,
    ) : KiteAnimationImage() {

        override val delaysMillis: List<Int> = animation.frames.map { it.delayMillis }
        override val loopCount: Long get() = animation.loopCount

        override val width: Int get() = animation.width
        override val height: Int get() = animation.height
        override val size: Long = (animation.frames.size + 1L) * animation.width * animation.height * 4

        override val bitmaps: KiteAnimationBitmaps by lazy { KiteAnimationBitmaps(animation) }

        override fun firstFrame(): ImageBitmap = animation.frames[0].bitmap.toImageBitmap()
    }
}

/**
 * Draws this bitmap at the origin of a canvas, through its matrix and clip. Coil's own image for a
 * Skia bitmap copies its pixels past both, and draws nothing into a canvas that records (#198).
 */
internal expect fun ImageBitmap.drawer(): (Canvas) -> Unit

/** Platform bitmap-backed [coil3.Image] from a [KiteBitmap] (static path). */
internal expect fun KiteBitmap.toCoilImage(shareable: Boolean): Image

/** Whether a memory-cached image can draw before its request ends: not an Android hardware bitmap (#191). */
internal expect fun Image.isPeekable(): Boolean
