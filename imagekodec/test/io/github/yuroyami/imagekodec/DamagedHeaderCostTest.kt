package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import io.github.yuroyami.imagekodec.codec.MqEncoder
import io.github.yuroyami.imagekodec.codec.avif.AvifSampleTransform
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Small files whose headers ask for far more memory or time than their data can need, or for a read past the end of an array. */
class DamagedHeaderCostTest {

    /** Writes bits with the most significant one first, or the least significant one with [lsb]. */
    private class Bits(private val lsb: Boolean = false) {
        private val bytes = ArrayList<Byte>()
        private var held = 0
        private var count = 0

        fun put(value: Int, n: Int): Bits {
            for (i in 0 until n) {
                val bit = (value ushr (if (lsb) i else n - 1 - i)) and 1
                held = held or (bit shl (if (lsb) count else 7 - count))
                if (++count == 8) { bytes += held.toByte(); held = 0; count = 0 }
            }
            return this
        }

        fun bytes(): ByteArray { while (count != 0) put(0, 1); return bytes.toByteArray() }
        fun trailing(): ByteArray { put(1, 1); return bytes() }
    }

    private fun be(v: Int, n: Int) = ByteArray(n) { (v ushr (8 * (n - 1 - it))).toByte() }
    private fun full(type: String, payload: ByteArray) = HeifParts.box(type, ByteArray(4) + payload)

    // ---- JPEG 2000

    /** A codestream with no coded data: [comps] components, five levels with precincts of 2^[ppx], and [pocs] progression changes. */
    private fun j2k(side: Int, comps: Int = 1, ppx: Int = 15, layers: Int = 1, pocs: Int = 0, order: Int = 0): ByteArray {
        var o = be(0xFF4F, 2) + be(0xFF51, 2) + be(38 + 3 * comps, 2) + be(0, 2) + be(side, 4) + be(side, 4) + be(0, 8) +
            be(side, 4) + be(side, 4) + be(0, 8) + be(comps, 2)
        repeat(comps) { o += byteArrayOf(7, 1, 1) }
        o += be(0xFF52, 2) + be(18, 2) + byteArrayOf(1, order.toByte()) + be(layers, 2) + byteArrayOf(0, 5, 4, 4, 0, 1, 0) + ByteArray(5) { (ppx * 17).toByte() }
        o += be(0xFF5C, 2) + be(19, 2) + byteArrayOf(0x40) + ByteArray(16) { 64 }
        if (pocs > 0) {
            o += be(0xFF5F, 2) + be(2 + 7 * pocs, 2)
            repeat(pocs) { o += byteArrayOf(0, 0) + be(layers, 2) + byteArrayOf(33, 1, order.toByte()) }
        }
        return o + be(0xFF90, 2) + be(10, 2) + be(0, 2) + be(16, 4) + byteArrayOf(0, 1) + be(0xFF93, 2) + be(0, 2) + be(0xFFD9, 2)
    }

    @Test
    fun jpeg2000CountsTheSamplesOfEveryComponent() {
        assertEquals(1024, ImageKodec.decode(j2k(1024, comps = 3)).width)
        assertEquals(512, ImageKodec.decode(j2k(512, comps = 16)).width)
        val many = j2k(1024, comps = 16)
        val reason = "JPEG 2000: 16777216 samples in all components exceed safety limits (4194304-sample budget)"
        assertEquals(reason, ImageKodec.probe(many).unsupportedReason)
        assertEquals(reason, assertFailsWith<ImageDecodeException> { ImageKodec.decode(many) }.message)
    }

    @Test
    fun aJpeg2000TileHasNoMorePrecinctsThanItsDataCanHold() {
        withinCost("precincts of 2 by 2", argbBytes(1024, 1024)) {
            val e = assertFailsWith<ImageDecodeException> { ImageKodec.decode(j2k(1024, ppx = 1)) }
            assertTrue("precincts cannot come from 2 bytes" in e.message!!, e.message)
        }
        assertEquals(128, ImageKodec.decode(j2k(128, ppx = 1)).width)
    }

    /** The bound on the time fails if the loops do not stop: 12,000 precincts by 1,000 layers by 32 changes. */
    @Test
    fun jpeg2000PacketsPastTheEndOfTheDataAreNotWalked() {
        for (order in 0..4) for (pocs in listOf(0, 32)) {
            withinCost("progression $order with $pocs changes", argbBytes(192, 192)) {
                assertEquals(192, ImageKodec.decode(j2k(192, ppx = 1, layers = 1000, pocs = pocs, order = order)).width)
            }
        }
    }

