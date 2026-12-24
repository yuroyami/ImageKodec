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
    fun sharedRefinementContexts(huffman: Boolean): Jbig2Fixture {
        val random = Random(214)
        val known = listOf(glyph(random, 13, 12), glyph(random, 16, 12))
        fun refined() = known.map { changed(random, it) }
        val sets = listOf(refined(), refined())
        val contexts = IntArray(1 shl 16)
        var stream = Jbig2Writer.pageInfo(100, 40) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, known)
        for ((k, set) in sets.withIndex()) {
            val symbols = set.mapIndexed { i, g -> NewSymbol(g.w, g.h, listOf(Instance(i, 0, 0, target = g))) }
            val flags = if (k == 0) Jbig2Writer.CONTEXTS_RETAINED else Jbig2Writer.CONTEXTS_USED
            stream += Jbig2Writer.refinementDictionary(2 + k, if (k == 0) listOf(1) else listOf(1, 2), known + sets.take(k).flatten(), symbols, set, huffman, flags, contexts)
        }
        val symbols = sets.flatten()
        stream += Jbig2Writer.textRegionSegment(4, listOf(2, 3), 100, 40, symbols, grid(4))
        return Jbig2Fixture(
            "shared refinement contexts${if (huffman) ", Huffman" else ""}", stream, 100, 40, Jbig2Writer.page(100, 40, symbols, grid(4)),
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
            val text = Jbig2Writer.textRegionSegment(2, listOf(1), 100, 100, symbol, instances, Jbig2Writer.TextLayout(refinement = if (refinement) 1 else null))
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

    /** A page of [w] by [h] with a few filled boxes, so that it has edges to refine and areas that typical prediction covers. */
    private fun boxes(random: Random, w: Int, h: Int): Glyph {
        val g = Glyph(w, h, IntArray(w * h))
        repeat(5) {
            val box = Glyph(8 + random.nextInt(w / 3), 6 + random.nextInt(h / 3), IntArray(0))
            Jbig2Writer.compose(g, Glyph(box.w, box.h, IntArray(box.w * box.h) { 1 }), random.nextInt(w - box.w), random.nextInt(h - box.h), Jbig2Writer.XOR)
        }
        return g
    }

    /**
     * Intermediate regions (T.88 8.2), which never reach the page themselves (#206): one alone, one
     * that a refinement region turns into another picture with OR, and two refinements in a row. The
     * page holds a picture of its own first. jbig2dec has no intermediate regions.
     */
    fun intermediateRegions(): List<Jbig2Fixture> {
        val random = Random(206)
        val page = boxes(random, 100, 100)
        val first = boxes(random, 70, 60)
        val second = changed(random, first, 40)
        val third = changed(random, second, 40)
        val before = Jbig2Writer.pageInfo(100, 100) + Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, page, 0, 0, Jbig2Writer.OR)
        val hidden = Jbig2Writer.genericRegion(2, Jbig2Writer.INTERMEDIATE_GENERIC_REGION, first, 20, 30, Jbig2Writer.OR)
        fun fixture(name: String, stream: ByteArray, shown: Glyph?): Jbig2Fixture {
            val expected = Glyph(100, 100, page.bits.copyOf())
            if (shown != null) Jbig2Writer.compose(expected, shown, 20, 30, Jbig2Writer.OR)
            return Jbig2Fixture(name, stream, 100, 100, Jbig2Writer.packed(expected), readers = setOf(Jbig2Reader.PDFium, Jbig2Reader.Poppler))
        }
        return listOf(
            fixture("an intermediate region alone", before + hidden, null),
            fixture(
                "an intermediate region refined",
                before + hidden + Jbig2Writer.refinementRegion(3, Jbig2Writer.REFINEMENT_REGION, listOf(2), second, first, 20, 30, Jbig2Writer.OR, 0, false),
                second,
            ),
            fixture(
                "an intermediate region refined twice",
                before + hidden +
                    Jbig2Writer.refinementRegion(3, Jbig2Writer.INTERMEDIATE_REFINEMENT_REGION, listOf(2), second, first, 20, 30, Jbig2Writer.OR, 1, false) +
                    Jbig2Writer.refinementRegion(4, Jbig2Writer.REFINEMENT_REGION, listOf(3), third, second, 20, 30, Jbig2Writer.OR, 0, false),
                third,
            ),
        )
    }

    /**
     * A page, then a refinement region that refers to no region, so that it refines the page
     * (T.88 7.4.7), in both templates, with and without typical prediction: the whole page, and a part
     * of it with moved adaptive pixels. The dots of the page put the context that codes the typical
     * prediction of a row to use for pixels too, or its place would not show (#207).
     *
     * jbig2dec 0.20 reads the typical prediction of template 1 in the context of another pixel, and
     * refines the top left of the page wherever the region is. poppler 24.02 draws typical prediction
     * wrong in both templates.
     */
    fun refinementRegions(): List<Jbig2Fixture> = buildList {
        for (template in 0..1) for (typical in listOf(false, true)) for (part in listOf(false, true)) {
            val random = Random(207 + template)
            val page = boxes(random, 100, 100)
            repeat(250) { random.nextInt(page.bits.size).let { i -> page.bits[i] = page.bits[i] xor 1 } }
            val x0 = if (part) 10 else 0
            val y0 = if (part) 20 else 0
            val under = Glyph(100 - 2 * x0, 100 - y0, IntArray((100 - 2 * x0) * (100 - y0)) { page[x0 + it % (100 - 2 * x0), y0 + it / (100 - 2 * x0)] })
            val refined = changed(random, under, 30)
            val at = if (part) intArrayOf(-3, -2, 4, 3) else Jbig2Writer.NOMINAL_REFINEMENT_AT
            val expected = Glyph(100, 100, page.bits.copyOf())
            Jbig2Writer.compose(expected, refined, x0, y0, Jbig2Writer.REPLACE)
            val stream = Jbig2Writer.pageInfo(100, 100) + Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, page, 0, 0, Jbig2Writer.OR) +
                Jbig2Writer.refinementRegion(2, Jbig2Writer.REFINEMENT_REGION, emptyList(), refined, under, x0, y0, Jbig2Writer.REPLACE, template, typical, at)
            val name = "a refinement of ${if (part) "a part of the page" else "the page"}, template $template${if (typical) ", typical" else ""}"
            val readers = setOfNotNull(
                Jbig2Reader.PDFium, Jbig2Reader.Poppler.takeIf { !typical }, Jbig2Reader.Jbig2dec.takeIf { !part && !(template == 1 && typical) },
            )
            add(Jbig2Fixture(name, stream, 100, 100, Jbig2Writer.packed(expected), readers = readers))
        }
    }

    /**
     * Generic regions of the extended template, with 12 adaptive pixels (T.88 Amendment 2, #320), at
     * their nominal places and at others, with and without typical prediction. No reader here knows
     * the template: they all draw noise. `jbig2-imageio` 3.0.4 of Apache PDFBox drew each as written.
     */
    fun extendedTemplate(): List<Jbig2Fixture> = buildList {
        val moved = intArrayOf(-2, 0, 5, -3, -6, -1, -1, -2, 1, -4, 2, -1, -8, 0, -4, 0, 2, -2, 7, -1, -2, -9, -3, -1)
        for (typical in listOf(false, true)) for (at in listOf(Jbig2Writer.EXTENDED_AT, moved)) {
            val page = boxes(Random(320), 90, 70)
            val stream = Jbig2Writer.pageInfo(90, 70) +
                Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, page, 0, 0, Jbig2Writer.OR, 0, at, typical)
            val name = "the extended template${if (at === moved) ", moved pixels" else ""}${if (typical) ", typical" else ""}"
            add(Jbig2Fixture(name, stream, 90, 70, Jbig2Writer.packed(page), readers = emptySet()))
        }
    }

    /**
     * Huffman dictionaries that refine and aggregate (T.88 6.5.8.2, #321): one of single refinements,
     * and three with aggregates of several instances. poppler reads them all. PDFium reads the first
     * kind and few of the second, and jbig2dec 0.20 draws the same symbol whatever its refinement
     * data holds, and stops at an aggregate with a broken symbol ID table.
     */
    fun huffmanRefinement(): List<Jbig2Fixture> {
        val random = Random(321)
        val known = listOf(glyph(random, 9, 12), glyph(random, 13, 12), glyph(random, 16, 15))
        val refined = known.map { changed(random, it) }
        // The offsets shift the reference, so the coding changes and the symbol does not.
        val symbols = refined.mapIndexed { i, g -> NewSymbol(g.w, g.h, listOf(Instance(i, 0, 0, target = g, rdx = i - 1, rdy = 2 * i - 3))) }
        val stream = Jbig2Writer.pageInfo(100, 40) + Jbig2Writer.plainDictionary(1, known) +
            Jbig2Writer.refinementDictionary(2, listOf(1), known, symbols, refined, huffman = true) +
            Jbig2Writer.textRegionSegment(3, listOf(2), 100, 40, refined, grid(3))
        return listOf(
            Jbig2Fixture(
                "a Huffman dictionary of refinements", stream, 100, 40, Jbig2Writer.page(100, 40, refined, grid(3)),
                readers = setOf(Jbig2Reader.PDFium, Jbig2Reader.Poppler),
            ),
        ) + (1..3).map { seed ->
            val f = Jbig2AggregateTest().aggregates(seed, huffman = true)
            Jbig2Fixture("a Huffman dictionary of aggregates, seed $seed", f.stream, f.width, f.height, f.expected, readers = setOf(Jbig2Reader.Poppler))
        }
    }

    val all: List<Jbig2Fixture> by lazy {
        List(4) { sharedContexts(it) } + sharedRefinementContexts(false) + sharedRefinementContexts(true) + oneSymbol() + intermediateRegions() + refinementRegions() +
            extendedTemplate() + huffmanRefinement()
    }
}
