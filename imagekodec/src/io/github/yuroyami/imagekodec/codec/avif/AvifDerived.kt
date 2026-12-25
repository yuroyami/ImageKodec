package io.github.yuroyami.imagekodec.codec.avif

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.Tiles

/** A `grid` derived image (ISO/IEC 23008-12 section 6.6.2.3): tiles in rows, cropped to the output size. */
internal class AvifGrid(val rows: Int, val columns: Int, val width: Int, val height: Int) {

    companion object {
        /** The most bytes [read] looks at. */
        const val MAX_BYTES = 12

        fun read(data: ByteArray): AvifGrid {
            val r = IsoReader(data, 0, data.size, "grid")
            val version = r.u8()
            if (version != 0) throw UnsupportedImageException("AVIF grid of version $version")
            val flags = r.u8()
            val rows = r.u8() + 1
            val columns = r.u8() + 1
            val wide = (flags and 1) != 0
            val width = if (wide) r.u32() else r.u16().toLong()
            val height = if (wide) r.u32() else r.u16().toLong()
            if (width !in 1..65536 || height !in 1..65536 || width * height > Budget.MAX_PIXELS) {
                throw ImageDecodeException("AVIF: a grid of $width by $height")
            }
            return AvifGrid(rows, columns, width.toInt(), height.toInt())
        }

        /**
         * The tiles [tile] gives, joined row by row, as libavif checks them: every tile the
         * same size, depth, subsampling and range, the tiles together covering the output and
         * none lying wholly outside it, and in subsampled chroma an even tile size. The first
         * tile, which sets the canvas, decodes on this thread; the others go to the tile runner
         * when [parallel], and each is copied into the canvas as soon as it is decoded (#152).
         */
        fun assemble(grid: AvifGrid, count: Int, parallel: Boolean = false, tile: (Int) -> AvifPlanes): AvifPlanes {
            checkCount(grid, count)
            val first = tile(0)
            checkFirst(grid, first)
            val canvas = AvifPlanes(
                grid.width, grid.height, first.depth, first.subX, first.subY,
                Array(first.planes.size) { p ->
                    ShortArray(planeWidth(grid.width, if (p > 0) first.subX else 0) * planeWidth(grid.height, if (p > 0) first.subY else 0))
                },
                IntArray(first.planes.size) { p -> planeWidth(grid.width, if (p > 0) first.subX else 0) },
                first.fullRange,
            )
            place(first, 0, 0, canvas.planes, canvas.strides, grid.height, 0, first.planes.size)
            val f = shape(first)
            Tiles.run(count - 1, parallel) { k ->
                val i = k + 1
                val t = tile(i)
                checkTile(i, t, f)
                place(t, (i % grid.columns) * f.width, (i / grid.columns) * f.height, canvas.planes, canvas.strides, grid.height, 0, t.planes.size)
            }
            return canvas
        }

        /** What [checkTile] compares of [t], without its samples, so a job does not keep the first tile alive. */
        fun shape(t: AvifPlanes): AvifPlanes =
            AvifPlanes(t.width, t.height, t.depth, t.subX, t.subY, Array(t.planes.size) { ShortArray(0) }, IntArray(t.planes.size), t.fullRange)

        fun checkCount(grid: AvifGrid, count: Int) {
            if (count != grid.rows * grid.columns) {
                throw ImageDecodeException("AVIF: a grid of ${grid.rows} by ${grid.columns} with $count tiles")
            }
        }

        /** The checks of the first tile [t]: its size covers the grid, and is even where chroma is subsampled. */
        fun checkFirst(grid: AvifGrid, t: AvifPlanes) {
            val tw = t.width
            val th = t.height
            if (tw * grid.columns < grid.width || th * grid.rows < grid.height ||
                tw * (grid.columns - 1) >= grid.width || th * (grid.rows - 1) >= grid.height
            ) {
                throw ImageDecodeException("AVIF: grid tiles of $tw by $th do not fit a ${grid.width} by ${grid.height} grid")
            }
            // Gray planes keep the subsampling of 1 that AV1 codes for them, with no chroma for it to apply to.
            if (!t.monochrome && ((t.subX != 0 && tw % 2 != 0) || (t.subY != 0 && th % 2 != 0))) {
                throw ImageDecodeException("AVIF: grid tiles of $tw by $th with subsampled chroma")
            }
        }

        /** Tile [i], [t], must match the first tile [f] in everything but its samples. */
        fun checkTile(i: Int, t: AvifPlanes, f: AvifPlanes) {
            if (t.width != f.width || t.height != f.height || t.depth != f.depth || t.subX != f.subX ||
                t.subY != f.subY || t.planes.size != f.planes.size || t.fullRange != f.fullRange
            ) {
                throw ImageDecodeException("AVIF: grid tile $i differs from the first")
            }
        }

        /**
         * Copies the first [planeCount] planes of tile [t], whose top left corner is luma sample
         * ([x0], [y0]) of a picture [height] rows high, into [planes], whose row 0 is luma row [top]
         * of the picture. What lies past the picture's right or bottom edge is left out.
         */
        fun place(t: AvifPlanes, x0: Int, y0: Int, planes: Array<ShortArray>, strides: IntArray, height: Int, top: Int, planeCount: Int) {
            for (p in 0 until planeCount) {
                val sx = if (p > 0) t.subX else 0
                val sy = if (p > 0) t.subY else 0
                val px = x0 shr sx
                val py = y0 shr sy
                val cw = strides[p]
                val ch = planeWidth(height, sy)
                val w = minOf(planeWidth(t.width, sx), cw - px)
                val h = minOf(planeWidth(t.height, sy), ch - py)
                val rowOffset = top shr sy
                for (y in 0 until h) {
                    t.planes[p].copyInto(planes[p], (py + y - rowOffset) * cw + px, y * t.strides[p], y * t.strides[p] + w)
                }
            }
        }

        fun planeWidth(size: Int, sub: Int): Int = (size + sub) shr sub
    }
}

