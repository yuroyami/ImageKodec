package io.github.yuroyami.imagekodec.coil

import coil3.Canvas
import coil3.Image
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.compose.KiteAnimationBitmaps

/**
 * A [coil3.Image] carrying a full decoded [animation]. Coil's own machinery
 * treats it as a static image (drawing the first composited frame), which keeps
 * plain `AsyncImage` working everywhere; [KiteAsyncImage] detects this type in a
 * successful result and takes over playback with its own frame loop.
 *
 * Unlike coil-gif's `AnimatedImageDrawable` wrapper, this image is **stateless**:
 * the frames are immutable and playback position lives in the composable, so
 * sharing one instance between targets and the memory cache is safe. [shareable]
 * therefore *may* be true: [KiteImageDecoder] sets it for animations whose
 * pixel bytes fit under its `maxCacheableAnimationBytes` threshold, which turns
 * a scroll-back in a list into a memory-cache hit instead of a full re-decode.
 * Oversized animations stay unshareable so one huge GIF can't evict the whole
 * cache. [size] counts the decoded pixels and one converted frame, the first,
 * which stays while no player shows the animation.
 *
 * Every [KiteAsyncImage] that shows this image shares one set of converted frames,
 * so a frame converts once while any of them plays it (#192).
 */
public class KiteAnimationImage(
    public val animation: KiteAnimation,
    override val shareable: Boolean = false,
) : Image {

    override val size: Long =
        (animation.frames.size + 1L) * animation.width * animation.height * 4

    /** The converted frames that every player of this image shares. */
    internal val bitmaps: KiteAnimationBitmaps by lazy { KiteAnimationBitmaps(animation) }

    override val width: Int get() = animation.width
    override val height: Int get() = animation.height

    private val firstFrame: Image by lazy {
        animation.frames.first().bitmap.toCoilImage(shareable = true)
    }

    override fun draw(canvas: Canvas) {
        firstFrame.draw(canvas)
    }
}

/** Platform bitmap-backed [coil3.Image] from a [KiteBitmap] (static path). */
internal expect fun KiteBitmap.toCoilImage(shareable: Boolean): Image

/** Whether a memory-cached image can draw before its request ends: not an Android hardware bitmap (#191). */
internal expect fun Image.isPeekable(): Boolean
