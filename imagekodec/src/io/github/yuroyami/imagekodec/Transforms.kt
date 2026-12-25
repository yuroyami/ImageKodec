package io.github.yuroyami.imagekodec

/*
 * Geometric pixel operations on a decoded KiteBitmap. Pixel remaps copy packed
 * ints without colour maths or precision loss. A full-size cropped rectangle
 * and Orientation.Normal return the original bitmap, sharing its pixel array.
 *
 * They exist mostly so oriented can exist: EXIF orientation is unfixable
 * without rotate and flip, and "the photo is sideways" is the single most
 * common complaint about a decoder that ignores it.
 */

/** Rotate a quarter turn clockwise. Width and height swap. */
public fun KiteBitmap.rotated90(): KiteBitmap =
    // dst(x, y) = src(y, height - 1 - x)
    turned(origin = (height - 1) * width, alongRow = -width, alongColumn = 1)

/** Rotate a half turn. Dimensions are unchanged. */
public fun KiteBitmap.rotated180(): KiteBitmap {
    val out = IntArray(argb.size)
    var src = argb.size - 1
    for (i in out.indices) out[i] = argb[src--]
    return KiteBitmap(width, height, out)
}

/** Rotate a quarter turn counter-clockwise. Width and height swap. */
public fun KiteBitmap.rotated270(): KiteBitmap =
    // dst(x, y) = src(width - 1 - y, x)
    turned(origin = width - 1, alongRow = width, alongColumn = -1)

/** Mirror left-to-right. */
public fun KiteBitmap.flippedHorizontal(): KiteBitmap {
    val out = IntArray(argb.size)
    for (y in 0 until height) {
        val row = y * width
        for (x in 0 until width) out[row + x] = argb[row + (width - 1 - x)]
    }
    return KiteBitmap(width, height, out)
}

/** Mirror top-to-bottom. */
public fun KiteBitmap.flippedVertical(): KiteBitmap {
    val out = IntArray(argb.size)
    for (y in 0 until height) {
        argb.copyInto(out, destinationOffset = y * width, startIndex = (height - 1 - y) * width, endIndex = (height - y) * width)
    }
    return KiteBitmap(width, height, out)
}

/** Mirror across the main diagonal: `dst(x, y) = src(y, x)`. Axes swap. */
public fun KiteBitmap.transposed(): KiteBitmap = turned(origin = 0, alongRow = width, alongColumn = 1)

/** Mirror across the anti-diagonal. Axes swap. */
public fun KiteBitmap.transversed(): KiteBitmap =
    // dst(x, y) = src(width - 1 - y, height - 1 - x)
    turned(origin = argb.size - 1, alongRow = -width, alongColumn = -1)

/**
 * This bitmap with its axes swapped: the first output pixel is the source's at [origin], and the source index moves
 * by [alongRow] for a step right in the output and by [alongColumn] for a step down.
 */
private fun KiteBitmap.turned(origin: Int, alongRow: Int, alongColumn: Int): KiteBitmap {
    val dw = height
    val dh = width
    val out = IntArray(dw * dh)
    // An output row reads a source column, each pixel of it from another cache line. Within a tile the next rows read
    // the same lines again (#226).
    val side = 32
    for (top in 0 until dh step side) for (left in 0 until dw step side) {
        val right = minOf(left + side, dw)
        for (y in top until minOf(top + side, dh)) {
            var src = origin + y * alongColumn + left * alongRow
            for (at in y * dw + left until y * dw + right) {
                out[at] = argb[src]
                src += alongRow
            }
        }
    }
    return KiteBitmap(dw, dh, out)
}

/**
 * Apply an EXIF [orientation] so the result is oriented the way the camera meant
 * it to be seen. [Orientation.Normal] returns the same instance.
 */
