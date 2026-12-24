package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import io.github.yuroyami.imagekodec.codec.MqEncoder

/**
 * A small JBIG2 writer for the segments no installed encoder makes (#189, #273). It follows T.88
 * itself: the generic coding of 6.2, the integer coding of Annex A.2, the IAID coding of A.3, the
 * standard Huffman tables of Annex B with the canonical codes of B.3, the refinement coding of 6.3
 * and the text region of 6.4. The oracle tests read what it writes with other decoders.
 */
internal object Jbig2Writer {

    /** A bilevel glyph, row by row, 1 for black. */
    class Glyph(val w: Int, val h: Int, val bits: IntArray) {
        operator fun get(x: Int, y: Int): Int = if (x in 0 until w && y in 0 until h) bits[y * w + x] else 0
    }

    /** An instance of symbol [id] with its top left at ([s], [t]); with [target], refined into that glyph. */
    class Instance(val id: Int, val s: Int, val t: Int, val target: Glyph? = null, val rdx: Int = 0, val rdy: Int = 0)

    /** A new dictionary symbol: one known symbol refined (one instance), or a region of [instances]. */
    class NewSymbol(val w: Int, val h: Int, val instances: List<Instance>)

    // ---- the arithmetic coder's procedures -------------------------------------------------------

    private class Coder {
        val mq = MqEncoder()
        fun ctx() = IntArray(512)

        /** Annex A.2 inverted: a sign, a range prefix, then the offset into the range; null is OOB. */
        fun int(cx: IntArray, v: Int?) {
            var prev = 1
            fun bit(b: Int) {
                mq.encode(cx, prev, b)
                prev = if (prev < 256) (prev shl 1) or b else ((((prev shl 1) or b) and 511) or 256)
            }
            if (v == null) {
                bit(1); bit(0); bit(0); bit(0)
                return
            }
            val a = if (v < 0) -v else v
            bit(if (v < 0) 1 else 0)
            val (prefix, bits, low) = when {
                a < 4 -> Triple(0, 2, 0)
                a < 20 -> Triple(1, 4, 4)
                a < 84 -> Triple(2, 6, 20)
                a < 340 -> Triple(3, 8, 84)
                a < 4436 -> Triple(4, 12, 340)
                else -> Triple(5, 32, 4436)
            }
            repeat(prefix) { bit(1) }
            if (prefix < 5) bit(0)
            for (i in bits - 1 downTo 0) bit(((a - low) ushr i) and 1)
        }

        /** A.3: the id's bits from the most significant, each in the context of those before it. */
        fun iaid(cx: IntArray, id: Int, codeLen: Int) {
            var prev = 1
            for (i in codeLen - 1 downTo 0) {
                val b = (id ushr i) and 1
                mq.encode(cx, prev, b)
                prev = (prev shl 1) or b
            }
        }
    }

    /** The nominal adaptive pixels of refinement template 0: one of the coded bitmap, one of the reference. */
    val NOMINAL_REFINEMENT_AT: IntArray = intArrayOf(-1, -1, -1, -1)

    /**
     * Refinement coding (6.3.5) of [target] against [ref] shifted by ([dx], [dy]), with [template] 0
     * (T.88 Figure 12, its adaptive pixels at [at]) or 1 (Figure 13).
     */
    private fun refine(
        mq: MqEncoder, cx: IntArray, target: Glyph, ref: Glyph, dx: Int, dy: Int, template: Int = 1,
        at: IntArray = NOMINAL_REFINEMENT_AT, typical: Boolean = false,
    ) {
        // The value typical prediction gives a pixel: its reference pixel, where the nine around it agree (6.3.5.6).
        fun predicted(x: Int, y: Int): Int? = ref[x - dx, y - dy].takeIf { v ->
            (-1..1).all { j -> (-1..1).all { i -> ref[x - dx + i, y - dy + j] == v } }
        }
        var ltp = 0
        for (y in 0 until target.h) for (x in 0 until target.w) {
            if (typical && x == 0) {
                val row = if ((0 until target.w).all { i -> predicted(i, y).let { it == null || it == target[i, y] } }) 1 else 0
                // Every pixel 0 but the reference pixel in the centre (Figures 14 and 15).
                mq.encode(cx, if (template == 0) 1 shl 8 else 1 shl 7, row xor ltp)
                ltp = row
            }
            if (ltp == 1 && predicted(x, y) != null) continue
            val rx = x - dx
            val ry = y - dy
            val pixels = if (template == 0) {
                intArrayOf(
                    target[x - 1, y], target[x + 1, y - 1], target[x, y - 1], target[x + at[0], y + at[1]],
                    ref[rx + 1, ry + 1], ref[rx, ry + 1], ref[rx - 1, ry + 1], ref[rx + 1, ry], ref[rx, ry], ref[rx - 1, ry],
                    ref[rx + 1, ry - 1], ref[rx, ry - 1], ref[rx + at[2], ry + at[3]],
                )
            } else {
                intArrayOf(
                    target[x - 1, y], target[x + 1, y - 1], target[x, y - 1], target[x - 1, y - 1],
                    ref[rx + 1, ry + 1], ref[rx, ry + 1], ref[rx + 1, ry], ref[rx, ry], ref[rx - 1, ry], ref[rx, ry - 1],
                )
            }
            var context = 0
            for (k in pixels.indices) context = context or (pixels[k] shl k)
            mq.encode(cx, context, target[x, y])
        }
    }

    /**
     * The pixels of each generic template (T.88 Figures 3 to 6) as x, y pairs, from bit 0 of the
     * context up, in the order [Jbig2Decoder] numbers them. The adaptive pixels stand at their nominal
     * places, and [ADAPTIVE] names their bits.
     */
    private val GENERIC_TEMPLATES = arrayOf(
        intArrayOf(-1, 0, -2, 0, -3, 0, -4, 0, 3, -1, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, -3, -1, 2, -2, 1, -2, 0, -2, -1, -2, -2, -2),
        intArrayOf(-1, 0, -2, 0, -3, 0, 3, -1, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, 2, -2, 1, -2, 0, -2, -1, -2),
        intArrayOf(-1, 0, -2, 0, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, 1, -2, 0, -2, -1, -2),
        intArrayOf(-1, 0, -2, 0, -3, 0, -4, 0, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, -3, -1),
    )
    private val ADAPTIVE = arrayOf(intArrayOf(4, 10, 11, 15), intArrayOf(3), intArrayOf(2), intArrayOf(4))