/**
 * The planes of a [grid] one row of tiles at a time, for a decode that converts and scales a band
 * of rows and then drops it (#151). It holds at most two rows of tiles: the one [load] read last,
 * and the one before it, whose last chroma row the bilinear upsampling of the next row's first
 * luma row reads. [planes] hold luma rows from [top] to [loaded], at full width. The tiles are
 * checked as [AvifGrid.assemble] checks them, in the same order. Only the first [maxPlanes]
 * planes are kept, and [prepare] turns each checked tile into the samples to keep. With [parallel],
 * the tiles of a row go to the tile runner.
 */
internal class AvifGridWindow(
    private val grid: AvifGrid,
    private val count: Int,
    private val maxPlanes: Int,
    private val tile: (Int) -> AvifPlanes,
    private val prepare: (AvifPlanes) -> AvifPlanes = { it },
    private val parallel: Boolean = false,
) {
    init {
        AvifGrid.checkCount(grid, count)
    }

    /** The shape of the first tile, once [load] has read it: the size, depth and subsampling of every tile. */
    var first: AvifPlanes? = null
        private set
    lateinit var planes: Array<ShortArray>
        private set
    lateinit var strides: IntArray
        private set
    var top: Int = 0
        private set
    var loaded: Int = 0
        private set
    private var fullRange = false
    private var planeCount = 0

    /**
     * Reads row [row] of tiles, the row after the last one read, and drops the row before the last.
     * The first tile of the picture decodes on this thread and sets the window up; the other tiles
     * of the row go to the tile runner when [parallel], each placed as soon as it is decoded, so the
     * window holds two rows of tiles and one more tile for each job running (#152).
     */
    fun load(row: Int) {
        var from = 0
        if (first == null) {
            val raw = tile(0)
            AvifGrid.checkFirst(grid, raw)
            first = AvifGrid.shape(raw)
            val t = prepare(raw)
            // Two rows of tiles a plane, at the picture's width.
            planeCount = minOf(maxPlanes, t.planes.size)
            strides = IntArray(planeCount) { p -> AvifGrid.planeWidth(grid.width, if (p > 0) t.subX else 0) }
            planes = Array(planeCount) { p -> ShortArray(strides[p] * 2 * slotRows(p, t)) }
            fullRange = t.fullRange
            AvifGrid.place(t, 0, 0, planes, strides, grid.height, top, planeCount)
            from = 1
        }
        val f = first!!
        if (row >= 2) {
            // The row before the last moves to the first slot, and this row goes in the second.
            for (p in 0 until planeCount) {
                val slot = strides[p] * slotRows(p, f)
                planes[p].copyInto(planes[p], 0, slot, 2 * slot)
            }
            top = (row - 1) * f.height
        }
        Tiles.run(grid.columns - from, parallel) { k ->
            val column = from + k
            val i = row * grid.columns + column
            val raw = tile(i)
            AvifGrid.checkTile(i, raw, f)
            AvifGrid.place(prepare(raw), column * f.width, row * f.height, planes, strides, grid.height, top, planeCount)
        }
        loaded = minOf((row + 1) * f.height, grid.height)
    }

    /**
     * The rows of plane [p] a row of tiles fills. A grid of one row may have tiles taller than the
     * picture, so this is cut to the picture's height, as [AvifGrid.assemble]'s canvas is.
     */
    private fun slotRows(p: Int, t: AvifPlanes): Int = AvifGrid.planeWidth(minOf(t.height, grid.height), if (p > 0) t.subY else 0)

    /** The window as planes of the whole picture's size, whose rows start at luma row [top]. */
    fun view(): AvifPlanes {
        val f = first!!
        return AvifPlanes(grid.width, grid.height, f.depth, f.subX, f.subY, planes, strides, fullRange)
    }
}

