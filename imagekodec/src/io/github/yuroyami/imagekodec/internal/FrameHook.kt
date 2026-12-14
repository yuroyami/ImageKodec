package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.imagekodec.KiteBitmap

/**
 * What an animation decoder does to each frame before it keeps it, for example scale it (#193).
 * The bitmap it gets can share the decoder's live canvas, so it must not keep it.
 */
internal typealias FrameHook = (KiteBitmap) -> KiteBitmap

/** The frame that [canvas] shows now: a copy, or what this hook makes of it, never the live canvas. */
internal fun FrameHook?.ofCanvas(width: Int, height: Int, canvas: IntArray): KiteBitmap {
    if (this == null) return KiteBitmap(width, height, canvas.copyOf())
    val out = this(KiteBitmap(width, height, canvas))
    return if (out.argb === canvas) KiteBitmap(width, height, canvas.copyOf()) else out
}

/** A frame the decoder made for this frame alone, passed through this hook. */
internal fun FrameHook?.ofFresh(bitmap: KiteBitmap): KiteBitmap = this?.invoke(bitmap) ?: bitmap
