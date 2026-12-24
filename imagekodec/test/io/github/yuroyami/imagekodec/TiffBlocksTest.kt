package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** One page of a [tiffFile]: its [tags], all SHORT, and its [strips], with StripByteCounts left out when [counts] is null. */
internal class TiffPage(
    val tags: Map<Int, List<Int>>, val strips: List<ByteArray>, val counts: List<Int>? = strips.map { it.size },
)

/**
 * A TIFF of [pages], or a BigTIFF with [big]: each page is its directory, the values that do not fit
 * an entry, and then its strips, so the last strip of the file ends it.
 */
internal fun tiffFile(vararg pages: TiffPage, le: Boolean = true, big: Boolean = false): ByteArray {
    val out = ArrayList<Byte>()
    fun put(v: Long, n: Int) = repeat(n) { out += (v ushr (8 * if (le) it else n - 1 - it)).toByte() }
    val slot = if (big) 8 else 4
    val order = if (le) 'I' else 'M'
    out += order.code.toByte()
    out += order.code.toByte()
    put(if (big) 43 else 42, 2)
    if (big) {
        put(8, 2)
        put(0, 2)
    }
    put(4L + slot + if (big) 4 else 0, slot)
    pages.forEachIndexed { index, page ->
        // Offsets and counts are LONG, or LONG8 in a BigTIFF.
        val wide = if (big) 16 else 4
        val fields = page.tags.map { Triple(it.key, 3, it.value) } +
            listOfNotNull(Triple(273, wide, page.strips.map { it.size }), page.counts?.let { Triple(279, wide, it) })
        fun width(type: Int) = if (type == 3) 2 else slot
        val head = (if (big) 8 else 2) + fields.size * (4 + 2 * slot) + slot
        val extra = fields.sumOf { (_, type, v) -> (v.size * width(type)).let { if (it > slot) it else 0 } }
        var extraAt = out.size + head
        val data = extraAt + extra
        put(fields.size.toLong(), if (big) 8 else 2)
        val values = ArrayList<Pair<Int, List<Long>>>()
        for ((tag, type, given) in fields.sortedBy { it.first }) {
            var at = data.toLong()
            val v = if (tag == 273) page.strips.map { s -> at.also { at += s.size } } else given.map { it.toLong() }
            put(tag.toLong(), 2)
            put(type.toLong(), 2)
            put(v.size.toLong(), slot)
            if (v.size * width(type) > slot) {
                put(extraAt.toLong(), slot)
                extraAt += v.size * width(type)
                values += width(type) to v
            } else {
                for (x in v) put(x, width(type))
                put(0, slot - v.size * width(type))
            }
        }
        put(if (index == pages.lastIndex) 0 else data.toLong() + page.strips.sumOf { it.size }, slot)
        for ((n, v) in values) for (x in v) put(x, n)
        for (s in page.strips) out += s.asList()
    }
    return out.toByteArray()
}

/** The strips of a TIFF: how many rows of a subsampled image each holds, where its data ends, and BigTIFF's offsets. */
class TiffBlocksTest {

    // --- subsampled YCbCr -----------------------------------------------------------

    /**
     * A [w] by [h] YCbCr page subsampled [subH] by [subV], in strips of [rows] rows, and the pixels it
     * holds with every chroma sample repeated over its unit, as a page without subsampling.
     */
    internal class Subsampled(w: Int, h: Int, subH: Int, subV: Int, rows: Int, compression: Int = 1) {
        val file: ByteArray
        val whole: ByteArray

        init {
            val full = ByteArray(w * h * 3)
            val strips = (0 until h step rows).map { top ->
                val stripRows = minOf(rows, h - top)
                val units = ArrayList<Byte>()
                // TIFF 6.0 section 21: a strip holds whole rows of units, padded at the right and the bottom.
                for (uy in 0 until stripRows step subV) for (ux in 0 until w step subH) {
                    val cb = (ux * 3 + (top + uy) * 2 + 40).toByte()
                    val cr = (200 - ux * 2 + (top + uy) * 5).toByte()
                    for (dy in 0 until subV) for (dx in 0 until subH) {
                        val x = ux + dx
                        val y = uy + dy
                        val luma = (x * 5 + (top + y) * 7).toByte()
                        units += luma
                        if (x < w && y < stripRows) {
                            val at = ((top + y) * w + x) * 3
                            full[at] = luma
                            full[at + 1] = cb
                            full[at + 2] = cr
                        }
                    }
                    units += cb
                    units += cr
                }
                units.toByteArray().let { if (compression == 8) Zlib.compress(it) else it }
            }
            fun tags(h2: Int, v2: Int, code: Int, perStrip: Int) = mapOf(
                256 to listOf(w), 257 to listOf(h), 258 to listOf(8, 8, 8), 259 to listOf(code), 262 to listOf(6),
                277 to listOf(3), 278 to listOf(perStrip), 530 to listOf(h2, v2),
            )
            file = tiffFile(TiffPage(tags(subH, subV, compression, rows), strips))
            whole = tiffFile(TiffPage(tags(1, 1, 1, h), listOf(full)))
        }
    }

    @Test
    fun subsampledYcbcrDecodesInAnyNumberOfStrips() {
        for ((subH, subV) in listOf(1 to 1, 2 to 1, 4 to 1, 1 to 2, 2 to 2, 4 to 2, 4 to 4)) {
            // 61 rows leave every strip height a last strip shorter than the others. Strips of 1, 5 and 6
            // rows do not hold whole units, so each starts a unit of its own.
            for (rows in listOf(1, 4, 5, 6, 8, 16, 61)) for (compression in listOf(1, 8)) {
                val page = Subsampled(37, 61, subH, subV, rows, compression)
                assertContentEquals(ImageKodec.decode(page.whole).argb, ImageKodec.decode(page.file).argb,
                    "$subH x $subV, $rows rows a strip, compression $compression")
            }
        }
    }
}
