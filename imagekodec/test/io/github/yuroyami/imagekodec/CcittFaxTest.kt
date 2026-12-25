package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Fax data carries no size of its own, so the caller passes the columns and rows. In a PDF those come
 * straight out of the file being read, and the decoder must treat them like any other header field.
 */
class CcittFaxTest {

    private fun options(columns: Int, rows: Int = 0, blackIs1: Boolean = false) = CcittOptions(
        columns = columns, rows = rows, endOfBlock = false,
        blackIs1 = blackIs1, encodedByteAlign = false, endOfLine = false,
    )

    @Test
    fun aPageOfWhiteRowsDecodes() {
        // Group 4: a white row under a white row is one V0 code, the bit 1. Two rows are the bits 11.
        val out = CcittFax.decode(byteArrayOf(0xC0.toByte()), k = -1, options = options(columns = 8, rows = 2))
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), out)
    }

    @Test
    fun theOutputHoldsEveryDecodedRowWhetherOrNotTheCountIsDeclared() {
        // 25 bytes of V0 codes are 200 white rows. A row costs at least one bit, so the output is sized
        // once from a declared count the input can hold, and grows from a guess when none is declared
        // (#105). With 13 columns a set bit is white, and the 3 bits that pad a row to 2 bytes stay 0.
        val data = ByteArray(25) { 0xFF.toByte() }
        for (rows in listOf(0, 150, 200, 1000)) {
            val decoded = if (rows == 0 || rows > 200) 200 else rows
            val out = CcittFax.decode(data, k = -1, options = options(columns = 13, rows = rows))
            assertContentEquals(ByteArray(decoded * 2) { if (it % 2 == 0) 0xFF.toByte() else 0xF8.toByte() }, out, "$rows rows")
            val black = CcittFax.decode(data, k = -1, options = options(columns = 13, rows = rows, blackIs1 = true))
            assertContentEquals(ByteArray(decoded * 2), black, "$rows rows with BlackIs1")
        }
    }

    @Test
    fun aColumnCountOutsideTheSupportedRangeIsRejected() {
        // -1 gave NegativeArraySizeException, and 0 made the row loop run out of memory on one byte.
        for (columns in intArrayOf(-1, 0, (1 shl 24) + 1)) {
            for (k in intArrayOf(-1, 0)) {
                val e = assertFailsWith<ImageDecodeException>("columns=$columns k=$k") {
                    CcittFax.decode(byteArrayOf(0x55), k, options(columns))
                }
                assertTrue(e.message!!.contains("columns"), "message should name the problem: ${e.message}")
            }
        }
    }

    @Test
    fun aRowCountThatCannotFitTheCeilingIsRejectedAtOnce() {
        val e = assertFailsWith<ImageDecodeException> {
            CcittFax.decode(byteArrayOf(0xFF.toByte()), k = -1, options = options(columns = 1 shl 20, rows = 1 shl 20))
        }
        assertTrue(e.message!!.contains("pixels"), "message should name the problem: ${e.message}")
        assertFailsWith<ImageDecodeException> { CcittFax.decode(byteArrayOf(0xFF.toByte()), k = 0, options = options(columns = 8, rows = -1)) }
    }

    @Test
    fun aPageOfUnknownHeightStopsAtTheCeiling() {
        // Each set bit is one more white row of 2^20 pixels, so 33 bytes ask for 264 rows: more than
        // the 256 that fit under 2^28 pixels. The check has to fire while rows are still being read.
        val data = ByteArray(33) { 0xFF.toByte() }
        val e = assertFailsWith<ImageDecodeException> { CcittFax.decode(data, k = -1, options = options(columns = 1 shl 20)) }
        assertTrue(e.message!!.contains("pixels"), "message should name the problem: ${e.message}")
    }

    /**
     * T.4 codes a long run as makeup codes of up to 2560 pixels and a terminating code, and a blank row of
     * Group 3 is one run, so a row of 300,000 pixels takes 117 of them. The decoder read 100 at most (#267).
     */
    @Test
    fun aRunTakesAsManyMakeupCodesAsItsRowNeeds() {
        val makeup = "000000011111" // 2560 pixels of either colour
        for (width in listOf(250_000, 252_160, 254_720, 300_000, 1 shl 20)) {
            // All makeup codes, with 64s and a terminating 0 or 32 for the rest of the width, black after an empty white run.
            val rest = width % 2560
            check(rest % 64 == 0 || rest % 64 == 16 || rest % 64 == 32)
            val black = makeup.repeat(width / 2560) + "0000001111".repeat(rest / 64) +
                mapOf(0 to "0000110111", 16 to "0000010111", 32 to "000001101010").getValue(rest % 64)
            val row = "00110101$black"
            val stride = (width + 7) / 8
            // Group 4: the horizontal mode, and then a row like it.
            assertContentEquals(ByteArray(2 * stride) { -1 }, CcittFax.decodeStrict(faxBits("001" + row + "11"), -1, options(width, 2, blackIs1 = true)), "G4 $width")
            assertContentEquals(ByteArray(2 * stride) { -1 }, CcittFax.decodeStrict(faxBits(row + row), 0, options(width, 2, blackIs1 = true)), "G3 $width")
            val tiff = ImageKodec.decode(faxTiff(faxBits(row), 3, width = width, height = 1))
            assertTrue(tiff.argb.all { it == gray(0) }, "TIFF $width")
        }
    }

    /** Makeup codes that never end pass the row and stop there. */
    @Test
    fun makeupCodesWithoutEndStop() {
        val endless = faxBits("001" + "00110101" + "000000011111".repeat(200_000))
        assertContentEquals(byteArrayOf(), CcittFax.decode(endless, -1, options(300_000, 1)))
        assertFailsWith<ImageDecodeException> { CcittFax.decodeStrict(endless, -1, options(300_000, 1)) }
        assertFailsWith<ImageDecodeException> { CcittFax.decodeStrict(faxBits("000000011111".repeat(200_000)), 0, options(300_000, 1)) }
    }
}
