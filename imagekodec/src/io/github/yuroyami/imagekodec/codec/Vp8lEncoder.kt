package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.archivekodec.codec.huffman.HuffmanCode
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.internal.flate.ByteArrayBuilder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2

/**
 * Lossless WebP (VP8L) encoder, written against the WebP Lossless Bitstream Specification
 * (RFC 9649) and shaped like libwebp's own encoder: the image is coded as a palette or through
 * the subtract-green, predictor and cross-colour transforms, each predictor and colour transform
 * chosen per tile by the entropy it leaves; then LZ77 with VP8L's two-dimensional distance codes,
 * a colour cache whose size is picked by the cost it saves, and canonical prefix codes no longer
 * than 15 bits, one group of them for the whole image or, through the entropy image, one for each
 * cluster of tiles with alike statistics. An entropy estimate picks the transforms (#294); the
 * highest effort writes every candidate and keeps the smallest.
 *
 * Costs are whole numbers of 1/4096 bit in a Double, which holds them exactly, so their sums do
 * not depend on the order of the terms and every target makes the same choices.
 */
internal object Vp8lEncoder {
    private const val NUM_LITERAL_CODES = 256
    private const val NUM_LENGTH_CODES = 24
    private const val NUM_DISTANCE_CODES = 40
    private const val CODE_LENGTH_CODES = 19
    private const val FIRST_CACHE_CODE = NUM_LITERAL_CODES + NUM_LENGTH_CODES
    private const val MAX_LENGTH = 4096
    private const val MAX_DISTANCE = (1 shl 20) - 120
    private const val MAX_CACHE_BITS = 10
    private const val MAX_META_BITS = 9
    private const val ARGB_BLACK = 0xFF000000.toInt()

    /** Pixels between two cancellation checks: some milliseconds of any stage. */
    private const val CHECK_PIXELS = 1 shl 16

    private val CODE_LENGTH_CODE_ORDER = intArrayOf(17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15)

    /** The 120 (y, x) offsets of the distance plane codes, as the decoder derives them. */
    private val CODE_TO_PLANE: IntArray = run {
        data class Offset(val distanceSquared: Int, val y: Int, val x: Int)
        val candidates = ArrayList<Offset>(120)
        for (y in 0..7) for (xCode in 0..15) {
            val x = 8 - xCode
            if (y == 0 && x < 1) continue
            candidates.add(Offset(x * x + y * y, y, x))
        }
        candidates.sortWith(compareBy<Offset> { it.distanceSquared }.thenByDescending { it.y }.thenByDescending { it.x })
        IntArray(candidates.size) { (candidates[it].y shl 4) or (8 - candidates[it].x) }
    }

    /** What one call may spend, and the check that stops it. */
    private class Run(val effort: Int, private val cancel: (() -> Unit)?) {
        /** The candidates of each hash chain that LZ77 compares. */
        val chain = when (effort) { 1 -> 8; 2 -> 32; else -> 128 }

        fun check() {
            cancel?.invoke()
        }
    }

    /** The ways to code an image: the transforms before the entropy-coded pixels. */
    private enum class Transforms { Palette, PredictedPalette, GreenAndPredictor, Predictor, None }

