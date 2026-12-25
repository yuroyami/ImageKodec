package io.github.yuroyami.imagekodec

/**
 * Downscale to fit inside [maxWidth]×[maxHeight], preserving aspect ratio, using
 * box (area-average) filtering: each destination pixel averages the source pixels
 * under it, each weighted by the part of it that lies in the bin, so a thin line
 * keeps the same contrast wherever it falls and thumbnails don't shimmer the way
 * nearest-neighbor ones do.
 *
 * Color channels average **alpha-weighted** (premultiply, average, unpremultiply):
 * a fully transparent pixel contributes nothing to a bin's RGB, so transparent
 * padding (whose RGB is usually black) doesn't smear dark halos into the edges
 * of GIF/PNG thumbnails. For fully opaque input this reduces exactly to the
 * plain per-channel mean.
 *
 * Never upscales: if the bitmap already fits, the same instance returns.
 *
 * This is a post-decode scale: the decoder still materialises the full-size
 * image transiently. What it saves is *retained* memory (the thumbnail you keep
 * vs the 12MP original). [ImageKodec.decodeScaled] gives the same size from the
 * encoded bytes, and shrinks a JPEG, JPEG 2000 or JPEG XR image, or a HEIC or AVIF grid, while it
 * decodes.
 *
 * @throws IllegalArgumentException if either target dimension is not positive
 */
@Throws(IllegalArgumentException::class)
public fun KiteBitmap.scaled(maxWidth: Int, maxHeight: Int): KiteBitmap {
    require(maxWidth > 0 && maxHeight > 0) { "target must be positive: ${maxWidth}x$maxHeight" }
    val (dw, dh) = fittedSize(width, height, maxWidth, maxHeight) ?: return this
    return downscaledTo(dw, dh)
}

/**
 * The size [scaled] gives a [width] by [height] image for a [maxWidth] by [maxHeight] box, or null
 * when the image already fits. [ImageKodec.decodeScaled] sizes from it too.
 */
internal fun fittedSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int>? {
    if (width <= maxWidth && height <= maxHeight) return null
    return if (maxWidth.toLong() * height <= maxHeight.toLong() * width) {
        maxWidth to maxOf(1, (height.toLong() * maxWidth / width).toInt())
    } else {
        maxOf(1, (width.toLong() * maxHeight / height).toInt()) to maxHeight
    }
}

/**
 * Downscale to exactly [targetWidth]×[targetHeight] with [scaled]'s alpha-weighted
 * box filter. The caller chooses the aspect ratio; this operation does not fit
 * the requested dimensions inside another box. Equal dimensions return this
 * instance.
 *
 * @throws IllegalArgumentException if either dimension is not positive or
 *   exceeds the corresponding source dimension
 */
@Throws(IllegalArgumentException::class)
public fun KiteBitmap.downscaledTo(targetWidth: Int, targetHeight: Int): KiteBitmap {
    require(targetWidth in 1..width && targetHeight in 1..height) {
        "downscale target ${targetWidth}x$targetHeight outside ${width}x$height"
    }
    if (width == targetWidth && height == targetHeight) return this
    val dw = targetWidth
    val dh = targetHeight

    // An area-average filter weights each source pixel by the part of it inside the bin. Both
    // axes are scaled by the destination size, so the weights are whole numbers and every target
    // gives the same pixels: source pixel x covers [x * dw, (x + 1) * dw) and bin d covers
    // [d * sw, (d + 1) * sw). A pixel that straddles two bins counts in each by its share (#122).
    val xs = AxisBins(width, dw)
    val ys = AxisBins(height, dh)
    // Each bin covers width * height scaled units, the sum of its weights.
    val area = width.toDouble() * height

    val out = IntArray(dw * dh)
    for (dy in 0 until dh) {
        if (dy > 0) ys.next()
        xs.reset()
        for (dx in 0 until dw) {
            if (dx > 0) xs.next()
            var sumA = 0.0
            var sumR = 0.0
            var sumG = 0.0
            var sumB = 0.0
            for (y in ys.first..ys.last) {
                val wy = ys.weight(y).toDouble()
                xs.sumRow(argb, y * width) { a, r, g, b ->
                    sumA += a * wy
                    sumR += r * wy
                    sumG += g * wy
                    sumB += b * wy
                }
            }
            out[dy * dw + dx] = averaged(sumA, sumR, sumG, sumB, area)
        }
    }
    return KiteBitmap(dw, dh, out)
}

