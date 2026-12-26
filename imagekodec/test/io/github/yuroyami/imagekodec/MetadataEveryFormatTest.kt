package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.ExifDirectories
import io.github.yuroyami.imagekodec.codec.jxr.JxrContainerWriter
import io.github.yuroyami.archivekodec.checksum.Crc32
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The EXIF block, XMP packet and ICC profile through every encoder that has a place for them, read
 * back by [ImageKodec.readMetadata] (#186).
 *
 * JPEG, PNG, WebP, JPEG 2000, JPEG XL and AVIF keep each block byte for byte. A TIFF or JPEG XR
 * file takes an EXIF block apart into its own directory, so the block read back is rebuilt: its
 * EXIF, GPS and Interoperability directories hold the same values, and a block read back once
 * comes back byte for byte from then on. A GIF keeps the XMP and the profile, a BMP the profile.
 */
class MetadataEveryFormatTest {

    /** An RGB ICC profile of 3000 bytes whose header gives its size and colour space, as readers check. */
    private val icc = ByteArray(3000) { (it * 7 + 3).toByte() }.also {
        it[0] = 0; it[1] = 0; it[2] = (3000 shr 8).toByte(); it[3] = 3000.toByte()
        "RGB ".encodeToByteArray().copyInto(it, 16)
        "acsp".encodeToByteArray().copyInto(it, 36)
    }

    private val xmp = MetadataFixtures.XMP

    private val bitmap = KiteBitmap(9, 5, IntArray(45) { 0xFF000000.toInt() or (it * 0x050307) })

    private val metadata = ImageMetadata(MetadataFixtures.exif(), xmp, icc)

    /** Every entry of each directory of [exif], keyed by directory and tag, as type, count and value. */
    private fun entries(exif: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun walk(name: String, fields: List<ExifDirectories.Field>) {
            for (f in fields) {
                val sub = f.sub
                if (sub != null) {
                    walk(
                        when (f.tag) {
                            ExifDirectories.EXIF_IFD -> "exif"
                            ExifDirectories.GPS_IFD -> "gps"
                            else -> "interop"
                        },
                        sub,
                    )
                } else {
                    out["$name.${f.tag}"] = "${f.type}/${f.count}/" + f.value.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
                }
            }
        }
        walk("ifd0", assertNotNull(ExifDirectories.parseBlock(exif), "a TIFF structure"))
        return out
    }

    /**
     * Checks a block that [format] rebuilt: the same EXIF, GPS and Interoperability entries as
     * [metadata]'s, the IFD0 entries [kept] the same, and the block read back again unchanged.
     */
    private fun assertRebuilt(format: String, read: ByteArray?, kept: Set<Int>, again: (ImageMetadata) -> ByteArray) {
        val block = assertNotNull(read, "$format: the EXIF block")
        val want = entries(metadata.exif!!)
        val got = entries(block)
        assertEquals(want.filterKeys { !it.startsWith("ifd0") }, got.filterKeys { !it.startsWith("ifd0") }, "$format: the EXIF and GPS directories")
        for (tag in kept) assertEquals(want["ifd0.$tag"], got["ifd0.$tag"], "$format: IFD0 tag $tag")
        val second = ImageKodec.readMetadata(again(ImageMetadata(block, xmp, icc))).exif
        assertContentEquals(block, second, "$format: a rebuilt block comes back byte for byte")
    }

    private fun assertKept(format: String, file: ByteArray, exif: Boolean = true, xmp: Boolean = true) {
        val m = ImageKodec.readMetadata(file)
        if (exif) assertContentEquals(metadata.exif, m.exif, "$format: the EXIF block")
        if (xmp) assertEquals(this.xmp, m.xmp, "$format: the XMP packet")
        assertContentEquals(icc, m.icc, "$format: the ICC profile")
    }

    @Test
    fun formats_that_store_the_blocks_whole_keep_them_byte_for_byte() {
        assertKept("JPEG", ImageKodec.encodeJpeg(bitmap, JpegEncodeOptions(), metadata))
        assertKept("PNG", ImageKodec.encodePng(bitmap, PngEncodeOptions(), metadata))
        assertKept("WebP lossless", ImageKodec.encodeWebp(bitmap, WebpEncodeOptions(lossless = true), metadata))
        assertKept("WebP lossy", ImageKodec.encodeWebp(bitmap, WebpEncodeOptions(quality = 80), metadata))
        assertKept("JP2", ImageKodec.encodeJp2(bitmap, Jp2EncodeOptions(lossless = true), metadata))
        val jxl = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(lossless = true), metadata)
        assertKept("JPEG XL", jxl)
        assertContentEquals(bitmap.argb, ImageKodec.decode(jxl).argb, "JPEG XL: the pixels")
        // A HEIF writer turns the EXIF orientation to its irot, so the two agree here.
        assertKept("AVIF", ImageKodec.encodeAvif(bitmap, HeifEncodeOptions(lossless = true, effort = 1, orientation = Orientation.Rotate90), metadata))
    }

    @Test
    fun tiff_rebuilds_the_exif_block_and_keeps_xmp_and_icc() {
        for (options in listOf(TiffEncodeOptions(), TiffEncodeOptions(compression = TiffCompression.Lzw, tileWidth = 16, tileLength = 16))) {
            val tiff = ImageKodec.encodeTiff(bitmap, options, metadata)
            assertKept("TIFF", tiff, exif = false)
            assertRebuilt("TIFF", ImageKodec.readMetadata(tiff).exif, setOf(271, 272, 274, 282, 283, 296, 306)) {
                ImageKodec.encodeTiff(bitmap, options, it)
            }
            assertEquals(Orientation.Rotate90, ImageKodec.probe(tiff).orientation, "TIFF: the orientation joins the page")
            assertContentEquals(bitmap.argb, ImageKodec.decode(tiff).argb, "TIFF: the pixels")
        }
        val wide = KiteBitmap16(3, 2, 3, ShortArray(18) { (it * 3001).toShort() })
        val pages = ImageKodec.encodeTiff16(listOf(wide, wide), TiffEncodeOptions(), metadata)
        assertKept("TIFF 16", pages, exif = false)
        assertNotNull(ImageKodec.readMetadata(pages).exif)
        // A page that points to neither an EXIF nor a GPS directory gives no block.
        assertNull(ImageKodec.readMetadata(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), ImageMetadata(xmp = xmp))).exif)
    }

    /**
     * [tiff], a little-endian classic TIFF, as a BigTIFF in byte order [le] with the same directories:
     * the pointers to directories and strips are LONG8 or IFD8, and what they point to stays where it
     * was, 8 bytes further on. Strips hold single bytes, so they are the same in both orders.
     */
    internal fun bigTiff(tiff: ByteArray, le: Boolean): ByteArray {
        fun get(at: Int, n: Int) = (0 until n).fold(0L) { v, i -> v or ((tiff[at + i].toLong() and 0xFF) shl (8 * i)) }
        val out = ArrayList<Byte>()
        fun put(v: Long, n: Int) = repeat(n) { out += (v ushr (8 * if (le) it else n - 1 - it)).toByte() }
        repeat(2) { out += (if (le) 'I' else 'M').code.toByte() }
        put(43, 2)
        put(8, 2)
        put(0, 2)
        put(0, 8)
        for (i in 8 until tiff.size) out += tiff[i]
        fun directory(at: Int): Long {
            // The directories and values this one leads to go out first, then the directory itself.
            val entries = List(get(at, 2).toInt()) { i ->
                val p = at + 2 + 12 * i
                val tag = get(p, 2).toInt()
                val type = get(p + 2, 2).toInt()
                val count = get(p + 4, 4).toInt()
                val pointer = tag == ExifDirectories.EXIF_IFD || tag == ExifDirectories.GPS_IFD || tag == ExifDirectories.INTEROP_IFD
                val unit = when (type) { 3, 8 -> 2; 4, 5, 9, 10 -> 4; else -> 1 }
                val length = count * if (type == 5 || type == 10) 8 else unit
                val from = if (length <= 4) p + 8 else get(p + 8, 4).toInt()
                val values = List(length / unit) { get(from + it * unit, unit) }
                when {
                    pointer -> Triple(tag, if (tag == ExifDirectories.GPS_IFD) 18 else 16, 1) to (listOf(directory(values[0].toInt())) to 8)
                    tag == 273 -> Triple(tag, 16, count) to (values.map { it + 8 } to 8)
                    else -> Triple(tag, type, count) to (values to unit)
                }
            }
            val placed = entries.map { (_, value) ->
                val (values, unit) = value
                if (values.size * unit <= 8) null else out.size.toLong().also { for (v in values) put(v, unit) }
            }
            val here = out.size.toLong()
            put(entries.size.toLong(), 8)
            for ((i, e) in entries.withIndex()) {
                val (head, value) = e
                put(head.first.toLong(), 2)
                put(head.second.toLong(), 2)
                put(head.third.toLong(), 8)
                val outside = placed[i]
                if (outside != null) put(outside, 8) else {
                    for (v in value.first) put(v, value.second)
                    put(0, 8 - value.first.size * value.second)
                }
            }
            put(0, 8)
            return here
        }
        val first = directory(get(4, 4).toInt())
        for (i in 0 until 8) out[8 + i] = (first ushr (8 * if (le) i else 7 - i)).toByte()
        return out.toByteArray()
    }

    @Test
    fun a_bigtiff_gives_the_metadata_of_the_tiff_it_was_made_from() {
        val tiff = ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata)
        val want = ImageKodec.readMetadata(tiff)
        for (le in listOf(true, false)) {
            val big = bigTiff(tiff, le)
            assertContentEquals(bitmap.argb, ImageKodec.decode(big).argb, "the pixels, little endian $le")
            val got = ImageKodec.readMetadata(big)
            // The same bytes, so the block is a classic one.
            assertContentEquals(assertNotNull(want.exif), got.exif, "the EXIF block, little endian $le")
            assertEquals(xmp, got.xmp, "the XMP packet, little endian $le")
            assertContentEquals(icc, got.icc, "the ICC profile, little endian $le")
        }
    }

    @Test
    fun jpeg_xr_rebuilds_the_exif_block_and_keeps_xmp_and_icc() {
        val jxr = ImageKodec.encodeJxr(bitmap, JxrEncodeOptions(lossless = true), metadata)
        assertKept("JPEG XR", jxr, exif = false)
        assertRebuilt("JPEG XR", ImageKodec.readMetadata(jxr).exif, JxrContainerWriter.TEXT_TAGS + 274) {
            ImageKodec.encodeJxr(bitmap, JxrEncodeOptions(lossless = true), it)
        }
    }

    @Test
    fun gif_keeps_xmp_and_icc_and_its_pixels() {
        val plain = ImageKodec.encodeGif(bitmap)
        val gif = ImageKodec.encodeGif(bitmap, metadata = metadata)
        assertKept("GIF", gif, exif = false)
        assertNull(ImageKodec.readMetadata(gif).exif)
        assertContentEquals(ImageKodec.decode(plain).argb, ImageKodec.decode(gif).argb)
        assertContentEquals(plain, ImageKodec.encodeGif(bitmap, metadata = ImageMetadata()), "no metadata, the same bytes")
        val animation = KiteAnimation(9, 5, listOf(KiteFrame(bitmap, 100, 10), KiteFrame(bitmap.flippedHorizontal(), 100, 10)), loopCount = 0)
        val animated = ImageKodec.encodeGif(animation, metadata = metadata)
        assertKept("animated GIF", animated, exif = false)
        assertEquals(2, ImageKodec.decodeAnimation(animated).frames.size)
    }

    @Test
    fun bmp_keeps_the_profile_at_every_depth() {
        val few = KiteBitmap(9, 5, IntArray(45) { if ((it / 3) % 2 == 0) 0xFF102030.toInt() else 0xFFF0E0D0.toInt() })
        val cases = listOf(
            bitmap to BmpEncodeOptions(),
            KiteBitmap(9, 5, IntArray(45) { (it * 5 shl 24) or 0x405060 }) to BmpEncodeOptions(),
            few to BmpEncodeOptions(bitsPerPixel = 1),
            few to BmpEncodeOptions(bitsPerPixel = 4, rle = true),
            few to BmpEncodeOptions(bitsPerPixel = 8, rle = true),
            bitmap to BmpEncodeOptions(bitsPerPixel = 16),
        )
        for ((b, options) in cases) {
            val plain = ImageKodec.encodeBmp(b, options)
            val bmp = ImageKodec.encodeBmp(b, options, metadata)
            val m = ImageKodec.readMetadata(bmp)
            assertContentEquals(icc, m.icc, "$options: the profile")
            assertNull(m.exif)
            assertNull(m.xmp)
            assertContentEquals(ImageKodec.decode(plain).argb, ImageKodec.decode(bmp).argb, "$options: the pixels")
            assertContentEquals(plain, ImageKodec.encodeBmp(b, options, ImageMetadata()), "$options: no profile, the same bytes")
        }
    }

    @Test
    fun jpeg_xl_reads_brotli_compressed_boxes() {
        val codestream = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(lossless = true))
        fun box(type: String, body: ByteArray): ByteArray {
            val n = 8 + body.size
            return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + type.encodeToByteArray() + body
        }
        val compressed = Base64.decode(BROTLI_XMP_STREAM)
        val file = box("JXL ", byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A)) +
            box("ftyp", "jxl ".encodeToByteArray() + ByteArray(4) + "jxl ".encodeToByteArray()) +
            box("brob", "xml ".encodeToByteArray() + compressed) +
            box("brob", "Exif".encodeToByteArray() + byteArrayOf(1, 2, 3)) +
            box("jxlc", codestream)
        val m = ImageKodec.readMetadata(file)
        val text = assertNotNull(m.xmp)
        assertEquals(BROTLI_XMP_CRC, Crc32().also { it.update(text.encodeToByteArray()) }.value())
        assertNull(m.exif, "a damaged compressed box is left out")
        assertContentEquals(bitmap.argb, ImageKodec.decode(file).argb)
    }

    /** The encoder writes metadata that Brotli makes smaller as `brob` boxes, unless it is told not to (#342). */
    @Test
    fun jpeg_xl_writes_compressed_boxes() {
        fun ByteArray.holds(type: String) = decodeToString().contains(type)
        val padded = ImageMetadata { exif = MetadataFixtures.exif() + ByteArray(400); xmp = MetadataFixtures.XMP.trimEnd() + " ".repeat(2000) }
        val small = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(), padded)
        val plain = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions { compressMetadata = false }, padded)
        assertTrue(small.size < plain.size - 2000, "${small.size} and ${plain.size} bytes")
        assertTrue(small.holds("brobExif") && small.holds("brobxml "))
        assertFalse(plain.holds("brob"))
        for (file in listOf(small, plain)) {
            val m = ImageKodec.readMetadata(file)
            assertContentEquals(padded.exif, m.exif)
            assertEquals(padded.xmp, m.xmp)
        }
        // Nothing is gained on a packet this short.
        val short = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(), ImageMetadata { xmp = "<x/>" })
        assertFalse(short.holds("brob"))
        assertEquals("<x/>", ImageKodec.readMetadata(short).xmp)
    }

    /** An XMP packet padded with spaces to 8 MiB, which libbrotlienc writes in 33 bytes: more than 250,000:1 (#302). */
    @Test
    fun jpeg_xl_reads_a_box_of_any_ratio() {
        val compressed = Base64.decode("n///f/iNlKrbowbh8cHTLzptcGqWzwqBinDvKLbe/xEA")
        val codestream = ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(lossless = true))
        val file = byteArrayOf(0, 0, 0, 12) + "JXL ".encodeToByteArray() + byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A) +
            byteArrayOf(0, 0, 0, 20) + "ftypjxl ".encodeToByteArray() + ByteArray(4) + "jxl ".encodeToByteArray() +
            byteArrayOf(0, 0, 0, (12 + compressed.size).toByte()) + "brobxml ".encodeToByteArray() + compressed +
            byteArrayOf(0, 0, 0, 0) + "jxlc".encodeToByteArray() + codestream
        val xmp = assertNotNull(ImageKodec.readMetadata(file).xmp)
        assertEquals(8 shl 20, xmp.length)
        assertEquals("<x:xmpmeta/>", xmp.trimEnd())
    }

    /**
     * The 16 MB for unpacked boxes count for the file: each of these boxes took 16 MB of its own, so a file of
     * 26 KB with 1,000 of them kept the reader busy for 40 seconds. A small box after them shows what is left of the budget.
     */
    @Test
    fun jpeg_xl_boxes_share_one_budget() {
        fun box(type: String, body: ByteArray): ByteArray {
            val n = 8 + body.size
            return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + type.encodeToByteArray() + body
        }
        val head = box("JXL ", byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A)) +
            box("ftyp", "jxl ".encodeToByteArray() + ByteArray(4) + "jxl ".encodeToByteArray())
        val small = box("brob", "xml ".encodeToByteArray() + Base64.decode(BROTLI_XMP_STREAM))
        fun xmpAfter(count: Int, stream: String): String? {
            val bad = box("brob", "Exif".encodeToByteArray() + Base64.decode(stream))
            val boxes = ByteArray(count * bad.size) { bad[it % bad.size] }
            return ImageKodec.readMetadata(head + boxes + small).xmp
        }
        // 16 MiB of 0xFF, whose offset to the TIFF header is past the end, so it gives no EXIF block.
        assertNull(xmpAfter(1, "n/////gn/uOxQCD3/h8="), "a box that uses the whole budget leaves nothing")
        // 17 MiB of spaces, refused at the limit.
        assertNotNull(xmpAfter(1, "z///f/glQOKxQCD3/r/+/x+/BEAcFgDo3j8A"), "a refused box leaves room for a good one")
        assertNull(xmpAfter(25, "z///f/glQOKxQCD3/r/+/x+/BEAcFgDo3j8A"), "refused boxes use the budget up")
    }

    @Test
    fun cut_and_damaged_files_never_throw() {
        val files = listOf(
            ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata),
            bigTiff(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata), le = true),
            bigTiff(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata), le = false),
            ImageKodec.encodeJxr(bitmap, JxrEncodeOptions(lossless = true), metadata),
            ImageKodec.encodeJxl(bitmap, JxlEncodeOptions(lossless = true), metadata),
            ImageKodec.encodeGif(bitmap, metadata = metadata),
            ImageKodec.encodeBmp(bitmap, BmpEncodeOptions(), metadata),
        )
        for (file in files) {
            for (cut in 0..file.size step 7) ImageKodec.readMetadata(file.copyOf(cut))
            for (at in file.indices step 3) {
                val bad = file.copyOf()
                bad[at] = (bad[at].toInt() xor 0x5A).toByte()
                ImageKodec.readMetadata(bad)
            }
        }
    }

    @Test
    fun the_bytes_of_fixed_inputs_keep_their_hash() {
        fun crc(b: ByteArray) = Crc32().also { it.update(b) }.value()
        val got = listOf(
            crc(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata)),
            crc(ImageKodec.encodeGif(bitmap, metadata = metadata)),
            crc(ImageKodec.encodeBmp(bitmap, BmpEncodeOptions(), metadata)),
            crc(assertNotNull(ImageKodec.readMetadata(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata)).exif)),
            crc(assertNotNull(ImageKodec.readMetadata(ImageKodec.encodeJxr(bitmap, JxrEncodeOptions(lossless = true), metadata)).exif)),
        )
        assertEquals(listOf(1976783363L, 3118404835L, 4268635881L, 2815323811L, 2910795420L), got)
    }

    /**
     * A box may give its length in 64 bits (T.800 I.4), as a writer does that does not know the
     * codestream's size when it starts it, and ExifTool puts its UUID boxes after it (#259).
     */
    @Test
    fun a_jp2_box_with_a_64_bit_length_hides_nothing() {
        fun be(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * (n - 1 - it))).toByte() }
        val jp2 = ImageKodec.encodeJp2(bitmap, Jp2EncodeOptions(lossless = true), metadata)
        val boxes = ArrayList<Pair<String, ByteArray>>()
        var p = 0
        while (p < jp2.size) {
            val length = (0..3).fold(0) { v, i -> (v shl 8) or (jp2[p + i].toInt() and 0xFF) }
            boxes += jp2.decodeToString(p + 4, p + 8) to jp2.copyOfRange(p + 8, p + length)
            p += length
        }
        assertEquals(2, boxes.count { it.first == "uuid" })
        fun file(long: Set<String>): ByteArray = boxes.sortedBy { if (it.first == "uuid") 1 else 0 }.fold(ByteArray(0)) { out, (type, body) ->
            out + (if (type in long) be(1, 4) + type.encodeToByteArray() + be(16L + body.size, 8) else be(8L + body.size, 4) + type.encodeToByteArray()) + body
        }
        for (long in listOf(emptySet(), setOf("jp2c"), setOf("uuid"), setOf("jp2h", "jp2c", "uuid"))) {
            val data = file(long)
            assertKept("JP2 with 64-bit lengths on $long", data)
            assertContentEquals(bitmap.argb, ImageKodec.decode(data).argb, "$long")
            // The last box, XMP, cut short is left out, and the box before it stays.
            val cut = ImageKodec.readMetadata(data.copyOf(data.size - 1))
            assertContentEquals(metadata.exif, cut.exif, "$long")
            assertNull(cut.xmp, "$long")
        }
        // A 64-bit length that is shorter than its own header or negative ends the walk.
        val at = file(setOf("jp2c")).let { d -> (0 until d.size - 4).first { d.decodeToString(it, it + 4) == "jp2c" } }
        for (length in listOf(0L, 15L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val data = file(setOf("jp2c")).also { be(length, 8).copyInto(it, at + 4) }
            assertNull(ImageKodec.readMetadata(data).xmp, "length $length")
        }
    }
}
