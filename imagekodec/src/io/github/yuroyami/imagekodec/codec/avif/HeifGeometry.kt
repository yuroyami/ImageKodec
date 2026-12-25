package io.github.yuroyami.imagekodec.codec.avif

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.UnsupportedImageException

/**
 * The crop and the orientation that a sequence of HEIF transformative properties gives, applied
 * one after another. MIAF fixes their order (clean aperture, rotation, mirror); a file that is not
 * MIAF applies them in the order of its `ipma` association (ISO/IEC 23008-12 6.5.1) (#167).
 */
internal object HeifGeometry {

    /** Where the stored sample at ([x], [y]) of a [w] by [h] picture shows with [o], as EXIF defines the eight orientations. */
    fun map(o: Orientation, x: Int, y: Int, w: Int, h: Int): IntArray = when (o) {
        Orientation.Normal -> intArrayOf(x, y)
        Orientation.FlipHorizontal -> intArrayOf(w - 1 - x, y)
        Orientation.Rotate180 -> intArrayOf(w - 1 - x, h - 1 - y)
        Orientation.FlipVertical -> intArrayOf(x, h - 1 - y)
        Orientation.Transpose -> intArrayOf(y, x)
        Orientation.Rotate90 -> intArrayOf(h - 1 - y, x)
        Orientation.Transverse -> intArrayOf(h - 1 - y, w - 1 - x)
        Orientation.Rotate270 -> intArrayOf(y, w - 1 - x)
    }

    /**
     * [map] as steps, for a loop over every sample: where the first sample shows, how that place moves by one sample to
     * the right, and how it moves by one down, each as x and y.
     */
    fun steps(o: Orientation, w: Int, h: Int): IntArray {
        val at = map(o, 0, 0, w, h)
        val right = map(o, 1, 0, w, h)
        val down = map(o, 0, 1, w, h)
        return intArrayOf(at[0], at[1], right[0] - at[0], right[1] - at[1], down[0] - at[0], down[1] - at[1])
    }

    /**
     * The part of a [w] by [h] picture turned by [o] that lies on a canvas of [canvasWidth] by [canvasHeight] when
     * the picture's shown top left corner is at ([x], [y]): left, top, width and height in samples before the
     * turn, or null when none does. [undo] is [inverse] of [o].
     */
    fun visible(o: Orientation, undo: Orientation, w: Int, h: Int, x: Long, y: Long, canvasWidth: Int, canvasHeight: Int): IntArray? {
        val (dw, dh) = if (o.swapsAxes) h to w else w to h
        val left = maxOf(0, -x)
        val top = maxOf(0, -y)
        val right = minOf(dw.toLong(), canvasWidth - x)
        val bottom = minOf(dh.toLong(), canvasHeight - y)
        if (left >= right || top >= bottom) return null
        val a = map(undo, left.toInt(), top.toInt(), dw, dh)
        val b = map(undo, right.toInt() - 1, bottom.toInt() - 1, dw, dh)
        return intArrayOf(minOf(a[0], b[0]), minOf(a[1], b[1]), kotlin.math.abs(a[0] - b[0]) + 1, kotlin.math.abs(a[1] - b[1]) + 1)
    }

    /** [first], then [then]. Looked up, since the items of a file can hold a great many turns. */
    fun compose(first: Orientation, then: Orientation): Orientation = composed[first.ordinal * Orientation.entries.size + then.ordinal]

    private val composed = Orientation.entries.flatMap { first -> Orientation.entries.map { then -> found(first, then) } }

    /** [first], then [then]: found as the one orientation that moves every sample of a 3 by 2 picture alike. */
    private fun found(first: Orientation, then: Orientation): Orientation {
        val w = 3
        val h = 2
        val (w1, h1) = if (first.swapsAxes) h to w else w to h
        return Orientation.entries.first { o ->
            (0 until h).all { y ->
                (0 until w).all { x ->
                    val mid = map(first, x, y, w, h)
                    map(then, mid[0], mid[1], w1, h1).contentEquals(map(o, x, y, w, h))
                }
            }
        }
    }

    /** The orientation that undoes [o]. */
    fun inverse(o: Orientation): Orientation = Orientation.entries.first { compose(o, it) == Orientation.Normal }

    /**
     * Whether a picture of [w] by [h] with chroma subsampled by [subX] and [subY] can be cut to [crop] and turned by [o]
     * plane by plane. The cut has to start at a chroma sample, and where a turn starts from the far edge, that edge has
     * to end one: a chroma sample lies in the middle of its luma samples, so whole ones turn with them.
     */
    fun keepsChroma(crop: IntArray?, o: Orientation, w: Int, h: Int, subX: Int, subY: Int): Boolean {
        val (left, top, cw, ch) = (crop ?: intArrayOf(0, 0, w, h)).toList()
        val s = steps(o, cw, ch)
        return (subX == 0 || (left % 2 == 0 && (cw % 2 == 0 || s[2] + s[3] > 0))) &&
            (subY == 0 || (top % 2 == 0 && (ch % 2 == 0 || s[4] + s[5] > 0)))
    }