/**
 * The pixel of a bin of [area] scaled units, from its alpha and its alpha-weighted colours, each rounded to nearest.
 *
 * The sums are whole numbers in a `Double`, which divides much faster than a 64-bit integer, most of all on
 * JavaScript. The result is exact. No sum passes 255 * 255 * [area], which is below 2^47, so none is rounded. The
 * numerators x take half of the whole divisor y, so they are multiples of 1/2, and a quotient x / y below the whole
 * number q is at least 1 / (2 * y) below it. It could round up to q only from q / 2^53 or less, and 1 / (2 * y) is
 * more than that while 2 * q * y, at most 2 * (x + y) and so about 2^48, is below 2^53.
 */
internal fun averaged(a: Double, r: Double, g: Double, b: Double, area: Double): Int = if (a == 0.0) {
    0
} else {
    val half = a * 0.5
    (((a + area * 0.5) / area).toInt() shl 24) or
        (((r + half) / a).toInt() shl 16) or
        (((g + half) / a).toInt() shl 8) or
        ((b + half) / a).toInt()
}

/**
 * [downscaledTo] fed one source row at a time, top to bottom, so that a decoder can scale a band
 * of rows and drop it (#151). Each output pixel sums the same whole-number products as
 * [downscaledTo] and divides them the same way, so the result is the same, pixel for pixel. It
 * keeps the sums of one output row.
 */
internal class BandScaler(
    private val sourceWidth: Int,
    private val sourceHeight: Int,
    private val targetWidth: Int,
    private val targetHeight: Int,
) {
    init {
        require(targetWidth in 1..sourceWidth && targetHeight in 1..sourceHeight) {
            "downscale target ${targetWidth}x$targetHeight outside ${sourceWidth}x$sourceHeight"
        }
    }

    private val xs = AxisBins(sourceWidth, targetWidth)
    private val ys = AxisBins(sourceHeight, targetHeight)
    private val area = sourceWidth.toDouble() * sourceHeight

    /** A, R, G and B sums of the output row under way, interleaved by pixel. */
    private val sums = DoubleArray(4 * targetWidth)
    private val out = IntArray(targetWidth * targetHeight)
    private var rowsIn = 0
    private var rowsOut = 0

    /** Adds the next source row, [sourceWidth] pixels of [argb] from [offset]. */
    fun add(argb: IntArray, offset: Int) {
        check(rowsIn < sourceHeight) { "all $sourceHeight rows were already added" }
        val y = rowsIn++
        sum(ys.weight(y), argb, offset)
        if (y < ys.last) return
        finish()
        if (rowsOut == targetHeight) return
        ys.next()
        // The row straddles two bins, and the second one starts with the rest of it.
        if (ys.first == y) sum(ys.firstWeight, argb, offset)
    }

    private fun sum(weight: Int, argb: IntArray, offset: Int) {
        val wy = weight.toDouble()
        xs.reset()
        for (dx in 0 until targetWidth) {
            if (dx > 0) xs.next()
            val s = dx * 4
            xs.sumRow(argb, offset) { a, r, g, b ->
                sums[s] += a * wy
                sums[s + 1] += r * wy
                sums[s + 2] += g * wy
                sums[s + 3] += b * wy
            }
        }
    }

    private fun finish() {
        val row = rowsOut++ * targetWidth
        for (dx in 0 until targetWidth) {
            val s = dx * 4
            out[row + dx] = averaged(sums[s], sums[s + 1], sums[s + 2], sums[s + 3], area)
        }
        sums.fill(0.0)
    }

    /** The scaled image, once every source row is in. */
    fun result(): KiteBitmap {
        check(rowsIn == sourceHeight) { "$rowsIn of $sourceHeight rows added" }
        return KiteBitmap(targetWidth, targetHeight, out)
    }
}

