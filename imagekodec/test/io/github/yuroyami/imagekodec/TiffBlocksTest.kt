package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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

    // --- strips with more data than their rows ----------------------------------------

    private fun compress(compression: Int, raw: ByteArray): ByteArray = when (compression) {
        5 -> Lzw.encode(raw)
        8 -> Zlib.compress(raw)
        32773 -> (raw.indices step 48).fold(ByteArray(0)) { a, i ->
            val run = raw.copyOfRange(i, minOf(i + 48, raw.size))
            a + byteArrayOf((run.size - 1).toByte()) + run
        }
        34925 -> LzmaCodecs.XZ.compress(raw)
        50000 -> ZstdCodecs.ZSTD.compress(raw)
        else -> raw
    }

    private val rgb = ByteArray(16 * 3 * 16) { (it * 5 + it / 48 * 11).toByte() }

    /** Rows [from] until [until] of [rgb], a 16-column RGB page. */
    private fun rows(from: Int, until: Int) = rgb.copyOfRange(from * 48, until * 48)

    /** The first 10 rows of [rgb] in strips of [perStrip] rows, whose data is [strips]. */
    internal fun page(compression: Int, perStrip: Int, strips: List<ByteArray>, counts: Boolean = true) =
        strips.map { compress(compression, it) }.let { data ->
            TiffPage(
                mapOf(256 to listOf(16), 257 to listOf(10), 258 to listOf(8, 8, 8), 259 to listOf(compression), 262 to listOf(2),
                    277 to listOf(3), 278 to listOf(perStrip)),
                data, if (counts) data.map { it.size } else null,
            )
        }

    internal fun paddedStrips(compression: Int) = tiffFile(page(compression, 8, listOf(rows(0, 8), rows(8, 16))))

    /** The same page in one strip of 300 rows, as RowsPerStrip says. */
    internal fun overfullStrip(compression: Int) =
        page(compression, 300, listOf(ByteArray(300 * 48) { if (it < rgb.size) rgb[it] else (it * 7).toByte() })).let { tiffFile(it) }

    /** The same page in one strip. */
    internal fun wholePage(compression: Int) = page(compression, 10, listOf(rows(0, 10)))

    private fun assertRows(file: ByteArray, label: String) {
        assertTrue(ImageKodec.probe(file).isDecodable, label)
        val bitmap = ImageKodec.decode(file)
        assertEquals(16 to 10, bitmap.width to bitmap.height, label)
        for (i in bitmap.argb.indices) {
            val expected = argb(0xFF, rgb[i * 3].toInt() and 255, rgb[i * 3 + 1].toInt() and 255, rgb[i * 3 + 2].toInt() and 255)
            assertEquals(expected, bitmap.argb[i], "$label, pixel $i")
        }
    }

    @Test
    fun dataPastTheRowsOfAStripIsIgnored() {
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) {
            assertRows(tiffFile(page(compression, 8, listOf(rows(0, 8), rows(8, 10)))), "$compression, exact")
            assertRows(paddedStrips(compression), "$compression, last strip padded to 8 rows")
            assertRows(tiffFile(page(compression, 8, listOf(rows(0, 8), rows(8, 10) + 0))), "$compression, a stray byte in the last strip")
            assertRows(tiffFile(page(compression, 10, listOf(rows(0, 10) + 0))), "$compression, a stray byte in the only strip")
            assertRows(tiffFile(page(compression, 5, listOf(rows(0, 6), rows(5, 11)))), "$compression, a row too many in every strip")
        }
    }

    @Test
    fun aStripWithFewerBytesThanItsRowsFails() {
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) {
            val short = rows(8, 10).copyOf(95)
            assertFailsWith<ImageDecodeException>("compression $compression") {
                ImageKodec.decode(tiffFile(page(compression, 8, listOf(rows(0, 8), short))))
            }
        }
    }

    @Test
    fun theOnlyStripMayHoldRowsPastTheImage() {
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) assertRows(overfullStrip(compression), "$compression")
    }

    @Test
    fun aStripThatUnpacksFarPastItsRowsIsRefusedOrStopped() {
        // 16 MiB of zeros behind the rows. In the only strip every decoder stops at the rows. Among several
        // strips xz and zstd have a limit, so that many of them cannot cost far more than the image does.
        val zeros = ByteArray(1 shl 24)
        for (compression in listOf(5, 8, 34925, 50000)) {
            assertRows(tiffFile(page(compression, 10, listOf(rows(0, 10) + zeros))), "$compression, one strip")
            val several = tiffFile(page(compression, 5, listOf(rows(0, 5) + zeros, rows(5, 10))))
            if (compression < 30000) assertRows(several, "$compression, several strips")
            else assertFailsWith<ImageDecodeException>("compression $compression") { ImageKodec.decode(several) }
        }
    }

    // --- missing byte counts ------------------------------------------------------------

    /** Zstandard strips, whose decoder has to be told where one ends, with no StripByteCounts. */
    internal fun withoutCounts() = page(50000, 4, listOf(rows(0, 4), rows(4, 8), rows(8, 10)), counts = false).let { tiffFile(it, it) }

    @Test
    fun stripsWithoutByteCountsRunToTheNextOffset() {
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) {
            val one = page(compression, 10, listOf(rows(0, 10)), counts = false)
            val several = page(compression, 4, listOf(rows(0, 4), rows(4, 8), rows(8, 10)), counts = false)
            val zero = TiffPage(one.tags, one.strips, listOf(0))
            for ((name, page) in listOf("one strip" to one, "several strips" to several, "a count of 0" to zero)) {
                assertRows(tiffFile(page), "$compression, $name")
                // A second page puts bytes that are no strip after the last one.
                assertRows(tiffFile(page, page), "$compression, $name, data after it")
            }
        }
    }

    @Test
    fun jpegAndFaxStripsWithoutByteCountsDecode() {
        for (compression in listOf(TiffCompression.Jpeg, TiffCompression.CcittG4, TiffCompression.CcittG3)) {
            val bitmap = KiteBitmap(40, 24, IntArray(40 * 24) { i -> if ((i % 40 / 8 + i / 40 / 8) % 2 == 0) gray(0) else gray(255) })
            val file = ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(compression, rowsPerStrip = 24))
            val expected = ImageKodec.decode(file)
            // The tag number 279 becomes a private one, so the count is missing and the directory follows the strip.
            val count = file.size - 4 - 12 * directoryEntries(file)
            val at = (0 until directoryEntries(file)).map { count + it * 12 }.first { file[it].toInt() == 279 - 256 && file[it + 1].toInt() == 1 }
            val renamed = file.copyOf().also { it[at] = 0; it[at + 1] = 0xFF.toByte() }
            assertContentEquals(expected.argb, ImageKodec.decode(renamed).argb, "$compression")
        }
    }

    /** The number of entries of the one directory, which ends the files [ImageKodec.encodeTiff] writes. */
    private fun directoryEntries(file: ByteArray): Int {
        val ifd = (0..3).fold(0) { v, i -> v or ((file[4 + i].toInt() and 0xFF) shl (8 * i)) }
        return (file[ifd].toInt() and 0xFF) or ((file[ifd + 1].toInt() and 0xFF) shl 8)
    }

    @Test
    fun anEmptyStripAmongSeveralFails() {
        val page = page(8, 8, listOf(rows(0, 8), rows(8, 10)))
        val e = assertFailsWith<ImageDecodeException> {
            ImageKodec.decode(tiffFile(TiffPage(page.tags, page.strips, listOf(page.strips[0].size, 0))))
        }
        assertTrue("block 1 is empty" in e.message.orEmpty(), e.message)
    }

    // --- BigTIFF --------------------------------------------------------------------------

    internal fun bigPages(le: Boolean) = tiffFile(
        page(8, 4, listOf(rows(0, 4), rows(4, 8), rows(8, 10))), page(1, 10, listOf(rows(0, 10))), le = le, big = true,
    )

    @Test
    fun bigTiffDecodesAsTiffDoes() {
        for (le in listOf(true, false)) {
            val file = bigPages(le)
            assertEquals(ImageFormat.TIFF, ImageKodec.detect(file))
            assertRows(file, "le=$le")
            val info = ImageKodec.probe(file)
            assertEquals(listOf(16, 10, 8, 2), listOf(info.width, info.height, info.bitDepth, info.pageCount))
            assertContentEquals(ImageKodec.decode(file).argb, ImageKodec.decodePage(file, 1).argb)
            assertTrue(ImageKodec.readMetadata(file).exif == null)
            for (compression in listOf(5, 32773)) {
                assertRows(tiffFile(page(compression, 8, listOf(rows(0, 8), rows(8, 10)), counts = false), le = le, big = true), "$compression, le=$le")
            }
        }
    }

    @Test
    fun theBigTiffOfTheIssueDecodes() {
        // #271's 2 x 2 gray picture, every tag a LONG.
        val tags = listOf(256 to 2, 257 to 2, 258 to 8, 259 to 1, 262 to 1, 273 to 212, 277 to 1, 278 to 2, 279 to 4)
        val file = hex("49492b00080000001000000000000000" + "0900000000000000") +
            tags.fold(ByteArray(0)) { a, (tag, v) -> a + le(tag, 2) + le(4, 2) + le(1, 8) + le(v, 8) } + le(0, 8) + hex("0055aaff")
        assertEquals(216, file.size)
        assertContentEquals(intArrayOf(gray(0), gray(85), gray(170), gray(255)), ImageKodec.decode(file).argb)
    }

    private fun le(v: Int, n: Int) = ByteArray(n) { if (it < 4) (v ushr (8 * it)).toByte() else 0 }

    @Test
    fun aDamagedBigTiffIsADecodeError() {
        val good = bigPages(le = true)
        // An offset size other than 8, the reserved word, and first directories and entry counts far past an Int.
        val damage = listOf(4 to 4, 6 to 1, 12 to 1, 15 to 0x80, 20 to 1, 23 to 0xFF)
        for ((at, value) in damage) {
            val file = good.copyOf().also { it[at] = value.toByte() }
            assertFailsWith<ImageDecodeException>("byte $at") { ImageKodec.decode(file) }
            // The probe reads the entries that are there, as it does those of a TIFF.
            if (at < 16) assertFailsWith<ImageDecodeException>("probe, byte $at") { ImageKodec.probe(file) }
        }
        // Every byte of the first directory with its high bit set, and every cut: a decode or a decode error, nothing else.
        for (at in 16 until 16 + 8 + 9 * 20 + 8) try {
            ImageKodec.decode(good.copyOf().also { it[at] = (it[at].toInt() xor 0x80).toByte() })
        } catch (_: ImageDecodeException) {
        }
        for (size in 4 until good.size) try {
            ImageKodec.decodePage(good.copyOf(size), 0)
        } catch (_: ImageDecodeException) {
        }
    }

    @Test
    fun aTileFarLargerThanTheFileIsRefused() {
        val bitmap = KiteBitmap(64, 64, IntArray(64 * 64) { gray(if (it % 3 == 0) 0 else 255) })
        for (compression in listOf(TiffCompression.CcittG4, TiffCompression.Deflate, TiffCompression.Lzw)) {
            val file = ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(compression, tileWidth = 64, tileLength = 64))
            val directory = (0..3).sumOf { (file[4 + it].toInt() and 0xFF) shl (8 * it) }
            for (i in 0 until (file[directory].toInt() and 0xFF)) {
                val at = directory + 2 + i * 12
                val tag = (file[at].toInt() and 0xFF) or ((file[at + 1].toInt() and 0xFF) shl 8)
                // 32768 in the little-endian LONG of TileWidth and TileLength.
                if (tag == 322 || tag == 323) for (k in 0..3) file[at + 8 + k] = if (k == 1) 0x80.toByte() else 0
            }
            val error = assertFailsWith<ImageDecodeException>("$compression") { ImageKodec.decode(file) }
            assertTrue("32768x32768 tile" in error.message.orEmpty(), error.message)
        }
    }

    // --- strips and tiles that share their data --------------------------------------------

    /**
     * A blank page of 64 by 300 whose strips of one row, or tiles of 16 by 16 when [tiled], all point at the data
     * of the first, which claims [claim] bytes more than it has, with that many zeros at the end of the file.
     */
    internal fun shared(compression: TiffCompression, tiled: Boolean, claim: Int = 0): ByteArray {
        val blank = KiteBitmap(64, 300, IntArray(64 * 300) { gray(255) })
        val options = if (tiled) TiffEncodeOptions(compression, tileWidth = 16, tileLength = 16) else TiffEncodeOptions(compression, rowsPerStrip = 1)
        val file = ImageKodec.encodeTiff(blank, options).let { it.copyOf(it.size + claim) }
        fun get(at: Int, n: Int) = (0 until n).fold(0) { v, i -> v or ((file[at + i].toInt() and 0xFF) shl (8 * i)) }
        val directory = get(4, 4)
        for (i in 0 until get(directory, 2)) {
            val at = directory + 2 + i * 12
            val extra = when (get(at, 2)) {
                273, 324 -> 0
                279, 325 -> claim
                else -> continue
            }
            val size = if (get(at + 2, 2) == 3) 2 else 4
            val values = get(at + 8, 4)
            val value = get(values, size) + extra
            for (k in 0 until get(at + 4, 4)) for (b in 0 until size) file[values + k * size + b] = (value ushr (8 * b)).toByte()
        }
        return file
    }

    @Test
    fun blocksThatShareTheirDataDecode() {
        for (compression in listOf(TiffCompression.None, TiffCompression.Lzw, TiffCompression.Deflate, TiffCompression.PackBits, TiffCompression.CcittG4)) {
            for (tiled in listOf(false, true)) {
                val bitmap = ImageKodec.decode(shared(compression, tiled))
                assertTrue(bitmap.argb.all { it == gray(255) }, "$compression, tiled $tiled")
            }
        }
    }

    @Test
    fun blocksThatShareMostOfTheFileAreRefused() {
        // 300 strips or 76 tiles that claim the same 4 MiB would copy 1.2 GiB or 304 MiB.
        for (tiled in listOf(false, true)) {
            val file = shared(TiffCompression.Deflate, tiled, claim = 1 shl 22)
            val error = assertFailsWith<ImageDecodeException>("tiled $tiled") { ImageKodec.decode(file) }
            assertTrue("share their data" in error.message.orEmpty(), error.message)
        }
    }
}