    // ---- JBIG2

    private fun segment(number: Int, type: Int, refs: Int, body: ByteArray) =
        be(number, 4) + type.toByte() + (refs shl 5).toByte() + ByteArray(refs) { 1 } + 1.toByte() + be(body.size, 4) + body

    private fun page(side: Int) = segment(0, 48, 0, be(side, 4) + be(side, 4) + ByteArray(11))

    /** The arithmetic integers of T.88 Annex A that fit in 13 bits. */
    private fun MqEncoder.int(cx: IntArray, v: Int?) {
        var prev = 1
        fun bit(b: Int) {
            encode(cx, prev, b)
            prev = if (prev < 256) (prev shl 1) or b else ((((prev shl 1) or b) and 511) or 256)
        }
        if (v == null) { bit(1); repeat(3) { bit(0) }; return }
        bit(if (v < 0) 1 else 0)
        val a = if (v < 0) -v else v
        val classes = listOf(Triple(4, 2, 0), Triple(20, 4, 4), Triple(84, 6, 20), Triple(340, 8, 84), Triple(4436, 12, 340))
        val k = classes.indexOfFirst { a < it.first }
        repeat(k) { bit(1) }
        bit(0)
        for (i in classes[k].second - 1 downTo 0) bit(((a - classes[k].third) ushr i) and 1)
    }

    /** A page and a text region with [n] instances of one blank symbol as large as the page. */
    private fun textPage(side: Int, n: Int): ByteArray {
        val d = MqEncoder()
        val pixels = IntArray(1 shl 16)
        val dw = IntArray(512)
        val ex = IntArray(512)
        d.int(IntArray(512), side)
        d.int(dw, side)
        repeat(side * side) { d.encode(pixels, 0, 0) }
        d.int(dw, null)
        d.int(ex, 0)
        d.int(ex, 1)
        val dictionary = segment(1, 0, 0, be(0, 2) + byteArrayOf(3, -1, -3, -1, 2, -2, -2, -2) + be(1, 4) + be(1, 4) + d.finish())
        val t = MqEncoder()
        val dt = IntArray(512)
        val ds = IntArray(512)
        t.int(dt, 0)
        t.int(dt, 0)
        t.int(IntArray(512), 0)
        for (i in 1 until n) t.int(ds, 1 - side)
        t.int(ds, null)
        return page(side) + dictionary + segment(2, 6, 1, be(side, 4) + be(side, 4) + ByteArray(9) + be(0x0010, 2) + be(n, 4) + t.finish())
    }

