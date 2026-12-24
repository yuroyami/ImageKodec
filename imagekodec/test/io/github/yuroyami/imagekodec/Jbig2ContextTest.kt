package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.Jbig2Writer.Glyph
import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * The decoder slides its context along a row and reads only the pixels that are new to it (#265). The
 * writer reads each pixel of each context on its own, as T.88 draws the templates, so a page that comes
 * back whole had the same context at every pixel.
 */
class Jbig2ContextTest {

    /** Noise with some rows repeated, for typical prediction. */
    private fun page(random: Random, w: Int, h: Int): Glyph {
        val g = Glyph(w, h, IntArray(w * h) { if (random.nextInt(5) < 2) 1 else 0 })
        for (y in 1 until h) if (random.nextInt(3) == 0) for (x in 0 until w) g.bits[y * w + x] = g.bits[(y - 1) * w + x]
        return g
    }

    private fun checkGeneric(g: Glyph, template: Int, at: IntArray, typical: Boolean) {
        val stream = Jbig2Writer.pageInfo(g.w, g.h) + Jbig2Writer.genericRegion(1, Jbig2Writer.GENERIC_REGION, g, 0, 0, Jbig2Writer.OR, template, at, typical)
        assertContentEquals(
            Jbig2Writer.packed(g), Jbig2Decoder.decodeChecked(stream, null, g.w, g.h),
            "${g.w}x${g.h}, template $template, typical $typical, adaptive pixels ${at.joinToString()}",
        )
    }

    /** The nominal adaptive pixels of each generic template, with the extended form of template 0 last. */
    private val templates = List(4) { it to Jbig2Writer.nominalAt(it) } + (0 to Jbig2Writer.EXTENDED_AT)

    @Test
    fun everyGenericTemplateAtEveryWidth() {
        val random = Random(265)
        for ((template, at) in templates) for (typical in listOf(false, true)) for (w in 1..40) checkGeneric(page(random, w, 7), template, at, typical)
    }

    /** Each adaptive pixel on its own at every place near the current pixel, and so beside or on each fixed one. */
    @Test
    fun everyAdaptivePixelAtEveryNearPlace() {
        val random = Random(266)
        for ((template, nominal) in templates) for (k in 0 until nominal.size / 2) for (dy in -4..0) for (dx in -8..8) {
            // On the current row only the pixels before this one are decoded; the places after them read 0.
            val at = nominal.copyOf().also { it[2 * k] = dx; it[2 * k + 1] = dy }
            checkGeneric(page(random, 19, 9), template, at, typical = (dx + dy) % 2 == 0)
        }
    }

    /** All adaptive pixels anywhere they can point to, on pages they reach across. */
    @Test
    fun adaptivePixelsAtFarPlaces() {
        val random = Random(267)
        for ((template, nominal) in templates) for (typical in listOf(false, true)) {
            checkGeneric(page(random, 140, 131), template, IntArray(nominal.size) { if (it % 2 == 0) -128 else -it / 2 * 9 }, typical)
            checkGeneric(page(random, 140, 131), template, IntArray(nominal.size) { if (it % 2 == 0) 127 - it else -128 }, typical)
            repeat(4) {
                val at = IntArray(nominal.size) { i -> if (i % 2 == 0) random.nextInt(-128, 128) else -random.nextInt(0, if (it < 2) 129 else 4) }
                checkGeneric(page(random, 1 + random.nextInt(160), 40), template, at, typical)
            }
            // Below and after the current pixel, where nothing is decoded.
            checkGeneric(page(random, 30, 12), template, IntArray(nominal.size) { if (it % 2 == 0) it - 2 else it % 5 }, typical)
        }
    }

    private fun checkRefinement(g: Glyph, ref: Glyph, template: Int, at: IntArray, typical: Boolean) {
        val stream = Jbig2Writer.pageInfo(g.w, g.h) +
            Jbig2Writer.genericRegion(1, Jbig2Writer.INTERMEDIATE_GENERIC_REGION, ref, 0, 0, Jbig2Writer.OR) +
            Jbig2Writer.refinementRegion(2, Jbig2Writer.REFINEMENT_REGION, listOf(1), g, ref, 0, 0, Jbig2Writer.OR, template, typical, at)
        assertContentEquals(
            Jbig2Writer.packed(g), Jbig2Decoder.decodeChecked(stream, null, g.w, g.h),
            "${g.w}x${g.h}, refinement template $template, typical $typical, adaptive pixels ${at.joinToString()}",
        )
    }

    /** [g] with a few pixels changed, and with solid parts, which typical prediction does not code. */
    private fun reference(random: Random, w: Int, h: Int): Pair<Glyph, Glyph> {
        val g = Glyph(w, h, IntArray(w * h) { if (it % w in 4..11 || random.nextInt(4) == 0) 1 else 0 })
        val ref = Glyph(w, h, g.bits.copyOf())
        repeat(w * h / 12) { random.nextInt(ref.bits.size).let { ref.bits[it] = 1 - ref.bits[it] } }
        // A solid neighbourhood of the reference gives its pixel under typical prediction, so the page has it too.
        for (y in 0 until h) for (x in 0 until w) {
            val v = ref[x, y]
            if ((-1..1).all { dy -> (-1..1).all { dx -> ref[x + dx, y + dy] == v } }) g.bits[y * w + x] = v
        }
        return g to ref
    }

    @Test
    fun everyRefinementTemplateWithItsAdaptivePixelsAnywhere() {
        val random = Random(268)
        val nominal = Jbig2Writer.NOMINAL_REFINEMENT_AT
        for (typical in listOf(false, true)) {
            for (template in 0..1) for (w in 1..24) reference(random, w, 7).let { (g, ref) -> checkRefinement(g, ref, template, nominal, typical) }
            for (dy in -3..3) for (dx in -5..5) {
                val (g, ref) = reference(random, 21, 9)
                if (dy < 0 || dy == 0 && dx < 0) checkRefinement(g, ref, 0, intArrayOf(dx, dy, -1, -1), typical)
                // The reference is whole, so its pixel may be anywhere.
                checkRefinement(g, ref, 0, intArrayOf(-1, -1, dx, dy), typical)
            }
            for (at in listOf(intArrayOf(-128, 0, 127, 127), intArrayOf(127, -128, -128, -128), intArrayOf(-60, -5, 60, 0))) {
                reference(random, 140, 131).let { (g, ref) -> checkRefinement(g, ref, 0, at, typical) }
            }
        }
    }

    /** A symbol refined to another size and place, whose reference then lies up to several pixels off, or misses it. */
    @Test
    fun refinedSymbolsAtEveryOffset() {
        val random = Random(269)
        val symbols = listOf(page(random, 9, 8))
        for (template in 0..1) for (rdy in -9..9 step 3) for (rdx in -11..11) {
            val target = page(random, 7 + random.nextInt(5), 6 + random.nextInt(5))
            val instances = listOf(Jbig2Writer.Instance(0, 2, 1, target, rdx, rdy))
            val layout = Jbig2Writer.TextLayout(refinement = template, refinementAt = intArrayOf(-2, -1, 1, -2))
            val expected = Glyph(16, 14, IntArray(16 * 14)).also { Jbig2Writer.drawText(it, instances, symbols, layout) }
            val stream = Jbig2Writer.pageInfo(16, 14) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, symbols) +
                Jbig2Writer.textRegionSegment(2, listOf(1), 16, 14, symbols, instances, layout)
            assertContentEquals(Jbig2Writer.packed(expected), Jbig2Decoder.decodeChecked(stream, null, 16, 14), "template $template, offset $rdx, $rdy")
        }
    }
}
