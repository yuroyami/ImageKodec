package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.codec.lzma.LzmaCodecs
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.packbits.PackBits
import io.github.yuroyami.archivekodec.codec.zstd.ZstdCodecs
import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A TIFF decodes a few rows, a strip or a row of tiles at a time (#333): the pixels are the same for each layout and
 * compression, a long strip can be cancelled (#339), and a damaged one keeps the rows before the damage (#341).
 */
class TiffBandsTest {

    private val files = TiffSamplesTest()

    /** Smooth colour with a little noise. */
    private fun picture(w: Int, h: Int): KiteBitmap {
        val random = Random(1)
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            argb(255, (x + y + random.nextInt(4)) and 255, (x * 2 + y / 2) and 255, (y * 3 + random.nextInt(3)) and 255)
        })
    }

    private fun pack(compression: Int, raw: ByteArray): ByteArray = when (compression) {
        5 -> Lzw.encode(raw)
        8 -> Zlib.compress(raw)
        32773 -> PackBits.encode(raw)
        34925 -> LzmaCodecs.XZ.compress(raw)
        50000 -> ZstdCodecs.ZSTD.compress(raw)
        else -> raw
    }

    /** Where the blocks of a file lie: [width] by [height] pixels each, in tiles or in strips. */
    private class Blocks(val width: Int, val height: Int, val tiled: Boolean)

    /** [picture] as RGB of 8 or 16 bits in [blocks], in one plane or three. [change] may damage the packed blocks. */
    private fun rgb(
        picture: KiteBitmap, compression: Int, blocks: Blocks, planar: Boolean = false, predictor: Boolean = false, wide: Boolean = false,
        littleEndian: Boolean = true, change: (Int, ByteArray) -> ByteArray = { _, b -> b },
    ): ByteArray {
        val packed = ArrayList<ByteArray>()
        val bytes = if (wide) 2 else 1
        val channels = if (planar) 1 else 3
        for (plane in 0 until if (planar) 3 else 1) for (top in 0 until picture.height step blocks.height) for (left in 0 until picture.width step blocks.width) {
            val rows = if (blocks.tiled) blocks.height else minOf(blocks.height, picture.height - top)
            val raw = ByteArray(blocks.width * rows * channels * bytes)
            var at = 0
            for (y in top until top + rows) {
                val before = IntArray(3)
                for (x in left until left + blocks.width) for (k in 0 until channels) {
                    val c = if (planar) plane else k
                    val v = if (x < picture.width && y < picture.height) (picture[x, y] ushr (16 - 8 * c)) and 255 else 0
                    // The low byte of a 16-bit sample is not the high one again, so its place shows.
                    val sample = if (wide) v * 256 + (v xor 0x5A) else v
                    val stored = if (predictor) sample - before[c] else sample
                    before[c] = sample
                    if (wide && littleEndian) raw[at++] = stored.toByte()
                    raw[at++] = (stored ushr if (wide) 8 else 0).toByte()
                    if (wide && !littleEndian) raw[at++] = stored.toByte()
                }
            }
            packed += change(packed.size, pack(compression, raw))
        }
        val shape = if (blocks.tiled) listOf(files.long(322, blocks.width.toLong()), files.long(323, blocks.height.toLong())) else listOf(files.long(278, blocks.height.toLong()))
        return files.tiff(
            listOf(
                files.long(256, picture.width.toLong()), files.long(257, picture.height.toLong()), files.short(258, 8 * bytes, 8 * bytes, 8 * bytes),
                files.short(259, compression), files.short(262, 2), files.short(277, 3), files.short(284, if (planar) 2 else 1),
                files.short(317, if (predictor) 2 else 1),
            ) + shape,
            packed, littleEndian, blocks.tiled,
        )
    }

    private val large = picture(701, 520)
    private val oneStrip = Blocks(701, 520, tiled = false)
    private val lossless = listOf(1, 5, 8, 32773, 34925, 50000)

    /** Everything that reads [file] in bands gives what the whole [picture] gives. */
    private fun assertReads(picture: KiteBitmap, file: ByteArray, label: String) {
        assertContentEquals(picture.argb, ImageKodec.decode(file).argb, label)
        assertContentEquals(picture.scaled(90, 70).argb, ImageKodec.decodeScaled(file, 90, 70).argb, "$label, scaled")
        assertContentEquals(picture.downscaledTo(50, 200).argb, ImageKodec.decodeDownscaledTo(file, 50, 200).argb, "$label, downscaled")
        for ((x, y, w, h) in listOf(listOf(0, 0, 10, 10), listOf(255, 255, 3, 3), listOf(300, 211, 200, 150), listOf(691, 510, 10, 10), listOf(0, 519, 701, 1))) {
            assertContentEquals(picture.cropped(x, y, w, h).argb, ImageKodec.decodeRegion(file, x, y, w, h).argb, "$label, region $x, $y")
        }
    }

    @Test
    fun aLongStripOfEachCompressionReadsInBands() {
        for (compression in lossless) assertReads(large, rgb(large, compression, oneStrip, predictor = compression % 2 == 0), "compression $compression")
    }

    @Test
    fun separatePlanesReadInBands() {
        for (compression in listOf(1, 5, 8, 50000)) assertReads(large, rgb(large, compression, oneStrip, planar = true, predictor = true), "compression $compression")
    }

    @Test
    fun shortStripsAndTilesReadBlockByBlock() {
        for (planar in listOf(false, true)) for (compression in listOf(5, 8)) {
            assertReads(large, rgb(large, compression, Blocks(701, 100, tiled = false), planar, predictor = true), "strips, compression $compression, planar $planar")
            assertReads(large, rgb(large, compression, Blocks(256, 128, tiled = true), planar, predictor = true), "tiles, compression $compression, planar $planar")
        }
    }

    @Test
    fun aTileLargerThanTheRestIsOneBlock() {
        for (compression in listOf(5, 8, 34925)) assertReads(large, rgb(large, compression, Blocks(720, 528, tiled = true)), "compression $compression")
    }

    @Test
    fun deepSamplesReadInBandsInBothByteOrders() {
        for (littleEndian in listOf(true, false)) {
            val file = rgb(large, 8, oneStrip, predictor = true, wide = true, littleEndian = littleEndian)
            assertReads(large, file, "little endian $littleEndian")
            val deep = ImageKodec.decode16(file)
            for (i in large.argb.indices step 997) {
                val red = (large.argb[i] ushr 16) and 255
                assertEquals(red * 256 + (red xor 0x5A), deep.samples[i * 3].toInt() and 0xFFFF, "sample $i")
            }
        }
    }

    @Test
    fun subsampledChromaReadsInBands() {
        val w = 1022
        val h = 1034
        val units = Random(5).nextBytes(w / 2 * (h / 2) * 6)
        fun file(rows: Int, compression: Int) = files.tiff(
            listOf(
                files.long(256, w.toLong()), files.long(257, h.toLong()), files.short(258, 8, 8, 8), files.short(259, compression), files.short(262, 6),
                files.short(277, 3), files.long(278, rows.toLong()), files.short(530, 2, 2),
            ),
            (0 until h step rows).map { top -> pack(compression, units.copyOfRange(top / 2 * w / 2 * 6, minOf(top + rows, h) / 2 * w / 2 * 6)) },
        )
        val expected = ImageKodec.decode(file(94, 1))
        for (compression in listOf(1, 5, 8)) {
            val file = file(h, compression)
            assertContentEquals(expected.argb, ImageKodec.decode(file).argb, "compression $compression")
            assertContentEquals(expected.cropped(101, 333, 77, 501).argb, ImageKodec.decodeRegion(file, 101, 333, 77, 501).argb, "compression $compression, region")
        }
    }

    @Test
    fun bytesBehindTheRowsOfALongStripAreIgnored() {
        for (compression in lossless.drop(1)) {
            // xz pads its data to 4 bytes, so 1 to 3 more are a cut header.
            for (extra in if (compression == 34925) listOf(300) else listOf(1, 2, 3, 300)) {
                val file = rgb(large, compression, oneStrip, change = { _, b -> b + ByteArray(extra) { (it * 37 + 1).toByte() } })
                assertContentEquals(large.argb, ImageKodec.decode(file).argb, "compression $compression, $extra bytes")
                assertContentEquals(large.scaled(90, 90).argb, ImageKodec.decodeScaled(file, 90, 90).argb, "compression $compression, $extra bytes")
            }
        }
    }

    @Test
    fun theChecksumOfALongStripIsChecked() {
        // A Deflate stream that ends with the rows, with its Adler-32 changed, then without it, then with bytes behind it.
        fun file(change: (ByteArray) -> ByteArray) = rgb(large, 8, oneStrip, change = { _, b -> change(b) })
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file { b -> b.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() } }) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeScaled(file { b -> b.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() } }, 9, 9) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file { it.copyOf(it.size - 4) }) }
        assertContentEquals(large.argb, ImageKodec.decode(file { it + 1 }).argb)
        // Five bytes more than the rows, which a damaged code can add, do not hide a wrong checksum.
        val more = Zlib.compress(ByteArray(701 * 520 * 3 + 5)).also { it[it.lastIndex] = (it.last() + 1).toByte() }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file { more }) }
        // libtiff does not look at the end of a stream that holds far more than the rows.
        val longer = Zlib.compress(ByteArray(701 * 520 * 3 + 200_000)).let { it.copyOf(it.size - 4) }
        assertEquals(argb(255, 0, 0, 0), ImageKodec.decode(file { longer })[700, 519])
    }

    @Test
    fun aLongStripOfTwoFramesIsRead() {
        val raw = ByteArray(701 * 520 * 3) { (large.argb[it / 3] ushr (16 - 8 * (it % 3))).toByte() }
        for (compression in listOf(34925, 50000)) {
            val halves = pack(compression, raw.copyOf(500_000)) + pack(compression, raw.copyOfRange(500_000, raw.size))
            assertContentEquals(large.argb, ImageKodec.decode(rgb(large, compression, oneStrip, change = { _, _ -> halves })).argb, "compression $compression")
        }
    }

    /** One strip of [picture] in each compression, the lossy and the bi-level ones too, and what it decodes to. */
    private fun strips(picture: KiteBitmap): List<Triple<Int, ByteArray, (ByteArray) -> ByteArray>> {
        val w = picture.width
        val h = picture.height
        val whole = Blocks(w, h, tiled = false)
        val colour = lossless.map { c ->
            var strip = ByteArray(0)
            rgb(picture, c, whole, change = { _, b -> b.also { strip = it } })
            Triple(c, strip) { b: ByteArray -> rgb(picture, c, whole, change = { _, _ -> b }) }
        }
        val rowBytes = (w + 7) / 8
        val black = ByteArray(rowBytes * h) { i -> (0..7).fold(0) { v, b -> v * 2 + if (picture.argb[minOf(i / rowBytes * w + i % rowBytes * 8 + b, w * h - 1)] and 0x40 != 0) 1 else 0 }.toByte() }
        val fax = listOf(2 to 0, 3 to 0, 4 to -1).map { (c, k) ->
            val strip = CcittFax.encode(black, k, CcittOptions(w, h, endOfBlock = false, blackIs1 = true, encodedByteAlign = c == 2, endOfLine = c == 3))
            Triple(c, strip) { b: ByteArray ->
                files.tiff(
                    listOf(files.long(256, w.toLong()), files.long(257, h.toLong()), files.short(258, 1), files.short(259, c), files.short(262, 0), files.short(277, 1), files.long(278, h.toLong())),
                    listOf(b),
                )
            }
        }
        val jpeg = Triple(7, ImageKodec.encodeJpeg(picture, 95)) { b: ByteArray ->
            files.tiff(
                listOf(files.long(256, w.toLong()), files.long(257, h.toLong()), files.short(258, 8, 8, 8), files.short(259, 7), files.short(262, 6), files.short(277, 3), files.long(278, h.toLong())),
                listOf(b),
            )
        }
        return colour + fax + jpeg
    }

    @Test
    fun aLongStripOfEachCompressionStopsWhenAsked() {
        class Stop : RuntimeException()
        for ((compression, strip, file) in strips(large)) {
            var calls = 0
            assertFailsWith<Stop>("compression $compression") { ImageKodec.decode(file(strip), cancellationCheck = { if (++calls == 10) throw Stop() }) }
            assertEquals(10, calls, "compression $compression")
        }
    }

    @Test
    fun aCutStripKeepsTheRowsBeforeTheCut() {
        for ((compression, strip, file) in strips(picture(301, 400))) {
            val whole = ImageKodec.decode(file(strip))
            ImageKodec.decodePartial(file(strip)).let {
                assertContentEquals(whole.argb, it.bitmap.argb, "compression $compression")
                assertNull(it.damage, "compression $compression")
                assertEquals(400, it.readableRows, "compression $compression")
            }
            for (tenth in 1..9) {
                val label = "compression $compression, cut at $tenth tenths"
                val cut = file(strip.copyOf(strip.size * tenth / 10))
                // A JPEG that ends early decodes, as it does outside a TIFF.
                if (compression != 7) assertFailsWith<ImageDecodeException>(label) { ImageKodec.decode(cut) }
                val part = ImageKodec.decodePartial(cut)
                assertNotNull(part.damage, label)
                assertTrue(part.readableRows < 400, label)
                if (compression != 7 && tenth >= 5) assertTrue(part.readableRows >= 100, "$label: ${part.readableRows} rows")
                for (y in 0 until 400) if (part.isRowReadable(y)) for (x in 0 until 301) assertEquals(whole[x, y], part.bitmap[x, y], "$label, at $x, $y")
                else if (compression != 7) assertTrue((0 until 301).all { part.bitmap[it, y] == 0 }, "$label: row $y is lost but drawn")
            }
        }
    }

    @Test
    fun aDamagedStripCostsItsOwnRows() {
        val picture = picture(64, 60)
        for (planar in listOf(false, true)) {
            // Strip 2 holds rows 20 to 29. In separate planes, strip 8 holds them in green.
            val file = rgb(picture, 5, Blocks(64, 10, tiled = false), planar, change = { i, b -> if (i == if (planar) 8 else 2) ByteArray(b.size) { -1 } else b })
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
            val part = ImageKodec.decodePartial(file)
            assertNotNull(part.damage)
            for (y in 0 until 60) {
                assertEquals(y !in 20..29, part.isRowReadable(y), "row $y, planar $planar")
                for (x in 0 until 64) assertEquals(if (y in 20..29) 0 else picture[x, y], part.bitmap[x, y], "$x, $y, planar $planar")
            }
        }
    }

    @Test
    fun aDamagedTileCostsItsOwnPixels() {
        val picture = picture(100, 60)
        val file = rgb(picture, 8, Blocks(32, 32, tiled = true), change = { i, b -> if (i == 5) ByteArray(b.size) { -1 } else b })
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
        val part = ImageKodec.decodePartial(file)
        assertEquals(32, part.readableRows)
        for (y in 0 until 60) for (x in 0 until 100) {
            assertEquals(if (y >= 32 && x in 32..63) 0 else picture[x, y], part.bitmap[x, y], "$x, $y")
        }
    }

    @Test
    fun aBlockThatIsNotThereIsLost() {
        val picture = picture(20, 30)
        val file = rgb(picture, 1, Blocks(20, 10, tiled = false))
        val part = ImageKodec.decodePartial(file.copyOf(file.size - 20 * 10 * 3 - 60 * 4))
        assertEquals(16, part.readableRows)
        assertEquals(picture[19, 15], part.bitmap[19, 15])
        assertEquals(0, part.bitmap[0, 16])
        assertEquals(0, part.bitmap[0, 20])
    }

    @Test
    fun aLongStripThatBreaksBehindItsRowsIsRead() {
        val raw = ByteArray(701 * 520 * 3) { (large.argb[it / 3] ushr (16 - 8 * (it % 3))).toByte() }
        // The rows, more bytes, and then a cut or a damaged end.
        val strip = Zlib.compress(raw + Random(3).nextBytes(40_000))
        for (cut in listOf(strip.copyOf(strip.size - 30_000), strip.copyOf().also { it.fill(-1, it.size - 200) })) {
            val file = rgb(large, 8, oneStrip, change = { _, _ -> cut })
            assertContentEquals(large.argb, ImageKodec.decode(file).argb)
            assertContentEquals(large.cropped(3, 500, 90, 20).argb, ImageKodec.decodeRegion(file, 3, 500, 90, 20).argb)
        }
    }

    @Test
    fun aDamagedByteOfAShortDeflateStripKeepsTheRowsBeforeIt() {
        val picture = picture(64, 40)
        val file = rgb(picture, 8, Blocks(64, 40, tiled = false), change = { _, b -> b.copyOf(b.size * 3 / 4) })
        val part = ImageKodec.decodePartial(file)
        assertNotNull(part.damage)
        assertTrue(part.readableRows in 15..39, "${part.readableRows} rows")
        for (y in 0 until part.readableRows) for (x in 0 until 64) assertEquals(picture[x, y], part.bitmap[x, y])
    }

    @Test
    fun noRowIsSureWhenTheChecksumIsWrong() {
        val picture = picture(301, 400)
        for (compression in listOf(8, 50000)) {
            val file = rgb(picture, compression, Blocks(301, 400, tiled = false), change = { _, b -> b.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() } })
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
            val part = ImageKodec.decodePartial(file)
            assertNotNull(part.damage, "compression $compression")
            assertEquals(0, part.readableRows, "compression $compression")
            assertContentEquals(picture.argb, part.bitmap.argb, "compression $compression")
        }
    }

    @Test
    fun noRowIsSureWhenAStripThatFailsItsCheckComesOutShort() {
        val picture = picture(301, 400)
        val raw = ByteArray(301 * 400 * 3) { (picture.argb[it / 3] ushr (16 - 8 * (it % 3))).toByte() }
        // Three bytes are missing at row 100, as damage to a match can make them.
        val short = raw.copyOf(90_300) + raw.copyOfRange(90_303, raw.size)
        val deflate = Zlib.compress(short).also { Zlib.compress(raw).copyInto(it, it.size - 4, Zlib.compress(raw).size - 4) }
        val zstd = pack(50000, short)
        val descriptor = zstd[4].toInt() and 0xFF
        val header = 5 + (if (descriptor and 0x20 != 0) 0 else 1) + (1 shl (descriptor ushr 6))
        assertTrue(descriptor ushr 6 != 0, "the frame has no content size")
        pack(50000, raw).copyInto(zstd, 0, 0, header)
        for ((compression, strip) in listOf(8 to deflate, 50000 to zstd)) {
            val file = rgb(picture, compression, Blocks(301, 400, tiled = false), change = { _, _ -> strip })
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
            val part = ImageKodec.decodePartial(file)
            assertNotNull(part.damage, "compression $compression")
            assertEquals(0, part.readableRows, "compression $compression")
            assertContentEquals(picture.argb.copyOf(301 * 100), part.bitmap.argb.copyOf(301 * 100), "compression $compression")
        }
    }

    @Test
    fun aJpegStripThatLosesARestartIntervalIsDamaged() {
        val picture = picture(96, 80)
        fun file(jpeg: ByteArray) = files.tiff(
            listOf(files.long(256, 96), files.long(257, 80), files.short(258, 8, 8, 8), files.short(259, 7), files.short(262, 6), files.short(277, 3), files.long(278, 80)),
            listOf(jpeg),
        )
        for (interval in listOf(3, 5, 6)) {
            val jpeg = ImageKodec.encodeJpeg(picture, JpegEncodeOptions { quality = 90; restartInterval = interval })
            val marker = (0 until jpeg.size - 1).first { jpeg[it] == 0xFF.toByte() && jpeg[it + 1] == 0xD3.toByte() }
            ImageKodec.decodePartial(file(jpeg)).let {
                assertNull(it.damage, "interval $interval")
                assertEquals(80, it.readableRows)
            }
            for (broken in listOf(jpeg.copyOf(marker), jpeg.copyOf(marker + 1), jpeg.copyOf().also { it[marker + 1] = 0xDB.toByte() })) {
                val part = ImageKodec.decodePartial(file(broken))
                assertNotNull(part.damage, "interval $interval")
                assertEquals(0, part.readableRows, "interval $interval")
            }
        }
    }

    @Test
    fun aFileThatDeclaresTooFewBlocksIsRefused() {
        fun file(width: Long, height: Long, depth: Int, samples: Int, tiled: Boolean, vararg layout: TiffSamplesTest.Field) = files.tiff(
            listOf(
                files.long(256, width), files.long(257, height), files.short(258, *IntArray(samples) { depth }), files.short(259, 1),
                files.short(262, 1), files.short(277, samples), files.short(284, 2),
            ) + layout,
            listOf(ByteArray(64 * 1024)), tiled = tiled,
        )
        for (file in listOf(file(1, 1 shl 20, 8, 16, false, files.long(278, 1)), file(4096, 4096, 1, 8, true, files.long(322, 16), files.long(323, 16)))) {
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
            assertFailsWith<ImageDecodeException> { ImageKodec.decodePartial(file) }
        }
    }

    @Test
    fun aJpegStripWithoutItsEndMarkerIsWhole() {
        val (_, strip, file) = strips(picture(301, 200)).last()
        val whole = ImageKodec.decode(file(strip))
        val part = ImageKodec.decodePartial(file(strip.copyOf(strip.size - 2)))
        assertNull(part.damage)
        assertEquals(200, part.readableRows)
        assertContentEquals(whole.argb, part.bitmap.argb)
    }

    @Test
    fun jpegStripsPastThePixelBudgetAreNotDecoded() {
        // Every strip of one row is the same JPEG of 1024 x 1024, so 1000 of them are far more than the budget.
        val jpeg = ImageKodec.encodeJpeg(KiteBitmap(1024, 1024, IntArray(1024 * 1024) { -1 }), 50)
        fun file(strips: Int, depth: Int): ByteArray {
            val file = files.tiff(
                listOf(files.long(256, 1024), files.long(257, strips.toLong()), files.short(258, depth, depth, depth), files.short(259, 7), files.short(262, 6), files.short(277, 3), files.long(278, 1)),
                listOf(jpeg) + List(strips - 1) { ByteArray(1) },
            )
            fun u32(at: Int) = (0..3).fold(0) { v, i -> v or ((file[at + i].toInt() and 0xFF) shl (8 * i)) }
            val directory = u32(4)
            for (entry in directory + 2 until directory + 2 + 12 * 20 step 12) {
                // Each offset and each count becomes the first one.
                val tag = u32(entry) and 0xFFFF
                if (strips > 1 && (tag == 273 || tag == 279)) for (i in 1 until strips) file.copyInto(file, u32(entry + 8) + 4 * i, u32(entry + 8), u32(entry + 8) + 4)
                if (tag == 279) break
            }
            return file
        }
        fun calls(strips: Int, depth: Int): Int {
            var calls = 0
            val part = ImageKodec.decodePartial(file(strips, depth), cancellationCheck = { calls++ })
            assertEquals(strips == 1 && depth == 8, part.damage == null)
            return calls
        }
        // On a page of 12 bits each of these strips fails, after the work.
        for (depth in listOf(8, 12)) {
            val one = calls(1, depth)
            assertTrue(one > 50, "$one calls for one strip")
            assertTrue(calls(1000, depth) < one * 500, "$one calls for one strip")
        }
    }
}