    @Test
    fun jbig2CharactersMayNotCoverThePageWithoutEnd() {
        assertNotNull(Jbig2Decoder.decode(textPage(500, 20), null, 500, 500))
        val e = assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(textPage(500, 4000), null, 500, 500) }
        assertTrue("the regions draw more than" in e.message!!, e.message)
        var asked = 0
        Jbig2Decoder.decode(textPage(500, 60), null, 500, 500) { asked++ }
        assertTrue(asked >= 10, "the check ran $asked times in a text region of 15 million pixels")
    }

    @Test
    fun aJbig2RegionWithoutDataStopsSoon() {
        for (type in listOf(38, 42)) {
            var file = page(5000)
            repeat(12) { n ->
                file += segment(n + 1, type, 0, be(5000, 4) + be(5000, 4) + ByteArray(9) + (if (type == 38) byteArrayOf(6, 2, -1) else byteArrayOf(1)) + be(0, 2))
            }
            var asked = 0
            assertNotNull(Jbig2Decoder.decode(file, null, 5000, 5000) { asked++ })
            assertTrue(asked < 13 + 12 * 79 / 2, "the 12 regions of type $type ran $asked checks")
        }
    }

    @Test
    fun aCancellationStopsAJbig2RefinementRegion() {
        val side = 512
        val noise = Jbig2Writer.Glyph(side, side, IntArray(side * side) { (it * 40503 ushr 7) and 1 })
        val blank = Jbig2Writer.Glyph(side, side, IntArray(side * side))
        val file = Jbig2Writer.pageInfo(side, side) + Jbig2Writer.refinementRegion(1, 42, emptyList(), noise, blank, 0, 0, 0, 1, false)
        var asked = 0
        assertNotNull(Jbig2Decoder.decode(file, null, side, side) { asked++ })
        assertTrue(asked >= 2 + side / 64, "the check ran $asked times")
    }

    /** The rows that the data holds, then the colour of the page, and no noise. */
    @Test
    fun aJbig2RegionThatIsCutOffEndsInTheColourOfThePage() {
        val w = 64
        val h = 240
        var seed = 7
        val noise = Jbig2Writer.Glyph(w, h, IntArray(w * h) { seed = seed * 1103515245 + 12345; (seed ushr 16) and 1 })
        val blank = Jbig2Writer.Glyph(w, h, IntArray(w * h))
        val regions = listOf(
            Jbig2Writer.genericRegion(1, 38, noise, 0, 0, 0),
            Jbig2Writer.refinementRegion(1, 42, emptyList(), noise, blank, 0, 0, 0, 1, false),
        )
        for ((kind, region) in regions.withIndex()) {
            val whole = Jbig2Decoder.decode(Jbig2Writer.pageInfo(w, h) + region, null, w, h)!!
            for (tenth in 1..9) {
                // The header keeps the length of the whole region.
                val header = 11 + 18
                val cut = region.copyOf(header + (region.size - header) * tenth / 10)
                val rows = Jbig2Decoder.decode(Jbig2Writer.pageInfo(w, h) + cut, null, w, h)!!
                val same = (0 until h).first { y -> (0 until w / 8).any { rows[y * w / 8 + it] != whole[y * w / 8 + it] } }
                assertTrue(same >= h * tenth / 10 - 8, "region $kind cut at $tenth tenths: $same rows")
                val white = (same + 16) * w / 8
                assertTrue((white until rows.size).all { rows[it] == (-1).toByte() }, "region $kind cut at $tenth tenths: noise after row ${same + 16}")
            }
        }
    }

    @Test
    fun aJbig2HalftoneRegionFarWiderThanThePageIsRefusedFirst() {
        val patterns = segment(1, 16, 0, byteArrayOf(0, 1, 1) + be(65535, 4) + be(0, 2))
        val region = be(Int.MAX_VALUE, 4) + be(1, 4) + ByteArray(9) + be(0, 1) + be(8192, 4) + be(8192, 4) + ByteArray(12) + be(0, 2)
        withinCost("a wide halftone", 8, maxCpuMillis = 2000) {
            val e = assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(page(8) + patterns + segment(2, 22, 1, region), null, 8, 8) }
            assertEquals("JBIG2: a region 2147483647 pixels wide on a page 8 wide", e.message)
        }
    }

    /** A Huffman text region of [n] instances of the last of [codes] symbols, all with codes of 17 bits. */
    private fun huffmanText(codes: Int, n: Int): ByteArray {
        // 100,000 symbols of 0 by 1 pixels.
        val hex = "0000000100000100000025000003fffdff02fefefe000186a0000186a09681bfff7fff7fff7e4a2d544eb64bb23fffac"
        val dictionary = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        val b = Bits()
        // The code of run length 32 is 0, of 17 is 10 and of 34 is 11.
        for (i in 0 until 35) b.put(when (i) { 32 -> 1; 17, 34 -> 2; else -> 0 }, 4)
        b.put(2, 2)
        var at = 1
        while (at < codes) {
            val k = minOf(6, codes - at)
            if (k < 3) repeat(k) { b.put(2, 2) } else b.put(0, 1).put(k - 3, 2)
            at += k
        }
        while (at < 100000) { b.put(3, 2).put(127, 7); at += 138 }
        val table = b.bytes()
        val text = Bits().put(0, 11)
        for (i in 0 until n) { if (i > 0) text.put(0, 3); text.put(codes - 1, 17) }
        return page(8) + dictionary + segment(2, 6, 1, be(8, 4) + be(8, 4) + ByteArray(9) + be(0x0011, 2) + be(0, 2) + be(n, 4) + table + text.bytes())
    }

    @Test
    fun jbig2HuffmanCodesAreFoundWithoutAWalkOverTheSymbols() {
        withinCost("20,000 characters of 100,000 symbols", 64, maxCpuMillis = 5000) {
            assertNotNull(Jbig2Decoder.decodeChecked(huffmanText(100000, 20000), null, 8, 8))
        }
    }

    // ---- AVIF

    @Test
    fun anAv1TileIsDecodedOnce() {
        fun obu(type: Int, p: ByteArray) = byteArrayOf(((type shl 3) or 2).toByte(), p.size.toByte()) + p
        val sequence = obu(1, Bits().put(0, 3).put(3, 2).put(31, 5).put(15, 4).put(15, 4).put(8191, 16).put(2303, 16)
            .put(0, 6).put(0b01010, 5).trailing())
        val header = obu(3, Bits().put(0b1001000, 7).put(0, 2).put(100, 8).put(0, 4).put(0, 12).put(0, 6).trailing())
        fun tile(n: Int) = obu(4, Bits().put(1, 1).put(n, 1).put(n, 1).bytes() + 0)
        fun file(vararg tiles: Int): ByteArray {
            val pixi = full("pixi", byteArrayOf(1, 8)) to false
            val av1C = HeifParts.box("av1C", byteArrayOf(0x81.toByte(), 0x1F, 0x1C, 0)) to true
            val data = tiles.fold(sequence + header) { a, t -> a + tile(t) }
            return HeifBuilder().apply { add(1, "av01", data, listOf(HeifParts.ispe(8192, 2304), pixi, av1C)) }.build()
        }
        assertEquals("AV1: a tile group starts at tile 1, not 0", assertFailsWith<ImageDecodeException> { ImageKodec.decode(file(1)) }.message)
        assertEquals("AV1: a tile group starts at tile 0, not 1", assertFailsWith<ImageDecodeException> { ImageKodec.decode(file(0, 0, 1)) }.message)
    }

    internal fun sampleTransform(side: Int, expression: ByteArray, depth: Int, fullRange: Boolean = true): ByteArray {
        val c = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(side, side, IntArray(side * side) { -1 })))
        val pixi = full("pixi", byteArrayOf(1, depth.toByte())) to false
        return HeifBuilder().apply {
            add(1, "sato", expression, listOf(HeifParts.ispe(side, side), pixi, HeifParts.nclx(1, 13, 6, fullRange)))
            add(2, "av01", c.data, c.properties, hidden = true)
            references += Triple("dimg", 1L, longArrayOf(2))
        }.build()
    }

    @Test
    fun aSampleTransformHasTheSameDepthsInProbeAndDecode() {
        for (fullRange in listOf(true, false)) for (depth in listOf(0, 1, 7, 8, 10, 12, 16, 17, 255)) {
            val file = sampleTransform(16, byteArrayOf(2, 1, 1), depth, fullRange)
            assertEquals(depth in 8..16, ImageKodec.probe(file).isDecodable, "$depth bits")
            if (depth in 8..16) assertEquals(16, ImageKodec.decode(file).width)
            else assertFailsWith<UnsupportedImageException>("$depth bits") { ImageKodec.decode(file) }
        }
    }

    @Test
    fun aSampleTransformCanBeCancelledInEachRow() {
        var asked = 0
        ImageKodec.decode(sampleTransform(256, byteArrayOf(2, 1, 1), 8), cancellationCheck = { asked++ })
        assertTrue(asked > 256, "the check ran $asked times")
    }

    @Test
    fun powersSaturateAsRepeatedMultiplicationDoes() {
        for (bits in listOf(8, 16, 32, 64)) {
            val min = if (bits == 64) Long.MIN_VALUE else -(1L shl (bits - 1))
            val max = if (bits == 64) Long.MAX_VALUE else (1L shl (bits - 1)) - 1
            for (l in -12L..12L) for (r in -3L..70L) {
                var want = 1.0
                for (k in 0 until r) want *= l
                val got = AvifSampleTransform.pow(l, r, min, max)
                val expected = when {
                    l == 0L -> 0L
                    r < 0 -> if (l == 1L) 1L else if (l == -1L) (if (r % 2 == 0L) 1L else -1L) else 0L
                    want >= max.toDouble() -> max
                    want <= min.toDouble() -> min
                    else -> { var v = 1L; for (k in 0 until r) v *= l; v }
                }
                assertEquals(expected, got, "$l to the power $r in $bits bits")
            }
        }
        assertEquals(Long.MIN_VALUE, AvifSampleTransform.pow(-3, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun theTracksOfAFileShareOneCountOfSamples() {
        fun track(id: Int, samples: Int): ByteArray {
            val stbl = HeifParts.box("stbl", full("stsd", be(1, 4) + HeifParts.box("av01", ByteArray(78))) + full("stsz", be(1, 4) + be(samples, 4)) +
                full("stco", be(1, 4) + be(0, 4)) + full("stsc", be(1, 4) + be(1, 4) + be(samples, 4) + be(1, 4)))
            val mdia = HeifParts.box("mdia", full("mdhd", ByteArray(20)) + full("hdlr", be(0, 4) + "pict".encodeToByteArray() + ByteArray(13)) + HeifParts.box("minf", stbl))
            return HeifParts.box("trak", full("tkhd", ByteArray(8) + be(id, 4) + ByteArray(8)) + mdia)
        }
        val n = 400
        val samples = n * track(1, 0).size
        val file = HeifParts.box("ftyp", "avis".encodeToByteArray() + be(0, 4) + "avismsf1miaf".encodeToByteArray()) +
            HeifParts.box("moov", (1..n).fold(ByteArray(0)) { a, i -> a + track(i, samples) })
        withinCost("$n tracks", 0) {
            assertTrue("lists $samples samples" in assertFailsWith<ImageDecodeException> { ImageKodec.probe(file) }.message!!)
        }
    }

    internal fun alphaSequence(): ByteArray {
        val frames = List(3) { i -> KiteFrame(KiteBitmap(20, 16, IntArray(320) { (it * 40503 + i) or 0x7F000000 }), 100, 10) }
        return ImageKodec.encodeAvif(KiteAnimation(20, 16, frames, 0), HeifEncodeOptions())
    }

    @Test
    fun anAlphaTrackWithoutSamplesIsADecodeError() {
        val file = alphaSequence()
        val name = "stsz".encodeToByteArray()
        val at = (0..file.size - 4).last { i -> name.indices.all { file[i + it] == name[it] } }
        file[at + 15] = 0
        for (call in listOf<() -> Any?>({ ImageKodec.decode(file) }, { ImageKodec.decode16(file) }, { ImageKodec.decodeScaled(file, 9, 9) }, { ImageKodec.decodeAnimation(file) })) {
            assertFailsWith<ImageDecodeException> { call() }
        }
    }

    // ---- ICC, WebP and TIFF

    @Test
    fun aLookUpTableTagThatIsCutOffIsAbsent() {
        val bitmap = KiteBitmap(1, 1, intArrayOf(-0x776656))
        for (type in listOf("mft1", "mft2", "mAB ", "mBA ")) for (n in 0..60) {
            val tag = ByteArray(n)
            type.encodeToByteArray().copyInto(tag, endIndex = minOf(4, n))
            for ((i, v) in listOf(8 to 3, 9 to 3, 10 to 2)) if (i < n) tag[i] = v.toByte()
            val header = ByteArray(128)
            header[8] = 2
            be(144 + n, 4).copyInto(header, 0)
            "scnrRGB Lab ".encodeToByteArray().copyInto(header, 12)
            "acsp".encodeToByteArray().copyInto(header, 36)
            val icc = header + be(1, 4) + "A2B0".encodeToByteArray() + be(144, 4) + be(n, 4) + tag
            val png = ImageKodec.encodePng(bitmap, ImageMetadata(icc = icc))
            assertContentEquals(bitmap.argb, ImageKodec.decode(png, colorTarget = ColorTarget.Srgb()).argb, "$type of $n bytes")
        }
    }

    /** A lossless WebP of one pixel that declares [groups] groups of prefix codes and names the last one. */
    @Test
    fun webpKeepsOnlyTheGroupsThatABlockNames() {
        val groups = 65536
        val b = Bits(lsb = true)
        fun one(symbol: Int) { if (symbol < 2) b.put(1, 3).put(symbol, 1) else b.put(5, 3).put(symbol, 8) }
        b.put(0x2F, 8).put(0, 28).put(0, 1).put(0, 3).put(0, 1).put(1, 1).put(11, 4).put(1, 1).put(0, 3).put(0, 1)
        one((groups - 1) and 255)
        one((groups - 1) shr 8)
        repeat(3) { one(0) }
        repeat(groups) {
            b.put(3, 2).put(0, 2).put(1, 8)
            repeat(4) { one(0) }
        }
        val data = b.put(0, 512 - 1).bytes().let { if (it.size % 2 == 1) it + 0 else it }
        fun le(v: Int) = be(v, 4).reversedArray()
        val file = "RIFF".encodeToByteArray() + le(12 + data.size) + "WEBPVP8L".encodeToByteArray() + le(data.size) + data
        assertEquals(1, ImageKodec.decode(file).width)
    }

    /** One RGB pixel of [code] at [bits] bits a sample, with a ReferenceBlackWhite range of 0 to [white] in each channel. */
    internal fun referenced(bits: Int, code: Long, white: Long, format: Int = 1): ByteArray {
        fun le(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * it)).toByte() }
        fun entry(tag: Int, type: Int, count: Int, v: Int) = le(tag.toLong(), 2) + le(type.toLong(), 2) + le(count.toLong(), 4) + le(v.toLong(), 4)
        val size = (bits * 3 + 7) / 8
        val depths = 8 + 2 + 12 * 12 + 4
        val range = depths + 6
        val at = range + 48
        val pixel = if (bits % 8 == 0) le(code, bits / 8).let { it + it + it } else {
            Bits().apply { repeat(3) { for (i in bits - 1 downTo 0) put((code ushr i).toInt() and 1, 1) } }.bytes()
        }
        var out = "II".encodeToByteArray() + le(42, 2) + le(8, 4) + le(12, 2) +
            entry(256, 4, 1, 1) + entry(257, 4, 1, 1) + entry(258, 3, 3, depths) + entry(259, 3, 1, 1) + entry(262, 3, 1, 2) + entry(273, 4, 1, at) +
            entry(277, 3, 1, 3) + entry(278, 4, 1, 1) + entry(279, 4, 1, size) + entry(284, 3, 1, 1) + entry(339, 3, 1, format) + entry(532, 5, 6, range) + le(0, 4)
        repeat(3) { out += le(bits.toLong(), 2) }
        repeat(3) { out += le(0, 4) + le(1, 4) + le(white, 4) + le(1, 4) }
        return out + pixel
    }

    @Test
    fun referenceBlackWhiteWorksAtEveryDepth() {
        for (bits in listOf(8, 9, 10, 12, 14, 15, 16, 20, 24, 28, 31, 32)) {
            val max = (1L shl bits) - 1
            // Half of the white level is the middle, and all that lies past it is white.
            for ((code, want) in listOf(0L to 0, max / 4 to 128, max / 2 to 255, max to 255)) {
                val file = referenced(bits, code, max / 2)
                withinCost("$bits bits", 4) {
                    val got = ImageKodec.decode(file).argb[0] and 0xFF
                    assertTrue(got in want - 2..want + 2, "$bits bits, code $code: $got, not $want")
                    val wide = ImageKodec.decode16(file).samples[0].toInt() and 0xFFFF
                    assertTrue(wide in want * 257 - 514..want * 257 + 514, "$bits bits, code $code: $wide, not ${want * 257}")
                }
            }
        }
        // The range is one of codes, which a fraction is not.
        val one = 1f.toRawBits().toLong() and 0xFFFFFFFFL
        assertEquals(-1, ImageKodec.decode(referenced(32, one, 200, format = 3)).argb[0])
    }

    /** A grey page of [width] by [height] pixels in [n] blocks that all name the same [data]. */
    private fun sharedBlocks(width: Int, height: Int, n: Int, compression: Int, data: ByteArray, tile: Pair<Int, Int>?, rowsPerStrip: Int = 1): ByteArray {
        fun le(v: Int, bytes: Int) = ByteArray(bytes) { (v ushr (8 * it)).toByte() }
        fun entry(tag: Int, count: Int, v: Int) = le(tag, 2) + le(4, 2) + le(count, 4) + le(v, 4)
        val tags = if (tile != null) 10 else 9
        val offsets = 8 + 2 + tags * 12 + 4
        val counts = offsets + 4 * n
        val at = counts + 4 * n
        val first = if (n == 1) at else offsets
        val sizes = if (n == 1) data.size else counts
        val layout = if (tile != null) {
            entry(277, 1, 1) + entry(322, 1, tile.first) + entry(323, 1, tile.second) + entry(324, n, first) + entry(325, n, sizes)
        } else entry(273, n, first) + entry(277, 1, 1) + entry(278, 1, rowsPerStrip) + entry(279, n, sizes)
        return "II".encodeToByteArray() + le(42, 2) + le(8, 4) + le(tags, 2) + entry(256, 1, width) + entry(257, 1, height) + entry(258, 1, 8) +
            entry(259, 1, compression) + entry(262, 1, 1) + layout + le(0, 4) +
            (0 until n).fold(ByteArray(0)) { a, _ -> a + le(at, 4) } + (0 until n).fold(ByteArray(0)) { a, _ -> a + le(data.size, 4) } + data
    }

    @Test
    fun aTiffTileOfNoWidthOrHeightIsADecodeError() {
        for (compression in listOf(1, 5, 6, 7, 8)) for (tile in listOf(0 to 8, 8 to 0)) {
            val file = sharedBlocks(8, 8, 1, compression, byteArrayOf(0), tile)
            val reason = "TIFF: bad tile size ${tile.first}x${tile.second}"
            assertEquals(reason, assertFailsWith<ImageDecodeException>("compression $compression") { ImageKodec.decode(file) }.message)
            assertEquals(false, ImageKodec.probe(file).isDecodable)
        }
    }

    @Test
    fun tiffTilesMayNotBePaddingForTheMostPart() {
        // Each tile alone passes, and 64 of them unpack to a gigabyte.
        val file = sharedBlocks(1, 64 * 16, 64, 50000, ByteArray(600), (1 shl 20) to 16)
        val e = assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
        assertEquals("TIFF: 64 tiles of 1048576x16 for a page of 1x1024", e.message)
        assertEquals(e.message, ImageKodec.probe(file).unsupportedReason)
        // A small page in tiles of the usual size.
        val row = ByteArray(512) { if (it % 2 == 0) -127 else 90 }
        val tile = (0 until 256).fold(ByteArray(0)) { a, _ -> a + row.copyOf(4) }
        for ((width, height, n) in listOf(Triple(1, 1, 1), Triple(1, 4096, 16), Triple(300, 300, 4))) {
            val bitmap = ImageKodec.decode(sharedBlocks(width, height, n, 32773, tile, 256 to 256))
            assertEquals(width to height, bitmap.width to bitmap.height)
            assertTrue(bitmap.argb.all { it == 0xFF5A5A5A.toInt() })
        }
    }

    @Test
    fun jpegStripsTallerThanTheirRowsShareOneBudget() {
        val jpeg = ImageKodec.encodeJpeg(KiteBitmap(1024, 1024, IntArray(1 shl 20) { -1 }), JpegEncodeOptions())
        assertEquals(4, ImageKodec.decode(sharedBlocks(1024, 4, 4, 7, jpeg, null)).height)
        val file = sharedBlocks(1024, 512, 512, 7, jpeg, null)
        val e = assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
        assertTrue("the JPEG blocks hold more than" in e.message!!, e.message)
    }

    /** A progressive gray JPEG of one DC scan and [scans] AC refinement scans with no data, then [padding] bytes in comments. */
    private fun emptyScans(side: Int, scans: Int, padding: Int): ByteArray {
        fun segment(marker: Int, vararg body: Int) = byteArrayOf(-1, marker.toByte()) + be(body.size + 2, 2) + ByteArray(body.size) { body[it].toByte() }
        var o = byteArrayOf(-1, 0xD8.toByte()) + segment(0xDB, 0, *IntArray(64) { 1 }) +
            segment(0xC2, 8, side shr 8, side and 255, side shr 8, side and 255, 1, 1, 0x11, 0)
        for (kind in listOf(0x00, 0x10)) o += segment(0xC4, kind, 2, *IntArray(15), 1, 0)
        repeat(padding / 60000) { o += segment(0xFE, *IntArray(60000)) }
        o += segment(0xDA, 1, 1, 0, 0, 0, 0)
        repeat(scans) { o += segment(0xDA, 1, 1, 0, 1, 63, 0x10) }
        return o + byteArrayOf(-1, 0xD9.toByte())
    }

    @Test
    fun repackJpegDoesNotWalkEmptyScansWithoutEnd() {
        val file = emptyScans(4000, 500, 60000)
        withinCost("500 empty scans", argbBytes(4000, 4000), maxCpuMillis = 5000) {
            assertContentEquals(file, ImageKodec.repackJpeg(file))
        }
    }
}