/** An `iovl` derived image (ISO/IEC 23008-12 section 6.6.2.2): inputs drawn on a filled canvas at offsets. */
internal class AvifOverlay(val fill: IntArray, val width: Int, val height: Int, val offsets: List<Pair<Long, Long>>) {
    companion object {
        /** The most bytes [read] looks at for [inputs] inputs. */
        fun maxBytes(inputs: Int): Int = 18 + 8 * inputs

        fun read(data: ByteArray, inputs: Int): AvifOverlay {
            val r = IsoReader(data, 0, data.size, "iovl")
            val version = r.u8()
            if (version != 0) throw UnsupportedImageException("AVIF overlay of version $version")
            val flags = r.u8()
            val fill = IntArray(4) { r.u16() }
            val wide = (flags and 1) != 0
            val width = if (wide) r.u32() else r.u16().toLong()
            val height = if (wide) r.u32() else r.u16().toLong()
            if (width !in 1..65536 || height !in 1..65536 || width * height > Budget.MAX_PIXELS) {
                throw ImageDecodeException("AVIF: an overlay of $width by $height")
            }
            val offsets = (0 until inputs).map {
                if (wide) r.s32().toLong() to r.s32().toLong() else r.u16().toShort().toLong() to r.u16().toShort().toLong()
            }
            return AvifOverlay(fill, width.toInt(), height.toInt(), offsets)
        }
    }
}

/**
 * A sample transform derived image (`sato`, AV1 Image File Format 1.2 section 4.2.3): each
 * output sample computed from the inputs' samples at the same place by a postfix expression,
 * in signed arithmetic of 8, 16, 32 or 64 bits that saturates instead of wrapping.
 */
internal object AvifSampleTransform {

    private class Expression(val bits: Int, val tokens: IntArray, val constants: LongArray)

    /** The most bytes the expression takes: 255 tokens, each a constant of 8 bytes. */
    const val MAX_BYTES = 2 + 255 * 9