    /** [p] cut to [crop] and turned by [o], plane by plane. */
    fun transformed(p: AvifPlanes, crop: IntArray?, o: Orientation): AvifPlanes {
        if (crop == null && o == Orientation.Normal) return p
        val color = !p.monochrome
        if (color && !keepsChroma(crop, o, p.width, p.height, p.subX, p.subY)) {
            throw UnsupportedImageException("AVIF image cropped or turned across a chroma sample inside a derived image")
        }
        val (left, top, cw, ch) = (crop ?: intArrayOf(0, 0, p.width, p.height)).toList()
        fun columns(k: Int) = if (k > 0) AvifGrid.planeWidth(cw, p.subX) else cw
        fun rows(k: Int) = if (k > 0) AvifGrid.planeWidth(ch, p.subY) else ch
        val strides = IntArray(p.planes.size) { k -> if (o.swapsAxes) rows(k) else columns(k) }
        val planes = Array(p.planes.size) { k ->
            val w = columns(k)
            val h = rows(k)
            val from = (top shr (if (k > 0) p.subY else 0)) * p.strides[k] + (left shr (if (k > 0) p.subX else 0))
            val s = steps(o, w, h)
            val first = s[1] * strides[k] + s[0]
            val right = s[3] * strides[k] + s[2]
            val down = s[5] * strides[k] + s[4]
            val out = ShortArray(w * h)
            for (y in 0 until h) for (x in 0 until w) out[first + right * x + down * y] = p.planes[k][from + y * p.strides[k] + x]
            out
        }
        return if (o.swapsAxes) AvifPlanes(ch, cw, p.depth, p.subY, p.subX, planes, strides, p.fullRange)
        else AvifPlanes(cw, ch, p.depth, p.subX, p.subY, planes, strides, p.fullRange)
    }

    /**
     * Plane 0 of [p], which covers a [w] by [h] picture cut to [crop] and turned by [o], laid back over the whole
     * picture as it was before. The samples outside the cut, which nothing shows, are 0.
     */
    fun undone(p: AvifPlanes, crop: IntArray?, o: Orientation, w: Int, h: Int): AvifPlanes {
        if (crop == null && o == Orientation.Normal) return p
        val (left, top, cw, ch) = (crop ?: intArrayOf(0, 0, w, h)).toList()
        if (p.width != (if (o.swapsAxes) ch else cw) || p.height != (if (o.swapsAxes) cw else ch)) {
            throw ImageDecodeException("AVIF: the alpha image is ${p.width} by ${p.height}, over a picture cut to $cw by $ch and turned ($o)")
        }
        val s = steps(o, cw, ch)
        val first = s[1] * p.strides[0] + s[0]
        val right = s[3] * p.strides[0] + s[2]
        val down = s[5] * p.strides[0] + s[4]
        val out = ShortArray(w * h)
        for (y in 0 until ch) for (x in 0 until cw) out[(top + y) * w + left + x] = p.planes[0][first + right * x + down * y]
        return AvifPlanes(w, h, p.depth, 0, 0, arrayOf(out), intArrayOf(w), p.fullRange)
    }

    /**
     * The crop, as left, top, width and height in stored samples, or null for none, and the
     * orientation of [steps] applied in order to a [width] by [height] picture. [crop] gives a clean
     * aperture's rectangle for the size the picture shows at that step, or null to leave it out.
     */
    fun fold(width: Int, height: Int, steps: List<AvifProperty>, crop: (AvifProperty.CleanAperture, Int, Int) -> IntArray?, orient: (AvifProperty.Rotation?, AvifProperty.Mirror?) -> Orientation): Pair<IntArray?, Orientation> {
        var x = 0
        var y = 0
        var w = width
        var h = height
        var o = Orientation.Normal
        for (step in steps) {
            when (step) {
                is AvifProperty.Rotation -> o = compose(o, orient(step, null))
                is AvifProperty.Mirror -> o = compose(o, orient(null, step))
                is AvifProperty.CleanAperture -> {
                    val (dw, dh) = if (o.swapsAxes) h to w else w to h
                    val r = crop(step, dw, dh) ?: continue
                    // The shown rectangle's corners, taken back to stored samples of the crop so far.
                    val inv = inverse(o)
                    val a = map(inv, r[0], r[1], dw, dh)
                    val b = map(inv, r[0] + r[2] - 1, r[1] + r[3] - 1, dw, dh)
                    x += minOf(a[0], b[0])
                    y += minOf(a[1], b[1])
                    w = kotlin.math.abs(a[0] - b[0]) + 1
                    h = kotlin.math.abs(a[1] - b[1]) + 1
                }
                else -> {}
            }
        }
        val rect = if (x == 0 && y == 0 && w == width && h == height) null else intArrayOf(x, y, w, h)
        return rect to o
    }
}
