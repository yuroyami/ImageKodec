package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every page of [Jbig2Fixtures] must decode to the pixels it was written from (#273). */
class Jbig2FixturesTest {

    @Test
    fun everyFixtureDecodesToThePageItWasWrittenFrom() {
        val wrong = Jbig2Fixtures.all.filterNot { f ->
            val page = runCatching { Jbig2Decoder.decodeChecked(f.stream, f.globals, f.width, f.height) }.getOrNull()
            f.expected.contentEquals(page)
        }
        assertTrue(wrong.isEmpty(), "wrong pages: ${wrong.joinToString { it.name }}")
    }

    /** A dictionary that asks for contexts no dictionary it refers to kept, or kept for another template (#204). */
    @Test
    fun contextsNobodyKeptAreRefused() {
        val glyphs = listOf(Jbig2Writer.Glyph(3, 3, IntArray(9) { it % 2 }))
        val used = Jbig2Writer.CONTEXTS_USED
        val kept = Jbig2Writer.CONTEXTS_RETAINED
        fun page(refs: List<Int>, firstFlags: Int, firstTemplate: Int): ByteArray {
            val contexts = IntArray(1 shl 16)
            return Jbig2Writer.pageInfo(8, 8) +
                Jbig2Writer.symbolDictionary(1, emptyList(), 0, glyphs, firstTemplate, firstFlags, contexts) +
                Jbig2Writer.symbolDictionary(2, refs, refs.size, glyphs, 0, used, contexts)
        }
        for (stream in listOf(page(emptyList(), kept, 0), page(listOf(1), 0, 0), page(listOf(1), kept, 1))) {
            assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(stream, null, 8, 8) }
            assertNull(Jbig2Decoder.decode(stream, null, 8, 8))
        }
        assertContentEquals(ByteArray(8) { -1 }, Jbig2Decoder.decodeChecked(page(listOf(1), kept, 0), null, 8, 8))
    }

    /** Generic region flags that T.88 does not define (#320). */
    @Test
    fun undefinedGenericRegionFlagsAreRefused() {
        val g = Jbig2Writer.Glyph(8, 8, IntArray(64) { it % 2 })
        val region = Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, g, 0, 0, Jbig2Writer.OR)
        // The flags come after the 11 bytes of the segment header and the 17 of the region information.
        for (flags in listOf(0x20, 0x40, 0x80, 0x12, 0x11)) {
            val stream = Jbig2Writer.pageInfo(8, 8) + region.copyOf().also { it[28] = flags.toByte() }
            assertFailsWith<UnsupportedImageException>("flags $flags") { Jbig2Decoder.decodeChecked(stream, null, 8, 8) }
            assertNull(Jbig2Decoder.decode(stream, null, 8, 8))
        }
    }

    /** A refinement whose region is missing, and an intermediate region far taller than the page (#206). */
    @Test
    fun aDamagedIntermediateRegionIsRefused() {
        val g = Jbig2Writer.Glyph(8, 8, IntArray(64) { it % 2 })
        val lost = Jbig2Writer.pageInfo(8, 8) +
            Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, g, 0, 0, Jbig2Writer.OR) +
            Jbig2Writer.refinementRegion(2, Jbig2Writer.REFINEMENT_REGION, listOf(1), g, g, 0, 0, Jbig2Writer.OR, 1, false)
        val tall = Jbig2Writer.pageInfo(8, 8) +
            Jbig2Writer.genericRegion(1, Jbig2Writer.INTERMEDIATE_GENERIC_REGION, g, 0, 0, Jbig2Writer.OR).also {
                // The height, after the 11 bytes of the segment header and the width.
                beBytes(1 shl 24).copyInto(it, 15)
            }
        for (stream in listOf(lost, tall)) {
            assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(stream, null, 8, 8) }
            assertNull(Jbig2Decoder.decode(stream, null, 8, 8))
        }
    }
}