    /** The inputs that tokens can name. */
    private const val MAX_INPUTS = 32

    private const val POWER = 135

    private fun read(data: ByteArray, inputs: Int): Expression {
        if (inputs > MAX_INPUTS) throw UnsupportedImageException("AVIF sample transform of $inputs inputs, more than $MAX_INPUTS")
        val r = IsoReader(data, 0, data.size, "sato")
        val head = r.u8()
        val version = head ushr 6
        if (version != 0) throw UnsupportedImageException("AVIF sample transform of version $version")
        val bits = 8 shl (head and 3)
        val count = r.u8()
        if (count == 0) r.fail("has no tokens")
        val tokens = IntArray(count)
        val constants = LongArray(count)
        var stack = 0
        for (i in 0 until count) {
            val t = r.u8()
            tokens[i] = t
            when {
                t == 0 -> {
                    constants[i] = when (bits) {
                        8 -> r.u8().toByte().toLong()
                        16 -> r.u16().toShort().toLong()
                        32 -> r.s32().toLong()
                        else -> (r.u32() shl 32) or r.u32()
                    }
                    stack++
                }
                t <= 32 -> {
                    if (t > inputs) r.fail("reads input $t of $inputs")
                    stack++
                }
                t in 64..67 -> if (stack < 1) r.fail("applies an operator to an empty stack")
                t in 128..137 -> {
                    if (stack < 2) r.fail("applies a binary operator to ${stack} operand")
                    stack--
                }
                else -> throw UnsupportedImageException("AVIF sample transform token $t")
            }
        }
        if (stack != 1) r.fail("leaves $stack values on its stack")
        return Expression(bits, tokens, constants)
    }

    /** Why a sample transform cannot give samples of [depth] bits, or null. AV1 colour starts at 8 bits, as its limited range does. */
    fun depthRefusal(depth: Int): String? = if (depth in 8..16) null else "AVIF sample transform to $depth bits"

    /** Why the sample transform in [data] cannot be computed, or null. */
    fun unsupported(data: ByteArray, inputs: Int): String? = try {
        read(data, inputs)
        null
    } catch (e: ImageDecodeException) {
        e.message
    }

    /** The work of the sample transform in [data] on each sample, in tokens. A power multiplies up to 64 times. */
    fun work(data: ByteArray, inputs: Int): Int = read(data, inputs).tokens.sumOf { if (it == POWER) 64 else 1 }

