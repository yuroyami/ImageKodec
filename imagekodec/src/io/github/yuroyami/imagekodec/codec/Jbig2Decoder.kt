package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.DecodeCancelled
import io.github.yuroyami.imagekodec.internal.cancellable


/**
 * A pure-Kotlin JBIG2 decoder (ITU-T T.88) covering the flavours PDFs use for
 * scanned and OCR'd bilevel images. Produces a 1-bit-per-pixel bitmap. JBIG2
 * carries no magic bytes and no dimensions of its own, so it is not part of the
 * `ImageKodec.decode` sniff path; call this directly with the size the container
 * declared.
 *
 * Scope: the MQ arithmetic decoder (Annex E), arithmetic integer decoding
 * (Annex A), generic region decoding (6.2, templates 0-3 + TPGDON, and the
 * extended template of Amendment 2), MMR-coded regions via the shared CCITT G4
 * core (6.2.6), generic refinement (6.3, templates 0/1 + TPGRON), symbol
 * dictionary (6.5, arithmetic and Huffman, with the refinement and aggregation
 * of one or several instances), text region (6.4, arithmetic and Huffman, with
 * symbol refinement), pattern dictionary (6.7), halftone regions (6.6), the
 * standard Huffman tables B.1-B.15 and custom code table segments (7.4.13).
 * Values here follow the T.88 reference tables.
 */
public object Jbig2Decoder {

