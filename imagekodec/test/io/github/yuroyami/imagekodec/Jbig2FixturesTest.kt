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
        fun page(refs: List<Int>, firstFlags: Int, firstTemplate: Int) = Jbig2Writer.pageInfo(8, 8) +
            Jbig2Writer.symbolDictionary(1, emptyList(), 0, glyphs, firstTemplate, firstFlags) +
            Jbig2Writer.symbolDictionary(2, refs, refs.size, glyphs, 0, used)
        for (stream in listOf(page(emptyList(), kept, 0), page(listOf(1), 0, 0), page(listOf(1), kept, 1))) {
            assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(stream, null, 8, 8) }
            assertNull(Jbig2Decoder.decode(stream, null, 8, 8))
        }
        assertContentEquals(ByteArray(8) { -1 }, Jbig2Decoder.decodeChecked(page(listOf(1), kept, 0), null, 8, 8))
    }
}
