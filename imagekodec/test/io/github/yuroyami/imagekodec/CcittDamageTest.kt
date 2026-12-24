package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Damaged fax data gives the rows that could be read, and Group 3 goes on at the next EOL (#203). */
class CcittDamageTest {

    private var width = 53
    private val stride: Int get() = (width + 7) / 8

    /** Text-like rows: a few runs, most of them close to the runs of the row above. */
    private fun page(seed: Int, rows: Int): ByteArray {
        val random = Random(seed)
        val out = ByteArray(rows * stride)
        var edges = listOf(5, 9, 20, 28, 40, 44)
        for (y in 0 until rows) {
            edges = if (random.nextInt(6) == 0) List(6) { random.nextInt(width) }.sorted() else edges.map { (it + random.nextInt(-1, 2)).coerceIn(0, width) }.sorted()
            for (x in 0 until width) if (edges.count { it <= x } % 2 == 1) out[y * stride + x / 8] = (out[y * stride + x / 8].toInt() or (0x80 ushr (x % 8))).toByte()
        }
        return out
    }

    /** Blank rows and runs of equal rows, which mixed coding codes as a tag and one bit each. */
    private fun plainPage(rows: Int): ByteArray =
        ByteArray(rows * stride) { i -> if (i / stride in setOf(0, 9, 10, 11) && i % stride == 0) 0x3C else 0 }

    private fun options(rows: Int, eol: Boolean, endOfBlock: Boolean = false, aligned: Boolean = false) =
        CcittOptions(width, rows, endOfBlock, blackIs1 = true, encodedByteAlign = aligned, endOfLine = eol)

    private fun row(page: ByteArray, y: Int) = page.copyOfRange(y * stride, (y + 1) * stride).toList()

    private fun eols(data: ByteArray): Int =
        Regex("0{11,}1").findAll(data.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') }).count()

    /**
     * Flips each bit of the page of [seed] coded with [k] in turn. The rows whose data ends before the flipped byte
     * must be there, and with [eol] so must the rows, in their places, whose EOL starts after it, or in
     * mixed coding the rows from the first one-dimensional row after it.
     */
    private fun flipEachBit(seed: Int, k: Int, eol: Boolean, endOfBlock: Boolean = false, aligned: Boolean = false, unknownHeight: Boolean = false, hint: Boolean = eol) {
        val rows = 14
        val page = if (seed == PLAIN) plainPage(rows) else page(seed, rows)
        // The length of the first n rows, coded alone.
        val ends = List(rows + 1) { n -> if (n == 0) 0 else CcittFax.encode(page.copyOf(n * stride), k, options(n, eol, aligned = aligned)).size }
        val declared = options(if (unknownHeight) 0 else rows, hint, endOfBlock, aligned)
        val data = CcittFax.encode(page, k, options(rows, eol, endOfBlock, aligned))
        assertContentEquals(page, CcittFax.decode(data, k, declared))
        assertContentEquals(page, CcittFax.decodeStrict(data, k, declared))
        for (bit in 0 until data.size * 8) {
            val damaged = data.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (0x80 ushr (bit % 8))).toByte() }
            val out = CcittFax.decode(damaged, k, declared)
            val name = "seed=$seed k=$k eol=$eol endOfBlock=$endOfBlock aligned=$aligned unknownHeight=$unknownHeight hint=$hint bit $bit"
            assertEquals(0, out.size % stride, name)
            val before = (0..rows).last { ends[it] <= bit / 8 }
            assertTrue(out.size >= before * stride, "$name: ${out.size / stride} rows, $before before the damage")
            for (y in 0 until before) assertEquals(row(page, y), row(out, y), "$name: row $y before the damage")
            // With the first EOL damaged and no word of EOLs from the caller, the data does not say that it has any.
            if (!eol || !hint && bit < 16) continue
            var after = (0..rows).firstOrNull { ends[it] > bit / 8 + 1 } ?: rows
            while (k > 0 && after % k != 0 && after < rows) after++
            // A one that becomes a zero can make an EOL within a row, which nothing tells from a real one, so
            // the rest of the row counts as a row of its own.
            val shift = if (eols(damaged) > eols(data)) 1 else 0
            val height = if (unknownHeight || k > 0 && endOfBlock) rows + shift else rows
            if (after < rows) assertEquals(height, out.size / stride, "$name: rows")
            for (y in after until height - shift) assertEquals(row(page, y), row(out, y + shift), "$name: row $y after the damage")
        }
    }

    /**
     * Rows equal to the one above, blank or not, are a tag 0 and the code 1 in mixed coding, so between two
     * of them the data reads as an EOL with a tag, and one flipped bit ended the page as a return to control.
     */
    @Test
    fun blankAndRepeatedRowsAreNoReturnToControl() {
        for (columns in listOf(8, 11, 23, 53)) {
            width = columns
            for (k in listOf(0, 2, 4)) for (endOfBlock in listOf(false, true)) for (aligned in listOf(false, true)) {
                flipEachBit(PLAIN, k, eol = true, endOfBlock, aligned)
                flipEachBit(PLAIN, k, eol = true, endOfBlock, aligned, hint = false)
            }
        }
    }

    /** The codes of an undamaged first row without an EOL, 11 white, 18 black and 3 white pixels, look like a damaged EOL. */
    @Test
    fun aFirstRowWithoutAnEolIsReadWhereItDecodes() {
        val row = "01000" + "0000001000" + "1000"
        val expected = byteArrayOf(0, 0x1F, -1, -8)
        for (eol in listOf("", "000000000001")) {
            val data = faxBits(row + eol + row + eol + row)
            val options = CcittOptions(32, 3, false, true, false, true)
            assertContentEquals(expected + expected + expected, CcittFax.decode(data, 0, options))
            assertContentEquals(expected + expected + expected, CcittFax.decodeStrict(data, 0, options))
        }
    }

    @Test
    fun group4KeepsTheRowsAboveTheDamage() {
        for (seed in 1..3) for (endOfBlock in listOf(false, true)) flipEachBit(seed, -1, eol = false, endOfBlock)
        flipEachBit(4, -1, eol = false, aligned = true)
    }

    @Test
    fun group3GoesOnAtTheNextEol() {
        for (seed in 1..4) for (aligned in listOf(false, true)) {
            flipEachBit(seed, 0, eol = true, aligned = aligned)
            flipEachBit(seed, 0, eol = true, endOfBlock = true, aligned = aligned, unknownHeight = true)
            flipEachBit(seed, 0, eol = true, aligned = aligned, hint = false)
        }
    }

    @Test
    fun group3WithoutEolsKeepsTheRowsAboveTheDamage() {
        for (aligned in listOf(false, true)) flipEachBit(5, 0, eol = false, aligned = aligned)
    }

    @Test
    fun mixedGroup3GoesOnAtTheNextOneDimensionalRow() {
        for (seed in 1..4) for (k in listOf(2, 4)) for (endOfBlock in listOf(false, true)) {
            flipEachBit(seed, k, eol = true, endOfBlock)
            flipEachBit(seed, k, eol = true, endOfBlock, hint = false)
            flipEachBit(seed, k, eol = true, endOfBlock, aligned = true)
        }
    }

    /** What stands in for a lost row, and that the strict decode refuses the same data. */
    @Test
    fun aLostRowRepeatsTheOneAboveOrIsWhite() {
        val eol = "000000000001"
        val black = "00110101" + "000101" // 8 black pixels
        val half = "1011" + "011"         // 4 white, 4 black
        val broken = "10100"              // 9 white, past the 8 columns
        fun decode(vararg rows: String) = CcittFax.decode(faxBits(rows.joinToString("") { eol + it }), 0, CcittOptions(8, rows.size, false, true, false, true))
        assertContentEquals(byteArrayOf(-1, -1, 0x0F), decode(black, broken, half))
        assertContentEquals(byteArrayOf(0, -1, 0x0F), decode(broken, black, half))
        assertContentEquals(byteArrayOf(-1, 0x0F, 0x0F), decode(black, half, broken))
        for (blackIs1 in listOf(false, true)) {
            val out = CcittFax.decode(faxBits(eol + broken + eol + black), 0, CcittOptions(8, 2, false, blackIs1, false, true))
            assertContentEquals(if (blackIs1) byteArrayOf(0, -1) else byteArrayOf(-1, 0), out)
        }
        assertFailsWith<ImageDecodeException> { CcittFax.decodeStrict(faxBits(eol + black + eol + broken), 0, CcittOptions(8, 2, false, true, false, true)) }
        // Group 4 data of one row that declares two.
        val short = faxBits("001000111010".repeat(4))
        assertContentEquals(byteArrayOf(0x55), CcittFax.decode(short, -1, CcittOptions(8, 2, false, true, false, false)))
        assertFailsWith<ImageDecodeException> { CcittFax.decodeStrict(short, -1, CcittOptions(8, 2, false, true, false, false)) }
    }

    /** Several flipped bits, cuts and noise: never an exception, and never more rows than declared. */
    @Test
    fun noDamageMakesTheDecodeThrow() {
        val random = Random(203)
        val page = page(9, 20)
        for (k in listOf(-1, 0, 4)) for (eol in if (k < 0) listOf(false) else listOf(false, true)) {
            val data = CcittFax.encode(page, k, options(20, eol, endOfBlock = true))
            repeat(400) { n ->
                val damaged = data.copyOf(if (n % 4 == 0) random.nextInt(data.size + 1) else data.size)
                if (damaged.isNotEmpty()) repeat(random.nextInt(1, 12)) { damaged[random.nextInt(damaged.size)] = random.nextInt(256).toByte() }
                for (rows in listOf(0, 20)) for (endOfBlock in listOf(false, true)) {
                    val out = CcittFax.decode(damaged, k, options(rows, eol, endOfBlock))
                    if (rows > 0 && !(k > 0 && endOfBlock)) assertTrue(out.size <= rows * stride, "k=$k eol=$eol $n")
                }
            }
        }
    }

    private companion object {
        /** The seed of [plainPage]. */
        const val PLAIN = 0
    }
}
