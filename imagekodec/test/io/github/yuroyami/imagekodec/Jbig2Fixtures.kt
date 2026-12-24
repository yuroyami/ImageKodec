package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.Jbig2Writer.Glyph
import io.github.yuroyami.imagekodec.Jbig2Writer.Instance
import io.github.yuroyami.imagekodec.Jbig2Writer.NewSymbol
import kotlin.random.Random

/** Another JBIG2 decoder that the oracle test runs on the fixtures. */
internal enum class Jbig2Reader { PDFium, Poppler, Jbig2dec }

/**
 * One JBIG2 page written by [Jbig2Writer] and the pixels it was written from. [readers] are the other
 * decoders that read the page right; a fixture says why when one is missing.
 */
internal class Jbig2Fixture(
    val name: String,
    val stream: ByteArray,
    val width: Int,
    val height: Int,
    val expected: ByteArray,
    val globals: ByteArray? = null,
    val readers: Set<Jbig2Reader> = Jbig2Reader.entries.toSet(),
)

/**
 * A page for each path of [io.github.yuroyami.imagekodec.codec.Jbig2Decoder] that no installed
 * encoder reaches (#273). The common tests decode them on every target, `Jbig2ReaderOracleTest`
 * holds them to other decoders, and `FuzzTest` damages them.
 */
internal object Jbig2Fixtures {

    private fun glyph(random: Random, w: Int, h: Int): Glyph =
        Glyph(w, h, IntArray(w * h) { if (random.nextInt(3) == 0) 1 else 0 })

    /** [g] with a few pixels turned. */
    private fun changed(random: Random, g: Glyph, pixels: Int = 4): Glyph =
        Glyph(g.w, g.h, g.bits.copyOf().also { b -> repeat(pixels) { random.nextInt(b.size).let { i -> b[i] = b[i] xor 1 } } })

    /** Each of [count] symbols once, on a grid of cells of 24 by 20 pixels, four to a row. */
    private fun grid(count: Int): List<Instance> = List(count) { Instance(it, 1 + (it % 4) * 24, 2 + (it / 4) * 20) }

    /**
     * Symbol dictionaries that hand their coding contexts on (T.88 7.4.2.1.1): the first keeps them,
     * the second and the third each start from the first's, the fourth from the second's (#204).
     * jbig2dec reports the feature as missing, and poppler 24.02 stops at the second dictionary.
     */
    fun sharedContexts(template: Int): Jbig2Fixture {
        val random = Random(204 + template)
        fun glyphs() = listOf(glyph(random, 9, 12), glyph(random, 13, 12), glyph(random, 16, 15))
        val sets = List(4) { glyphs() }
        val first = IntArray(1 shl 16)
        val used = Jbig2Writer.CONTEXTS_USED
        val kept = Jbig2Writer.CONTEXTS_RETAINED
        var stream = Jbig2Writer.pageInfo(100, 100) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, sets[0], template, kept, first)
        val second = first.copyOf()
        stream += Jbig2Writer.symbolDictionary(2, listOf(1), 3, sets[1], template, used or kept, second)
        stream += Jbig2Writer.symbolDictionary(3, listOf(1), 3, sets[2], template, used, first.copyOf())
        // Two dictionaries referred to: the last one gives the contexts.
        stream += Jbig2Writer.symbolDictionary(4, listOf(1, 2), 6, sets[3], template, used, second.copyOf())
        val symbols = sets.flatten()
        stream += Jbig2Writer.textRegionSegment(5, listOf(1, 2, 3, 4), 100, 100, symbols, grid(12))
        return Jbig2Fixture(
            "shared contexts, template $template", stream, 100, 100, Jbig2Writer.page(100, 100, symbols, grid(12)),
            readers = setOf(Jbig2Reader.PDFium),
        )
    }

    /** [sharedContexts] for the refinement contexts of two dictionaries that refine a third's symbols. */
    fun sharedRefinementContexts(): Jbig2Fixture {
        val random = Random(214)
        val known = listOf(glyph(random, 13, 12), glyph(random, 16, 12))
        fun refined() = known.map { changed(random, it) }
        val sets = listOf(refined(), refined())
        val contexts = IntArray(1 shl 16)
        var stream = Jbig2Writer.pageInfo(100, 40) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, known)
        for ((k, set) in sets.withIndex()) {
            val symbols = set.mapIndexed { i, g -> NewSymbol(g.w, g.h, listOf(Instance(i, 0, 0, target = g))) }
            val flags = if (k == 0) Jbig2Writer.CONTEXTS_RETAINED else Jbig2Writer.CONTEXTS_USED
            stream += Jbig2Writer.refinementDictionary(2 + k, if (k == 0) listOf(1) else listOf(1, 2), known + sets.take(k).flatten(), symbols, set, false, flags, contexts)
        }
        val symbols = sets.flatten()
        stream += Jbig2Writer.textRegionSegment(4, listOf(2, 3), 100, 40, symbols, grid(4))
        return Jbig2Fixture(
            "shared refinement contexts", stream, 100, 40, Jbig2Writer.page(100, 40, symbols, grid(4)),
            readers = setOf(Jbig2Reader.PDFium),
        )
    }

    /**
     * Pages whose text region has a dictionary of one symbol, which takes no bits to name (#205): a
     * grid of it, the grid with the dictionary in the global stream, one in the middle, and one refined.
     */
    fun oneSymbol(): List<Jbig2Fixture> {
        val random = Random(205)
        val symbol = listOf(glyph(random, 11, 14))
        val dictionary = Jbig2Writer.symbolDictionary(1, emptyList(), 0, symbol)
        fun fixture(name: String, instances: List<Instance>, refinement: Boolean = false, global: Boolean = false): Jbig2Fixture {
            val text = Jbig2Writer.textRegionSegment(2, listOf(1), 100, 100, symbol, instances, refinement)
            val page = Jbig2Writer.pageInfo(100, 100)
            return Jbig2Fixture(
                "one symbol, $name", if (global) page + text else page + dictionary + text, 100, 100,
                Jbig2Writer.page(100, 100, symbol, instances), if (global) dictionary else null,
            )
        }
        val grid = List(24) { Instance(0, 3 + (it % 6) * 16, 2 + (it / 6) * 23) }
        val middle = listOf(Instance(0, 44, 43))
        return listOf(
            fixture("a grid", grid),
            fixture("a grid from a global dictionary", grid, global = true),
            fixture("in the middle", middle),
            fixture("refined", grid.take(3) + Instance(0, 20, 60, target = changed(random, symbol[0])), refinement = true),
        )
    }

    val all: List<Jbig2Fixture> by lazy {
        List(4) { sharedContexts(it) } + sharedRefinementContexts() + oneSymbol()
    }
}
