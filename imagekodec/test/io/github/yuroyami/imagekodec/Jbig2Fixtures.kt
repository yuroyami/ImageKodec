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

    /**
     * Generic regions in every template, with and without typical prediction, with their adaptive
     * pixels at the nominal places and at far ones, on a white page and, for the operators other than
     * OR, over a first region on a black one.
     */
    fun genericRegions(): List<Jbig2Fixture> = buildList {
        for (template in 0..3) for (typical in listOf(false, true)) for (moved in listOf(false, true)) {
            val random = Random(273 + template)
            val first = boxes(random, 100, 80)
            // Runs of equal rows, for typical prediction.
            val second = glyph(random, 83, 61).let { g -> Glyph(g.w, g.h, IntArray(g.w * g.h) { g[it % g.w, it / g.w / 3 * 3] }) }
            val far = intArrayOf(-20, -9, 13, -4, -5, 0, 30, -1).copyOf(if (template == 0) 8 else 2)
            val at = if (moved) far else Jbig2Writer.nominalAt(template)
            val op = 1 + (template + (if (typical) 1 else 0) + (if (moved) 2 else 0)) % 4
            val expected = Glyph(100, 80, IntArray(8000) { 1 })
            Jbig2Writer.compose(expected, first, 0, 0, Jbig2Writer.XOR)
            Jbig2Writer.compose(expected, second, 9, 11, op)
            val stream = Jbig2Writer.pageInfo(100, 80, black = true) +
                Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, first, 0, 0, Jbig2Writer.XOR, template, at, typical) +
                Jbig2Writer.genericRegion(2, Jbig2Writer.GENERIC_REGION, second, 9, 11, op, template, at, typical)
            val name = "generic template $template${if (typical) ", typical" else ""}${if (moved) ", moved pixels" else ""}"
            add(Jbig2Fixture(name, stream, 100, 80, Jbig2Writer.packed(expected)))
        }
    }

    // Three code tables of a segment of type 53, each unlike every standard one.
    private val SIGNED = Jbig2Writer.Table(intArrayOf(3, 8, -256, 2, 5, 0, 3, 7, 32, 4, 9, 160, 5, 32, -257, 5, 32, 672), false)
    private val SIGNED_OOB = Jbig2Writer.Table(intArrayOf(4, 6, -64, 2, 4, 0, 3, 6, 16, 4, 10, 80, 6, 32, -65, 6, 32, 1104, 2, 0, 0), true)
    private val SIZES = Jbig2Writer.Table(intArrayOf(2, 4, 0, 2, 8, 16, 3, 12, 272, 0, 32, -1, 4, 32, 4368), false)

    /**
     * Text regions with every reference corner, upright and transposed, with every operator, strips of
     * 1 to 8 rows, an offset between symbols and symbols refined to another size. Arithmetic, or
     * Huffman with every standard table and, [custom], tables of their own for each field.
     */
    fun textRegion(corner: Int, transposed: Boolean, huffman: Boolean, custom: Boolean = false): Jbig2Fixture {
        val n = corner + if (transposed) 4 else 0
        val random = Random(1000 + n)
        // By height, as the dictionary writer takes them.
        val symbols = List(18) { glyph(random, 6 + it % 5, 8 + it % 7) }.sortedBy { it.h }
        // Five symbols of 3 bits, a long run of unused ones and a last one of 2 bits; or short runs of unused
        // ones. Together they take every run code (7.4.3.1.7).
        val lengths = if (n % 2 == 0) List(18) { if (it < 5) 3 else if (it == 17) 2 else 0 } else List(18) { if (it % 6 == 0) 1 + it / 6 else if (it == 5) 5 else 0 }
        val used = lengths.indices.filter { lengths[it] > 0 }
        val refine = n % 4 >= 2 || custom
        val instances = List(40) { k ->
            val id = used[random.nextInt(used.size)]
            val g = symbols[id]
            // B.14 holds steps of -2 to 2 alone, and PDFium reads a Huffman step of 2 as a shift of 0 where 6.4.11 has 1.
            val most = if (huffman) 1 else 2
            val target = if (refine && k % 3 == 0) glyph(random, g.w + random.nextInt(-2, most + 1), g.h + random.nextInt(-2, most + 1)) else null
            val x = random.nextInt(100 - 14)
            val y = random.nextInt(90 - 18)
            Instance(id, x, y, target, random.nextInt(-2, 3), random.nextInt(-2, 3))
        }
        val op = n % 4
        val layout = Jbig2Writer.TextLayout(
            corner, transposed, logStrips = (n + 1) % 4, op = op, dsOffset = listOf(0, 7, -9)[n % 3], black = op == Jbig2Writer.AND || n == 7,
            refinement = if (refine) n / 4 else null, refinementAt = intArrayOf(-2, -1, 1, -1),
        )
        val pick = if (custom) 3 else 1
        val tables = when {
            !huffman -> null
            custom -> Jbig2Writer.HuffmanText(
                lengths, 3, 3, 3, 3, 3, 3, 3, 1, listOf(SIGNED, SIGNED_OOB, SIZES, SIGNED, SIGNED, SIGNED, SIGNED, SIZES),
            )
            else -> Jbig2Writer.HuffmanText(lengths, n % 2, n % 3, (n + 1) % 3, n / 2 % 2, n / 4 % 2, (n / 2 + n / 4) % 2, pick - n / 2 % 2)
        }
        var stream = Jbig2Writer.pageInfo(100, 90) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, symbols)
        for ((k, table) in tables?.custom.orEmpty().withIndex()) stream += Jbig2Writer.tableSegment(2 + k, table)
        val refs = listOf(1) + List(tables?.custom?.size ?: 0) { 2 + it }
        stream += Jbig2Writer.textRegionSegment(20, refs, 100, 90, symbols, instances, layout, tables)
        val expected = Glyph(100, 90, IntArray(9000) { if (layout.black) 1 else 0 })
        Jbig2Writer.drawText(expected, instances, symbols, layout)
        val name = "${if (custom) "custom " else ""}${if (huffman) "Huffman" else "arithmetic"} text, corner $corner${if (transposed) ", transposed" else ""}"
        // poppler 24.02 draws other pixels for symbols put together with AND. jbig2dec 0.20 reads neither
        // a refined symbol in a Huffman region nor these code tables.
        val readers = Jbig2Reader.entries - setOfNotNull(
            Jbig2Reader.Poppler.takeIf { op == Jbig2Writer.AND }, Jbig2Reader.Jbig2dec.takeIf { huffman && refine },
        )
        return Jbig2Fixture(name, stream, 100, 90, Jbig2Writer.packed(expected), readers = readers.toSet())
    }

    /** Huffman symbol dictionaries: uncompressed and MMR bitmaps, the standard tables, and custom ones. */
    fun huffmanDictionaries(): List<Jbig2Fixture> = buildList {
        for (kind in 0..3) {
            val random = Random(2000 + kind)
            val sorted = listOf(glyph(random, 5, 9), glyph(random, 9, 9), glyph(random, 8, 13), glyph(random, 17, 13), glyph(random, 19, 13))
            // Tables B.3 and B.5, and the custom ones, take steps down too.
            val symbols = if (kind == 0) sorted else listOf(sorted[4], sorted[2], sorted[3], sorted[1], sorted[0])
            val tables = when (kind) {
                0 -> Jbig2Writer.DictionaryTables()
                1 -> Jbig2Writer.DictionaryTables(1, 1)
                2 -> Jbig2Writer.DictionaryTables(1, 0)
                else -> Jbig2Writer.DictionaryTables(3, 3, 1, listOf(SIGNED, SIGNED_OOB, SIZES))
            }
            val inOrder = if (kind == 2) symbols.sortedWith(compareBy({ -it.h }, { it.w })) else symbols
            var stream = Jbig2Writer.pageInfo(100, 40)
            for ((k, table) in tables.custom.withIndex()) stream += Jbig2Writer.tableSegment(1 + k, table)
            stream += Jbig2Writer.plainDictionary(5, inOrder, tables, mmr = kind != 1, refs = tables.custom.indices.map { 1 + it }) +
                Jbig2Writer.textRegionSegment(6, listOf(5), 100, 40, inOrder, grid(5))
            // jbig2dec 0.20 refuses these code tables.
            val readers = Jbig2Reader.entries.toSet() - setOfNotNull(Jbig2Reader.Jbig2dec.takeIf { kind == 3 })
            add(Jbig2Fixture("Huffman dictionary ${listOf("B.4, B.2, MMR", "B.5, B.3", "B.5, B.2, MMR", "custom tables, MMR")[kind]}", stream, 100, 40, Jbig2Writer.page(100, 40, inOrder, grid(5)), readers = readers))
        }
    }

    /** Pattern dictionaries and halftone regions: every template and MMR, upright and turned grids, skipped cells, every operator. */
    fun halftones(): List<Jbig2Fixture> = List(6) { n ->
        val random = Random(3000 + n)
        val mmr = n >= 4
        val template = n % 4
        val patterns = List(if (n == 1) 16 else 10) { glyph(random, 6, 5) }
        val turned = n % 2 == 1
        // A turned grid starts below the region's top and runs up to the right. All but the third cross every edge.
        val grid = when {
            turned -> Jbig2Writer.Grid(15, 14, -2100, 3000, 1400, 450)
            n == 2 -> Jbig2Writer.Grid(14, 13, 0, 300, 6 * 256, 0)
            else -> Jbig2Writer.Grid(14, 13, -700, -300, 6 * 256, 128)
        }
        val values = IntArray(grid.w * grid.h) { (it % grid.w * 2 / 3 + random.nextInt(2)) % patterns.size }
        val op = listOf(Jbig2Writer.OR, Jbig2Writer.XOR, Jbig2Writer.REPLACE, Jbig2Writer.XNOR, Jbig2Writer.AND, Jbig2Writer.XOR)[n]
        val black = op == Jbig2Writer.AND || n == 3
        val stream = Jbig2Writer.pageInfo(90, 75) + Jbig2Writer.patternDictionary(1, patterns, template, mmr) +
            Jbig2Writer.halftoneRegion(2, listOf(1), 77, 61, 8, 6, grid, values, patterns, template, mmr, skip = !mmr && turned, op, black)
        val expected = Glyph(90, 75, IntArray(90 * 75))
        Jbig2Writer.compose(expected, Jbig2Writer.drawHalftone(77, 61, grid, values, patterns, op, black), 8, 6, Jbig2Writer.OR)
        // jbig2dec 0.20 fills a black halftone region with the byte 1. poppler 24.02 draws the cells that
        // cross the left edge of the region wrong.
        val readers = Jbig2Reader.entries - setOfNotNull(Jbig2Reader.Jbig2dec.takeIf { black }, Jbig2Reader.Poppler.takeIf { n != 2 })
        Jbig2Fixture("halftone $n, ${if (mmr) "MMR" else "template $template"}", stream, 90, 75, Jbig2Writer.packed(expected), readers = readers.toSet())
    }

    /** Pages of unknown height, whose stripes say how far they reach: white, and black with a last stripe that nothing is drawn on. */
    fun stripedPages(): List<Jbig2Fixture> = listOf(false, true).map { black ->
        val random = Random(4000)
        var stream = Jbig2Writer.pageInfo(90, -1, black, stripe = 30)
        val height = if (black) 100 else 90
        val expected = Glyph(90, height, IntArray(90 * height) { if (black) 1 else 0 })
        for (k in 0 until 3) {
            val stripe = boxes(random, 90, 30)
            stream += Jbig2Writer.genericRegion(2 * k + 1, Jbig2Writer.GENERIC_REGION, stripe, 0, 30 * k, Jbig2Writer.XOR) + Jbig2Writer.endOfStripe(2 * k + 2, 30 * k + 29)
            Jbig2Writer.compose(expected, stripe, 0, 30 * k, Jbig2Writer.XOR)
        }
        if (black) stream += Jbig2Writer.endOfStripe(7, 99)
        // poppler 24.02 leaves the rows of the empty stripe white, and jbig2dec 0.20 leaves them out.
        val readers = if (black) setOf(Jbig2Reader.PDFium) else Jbig2Reader.entries.toSet()
        Jbig2Fixture("a ${if (black) "black" else "white"} page of unknown height", stream, 90, height, Jbig2Writer.packed(expected), readers = readers)
    }

    val all: List<Jbig2Fixture> by lazy {
        List(4) { sharedContexts(it) } + sharedRefinementContexts(false) + sharedRefinementContexts(true) + oneSymbol() + intermediateRegions() + refinementRegions() +
            extendedTemplate() + huffmanRefinement() + genericRegions() +
            listOf(false, true).flatMap { huffman -> List(8) { textRegion(it % 4, it >= 4, huffman) } } +
            textRegion(Jbig2Writer.BOTTOM_LEFT, false, huffman = true, custom = true) + huffmanDictionaries() + halftones() + stripedPages()
    }
}