    /** The nominal places of the 12 adaptive pixels of the extended template (T.88 Amendment 2, Table 5). */
    val EXTENDED_AT: IntArray = intArrayOf(-2, 0, 0, -2, -2, -1, -1, -2, 1, -2, 2, -1, -3, 0, -4, 0, 2, -2, 3, -1, -2, -2, -3, -1)

    /** The contexts that code whether a row repeats the one above, by template (6.2.5.7, Figures 8 to 11). */
    private val TYPICAL_CONTEXTS = intArrayOf(0x9B25, 0x0795, 0x00E5, 0x0195)

    /** The nominal adaptive pixels of [template], as x, y pairs. */
    fun nominalAt(template: Int): IntArray =
        ADAPTIVE[template].flatMap { listOf(GENERIC_TEMPLATES[template][2 * it], GENERIC_TEMPLATES[template][2 * it + 1]) }.toIntArray()

    private fun bytesOf(at: IntArray) = ByteArray(at.size) { at[it].toByte() }

    /**
     * Generic coding (6.2.5) of [g] with [template] and the adaptive pixels [at], in the contexts [cx].
     * 12 adaptive pixels are the extended template: each takes the place of the pixel of template 0 at
     * its nominal place. The pixels set in [skip] are white and not coded.
     */
    fun generic(
        mq: MqEncoder, cx: IntArray, g: Glyph, template: Int, at: IntArray = nominalAt(template), typical: Boolean = false, skip: Glyph? = null,
    ) {
        val nominal = GENERIC_TEMPLATES[template]
        val layout = nominal.copyOf()
        for (k in 0 until at.size / 2) {
            val bit = if (at.size == 24) {
                (0 until 16).first { nominal[2 * it] == EXTENDED_AT[2 * k] && nominal[2 * it + 1] == EXTENDED_AT[2 * k + 1] }
            } else {
                ADAPTIVE[template][k]
            }
            layout[2 * bit] = at[2 * k]
            layout[2 * bit + 1] = at[2 * k + 1]
        }
        var ltp = 0
        for (y in 0 until g.h) for (x in 0 until g.w) {
            if (typical && x == 0) {
                val same = if ((0 until g.w).all { g[it, y] == g[it, y - 1] }) 1 else 0
                mq.encode(cx, TYPICAL_CONTEXTS[template], same xor ltp)
                ltp = same
            }
            if (ltp == 1 || skip != null && skip[x, y] == 1) continue
            var context = 0
            for (k in 0 until layout.size / 2) {
                val dx = layout[2 * k]
                val dy = layout[2 * k + 1]
                // A decoder has 0 where it has not come yet, which only a damaged adaptive pixel names.
                if (dy < 0 || dy == 0 && dx < 0) context = context or (g[x + dx, y + dy] shl k)
            }
            mq.encode(cx, context, g[x, y])
        }
    }

    private fun ceilLog2(n: Int): Int { var b = 0; while ((1 shl b) < n) b++; return b }

    // ---- Huffman ----------------------------------------------------------------------------------

    /** The prefix codes of [lens] (B.3): assigned in order of length, and in table order within a length. */
    private fun canonicalCodes(lens: List<Int>): IntArray {
        val codes = IntArray(lens.size)
        var code = 0
        for (len in 1..32) {
            code = code shl 1
            for (i in lens.indices) if (lens[i] == len) codes[i] = code++
        }
        return codes
    }

    /** A code table as Annex B lists one: prefix length, range length and low end a line, then lower, upper and OOB. */
    class Table(val lines: IntArray, val oob: Boolean) {
        val n = lines.size / 3
        val codes = canonicalCodes(List(n) { lines[3 * it] })
        val lower = n - if (oob) 3 else 2
        val upper = lower + 1

        internal fun put(out: Bits, v: Int?) {
            if (v == null) {
                check(oob)
                out.put(codes[n - 1], lines[3 * (n - 1)])
                return
            }
            for (i in 0 until lower) {
                val len = lines[3 * i + 1]
                val low = lines[3 * i + 2]
                if (lines[3 * i] > 0 && v >= low && v - low < (1L shl len)) {
                    out.put(codes[i], lines[3 * i]); out.put(v - low, len)
                    return
                }
            }
            check(lines[3 * (if (v >= lines[3 * upper + 2]) upper else lower)] > 0) { "the table has no code for $v" }
            if (v >= lines[3 * upper + 2]) {
                out.put(codes[upper], lines[3 * upper]); out.put(v - lines[3 * upper + 2], 32)
            } else {
                out.put(codes[lower], lines[3 * lower]); out.put(lines[3 * lower + 2] - v, 32)
            }
        }
    }