public fun KiteBitmap.oriented(orientation: Orientation): KiteBitmap = when (orientation) {
    Orientation.Normal -> this
    Orientation.FlipHorizontal -> flippedHorizontal()
    Orientation.Rotate180 -> rotated180()
    Orientation.FlipVertical -> flippedVertical()
    Orientation.Transpose -> transposed()
    Orientation.Rotate90 -> rotated90()
    Orientation.Transverse -> transversed()
    Orientation.Rotate270 -> rotated270()
}

/**
 * Return the [width]×[height] region whose top-left corner is ([x], [y]).
 * A full-size rectangle returns this bitmap and shares its pixel array;
 * every smaller rectangle allocates and copies the selected pixels.
 *
 * @throws IllegalArgumentException if the rectangle is empty or reaches outside
 *   the bitmap: silently clamping a bad crop hides the caller's bug.
 */
@Throws(IllegalArgumentException::class)
public fun KiteBitmap.cropped(x: Int, y: Int, width: Int, height: Int): KiteBitmap {
    require(width > 0 && height > 0) { "crop size must be positive: ${width}x$height" }
    // Add in Long: near Int.MAX_VALUE the Int sum wraps negative and would pass.
    require(x >= 0 && y >= 0 && x.toLong() + width <= this.width && y.toLong() + height <= this.height) {
        "crop ${width}x$height at ($x, $y) is outside ${this.width}x${this.height}"
    }
    if (x == 0 && y == 0 && width == this.width && height == this.height) return this

    val out = IntArray(width * height)
    for (row in 0 until height) {
        val src = (y + row) * this.width + x
        argb.copyInto(out, destinationOffset = row * width, startIndex = src, endIndex = src + width)
    }
    return KiteBitmap(width, height, out)
}

// --- animation-wide versions ------------------------------------------------
// Frames are already fully composited, so transforming each one independently is
// correct: there is no inter-frame state left to keep consistent.

/** [oriented] applied to every frame, preserving delays and loop count. */
public fun KiteAnimation.oriented(orientation: Orientation): KiteAnimation {
    if (orientation == Orientation.Normal) return this
    return mapFrames { it.oriented(orientation) }
}

/**
 * [cropped] applied to every frame, preserving delays and loop count.
 * @throws IllegalArgumentException if the rectangle is empty or outside a frame
 */
@Throws(IllegalArgumentException::class)
public fun KiteAnimation.cropped(x: Int, y: Int, width: Int, height: Int): KiteAnimation =
    mapFrames { it.cropped(x, y, width, height) }

/** [rotated90] applied to every frame. */
public fun KiteAnimation.rotated90(): KiteAnimation = mapFrames { it.rotated90() }

/** [rotated180] applied to every frame. */
public fun KiteAnimation.rotated180(): KiteAnimation = mapFrames { it.rotated180() }

/** [rotated270] applied to every frame. */
public fun KiteAnimation.rotated270(): KiteAnimation = mapFrames { it.rotated270() }

/** [flippedHorizontal] applied to every frame. */
public fun KiteAnimation.flippedHorizontal(): KiteAnimation = mapFrames { it.flippedHorizontal() }

/** [flippedVertical] applied to every frame. */
public fun KiteAnimation.flippedVertical(): KiteAnimation = mapFrames { it.flippedVertical() }

/** [transposed] applied to every frame. */
public fun KiteAnimation.transposed(): KiteAnimation = mapFrames { it.transposed() }

/** [transversed] applied to every frame. */
public fun KiteAnimation.transversed(): KiteAnimation = mapFrames { it.transversed() }

private inline fun KiteAnimation.mapFrames(transform: (KiteBitmap) -> KiteBitmap): KiteAnimation {
    val mapped = frames.map { f ->
        KiteFrame(transform(f.bitmap), f.delayMillis, f.delayRawCentiseconds)
    }
    return KiteAnimation(
        width = mapped.first().bitmap.width,
        height = mapped.first().bitmap.height,
        frames = mapped,
        loopCount = loopCount,
    )
}