/** How many pixels an `Int` sums: each adds at most 255 * 255, a full colour times a full alpha. */
private const val INT_SUM_PIXELS = Int.MAX_VALUE / (255 * 255)

/**
 * Walks the bins of one axis of [sourceSize] pixels scaled to [destinationSize]: the first and the last source pixel
 * of the bin it stands on and the overlap of those two with it, in units of 1 / [destinationSize] of a pixel. A pixel
 * between them lies in the bin whole and weighs [destinationSize]. Nothing is tabled, so a scale allocates only its
 * output.
 */
private class AxisBins(private val sourceSize: Int, val destinationSize: Int) {
    private val pixels = sourceSize / destinationSize
    private val rest = sourceSize % destinationSize

    var first = 0
        private set
    var last = 0
        private set
    var firstWeight = 0
        private set
    var lastWeight = 0
        private set

    /** Where the next bin starts: a source pixel, and how much of it belongs to this bin. */
    private var end = 0
    private var endShare = 0

    init {
        reset()
    }

    /** Goes to the first bin. */
    fun reset() {
        end = 0
        endShare = 0
        next()
    }

    /** Goes to the next bin. */
    fun next() {
        first = end
        firstWeight = destinationSize - endShare
        end += pixels
        if (endShare >= destinationSize - rest) {
            end++
            endShare -= destinationSize - rest
        } else {
            endShare += rest
        }
        last = if (endShare == 0) end - 1 else end
        lastWeight = if (endShare == 0) destinationSize else endShare
    }

    /** The overlap of source pixel [x], which is in the bin, with it. */
    fun weight(x: Int): Int = if (x == first) firstWeight else if (x == last) lastWeight else destinationSize

    /**
     * Hands [add] the sums of alpha, and of red, green and blue times alpha, over the pixels of the bin in the row of
     * [argb] that starts at [offset], each weighted by its overlap.
     */
    inline fun sumRow(argb: IntArray, offset: Int, add: (a: Double, r: Double, g: Double, b: Double) -> Unit) {
        var a = 0.0
        var r = 0.0
        var g = 0.0
        var b = 0.0
        var x = offset + first
        if (firstWeight != destinationSize) {
            val p = argb[x++]
            val pa = p ushr 24
            val weight = firstWeight.toDouble()
            a = pa * weight
            r = ((p ushr 16) and 0xFF) * pa * weight
            g = ((p ushr 8) and 0xFF) * pa * weight
            b = (p and 0xFF) * pa * weight
        }
        // The pixels that lie in the bin whole share a weight, so one product weights their sums.
        val to = if (lastWeight != destinationSize) offset + last else offset + last + 1
        while (x < to) {
            val stop = if (to - x > INT_SUM_PIXELS) x + INT_SUM_PIXELS else to
            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            while (x < stop) {
                val p = argb[x++]
                val pa = p ushr 24
                sumA += pa
                sumR += ((p ushr 16) and 0xFF) * pa
                sumG += ((p ushr 8) and 0xFF) * pa
                sumB += (p and 0xFF) * pa
            }
            val weight = destinationSize.toDouble()
            a += sumA * weight
            r += sumR * weight
            g += sumG * weight
            b += sumB * weight
        }
        if (lastWeight != destinationSize) {
            val p = argb[to]
            val pa = p ushr 24
            val weight = lastWeight.toDouble()
            a += pa * weight
            r += ((p ushr 16) and 0xFF) * pa * weight
            g += ((p ushr 8) and 0xFF) * pa * weight
            b += (p and 0xFF) * pa * weight
        }
        add(a, r, g, b)
    }
}

