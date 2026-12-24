package io.github.yuroyami.imagekodec.codec

/**
 * The MQ arithmetic decoder shared by JBIG2 (ITU-T T.88 Annex E) and
 * JPEG 2000 (ITU-T T.800 Annex C): both specs define the identical coder,
 * down to the state tables and the 0xFF byte-stuffing rule. Extracted from
 * [Jbig2Decoder] so the JPX tier-1 path (T-44) reuses it.
 *
 * Each context is one slot in a caller-owned IntArray packing
 * `(stateIndex shl 1) or MPS`; callers seed non-zero initial states (JPEG
 * 2000's UNIFORM/RLC contexts) by writing that packed form directly.
 */
internal class MqDecoder(val d: ByteArray, start: Int, val end: Int) {
    private var bp = start

    /** Chigh and Clow of the software conventions (T.88 Figure E.20) in one word, so that a carry and a shift cross them unaided. */
    private var c = (if (start < d.size) d[start].toInt() and 0xFF else 0xFF) shl 16
    private var a = 0x8000
    private var ct = 0

    /**
     * How many bytes the coder has made up because its data had ended: past [end], or at a
     * marker, the coder feeds 1-bits for as long as it is asked to (T.88 E.3.4, T.800 C.3.4).
     * An encoder's flush leaves a valid stream needing at most a few of them, so a large count
     * means the decoder is reading symbols nobody encoded. [exhausted] lets a caller whose loop
     * count comes from a damaged header stop there, as pdfium's JBIG2 decoder does.
     */
    private var madeUp = 0

    /** True once the coder has made up far more bytes than any encoder's flush needs. */
    val exhausted: Boolean get() = madeUp > MADE_UP_LIMIT

    init {
        byteIn()
        c = c shl 7
        ct -= 7
    }

    private fun byteIn() {
        if (bp < end && (d[bp].toInt() and 0xFF) == 0xFF) {
            val b1 = if (bp + 1 < end) d[bp + 1].toInt() and 0xFF else 0xFF
            if (b1 > 0x8F) { c += 0xFF00; ct = 8; madeUp++ } else { bp++; c += b1 shl 9; ct = 7 }
        } else {
            bp++
            if (bp < end) c += (d[bp].toInt() and 0xFF) shl 8 else { c += 0xFF00; madeUp++ }
            ct = 8
        }
    }

    /** Decode one bit against context store [cx] at index [pos]. */
    fun bit(cx: IntArray, pos: Int): Int {
        val state = cx[pos]
        val qe = QE_OF[state]
        a -= qe
        var bit = state and 1
        val more: Boolean
        if ((c ushr 16) < qe) {
            // The exchange of T.88 Figure E.17: the smaller interval is the less probable symbol's.
            more = a < qe
            a = qe
        } else {
            c -= qe shl 16
            if (a and 0x8000 != 0) return bit
            more = a >= qe
        }
        if (more) {
            cx[pos] = AFTER_MPS[state]
        } else {
            bit = bit xor 1
            cx[pos] = AFTER_LPS[state]
        }
        // RENORMD, as many places at once as the byte in the register allows.
        var shift = a.countLeadingZeroBits() - 16
        a = a shl shift
        while (true) {
            if (ct == 0) byteIn()
            val n = if (shift < ct) shift else ct
            c = c shl n
            ct -= n
            shift -= n
            if (shift == 0) return bit
        }
    }

        companion object {
        /**
         * A flush (T.88 E.2.9) ends the data with the two bytes the decoder still needs, and the
         * decoder reads at most a couple of bytes ahead of the symbol it is on, so a valid stream
         * makes up fewer than 4. 32 leaves a wide margin and still ends a loop that a damaged
         * count would otherwise run for billions of steps.
         */
        private const val MADE_UP_LIMIT = 32

        // T.88 Table E.1 == T.800 Table C.2.
        val QE = intArrayOf(
            0x5601, 0x3401, 0x1801, 0x0AC1, 0x0521, 0x0221, 0x5601, 0x5401, 0x4801, 0x3801,
            0x3001, 0x2401, 0x1C01, 0x1601, 0x5601, 0x5401, 0x5101, 0x4801, 0x3801, 0x3401,
            0x3001, 0x2801, 0x2401, 0x2201, 0x1C01, 0x1801, 0x1601, 0x1401, 0x1201, 0x1101,
            0x0AC1, 0x09C1, 0x08A1, 0x0521, 0x0441, 0x02A1, 0x0221, 0x0141, 0x0111, 0x0085,
            0x0049, 0x0025, 0x0015, 0x0009, 0x0005, 0x0001, 0x5601,
        )
        val NMPS = intArrayOf(
            1, 2, 3, 4, 5, 38, 7, 8, 9, 10, 11, 12, 13, 29, 15, 16, 17, 18, 19, 20, 21, 22, 23,
            24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 45, 46,
        )
        val NLPS = intArrayOf(
            1, 6, 9, 12, 29, 33, 6, 14, 14, 14, 17, 18, 20, 21, 14, 14, 15, 16, 17, 18, 19, 19, 20,
            21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 46,
        )
        val SW = intArrayOf(
            1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        )

        // The same tables by a context's packed value, so that a symbol costs one read of each.
        private val QE_OF = IntArray(2 * QE.size) { QE[it shr 1] }
        private val AFTER_MPS = IntArray(2 * QE.size) { (NMPS[it shr 1] shl 1) or (it and 1) }
        private val AFTER_LPS = IntArray(2 * QE.size) { (NLPS[it shr 1] shl 1) or ((it and 1) xor SW[it shr 1]) }
    }
}