    /** The standard tables B.1 to B.15 of T.88 Annex B, in order. */
    val STANDARD: List<Table> = listOf(
        Table(intArrayOf(
            1, 4, 0, 2, 8, 16, 3, 16, 272, 0, 32, -1, 3, 32, 65808,
        ), false),
        Table(intArrayOf(
            1, 0, 0, 2, 0, 1, 3, 0, 2, 4, 3, 3, 5, 6, 11, 0, 32, -1, 6, 32, 75, 6, 0, 0,
        ), true),
        Table(intArrayOf(
            8, 8, -256, 1, 0, 0, 2, 0, 1, 3, 0, 2, 4, 3, 3, 5, 6, 11, 8, 32, -257, 7, 32, 75, 6, 0, 0,
        ), true),
        Table(intArrayOf(
            1, 0, 1, 2, 0, 2, 3, 0, 3, 4, 3, 4, 5, 6, 12, 0, 32, -1, 5, 32, 76,
        ), false),
        Table(intArrayOf(
            7, 8, -255, 1, 0, 1, 2, 0, 2, 3, 0, 3, 4, 3, 4, 5, 6, 12, 7, 32, -256, 6, 32, 76,
        ), false),
        Table(intArrayOf(
            5, 10, -2048, 4, 9, -1024, 4, 8, -512, 4, 7, -256, 5, 6, -128, 5, 5, -64, 4, 5, -32, 2, 7, 0, 3, 7, 128, 3,
            8, 256, 4, 9, 512, 4, 10, 1024, 6, 32, -2049, 6, 32, 2048,
        ), false),
        Table(intArrayOf(
            4, 9, -1024, 3, 8, -512, 4, 7, -256, 5, 6, -128, 5, 5, -64, 4, 5, -32, 4, 5, 0, 5, 5, 32, 5, 6, 64, 4, 7,
            128, 3, 8, 256, 3, 9, 512, 3, 10, 1024, 5, 32, -1025, 5, 32, 2048,
        ), false),
        Table(intArrayOf(
            8, 3, -15, 9, 1, -7, 8, 1, -5, 9, 0, -3, 7, 0, -2, 4, 0, -1, 2, 1, 0, 5, 0, 2, 6, 0, 3, 3, 4, 4, 6, 1, 20, 4,
            4, 22, 4, 5, 38, 5, 6, 70, 5, 7, 134, 6, 7, 262, 7, 8, 390, 6, 10, 646, 9, 32, -16, 9, 32, 1670, 2, 0, 0,
        ), true),
        Table(intArrayOf(
            8, 4, -31, 9, 2, -15, 8, 2, -11, 9, 1, -7, 7, 1, -5, 4, 1, -3, 3, 1, -1, 3, 1, 1, 5, 1, 3, 6, 1, 5, 3, 5, 7,
            6, 2, 39, 4, 5, 43, 4, 6, 75, 5, 7, 139, 5, 8, 267, 6, 8, 523, 7, 9, 779, 6, 11, 1291, 9, 32, -32, 9, 32,
            3339, 2, 0, 0,
        ), true),
        Table(intArrayOf(
            7, 4, -21, 8, 0, -5, 7, 0, -4, 5, 0, -3, 2, 2, -2, 5, 0, 2, 6, 0, 3, 7, 0, 4, 8, 0, 5, 2, 6, 6, 5, 5, 70, 6,
            5, 102, 6, 6, 134, 6, 7, 198, 6, 8, 326, 6, 9, 582, 6, 10, 1094, 7, 11, 2118, 8, 32, -22, 8, 32, 4166, 2, 0,
            0,
        ), true),
        Table(intArrayOf(
            1, 0, 1, 2, 1, 2, 4, 0, 4, 4, 1, 5, 5, 1, 7, 5, 2, 9, 6, 2, 13, 7, 2, 17, 7, 3, 21, 7, 4, 29, 7, 5, 45, 7, 6,
            77, 0, 32, -1, 7, 32, 141,
        ), false),
        Table(intArrayOf(
            1, 0, 1, 2, 0, 2, 3, 1, 3, 5, 0, 5, 5, 1, 6, 6, 1, 8, 7, 0, 10, 7, 1, 11, 7, 2, 13, 7, 3, 17, 7, 4, 25, 8, 5,
            41, 8, 32, 73, 0, 32, -1, 0, 32, 0,
        ), false),
        Table(intArrayOf(
            1, 0, 1, 3, 0, 2, 4, 0, 3, 5, 0, 4, 4, 1, 5, 3, 3, 7, 6, 1, 15, 6, 2, 17, 6, 3, 21, 6, 4, 29, 6, 5, 45, 7, 6,
            77, 0, 32, -1, 7, 32, 141,
        ), false),
        Table(intArrayOf(
            3, 0, -2, 3, 0, -1, 1, 0, 0, 3, 0, 1, 3, 0, 2, 0, 32, -1, 0, 32, 3,
        ), false),
        Table(intArrayOf(
            7, 4, -24, 6, 2, -8, 5, 1, -4, 4, 0, -2, 3, 0, -1, 1, 0, 0, 3, 0, 1, 4, 0, 2, 5, 1, 3, 6, 2, 5, 7, 4, 9, 7,
            32, -25, 7, 32, 25,
        ), false),
    )
    private val B1 = STANDARD[0]
    private val B2 = STANDARD[1]
    private val B4 = STANDARD[3]
    private val B15 = STANDARD[14]

    /** An MSB-first bit writer. */
    internal class Bits {
        val bytes = ArrayList<Byte>()
        private var acc = 0
        private var count = 0
        fun put(v: Int, n: Int) {
            for (i in n - 1 downTo 0) {
                acc = (acc shl 1) or ((v ushr i) and 1)
                if (++count == 8) { bytes += acc.toByte(); acc = 0; count = 0 }
            }
        }
        fun align() { if (count > 0) put(0, 8 - count) }
        fun raw(b: ByteArray) { align(); for (x in b) bytes += x }
        fun toByteArray(): ByteArray { align(); return bytes.toByteArray() }
    }

    // ---- segments ---------------------------------------------------------------------------------

    /** An immediate region with its result on the page, or an intermediate one that waits for a refinement (7.3). */
    const val GENERIC_REGION = 38
    const val INTERMEDIATE_GENERIC_REGION = 36
    const val REFINEMENT_REGION = 42
    const val INTERMEDIATE_REFINEMENT_REGION = 40

    /** The combination operators of a region (7.4.1.5). */
    const val OR = 0
    const val AND = 1
    const val XOR = 2
    const val XNOR = 3
    const val REPLACE = 4

    /** [src] put on [dst] with its top left at ([x], [y]). */
    fun compose(dst: Glyph, src: Glyph, x: Int, y: Int, op: Int) {
        for (sy in 0 until src.h) for (sx in 0 until src.w) {
            if (x + sx !in 0 until dst.w || y + sy !in 0 until dst.h) continue
            val at = (y + sy) * dst.w + x + sx
            val v = src[sx, sy]
            dst.bits[at] = when (op) { OR -> dst.bits[at] or v; AND -> dst.bits[at] and v; XOR -> dst.bits[at] xor v; XNOR -> 1 - (dst.bits[at] xor v); else -> v }
        }
    }

    /** The region segment information (7.4.1). */
    private fun regionInfo(w: Int, h: Int, x: Int, y: Int, op: Int): ByteArray =
        be(w.toLong(), 4) + be(h.toLong(), 4) + be(x.toLong(), 4) + be(y.toLong(), 4) + byteArrayOf(op.toByte())