    /**
     * Decode [data] (the `/JBIG2Decode` stream) with optional [globals] into a 1bpp bitmap of [width]
     * by [height] pixels. Rows are packed MSB first and padded to a whole byte, and a set bit is white.
     *
     * Returns null when the stream is damaged or uses a feature this decoder lacks, and when [width] or
     * [height] is not positive or the page would pass 2^28 pixels. A page is never returned without a
     * segment that failed to decode. Arithmetic data carries no checksum, so damage inside it can also
     * decode to other pixels. Where the arithmetic data of a region ends early, the rows it does not
     * reach keep the colour of the page, and the page is still returned.
     *
     * The input size says little about the page, because a blank scanned page takes a few dozen bytes,
     * so the page is held to the pixel ceiling alone. A stream whose regions and characters cover the
     * page dozens of times over counts as damaged.
     *
     * [cancellationCheck], when given, runs before each segment, every 64 rows of a generic or
     * refinement region, and about once for each million pixels that the characters of a text region draw,
     * and may throw to stop a decode whose result no longer matters; what it throws comes out of this
     * call as it is.
     */
    public fun decode(
        data: ByteArray,
        globals: ByteArray?,
        width: Int,
        height: Int,
        cancellationCheck: (() -> Unit)? = null,
    ): ByteArray? = cancellable(cancellationCheck) { cancel ->
        try {
            decodeChecked(data, globals, width, height, cancel)
        } catch (e: DecodeCancelled) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * [decode] without its catch-all: a damaged stream or a missing feature throws
     * [ImageDecodeException], and anything else is a fault that escapes, so a test can tell the two
     * apart (#102). [decode] keeps returning null for both.
     */
    internal fun decodeChecked(data: ByteArray, globals: ByteArray?, width: Int, height: Int, cancel: (() -> Unit)? = null): ByteArray? {
        if (width < 1 || height < 1 || width.toLong() * height > Budget.MAX_PIXELS) return null
        return Ctx(cancel).decodeEmbedded(data, globals, width, height)
    }

    // The MQ arithmetic decoder (T.88 Annex E) lives in the shared [MqDecoder],
    // which JPEG 2000 tier-1 coding reuses (the two specs define one coder).

    /** Arithmetic integer decoding (Annex A). [cx] is a 512-entry context store per IAx procedure. */
    private fun decodeInt(mq: MqDecoder, cx: IntArray): Int? {
        var prev = 1
        fun bit(): Int {
            val b = mq.bit(cx, prev)
            prev = if (prev < 256) (prev shl 1) or b else ((((prev shl 1) or b) and 511) or 256)
            return b
        }
        val s = bit()
        var v: Int
        var n: Int
        val offset: Int
        if (bit() == 0) { n = 2; offset = 0 }
        else if (bit() == 0) { n = 4; offset = 4 }
        else if (bit() == 0) { n = 6; offset = 20 }
        else if (bit() == 0) { n = 8; offset = 84 }
        else if (bit() == 0) { n = 12; offset = 340 }
        else { n = 32; offset = 4436 }
        v = 0
        repeat(n) { v = (v shl 1) or bit() }
        v += offset
        return when {
            s == 0 -> v
            v > 0 -> -v
            else -> null // OOB
        }
    }

    /**
     * The contexts of the IAID procedure (Annex A.3) for IDs of [codeLen] bits, twice as many as there are
     * IDs, in blocks made when a bit first needs one. A region of a few bytes may refer to a million symbols
     * and name one of them.
     */
    private class IdContexts(val codeLen: Int) {
        private val blocks = arrayOfNulls<IntArray>((2 shl codeLen shr BLOCK_BITS) + 1)

        fun decode(mq: MqDecoder): Int {
            var prev = 1
            repeat(codeLen) {
                val block = blocks[prev shr BLOCK_BITS] ?: IntArray(1 shl BLOCK_BITS).also { blocks[prev shr BLOCK_BITS] = it }
                prev = (prev shl 1) or mq.bit(block, prev and (1 shl BLOCK_BITS) - 1)
            }
            return prev - (1 shl codeLen)
        }

        private companion object {
            const val BLOCK_BITS = 8
        }
    }

    /**
     * The largest side of a dictionary symbol or a refined text symbol. A symbol is a glyph, and
     * this decoder has always refused larger ones in its Huffman path and in symbol refinement.
     */
    private const val MAX_SYMBOL_SIDE = 10000

    /**
     * The most symbols a segment may name, those of all the dictionaries it refers to together. Each
     * reference is a byte and can name a dictionary of 100000 symbols again.
     */
    private const val MAX_KNOWN_SYMBOLS = 1 shl 20

    /**
     * The most entries the dictionaries of a page may hold together: each new symbol, each exported one and
     * each pattern. An entry takes no more than a bit or two of coded data, and none at all when a run of a
     * few bytes exports the symbols of another dictionary again.
     */
    private const val MAX_DICTIONARY_ENTRIES = 1 shl 20

    /**
     * The most pixels the pattern dictionaries of a page may hold together, which has room for 256 grays of
     * the largest pattern, 255 by 255. A header of a few bytes sizes them, whatever data follows.
     */
    private const val MAX_PATTERN_PIXELS = 1L shl 24

    /** How many times over a halftone grid's patterns may cover its region (#128). */
    private const val HALFTONE_COVER = 16L

    /**
     * The bytes of coding contexts the symbol dictionaries of a page may keep together, 1024 sets of
     * the largest template. A dictionary of some 20 bytes can ask to keep one.
     */
    private const val KEPT_CONTEXTS_LIMIT = 1L shl 26

    /** The pattern pixels any halftone grid may draw, however small its region. */
    private const val HALFTONE_SLACK = 1L shl 20

    /**
     * The pixels that the regions of a page may decode and draw: this many times the page, or more in a long stream.
     * Regions cover their page about once, but a character takes a few bits and may be as large as the page.
     */
    private const val PAGE_COVER = 32L
    private const val PAGE_SLACK = 1L shl 24

    /** The work of placing one bitmap beside its pixels, in pixels, and the work between two cancellation checks. */
    private const val PLACE_WORK = 4L
    private const val WORK_PER_CHECK = 1L shl 20

    /**
     * The context that codes SLTP, whether a row repeats the row above, under typical prediction
     * (T.88 6.2.5.7, Figures 8 to 11), by template. [Jbig2Encoder] codes with the same contexts.
     */
    internal val TPGDON_CONTEXTS: IntArray = intArrayOf(0x9B25, 0x0795, 0x00E5, 0x0195)

    /**
     * The bit of template 0's context that each of the 12 adaptive pixels of the extended template
     * takes, A1 to A12 (T.88 Amendment 2, Table 5 and Figure 3(b)). At their nominal places they are
     * the pixels template 0 has there, so both templates share one context layout.
     */
    private val EXTENDED_AT_BITS = intArrayOf(1, 13, 9, 14, 12, 5, 2, 3, 11, 4, 15, 10)

    private fun newCx() = IntArray(1 shl 16)
    private fun newIntCx() = IntArray(512)

    // ---- Huffman tables (Annex B) -------------------------------------------

    private class HuffLine(val prefLen: Int, val rangeLen: Int, val rangeLow: Int)

    /**
     * A Huffman table built with the Annex B.3 canonical assignment. [lowHigh]
     * marks the lower/upper-range convention used by the standard and custom
     * tables: the line at n-(oob?3:2) is the lower range (reads 32 bits and
     * subtracts), the following line the upper range. Tables built from raw
     * code lengths (runcodes, symbol IDs) pass lowHigh=false.
     */
    private class HuffTable(lines: List<HuffLine>, oob: Boolean, lowHigh: Boolean = true) {
        /** The lines with a code, by length and then by order, which is the order of their codes. */
        private val coded: IntArray
        private val rangeLens = IntArray(lines.size) { lines[it].rangeLen }
        private val rangeLows = IntArray(lines.size) { lines[it].rangeLow }
        private val lowIdx = if (lowHigh) lines.size - (if (oob) 3 else 2) else -1
        private val oobIdx = if (oob) lines.size - 1 else -1

        /** For each length, how many codes it has, the first of them, and where that one stands in [coded]. */
        private val counts = IntArray(MAX_LENGTH + 1)
        private val firstCodes = IntArray(MAX_LENGTH + 1)
        private val firstAt = IntArray(MAX_LENGTH + 2)

        init {
            // No code of more than 32 bits is ever read.
            for (l in lines) if (l.prefLen in 1..MAX_LENGTH) counts[l.prefLen]++
            for (length in 1..MAX_LENGTH) {
                firstCodes[length] = (firstCodes[length - 1] + counts[length - 1]) shl 1
                firstAt[length + 1] = firstAt[length] + counts[length]
            }
            coded = IntArray(firstAt[MAX_LENGTH + 1])
            val next = firstAt.copyOf()
            for ((i, l) in lines.withIndex()) if (l.prefLen in 1..MAX_LENGTH) coded[next[l.prefLen]++] = i
        }

        /** Decode one value; null signals OOB. Throws on an unassigned prefix. */
        fun decode(r: HuffReader): Int? {
            var code = 0
            for (length in 1..MAX_LENGTH) {
                code = (code shl 1) or r.bit()
                val k = code - firstCodes[length]
                if (k !in 0 until counts[length]) continue
                return when (val line = coded[firstAt[length] + k]) {
                    oobIdx -> null
                    lowIdx -> rangeLows[line] - r.bits(rangeLens[line])
                    else -> rangeLows[line] + r.bits(rangeLens[line])
                }
            }
            throw ImageDecodeException("JBIG2: undefined Huffman prefix")
        }

        private companion object {
            const val MAX_LENGTH = 32
        }
    }

    /** MSB-first bit reader for Huffman-coded segment bodies. */
    private class HuffReader(val d: ByteArray, start: Int, val end: Int) {
        var pos = start
        private var bit = 0

        fun bit(): Int {
            if (pos >= end) throw ImageDecodeException("JBIG2: Huffman read past the segment end")
            val v = (d[pos].toInt() shr (7 - bit)) and 1
            if (++bit == 8) { bit = 0; pos++ }
            return v
        }

        fun bits(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bit() }; return v }
        fun align() { if (bit != 0) { bit = 0; pos++ } }
        fun advance(n: Int) { align(); pos += n }
    }

    private fun table(oob: Boolean, vararg t: Int): HuffTable {
        val lines = ArrayList<HuffLine>(t.size / 3)
        var i = 0
        while (i < t.size) { lines.add(HuffLine(t[i], t[i + 1], t[i + 2])); i += 3 }
        return HuffTable(lines, oob)
    }

    // Standard tables B.1-B.15; line order (incl. lower/upper/OOB position) is load-bearing.
    private val TABLE_B1 = table(false, 1, 4, 0, 2, 8, 16, 3, 16, 272, 0, 32, -1, 3, 32, 65808)
    private val TABLE_B2 = table(true, 1, 0, 0, 2, 0, 1, 3, 0, 2, 4, 3, 3, 5, 6, 11, 0, 32, -1, 6, 32, 75, 6, 0, 0)
    private val TABLE_B3 = table(
        true, 8, 8, -256, 1, 0, 0, 2, 0, 1, 3, 0, 2, 4, 3, 3, 5, 6, 11, 8, 32, -257, 7, 32, 75, 6, 0, 0,
    )
    private val TABLE_B4 = table(false, 1, 0, 1, 2, 0, 2, 3, 0, 3, 4, 3, 4, 5, 6, 12, 0, 32, -1, 5, 32, 76)
    private val TABLE_B5 = table(false, 7, 8, -255, 1, 0, 1, 2, 0, 2, 3, 0, 3, 4, 3, 4, 5, 6, 12, 7, 32, -256, 6, 32, 76)
    private val TABLE_B6 = table(
        false, 5, 10, -2048, 4, 9, -1024, 4, 8, -512, 4, 7, -256, 5, 6, -128, 5, 5, -64, 4, 5, -32,
        2, 7, 0, 3, 7, 128, 3, 8, 256, 4, 9, 512, 4, 10, 1024, 6, 32, -2049, 6, 32, 2048,
    )
    private val TABLE_B7 = table(
        false, 4, 9, -1024, 3, 8, -512, 4, 7, -256, 5, 6, -128, 5, 5, -64, 4, 5, -32, 4, 5, 0,
        5, 5, 32, 5, 6, 64, 4, 7, 128, 3, 8, 256, 3, 9, 512, 3, 10, 1024, 5, 32, -1025, 5, 32, 2048,
    )
    private val TABLE_B8 = table(
        true, 8, 3, -15, 9, 1, -7, 8, 1, -5, 9, 0, -3, 7, 0, -2, 4, 0, -1, 2, 1, 0, 5, 0, 2, 6, 0, 3,
        3, 4, 4, 6, 1, 20, 4, 4, 22, 4, 5, 38, 5, 6, 70, 5, 7, 134, 6, 7, 262, 7, 8, 390, 6, 10, 646,
        9, 32, -16, 9, 32, 1670, 2, 0, 0,
    )
    private val TABLE_B9 = table(
        true, 8, 4, -31, 9, 2, -15, 8, 2, -11, 9, 1, -7, 7, 1, -5, 4, 1, -3, 3, 1, -1, 3, 1, 1,
        5, 1, 3, 6, 1, 5, 3, 5, 7, 6, 2, 39, 4, 5, 43, 4, 6, 75, 5, 7, 139, 5, 8, 267, 6, 8, 523,
        7, 9, 779, 6, 11, 1291, 9, 32, -32, 9, 32, 3339, 2, 0, 0,
    )
    private val TABLE_B10 = table(
        true, 7, 4, -21, 8, 0, -5, 7, 0, -4, 5, 0, -3, 2, 2, -2, 5, 0, 2, 6, 0, 3, 7, 0, 4, 8, 0, 5,
        2, 6, 6, 5, 5, 70, 6, 5, 102, 6, 6, 134, 6, 7, 198, 6, 8, 326, 6, 9, 582, 6, 10, 1094,
        7, 11, 2118, 8, 32, -22, 8, 32, 4166, 2, 0, 0,
    )
    private val TABLE_B11 = table(
        false, 1, 0, 1, 2, 1, 2, 4, 0, 4, 4, 1, 5, 5, 1, 7, 5, 2, 9, 6, 2, 13, 7, 2, 17, 7, 3, 21,
        7, 4, 29, 7, 5, 45, 7, 6, 77, 0, 32, -1, 7, 32, 141,
    )
    private val TABLE_B12 = table(
        false, 1, 0, 1, 2, 0, 2, 3, 1, 3, 5, 0, 5, 5, 1, 6, 6, 1, 8, 7, 0, 10, 7, 1, 11, 7, 2, 13,
        7, 3, 17, 7, 4, 25, 8, 5, 41, 8, 32, 73, 0, 32, -1, 0, 32, 0,
    )
    private val TABLE_B13 = table(
        false, 1, 0, 1, 3, 0, 2, 4, 0, 3, 5, 0, 4, 4, 1, 5, 3, 3, 7, 6, 1, 15, 6, 2, 17, 6, 3, 21,
        6, 4, 29, 6, 5, 45, 7, 6, 77, 0, 32, -1, 7, 32, 141,
    )
    private val TABLE_B14 = table(false, 3, 0, -2, 3, 0, -1, 1, 0, 0, 3, 0, 1, 3, 0, 2, 0, 32, -1, 0, 32, 3)
    private val TABLE_B15 = table(
        false, 7, 4, -24, 6, 2, -8, 5, 1, -4, 4, 0, -2, 3, 0, -1, 1, 0, 0, 3, 0, 1, 4, 0, 2,
        5, 1, 3, 6, 2, 5, 7, 4, 9, 7, 32, -25, 7, 32, 25,
    )

    // ---- bitmap -------------------------------------------------------------

    private class Bitmap(val w: Int, val h: Int) {
        // Every size in a segment is a header field. One byte a pixel, so 2^28 pixels is 256 MiB.
        init {
            if (w < 0 || h < 0 || w.toLong() * h > Budget.MAX_PIXELS) throw ImageDecodeException("JBIG2: a ${w}x$h bitmap passes the pixel ceiling")
        }
        val bits = ByteArray(w * h) // 0/1 per pixel
        fun get(x: Int, y: Int): Int = if (x < 0 || x >= w || y < 0 || y >= h) 0 else bits[y * w + x].toInt()
        fun set(x: Int, y: Int, v: Int) { if (x in 0 until w && y in 0 until h) bits[y * w + x] = v.toByte() }

        /** Full-height vertical slice starting at column [x0], [w2] wide. */
        fun slice(x0: Int, w2: Int): Bitmap {
            val out = Bitmap(w2, h)
            for (y in 0 until h) bits.copyInto(out.bits, y * w2, y * w + x0, y * w + x0 + w2)
            return out
        }
    }

    private class Point(val x: Int, val y: Int)

    /** The pixels of each context bit but the adaptive ones, from bit 0 up, as x and y; 0, 0 marks an adaptive pixel. */
    private val GENERIC_PIXELS = arrayOf(
        intArrayOf(-1, 0, -2, 0, -3, 0, -4, 0, 0, 0, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, 0, 0, 0, 0, 1, -2, 0, -2, -1, -2, 0, 0),
        intArrayOf(-1, 0, -2, 0, -3, 0, 0, 0, 2, -1, 1, -1, 0, -1, -1, -1, -2, -1, 2, -2, 1, -2, 0, -2, -1, -2),
        intArrayOf(-1, 0, -2, 0, 0, 0, 1, -1, 0, -1, -1, -1, -2, -1, 1, -2, 0, -2, -1, -2),
        intArrayOf(-1, 0, -2, 0, -3, 0, -4, 0, 0, 0, 1, -1, 0, -1, -1, -1, -2, -1, -3, -1),
    )

    /** The bits of A1 on in [GENERIC_PIXELS], by template. */
    private val GENERIC_AT_BITS = arrayOf(intArrayOf(4, 10, 11, 15), intArrayOf(3), intArrayOf(2), intArrayOf(4))

    /**
     * The context of one pixel after another of [out], where bit k is the pixel ([px], [py]) away from
     * the current one, in [out] or, from bit [refFrom] on, in [ref]. Most of those pixels were in the
     * context of the pixel before, one bit lower, so a context is the last one shifted by a bit, with
     * the few pixels that are new to it read from the bitmaps (6.2.5.7). Which ones are new follows from
     * the places alone, so adaptive pixels cost a read only where they leave their neighbours.
     *
     * A place that is not decoded yet reads 0, which only a damaged adaptive pixel can name.
     */
    private class SlidingContext(
        private val out: Bitmap, private val px: LongArray, private val py: LongArray, private val refFrom: Int = px.size, private val ref: Bitmap = out,
    ) {
        /** The bits that the shift moves into their place. */
        val slides: Int

        /** The bits read for every pixel, and in the row that [startRow] chose: the array of each, the place for column 0, and the columns that have one. */
        val fresh: IntArray
        val source: Array<ByteArray>
        val base: IntArray
        val from: IntArray
        val until: IntArray

        init {
            var mask = 0
            val read = ArrayList<Int>()
            // Bit 0 is the pixel just decoded.
            for (k in 1 until px.size) {
                val later = k < refFrom && (py[k] > 0 || py[k] == 0L && px[k] >= 0)
                val slid = k != refFrom && py[k - 1] == py[k] && px[k - 1] == px[k] + 1 &&
                    // The pixel before this one was not decoded when the last context was made.
                    !(k < refFrom && py[k] == 0L && px[k] == -1L)
                if (slid) mask = mask or (1 shl k) else if (!later) read += k
            }
            slides = mask
            fresh = read.toIntArray()
            source = Array(fresh.size) { if (fresh[it] < refFrom) out.bits else ref.bits }
            base = IntArray(fresh.size)
            from = IntArray(fresh.size)
            until = IntArray(fresh.size)
        }

        /** Prepares row [y] and gives the context that column 0 shifts from. */
        fun startRow(y: Int): Int {
            for (i in fresh.indices) {
                val k = fresh[i]
                val b = if (k < refFrom) out else ref
                val row = y + py[k]
                from[i] = maxOf(0L, minOf(-px[k], out.w.toLong())).toInt()
                until[i] = if (row !in 0L until b.h) 0 else maxOf(0L, minOf(b.w - px[k], out.w.toLong())).toInt()
                if (from[i] < until[i]) base[i] = (row * b.w + px[k]).toInt()
            }
            var c = 0
            for (k in 1 until px.size - 1) {
                val b = if (k < refFrom) out else ref
                val x = px[k] - 1
                val row = y + py[k]
                if (x in 0L until b.w && row in 0L until b.h && !(k < refFrom && row >= y)) c = c or (b.bits[(row * b.w + x).toInt()].toInt() shl k)
            }
            return c
        }

        /** The context of column [x], from the one of the column before it, whose pixel is [last]. */
        fun next(context: Int, last: Int, x: Int): Int {
            var c = ((context shl 1) and slides) or last
            for (i in fresh.indices) if (x >= from[i] && x < until[i]) c = c or (source[i][base[i] + x].toInt() shl fresh[i])
            return c
        }
    }

    /**
     * Generic region decoding (6.2.5.7), arithmetic, templates 0-3 with TPGDON and SKIP. Template 0
     * with 12 adaptive pixels in [at] is the extended template of Amendment 2. The rows that start after the
     * data has run out are not in it, and get the pixel [missing].
     */
    private fun decodeGeneric(
        mq: MqDecoder, cx: IntArray, w: Int, h: Int, template: Int, at: Array<Point>, tpgdon: Boolean,
        skip: Bitmap? = null, cancel: (() -> Unit)? = null, missing: Int = 0,
    ): Bitmap {
        val bmp = Bitmap(w, h)
        val pixels = GENERIC_PIXELS[template]
        val px = LongArray(pixels.size / 2) { pixels[2 * it].toLong() }
        val py = LongArray(pixels.size / 2) { pixels[2 * it + 1].toLong() }
        val atBits = if (at.size == 12) EXTENDED_AT_BITS else GENERIC_AT_BITS[template]
        for ((i, k) in atBits.withIndex()) { px[k] = at[i].x.toLong(); py[k] = at[i].y.toLong() }
        val context = SlidingContext(bmp, px, py)
        val bits = bmp.bits
        // With every adaptive pixel at its nominal place one pixel of each row above is new, to the right.
        val plain = skip == null && context.fresh.size in 1..2 && context.fresh.all { px[it] > 0 && py[it] < 0 }
        var ltp = 0
        for (y in 0 until h) {
            if ((y and 63) == 0) cancel?.invoke()
            val row = y * w
            if (mq.exhausted) {
                if (missing != 0) bits.fill(missing.toByte(), row, bits.size)
                break
            }
            if (tpgdon) {
                ltp = ltp xor mq.bit(cx, TPGDON_CONTEXTS[template])
                if (ltp == 1) { // copy previous row
                    if (y > 0) bits.copyInto(bits, row, row - w, row)
                    continue
                }
            }
            var c = context.startRow(y)
            var v = 0
            if (plain) {
                val slides = context.slides
                val bit1 = context.fresh[0]; val base1 = context.base[0]; val until1 = context.until[0]
                val second = context.fresh.size - 1
                val bit2 = context.fresh[second]; val base2 = context.base[second]; val until2 = context.until[second]
                for (x in 0 until w) {
                    c = ((c shl 1) and slides) or v
                    if (x < until1) c = c or (bits[base1 + x].toInt() shl bit1)
                    if (x < until2) c = c or (bits[base2 + x].toInt() shl bit2)
                    v = mq.bit(cx, c)
                    bits[row + x] = v.toByte()
                }
                continue
            }
            for (x in 0 until w) {
                c = context.next(c, v, x)
                v = if (skip != null && skip.get(x, y) == 1) 0 else mq.bit(cx, c)
                bits[row + x] = v.toByte()
            }
        }
        return bmp
    }

    /** The pixels of each refinement context bit, from bit 0 up, as x and y: the bitmap's first, then from bit 4 on the reference's. */
    private val REFINEMENT_PIXELS = arrayOf(
        intArrayOf(-1, 0, 1, -1, 0, -1, -1, -1, 1, 1, 0, 1, -1, 1, 1, 0, 0, 0, -1, 0, 1, -1, 0, -1, -1, -1),
        intArrayOf(-1, 0, 1, -1, 0, -1, -1, -1, 1, 1, 0, 1, 1, 0, 0, 0, -1, 0, 0, -1),
    )

    /**
     * Generic refinement region decoding (6.3.5), templates 0/1 with TPGRON.
     * [ref] is read at (x - dx, y - dy); context layouts follow T.88 figures 12-14.
     * [missing] is as in [decodeGeneric].
     */
    private fun decodeRefinement(
        mq: MqDecoder, cx: IntArray, w: Int, h: Int, template: Int,
        ref: Bitmap, dx: Int, dy: Int, at: Array<Point>, tpgron: Boolean,
        cancel: (() -> Unit)? = null, missing: Int = 0,
    ): Bitmap {
        val bmp = Bitmap(w, h)
        val pixels = REFINEMENT_PIXELS[template]
        val px = LongArray(pixels.size / 2) { pixels[2 * it].toLong() }
        val py = LongArray(pixels.size / 2) { pixels[2 * it + 1].toLong() }
        // Template 0 has an adaptive pixel in each bitmap, both nominally at the top left.
        if (template == 0) {
            px[3] = at[0].x.toLong(); py[3] = at[0].y.toLong()
            px[12] = at[1].x.toLong(); py[12] = at[1].y.toLong()
        }
        for (k in 4 until px.size) { px[k] -= dx.toLong(); py[k] -= dy.toLong() }
        val context = SlidingContext(bmp, px, py, 4, ref)
        // Every pixel 0 but the centre one of the reference (6.3.5.6, Figures 14 and 15). jbig2dec has
        // 0x0040 for template 1, the pixel right of the centre; PDFium and pdf.js follow the figure.
        val startCtx = if (template == 0) 0x0100 else 0x0080
        var ltp = 0
        for (y in 0 until h) {
            if ((y and 63) == 0) cancel?.invoke()
            if (mq.exhausted) {
                if (missing != 0) bmp.bits.fill(missing.toByte(), y * w, bmp.bits.size)
                break
            }
            if (tpgron) ltp = ltp xor mq.bit(cx, startCtx)
            var c = context.startRow(y)
            var v = 0
            for (x in 0 until w) {
                c = context.next(c, v, x)
                val implicit = if (ltp == 1) implicitValue(ref, x - dx, y - dy) else -1
                v = if (implicit >= 0) implicit else mq.bit(cx, c)
                bmp.bits[y * w + x] = v.toByte()
            }
        }
        return bmp
    }

    /** Typical-prediction implicit value: the reference pixel if its 3x3 neighbourhood agrees, else -1. */
    private fun implicitValue(ref: Bitmap, i: Int, j: Int): Int {
        val m = ref.get(i, j)
        for (dj in -1..1) for (di in -1..1) if (ref.get(i + di, j + dj) != m) return -1
        return m
    }

    // ---- segments -----------------------------------------------------------

    /**
     * The bitmap coding contexts a symbol dictionary ended with, kept for a later one (7.4.2.2). A
     * dictionary codes its symbols either with the generic coder or, when [refAgg] is 1, with the
     * refinement coder, so one set of states is enough. Each fits a byte: 47 states and the MPS.
     */
    private class KeptContexts(val refAgg: Int, val template: Int, val states: ByteArray)

    private class Segment(
        val number: Long, val type: Int, val refs: LongArray, val pageAssoc: Long,
        val data: ByteArray, val start: Int, val end: Int,
        /** The row count that ends a segment of unknown length (7.2.7), or -1. */
        val rowCount: Int = -1,
    ) {
        /** Whether this is one of the regions that only a later refinement reads (7.3). */
        val intermediate: Boolean get() = type == 4 || type == 20 || type == 36 || type == 40
    }

    /**
     * The bitmaps of [dictionaries] one after another, as the segment that refers to them numbers them,
     * and then the ones [added]. The dictionaries are not copied, since a few bytes of references can
     * name a large one many times.
     */
    private class Known(dictionaries: List<List<Bitmap>>) : AbstractList<Bitmap>() {
        private val parts = dictionaries.filter { it.isNotEmpty() }
        private val starts = IntArray(parts.size)
        private val given: Int
        val added = ArrayList<Bitmap>()

        init {
            var total = 0
            for ((i, part) in parts.withIndex()) {
                starts[i] = total
                total += part.size
                if (total > MAX_KNOWN_SYMBOLS) throw ImageDecodeException("JBIG2: a segment with more than $MAX_KNOWN_SYMBOLS symbols")
            }
            given = total
        }

        override val size: Int get() = given + added.size

        override fun get(index: Int): Bitmap {
            if (index >= given) return added[index - given]
            var part = 0
            var end = parts.size
            while (end - part > 1) {
                val middle = (part + end) ushr 1
                if (starts[middle] <= index) part = middle else end = middle
            }
            return parts[part][index - starts[part]]
        }
    }

    /** [cancel] runs before each segment, and every 64 rows of a generic region (#123). */
    private class Ctx(private val cancel: (() -> Unit)? = null) {
        private val symbolsBySegment = HashMap<Long, List<Bitmap>>()
        private val contextsBySegment = HashMap<Long, KeptContexts>()
        private var keptContextBytes = 0L
        private val patternsBySegment = HashMap<Long, List<Bitmap>>()
        private val tablesBySegment = HashMap<Long, HuffTable>()

        /** The pixels and the entries of all the dictionaries so far, and the pixels of the pattern dictionaries among them. */
        private var dictionaryPixels = 0L
        private var dictionaryEntries = 0L
        private var patternPixels = 0L

        /** The regions that wait for a refinement and are not on the page (8.2), by segment. */
        private val regionsBySegment = HashMap<Long, Bitmap>()
        private var regionPixels = 0L
        /** The page, or null until a segment draws on it or reads it. [hasPage] then says whether one is declared, with its size below. */
        private var page: Bitmap? = null
        private var hasPage = false
        private var pageWidth = 0
        private var pageHeight = 0
        private var pageDefault = 0

        /** The caller's page: only these pixels are read out, so nothing past them is kept or decoded. */
        private var outWidth = 0
        private var outHeight = 0

        /** The pixels the regions have decoded and drawn, their ceiling, and where the next cancellation check is due. */
        private var work = 0L
        private var workLimit = 0L
        private var nextCheck = WORK_PER_CHECK

        /** Counts [pixels] that a region is about to decode or draw. */
        private fun spend(pixels: Long) {
            work += pixels
            if (work > workLimit) throw ImageDecodeException("JBIG2: the regions draw more than $workLimit pixels for a ${outWidth}x$outHeight page")
            if (work >= nextCheck) {
                cancel?.invoke()
                nextCheck = work + WORK_PER_CHECK
            }
        }

        fun decodeEmbedded(data: ByteArray, globals: ByteArray?, width: Int, height: Int): ByteArray? {
            outWidth = width
            outHeight = height
            workLimit = PAGE_SLACK + PAGE_COVER * width * height + Budget.EXPANSION * (data.size + (globals?.size ?: 0).toLong())
            globals?.let { for (s in parseSegments(it)) processSegment(s) }
            for (s in parseSegments(data)) processSegment(s)
            val pg = page ?: if (hasPage) ensurePage(0, 0) else return null
            // Pack the 1bpp page (JBIG2 1 = black) into a MSB-first bilevel buffer
            // matching a DeviceGray /Decode-less image: bit set => black (0), clear => white.
            val rowBytes = (width + 7) / 8
            val out = ByteArray(rowBytes * height)
            for (y in 0 until height) {
                // The page may be smaller than the caller's, which is white there.
                val drawn = if (y < pg.h) minOf(width, pg.w) else 0
                val row = y * pg.w
                var at = y * rowBytes
                var acc = 0
                for (x in 0 until width) {
                    // JBIG2 pixel 1 = foreground (black). PDF 1bpp DeviceGray: 0=black, so invert.
                    acc = (acc shl 1) or (if (x < drawn) pg.bits[row + x].toInt() xor 1 else 1)
                    if (x and 7 == 7) { out[at++] = acc.toByte(); acc = 0 }
                }
                if (width and 7 != 0) out[at] = (acc shl (8 - (width and 7))).toByte()
            }
            return out
        }

        private fun processSegment(s: Segment) {
            cancel?.invoke()
            when (s.type) {
                0 -> symbolsBySegment[s.number] = decodeSymbolDict(s)
                4, 6, 7 -> decodeTextRegionSeg(s)
                16 -> patternsBySegment[s.number] = decodePatternDict(s)
                20, 22, 23 -> decodeHalftoneRegionSeg(s)
                36, 38, 39 -> decodeGenericRegionSeg(s)
                40, 42, 43 -> decodeRefinementRegionSeg(s)
                48 -> readPageInfo(s)
                53 -> tablesBySegment[s.number] = parseCustomTable(s)
                else -> {} // end-of-page/stripe/file, extensions: ignored
            }
        }

        private fun readPageInfo(s: Segment) {
            val r = R(s.data, s.start)
            val w = r.u32().toInt(); val h0 = r.u32().toInt()
            r.u32(); r.u32() // x/y resolution
            val flags = r.u8()
            pageDefault = (flags shr 2) and 1
            // A height of -1 is unknown until the last stripe ends. The caller names the height, so the
            // page has every row of it from the start, and rows that no region reaches get the default pixel.
            val h = if (h0 < 0) outHeight else maxOf(1, h0)
            hasPage = true
            pageWidth = minOf(w, outWidth)
            pageHeight = minOf(h, outHeight)
            page = null
        }

        /**
         * The page, grown to cover [w] by [h] as far as the caller's page reaches: a page that grew
         * past it would only hold pixels nobody reads, and a damaged region size could make it
         * hundreds of megabytes (#102).
         */
        private fun ensurePage(w: Int, h: Int): Bitmap {
            val needW = minOf(w, outWidth)
            val needH = minOf(h, outHeight)
            var pg = page
            if (pg == null && hasPage) {
                pg = Bitmap(pageWidth, pageHeight)
                if (pageDefault == 1) pg.bits.fill(1)
                page = pg
            }
            if (pg == null || pg.h < needH) {
                val np = Bitmap(maxOf(needW, pg?.w ?: needW), maxOf(needH, pg?.h ?: needH))
                if (pageDefault == 1) np.bits.fill(1)
                pg?.let { old -> for (y in 0 until old.h) old.bits.copyInto(np.bits, y * np.w, y * old.w, (y + 1) * old.w) }
                page = np; pg = np
            }
            return pg
        }

        /** Region segment info (7.4.1): width,height,x,y,combOp. */
        private class RegionInfo(val w: Int, val h: Int, val x: Int, val y: Int, val combOp: Int)

        /**
         * The rows of [ri] that reach the caller's page. A region is decoded row by row, so the rows
         * below the page can be left undecoded without changing one that is shown, and a damaged
         * height costs no more than the page (#102). A negative height stays, for the refusal. Every
         * region handler asks before it allocates, so the width check below covers them all. An
         * intermediate region keeps every row, since the refinement of a row reads the one below it.
         */
        private fun rowsShown(ri: RegionInfo, s: Segment): Int {
            // Every pixel of a row moves the arithmetic decoder, so a region decodes every column of
            // each row it shows, however far past the page they reach. A damaged width could then cost
            // a quarter of a billion pixels for a page a few thousand wide. No encoder writes a region
            // several times wider than its page, so such a region is refused.
            if (ri.w.toLong() > 4L * outWidth + 1024) {
                throw ImageDecodeException("JBIG2: a region ${ri.w} pixels wide on a page $outWidth wide")
            }
            if (s.intermediate) {
                if (ri.h.toLong() > 4L * outHeight + 1024) {
                    throw ImageDecodeException("JBIG2: an intermediate region ${ri.h} pixels tall on a page $outHeight tall")
                }
                return ri.h
            }
            return if (ri.h < 0) ri.h else minOf(ri.h.toLong(), maxOf(0L, outHeight.toLong() - ri.y)).toInt()
        }

        /** [rowsShown] for a region that decodes its pixels, which counts them. */
        private fun rowsDecoded(ri: RegionInfo, s: Segment): Int =
            rowsShown(ri, s).also { spend(maxOf(0, ri.w).toLong() * maxOf(0, it)) }

        /** The pixel that leaves the page as it is under [ri], for the rows that the data of a region does not reach. */
        private fun neutral(ri: RegionInfo): Int = when (ri.combOp) { 0, 2 -> 0; 1, 3 -> 1; else -> pageDefault }

        private fun readRegionInfo(r: R) = RegionInfo(r.u32().toInt(), r.u32().toInt(), r.u32().toInt(), r.u32().toInt(), r.u8() and 7)

        /** Puts the bitmap of region segment [s] on the page, or keeps it for a later refinement (8.2). */
        private fun finishRegion(s: Segment, region: Bitmap, ri: RegionInfo) {
            if (!s.intermediate) return blit(region, ri)
            regionPixels += region.bits.size
            if (regionPixels > Budget.MAX_PIXELS) throw ImageDecodeException("JBIG2: the intermediate regions pass ${Budget.MAX_PIXELS} pixels")
            regionsBySegment[s.number] = region
        }

        private fun blit(region: Bitmap, ri: RegionInfo) {
            // Most files are one region over a white page, which then is the page, without a second copy of it.
            val replaces = ri.combOp != 1 && ri.combOp != 3 && pageDefault == 0
            if (page == null && hasPage && replaces && ri.x == 0 && ri.y == 0 && region.w == pageWidth && region.h == pageHeight) {
                page = region
                return
            }
            drawInto(ensurePage(ri.x + ri.w, ri.y + ri.h), region, ri.x, ri.y, ri.combOp)
        }

        /** Draw [src] into [dst] at (x0,y0) with a T.88 composition operator. */
        private fun drawInto(dst: Bitmap, src: Bitmap, x0: Int, y0: Int, op: Int) {
            // Only the rows and columns that land inside dst, so a pattern far larger than
            // the region costs the overlap, not its own area (#128).
            val yFrom = maxOf(0, -y0); val yTo = minOf(src.h, dst.h - y0)
            val xFrom = maxOf(0, -x0); val xTo = minOf(src.w, dst.w - x0)
            spend(PLACE_WORK + maxOf(0, yTo - yFrom).toLong() * maxOf(0, xTo - xFrom))
            val from = src.bits
            val to = dst.bits
            for (yy in yFrom until yTo) {
                val fromRow = yy * src.w
                val toRow = (y0 + yy) * dst.w + x0
                for (xx in xFrom until xTo) {
                    val v = from[fromRow + xx].toInt()
                    val cur = to[toRow + xx].toInt()
                    to[toRow + xx] = when (op) { 0 -> cur or v; 1 -> cur and v; 2 -> cur xor v; 3 -> (cur xor v) xor 1; else -> v }.toByte()
                }
            }
        }

        /** Custom code tables referenced by [s], in reference order. */
        private fun customTablesFor(s: Segment): List<HuffTable> = s.refs.map { tablesBySegment[it] }.filterNotNull()

        private fun decodeGenericRegionSeg(s: Segment) {
            val r = R(s.data, s.start)
            val declared = readRegionInfo(r)
            // 7.4.6.4: a region of unknown length gives its true height in the row count at its end.
            val ri = if (s.rowCount < 0) declared else RegionInfo(declared.w, s.rowCount, declared.x, declared.y, declared.combOp)
            val flags = r.u8()
            val mmr = flags and 1
            val template = (flags shr 1) and 3
            val tpgdon = (flags shr 3) and 1
            // Amendment 2 defines bit 4, for template 0 alone, and leaves bits 5 to 7 at 0.
            val extended = (flags shr 4) and 1 == 1
            if (flags and 0xE0 != 0 || extended && (mmr == 1 || template != 0)) {
                throw UnsupportedImageException("JBIG2: generic region flags 0x${flags.toString(16)} are not defined")
            }
            if (mmr == 1) {
                // MMR (T.88 6.2.6) IS T.6 Group 4: reuse the shared CCITT
                // decoder (T-45). blackIs1 matches JBIG2's 1=black convention.
                val bmp = decodeMmr(s.data, r.pos, s.end, ri.w, rowsDecoded(ri, s))
                finishRegion(s, bmp, ri)
                return
            }
            val at = if (extended) Array(12) { Point(r.s8(), r.s8()) } else readAt(r, template)
            val mq = MqDecoder(s.data, r.pos, s.end)
            val bmp = decodeGeneric(mq, newCx(), ri.w, rowsDecoded(ri, s), template, at, tpgdon == 1, cancel = cancel, missing = neutral(ri))
            finishRegion(s, bmp, ri)
        }

        /** Decode an MMR-coded region body into a bitmap via the G4 core. */
        private fun decodeMmr(data: ByteArray, start: Int, end: Int, w: Int, h: Int): Bitmap {
            if (start >= end) throw ImageDecodeException("JBIG2: an MMR bitmap without data")
            // A region below the page has no rows to decode.
            if (w <= 0 || h <= 0) return Bitmap(w, h)
            return decodeMmrRows(BitReader(data.copyOfRange(start, end)), w, h)
        }

        /** The next [w] by [h] bitmap of [reader]. */
        private fun decodeMmrRows(reader: BitReader, w: Int, h: Int): Bitmap {
            val packed = decodeGroup4(
                reader,
                CcittOptions(
                    columns = w, rows = h, endOfBlock = false,
                    blackIs1 = true, encodedByteAlign = false, endOfLine = false,
                ),
                strict = true,
            )
            val bpr = (w + 7) / 8
            val bmp = Bitmap(w, h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val bit = (packed[y * bpr + (x shr 3)].toInt() shr (7 - (x and 7))) and 1
                    if (bit == 1) bmp.set(x, y, 1)
                }
            }
            return bmp
        }

        private fun readAt(r: R, template: Int): Array<Point> {
            val n = if (template == 0) 4 else 1
            return Array(n) { Point(r.s8(), r.s8()) }
        }

        // ---- refinement region segment (7.4.7) --------------------------------

        private fun decodeRefinementRegionSeg(s: Segment) {
            val r = R(s.data, s.start)
            val ri = readRegionInfo(r)
            val flags = r.u8()
            val template = flags and 1
            val tpgron = (flags shr 1) and 1
            val at = if (template == 0) Array(2) { Point(r.s8(), r.s8()) } else emptyArray()
            val rows = rowsDecoded(ri, s)
            // The reference is the region this one refers to, or the page under it (7.4.7.4).
            val ref = if (s.refs.isEmpty()) {
                val pg = ensurePage(ri.x + ri.w, ri.y + ri.h)
                Bitmap(ri.w, rows).also { for (y in 0 until rows) for (x in 0 until ri.w) it.set(x, y, pg.get(ri.x + x, ri.y + y)) }
            } else {
                s.refs.firstOrNull { it in regionsBySegment }?.let { regionsBySegment[it] }
                    ?: throw ImageDecodeException("JBIG2: refinement region ${s.number} refers to no region")
            }
            val mq = MqDecoder(s.data, r.pos, s.end)
            val bmp = decodeRefinement(mq, newCx(), ri.w, rows, template, ref, 0, 0, at, tpgron == 1, cancel, neutral(ri))
            finishRegion(s, bmp, ri)
        }

        // ---- pattern dictionary (6.7) + halftone region (6.6) ------------------

        private fun decodePatternDict(s: Segment): List<Bitmap> {
            val r = R(s.data, s.start)
            val flags = r.u8()
            val mmr = flags and 1
            val template = (flags shr 1) and 3
            val hdpw = r.u8(); val hdph = r.u8()
            val grayMax = r.u32().toInt()
            if (hdpw <= 0 || hdph <= 0 || grayMax !in 0..0xFFFF) {
                throw ImageDecodeException("JBIG2: a dictionary of ${grayMax + 1L} patterns of ${hdpw}x$hdph")
            }
            val w = (grayMax + 1) * hdpw
            patternPixels += w.toLong() * hdph
            if (patternPixels > MAX_PATTERN_PIXELS) throw ImageDecodeException("JBIG2: the pattern dictionaries pass $MAX_PATTERN_PIXELS pixels")
            holdPixels(w, hdph)
            holdEntries(grayMax + 1)
            val coll = if (mmr == 1) {
                decodeMmr(s.data, r.pos, s.end, w, hdph)
            } else {
                val at = arrayOf(Point(-hdpw, 0), Point(-3, -1), Point(2, -2), Point(-2, -2))
                decodeGeneric(MqDecoder(s.data, r.pos, s.end), newCx(), w, hdph, template, at, false)
            }
            return List(grayMax + 1) { coll.slice(it * hdpw, hdpw) }
        }

        private fun decodeHalftoneRegionSeg(s: Segment) {
            val r = R(s.data, s.start)
            val ri = readRegionInfo(r)
            val flags = r.u8()
            val mmr = flags and 1
            val template = (flags shr 1) and 3
            val enableSkip = (flags shr 3) and 1
            val hCombOp = (flags shr 4) and 7
            val defPixel = (flags shr 7) and 1
            val hgw = r.u32().toInt(); val hgh = r.u32().toInt()
            val hgx = r.u32().toInt(); val hgy = r.u32().toInt()
            val hrx = r.u16(); val hry = r.u16()
            // First, so that the width below is a sane one.
            val rows = rowsDecoded(ri, s)
            val pats = Known(s.refs.toList().mapNotNull { patternsBySegment[it] })
            if (pats.isEmpty()) throw ImageDecodeException("JBIG2: halftone region ${s.number} has no patterns")
            if (hgw <= 0 || hgh <= 0 || hgw.toLong() * hgh > 1 shl 26) throw ImageDecodeException("JBIG2: a halftone grid of ${hgw}x$hgh")
            val hpw = pats[0].w; val hph = pats[0].h
            // A halftone tiles its region about once (C.5, 6.6.5.2). A grid whose cells cover
            // it many times over is damaged, and its gray planes and draw loop would run for
            // a time set by the grid, not by the input (#128).
            // The region is weighed at most a few pages tall, as rowsShown weighs its width.
            val regionArea = ri.w.toLong() * minOf(maxOf(0, ri.h).toLong(), 4L * outHeight + 1024)
            val cellWork = hgw.toLong() * hgh * maxOf(1L, hpw.toLong() * hph)
            if (cellWork > HALFTONE_COVER * regionArea + HALFTONE_SLACK) {
                throw ImageDecodeException("JBIG2: a ${hgw}x$hgh halftone grid of ${hpw}x$hph patterns for a ${ri.w}x${ri.h} region")
            }

            var hbpp = 1
            while (pats.size > (1 shl hbpp)) hbpp++
            spend(hbpp.toLong() * hgw * hgh)

            val skip = if (enableSkip == 1) Bitmap(hgw, hgh).also { sk ->
                for (mg in 0 until hgh) for (ng in 0 until hgw) {
                    val x = (hgx + mg * hry + ng * hrx) shr 8
                    val y = (hgy + mg * hrx - ng * hry) shr 8
                    if (x + hpw <= 0 || x >= ri.w || y + hph <= 0 || y >= ri.h) sk.set(ng, mg, 1)
                }
            } else null

            // Grayscale image (C.5): bitplanes MSB first, Gray-coded against the previous plane.
            val planes = arrayOfNulls<Bitmap>(hbpp)
            if (mmr == 1) {
                val body = s.data.copyOfRange(r.pos, s.end)
                val reader = BitReader(body)
                val totalBits = body.size * 8
                for (j in hbpp - 1 downTo 0) {
                    planes[j] = decodeMmrPlane(reader, hgw, hgh, totalBits)
                }
            } else {
                val at = arrayOf(Point(if (template <= 1) 3 else 2, -1), Point(-3, -1), Point(2, -2), Point(-2, -2))
                val mq = MqDecoder(s.data, r.pos, s.end)
                val cx = newCx()
                for (j in hbpp - 1 downTo 0) {
                    planes[j] = decodeGeneric(mq, cx, hgw, hgh, template, at, false, skip, cancel)
                }
            }
            for (j in hbpp - 2 downTo 0) {
                val p = planes[j]!!; val prev = planes[j + 1]!!
                for (i in p.bits.indices) p.bits[i] = (p.bits[i].toInt() xor prev.bits[i].toInt()).toByte()
            }

            val region = Bitmap(ri.w, rows).also { if (defPixel == 1) it.bits.fill(1) }
            for (mg in 0 until hgh) for (ng in 0 until hgw) {
                var g = 0
                for (j in hbpp - 1 downTo 0) g = (g shl 1) or planes[j]!!.get(ng, mg)
                val x = (hgx + mg * hry + ng * hrx) shr 8
                val y = (hgy + mg * hrx - ng * hry) shr 8
                drawInto(region, pats[minOf(g, pats.size - 1)], x, y, hCombOp)
            }
            finishRegion(s, region, ri)
        }

        /** One MMR bitplane from a shared stream; consumes a trailing EOFB and byte-aligns. */
        private fun decodeMmrPlane(reader: BitReader, w: Int, h: Int, totalBits: Int): Bitmap {
            val plane = decodeMmrRows(reader, w, h)
            if (totalBits - reader.bitsConsumed >= 24 && reader.peekBits(24) == 0x001001) reader.skipBits(24)
            reader.alignToByte()
            return plane
        }

        // ---- custom code table segment (7.4.13 / B.2) ---------------------------

        private fun parseCustomTable(s: Segment): HuffTable {
            val hr = HuffReader(s.data, s.start, s.end)
            val flags = hr.bits(8)
            val oob = flags and 1
            val htps = ((flags shr 1) and 7) + 1
            val htrs = ((flags shr 4) and 7) + 1
            var low = 0
            repeat(4) { low = (low shl 8) or hr.bits(8) }
            var high = 0
            repeat(4) { high = (high shl 8) or hr.bits(8) }
            val lines = ArrayList<HuffLine>()
            var cur = low.toLong()
            while (cur < high) {
                val prefLen = hr.bits(htps)
                val rangeLen = hr.bits(htrs)
                if (rangeLen > 32) throw ImageDecodeException("JBIG2: a code table line of $rangeLen range bits")
                lines.add(HuffLine(prefLen, rangeLen, cur.toInt()))
                cur += 1L shl rangeLen
            }
            lines.add(HuffLine(hr.bits(htps), 32, low - 1)) // lower range
            lines.add(HuffLine(hr.bits(htps), 32, high))    // upper range
            if (oob == 1) lines.add(HuffLine(hr.bits(htps), 0, 0))
            return HuffTable(lines, oob == 1)
        }

        // ---- symbol dictionary (6.5) ---------------------------------------

        private fun decodeSymbolDict(s: Segment): List<Bitmap> {
            val r = R(s.data, s.start)
            val flags = r.u16()
            val huff = flags and 1
            val refAgg = (flags shr 1) and 1
            val template = (flags shr 10) and 3
            val rTemplate = (flags shr 12) and 1
            val at = if (huff == 0) readAt(r, template) else emptyArray()
            val refAt = if (refAgg == 1 && rTemplate == 0) Array(2) { Point(r.s8(), r.s8()) } else emptyArray()
            val numExSyms = r.u32().toInt()
            val numNewSyms = r.u32().toInt()
            if (numNewSyms !in 0..100000 || numExSyms !in 0..100000) {
                throw ImageDecodeException("JBIG2: a dictionary of ${numNewSyms.toUInt()} new and ${numExSyms.toUInt()} exported symbols")
            }

            holdEntries(numNewSyms)
            holdEntries(numExSyms)

            // Every symbol of the dictionaries this one refers to, and each new one once it is decoded.
            val known = Known(s.refs.toList().mapNotNull { symbolsBySegment[it] })

            if (huff == 1) {
                return decodeSymbolDictHuffman(s, r, flags, known, numExSyms, numNewSyms, refAt)
            }

            val mq = MqDecoder(s.data, r.pos, s.end)
            val iadh = newIntCx(); val iadw = newIntCx(); val iaex = newIntCx(); val iaai = newIntCx()
            val iardx = newIntCx(); val iardy = newIntCx()
            // The text region contexts an aggregate symbol codes with, shared by the whole dictionary
            // (Table 17), the refinement ones with the single-instance refinements above.
            val iadt = newIntCx(); val iafs = newIntCx(); val iads = newIntCx(); val iait = newIntCx()
            val iari = newIntCx(); val iardw = newIntCx(); val iardh = newIntCx()
            val codingTemplate = if (refAgg == 1) rTemplate else template
            val genCx: IntArray
            val refCx: IntArray
            if (refAgg == 1) {
                genCx = IntArray(0)
                refCx = startingContexts(s, flags, 1, codingTemplate)
            } else {
                genCx = startingContexts(s, flags, 0, codingTemplate)
                refCx = IntArray(0)
            }
            val totalSyms = known.size + numNewSyms
            val symCodeLen = ceilLog2(totalSyms)
            val iaid = IdContexts(symCodeLen)

            val newSyms = known.added
            var hcHeight = 0
            // The count is a header field, so a damaged one asks for symbols the data never coded.
            // Once the coder runs out, the classes it reads are noise, and a class that holds no
            // symbol makes no progress, so the walk stops there.
            while (newSyms.size < numNewSyms && !mq.exhausted) {
                val dh = decodeInt(mq, iadh) ?: break
                hcHeight += dh
                if (hcHeight !in 0..MAX_SYMBOL_SIDE) throw ImageDecodeException("JBIG2: a symbol height class of $hcHeight")
                var symWidth = 0
                while (!mq.exhausted) {
                    val dw = decodeInt(mq, iadw) ?: break // OOB ends the height class
                    symWidth += dw
                    if (symWidth !in 0..MAX_SYMBOL_SIDE) throw ImageDecodeException("JBIG2: a symbol width of $symWidth")
                    if (newSyms.size >= numNewSyms) throw ImageDecodeException("JBIG2: more symbols than the $numNewSyms declared")
                    holdPixels(symWidth, hcHeight)
                    if (refAgg == 0) {
                        newSyms.add(decodeGeneric(mq, genCx, symWidth, hcHeight, template, at, false))
                    } else {
                        val nInst = decodeInt(mq, iaai) ?: 1
                        if (nInst == 1) {
                            // 6.5.8.2.2: refine one existing symbol into the new one.
                            val id = iaid.decode(mq)
                            val rdx = decodeInt(mq, iardx) ?: 0
                            val rdy = decodeInt(mq, iardy) ?: 0
                            val refSym = known.getOrNull(id)
                                ?: throw ImageDecodeException("JBIG2: a refinement of symbol $id, which is not known yet")
                            newSyms.add(
                                decodeRefinement(
                                    mq, refCx, maxOf(1, symWidth), maxOf(1, hcHeight), rTemplate,
                                    refSym, rdx, rdy, refAt, false,
                                ),
                            )
                        } else {
                            // 6.5.8.2.1: the symbol is a text region of nInst instances of the symbols
                            // known so far, each of which may be refined.
                            val io = TextIo(
                                exhausted = { mq.exhausted },
                                dt = { decodeInt(mq, iadt) },
                                fs = { decodeInt(mq, iafs) },
                                ds = { decodeInt(mq, iads) },
                                curt = { decodeInt(mq, iait) ?: 0 },
                                symId = { iaid.decode(mq) },
                                ri = { decodeInt(mq, iari) ?: 0 },
                                refine = { sym ->
                                    val rdw = decodeInt(mq, iardw) ?: 0
                                    val rdh = decodeInt(mq, iardh) ?: 0
                                    val rdx = decodeInt(mq, iardx) ?: 0
                                    val rdy = decodeInt(mq, iardy) ?: 0
                                    refineSymbol(mq, refCx, sym, rdw, rdh, rdx, rdy, rTemplate, refAt)
                                },
                            )
                            newSyms.add(aggregate(io, nInst, maxOf(1, symWidth), maxOf(1, hcHeight), known))
                        }
                    }
                }
            }

            if (newSyms.size < numNewSyms) throw ImageDecodeException("JBIG2: ${newSyms.size} of $numNewSyms symbols")
            keepContexts(s, flags, refAgg, codingTemplate, if (refAgg == 1) refCx else genCx)
            return exportFlags(known, numExSyms) { if (mq.exhausted) null else decodeInt(mq, iaex) }
        }

        /**
         * The contexts dictionary [s] starts with (7.4.2.2): new ones, or with bit 8 of its [flags] the
         * ones that the last dictionary it refers to kept. T.88 7.4.2.1.1 wants both to code alike.
         */
        private fun startingContexts(s: Segment, flags: Int, refAgg: Int, template: Int): IntArray {
            val cx = newCx()
            if ((flags shr 8) and 1 == 0) return cx
            val kept = s.refs.lastOrNull { it in symbolsBySegment }?.let { contextsBySegment[it] }
            if (kept == null || kept.refAgg != refAgg || kept.template != template) {
                throw ImageDecodeException("JBIG2: symbol dictionary ${s.number} uses coding contexts that no dictionary kept for it")
            }
            for (i in kept.states.indices) cx[i] = kept.states[i].toInt()
            return cx
        }

        /** Keeps the contexts [cx] that dictionary [s] ended with, when bit 9 of its [flags] asks for it. */
        private fun keepContexts(s: Segment, flags: Int, refAgg: Int, template: Int, cx: IntArray) {
            if ((flags shr 9) and 1 == 0) return
            // The contexts each template has: 16, 13, 10 and 10 pixels, or 13 and 10 in refinement.
            val size = 1 shl when { refAgg == 1 -> if (template == 0) 13 else 10; template == 0 -> 16; template == 1 -> 13; else -> 10 }
            keptContextBytes += size
            if (keptContextBytes > KEPT_CONTEXTS_LIMIT) throw ImageDecodeException("JBIG2: the symbol dictionaries keep more than $KEPT_CONTEXTS_LIMIT coding contexts")
            contextsBySegment[s.number] = KeptContexts(refAgg, template, ByteArray(size) { cx[it].toByte() })
        }

        /**
         * An aggregate symbol (6.5.8.2.1): a [w] by [h] text region of [instances] instances read
         * through [io], with one strip, the reference corner at the top left, OR, and no offset, over
         * the symbols [known] so far (Table 17).
         */
        private fun aggregate(io: TextIo, instances: Int, w: Int, h: Int, known: Known): Bitmap {
            if (instances < 1) throw ImageDecodeException("JBIG2: an aggregate of $instances instances")
            val region = Bitmap(w, h)
            runTextRegion(region, io, instances, 1, known, transposed = false, refCorner = 1, combOp = 0, dsOffset = 0, finalOob = true)
            return region
        }

        /**
         * The export flags (6.5.10): alternating runs of symbols left out and symbols exported, over
         * all the symbols [known]. [nextRun] reads one run length, null for OOB.
         *
         * 6.5.10 requires every run to fit in the symbols still left and the header's count of
         * symbols to come out. A dictionary with other symbols than its own shows wrong characters, as
         * the text regions only number them, so damaged runs refuse it (#264), as in PDFium and
         * poppler. The runs also end at the count, for a run after it can add nothing, and after as
         * many as there are symbols to separate: runs of zero would otherwise go on for good.
         */
        private fun exportFlags(known: Known, numExSyms: Int, nextRun: () -> Int?): List<Bitmap> {
            val exported = ArrayList<Bitmap>(minOf(numExSyms, known.size))
            var i = 0
            var cur = false
            // Each symbol can open a run of its own, and a run of zero can sit before each of them.
            var runsLeft = 2L * known.size + 2
            while (exported.size < numExSyms) {
                val runLen = if (runsLeft-- > 0) nextRun() else null
                if (runLen == null || runLen !in 0..known.size - i || cur && runLen > numExSyms - exported.size || i == known.size) {
                    throw ImageDecodeException("JBIG2: damaged export flags: ${exported.size} of $numExSyms symbols after $i of ${known.size}")
                }
                if (cur) for (j in i until i + runLen) exported.add(known[j])
                i += runLen
                cur = !cur
            }
            return exported
        }

        /**
         * Counts a [w] by [h] bitmap that a dictionary is about to hold. Every symbol and pattern is kept at a
         * byte a pixel until the page is done, so the dictionaries together answer to the same ceiling as a
         * page: thousands of blank glyphs of the largest size cost a few bytes of coded data each and would
         * otherwise reserve gigabytes.
         */
        private fun holdPixels(w: Int, h: Int) {
            dictionaryPixels += w.toLong() * h
            if (dictionaryPixels > Budget.MAX_PIXELS) throw ImageDecodeException("JBIG2: the dictionaries pass ${Budget.MAX_PIXELS} pixels")
        }

        /** Counts [count] entries that a dictionary is about to hold, see [MAX_DICTIONARY_ENTRIES]. */
        private fun holdEntries(count: Int) {
            dictionaryEntries += count
            if (dictionaryEntries > MAX_DICTIONARY_ENTRIES) throw ImageDecodeException("JBIG2: the dictionaries hold more than $MAX_DICTIONARY_ENTRIES symbols and patterns")
        }

        /**
         * Huffman symbol dictionary (6.5, SDHUFF=1): collective bitmaps per height class or, with
         * SDREFAGG=1, each symbol refined or aggregated from the ones before it.
         */
        private fun decodeSymbolDictHuffman(
            s: Segment, r: R, flags: Int, known: Known, numExSyms: Int, numNewSyms: Int, refAt: Array<Point>,
        ): List<Bitmap> {
            val refAgg = (flags shr 1) and 1
            val rTemplate = (flags shr 12) and 1
            val customTables = customTablesFor(s)
            var ti = 0
            fun custom(): HuffTable = customTables.getOrNull(ti++) ?: throw ImageDecodeException("JBIG2: missing custom table")
            val tDH = when ((flags shr 2) and 3) { 0 -> TABLE_B4; 1 -> TABLE_B5; else -> custom() }
            val tDW = when ((flags shr 4) and 3) { 0 -> TABLE_B2; 1 -> TABLE_B3; else -> custom() }
            val tBM = if ((flags shr 6) and 1 == 0) TABLE_B1 else custom()
            val tAggInst = if ((flags shr 7) and 1 == 0) TABLE_B1 else custom()

            val hr = HuffReader(s.data, r.pos, s.end)
            val newSyms = known.added
            val refCx = if (refAgg == 1) startingContexts(s, flags, 1, rTemplate) else IntArray(0)
            // The IDs are plain numbers of this many bits, at least one in the Huffman form (6.5.8.2.3).
            val symCodeLen = maxOf(1, ceilLog2(known.size + numNewSyms))
            var hcHeight = 0
            while (newSyms.size < numNewSyms) {
                hcHeight += tDH.decode(hr) ?: throw ImageDecodeException("JBIG2: out-of-band height class delta")
                if (hcHeight !in 1..MAX_SYMBOL_SIDE) throw ImageDecodeException("JBIG2: bad height class")
                var symWidth = 0
                val widths = ArrayList<Int>()
                while (true) {
                    val dw = tDW.decode(hr) ?: break // OOB ends the height class
                    symWidth += dw
                    if (symWidth !in 1..MAX_SYMBOL_SIDE || newSyms.size + widths.size >= numNewSyms) {
                        throw ImageDecodeException("JBIG2: bad symbol width run")
                    }
                    if (refAgg == 0) {
                        widths.add(symWidth)
                        continue
                    }
                    holdPixels(symWidth, hcHeight)
                    val instances = tAggInst.decode(hr) ?: throw ImageDecodeException("JBIG2: out-of-band REFAGGNINST")
                    newSyms.add(
                        if (instances == 1) {
                            refineOneHuffman(hr, s.end, symCodeLen, symWidth, hcHeight, known, refCx, rTemplate, refAt)
                        } else {
                            // Table 17 names the tables.
                            val io = huffmanTextIo(
                                hr, s.end, 0, { hr.bits(symCodeLen) }, true, TABLE_B6, TABLE_B8, TABLE_B11,
                                TABLE_B15, TABLE_B15, TABLE_B15, TABLE_B15, TABLE_B1, refCx, rTemplate, refAt,
                            )
                            aggregate(io, instances, symWidth, hcHeight, known)
                        },
                    )
                }
                if (widths.isEmpty()) continue
                val totWidth = widths.sum()
                holdPixels(totWidth, hcHeight)
                // 6.5.9: collective bitmap; 0 size means uncompressed rows padded to bytes.
                val bmSize = tBM.decode(hr) ?: throw ImageDecodeException("JBIG2: out-of-band BMSIZE")
                hr.align()
                // Both forms are read straight from the segment, and on webassembly a read past the
                // end is a trap that no catch sees, so the bytes they claim have to be there first.
                val stride = (totWidth + 7) / 8
                val need = if (bmSize == 0) hcHeight.toLong() * stride else bmSize.toLong()
                if (bmSize < 0 || need > s.end - hr.pos) {
                    throw ImageDecodeException("JBIG2: a collective bitmap of $need bytes runs past the symbol dictionary")
                }
                val coll: Bitmap
                if (bmSize == 0) {
                    coll = Bitmap(totWidth, hcHeight)
                    for (y in 0 until hcHeight) for (x in 0 until totWidth) {
                        val b = s.data[hr.pos + y * stride + (x shr 3)].toInt()
                        if ((b shr (7 - (x and 7))) and 1 == 1) coll.set(x, y, 1)
                    }
                    hr.advance(hcHeight * stride)
                } else {
                    coll = decodeMmr(s.data, hr.pos, hr.pos + bmSize, totWidth, hcHeight)
                    hr.advance(bmSize)
                }
                var x0 = 0
                for (w2 in widths) {
                    newSyms.add(coll.slice(x0, w2))
                    x0 += w2
                }
            }

            if (refAgg == 1) keepContexts(s, flags, 1, rTemplate, refCx)
            // Export flags use Table B.1 in Huffman mode (6.5.10).
            return exportFlags(known, numExSyms) { TABLE_B1.decode(hr) }
        }

        /** The [w] by [h] symbol that refines one known symbol in a Huffman dictionary (6.5.8.2.2, Table 18). */
        private fun refineOneHuffman(
            hr: HuffReader, end: Int, symCodeLen: Int, w: Int, h: Int, known: Known,
            refCx: IntArray, template: Int, refAt: Array<Point>,
        ): Bitmap {
            val id = hr.bits(symCodeLen)
            val rdx = TABLE_B15.decode(hr) ?: 0
            val rdy = TABLE_B15.decode(hr) ?: 0
            val sym = known.getOrNull(id)
                ?: throw ImageDecodeException("JBIG2: a refinement of symbol $id, which is not known yet")
            return codedInHuffman(hr, end, TABLE_B1) { mq -> decodeRefinement(mq, refCx, w, h, template, sym, rdx, rdy, refAt, false) }
        }

        /**
         * A refined bitmap inside Huffman data (6.4.11, 6.5.8.2.2): its size from [sizes], then on a
         * byte boundary that many bytes with an arithmetic coder of their own, which [decode] reads.
         */
        private fun codedInHuffman(hr: HuffReader, end: Int, sizes: HuffTable, decode: (MqDecoder) -> Bitmap): Bitmap {
            val size = sizes.decode(hr) ?: 0
            hr.align()
            if (size < 0 || size > end - hr.pos) throw ImageDecodeException("JBIG2: a refined bitmap of ${size.toUInt()} bytes runs past its segment")
            val out = decode(MqDecoder(hr.d, hr.pos, if (size > 0) hr.pos + size else end))
            hr.advance(size)
            return out
        }

        // ---- text region (6.4) --------------------------------------------

        /** Per-field readers so the arithmetic and Huffman variants share one 6.4.5 loop. */
        private class TextIo(
            /** True once the coder has run out of data; the Huffman reader throws instead. */
            val exhausted: () -> Boolean,
            val dt: () -> Int?,
            val fs: () -> Int?,
            val ds: () -> Int?,
            val curt: () -> Int,
            val symId: () -> Int,
            val ri: () -> Int,
            val refine: (Bitmap) -> Bitmap,
        )

        /** The Huffman form of [TextIo], over [hr] until [end], with the tables of 7.4.3.1.6 or Table 17. */
        private fun huffmanTextIo(
            hr: HuffReader, end: Int, logStrips: Int, symId: () -> Int, refine: Boolean, tFS: HuffTable, tDS: HuffTable, tDT: HuffTable,
            tRDW: HuffTable, tRDH: HuffTable, tRDX: HuffTable, tRDY: HuffTable, tRSIZE: HuffTable,
            refCx: IntArray, rTemplate: Int, refAt: Array<Point>,
        ) = TextIo(
            exhausted = { false },
            dt = { tDT.decode(hr) },
            fs = { tFS.decode(hr) },
            ds = { tDS.decode(hr) },
            curt = { hr.bits(logStrips) },
            symId = symId,
            ri = { if (refine) hr.bits(1) else 0 },
            refine = { sym ->
                val rdw = tRDW.decode(hr) ?: 0
                val rdh = tRDH.decode(hr) ?: 0
                val rdx = tRDX.decode(hr) ?: 0
                val rdy = tRDY.decode(hr) ?: 0
                codedInHuffman(hr, end, tRSIZE) { mq -> refineSymbol(mq, refCx, sym, rdw, rdh, rdx, rdy, rTemplate, refAt) }
            },
        )

        private fun decodeTextRegionSeg(s: Segment) {
            val r = R(s.data, s.start)
            val ri = readRegionInfo(r)
            val flags = r.u16()
            val huff = flags and 1
            val refine = (flags shr 1) and 1
            val logStrips = (flags shr 2) and 3
            val refCorner = (flags shr 4) and 3
            val transposed = (flags shr 6) and 1
            val combOp = (flags shr 7) and 3
            val defPixel = (flags shr 9) and 1
            var dsOffset = (flags shr 10) and 0x1F
            if (dsOffset > 15) dsOffset -= 32 // 5-bit signed
            val rTemplate = (flags shr 15) and 1

            val customTables = customTablesFor(s)
            var ti = 0
            fun custom(): HuffTable = customTables.getOrNull(ti++) ?: throw ImageDecodeException("JBIG2: missing custom table")
            var tFS: HuffTable? = null; var tDS: HuffTable? = null; var tDT: HuffTable? = null
            var tRDW: HuffTable? = null; var tRDH: HuffTable? = null
            var tRDX: HuffTable? = null; var tRDY: HuffTable? = null; var tRSIZE: HuffTable? = null
            if (huff == 1) {
                val hf = r.u16()
                tFS = when (hf and 3) { 0 -> TABLE_B6; 1 -> TABLE_B7; else -> custom() }
                tDS = when ((hf shr 2) and 3) { 0 -> TABLE_B8; 1 -> TABLE_B9; 2 -> TABLE_B10; else -> custom() }
                tDT = when ((hf shr 4) and 3) { 0 -> TABLE_B11; 1 -> TABLE_B12; 2 -> TABLE_B13; else -> custom() }
                tRDW = when ((hf shr 6) and 3) { 0 -> TABLE_B14; 1 -> TABLE_B15; else -> custom() }
                tRDH = when ((hf shr 8) and 3) { 0 -> TABLE_B14; 1 -> TABLE_B15; else -> custom() }
                tRDX = when ((hf shr 10) and 3) { 0 -> TABLE_B14; 1 -> TABLE_B15; else -> custom() }
                tRDY = when ((hf shr 12) and 3) { 0 -> TABLE_B14; 1 -> TABLE_B15; else -> custom() }
                tRSIZE = if ((hf shr 14) and 1 == 0) TABLE_B1 else custom()
            }
            val refAt = if (refine == 1 && rTemplate == 0) Array(2) { Point(r.s8(), r.s8()) } else emptyArray()
            val numInstances = r.u32().toInt()
            if (numInstances < 0) throw ImageDecodeException("JBIG2: a text region of ${numInstances.toUInt()} characters")

            val syms = Known(s.refs.toList().mapNotNull { symbolsBySegment[it] })

            val strips = 1 shl logStrips
            val region = Bitmap(ri.w, rowsDecoded(ri, s)).also { if (defPixel == 1) it.bits.fill(1) }
            val refCx = if (refine == 1) newCx() else IntArray(0)

            val io: TextIo
            if (huff == 1) {
                val hr = HuffReader(s.data, r.pos, s.end)
                val symTable = symbolIdTable(hr, maxOf(1, syms.size))
                io = huffmanTextIo(
                    hr, s.end, logStrips, { symTable.decode(hr) ?: 0 }, refine == 1, tFS!!, tDS!!, tDT!!,
                    tRDW!!, tRDH!!, tRDX!!, tRDY!!, tRSIZE!!, refCx, rTemplate, refAt,
                )
            } else {
                // 0 for one symbol: an arithmetic ID has no minimum length, as a Huffman code has (6.5.8.2.3).
                val symCodeLen = ceilLog2(syms.size)
                val mq = MqDecoder(s.data, r.pos, s.end)
                val iadt = newIntCx(); val iafs = newIntCx(); val iads = newIntCx(); val iait = newIntCx()
                val iari = newIntCx(); val iardw = newIntCx(); val iardh = newIntCx()
                val iardx = newIntCx(); val iardy = newIntCx()
                val iaid = IdContexts(symCodeLen)
                io = TextIo(
                    exhausted = { mq.exhausted },
                    dt = { decodeInt(mq, iadt) },
                    fs = { decodeInt(mq, iafs) },
                    ds = { decodeInt(mq, iads) },
                    curt = { decodeInt(mq, iait) ?: 0 },
                    symId = { iaid.decode(mq) },
                    ri = { if (refine == 1) decodeInt(mq, iari) ?: 0 else 0 },
                    refine = { sym ->
                        val rdw = decodeInt(mq, iardw) ?: 0
                        val rdh = decodeInt(mq, iardh) ?: 0
                        val rdx = decodeInt(mq, iardx) ?: 0
                        val rdy = decodeInt(mq, iardy) ?: 0
                        refineSymbol(mq, refCx, sym, rdw, rdh, rdx, rdy, rTemplate, refAt)
                    },
                )
            }

            runTextRegion(region, io, numInstances, strips, syms, transposed == 1, refCorner, combOp, dsOffset)
            finishRegion(s, region, ri)
        }

        /** The symbol ID Huffman table of 7.4.3.1.7 for [numSyms] symbols: 35 runcode lengths of 4 bits, then each symbol's code length. */
        private fun symbolIdTable(hr: HuffReader, numSyms: Int): HuffTable {
            val runLines = ArrayList<HuffLine>(35)
            for (i in 0 until 35) runLines.add(HuffLine(hr.bits(4), 0, i))
            val runTable = HuffTable(runLines, oob = false, lowHigh = false)
            val symLens = IntArray(numSyms)
            var idx = 0
            var prevLen = 0
            while (idx < numSyms) {
                val c = runTable.decode(hr) ?: throw ImageDecodeException("JBIG2: out-of-band run code")
                when {
                    c < 32 -> { symLens[idx++] = c; prevLen = c }
                    c == 32 -> { val n = hr.bits(2) + 3; repeat(n) { if (idx < numSyms) symLens[idx++] = prevLen } }
                    c == 33 -> { val n = hr.bits(3) + 3; repeat(n) { if (idx < numSyms) symLens[idx++] = 0 } }
                    else -> { val n = hr.bits(7) + 11; repeat(n) { if (idx < numSyms) symLens[idx++] = 0 } }
                }
            }
            hr.align()
            return HuffTable(List(numSyms) { HuffLine(symLens[it], 0, it) }, oob = false, lowHigh = false)
        }

        /** Refine a text-region symbol (6.4.11, Table 12). */
        private fun refineSymbol(
            mq: MqDecoder, cx: IntArray, sym: Bitmap, rdw: Int, rdh: Int, rdx: Int, rdy: Int,
            template: Int, at: Array<Point>,
        ): Bitmap {
            val w = sym.w + rdw
            val h = sym.h + rdh
            if (w !in 0..MAX_SYMBOL_SIDE || h !in 0..MAX_SYMBOL_SIDE) throw ImageDecodeException("JBIG2: a symbol refined to ${w}x$h")
            spend(w.toLong() * h)
            return decodeRefinement(mq, cx, w, h, template, sym, (rdw shr 1) + rdx, (rdh shr 1) + rdy, at, false)
        }

        /** The 6.4.5 instance loop, shared by the arithmetic and Huffman paths. */
        private fun runTextRegion(
            region: Bitmap, io: TextIo, numInstances: Int, strips: Int, syms: List<Bitmap>,
            transposed: Boolean, refCorner: Int, combOp: Int, dsOffset: Int, finalOob: Boolean = false,
        ) {
            fun outOfBand(): Nothing = throw ImageDecodeException("JBIG2: an out-of-band strip position in a text region")
            var stripT = -(io.dt() ?: outOfBand()) * strips
            var firstS = 0
            var placed = 0
            var guard = 0
            // The instance count is a header field, up to 2^32. Placing symbols the coder makes up
            // from no data would draw noise for as long as a damaged count says, so stop there.
            while (placed < numInstances && guard++ < numInstances + 4096 && !io.exhausted()) {
                stripT += (io.dt() ?: outOfBand()) * strips
                var curS = 0
                var first = true
                while (!io.exhausted()) {
                    if (first) {
                        firstS += io.fs() ?: outOfBand()
                        curS = firstS
                        first = false
                    } else {
                        val ds = io.ds() ?: break // OOB ends the strip
                        curS += ds + dsOffset
                    }
                    val curT = stripT + if (strips == 1) 0 else io.curt()
                    val id = io.symId()
                    var sym = syms.getOrNull(id) ?: throw ImageDecodeException("JBIG2: symbol $id of ${syms.size}")
                    if (io.ri() != 0) sym = io.refine(sym)
                    // Corner handling per 6.4.5 (3c.vi)-(3c.x): right/bottom corners
                    // advance S before placing, left/top corners after.
                    if (!transposed && refCorner > 1) curS += sym.w - 1
                    else if (transposed && (refCorner and 1) == 0) curS += sym.h - 1
                    val sPos = curS
                    val x0: Int
                    val y0: Int
                    if (!transposed) {
                        x0 = if (refCorner == 2 || refCorner == 3) sPos - sym.w + 1 else sPos
                        y0 = if (refCorner == 0 || refCorner == 2) curT - sym.h + 1 else curT
                    } else {
                        x0 = if (refCorner == 2 || refCorner == 3) curT - sym.w + 1 else curT
                        y0 = if (refCorner == 0 || refCorner == 2) sPos - sym.h + 1 else sPos
                    }
                    drawInto(region, sym, x0, y0, combOp)
                    if (!transposed && refCorner < 2) curS += sym.w - 1
                    else if (transposed && (refCorner and 1) == 1) curS += sym.h - 1
                    placed++
                    if (placed >= numInstances) {
                        // 6.4.5 ends every strip with an OOB, the last included. A text region segment
                        // has nothing after it, but an aggregate symbol has the rest of its dictionary.
                        if (finalOob) io.ds()
                        break
                    }
                }
            }
            if (placed < numInstances) throw ImageDecodeException("JBIG2: $placed of $numInstances characters in a text region")
        }

        // ---- segment header parser (7.2) ----------------------------------

        private fun parseSegments(data: ByteArray): List<Segment> {
            val out = ArrayList<Segment>()
            val r = R(data, 0)
            while (r.pos + 11 <= data.size) {
                val number = r.u32()
                val flags = r.u8()
                val type = flags and 0x3F
                val pageAssocSize = if ((flags and 0x40) != 0) 4 else 1
                val rtByte = data[r.pos].toInt() and 0xFF
                val count: Int
                if ((rtByte ushr 5) == 7) {
                    count = (r.u32() and 0x1FFFFFFF).toInt()
                    r.skip((count + 8) / 8)
                } else { count = rtByte ushr 5; r.skip(1) }
                // Each referred-to segment takes a byte or more, so a count past the data is a lie.
                if (count > data.size) throw ImageDecodeException("JBIG2: $count referred-to segments cannot fit in ${data.size} bytes")
                val refSize = if (number <= 256) 1 else if (number <= 65536) 2 else 4
                val refs = LongArray(count) { when (refSize) { 1 -> r.u8().toLong(); 2 -> r.u16().toLong(); else -> r.u32() } }
                val pageAssoc = if (pageAssocSize == 4) r.u32() else r.u8().toLong()
                val dataLen = r.u32()
                if (dataLen == 0xFFFFFFFFL) {
                    out.add(unknownLength(data, number, type, refs, pageAssoc, r.pos))
                    r.pos = out.last().end + 6
                    if (r.pos >= data.size) break
                    continue
                }
                val start = r.pos
                // Long: a length of 0xFFFFFFF5 is -11 as an Int, which put the cursor back on this header
                // and made the walk parse it forever. In Long, end is never before start.
                val end = minOf(data.size.toLong(), start + dataLen).toInt()
                out.add(Segment(number, type, refs, pageAssoc, data, start, end))
                r.pos = end
                if (end >= data.size) break
            }
            return out
        }

        /**
         * A segment whose data length is 0xFFFFFFFF (7.2.7), which only an immediate generic region
         * may have: its data runs to the end marker, 0xFF 0xAC after arithmetic data and 0x00 0x00
         * after MMR data, which a 4-byte row count follows. The marker is found as jbig2dec finds it,
         * by the first such pair after the region's header; the segment ends before the marker.
         */
        private fun unknownLength(data: ByteArray, number: Long, type: Int, refs: LongArray, pageAssoc: Long, start: Int): Segment {
            if (type != 38 && type != 39) throw ImageDecodeException("JBIG2: segment type $type of unknown length")
            // Region information (17 bytes) and the generic region flags.
            if (data.size - start < 18) throw ImageDecodeException("JBIG2: a generic region of unknown length is cut off")
            val mmr = data[start + 17].toInt() and 1
            val first = if (mmr == 1) 0x00 else 0xFF
            val second = if (mmr == 1) 0x00 else 0xAC
            var at = start + 18
            while (at <= data.size - 6) {
                if ((data[at].toInt() and 0xFF) == first && (data[at + 1].toInt() and 0xFF) == second) {
                    val rows = R(data, at + 2).u32()
                    if (rows > Int.MAX_VALUE) throw ImageDecodeException("JBIG2: a row count of $rows")
                    return Segment(number, type, refs, pageAssoc, data, start, at, rows.toInt())
                }
                at++
            }
            throw ImageDecodeException("JBIG2: a generic region of unknown length has no end marker")
        }
    }

    private fun ceilLog2(n: Int): Int { var v = 1; var b = 0; while (v < n) { v = v shl 1; b++ }; return b }

    private class R(val d: ByteArray, var pos: Int) {
        // An index past the end is a trap on webassembly, not an exception, so each read checks first.
        private fun need(n: Int) {
            if (pos < 0 || n > d.size - pos) throw ImageDecodeException("JBIG2: the data ends at offset $pos")
        }

        fun u8(): Int { need(1); return d[pos++].toInt() and 0xFF }
        fun s8(): Int { val v = u8(); return if (v >= 0x80) v - 256 else v }
        fun u16(): Int { need(2); val v = ((d[pos].toInt() and 0xFF) shl 8) or (d[pos + 1].toInt() and 0xFF); pos += 2; return v }
        fun u32(): Long {
            need(4)
            val v = ((d[pos].toLong() and 0xFF) shl 24) or ((d[pos + 1].toLong() and 0xFF) shl 16) or
                ((d[pos + 2].toLong() and 0xFF) shl 8) or (d[pos + 3].toLong() and 0xFF)
            pos += 4; return v
        }
        fun skip(n: Int) { pos += n }
    }
}
