package io.github.yuroyami.imagekodec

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
            for (k in 0 until layout.size / 2) context = context or (g[x + layout[2 * k], y + layout[2 * k + 1]] shl k)
            mq.encode(cx, context, g[x, y])
        }
    }

    private fun ceilLog2(n: Int): Int { var b = 0; while ((1 shl b) < n) b++; return b }

    // ---- Huffman ----------------------------------------------------------------------------------

    /** A standard table as Annex B lists it: prefix length, range length and low end a line, then lower, upper and OOB. */
    private class Table(val lines: IntArray, val oob: Boolean) {
        val n = lines.size / 3
        val codes = IntArray(n)

        init {
            // B.3: codes assigned in order of length, and in table order within a length.
            val lens = IntArray(n) { lines[3 * it] }
            var code = 0
            for (len in 1..32) {
                code = code shl 1
                for (i in 0 until n) if (lens[i] == len) codes[i] = code++
            }
        }

        val lower = n - if (oob) 3 else 2
        val upper = lower + 1

        fun put(out: Bits, v: Int?) {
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
            if (v >= lines[3 * upper + 2]) {
                out.put(codes[upper], lines[3 * upper]); out.put(v - lines[3 * upper + 2], 32)
            } else {
                out.put(codes[lower], lines[3 * lower]); out.put(lines[3 * lower + 2] - v, 32)
            }
        }
    }

    // The standard tables of T.88 Annex B that the plain dictionary uses.
    private val B1 = Table(intArrayOf(1, 4, 0, 2, 8, 16, 3, 16, 272, 0, 32, -1, 3, 32, 65808), false)
    private val B2 = Table(intArrayOf(1, 0, 0, 2, 0, 1, 3, 0, 2, 4, 3, 3, 5, 6, 11, 0, 32, -1, 6, 32, 75, 6, 0, 0), true)
    private val B4 = Table(intArrayOf(1, 0, 1, 2, 0, 2, 3, 0, 3, 4, 3, 4, 5, 6, 12, 0, 32, -1, 5, 32, 76), false)
    /** An MSB-first bit writer. */
    private class Bits {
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
        be(number.toLong(), 4) + byteArrayOf(type.toByte(), (refs.size shl 5).toByte()) +
            refs.map { it.toByte() }.toByteArray() + byteArrayOf(page.toByte()) + be(length, 4) + body

    fun pageInfo(width: Int, height: Int): ByteArray =
        segment(0, 48, emptyList(), be(width.toLong(), 4) + be(height.toLong(), 4) + ByteArray(8) + byteArrayOf(0, 0, 0))

    /**
     * Symbol dictionary [number] (7.4.2) of [glyphs], Huffman coded without refinement: a height class
     * for each height, its widths in increasing order, each class a collective bitmap stored
     * uncompressed (BMSIZE 0), and every glyph exported unless [exportRuns] and the count [exported] say
     * otherwise. The glyphs must come in that order.
     */
    fun plainDictionary(
        number: Int, glyphs: List<Glyph>, exportRuns: List<Int> = listOf(0, glyphs.size), exported: Int = glyphs.size,
    ): ByteArray {
        check(glyphs == glyphs.sortedWith(compareBy({ it.h }, { it.w }))) { "glyphs must come by height, then width" }
        val out = Bits()
        var height = 0
        for (h in glyphs.map { it.h }.distinct()) {
            val group = glyphs.filter { it.h == h }
            B4.put(out, h - height)
            height = h
            var width = 0
            for (g in group) { B2.put(out, g.w - width); width = g.w }
            B2.put(out, null)
            B1.put(out, 0)
            out.align()
            for (y in 0 until h) {
                val row = Bits()
                for (g in group) for (x in 0 until g.w) row.put(g[x, y], 1)
                out.raw(row.toByteArray())
            }
        }
        for (run in exportRuns) B1.put(out, run)
        return segment(number, 0, emptyList(), be(0x0001, 2) + be(exported.toLong(), 4) + be(glyphs.size.toLong(), 4) + out.toByteArray())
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
        val body = if (huffman) ByteArray(16) else arithmeticBody(symbols, all, ceilLog2(total), known.size, contexts)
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
        val iardx = c.ctx(); val iardy = c.ctx(); val iadt = c.ctx(); val iafs = c.ctx(); val iads = c.ctx()
        val iari = c.ctx(); val iardw = c.ctx(); val iardh = c.ctx()
        val iaid = IntArray(1 shl (codeLen + 1))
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
                    c.iaid(iaid, i.id, codeLen)
                    c.int(iardx, i.rdx); c.int(iardy, i.rdy)
                    refine(c.mq, refCx, i.target ?: all[i.id], all[i.id], i.rdx, i.rdy)
                } else {
                    textRegion(c, sym.instances, all, codeLen, iadt, iafs, iads, iaid, iari, iardw, iardh, iardx, iardy, refCx, refinement = true)
                }
            }
            c.int(iadw, null)
        }
        // Export flags: none of the known symbols, then every new one.
        c.int(iaex, knownCount); c.int(iaex, symbols.size)
        return c.mq.finish()
    }

    /**
     * The 6.4.5 instance loop inverted, for one strip with the reference corner at the top left and
     * no offset: the instances in order of T and then S, each placed one pixel past the last.
     */
    private fun textRegion(
        c: Coder, instances: List<Instance>, all: List<Glyph>, codeLen: Int, iadt: IntArray, iafs: IntArray, iads: IntArray,
        iaid: IntArray, iari: IntArray, iardw: IntArray, iardh: IntArray, iardx: IntArray, iardy: IntArray, refCx: IntArray,
        refinement: Boolean,
    ) {
        c.int(iadt, 0)
        var stripT = 0
        val strips = instances.groupBy { it.t }.entries.sortedBy { it.key }.map { it.key to it.value }
        var firstS = 0
        for ((t, row) in strips) {
            c.int(iadt, t - stripT)
            stripT = t
            var curS = 0
            for ((k, i) in row.sortedBy { it.s }.withIndex()) {
                if (k == 0) { c.int(iafs, i.s - firstS); firstS = i.s } else c.int(iads, i.s - curS)
                c.iaid(iaid, i.id, codeLen)
                val glyph = i.target ?: all[i.id]
                if (refinement) {
                    c.int(iari, if (i.target != null) 1 else 0)
                    if (i.target != null) {
                        val ref = all[i.id]
                        val rdw = glyph.w - ref.w
                        val rdh = glyph.h - ref.h
                        c.int(iardw, rdw); c.int(iardh, rdh); c.int(iardx, i.rdx); c.int(iardy, i.rdy)
                        refine(c.mq, refCx, glyph, ref, (rdw shr 1) + i.rdx, (rdh shr 1) + i.rdy)
                    }
                }
                curS = i.s + glyph.w - 1
            }
            // Every strip ends with an OOB, the last one too (6.4.5).
            c.int(iads, null)
        }
    }

    /**
     * An immediate text region (7.4.4) of [width] by [height] at the page origin, arithmetic coded,
     * placing [instances] of the [symbols] of the dictionaries [refs], with refinement template 1
     * when [refinement] is set.
     */
    fun textRegionSegment(
        number: Int, refs: List<Int>, width: Int, height: Int, symbols: List<Glyph>, instances: List<Instance>, refinement: Boolean = false,
    ): ByteArray {
        val c = Coder()
        // One symbol needs no bits to name it (6.5.8.2.3).
        val codeLen = ceilLog2(symbols.size)
        textRegion(c, instances, symbols, codeLen, c.ctx(), c.ctx(), c.ctx(), IntArray(1 shl (codeLen + 1)), c.ctx(),
            c.ctx(), c.ctx(), c.ctx(), c.ctx(), IntArray(1 shl 16), refinement)
        val body = be(width.toLong(), 4) + be(height.toLong(), 4) + ByteArray(8) + byteArrayOf(0) +
            be(if (refinement) 0x8012 else 0x0010, 2) + be(instances.size.toLong(), 4) + c.mq.finish()
        return segment(number, 6, refs, body)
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