    /** A generic region (7.4.6) of [g] at ([x], [y]), arithmetic coded as [generic] does. */
    fun genericRegion(
        number: Int, type: Int, g: Glyph, x: Int, y: Int, op: Int, template: Int = 0, at: IntArray = nominalAt(template), typical: Boolean = false,
    ): ByteArray {
        val mq = MqEncoder()
        generic(mq, IntArray(1 shl 16), g, template, at, typical)
        val flags = (template shl 1) or (if (typical) 8 else 0) or (if (at.size == 24) 16 else 0)
        return segment(number, type, emptyList(), regionInfo(g.w, g.h, x, y, op) + byteArrayOf(flags.toByte()) + bytesOf(at) + mq.finish())
    }

    /** A refinement region (7.4.7) that turns [ref], the page or the region of [refs], into [g]. */
    fun refinementRegion(
        number: Int, type: Int, refs: List<Int>, g: Glyph, ref: Glyph, x: Int, y: Int, op: Int, template: Int, typical: Boolean,
        at: IntArray = NOMINAL_REFINEMENT_AT,
    ): ByteArray {
        val mq = MqEncoder()
        refine(mq, IntArray(1 shl 16), g, ref, 0, 0, template, at, typical)
        val flags = template or (if (typical) 2 else 0)
        return segment(
            number, type, refs,
            regionInfo(g.w, g.h, x, y, op) + byteArrayOf(flags.toByte()) + (if (template == 0) bytesOf(at) else ByteArray(0)) + mq.finish(),
        )
    }

