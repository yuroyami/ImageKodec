package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Jbig2UnsupportedTest {
    private fun segment(number: Int, type: Int, body: ByteArray, length: Int = body.size, page: Int = 1): ByteArray =
        beBytes(number) + byteArrayOf(type.toByte(),0,page.toByte()) + beBytes(length) + body

    private fun page(): ByteArray = segment(0,48,
        beBytes(8) + beBytes(2) + beBytes(0) + beBytes(0) + byteArrayOf(0,0,0))

    private fun mmr(): ByteArray = segment(1,38,
        beBytes(8) + beBytes(2) + beBytes(0) + beBytes(0) + byteArrayOf(0,1) +
            faxBits("001000111010".repeat(4) + "11111111"))

    private fun dictionary(flags: Int, newSymbols: Int, coded: ByteArray = byteArrayOf(), global: Boolean = false): ByteArray {
        val at = if (flags and 1 == 0) byteArrayOf(3,-1,-3,-1,2,-2,-2,-2) else byteArrayOf()
        val refinementAt = if (flags and 2 != 0 && flags and 0x1000 == 0) byteArrayOf(0,-1,-1,-1) else byteArrayOf()
        return segment(2,0,byteArrayOf((flags ushr 8).toByte(),flags.toByte()) + at + refinementAt +
            beBytes(0) + beBytes(newSymbols) + coded, page = if (global) 0 else 1)
    }

    @Test
    fun anUnknownLengthWithoutItsEndMarkerCannotExposeABlankOrPartialPage() {
        val unknown = segment(3,38,byteArrayOf(),length = -1)
        assertNull(Jbig2Decoder.decode(page() + unknown,null,8,2))
        assertNull(Jbig2Decoder.decode(page() + mmr() + unknown,null,8,2))
    }

    @Test
    fun aMultiInstanceAggregateCutAfterItsCountIsDamage() {
        // jbig2enc's Apache-2.0 arithmetic encoder at d0dfca46216c98f11312a9c9f15615ed490cd7b3:
        // IADH=1, IADW=1, IAAI=2, then finalization. This prefix declares two
        // instances and holds none.
        assertNull(Jbig2Decoder.decode(page() + dictionary(0x1002,1,hex("94efffac")),null,8,2))
    }

    /** A region of 8 by 2 at the origin, then [body]. */
    private fun region(type: Int, refs: List<Int>, body: ByteArray): ByteArray =
        Jbig2Writer.segment(5, type, refs, beBytes(8) + beBytes(2) + ByteArray(9) + body)

    private fun text(instances: Int, refs: List<Int> = listOf(2)): ByteArray = region(6, refs, byteArrayOf(0, 0x10) + beBytes(instances) + ByteArray(8))

    /** Each segment that cannot be decoded refuses the page, in every coding (#264). */
    @Test
    fun aDamagedSegmentCannotExposeAPageWithoutIt() {
        val glyph = Jbig2Writer.Glyph(3, 2, intArrayOf(1, 0, 1, 0, 1, 0))
        val symbols = Jbig2Writer.symbolDictionary(2, emptyList(), 0, listOf(glyph))
        val patterns = Jbig2Writer.segment(3, 16, emptyList(), byteArrayOf(0, 4, 2) + beBytes(1) + ByteArray(8))
        fun halftone(mmr: Int, grid: Int, refs: List<Int> = listOf(3)) =
            region(22, refs, byteArrayOf(mmr.toByte()) + beBytes(grid) + beBytes(1) + ByteArray(8) + byteArrayOf(4, 0, 0, 0) + ByteArray(8))
        // Three symbols and an ID of two bits, which can name a fourth.
        val unknownSymbol = Jbig2Writer.symbolDictionary(2, emptyList(), 0, List(3) { glyph }) +
            Jbig2Writer.textRegionSegment(4, listOf(2), 8, 2, List(4) { glyph }, listOf(Jbig2Writer.Instance(3, 0, 0)))
        // One symbol known and one new, so an ID of one bit, and the new symbol refines itself.
        val refinesItself = Jbig2Writer.refinementDictionary(
            4, listOf(2), listOf(glyph), listOf(Jbig2Writer.NewSymbol(3, 2, listOf(Jbig2Writer.Instance(1, 0, 0)))), listOf(glyph), huffman = false,
        )
        for ((name, segments) in listOf(
            "an MMR region without a T.6 code" to region(38, emptyList(), byteArrayOf(1) + ByteArray(20)),
            "an MMR region without data" to region(38, emptyList(), byteArrayOf(1)),
            "an MMR region of one row" to region(38, emptyList(), byteArrayOf(1) + faxBits("001000111010".repeat(4))),
            "a halftone region without patterns" to halftone(0, 2, emptyList()),
            "a halftone grid of no cells" to patterns + halftone(0, 0),
            "a halftone grid past the ceiling" to patterns + halftone(0, 1 shl 27),
            "a halftone plane without a T.6 code" to patterns + halftone(1, 2),
            "a pattern of no width" to Jbig2Writer.segment(3, 16, emptyList(), byteArrayOf(0, 0, 2) + beBytes(1) + ByteArray(8)),
            "a dictionary of 2^20 patterns" to Jbig2Writer.segment(3, 16, emptyList(), byteArrayOf(0, 4, 2) + beBytes(1 shl 20) + ByteArray(8)),
            "MMR patterns without a T.6 code" to Jbig2Writer.segment(3, 16, emptyList(), byteArrayOf(1, 4, 2) + beBytes(1) + ByteArray(8)),
            "a text region without a dictionary" to text(3, emptyList()),
            "a text region whose dictionary is missing" to text(3),
            "a character past the dictionary" to unknownSymbol,
            "more characters than the data holds" to symbols + text(1 shl 20),
            "2^31 characters" to symbols + text(Int.MIN_VALUE),
            "a dictionary of 100001 symbols" to dictionary(0, 100_001),
            "more symbols than the data holds" to dictionary(0, 1000, ByteArray(8)),
            "a symbol that refines itself" to symbols + refinesItself,
            "a code table cut off" to Jbig2Writer.segment(2, 53, emptyList(), byteArrayOf(0x42) + beBytes(0) + beBytes(100)),
            "a code table with lines of 2^64 values" to
                Jbig2Writer.segment(2, 53, emptyList(), byteArrayOf(0x7E) + beBytes(0) + beBytes(100) + ByteArray(204) { if (it % 2 == 0) 8 else 64 }),
        )) {
            assertFailsWith<ImageDecodeException>(name) { Jbig2Decoder.decodeChecked(page() + segments, null, 8, 2) }
            assertNull(Jbig2Decoder.decode(page() + segments, null, 8, 2), name)
        }
        // The same writers, undamaged.
        val shown = Jbig2Writer.textRegionSegment(4, listOf(2), 8, 2, listOf(glyph), listOf(Jbig2Writer.Instance(0, 0, 0)))
        for (segments in listOf(symbols + shown, patterns + halftone(0, 2))) assertNotNull(Jbig2Decoder.decodeChecked(page() + segments, null, 8, 2))
    }

    /**
     * A dictionary whose export runs do not give the symbols its header counts refuses the page, in both
     * codings. It gave the symbols it had, or every new one, and the text showed other characters (#264).
     */
    @Test
    fun damagedExportFlagsCannotExposeWrongCharacters() {
        val glyphs = List(5) { k -> Jbig2Writer.Glyph(6, 8, IntArray(48) { if ((it * (k + 3) + k) % 5 < 2) 1 else 0 }) }
        val instances = List(12) { Jbig2Writer.Instance(it % 5, 2 + it % 6 * 9, 3 + it / 6 * 12) }
        val page = Jbig2Writer.pageInfo(64, 32)
        val text = Jbig2Writer.textRegionSegment(2, listOf(1), 64, 32, glyphs, instances)
        fun arithmetic(runs: List<Int>, count: Int) = Jbig2Writer.symbolDictionary(1, emptyList(), 0, glyphs, exportRuns = runs, exported = count)
        fun huffman(runs: List<Int>, count: Int) = Jbig2Writer.plainDictionary(1, glyphs, exportRuns = runs, exported = count)
        fun refuses(name: String, dictionary: ByteArray, shown: ByteArray = text) {
            assertFailsWith<ImageDecodeException>(name) { Jbig2Decoder.decodeChecked(page + dictionary + shown, null, 64, 32) }
            assertNull(Jbig2Decoder.decode(page + dictionary + shown, null, 64, 32), name)
        }
        val expected = assertNotNull(Jbig2Decoder.decode(page + arithmetic(listOf(0, 5), 5) + text, null, 64, 32))
        for ((coding, dictionary) in listOf<Pair<String, (List<Int>, Int) -> ByteArray>>("arithmetic" to ::arithmetic, "Huffman" to ::huffman)) {
            // The runs need not be as few as can be.
            for (runs in listOf(listOf(0, 5), listOf(0, 2, 0, 3), listOf(0, 0, 0, 5))) {
                assertContentEquals(expected, Jbig2Decoder.decodeChecked(page + dictionary(runs, 5) + text, null, 64, 32), "$coding $runs")
            }
            for ((runs, count) in listOf(
                listOf(0, 6) to 5, listOf(0, 900) to 5, listOf(6, 5) to 5, listOf(0, 2, 0, 4) to 5, // a run past the symbols
                listOf(0, 3) to 5, listOf<Int>() to 5, // a run missing
                listOf(1, 4) to 5, listOf(5) to 5, // too few symbols
                listOf(0, 5) to 3, listOf(0, 2, 0, 3) to 3, // too many
                List(40) { 0 } to 5,
            )) refuses("$coding runs $runs for $count", dictionary(runs, count))
            // The dictionary is not read as damaged when it exports nothing, and has no symbols for a text region then.
            for (runs in listOf(listOf(5), emptyList())) {
                assertContentEquals(ByteArray(256) { -1 }, Jbig2Decoder.decodeChecked(page + dictionary(runs, 0), null, 64, 32), "$coding no symbols")
                refuses("$coding text without symbols", dictionary(runs, 0))
            }
        }
        refuses("a negative run", arithmetic(listOf(0, -1, 5), 5))
        // One damaged bit near the end of the coded data, where the export flags are.
        val damaged = arithmetic(listOf(0, 5), 5)
        damaged[damaged.size - 3] = (damaged[damaged.size - 3].toInt() xor 0x40).toByte()
        refuses("a damaged bit", damaged)
    }

    /**
     * The dictionaries of a page answer to one limit together. Each had its own, and a header of a few bytes
     * sizes a dictionary: eight of 65,536 patterns of 64 by 63 ran out of memory in 190 bytes.
     */
    @Test
    fun theDictionariesOfAPageShareTheirLimits() {
        val page = Jbig2Writer.pageInfo(64, 32)
        fun patterns(number: Int, count: Int, w: Int, h: Int) =
            Jbig2Writer.segment(number, 16, emptyList(), byteArrayOf(0, w.toByte(), h.toByte()) + beBytes(count - 1) + ByteArray(8))
        fun decode(vararg segments: ByteArray) = Jbig2Decoder.decodeChecked(segments.fold(page) { all, s -> all + s }, null, 64, 32)
        fun refuses(name: String, vararg segments: ByteArray) {
            assertTrue(assertFailsWith<ImageDecodeException>(name) { decode(*segments) }.message!!.contains("dictionaries"), name)
        }
        refuses("one pattern dictionary", patterns(1, 65_536, 64, 63))
        refuses("several pattern dictionaries", *Array(5) { patterns(it + 1, 4096, 32, 32) })
        // Tiny patterns: few pixels, but each is an entry.
        refuses("a million patterns", *Array(17) { patterns(it + 1, 65_536, 1, 1) })
        // 256 grays of 32 by 32 pixels, many times what a halftone uses, four times.
        assertNotNull(decode(*Array(4) { patterns(it + 1, 256, 32, 32) }))

        val dot = Jbig2Writer.Glyph(1, 1, intArrayOf(1))
        val many = 20_000
        val dictionary = Jbig2Writer.symbolDictionary(1, emptyList(), 0, List(many) { dot })
        fun again(number: Int) = Jbig2Writer.symbolDictionary(number, listOf(1), 0, emptyList(), exportRuns = listOf(0, many), exported = many)
        assertNotNull(decode(dictionary, *Array(10) { again(it + 2) }))
        refuses("dictionaries that export another's symbols", dictionary, *Array(60) { again(it + 2) })

    }

    /** A region the page does not reach has no rows to decode, whatever its coding. */
    @Test
    fun aRegionBelowThePageChangesNothing() {
        val below = Jbig2Writer.segment(1, 38, emptyList(), beBytes(8) + beBytes(2) + beBytes(0) + beBytes(2) + byteArrayOf(0, 1, 0x55))
        assertContentEquals(byteArrayOf(-1, -1), Jbig2Decoder.decodeChecked(page() + below, null, 8, 2))
    }

    @Test
    fun supportedBlankAndEmptyDictionaryControlsDecode() {
        val white = byteArrayOf(-1,-1)
        assertContentEquals(white,assertNotNull(Jbig2Decoder.decode(page(),null,8,2)))
        // Plain and refining dictionaries of no symbols, in both codings (#321).
        for (flags in listOf(1,3,0x1002,0x1003)) {
            assertContentEquals(white,assertNotNull(Jbig2Decoder.decode(page() + dictionary(flags,0),null,8,2)))
            assertContentEquals(white,assertNotNull(Jbig2Decoder.decode(page(),dictionary(flags,0,global = true),8,2)))
        }
    }

    @Test
    fun supportedMmrRegionKeepsItsPixels() {
        assertContentEquals(byteArrayOf(0xAA.toByte(),0xAA.toByte()),
            assertNotNull(Jbig2Decoder.decode(page() + mmr(),null,8,2)))
    }
}
