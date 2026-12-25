package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.DecodedFrames

/**
 * One presented frame of an animation: the **fully composited** canvas (disposal
 * methods, transparency overlay and frame offsets already applied), plus its
 * display duration.
 *
 * [delayMillis] is the normalised playback delay: raw GIF centiseconds ×10, with
 * the browser quirk applied: a stored delay of 0 or 1 centisecond means "as fast
 * as possible", which every major renderer clamps to 100 ms, so ImageKodec does
 * too. [delayRawCentiseconds] keeps the wire value for anyone who disagrees.
 *
 * Every encoder writes [delayMillis]. `encodeGif` looks at [delayRawCentiseconds] only when
 * [delayMillis] is 100, to write a stored 0 or 1 back as it was, so a caller that changes the
 * speed of an animation changes [delayMillis] alone.
 */
public class KiteFrame(
    public val bitmap: KiteBitmap,
    public val delayMillis: Int,
    public val delayRawCentiseconds: Int,
)

/**
 * A decoded animation: GIF, APNG, animated WebP and JPEG XL, and AVIF and HEIC image sequences all arrive in this shape.
 * Static images decode as a single frame, so [ImageKodec.decodeAnimation] is total
 * over every supported format.
 *
 * [loopCount] means the same thing in every format: `0` = loop forever,
 * `n > 0` = play the sequence `n` times. A file that carries no loop count at
 * all gets `1` (play once), which is what its absence has always meant in
 * practice.
 *
 * [loopCount] is a [Long] so APNG's full four-byte play field is preserved,
 * including counts above the PNG Third Edition integer limit accepted for
 * compatibility with deployed APNG writers.
 *
 * Every frame has the size of the canvas, [width] by [height], and a [KiteFrame.delayMillis] of 0 or
 * more. [frames] is a copy of the list given, so a later change to that list changes nothing here. The
 * bitmaps are not copied.
 *
 * @throws IllegalArgumentException if [frames] is empty, a frame has another size than the canvas or a
 *   negative delay, or [loopCount] is negative
 */
public class KiteAnimation @Throws(IllegalArgumentException::class) public constructor(
    public val width: Int,
    public val height: Int,
    frames: List<KiteFrame>,
    public val loopCount: Long,
) {
    public val frames: List<KiteFrame> = frames.toList()

    init {
        require(this.frames.isNotEmpty()) { "an animation needs at least one frame" }
        this.frames.forEachIndexed { i, frame ->
            val bitmap = frame.bitmap
            require(bitmap.width == width && bitmap.height == height) {
                "frame $i is ${bitmap.width}x${bitmap.height} in an animation of ${width}x$height"
            }
            require(frame.delayMillis >= 0) { "frame $i has a delay of ${frame.delayMillis} ms, which is negative" }
        }
        require(loopCount >= 0) { "an animation play count must not be negative" }
    }

    public val isAnimated: Boolean get() = frames.size > 1

    /** Sum of frame delays for one loop, in milliseconds. It stops at [Int.MAX_VALUE] instead of wrapping. */
    public val durationMillis: Int
        get() = frames.sumOf { it.delayMillis.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * What `ImageKodec.decodeAnimationFrames` returns after it has handed out every frame: the size of
 * the frames, how long each stays, in the order they came, and the [loopCount] of [KiteAnimation].
 */
public class KiteAnimationTiming internal constructor(
    public val width: Int,
    public val height: Int,
    public val delaysMillis: List<Int>,
    public val loopCount: Long,
) {
    internal constructor(decoded: DecodedFrames) :
        this(decoded.width, decoded.height, decoded.frames.map { it.delayMillis }, decoded.loopCount)

    public val frameCount: Int get() = delaysMillis.size
}