    /**
     * The VP8L bitstream of [bitmap], from its signature byte. [effort] 1 to 3 is that of
     * `WebpEncodeOptions`, and [cancel] runs between tiles and rows.
     */
    fun encode(bitmap: KiteBitmap, effort: Int = 2, cancel: (() -> Unit)? = null): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        require(w <= 16384 && h <= 16384) { "a lossless WebP is at most 16384 pixels a side, not ${w}x$h" }
        val run = Run(effort, cancel)
        run.check()
        val argb = bitmap.argb
        val alpha = argb.any { (it ushr 24) != 0xFF }
        val palette = Palette.of(argb)
        var best: BitWriter? = null
        for (transforms in candidates(run, argb, w, h, palette)) {
            val out = BitWriter()
            out.write(0x2F, 8)
            out.write(w - 1, 14)
            out.write(h - 1, 14)
            out.write(if (alpha) 1 else 0, 1)
            out.write(0, 3)
            when (transforms) {
                Transforms.Palette -> paletteImage(run, out, argb, w, h, palette!!, predicted = false)
                Transforms.PredictedPalette -> paletteImage(run, out, argb, w, h, palette!!, predicted = true)
                Transforms.GreenAndPredictor -> transformedImage(run, out, argb, w, h, subtractGreen = true)
                Transforms.Predictor -> transformedImage(run, out, argb, w, h, subtractGreen = false)
                Transforms.None -> {
                    out.write(0, 1)
                    entropyCoded(run, out, argb, w, h, topLevel = true)
                }
            }
            if (best == null || out.bitCount < best.bitCount) best = out
        }
        return best!!.toByteArray()
    }

    /** The candidates to code: every one at effort 3 and for a small image, else those that look smallest, one at effort 1. */
    private fun candidates(run: Run, p: IntArray, w: Int, h: Int, palette: Palette?): List<Transforms> {
        val all = ArrayList<Transforms>()
        if (palette != null) {
            all += Transforms.Palette
            // Past 16 colours an index takes a whole pixel, and the predictor can then smooth
            // the index image the way it smooths colours, as libwebp's palette-and-spatial mode does.
            if (palette.colors.size > 16) all += Transforms.PredictedPalette
        }
        all += Transforms.GreenAndPredictor
        all += Transforms.Predictor
        all += Transforms.None
        if (run.effort >= 3 || (run.effort == 2 && p.size <= SMALL_IMAGE)) return all
        if (palette != null && palette.colors.size <= 16) return listOf(Transforms.Palette)
        val estimates = Estimates(run, p, w, h, palette)
        // Copies make up most of a drawing or a screenshot, and no estimate here foresees them.
        if (run.effort == 2 && estimates.counted - estimates.repeated < p.size / 2) return all
        val least = all.minOf { estimates.bits[it.ordinal] }
        if (run.effort == 1) return listOf(all.first { estimates.bits[it.ordinal] == least })
        return all.filter {
            // Noise in each channel blurs the estimate by a few hundredths. And a predictor picked for
            // each tile leaves the two copies of a repeat different, so untouched pixels can win where
            // a good part of the picture repeats.
            estimates.bits[it.ordinal] * 10 <= least * 11 || (it == Transforms.None && estimates.repeated > estimates.counted / 8)
        }
    }

    /**
     * About how many [bits] each of [Transforms] leaves: the entropy of the pixels, or of what is
     * left of them after their left neighbour, which stands in for the predictors. A pixel like the
     * one to its left or above it goes into a copy and is not [counted], as in libwebp's
     * `AnalyzeEntropy`.
     */
    private class Estimates(run: Run, p: IntArray, w: Int, h: Int, palette: Palette?) {
        val bits = DoubleArray(Transforms.entries.size) { Double.MAX_VALUE }
        var counted = 0
            private set

        /** About how many of them repeat a run of pixels that a copy can reach. */
        var repeated = 0
            private set

        init {
            // One run in 16, picked by its first two pixels so that both ends of a repeat pick the same ones.
            val seen = IntArray(1 shl 16) { -1 }
            val plain = IntArray(4 * 256)
            val left = IntArray(4 * 256)
            val green = IntArray(2 * 256)
            val index = IntArray(256)
            val leftIndex = IntArray(256)
            var lastIndex = 0
            for (y in 0 until h) {
                if (y and 63 == 0) run.check()
                for (x in 0 until w) {
                    val i = y * w + x
                    val px = p[i]
                    val before = if (i > 0) p[i - 1] else ARGB_BLACK
                    if (px == before || (y > 0 && px == p[i - w])) continue
                    counted++
                    if (i + REPEAT <= p.size && (px * 0x1e35a7bd + p[i + 1]) * 0x2545F491 ushr 28 == 0) {
                        var hash = 0
                        for (k in 0 until REPEAT) hash = (hash + p[i + k]) * 0x1e35a7bd
                        val slot = hash ushr 16
                        val j = seen[slot]
                        if (j >= 0 && i - j <= MAX_DISTANCE && matchLength(p, i, j, REPEAT) == REPEAT) repeated += 16
                        seen[slot] = i
                    }
                    count(plain, px)
                    val d = subPixels(px, before)
                    count(left, d)
                    val g = d ushr 8
                    green[((d ushr 16) - g) and 0xFF]++
                    green[256 + ((d - g) and 0xFF)]++
                    if (palette != null) {
                        val k = palette.index(px)
                        index[k]++
                        leftIndex[(k - lastIndex) and 0xFF]++
                        lastIndex = k
                    }
                }
            }
            val n = counted
            // The images of the predictors and the colour transform: a mode and three multipliers a tile.
            val tile = 1 shl tileBits(w, h)
            val tiles = ((w + tile - 1) / tile).toDouble() * ((h + tile - 1) / tile) * 14 * COST_ONE
            val predicted = tiles + entropy(left, 0, 256, n) + entropy(left, 512, 768, n)
            var plainBits = 0.0
            for (c in 0 until 4) plainBits += entropy(plain, c * 256, c * 256 + 256, n)
            bits[Transforms.None.ordinal] = plainBits
            bits[Transforms.Predictor.ordinal] = predicted + entropy(left, 256, 512, n) + entropy(left, 768, 1024, n)
            bits[Transforms.GreenAndPredictor.ordinal] = predicted + entropy(green, 0, 256, n) + entropy(green, 256, 512, n)
            if (palette != null) {
                val table = palette.colors.size * 8.0 * COST_ONE
                bits[Transforms.Palette.ordinal] = table + entropy(index, 0, 256, n)
                if (palette.colors.size > 16) bits[Transforms.PredictedPalette.ordinal] = table + tiles + entropy(leftIndex, 0, 256, n)
            }
        }
    }

    /** The pixels of a run that count as repeated: shorter ones are chance in the noise of a dark photo. */
    private const val REPEAT = 8

    /** Up to this many pixels, effort 2 codes every candidate: the estimates err most where there is least to count. */
    private const val SMALL_IMAGE = 1 shl 14

    // --- costs ----------------------------------------------------------------------

    /** One bit, in the unit of the costs. */
    private const val COST_ONE = 4096.0

    private fun rounded(v: Double): Double = floor(v * COST_ONE + 0.5)

    /** c log2 c for the counts most histograms hold, computed once. */
    private val XLOG2X: DoubleArray by lazy { DoubleArray(1 shl 16) { c -> if (c == 0) 0.0 else rounded(c * log2(c.toDouble())) } }

    private fun xlog2x(c: Int): Double = if (c < XLOG2X.size) XLOG2X[c] else rounded(c * log2(c.toDouble()))

    /** The entropy of the [n] symbols these counts hold. */
    private fun entropy(histogram: IntArray, from: Int, to: Int, n: Int): Double {
        var sum = 0.0
        for (k in from until to) sum += xlog2x(histogram[k])
        return xlog2x(n) - sum
    }

    /** Counts the alpha, red, green and blue of [r], 256 bins each. */
    private fun count(h: IntArray, r: Int) {
        h[r ushr 24]++
        h[256 + ((r ushr 16) and 0xFF)]++
        h[512 + ((r ushr 8) and 0xFF)]++
        h[768 + (r and 0xFF)]++
    }

    // --- palette --------------------------------------------------------------------

    /** The colours of an image, sorted, with their places in an open hash table. */
    private class Palette private constructor(val colors: IntArray) {
        private val slots = IntArray(1024) { -1 }

        init {
            for (i in colors.indices) slots[slot(slots, colors, colors[i])] = i
        }

        fun index(color: Int): Int = slots[slot(slots, colors, color)]

        companion object {
            /** The place of [color] in [slots], or the free one it goes to. */
            private fun slot(slots: IntArray, colors: IntArray, color: Int): Int {
                var s = (color * 0x1e35a7bd) ushr 22
                while (slots[s] >= 0 && colors[slots[s]] != color) s = (s + 1) and 1023
                return s
            }

            /** The palette of [argb] when it has 256 colours or fewer. */
            fun of(argb: IntArray): Palette? {
                val colors = IntArray(256)
                val slots = IntArray(1024) { -1 }
                var size = 0
                var last = argb[0].inv()
                for (p in argb) {
                    if (p == last) continue
                    last = p
                    val s = slot(slots, colors, p)
                    if (slots[s] >= 0) continue
                    if (size == 256) return null
                    slots[s] = size
                    colors[size++] = p
                }
                return Palette(colors.copyOf(size).also { it.sort() })
            }
        }
    }

    private fun paletteImage(run: Run, out: BitWriter, argb: IntArray, w: Int, h: Int, palette: Palette, predicted: Boolean) {
        val colors = palette.colors
        val size = colors.size
        val bits = when {
            size <= 2 -> 3
            size <= 4 -> 2
            size <= 16 -> 1
            else -> 0
        }
        out.write(1, 1)
        out.write(3, 2)
        out.write(size - 1, 8)
        // The palette is stored as deltas along its row.
        val deltas = IntArray(size) { i -> if (i == 0) colors[0] else subPixels(colors[i], colors[i - 1]) }
        entropyCoded(run, out, deltas, size, 1, topLevel = false)
        val perPixel = 1 shl bits
        val packedWidth = (w + perPixel - 1) shr bits
        val bitsPerIndex = 8 shr bits
        val packed = IntArray(packedWidth * h)
        for (y in 0 until h) for (x in 0 until w) {
            val idx = palette.index(argb[y * w + x])
            val at = y * packedWidth + (x shr bits)
            packed[at] = packed[at] or (idx shl (bitsPerIndex * (x and (perPixel - 1))))
        }
        for (i in packed.indices) packed[i] = ARGB_BLACK or (packed[i] shl 8)
        if (predicted) predictor(run, out, packed, packedWidth, h)
        out.write(0, 1)
        entropyCoded(run, out, packed, packedWidth, h, topLevel = true)
    }

    // --- subtract green, predictor and cross colour -----------------------------------

    private fun transformedImage(run: Run, out: BitWriter, source: IntArray, w: Int, h: Int, subtractGreen: Boolean) {
        val pixels = source.copyOf()
        if (subtractGreen) {
            for (i in pixels.indices) {
                val p = pixels[i]
                val g = (p ushr 8) and 0xFF
                pixels[i] = (p and 0xFF00FF00.toInt()) or ((((p ushr 16) - g) and 0xFF) shl 16) or (((p and 0xFF) - g) and 0xFF)
            }
            out.write(1, 1)
            out.write(2, 2)
        }
        predictor(run, out, pixels, w, h)
        crossColor(run, out, pixels, w, h)
        out.write(0, 1)
        entropyCoded(run, out, pixels, w, h, topLevel = true)
    }

    private fun tileBits(w: Int, h: Int): Int = when {
        w.toLong() * h <= 32L * 32 -> 3
        w.toLong() * h <= 128L * 128 -> 4
        else -> 5
    }

    /** Writes the predictor transform of [pixels] and leaves its residuals in their place. */
    private fun predictor(run: Run, out: BitWriter, pixels: IntArray, w: Int, h: Int) {
        val bits = tileBits(w, h)
        val tw = (w + (1 shl bits) - 1) shr bits
        val th = (h + (1 shl bits) - 1) shr bits
        val modes = predictorModes(run, pixels, w, h, bits, tw, th)
        out.write(1, 1)
        out.write(0, 2)
        out.write(bits - 2, 3)
        entropyCoded(run, out, IntArray(tw * th) { ARGB_BLACK or (modes[it] shl 8) }, tw, th, topLevel = false)
        // From the last row up, so that a row still finds the pixels it was predicted from.
        val row = IntArray(w)
        for (y in h - 1 downTo 0) {
            if (y and 63 == 0) run.check()
            val at = y * w
            if (y == 0) {
                row[0] = subPixels(pixels[0], ARGB_BLACK)
                residuals(1, pixels, 1, w - 1, w, row, 1)
            } else {
                residuals(2, pixels, at, 1, w, row, 0)
                var x = 1
                while (x < w) {
                    val end = minOf(w, ((x shr bits) + 1) shl bits)
                    residuals(modes[(y shr bits) * tw + (x shr bits)], pixels, at + x, end - x, w, row, x)
                    x = end
                }
            }
            row.copyInto(pixels, at)
        }
    }

    /**
     * The predictor mode of each tile: the one whose residuals add the fewest bits to those of
     * the tiles chosen before it, as libwebp chooses, since one prefix code serves them all.
     */
    private fun predictorModes(run: Run, p: IntArray, w: Int, h: Int, bits: Int, tw: Int, th: Int): IntArray {
        val modes = IntArray(tw * th)
        val accumulated = IntArray(4 * 256)
        val totals = IntArray(4)
        var tile = TileCounts(bits)
        var best = TileCounts(bits)
        val residuals = IntArray(1 shl (2 * bits))
        // The quick effort looks at one row in four.
        val step = if (run.effort == 1) 4 else 1
        for (ty in 0 until th) {
            run.check()
            for (tx in 0 until tw) {
                val x0 = maxOf(1, tx shl bits)
                val x1 = minOf(w, (tx + 1) shl bits)
                val y0 = maxOf(1, ty shl bits)
                val y1 = minOf(h, (ty + 1) shl bits)
                if (x0 >= x1 || y0 >= y1) continue
                var bestMode = 0
                var bestCost = Double.MAX_VALUE
                for (mode in 0..13) {
                    var n = 0
                    for (y in y0 until y1 step step) {
                        residuals(mode, p, y * w + x0, x1 - x0, w, residuals, n)
                        n += x1 - x0
                    }
                    tile.count(residuals, n)
                    val cost = tile.addedBits(accumulated, totals)
                    if (cost < bestCost) {
                        bestCost = cost
                        bestMode = mode
                        val t = best
                        best = tile
                        tile = t
                    }
                    tile.clear()
                }
                modes[ty * tw + tx] = bestMode
                best.addTo(accumulated, totals)
                best.clear()
            }
        }
        return modes
    }

    /** The histogram of one tile's residuals, with the bins it uses. */
    private class TileCounts(bits: Int) {
        private val bins = IntArray(4 * 256)
        private val touched = IntArray(minOf(4 * 256, 4 shl (2 * bits)))
        private var nTouched = 0
        private var n = 0

        fun count(residuals: IntArray, size: Int) {
            n = size
            var t = nTouched
            for (k in 0 until size) {
                val r = residuals[k]
                val a = r ushr 24
                if (bins[a]++ == 0) touched[t++] = a
                val red = 256 + ((r ushr 16) and 0xFF)
                if (bins[red]++ == 0) touched[t++] = red
                val green = 512 + ((r ushr 8) and 0xFF)
                if (bins[green]++ == 0) touched[t++] = green
                val blue = 768 + (r and 0xFF)
                if (bins[blue]++ == 0) touched[t++] = blue
            }
            nTouched = t
        }

        /** How many more bits, by entropy, [accumulated] takes once this tile joins it: only the bins the tile uses change. */
        fun addedBits(accumulated: IntArray, totals: IntArray): Double {
            var bits = 0.0
            for (c in 0 until 4) bits += xlog2x(totals[c] + n) - xlog2x(totals[c])
            for (k in 0 until nTouched) {
                val bin = touched[k]
                val a = accumulated[bin]
                bits -= xlog2x(a + bins[bin]) - xlog2x(a)
            }
            return bits
        }

        fun addTo(accumulated: IntArray, totals: IntArray) {
            for (k in 0 until nTouched) accumulated[touched[k]] += bins[touched[k]]
            for (c in 0 until 4) totals[c] += n
        }

        fun clear() {
            for (k in 0 until nTouched) bins[touched[k]] = 0
            nTouched = 0
        }
    }

    /**
     * What predictor [mode] leaves of the [count] pixels from [from] on, into [out] from [at]: a
     * run within one row, with a pixel to its left and, but for mode 1, a row above it.
     */
    private fun residuals(mode: Int, p: IntArray, from: Int, count: Int, w: Int, out: IntArray, at: Int) {
        val shift = at - from
        val end = from + count
        when (mode) {
            0 -> for (i in from until end) out[i + shift] = subPixels(p[i], ARGB_BLACK)
            1 -> for (i in from until end) out[i + shift] = subPixels(p[i], p[i - 1])
            2 -> for (i in from until end) out[i + shift] = subPixels(p[i], p[i - w])
            3 -> for (i in from until end) out[i + shift] = subPixels(p[i], p[i - w + 1])
            4 -> for (i in from until end) out[i + shift] = subPixels(p[i], p[i - w - 1])
            5 -> for (i in from until end) out[i + shift] = subPixels(p[i], average2(average2(p[i - 1], p[i - w + 1]), p[i - w]))
            6 -> for (i in from until end) out[i + shift] = subPixels(p[i], average2(p[i - 1], p[i - w - 1]))
            7 -> for (i in from until end) out[i + shift] = subPixels(p[i], average2(p[i - 1], p[i - w]))
            8 -> for (i in from until end) out[i + shift] = subPixels(p[i], average2(p[i - w - 1], p[i - w]))
            9 -> for (i in from until end) out[i + shift] = subPixels(p[i], average2(p[i - w], p[i - w + 1]))
            10 -> for (i in from until end) {
                out[i + shift] = subPixels(p[i], average2(average2(p[i - 1], p[i - w - 1]), average2(p[i - w], p[i - w + 1])))
            }
            11 -> for (i in from until end) out[i + shift] = subPixels(p[i], select(p[i - w], p[i - 1], p[i - w - 1]))
            12 -> for (i in from until end) out[i + shift] = subPixels(p[i], clampedAddSubtractFull(p[i - 1], p[i - w], p[i - w - 1]))
            else -> for (i in from until end) out[i + shift] = subPixels(p[i], clampedAddSubtractHalf(p[i - 1], p[i - w], p[i - w - 1]))
        }
    }

    private fun average2(a: Int, b: Int): Int = (((a xor b) and 0xFEFEFEFE.toInt()) ushr 1) + (a and b)

    private fun select(top: Int, left: Int, topLeft: Int): Int {
        // The gradient left + top - topLeft is |left - topLeft| away from top and |top - topLeft| from left.
        val fromTop = abs((left ushr 24) - (topLeft ushr 24)) +
            abs(((left ushr 16) and 0xFF) - ((topLeft ushr 16) and 0xFF)) +
            abs(((left ushr 8) and 0xFF) - ((topLeft ushr 8) and 0xFF)) +
            abs((left and 0xFF) - (topLeft and 0xFF))
        val fromLeft = abs((top ushr 24) - (topLeft ushr 24)) +
            abs(((top ushr 16) and 0xFF) - ((topLeft ushr 16) and 0xFF)) +
            abs(((top ushr 8) and 0xFF) - ((topLeft ushr 8) and 0xFF)) +
            abs((top and 0xFF) - (topLeft and 0xFF))
        return if (fromTop <= fromLeft) top else left
    }

    private fun clamp255(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    private fun clampedAddSubtractFull(a: Int, b: Int, c: Int): Int {
        var out = 0
        var shift = 24
        while (shift >= 0) {
            out = out or (clamp255(((a ushr shift) and 0xFF) + ((b ushr shift) and 0xFF) - ((c ushr shift) and 0xFF)) shl shift)
            shift -= 8
        }
        return out
    }

    private fun clampedAddSubtractHalf(a: Int, b: Int, c: Int): Int {
        val ave = average2(a, b)
        var out = 0
        var shift = 24
        while (shift >= 0) {
            val av = (ave ushr shift) and 0xFF
            val cv = (c ushr shift) and 0xFF
            out = out or (clamp255(av + (av - cv) / 2) shl shift)
            shift -= 8
        }
        return out
    }

    /** [a] less [b] in each channel, two channels at a time: the ones above each keep its borrow. */
    private fun subPixels(a: Int, b: Int): Int {
        val alphaAndGreen = 0x00FF00FF + (a and 0xFF00FF00.toInt()) - (b and 0xFF00FF00.toInt())
        val redAndBlue = 0xFF00FF00.toInt() + (a and 0x00FF00FF) - (b and 0x00FF00FF)
        return (alphaAndGreen and 0xFF00FF00.toInt()) or (redAndBlue and 0x00FF00FF)
    }

    private fun delta(t: Int, c: Int): Int = (t * c.toByte()) shr 5

    /** Writes the colour transform of [pixels] and leaves the transformed ones in their place. */
    private fun crossColor(run: Run, out: BitWriter, pixels: IntArray, w: Int, h: Int) {
        val bits = tileBits(w, h)
        val tw = (w + (1 shl bits) - 1) shr bits
        val th = (h + (1 shl bits) - 1) shr bits
        val multipliers = IntArray(tw * th)
        val tile = ColorTile(bits)
        for (ty in 0 until th) {
            run.check()
            for (tx in 0 until tw) {
                multipliers[ty * tw + tx] = tile.transform(
                    pixels, w, tx shl bits, minOf(w, (tx + 1) shl bits), ty shl bits, minOf(h, (ty + 1) shl bits),
                )
            }
        }
        out.write(1, 1)
        out.write(1, 2)
        out.write(bits - 2, 3)
        entropyCoded(run, out, multipliers, tw, th, topLevel = false)
    }

    /** The search for one tile's colour transform. */
    private class ColorTile(bits: Int) {
        private val red = IntArray(1 shl (2 * bits))
        private val green = IntArray(1 shl (2 * bits))
        private val blue = IntArray(1 shl (2 * bits))
        private val histogram = IntArray(256)
        private var n = 0

        /**
         * Applies to the tile the multipliers (green to red, green to blue, red to blue) that least
         * squares suggests, or the neighbours of each that leave less entropy, one multiplier at a
         * time, and returns them as the pixel that stores them.
         */
        fun transform(p: IntArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): Int {
            n = 0
            for (y in y0 until y1) for (i in y * w + x0 until y * w + x1) {
                red[n] = (p[i] ushr 16) and 0xFF
                green[n] = (p[i] ushr 8) and 0xFF
                blue[n] = p[i] and 0xFF
                n++
            }
            val g2b = refine(green, blue)
            subtract(g2b, green, blue)
            val r2b = refine(red, blue)
            subtract(r2b, red, blue)
            val g2r = refine(green, red)
            subtract(g2r, green, red)
            var k = 0
            for (y in y0 until y1) for (i in y * w + x0 until y * w + x1) {
                p[i] = (p[i] and 0xFF00FF00.toInt()) or (red[k] shl 16) or blue[k]
                k++
            }
            return ARGB_BLACK or ((r2b and 0xFF) shl 16) or ((g2b and 0xFF) shl 8) or (g2r and 0xFF)
        }

        private fun subtract(m: Int, source: IntArray, target: IntArray) {
            for (k in 0 until n) target[k] = (target[k] - delta(m, source[k])) and 0xFF
        }

        private fun refine(source: IntArray, target: IntArray): Int {
            var num = 0.0
            var den = 0.0
            for (k in 0 until n) {
                val s = source[k].toByte().toInt()
                num += s * target[k].toByte()
                den += s * s
            }
            val start = if (den == 0.0) 0 else (32 * num / den).toInt().coerceIn(-128, 127)
            var best = 0
            var bestCost = cost(0, source, target)
            for (m in maxOf(-128, start - 2)..minOf(127, start + 2)) {
                if (m == 0) continue
                val c = cost(m, source, target)
                if (c < bestCost) {
                    bestCost = c
                    best = m
                }
            }
            return best
        }

        private fun cost(m: Int, source: IntArray, target: IntArray): Double {
            histogram.fill(0)
            for (k in 0 until n) histogram[(target[k] - delta(m, source[k])) and 0xFF]++
            return entropy(histogram, 0, 256, n)
        }
    }

    // --- LZ77, colour cache and prefix codes --------------------------------------------

    /**
     * What to write for each step through the pixels, one int each: [LITERAL], the pixel itself; a
     * copy, its length less one above its distance; or a colour cache hit, its index plus one above
     * a distance of 0.
     */
    private class Tokens(n: Int) {
        val data = IntArray(n)
        var size = 0
    }

    private const val LITERAL = 0
    private const val DISTANCE_BITS = 20
    private const val DISTANCE_MASK = (1 shl DISTANCE_BITS) - 1

    /** Greedy LZ77 over pixels with a hash chain, the left and upper neighbours tried first. */
    private fun lz77(run: Run, p: IntArray, w: Int): Tokens {
        val n = p.size
        val tokens = Tokens(n)
        val data = tokens.data
        val hashBits = (32 - n.countLeadingZeroBits()).coerceIn(8, 18)
        val head = IntArray(1 shl hashBits) { -1 }
        // The chain links of the pixels a copy can still reach, by position modulo a power of two past MAX_DISTANCE.
        val prev = IntArray(minOf(1 shl DISTANCE_BITS, 1 shl (32 - (n - 1).countLeadingZeroBits())))
        val mask = prev.size - 1
        val shift = 32 - hashBits
        var size = 0
        var i = 0
        var nextCheck = CHECK_PIXELS
        while (i < n) {
            if (i >= nextCheck) {
                run.check()
                nextCheck = i + CHECK_PIXELS
            }
            val max = minOf(MAX_LENGTH, n - i)
            var bestLen = 0
            var bestDist = 0
            if (i > 0) {
                bestLen = matchLength(p, i, i - 1, max)
                bestDist = 1
            }
            if (i >= w && w > 1) {
                val len = matchLength(p, i, i - w, max)
                if (len > bestLen) {
                    bestLen = len
                    bestDist = w
                }
            }
            if (i + 1 < n && bestLen < max) {
                var cand = head[(p[i] * 0x1e35a7bd + p[i + 1] * 0x2545F491) ushr shift]
                var chain = run.chain
                while (cand >= 0 && chain-- > 0 && i - cand <= MAX_DISTANCE) {
                    if (p[cand + bestLen] == p[i + bestLen]) {
                        val len = matchLength(p, i, cand, max)
                        if (len > bestLen) {
                            bestLen = len
                            bestDist = i - cand
                            if (len == max) break
                        }
                    }
                    cand = prev[cand and mask]
                }
            }
            val copy = bestLen >= 3 || (bestLen == 2 && (bestDist == 1 || bestDist == w))
            if (copy) data[size++] = ((bestLen - 1) shl DISTANCE_BITS) or bestDist else data[size++] = LITERAL
            val end = if (copy) i + bestLen else i + 1
            while (i < end) {
                if (i + 1 < n) {
                    val k = (p[i] * 0x1e35a7bd + p[i + 1] * 0x2545F491) ushr shift
                    prev[i and mask] = head[k]
                    head[k] = i
                }
                i++
            }
        }
        tokens.size = size
        return tokens
    }

    private fun matchLength(p: IntArray, i: Int, j: Int, max: Int): Int {
        var len = 0
        while (len < max && p[i + len] == p[j + len]) len++
        return len
    }

    private fun cacheHash(argb: Int, bits: Int): Int = (0x1e35a7bd * argb) ushr (32 - bits)

    /** The distance code of [distance] in an image [width] wide: a plane code when one names it. */
    private fun distanceCode(distance: Int, width: Int, planes: IntArray?): Int {
        if (planes != null && distance < planes.size && planes[distance] > 0) return planes[distance]
        return distance + 120
    }

    /** For each distance up to 8 rows, the smallest plane code naming it, 0 for none. */
    private fun planeCodes(width: Int): IntArray {
        val out = IntArray(8 * width + 9)
        for (code in CODE_TO_PLANE.size downTo 1) {
            val c = CODE_TO_PLANE[code - 1]
            val dist = maxOf(1, (c shr 4) * width + 8 - (c and 0x0F))
            if (dist < out.size) out[dist] = code
        }
        return out
    }

    /** The prefix code of [value], at least 1 (RFC 9649 section 4.2.2). */
    private fun prefixCode(value: Int): Int {
        if (value <= 4) return value - 1
        val x = value - 1
        val h = 31 - x.countLeadingZeroBits()
        return 2 * h + ((x ushr (h - 1)) and 1)
    }

    /** How many extra bits follow prefix [code]: the low bits of the value less one. */
    private fun extraBits(code: Int): Int = if (code < 4) 0 else (code - 2) shr 1

    /** The five alphabets of a group in one histogram: green, lengths and cache, then red, blue, alpha and distance. */
    private class Alphabets(cacheBits: Int) {
        val red = FIRST_CACHE_CODE + (if (cacheBits > 0) 1 shl cacheBits else 0)
        val blue = red + 256
        val alpha = blue + 256
        val distance = alpha + 256
        val size = distance + NUM_DISTANCE_CODES
        val offsets = intArrayOf(0, red, blue, alpha, distance, size)
    }

    /** Runs [step] on each token with the pixel it starts at. */
    private inline fun forEachToken(run: Run, tokens: Tokens, step: (token: Int, at: Int) -> Unit) {
        var at = 0
        for (t in 0 until tokens.size) {
            if (t and (CHECK_PIXELS - 1) == 0) run.check()
            val token = tokens.data[t]
            step(token, at)
            at += if (token and DISTANCE_MASK == 0) 1 else (token ushr DISTANCE_BITS) + 1
        }
    }

    private fun countToken(token: Int, pixel: Int, hist: IntArray, a: Alphabets, w: Int, planes: IntArray) {
        when {
            token == LITERAL -> {
                hist[(pixel ushr 8) and 0xFF]++
                hist[a.red + ((pixel ushr 16) and 0xFF)]++
                hist[a.blue + (pixel and 0xFF)]++
                hist[a.alpha + (pixel ushr 24)]++
            }
            token and DISTANCE_MASK == 0 -> hist[FIRST_CACHE_CODE - 1 + (token ushr DISTANCE_BITS)]++
            else -> {
                hist[NUM_LITERAL_CODES + prefixCode((token ushr DISTANCE_BITS) + 1)]++
                hist[a.distance + prefixCode(distanceCode(token and DISTANCE_MASK, w, planes))]++
            }
        }
    }

    /**
     * An entropy-coded image: the colour cache that pays best, the entropy image if it saves bits,
     * the prefix codes and the pixels.
     */
    private fun entropyCoded(run: Run, out: BitWriter, p: IntArray, w: Int, h: Int, topLevel: Boolean) {
        val tokens = lz77(run, p, w)
        val planes = planeCodes(w)
        val cacheBits = cacheBits(run, tokens, p, w, planes)
        if (cacheBits > 0) {
            out.write(1, 1)
            out.write(cacheBits, 4)
            useCache(tokens, p, cacheBits)
        } else {
            out.write(0, 1)
        }
        val alphabets = Alphabets(cacheBits)
        val hist = IntArray(alphabets.size)
        forEachToken(run, tokens) { token, at -> countToken(token, p[at], hist, alphabets, w, planes) }
        val header = BitWriter()
        if (topLevel) header.write(0, 1)
        var best = Groups(header, 0, w, IntArray(0), listOf(hist), alphabets)
        if (topLevel) {
            // The entropy image: regions of the image with prefix codes of their own, written
            // only where it comes out smaller.
            for (metaBits in metaBitsFor(w, h)) {
                val groups = entropyImage(run, tokens, p, w, h, planes, alphabets, metaBits) ?: continue
                if (groups.bits < best.bits) best = groups
            }
        }
        out.append(best.header)
        forEachToken(run, tokens) { token, at ->
            val codes = best.codesAt(at)
            when {
                token == LITERAL -> {
                    val px = p[at]
                    codes[0].write(out, (px ushr 8) and 0xFF)
                    codes[1].write(out, (px ushr 16) and 0xFF)
                    codes[2].write(out, px and 0xFF)
                    codes[3].write(out, px ushr 24)
                }
                token and DISTANCE_MASK == 0 -> codes[0].write(out, FIRST_CACHE_CODE - 1 + (token ushr DISTANCE_BITS))
                else -> {
                    val length = (token ushr DISTANCE_BITS) + 1
                    writeValue(out, codes[0], NUM_LITERAL_CODES, length)
                    writeValue(out, codes[4], 0, distanceCode(token and DISTANCE_MASK, w, planes))
                }
            }
        }
    }

    private fun writeValue(out: BitWriter, code: PrefixCode, first: Int, value: Int) {
        val prefix = prefixCode(value)
        code.write(out, first + prefix)
        val extra = extraBits(prefix)
        out.write((value - 1) and ((1 shl extra) - 1), extra)
    }

    /**
     * The prefix codes of an image: one group, or one for each cluster of tiles of 2^[metaBits]
     * pixels a side. [header] has everything before the codes, which this appends.
     */
    private class Groups(
        val header: BitWriter,
        private val metaBits: Int,
        private val w: Int,
        private val tileGroup: IntArray,
        histograms: List<IntArray>,
        a: Alphabets,
    ) {
        private val tw = (w + (1 shl metaBits) - 1) shr metaBits
        private val groups = Array(histograms.size) { g ->
            Array(5) { k -> PrefixCode(histograms[g].copyOfRange(a.offsets[k], a.offsets[k + 1])) }
        }

        init {
            for (g in groups) for (code in g) code.writeHeader(header)
        }

        /** The size of the header and of the symbols, without the extra bits, which do not depend on the codes. */
        val bits: Long = header.bitCount + groups.sumOf { g -> g.sumOf { it.bits } }

        fun codesAt(at: Int): Array<PrefixCode> =
            if (groups.size == 1) groups[0] else groups[tileGroup[((at / w) shr metaBits) * tw + ((at % w) shr metaBits)]]
    }

    /**
     * Entropy image tile sizes worth trying: tiles of 2^bits pixels a side, at most about 1000 of
     * them. The file stores bits - 2 in three bits, so a picture of more than 1024 tiles of 256
     * pixels gets the largest size alone (#292).
     */
    internal fun metaBitsFor(w: Int, h: Int): List<Int> {
        var bits = 3
        while (bits < MAX_META_BITS && ((w + (1 shl bits) - 1) shr bits).toLong() * ((h + (1 shl bits) - 1) shr bits) > 1024) bits++
        return listOf(bits, bits + 1).filter { b -> b <= MAX_META_BITS && ((w + (1 shl b) - 1) shr b) * ((h + (1 shl b) - 1) shr b) >= 2 }
    }

    /**
     * The entropy image with tiles of 2^[metaBits]: the tiles' histograms clustered by k-means
     * under the cost in bits of coding a tile with a cluster's statistics, then clusters merged
     * while merging saves more than a group's codes cost. Null when one cluster is all that is
     * left, which the single code already covers.
     */
    private fun entropyImage(
        run: Run, tokens: Tokens, p: IntArray, w: Int, h: Int, planes: IntArray, alphabets: Alphabets, metaBits: Int,
    ): Groups? {
        val tw = (w + (1 shl metaBits) - 1) shr metaBits
        val th = (h + (1 shl metaBits) - 1) shr metaBits
        val nTiles = tw * th
        val total = alphabets.size
        val offsets = alphabets.offsets
        val dense = arrayOfNulls<IntArray>(nTiles)
        forEachToken(run, tokens) { token, at ->
            val tile = ((at / w) shr metaBits) * tw + ((at % w) shr metaBits)
            val hist = dense[tile] ?: IntArray(total).also { dense[tile] = it }
            countToken(token, p[at], hist, alphabets, w, planes)
        }
        val occupied = (0 until nTiles).filter { dense[it] != null }
        if (occupied.size < 2) return null

        // k-means, seeded with tiles spread over the range of their own bits per token.
        val k0 = minOf(occupied.size, 32)
        val byEntropy = occupied
            .map { tile -> tile to histogramBits(dense[tile]!!, offsets) / maxOf(1, dense[tile]!!.sumOfFirst(offsets[1])) }
            .sortedBy { it.second }
            .map { it.first }
        val clusters = Array(k0) { c -> dense[byEntropy[(c * (byEntropy.size - 1)) / maxOf(1, k0 - 1)]]!!.copyOf() }
        // Each tile's bins in use, as pairs of bin and count.
        val bins = Array(nTiles) { tile -> dense[tile]?.let { pairs(it) } ?: IntArray(0) }
        dense.fill(null)
        val assignment = IntArray(nTiles) { -1 }
        val cost = Array(k0) { DoubleArray(total) }
        repeat(4) {
            for (c in 0 until k0) bitCosts(clusters[c], offsets, cost[c])
            for ((n, tile) in occupied.withIndex()) {
                if (n and 63 == 0) run.check()
                val b = bins[tile]
                var bestC = 0
                var bestCost = Double.MAX_VALUE
                for (c in 0 until k0) {
                    var bits = 0.0
                    val cc = cost[c]
                    var i = 0
                    while (i < b.size) {
                        bits += b[i + 1] * cc[b[i]]
                        i += 2
                    }
                    if (bits < bestCost) {
                        bestCost = bits
                        bestC = c
                    }
                }
                assignment[tile] = bestC
            }
            for (c in 0 until k0) clusters[c].fill(0)
            for (tile in occupied) {
                val cl = clusters[assignment[tile]]
                val b = bins[tile]
                var i = 0
                while (i < b.size) {
                    cl[b[i]] += b[i + 1]
                    i += 2
                }
            }
        }

        // Greedy merging while it saves bits, a group's codes counted at what they would cost.
        val alive = BooleanArray(k0) { c -> clusters[c].any { it > 0 } }
        val own = DoubleArray(k0) { c -> if (alive[c]) histogramBits(clusters[c], offsets) + headerBits(clusters[c], offsets) else 0.0 }
        val merged = IntArray(total)
        fun gain(a: Int, b: Int): Double {
            for (i in 0 until total) merged[i] = clusters[a][i] + clusters[b][i]
            return own[a] + own[b] - histogramBits(merged, offsets) - headerBits(merged, offsets)
        }
        val gains = Array(k0) { DoubleArray(k0) }
        for (a in 0 until k0) for (b in a + 1 until k0) if (alive[a] && alive[b]) gains[a][b] = gain(a, b)
        while (true) {
            var bestA = -1
            var bestB = -1
            var bestGain = 0.0
            for (a in 0 until k0) if (alive[a]) for (b in a + 1 until k0) if (alive[b] && gains[a][b] > bestGain) {
                bestGain = gains[a][b]
                bestA = a
                bestB = b
            }
            if (bestA < 0) break
            for (i in 0 until total) clusters[bestA][i] += clusters[bestB][i]
            alive[bestB] = false
            own[bestA] = histogramBits(clusters[bestA], offsets) + headerBits(clusters[bestA], offsets)
            for (tile in occupied) if (assignment[tile] == bestB) assignment[tile] = bestA
            for (c in 0 until k0) if (alive[c] && c != bestA) {
                val a = minOf(c, bestA)
                val b = maxOf(c, bestA)
                gains[a][b] = gain(a, b)
            }
        }
        val live = (0 until k0).filter { alive[it] }
        if (live.size < 2) return null
        val groupOf = IntArray(k0) { -1 }
        for ((g, c) in live.withIndex()) groupOf[c] = g
        // A tile with no token start reads no symbols with its group, so group 0 does.
        val tileGroup = IntArray(nTiles) { tile -> if (assignment[tile] >= 0) groupOf[assignment[tile]] else 0 }

        val header = BitWriter()
        header.write(1, 1)
        header.write(metaBits - 2, 3)
        // At most 32 groups, so the index fits the green channel.
        entropyCoded(run, header, IntArray(nTiles) { t -> tileGroup[t] shl 8 }, tw, th, topLevel = false)
        return Groups(header, metaBits, w, tileGroup, live.map { clusters[it] }, alphabets)
    }

    /** The bins of [hist] in use and their counts, in turn. */
    private fun pairs(hist: IntArray): IntArray {
        val out = IntArray(2 * hist.count { it > 0 })
        var n = 0
        for (bin in hist.indices) if (hist[bin] > 0) {
            out[n++] = bin
            out[n++] = hist[bin]
        }
        return out
    }

    private fun IntArray.sumOfFirst(n: Int): Int {
        var sum = 0
        for (i in 0 until n) sum += this[i]
        return sum
    }

    /** What the symbols of [hist] take at the entropy of each of its five alphabets. */
    private fun histogramBits(hist: IntArray, offsets: IntArray): Double {
        var bits = 0.0
        for (k in 0 until 5) {
            var n = 0
            for (i in offsets[k] until offsets[k + 1]) {
                val c = hist[i]
                if (c > 0) {
                    n += c
                    bits -= xlog2x(c)
                }
            }
            bits += xlog2x(n)
        }
        return bits
    }

    /** A rough price of writing [hist]'s five prefix codes. */
    private fun headerBits(hist: IntArray, offsets: IntArray): Double {
        var bits = 0
        for (k in 0 until 5) {
            var used = 0
            for (i in offsets[k] until offsets[k + 1]) if (hist[i] > 0) used++
            bits += when {
                used <= 1 -> 4
                used == 2 -> 20
                else -> 40 + 4 * used
            }
        }
        return bits * COST_ONE
    }

    /** Each symbol's cost under [hist]'s statistics, smoothed so an unseen symbol is costly but finite. */
    private fun bitCosts(hist: IntArray, offsets: IntArray, out: DoubleArray) {
        for (k in 0 until 5) {
            var n = 0
            for (i in offsets[k] until offsets[k + 1]) n += hist[i]
            // A quarter of a count for every symbol, all of it times 4.
            val total = log2(4.0 * n + (offsets[k + 1] - offsets[k]))
            val unseen = rounded(total)
            for (i in offsets[k] until offsets[k + 1]) out[i] = if (hist[i] == 0) unseen else rounded(total - log2(4.0 * hist[i] + 1))
        }
    }

    /** Turns each literal that a cache of 2^[bits] colours holds into a cache hit. */
    private fun useCache(tokens: Tokens, p: IntArray, bits: Int) {
        val cache = IntArray(1 shl bits)
        val data = tokens.data
        var at = 0
        for (t in 0 until tokens.size) {
            if (data[t] == LITERAL) {
                val px = p[at++]
                val key = cacheHash(px, bits)
                if (cache[key] == px) data[t] = (key + 1) shl DISTANCE_BITS else cache[key] = px
            } else {
                val end = at + (data[t] ushr DISTANCE_BITS) + 1
                while (at < end) {
                    val px = p[at++]
                    cache[cacheHash(px, bits)] = px
                }
            }
        }
    }

    /**
     * The colour cache size, 0 for none, that leaves the fewest bits by the entropy of each
     * code, a few bits a used symbol added for the code itself: every size simulated in one
     * pass, as the tokens do not depend on it.
     */
    private fun cacheBits(run: Run, tokens: Tokens, p: IntArray, w: Int, planes: IntArray): Int {
        val maxBits = (1..MAX_CACHE_BITS).lastOrNull { (1 shl it) <= p.size * 2 } ?: 0
        val none = Alphabets(0)
        val all = IntArray(none.size)
        // For each size, its colours, the hits by index, and the literals that became hits.
        val caches = Array(maxBits + 1) { IntArray(1 shl it) }
        val hits = Array(maxBits + 1) { IntArray(1 shl it) }
        val saved = Array(maxBits + 1) { IntArray(4 * 256) }
        val shift = 32 - maxBits
        forEachToken(run, tokens) { token, start ->
            countToken(token, p[start], all, none, w, planes)
            var at = start
            val end = start + (token ushr DISTANCE_BITS) + 1
            while (at < end) {
                val px = p[at]
                // The pixel before it left the same colour in every cache.
                if (token != LITERAL && at > 0 && px == p[at - 1]) {
                    at++
                    continue
                }
                var key = if (maxBits == 0) 0 else (0x1e35a7bd * px) ushr shift
                for (b in maxBits downTo 1) {
                    val cache = caches[b]
                    if (cache[key] != px) {
                        cache[key] = px
                    } else if (token == LITERAL) {
                        hits[b][key]++
                        count(saved[b], px)
                    }
                    key = key ushr 1
                }
                at++
            }
        }
        var best = 0
        var bestBits = Double.MAX_VALUE
        for (b in 0..maxBits) {
            var bits = 0.0
            var used = 0
            var greens = 0
            for (i in 0 until FIRST_CACHE_CODE) {
                val c = all[i] - (if (i < 256) saved[b][512 + i] else 0)
                if (c > 0) { bits -= xlog2x(c); greens += c; used++ }
            }
            if (b > 0) for (c in hits[b]) if (c > 0) { bits -= xlog2x(c); greens += c; used++ }
            bits += xlog2x(greens)
            for (channel in 0 until 3) {
                val from = none.offsets[1 + channel]
                val savedFrom = when (channel) { 0 -> 256; 1 -> 768; else -> 0 }
                var n = 0
                for (i in 0 until 256) {
                    val c = all[from + i] - saved[b][savedFrom + i]
                    if (c > 0) { bits -= xlog2x(c); n += c; used++ }
                }
                bits += xlog2x(n)
            }
            bits += 4 * COST_ONE * used
            if (bits < bestBits) {
                bestBits = bits
                best = b
            }
        }
        return best
    }

    /** A canonical prefix code over [freq]'s alphabet, at most 15 bits a code, and how VP8L stores it. */
    private class PrefixCode(freq: IntArray) {
        private val used = freq.indices.filter { freq[it] > 0 }
        private val lengths = if (used.size <= 1) IntArray(freq.size) else HuffmanCode.lengths(freq, 15)

        /** The codes with their first bit lowest, as the writer takes them. */
        private val codes = reversed(HuffmanCode.canonicalCodes(lengths), lengths)

        /** What the symbols counted in the frequencies take. A code with one symbol or none reads no bits, so writes none. */
        val bits: Long = used.sumOf { freq[it].toLong() * lengths[it] }

        fun write(out: BitWriter, symbol: Int) {
            out.write(codes[symbol], lengths[symbol])
        }

        fun writeHeader(out: BitWriter) {
            if (used.size <= 2 && used.all { it < 256 }) {
                // Simple code: one or two symbols, the first in 1 or 8 bits.
                val symbols = if (used.isEmpty()) listOf(0) else used
                out.write(1, 1)
                out.write(symbols.size - 1, 1)
                val first = symbols[0]
                if (first < 2) {
                    out.write(0, 1)
                    out.write(first, 1)
                } else {
                    out.write(1, 1)
                    out.write(first, 8)
                }
                if (symbols.size == 2) out.write(symbols[1], 8)
                return
            }
            // A single symbol past 255 is a normal code with one length, which reads no bits.
            val lens = if (used.size == 1) IntArray(lengths.size).also { it[used[0]] = 1 } else lengths
            out.write(0, 1)
            val runs = runLengths(lens)
            val clFreq = IntArray(CODE_LENGTH_CODES)
            var r = 0
            while (r < runs.size) {
                clFreq[runs[r]]++
                r += 2
            }
            val clLengths = HuffmanCode.lengths(clFreq, 7)
            if (clFreq.count { it > 0 } == 1) clLengths[clFreq.indexOfFirst { it > 0 }] = 1
            val clCodes = reversed(HuffmanCode.canonicalCodes(clLengths), clLengths)
            var numCodeLengths = CODE_LENGTH_CODES
            while (numCodeLengths > 4 && clLengths[CODE_LENGTH_CODE_ORDER[numCodeLengths - 1]] == 0) numCodeLengths--
            out.write(numCodeLengths - 4, 4)
            for (i in 0 until numCodeLengths) out.write(clLengths[CODE_LENGTH_CODE_ORDER[i]], 3)
            out.write(0, 1) // max_symbol: the whole alphabet
            val singleCl = clFreq.count { it > 0 } == 1
            r = 0
            while (r < runs.size) {
                val sym = runs[r]
                if (!singleCl) out.write(clCodes[sym], clLengths[sym])
                when (sym) {
                    16 -> out.write(runs[r + 1], 2)
                    17 -> out.write(runs[r + 1], 3)
                    18 -> out.write(runs[r + 1], 7)
                }
                r += 2
            }
        }

        /**
         * The code lengths as code-length symbols with their extra values: 16 repeats the last
         * nonzero length 3 to 6 times, 17 and 18 write runs of zeros.
         */
        private fun runLengths(lens: IntArray): IntArray {
            val out = ArrayList<Int>()
            var i = 0
            var prev = 8
            while (i < lens.size) {
                val v = lens[i]
                var run = 1
                while (i + run < lens.size && lens[i + run] == v) run++
                if (v == 0) {
                    var left = run
                    while (left >= 11) {
                        val n = minOf(left, 138)
                        out += 18; out += n - 11
                        left -= n
                    }
                    if (left >= 3) {
                        out += 17; out += left - 3
                        left = 0
                    }
                    repeat(left) { out += 0; out += 0 }
                } else {
                    var left = run
                    if (v != prev) {
                        out += v; out += 0
                        left--
                        prev = v
                    }
                    while (left >= 3) {
                        val n = minOf(left, 6)
                        out += 16; out += n - 3
                        left -= n
                    }
                    repeat(left) { out += v; out += 0 }
                }
                i += run
            }
            return out.toIntArray()
        }
    }

    /** [codes] with the bits of each in reverse: a prefix code goes most significant bit first, everything else least. */
    private fun reversed(codes: IntArray, lengths: IntArray): IntArray = IntArray(codes.size) { i ->
        var code = 0
        for (k in 0 until lengths[i]) code = code or (((codes[i] ushr k) and 1) shl (lengths[i] - 1 - k))
        code
    }

    /** LSB-first bit writer. Its buffer is an `Int`, because Kotlin/JS does the arithmetic of a `Long` in software (#313). */
    internal class BitWriter {
        private val out = ByteArrayBuilder(1024)
        private var acc = 0
        private var count = 0

        /** The bits written so far. */
        val bitCount: Long get() = out.size.toLong() * 8 + count

        /** Everything [other] holds, appended bit for bit. */
        fun append(other: BitWriter) {
            for (b in other.out.toByteArray()) write(b.toInt() and 0xFF, 8)
            write(other.acc, other.count)
        }

        /** Writes the low [bits] of [value], 24 at most, which must hold all of it: a field cut short gives a file no decoder reads. */
        fun write(value: Int, bits: Int) {
            check(value ushr bits == 0) { "$value does not fit in $bits bits" }
            if (bits == 0) return
            acc = acc or (value shl count)
            count += bits
            while (count >= 8) {
                out.append(acc.toByte())
                acc = acc ushr 8
                count -= 8
            }
        }

        fun toByteArray(): ByteArray {
            if (count > 0) {
                out.append(acc.toByte())
                acc = 0
                count = 0
            }
            return out.toByteArray()
        }
    }
}