    /** [cancel] runs before each row. */
    fun apply(data: ByteArray, inputs: List<AvifPlanes>, depth: Int, fullRange: Boolean, cancel: (() -> Unit)? = null): AvifPlanes {
        depthRefusal(depth)?.let { throw UnsupportedImageException(it) }
        val e = read(data, inputs.size)
        val f = inputs.first()
        for (input in inputs) {
            if (input.width != f.width || input.height != f.height || input.planes.size != f.planes.size ||
                input.subX != f.subX || input.subY != f.subY
            ) {
                throw ImageDecodeException("AVIF: the inputs of a sample transform differ in size or channels")
            }
        }
        val min = if (e.bits == 64) Long.MIN_VALUE else -(1L shl (e.bits - 1))
        val max = if (e.bits == 64) Long.MAX_VALUE else (1L shl (e.bits - 1)) - 1
        val stack = LongArray(e.tokens.size)
        val planes = Array(f.planes.size) { p ->
            val sx = if (p > 0) f.subX else 0
            val sy = if (p > 0) f.subY else 0
            val w = (f.width + sx) shr sx
            val h = (f.height + sy) shr sy
            val luma = p == 0 || f.planes.size == 1
            val lo = if (fullRange) 0L else (16L shl (depth - 8))
            val hi = if (fullRange) (1L shl depth) - 1 else ((if (luma) 235L else 240L) shl (depth - 8))
            val out = ShortArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                if (x == 0) cancel?.invoke()
                var top = 0
                for (k in e.tokens.indices) {
                    val t = e.tokens[k]
                    when {
                        t == 0 -> stack[top++] = e.constants[k]
                        t <= 32 -> {
                            val input = inputs[t - 1]
                            stack[top++] = input.sample(p, y * input.strides[p] + x).toLong()
                        }
                        t < 128 -> {
                            val l = stack[top - 1]
                            stack[top - 1] = when (t) {
                                64 -> if (l == min) max else clamp(-l, min, max)
                                65 -> if (l == min) max else clamp(kotlin.math.abs(l), min, max)
                                66 -> l.inv()
                                else -> if (l <= 0) 0 else (63 - l.countLeadingZeroBits()).toLong()
                            }
                        }
                        else -> {
                            val rr = stack[--top]
                            val l = stack[top - 1]
                            stack[top - 1] = binary(t, l, rr, min, max)
                        }
                    }
                }
                out[y * w + x] = stack[0].coerceIn(lo, hi).toInt().toShort()
            }
            out
        }
        val strides = IntArray(planes.size) { p -> (f.width + (if (p > 0) f.subX else 0)) shr (if (p > 0) f.subX else 0) }
        return AvifPlanes(f.width, f.height, depth, f.subX, f.subY, planes, strides, fullRange)
    }

    private fun clamp(v: Long, min: Long, max: Long): Long = v.coerceIn(min, max)

    /** [l] [op] [r] in the expression's precision, saturating at its bounds. */
    private fun binary(op: Int, l: Long, r: Long, min: Long, max: Long): Long = when (op) {
        128 -> addSat(l, r, min, max)
        129 -> if (r == Long.MIN_VALUE) (if (l >= 0) max else clamp(l - r, min, max)) else addSat(l, -r, min, max)
        130 -> mulSat(l, r, min, max)
        131 -> if (r == 0L) l else if (l == Long.MIN_VALUE && r == -1L) max else clamp(l / r, min, max)
        132 -> l and r
        133 -> l or r
        134 -> l xor r
        POWER -> pow(l, r, min, max)
        136 -> if (l <= r) l else r
        else -> if (l <= r) r else l
    }

    private fun addSat(l: Long, r: Long, min: Long, max: Long): Long {
        val s = l + r
        // Overflow in 64 bits shows as a sign the operands do not share.
        if (((l xor s) and (r xor s)) < 0) return if (l < 0) min else max
        return clamp(s, min, max)
    }

    private fun mulSat(l: Long, r: Long, min: Long, max: Long): Long {
        if (l == 0L || r == 0L) return 0
        val negative = (l < 0) != (r < 0)
        val p = l * r
        val overflow = (l == -1L && r == Long.MIN_VALUE) || (r == -1L && l == Long.MIN_VALUE) || p / r != l
        if (overflow) return if (negative) min else max
        return clamp(p, min, max)
    }

    /**
     * [l] to the power [r], truncated: a negative power of anything but 1 or -1 truncates to 0.
     * Squaring takes six rounds at most, since a base of 2 or more saturates at the 63rd power.
     */
    internal fun pow(l: Long, r: Long, min: Long, max: Long): Long {
        if (l == 0L) return 0
        if (l == 1L) return 1
        if (l == -1L) return if (r % 2 == 0L) 1 else -1
        if (r < 0) return 0
        val saturated = if (l < 0 && r % 2 != 0L) min else max
        if (r > 63) return saturated
        // The product, or null past 64 bits. No factor is 0 or -1 here, so the division finds every overflow.
        fun product(a: Long, b: Long): Long? = (a * b).takeIf { it / b == a }
        var result = 1L
        var base = l
        var left = r.toInt()
        while (true) {
            if (left and 1 == 1) result = product(result, base) ?: return saturated
            left = left shr 1
            if (left == 0) return clamp(result, min, max)
            base = product(base, base) ?: return saturated
        }
    }
}
