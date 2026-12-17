package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.imagekodec.KiteBitmap

/**
 * What an animation decoder does to each frame before it keeps it: convert its colour, turn it, or
 * scale it. [keptWidth] by [keptHeight] is the size of the frame it keeps, which the kept check
 * counts; 0 means the size of the canvas, turned or not. The bitmap [map] gets can share the
 * decoder's live canvas, so it must not keep it.
 */
internal class FrameHook(val keptWidth: Int = 0, val keptHeight: Int = 0, val map: (KiteBitmap) -> KiteBitmap)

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
