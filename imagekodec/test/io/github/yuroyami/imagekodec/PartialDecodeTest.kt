package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ImageKodec.decodePartial] gives the readable part of a damaged PNG, GIF, BMP or WebP file (#201). */
class PartialDecodeTest {

    private val w = 40
    private val h = 30

    /** Noise, so that the pixel data of every format is long enough to cut. */
    private val picture = Random(201).let { r -> KiteBitmap(w, h, IntArray(w * h) { (0xFF shl 24) or r.nextInt(1 shl 24) }) }
    private val clear = KiteBitmap(w, h, IntArray(w * h) { picture.argb[it] xor ((it * 7 and 0xFF) shl 24) })

    /** Seven colours in runs of three, in no order, so that the file is mostly pixel data. */
    private val few = Random(7).let { r ->
        val colours = IntArray(w * h / 3) { (0xFF shl 24) or (r.nextInt(7) * 0x20140A) }
        KiteBitmap(w, h, IntArray(w * h) { colours[it / 3] })
    }

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun le32(v: Int) = le16(v) + le16(v ushr 16)

    /** A GIF of [w] by [h] pixels whose table has [entries] colours. */
    private fun gif(index: (x: Int, y: Int) -> Int, interlaced: Boolean = false, entries: Int = 4): ByteArray {
        val order = if (interlaced) listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2).flatMap { (from, step) -> (from until h step step).toList() } else (0 until h).toList()
        val data = Lzw.encode(ByteArray(w * h) { index(it % w, order[it / w]).toByte() }, LzwOptions.gif(3))
        var out = "GIF89a".encodeToByteArray() + le16(w) + le16(h) + byteArrayOf((0x80 or (entries.countTrailingZeroBits() - 1)).toByte(), 0, 0) +
            ByteArray(entries * 3) { (it * 19 + 5).toByte() } +
            byteArrayOf(0x2C) + le16(0) + le16(0) + le16(w) + le16(h) + byteArrayOf(if (interlaced) 0x40 else 0, 3)
        for (at in data.indices step 100) data.copyOfRange(at, minOf(at + 100, data.size)).let { out += byteArrayOf(it.size.toByte()) + it }
        return out + byteArrayOf(0, 0x3B)
    }

    private fun noise(x: Int, y: Int) = (x * x * 7 + y * 13 + x * y) % 11 % 4

    /** A BMP of 24 bits whose rows go down. */
    private fun topDownBmp(): ByteArray = ImageKodec.encodeBmp(picture, BmpEncodeOptions(bitsPerPixel = 24)).also { le32(-h).copyInto(it, 22) }

    private fun files(): List<Pair<String, ByteArray>> = listOf(
        "PNG" to ImageKodec.encodePng(picture),
        "PNG with alpha" to ImageKodec.encodePng(clear),
        "palette PNG" to ImageKodec.encodePng(few, PngEncodeOptions()),
        "interlaced PNG" to ImageKodec.encodePng(picture, PngEncodeOptions(interlace = true)),
        "interlaced palette PNG" to ImageKodec.encodePng(few, PngEncodeOptions(interlace = true)),
        "16-bit PNG" to ImageKodec.encodePng16(KiteBitmap16(w, h, 3, ShortArray(w * h * 3) { (it * 7919).toShort() })),
        "GIF" to gif(::noise),
        "interlaced GIF" to gif(::noise, interlaced = true),
        "24-bit BMP" to ImageKodec.encodeBmp(picture, BmpEncodeOptions(bitsPerPixel = 24)),
        "BMP that goes down" to topDownBmp(),
        "32-bit BMP" to ImageKodec.encodeBmp(clear, BmpEncodeOptions(bitsPerPixel = 32)),
        "4-bit BMP" to ImageKodec.encodeBmp(few, BmpEncodeOptions(bitsPerPixel = 4)),
        "run-length BMP" to ImageKodec.encodeBmp(few, BmpEncodeOptions(bitsPerPixel = 8, rle = true)),
        "4-bit run-length BMP" to ImageKodec.encodeBmp(few, BmpEncodeOptions(bitsPerPixel = 4, rle = true)),
        "WebP" to ImageKodec.encodeWebpLossless(picture),
        "WebP with alpha" to ImageKodec.encodeWebpLossless(clear),
        "palette WebP" to ImageKodec.encodeWebpLossless(few),
        "lossy WebP" to ImageKodec.encodeWebp(picture, 80),
        "lossy WebP with alpha" to ImageKodec.encodeWebp(clear, 80),
    )

    /** Every readable row of [part] is that of [whole], and every pixel of the others is that of [whole] or transparent. */
    private fun assertPartOf(whole: KiteBitmap, part: PartialImage, label: String) {
        assertEquals(whole.width to whole.height, part.bitmap.width to part.bitmap.height, label)
        for (y in 0 until whole.height) for (x in 0 until whole.width) {
            val got = part.bitmap[x, y]
            if (part.isRowReadable(y) || got != 0) assertEquals(whole[x, y], got, "$label: $x, $y")
        }
        assertEquals((0 until whole.height).count(part::isRowReadable), part.readableRows, label)
    }

    @Test
    fun anUndamagedFileGivesItsPixelsAndNoDamage() {
        for ((name, data) in files() + ("JPEG" to ImageKodec.encodeJpeg(picture))) {
            val part = ImageKodec.decodePartial(data)
            assertNull(part.damage, name)
            assertEquals(h, part.readableRows, name)
            assertContentEquals(ImageKodec.decode(data).argb, part.bitmap.argb, name)
        }
    }

    @Test
    fun aFileCutAnywhereKeepsItsGoodRows() {
        for ((name, data) in files()) {
            val whole = ImageKodec.decode(data)
            var before = 0
            var parts = 0
            for (size in (1..9).map { data.size * it / 10 } + (data.size - 8 until data.size)) {
                val cut = data.copyOf(size)
                val label = "$name cut to $size of ${data.size}"
                val part = try {
                    ImageKodec.decodePartial(cut)
                } catch (_: ImageDecodeException) {
                    assertFailsWith<ImageDecodeException>(label) { ImageKodec.decode(cut) }
                    assertEquals(0, parts, "$label: a shorter one was read")
                    continue
                }
                parts++
                assertPartOf(whole, part, label)
                if (part.damage == null) assertEquals(h, part.readableRows, label)
                val strict = try { ImageKodec.decode(cut) } catch (_: ImageDecodeException) { null }
                if (strict == null) assertNotNull(part.damage, label) else assertContentEquals(strict.argb, part.bitmap.argb, label)
                assertTrue(part.readableRows >= before, "$label: fewer rows than of a shorter one")
                before = part.readableRows
            }
            assertTrue(parts >= 10, "$name: $parts parts")
            // A lossy WebP loses a row of blocks of 16 rows, and the 7 rows above it that the block would change.
            assertTrue(before >= if ("lossy" in name) 9 else h - 1, "$name: $before rows of the longest part")
            val half = ImageKodec.decodePartial(data.copyOf(data.size * 7 / 10))
            assertTrue(half.bitmap.argb.count { it != 0 } > w * h / 4, "$name: too little of the picture")
        }
    }

    /** The rows that a cut leaves are the first of the data: the top of a PNG or GIF, the bottom of most BMPs. */
    @Test
    fun theReadableRowsAreThoseThatCameFirst() {
        fun readable(data: ByteArray) = ImageKodec.decodePartial(data.copyOf(data.size * 7 / 10)).let { p -> (0 until h).filter(p::isRowReadable) }
        for ((name, data) in files()) {
            val rows = readable(data)
            if ("interlaced" in name) continue
            assertTrue(rows.size in 5 until h, "$name: $rows")
            assertEquals(if ("BMP" in name && "down" !in name) (h - rows.size until h).toList() else rows.indices.toList(), rows, name)
        }
        // Three of the four passes of a GIF hold every second row.
        assertEquals((0 until h step 2).toList(), readable(gif(::noise, interlaced = true)).filter { it % 2 == 0 })
    }

    private fun animation(): ByteArray =
        ImageKodec.encodeWebp(KiteAnimation(w, h, listOf(KiteFrame(picture, 40, 4), KiteFrame(few, 40, 4)), 0L), WebpEncodeOptions(lossless = true))

    /** Four token partitions, the normal loop filter, opacity, and animations whose first frame is a part of the canvas. */
    @Test
    fun webpFilesOfOtherEncodersKeepTheirGoodRows() {
        for ((name, data) in listOf(
            "lossy" to hex(WEBP_LOSSY), "lossy with alpha" to hex(WEBP_LOSSY_ALPHA), "libvpx" to hex(WEBP_LOSSY_LIBVPX),
            "lossy animation" to hex(WEBP_LOSSY_ANIMATION), "lossless animation" to animation(),
        )) {
            val whole = ImageKodec.decode(data)
            var most = 0
            var damaged = 0
            for (size in (12..data.size step maxOf(1, data.size / 150)) + data.size) {
                val label = "$name cut to $size of ${data.size}"
                val part = try { ImageKodec.decodePartial(data.copyOf(size)) } catch (_: ImageDecodeException) { continue }
                assertPartOf(whole, part, label)
                assertTrue(part.readableRows >= most, "$label: fewer rows than of a shorter one")
                most = part.readableRows
                if (part.damage != null) damaged++
            }
            assertTrue(damaged > 3, "$name: $damaged parts")
            assertEquals(whole.height, most, name)
        }
    }

    /** A fault after the first frame is reported, and costs no row. */
    @Test
    fun aWebpAnimationCutAfterItsFirstFrameLosesNoRow() {
        val data = animation()
        val part = ImageKodec.decodePartial(data.copyOf(data.size - 4))
        assertNotNull(part.damage)
        assertEquals(part.bitmap.height, part.readableRows)
        assertContentEquals(ImageKodec.decode(data).argb, part.bitmap.argb)
    }

    /** The colours are whole, but without its opacity a pixel is not known. */
    @Test
    fun aWebpWithDamagedOpacityKeepsTheRowsAboveTheDamage() {
        val data = ImageKodec.encodeWebp(clear, WebpEncodeOptions(quality = 80, alphaFilter = WebpAlphaFilter.None))
        val at = (12 until data.size).first { data.decodeToString(it, it + 4) == "ALPH" }
        fun le(v: Int) = le32(v)
        val length = (0 until 4).fold(0) { v, i -> v or ((data[at + 4 + i].toInt() and 0xFF) shl (8 * i)) }
        val lossy = data.copyOfRange(at + 8 + length + (length and 1), data.size)
        // Ten rows and a half of plain levels in place of all.
        val levels = ByteArray(1 + 10 * w + w / 2) { if (it == 0) 0 else (clear.argb[it - 1] ushr 24).toByte() }
        val body = data.copyOfRange(12, at) + "ALPH".encodeToByteArray() + le(levels.size) + levels + ByteArray(levels.size and 1) + lossy
        val file = "RIFF".encodeToByteArray() + le(body.size + 4) + "WEBP".encodeToByteArray() + body
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
        val part = ImageKodec.decodePartial(file)
        assertNotNull(part.damage)
        assertEquals((0 until 10).toList(), (0 until h).filter(part::isRowReadable))
        assertContentEquals(ImageKodec.decode(data).argb.copyOf(10 * w), part.bitmap.argb.copyOf(10 * w))
        assertTrue(part.bitmap.argb.drop(10 * w).all { it == 0 })
    }

    private fun idat(png: ByteArray): Pair<Int, Int> {
        var at = 8
        while (true) {
            val length = (0 until 4).fold(0) { v, i -> (v shl 8) or (png[at + i].toInt() and 0xFF) }
            if (png.decodeToString(at + 4, at + 8) == "IDAT") return at + 8 to length
            at += 12 + length
        }
    }

    /** The PNG files of the issue whose pixels are all there. */
    @Test
    fun aPngWithEveryPixelLosesNone() {
        val png = ImageKodec.encodePng(picture)
        val (at, length) = idat(png)
        val raw = Zlib.decompress(png.copyOfRange(at, at + length), 1L shl 20, 0)
        val head = png.copyOf(at - 8)
        val end = png.copyOfRange(png.size - 12, png.size)
        val z = Zlib.compress(raw)
        // Noise is in stored blocks, whose last byte is a pixel. The last bits of these data only end the block.
        val coded = ImageKodec.encodePng(few)
        val (codedAt, codedLength) = idat(coded)
        val wrong = png.copyOf().also { it[at + length] = (it[at + length] + 1).toByte() }
        for ((name, data) in listOf(
            "no IEND" to png.copyOf(png.size - 12),
            "surplus bytes" to head + pngChunk("IDAT", Zlib.compress(raw + ByteArray(6))) + end,
            "a wrong checksum on good data" to wrong,
            "no end of the zlib stream" to coded.copyOf(codedAt - 8) + pngChunk("IDAT", coded.copyOfRange(codedAt, codedAt + codedLength - 5)) + end,
            "a broken chunk header" to head + pngChunk("IDAT", z) + byteArrayOf(0, 0, 0, 9, 1, 2, 3, 4),
        )) {
            assertFailsWith<ImageDecodeException>(name) { ImageKodec.decode(data) }
            val part = ImageKodec.decodePartial(data)
            assertNotNull(part.damage, name)
            assertEquals(h, part.readableRows, name)
            assertContentEquals((if ("zlib" in name) few else picture).argb, part.bitmap.argb, name)
        }
    }

    /** Only the rows before the DEFLATE block that a wrong checksum puts in doubt count as readable. */
    @Test
    fun aPngChunkWithDamagedDataIsDrawnButNotVouchedFor() {
        val png = ImageKodec.encodePng(picture)
        val (at, length) = idat(png)
        val raw = Zlib.decompress(png.copyOfRange(at, at + length), 1L shl 20, 0)
        // Stored blocks of ten rows each, a chunk for each, so a byte of one is a byte of a pixel.
        val row = raw.size / h
        var adler = 1 to 0
        for (b in raw) { val a = (adler.first + (b.toInt() and 0xFF)) % 65521; adler = a to (adler.second + a) % 65521 }
        val blocks = (0 until 3).map { i ->
            val body = raw.copyOfRange(i * 10 * row, (i + 1) * 10 * row)
            byteArrayOf(if (i == 2) 1 else 0) + le16(body.size) + le16(body.size.inv()) + body
        }
        val parts = listOf(byteArrayOf(0x78, 1) + blocks[0], blocks[1], blocks[2] + beBytes((adler.second shl 16) or adler.first))
        val head = png.copyOf(at - 8)
        val end = png.copyOfRange(png.size - 12, png.size)
        fun file(spoil: (ByteArray) -> Unit) = parts.foldIndexed(head) { i, all, p -> all + pngChunk("IDAT", p).also { if (i == 1) spoil(it) } } + end
        assertContentEquals(picture.argb, ImageKodec.decode(file { }).argb)

        val part = ImageKodec.decodePartial(file { it[it.size - 6] = (it[it.size - 6] + 1).toByte() })
        assertNotNull(part.damage)
        assertEquals((0 until 10).toList(), (0 until h).filter(part::isRowReadable))
        assertContentEquals(picture.argb.copyOf(10 * w), part.bitmap.argb.copyOf(10 * w))
        assertTrue(part.bitmap.argb.none { it == 0 }, "the rows after it are drawn")
    }

    private fun assertGoodRows(whole: KiteBitmap, data: ByteArray, label: String): PartialImage? {
        val part = try { ImageKodec.decodePartial(data) } catch (_: ImageDecodeException) { return null }
        for (y in 0 until whole.height) if (part.isRowReadable(y)) for (x in 0 until whole.width) {
            assertEquals(whole[x, y], part.bitmap[x, y], "$label: $x, $y")
        }
        if (part.damage == null) assertEquals(whole.height, part.readableRows, label)
        return part
    }

    /** A wrong length takes the chunks behind an IDAT in, and a wrong type leaves one out. Either way the data has a break in it. */
    @Test
    fun aWrongLengthOrTypeOfAnIdatVouchesForNoWrongRow() {
        for ((name, png) in listOf(
            "stored" to ImageKodec.encodePng(picture),
            "coded" to ImageKodec.encodePng(few),
            "interlaced" to ImageKodec.encodePng(picture, PngEncodeOptions(interlace = true)),
        )) {
            val (at, length) = idat(png)
            val data = png.copyOfRange(at, at + length)
            // The data in stored blocks of one row, so that the rows before the damage can be told.
            val raw = Zlib.decompress(data, 1L shl 20, 0)
            val row = if (name == "interlaced") 100 else raw.size / h
            val blocks = (0 until raw.size step row).map { from ->
                val body = raw.copyOfRange(from, minOf(from + row, raw.size))
                byteArrayOf(if (from + row >= raw.size) 1 else 0) + le16(body.size) + le16(body.size.inv()) + body
            }
            val stream = data.copyOf(2) + blocks.reduce { a, b -> a + b } + data.copyOfRange(data.size - 4, data.size)
            for ((kind, bytes) in listOf("one block" to data, "blocks" to stream)) for (tail in listOf(0, 9)) {
                val parts = (0 until bytes.size step bytes.size / 5 + 1).map { bytes.copyOfRange(it, minOf(it + bytes.size / 5 + 1, bytes.size)) }
                var file = png.copyOf(at - 8)
                val starts = parts.map { p -> file.size.also { file += pngChunk("IDAT", p) } }
                file += png.copyOfRange(png.size - 12, png.size) + ByteArray(tail) { 7 }
                val whole = ImageKodec.decode(file)
                assertNull(ImageKodec.decodePartial(file).damage)
                for ((i, start) in starts.withIndex()) for (bit in 0 until 64) {
                    val label = "$name, $kind, chunk $i, bit $bit, tail $tail"
                    val part = assertGoodRows(whole, file.copyOf().also { it[start + bit / 8] = (it[start + bit / 8].toInt() xor (1 shl bit % 8)).toByte() }, label)
                    // The chunks before the damage are whole, and so are the rows that they hold.
                    if (kind == "blocks" && name != "interlaced" && i > 1) assertTrue(assertNotNull(part, label).readableRows >= h * i / 5 - 2, label)
                }
            }
        }
    }

    /** A chunk of another kind between two IDATs breaks the format, but no data is missing, and the Adler-32 says so. */
    @Test
    fun aChunkBetweenTwoIdatsCostsNothing() {
        val png = ImageKodec.encodePng(picture)
        val (at, length) = idat(png)
        val data = png.copyOfRange(at, at + length)
        val file = png.copyOf(at - 8) + pngChunk("IDAT", data.copyOf(50)) + pngChunk("tEXt", ByteArray(5) { 65 }) +
            pngChunk("IDAT", data.copyOfRange(50, data.size)) + png.copyOfRange(png.size - 12, png.size)
        val part = ImageKodec.decodePartial(file)
        assertNull(part.damage)
        assertEquals(h, part.readableRows)
        assertContentEquals(ImageKodec.decode(file).argb, part.bitmap.argb)
    }

    /** The chunks around a lost one are whole, so nothing tells where it stood. The damage and the rows above it are right. */
    @Test
    fun aLostIdatIsADamage() {
        for ((name, png) in listOf("stored" to ImageKodec.encodePng(picture), "coded" to ImageKodec.encodePng(few))) {
            val whole = ImageKodec.decode(png)
            val (at, length) = idat(png)
            val size = length / 5 + 1
            val parts = (0 until length step size).map { png.copyOfRange(at + it, at + minOf(it + size, length)) }
            for (lost in parts.indices) {
                val chunks = parts.filterIndexed { i, _ -> i != lost }.map { pngChunk("IDAT", it) }.reduce { a, b -> a + b }
                val part = ImageKodec.decodePartial(png.copyOf(at - 8) + chunks + png.copyOfRange(png.size - 12, png.size))
                assertNotNull(part.damage, "$name, chunk $lost")
                val cut = ImageKodec.decodePartial(png.copyOf(at - 8) + pngChunk("IDAT", png.copyOfRange(at, at + lost * size)))
                for (y in 0 until h) if (cut.isRowReadable(y)) for (x in 0 until w) {
                    assertEquals(whole[x, y], part.bitmap[x, y], "$name, chunk $lost: $x, $y")
                }
            }
        }
    }

    /** Without its tRNS the picture is opaque, which looks as good as the real one, so only the damage tells. */
    @Test
    fun aDamagedTransparencyIsADamage() {
        val raw = ByteArray(h * (1 + 3 * w)) { if (it % (1 + 3 * w) == 0) 0 else (it % 7).toByte() }
        val head = PNG_SIGNATURE + pngHeader(w, h, 8, 2)
        val rest = pngChunk("IDAT", Zlib.compress(raw)) + pngChunk("IEND", ByteArray(0))
        val png = head + pngChunk("tRNS", byteArrayOf(0, 1, 0, 2, 0, 3)) + rest
        val opaque = ImageKodec.decode(head + rest)
        assertNull(ImageKodec.decodePartial(png).damage)
        assertTrue(ImageKodec.decode(png).argb.any { it ushr 24 == 0 })
        // Behind the pixel data no chunk changes the picture.
        val text = pngChunk("tEXt", ByteArray(5) { 65 }).also { it[9] = 66 }
        assertNull(ImageKodec.decodePartial(png.copyOf(png.size - 12) + text + pngChunk("IEND", ByteArray(0))).damage)
        fun flipped(at: Int, bit: Int) = png.copyOf().also { it[at] = (it[at].toInt() xor (1 shl bit)).toByte() }
        // Bit 0 and bit 5 of the type's letters keep them letters. Behind the type stand 6 bytes and the checksum.
        for (i in 4 until 18) for (bit in if (i < 8) listOf(0, 5) else (0..7).toList()) {
            val data = flipped(head.size + i, bit)
            val part = ImageKodec.decodePartial(data)
            assertNotNull(part.damage, "byte $i, bit $bit")
            assertEquals(h, part.readableRows, "byte $i, bit $bit")
            assertContentEquals(opaque.argb, part.bitmap.argb, "byte $i, bit $bit")
            // decode passes a chunk of an unknown type over and refuses a wrong checksum, as before.
            if (i < 8) assertContentEquals(opaque.argb, ImageKodec.decode(data).argb) else assertFailsWith<ImageDecodeException> { ImageKodec.decode(data) }
        }
    }

    /** The empty block of a flush, and pixels that look like the length of a block, are no pixels of the block after them. */
    @Test
    fun aFlushedStreamCutAnywhereGivesNoHeaderAsPixels() {
        val raw = ByteArray(h * (1 + 3 * w)) { if (it % (1 + 3 * w) == 0) 0 else (it * 37 + it / 9).toByte() }
        // Blocks of 118 bytes, so that the first ends 3 before its row does, and a header would complete the row.
        // Each ends in FF FF 00, which reads as a length and its complement with the first byte of the next block.
        val block = 118
        for (end in block..raw.size step block) byteArrayOf(-1, -1, 0).forEachIndexed { i, b -> if ((end - 3 + i) % (1 + 3 * w) != 0) raw[end - 3 + i] = b }
        for (flush in listOf(true, false)) {
            var stream = byteArrayOf(0x78, 1)
            for (from in 0 until raw.size step block) {
                val body = raw.copyOfRange(from, minOf(from + block, raw.size))
                val last = from + block >= raw.size
                stream += byteArrayOf(if (last) 1 else 0) + le16(body.size) + le16(body.size.inv()) + body
                if (flush && !last) stream += byteArrayOf(0, 0, 0, -1, -1)
            }
            val head = PNG_SIGNATURE + pngHeader(w, h, 8, 2)
            val end = pngChunk("IEND", ByteArray(0))
            val whole = ImageKodec.decode(head + pngChunk("IDAT", Zlib.compress(raw)) + end)
            for (size in 2..stream.size) {
                val part = assertNotNull(assertGoodRows(whole, head + pngChunk("IDAT", stream.copyOf(size)) + end, "flush $flush, cut to $size"))
                for (i in whole.argb.indices) if (part.bitmap.argb[i] != 0) assertEquals(whole.argb[i], part.bitmap.argb[i], "flush $flush, cut to $size: pixel $i")
            }
        }
    }

    @Test
    fun aColourOutsideThePaletteIsAHole() {
        // An index of 5 in a table of 4 colours, at 7, 11.
        val gif = gif({ x, y -> if (x == 7 && y == 11) 5 else noise(x, y) })
        val palette = pngChunk("PLTE", ByteArray(12) { (it * 19 + 5).toByte() })
        val raw = ByteArray(h * (w + 1)) { val x = it % (w + 1) - 1; if (x < 0) 0 else if (x == 7 && it / (w + 1) == 11) 5 else noise(x, it / (w + 1)).toByte() }
        val png = PNG_SIGNATURE + pngHeader(w, h, 8, 3) + palette + pngChunk("IDAT", Zlib.compress(raw)) + pngChunk("IEND", ByteArray(0))
        for ((name, data) in listOf("GIF" to gif, "PNG" to png)) {
            assertFailsWith<ImageDecodeException>(name) { ImageKodec.decode(data) }
            val part = ImageKodec.decodePartial(data)
            assertNotNull(part.damage, name)
            assertEquals((0 until h) - 11, (0 until h).filter(part::isRowReadable), name)
            assertEquals(listOf(11 * w + 7), part.bitmap.argb.indices.filter { part.bitmap.argb[it] == 0 }, name)
        }
    }

    @Test
    fun aHeaderThatCannotBeReadStillThrows() {
        for ((name, data) in files()) assertFailsWith<ImageDecodeException>(name) { ImageKodec.decodePartial(data.copyOf(20)) }
        val png = ImageKodec.encodePng(picture)
        assertFailsWith<ImageDecodeException> { ImageKodec.decodePartial(png.copyOf(idat(png).first - 8)) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decodePartial(ByteArray(40)) }
        // A size that the bytes cannot hold is refused as before.
        val large = PNG_SIGNATURE + pngHeader(16000, 16000, 8, 6) + pngChunk("IDAT", ByteArray(8))
        assertFailsWith<ImageDecodeException> { ImageKodec.decodePartial(large) }
    }

    @Test
    fun aRowOutsideThePictureIsRefused() {
        val part = ImageKodec.decodePartial(ImageKodec.encodePng(picture))
        for (y in listOf(-1, h, Int.MAX_VALUE)) assertFailsWith<IllegalArgumentException> { part.isRowReadable(y) }
    }

    /** Whatever [ImageKodec.decode] accepts comes out the same, and whatever it refuses is refused or reported. */
    @Test
    fun aDamagedFileIsNeverReportedWhole() {
        for ((name, data) in files()) repeat(120) { seed ->
            val random = Random(seed * 31 + name.hashCode())
            val bytes = data.copyOf()
            repeat(1 + random.nextInt(3)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            val strict = try { ImageKodec.decode(bytes) } catch (_: ImageDecodeException) { null }
            val part = try { ImageKodec.decodePartial(bytes) } catch (_: ImageDecodeException) { null }
            val label = "$name, seed $seed"
            if (strict != null) {
                assertContentEquals(strict.argb, assertNotNull(part, label).bitmap.argb, label)
            } else if (part != null) {
                assertNotNull(part.damage, label)
            }
            if (part != null && part.damage == null) assertEquals(part.bitmap.height, part.readableRows, label)
        }
    }

    @Test
    fun theCancellationCheckStopsIt() {
        class Stop : RuntimeException()
        for ((name, data) in files()) assertFailsWith<Stop>(name) { ImageKodec.decodePartial(data) { throw Stop() } }
        assertFalse(ImageKodec.decodePartial(ImageKodec.encodePng(picture).let { it.copyOf(it.size / 2) }) { }.isRowReadable(h - 1))
    }
}
