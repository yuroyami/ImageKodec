package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteBitmap16
import io.github.yuroyami.imagekodec.KiteFrame

/**
 * What an animation decoder does to each frame before it keeps it: convert its colour, turn it, or
 * scale it. [keptWidth] by [keptHeight] is the size of the frame it keeps, which the kept check
 * counts; 0 means the size of the canvas, turned or not. The bitmap [map] gets can share the
 * decoder's live canvas, so it must not keep it.
 *
 * [sink], when given, takes each finished frame, and the decoder then keeps only its delays (#200).
 *
 * [mapWide] is set when the frames are deeper than 8 bits and convert their colour. The decoder then makes
 * its frames at 16 bits and passes them there, so that they convert before they narrow, as a still does (#326).
 */
internal class FrameHook(
    val keptWidth: Int = 0,
    val keptHeight: Int = 0,
    val sink: ((KiteFrame) -> Unit)? = null,
    val mapWide: ((KiteBitmap16) -> KiteBitmap)? = null,
    val map: (KiteBitmap) -> KiteBitmap,
)

/**
 * What an animation decoder gives: [frames] as its [FrameHook] left them, turned, scaled or handed to a
 * sink, for a canvas of [width] by [height]. The decoder states its own canvas, and the facade the one
 * the hook made of it. A [KiteAnimation] cannot stand for this, as its frames all have the canvas size.
 */
internal class DecodedFrames(val width: Int, val height: Int, val frames: List<KiteFrame>, val loopCount: Long) {
    constructor(animation: KiteAnimation) : this(animation.width, animation.height, animation.frames, animation.loopCount)

    fun toAnimation(): KiteAnimation = KiteAnimation(width, height, frames, loopCount)
}

/** The pixels a frame of a [width] by [height] canvas keeps after this hook. */
internal fun FrameHook?.keptPixels(width: Int, height: Int): Long =
    if (this != null && keptWidth > 0) keptWidth.toLong() * keptHeight else width.toLong() * height

/** The frame that [canvas] shows now: a copy, or what this hook makes of it, never the live canvas. */
internal fun FrameHook?.ofCanvas(width: Int, height: Int, canvas: IntArray): KiteBitmap {
    if (this == null) return KiteBitmap(width, height, canvas.copyOf())
    val out = map(KiteBitmap(width, height, canvas))
    return if (out.argb === canvas) KiteBitmap(width, height, canvas.copyOf()) else out
}

/** A frame the decoder made for this frame alone, passed through this hook. */
internal fun FrameHook?.ofFresh(bitmap: KiteBitmap): KiteBitmap = this?.map?.invoke(bitmap) ?: bitmap

/** Hands [frame] to the sink of this hook. Gives what the decoder keeps of it: all of it when there is no sink, else its delays. */
internal fun FrameHook?.kept(frame: KiteFrame): KiteFrame {
    val sink = this?.sink ?: return frame
    sink(frame)
    return KiteFrame(HANDED_OUT, frame.delayMillis, frame.delayRawCentiseconds)
}

/** Stands for the pixels of a frame that went to a sink. */
private val HANDED_OUT = KiteBitmap(1, 1, IntArray(1))