/**
 * Downscale every frame of an animation to fit inside [maxWidth]×[maxHeight]
 * (same box filter and aspect handling as [KiteBitmap.scaled]), preserving
 * delays and the loop count. This is where animated memory goes: a full-screen
 * GIF shown as an avatar keeps W×H×4 bytes *per frame* unless scaled down.
 *
 * Never upscales: if the canvas already fits, the same instance returns.
 *
 * @throws IllegalArgumentException if either target dimension is not positive
 */
@Throws(IllegalArgumentException::class)
public fun KiteAnimation.scaled(maxWidth: Int, maxHeight: Int): KiteAnimation {
    require(maxWidth > 0 && maxHeight > 0) { "target must be positive: ${maxWidth}x$maxHeight" }
    if (width <= maxWidth && height <= maxHeight) return this
    return mapScaled { it.scaled(maxWidth, maxHeight) }
}

/**
 * Downscale every frame to exactly [targetWidth]×[targetHeight] with
 * [KiteBitmap.downscaledTo], preserving delays and the play count. Equal canvas
 * dimensions return this instance.
 *
 * @throws IllegalArgumentException if either dimension is not positive or
 *   exceeds the corresponding canvas or frame dimension
 */
@Throws(IllegalArgumentException::class)
public fun KiteAnimation.downscaledTo(targetWidth: Int, targetHeight: Int): KiteAnimation {
    require(targetWidth in 1..width && targetHeight in 1..height) {
        "downscale target ${targetWidth}x$targetHeight outside ${width}x$height"
    }
    if (width == targetWidth && height == targetHeight) return this
    return mapScaled { it.downscaledTo(targetWidth, targetHeight) }
}

private fun KiteAnimation.mapScaled(transform: (KiteBitmap) -> KiteBitmap): KiteAnimation {
    val scaledFrames = frames.map { f ->
        KiteFrame(
            bitmap = transform(f.bitmap),
            delayMillis = f.delayMillis,
            delayRawCentiseconds = f.delayRawCentiseconds,
        )
    }
    return KiteAnimation(
        width = scaledFrames.first().bitmap.width,
        height = scaledFrames.first().bitmap.height,
        frames = scaledFrames,
        loopCount = loopCount,
    )
}

/**
 * This bitmap with each block of [reduction] by [reduction] pixels averaged into one, weighted
 * by alpha as [scaled] averages: `ceil(width / reduction)` by `ceil(height / reduction)`
 * pixels, where a block at the right or bottom edge averages the pixels it has.
 */
internal fun KiteBitmap.reducedBy(reduction: Int): KiteBitmap {
    if (reduction <= 1) return this
    val dw = (width + reduction - 1) / reduction
    val dh = (height + reduction - 1) / reduction
    val out = IntArray(dw * dh)
    for (oy in 0 until dh) {
        for (ox in 0 until dw) {
            var a = 0L
            var r = 0L
            var g = 0L
            var b = 0L
            var n = 0
            for (y in oy * reduction until minOf((oy + 1) * reduction, height)) {
                for (x in ox * reduction until minOf((ox + 1) * reduction, width)) {
                    val p = argb[y * width + x]
                    n++
                    if (p ushr 24 == 0) continue
                    val pa = (p ushr 24).toLong()
                    a += pa
                    r += ((p shr 16) and 0xFF) * pa
                    g += ((p shr 8) and 0xFF) * pa
                    b += (p and 0xFF) * pa
                }
            }
            out[oy * dw + ox] = if (a == 0L) {
                0
            } else {
                val oa = ((a + n / 2) / n).toInt()
                val or = ((r + a / 2) / a).toInt()
                val og = ((g + a / 2) / a).toInt()
                val ob = ((b + a / 2) / a).toInt()
                (oa shl 24) or (or shl 16) or (og shl 8) or ob
            }
        }
    }
    return KiteBitmap(dw, dh, out)
}