    private fun be(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * (n - 1 - it))).toByte() }

    /** A segment header (7.2) with one-byte numbers, then [body]; [length] overrides the data length. */
    fun segment(number: Int, type: Int, refs: List<Int>, body: ByteArray, page: Int = 1, length: Long = body.size.toLong()): ByteArray =
        be(number.toLong(), 4) + type.toByte() +
            // More than four references take the long form (7.2.4), with a retention bit for each and for the segment.
            (if (refs.size <= 4) byteArrayOf((refs.size shl 5).toByte()) else be(0xE0000000L or refs.size.toLong(), 4) + ByteArray(refs.size / 8 + 1)) +
            refs.map { it.toByte() }.toByteArray() + byteArrayOf(page.toByte()) + be(length, 4) + body

    /**
     * The page information (7.4.8), white or [black] before anything is drawn. A [height] of -1 is
     * unknown until the last [endOfStripe], and [stripe] is the height of the tallest stripe.
     */
    fun pageInfo(width: Int, height: Int, black: Boolean = false, stripe: Int = 0): ByteArray = segment(
        0, 48, emptyList(),
        be(width.toLong(), 4) + be(height.toLong(), 4) + ByteArray(8) + byteArrayOf(if (black) 4 else 0) +
            be(if (stripe > 0) 0x8000L or stripe.toLong() else 0L, 2),
    )

    /** The end of a stripe whose last row is [y] (7.4.10). */
    fun endOfStripe(number: Int, y: Int): ByteArray = segment(number, 50, emptyList(), be(y.toLong(), 4))

    /** [g] in the T.6 coding that MMR bitmaps have (6.2.6), with an EOFB when [endOfBlock]. */
    private fun mmr(g: Glyph, endOfBlock: Boolean): ByteArray {
        val rows = ByteArray((g.w + 7) / 8 * g.h)
        for (y in 0 until g.h) for (x in 0 until g.w) {
            val at = y * ((g.w + 7) / 8) + x / 8
            if (g[x, y] == 1) rows[at] = (rows[at].toInt() or (0x80 ushr (x % 8))).toByte()
        }
        return CcittFax.encode(rows, -1, CcittOptions(g.w, g.h, endOfBlock, blackIs1 = true, encodedByteAlign = false, endOfLine = false))
    }

    /** The code table segment [number] (7.4.13, B.2) of [table], whose ranges must follow each other. */
    fun tableSegment(number: Int, table: Table): ByteArray {
        val low = table.lines[2]
        val last = table.lower - 1
        val high = table.lines[3 * last + 2] + (1 shl table.lines[3 * last + 1])
        val out = Bits()
        // Prefix lengths of 4 bits (HTPS) and range lengths of 4 (HTRS).
        out.put((if (table.oob) 1 else 0) or (3 shl 1) or (3 shl 4), 8)
        out.put(low, 32)
        out.put(high, 32)
        var next = low
        for (i in 0..last) {
            check(table.lines[3 * i + 2] == next) { "a gap before line $i" }
            next += 1 shl table.lines[3 * i + 1]
            out.put(table.lines[3 * i], 4)
            out.put(table.lines[3 * i + 1], 4)
        }
        for (i in table.lower until table.n) out.put(table.lines[3 * i], 4)
        return segment(number, 53, emptyList(), out.toByteArray())
    }

    /**
     * The tables a Huffman symbol dictionary chooses for its heights, widths and bitmap sizes
     * (7.4.2.1.6): 0 and 1 are the standard ones, 3 (1 for [size]) the next of [custom].
     */
    class DictionaryTables(val height: Int = 0, val width: Int = 0, val size: Int = 0, val custom: List<Table> = emptyList())

    /**
     * Symbol dictionary [number] (7.4.2) of [glyphs], Huffman coded without refinement: a height class
     * for each run of glyphs of one height, each class a collective bitmap, stored uncompressed
     * (BMSIZE 0) or with [mmr], and every glyph exported unless [exportRuns] and the count [exported] say
     * otherwise. Tables B.2 and B.4 have no codes for a
     * negative step, so with them the glyphs must come by height, then width.
     */
    fun plainDictionary(
        number: Int, glyphs: List<Glyph>, tables: DictionaryTables = DictionaryTables(), mmr: Boolean = false, refs: List<Int> = emptyList(),
        exportRuns: List<Int> = listOf(0, glyphs.size), exported: Int = glyphs.size,
    ): ByteArray {
        val custom = tables.custom.iterator()
        val heights = when (tables.height) { 0 -> B4; 1 -> STANDARD[4]; else -> custom.next() }
        val widths = when (tables.width) { 0 -> B2; 1 -> STANDARD[2]; else -> custom.next() }
        val sizes = if (tables.size == 0) B1 else custom.next()
        val out = Bits()
        var height = 0
        var from = 0
        while (from < glyphs.size) {
            val h = glyphs[from].h
            val group = glyphs.drop(from).takeWhile { it.h == h }
            from += group.size
            heights.put(out, h - height)
            height = h
            var width = 0
            for (g in group) { widths.put(out, g.w - width); width = g.w }
            widths.put(out, null)
            val total = group.sumOf { it.w }
            val collective = Glyph(total, h, IntArray(total * h))
            var x = 0
            for (g in group) { compose(collective, g, x, 0, REPLACE); x += g.w }
            if (mmr) {
                val data = mmr(collective, endOfBlock = false)
                sizes.put(out, data.size)
                out.raw(data)
            } else {
                sizes.put(out, 0)
                out.align()
                for (y in 0 until h) {
                    for (i in 0 until total) out.put(collective[i, y], 1)
                    out.align()
                }
            }
        }
        for (run in exportRuns) B1.put(out, run)
        val flags = 1 or (tables.height shl 2) or (tables.width shl 4) or (tables.size shl 6)
        return segment(number, 0, refs, be(flags.toLong(), 2) + be(exported.toLong(), 4) + be(glyphs.size.toLong(), 4) + out.toByteArray())
    }

    /** Pattern dictionary [number] (7.4.5) of [patterns], all of one size, coded with [template] or MMR. */
    fun patternDictionary(number: Int, patterns: List<Glyph>, template: Int, mmr: Boolean): ByteArray {
        val w = patterns[0].w
        val h = patterns[0].h
        val collective = Glyph(w * patterns.size, h, IntArray(w * patterns.size * h))
        for ((i, p) in patterns.withIndex()) compose(collective, p, i * w, 0, REPLACE)
        val body = if (mmr) mmr(collective, endOfBlock = false) else {
            // Table 27: the first adaptive pixel is the one a pattern to the left, the rest are nominal.
            val at = nominalAt(template).also { it[0] = -w; it[1] = 0 }
            MqEncoder().also { generic(it, IntArray(1 shl 16), collective, template, at) }.finish()
        }
        val flags = (if (mmr) 1 else 0) or (template shl 1)
        return segment(number, 16, emptyList(), byteArrayOf(flags.toByte(), w.toByte(), h.toByte()) + be(patterns.size - 1L, 4) + body)
    }

    /** The grid of a halftone region (7.4.5.1.2 and 7.4.5.1.3): [w] by [h] cells from ([x], [y]) along ([rx], [ry]), in 256ths of a pixel. */
    class Grid(val w: Int, val h: Int, val x: Int, val y: Int, val rx: Int, val ry: Int) {
        fun left(m: Int, n: Int): Int = (x + m * ry + n * rx) shr 8
        fun top(m: Int, n: Int): Int = (y + m * rx - n * ry) shr 8
    }

    /**
     * An immediate halftone region (7.4.5) of [width] by [height] at ([x], [y]), with pattern
     * [values] of [patterns] on its [grid], drawn with [op] on a [black] or white region, which goes on
     * the page with OR. With [skip], cells that miss the region are not coded (6.6.5.1).
     */
    fun halftoneRegion(
        number: Int, refs: List<Int>, width: Int, height: Int, x: Int, y: Int, grid: Grid, values: IntArray, patterns: List<Glyph>,
        template: Int, mmr: Boolean, skip: Boolean, op: Int, black: Boolean,
    ): ByteArray {
        val skipped = Glyph(grid.w, grid.h, IntArray(grid.w * grid.h) { i ->
            val left = grid.left(i / grid.w, i % grid.w)
            val top = grid.top(i / grid.w, i % grid.w)
            if (skip && (left + patterns[0].w <= 0 || left >= width || top + patterns[0].h <= 0 || top >= height)) 1 else 0
        })
        val bits = ceilLog2(patterns.size)
        val mq = MqEncoder()
        val cx = IntArray(1 shl 16)
        var body = ByteArray(0)
        for (j in bits - 1 downTo 0) {
            // Annex C.5: each plane is coded as its difference from the one above it.
            val plane = Glyph(grid.w, grid.h, IntArray(values.size) { i -> if (skipped.bits[i] == 1) 0 else ((values[i] shr j) xor (values[i] shr (j + 1))) and 1 })
            if (mmr) body += mmr(plane, endOfBlock = true) else generic(mq, cx, plane, template, nominalAt(template), skip = skipped)
        }
        if (!mmr) body = mq.finish()
        val flags = (if (mmr) 1 else 0) or (template shl 1) or (if (skip) 8 else 0) or (op shl 4) or (if (black) 0x80 else 0)
        return segment(
            number, 22, refs,
            regionInfo(width, height, x, y, OR) + byteArrayOf(flags.toByte()) + be(grid.w.toLong(), 4) + be(grid.h.toLong(), 4) +
                be(grid.x.toLong(), 4) + be(grid.y.toLong(), 4) + be(grid.rx.toLong(), 2) + be(grid.ry.toLong(), 2) + body,
        )
    }

    /** The region that [halftoneRegion] codes, as its cells draw it. */
    fun drawHalftone(width: Int, height: Int, grid: Grid, values: IntArray, patterns: List<Glyph>, op: Int, black: Boolean): Glyph {
        val region = Glyph(width, height, IntArray(width * height) { if (black) 1 else 0 })
        for (i in values.indices) compose(region, patterns[values[i]], grid.left(i / grid.w, i % grid.w), grid.top(i / grid.w, i % grid.w), op)
        return region
    }

    /** Flags of a symbol dictionary that starts with, or keeps, its bitmap coding contexts (7.4.2.1.1). */
    const val CONTEXTS_USED = 0x0100
    const val CONTEXTS_RETAINED = 0x0200

    /**
     * Symbol dictionary [number] of [glyphs], arithmetic coded with the generic [template], every
     * glyph exported and none of the [inputs] symbols of [refs]. [contexts] is where the coding
     * starts, and holds where it ended; [flags] says what a reader does about them. [exportRuns] and
     * [exported] are the export flags and the count of the header, for a dictionary whose own are damaged.
     */
    fun symbolDictionary(
        number: Int, refs: List<Int>, inputs: Int, glyphs: List<Glyph>, template: Int = 0, flags: Int = 0,
        contexts: IntArray = IntArray(1 shl 16), exportRuns: List<Int> = listOf(inputs, glyphs.size), exported: Int = glyphs.size,
    ): ByteArray {
        val c = Coder()
        val iadh = c.ctx(); val iadw = c.ctx(); val iaex = c.ctx()
        check(glyphs == glyphs.sortedBy { it.h }) { "glyphs must come by height" }
        var height = 0
        for (h in glyphs.map { it.h }.distinct()) {
            c.int(iadh, h - height)
            height = h
            var width = 0
            for (g in glyphs.filter { it.h == h }) {
                c.int(iadw, g.w - width)
                width = g.w
                generic(c.mq, contexts, g, template)
            }
            c.int(iadw, null)
        }
        for (run in exportRuns) c.int(iaex, run)
        val header = be((flags or (template shl 10)).toLong(), 2) + bytesOf(nominalAt(template)) +
            be(exported.toLong(), 4) + be(glyphs.size.toLong(), 4)
        return segment(number, 0, refs, header + c.mq.finish())
    }

    /**
     * Symbol dictionary [number] that refines and aggregates (SDREFAGG = 1, refinement template 1),
     * over the [known] symbols of the dictionaries it refers to, [refs]. Arithmetic coded unless
     * [huffman]. Every new symbol is exported. [contextFlags] and [contexts] are the flags and
     * contexts of [symbolDictionary], for the refinement contexts.
     */
    fun refinementDictionary(
        number: Int, refs: List<Int>, known: List<Glyph>, symbols: List<NewSymbol>, decoded: List<Glyph>, huffman: Boolean,
        contextFlags: Int = 0, contexts: IntArray = IntArray(1 shl 16),
    ): ByteArray {
        val flags = (if (huffman) 1 else 0) or 0x0002 or 0x1000 or contextFlags
        val header = be(flags.toLong(), 2) + (if (huffman) ByteArray(0) else byteArrayOf(3, -1, -3, -1, 2, -2, -2, -2)) +
            be(symbols.size.toLong(), 4) + be(symbols.size.toLong(), 4)
        val total = known.size + symbols.size
        val all = known + decoded
        // The Huffman form names a symbol with at least one bit, the arithmetic one with none when there is one.
        val body = if (huffman) huffmanBody(symbols, all, maxOf(1, ceilLog2(total)), known.size, contexts)
            else arithmeticBody(symbols, all, ceilLog2(total), known.size, contexts)
        return segment(number, 0, refs, header + body)
    }

    /** Symbols ordered as the dictionary codes them: by height class, then as given. */
    private fun classes(symbols: List<NewSymbol>): List<List<NewSymbol>> {
        val heights = symbols.map { it.h }
        check(heights == heights.sorted()) { "symbols must come in order of height" }
        return heights.distinct().map { h -> symbols.filter { it.h == h } }
    }

    private fun arithmeticBody(symbols: List<NewSymbol>, all: List<Glyph>, codeLen: Int, knownCount: Int, refCx: IntArray): ByteArray {
        val c = Coder()
        val iadh = c.ctx(); val iadw = c.ctx(); val iaex = c.ctx(); val iaai = c.ctx()
        val cx = TextContexts(c, codeLen, refCx)
        val fields = arithmeticFields(c, cx, AGGREGATE)
        var height = 0
        for (group in classes(symbols)) {
            c.int(iadh, group[0].h - height)
            height = group[0].h
            var width = 0
            for (sym in group) {
                c.int(iadw, sym.w - width)
                width = sym.w
                c.int(iaai, sym.instances.size)
                if (sym.instances.size == 1) {
                    val i = sym.instances[0]
                    c.iaid(cx.id, i.id, codeLen)
                    c.int(cx.rdx, i.rdx); c.int(cx.rdy, i.rdy)
                    refine(c.mq, refCx, i.target ?: all[i.id], all[i.id], i.rdx, i.rdy)
                } else {
                    textRegion(fields, sym.instances, all, AGGREGATE)
                }
            }
            c.int(iadw, null)
        }
        // Export flags: none of the known symbols, then every new one.
        c.int(iaex, knownCount); c.int(iaex, symbols.size)
        return c.mq.finish()
    }

    /** The text region of an aggregate symbol, refining with template 1 (Table 17). */
    private val AGGREGATE = TextLayout(refinement = 1)

    /** [arithmeticBody] in the Huffman form (6.5.8.2.2, Tables 17 and 18). */
    private fun huffmanBody(symbols: List<NewSymbol>, all: List<Glyph>, codeLen: Int, knownCount: Int, refCx: IntArray): ByteArray {
        val out = Bits()
        val tables = listOf(6, 8, 11, 15, 15, 15, 15, 1).map { STANDARD[it - 1] }
        val fields = huffmanFields(out, tables, { out.put(it, codeLen) }, refCx, AGGREGATE)
        var height = 0
        for (group in classes(symbols)) {
            B4.put(out, group[0].h - height)
            height = group[0].h
            var width = 0
            for (sym in group) {
                B2.put(out, sym.w - width)
                width = sym.w
                B1.put(out, sym.instances.size)
                if (sym.instances.size == 1) {
                    val i = sym.instances[0]
                    out.put(i.id, codeLen)
                    B15.put(out, i.rdx); B15.put(out, i.rdy)
                    refineInHuffman(out, B1, refCx, i.target ?: all[i.id], all[i.id], i.rdx, i.rdy, 1, NOMINAL_REFINEMENT_AT)
                } else {
                    textRegion(fields, sym.instances, all, AGGREGATE)
                }
            }
            B2.put(out, null)
        }
        B1.put(out, knownCount); B1.put(out, symbols.size)
        return out.toByteArray()
    }

    /** The options of a text region (7.4.4.1.1). [refinement] is the template that instances with a target refine with. */
    class TextLayout(
        val corner: Int = TOP_LEFT, val transposed: Boolean = false, val logStrips: Int = 0, val op: Int = OR, val dsOffset: Int = 0,
        val black: Boolean = false, val refinement: Int? = null, val refinementAt: IntArray = NOMINAL_REFINEMENT_AT,
    )

    /** The reference corners (7.4.4.1.1). */
    const val BOTTOM_LEFT = 0
    const val TOP_LEFT = 1
    const val BOTTOM_RIGHT = 2
    const val TOP_RIGHT = 3

    /**
     * The tables a Huffman text region chooses for each field (7.4.4.1.2), 3 (1 for [rsize]) for the
     * next of [custom], and the length of the code of each symbol, 0 for one no instance uses.
     */
    class HuffmanText(
        val idLengths: List<Int>, val fs: Int = 0, val ds: Int = 0, val dt: Int = 0, val rdw: Int = 0, val rdh: Int = 0,
        val rdx: Int = 0, val rdy: Int = 0, val rsize: Int = 0, val custom: List<Table> = emptyList(),
    )

    /** Where the coding of a text region writes each field, arithmetic or Huffman. */
    private class TextFields(
        val dt: (Int) -> Unit, val fs: (Int) -> Unit, val ds: (Int?) -> Unit, val curt: (Int) -> Unit, val id: (Int) -> Unit,
        val ri: (Int) -> Unit, val refine: (Instance, Glyph, Glyph) -> Unit,
    )

    /** An instance as 6.4.5 codes it: its span along S, and T of its reference corner. */
    private class Placed(val instance: Instance, val glyph: Glyph, val start: Int, val length: Int, val t: Int)

    /** [instances] by strip, in the order a region codes and draws them: by T, then as given. */
    private fun strips(instances: List<Instance>, all: List<Glyph>, layout: TextLayout): List<Pair<Int, List<Placed>>> {
        val placed = instances.map { i ->
            val g = i.target ?: all[i.id]
            val right = layout.corner == BOTTOM_RIGHT || layout.corner == TOP_RIGHT
            val bottom = layout.corner == BOTTOM_LEFT || layout.corner == BOTTOM_RIGHT
            if (layout.transposed) Placed(i, g, i.t, g.h, i.s + if (right) g.w - 1 else 0)
            else Placed(i, g, i.s, g.w, i.t + if (bottom) g.h - 1 else 0)
        }
        return placed.groupBy { it.t shr layout.logStrips }.entries.sortedBy { it.key }.map { it.key to it.value }
    }

    /** [instances] drawn on [region] as a text region with [layout] draws them. */
    fun drawText(region: Glyph, instances: List<Instance>, all: List<Glyph>, layout: TextLayout) {
        for ((_, strip) in strips(instances, all, layout)) for (p in strip) compose(region, p.glyph, p.instance.s, p.instance.t, layout.op)
    }

    /**
     * The 6.4.5 instance loop inverted. The first strip delta is 1, the least that the standard
     * tables hold, so the strips count from -1.
     */
    private fun textRegion(out: TextFields, instances: List<Instance>, all: List<Glyph>, layout: TextLayout) {
        out.dt(1)
        var strip = -1
        var firstS = 0
        for ((index, row) in strips(instances, all, layout)) {
            out.dt(index - strip)
            strip = index
            var curS = 0
            for ((k, p) in row.withIndex()) {
                // S counts to the last pixel of an instance, whichever corner its place names.
                if (k == 0) { out.fs(p.start - firstS); firstS = p.start } else out.ds(p.start - curS - layout.dsOffset)
                curS = p.start + p.length - 1
                if (layout.logStrips > 0) out.curt(p.t - (index shl layout.logStrips))
                out.id(p.instance.id)
                if (layout.refinement == null) continue
                out.ri(if (p.instance.target != null) 1 else 0)
                if (p.instance.target != null) out.refine(p.instance, p.glyph, all[p.instance.id])
            }
            // Every strip ends with an OOB, the last one too (6.4.5).
            out.ds(null)
        }
    }

    /** The contexts of the arithmetic fields of a text region, which an aggregating dictionary keeps from symbol to symbol. */
    private class TextContexts(c: Coder, val codeLen: Int, val refCx: IntArray) {
        val dt = c.ctx(); val fs = c.ctx(); val ds = c.ctx(); val it = c.ctx(); val ri = c.ctx()
        val rdw = c.ctx(); val rdh = c.ctx(); val rdx = c.ctx(); val rdy = c.ctx()
        val id = IntArray(1 shl (codeLen + 1))
    }

    private fun arithmeticFields(c: Coder, cx: TextContexts, layout: TextLayout) = TextFields(
        dt = { c.int(cx.dt, it) }, fs = { c.int(cx.fs, it) }, ds = { c.int(cx.ds, it) }, curt = { c.int(cx.it, it) },
        id = { c.iaid(cx.id, it, cx.codeLen) }, ri = { c.int(cx.ri, it) },
        refine = { i, glyph, ref ->
            val rdw = glyph.w - ref.w
            val rdh = glyph.h - ref.h
            c.int(cx.rdw, rdw); c.int(cx.rdh, rdh); c.int(cx.rdx, i.rdx); c.int(cx.rdy, i.rdy)
            refine(c.mq, cx.refCx, glyph, ref, (rdw shr 1) + i.rdx, (rdh shr 1) + i.rdy, layout.refinement!!, layout.refinementAt)
        },
    )

    /** A bitmap refined inside Huffman data: its size by [sizes], then its own arithmetic data on a byte boundary. */
    private fun refineInHuffman(
        out: Bits, sizes: Table, cx: IntArray, glyph: Glyph, ref: Glyph, dx: Int, dy: Int, template: Int, at: IntArray,
    ) {
        val mq = MqEncoder()
        refine(mq, cx, glyph, ref, dx, dy, template, at)
        val data = mq.finish()
        sizes.put(out, data.size)
        out.raw(data)
    }

    /** The Huffman fields, with [tables] for FS, DS, DT, RDW, RDH, RDX, RDY and RSIZE, and [id] for a symbol's code. */
    private fun huffmanFields(out: Bits, tables: List<Table>, id: (Int) -> Unit, refCx: IntArray, layout: TextLayout) = TextFields(
        dt = { tables[2].put(out, it) }, fs = { tables[0].put(out, it) }, ds = { tables[1].put(out, it) },
        curt = { out.put(it, layout.logStrips) }, id = id, ri = { out.put(it, 1) },
        refine = { i, glyph, ref ->
            val rdw = glyph.w - ref.w
            val rdh = glyph.h - ref.h
            tables[3].put(out, rdw); tables[4].put(out, rdh); tables[5].put(out, i.rdx); tables[6].put(out, i.rdy)
            refineInHuffman(out, tables[7], refCx, glyph, ref, (rdw shr 1) + i.rdx, (rdh shr 1) + i.rdy, layout.refinement!!, layout.refinementAt)
        },
    )

    /**
     * A text region (7.4.4) of [width] by [height] at the page origin, placing [instances] of the
     * [symbols] of the dictionaries [refs], which also name the segments of custom tables. Arithmetic
     * coded, or with the tables of [huffman].
     */
    fun textRegionSegment(
        number: Int, refs: List<Int>, width: Int, height: Int, symbols: List<Glyph>, instances: List<Instance>,
        layout: TextLayout = TextLayout(), huffman: HuffmanText? = null, type: Int = 6,
    ): ByteArray {
        val flags = (if (huffman != null) 1 else 0) or (if (layout.refinement != null) 2 else 0) or (layout.logStrips shl 2) or
            (layout.corner shl 4) or (if (layout.transposed) 0x40 else 0) or (layout.op shl 7) or (if (layout.black) 0x200 else 0) or
            ((layout.dsOffset and 31) shl 10) or ((layout.refinement ?: 0) shl 15)
        var header = regionInfo(width, height, 0, 0, OR) + be(flags.toLong(), 2)
        val body: ByteArray
        if (huffman == null) {
            val c = Coder()
            // One symbol needs no bits to name it (6.5.8.2.3).
            val cx = TextContexts(c, ceilLog2(symbols.size), IntArray(1 shl 16))
            textRegion(arithmeticFields(c, cx, layout), instances, symbols, layout)
            body = c.mq.finish()
        } else {
            val custom = huffman.custom.iterator()
            fun pick(choice: Int, vararg standard: Int): Table = if (choice < standard.size) STANDARD[standard[choice] - 1] else custom.next()
            val tables = listOf(
                pick(huffman.fs, 6, 7), pick(huffman.ds, 8, 9, 10), pick(huffman.dt, 11, 12, 13), pick(huffman.rdw, 14, 15),
                pick(huffman.rdh, 14, 15), pick(huffman.rdx, 14, 15), pick(huffman.rdy, 14, 15), pick(huffman.rsize, 1),
            )
            header += be(
                (huffman.fs or (huffman.ds shl 2) or (huffman.dt shl 4) or (huffman.rdw shl 6) or (huffman.rdh shl 8) or
                    (huffman.rdx shl 10) or (huffman.rdy shl 12) or (huffman.rsize shl 14)).toLong(), 2,
            )
            val out = Bits()
            symbolIdLengths(out, huffman.idLengths)
            val codes = canonicalCodes(huffman.idLengths)
            textRegion(huffmanFields(out, tables, { out.put(codes[it], huffman.idLengths[it]) }, IntArray(1 shl 16), layout), instances, symbols, layout)
            body = out.toByteArray()
        }
        if (layout.refinement == 0) header += bytesOf(layout.refinementAt)
        return segment(number, type, refs, header + be(instances.size.toLong(), 4) + body)
    }

    /**
     * The code lengths of the symbol IDs (7.4.3.1.7): 35 run code lengths, then the lengths by run
     * code, where 32 repeats the last length and 33 and 34 repeat 0.
     */
    private fun symbolIdLengths(out: Bits, lengths: List<Int>) {
        val runs = ArrayList<IntArray>() // code, extra value, extra bits
        var i = 0
        while (i < lengths.size) {
            var n = 1
            while (i + n < lengths.size && lengths[i + n] == lengths[i]) n++
            when {
                lengths[i] == 0 && n >= 11 -> { n = minOf(n, 138); runs += intArrayOf(34, n - 11, 7) }
                lengths[i] == 0 && n >= 3 -> runs += intArrayOf(33, n - 3, 3)
                n >= 4 -> { n = minOf(n, 7); runs += intArrayOf(lengths[i], 0, 0); runs += intArrayOf(32, n - 4, 2) }
                else -> { n = 1; runs += intArrayOf(lengths[i], 0, 0) }
            }
            i += n
        }
        val used = runs.map { it[0] }.distinct()
        val runLengths = List(35) { if (it in used) maxOf(1, ceilLog2(used.size)) else 0 }
        for (l in runLengths) out.put(l, 4)
        val codes = canonicalCodes(runLengths)
        for ((code, extra, bits) in runs) { out.put(codes[code], runLengths[code]); out.put(extra, bits) }
        out.align()
    }

    /** [instances] drawn with OR on a [width] by [height] page, as packed rows with a set bit white, as [Jbig2Decoder] gives a page. */
    fun page(width: Int, height: Int, symbols: List<Glyph>, instances: List<Instance>): ByteArray {
        val px = IntArray(width * height)
        for (i in instances) {
            val g = i.target ?: symbols[i.id]
            for (y in 0 until g.h) for (x in 0 until g.w) {
                if (g[x, y] == 1 && i.s + x in 0 until width && i.t + y in 0 until height) px[(i.t + y) * width + i.s + x] = 1
            }
        }
        return packed(Glyph(width, height, px))
    }

    /** [page] as [Jbig2Decoder] returns one: rows packed MSB first, a set bit white. */
    fun packed(page: Glyph): ByteArray {
        val width = page.w
        val height = page.h
        val px = page.bits
        val stride = (width + 7) / 8
        val out = ByteArray(stride * height)
        for (y in 0 until height) for (x in 0 until width) {
            if (px[y * width + x] == 0) out[y * stride + x / 8] = (out[y * stride + x / 8].toInt() or (0x80 ushr (x % 8))).toByte()
        }
        return out
    }

    /** The glyph a new symbol's instances make, drawn with OR at their places. */
    fun render(sym: NewSymbol, all: List<Glyph>): Glyph {
        val bits = IntArray(sym.w * sym.h)
        for (i in sym.instances) {
            val g = i.target ?: all[i.id]
            val s0 = if (sym.instances.size == 1) 0 else i.s
            val t0 = if (sym.instances.size == 1) 0 else i.t
            for (y in 0 until g.h) for (x in 0 until g.w) {
                if (g[x, y] == 1 && s0 + x in 0 until sym.w && t0 + y in 0 until sym.h) bits[(t0 + y) * sym.w + s0 + x] = 1
            }
        }
        return Glyph(sym.w, sym.h, bits)
    }
}
