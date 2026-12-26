package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.codec.brotli.BrotliCodecs
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** readMetadata gives the EXIF, XMP and ICC of a HEIF file's primary image (#149). */
class HeifMetadataTest {

    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, payload: ByteArray) = be32(8 + payload.size) + type.encodeToByteArray() + payload
    private fun ispe(w: Int, h: Int) = box("ispe", ByteArray(4) + be32(w) + be32(h)) to false
    private val tiff = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0, 0, 0)
    private val icc = ByteArray(132) { (it * 3).toByte() }
    private val xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"/>"

    /** A primary item of [type] with an ICC colr, an Exif item whose offset is [offset], an XMP item and their cdsc references. */
    private fun file(major: String, brands: List<String>, type: String, offset: Int) = HeifBuilder(major, brands).apply {
        val config = if (type == "hvc1") box("hvcC", AnnexB.hvcC(emptyList())) else box("av1C", byteArrayOf(0x81.toByte(), 0, 0, 0))
        add(1, type, byteArrayOf(0, 0, 0, 0), listOf(config to true, ispe(16, 16), box("colr", "prof".encodeToByteArray() + icc) to false))
        val exifPayload = be32(offset) + (if (offset == 6) "Exif".encodeToByteArray() + byteArrayOf(0, 0) else ByteArray(0)) + tiff
        add(2, "Exif", exifPayload, emptyList(), hidden = true)
        add(3, "mime", xmp.encodeToByteArray(), emptyList(), hidden = true, contentType = "application/rdf+xml")
        // A metadata item that describes another item stays out.
        add(4, "Exif", be32(0) + byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8), emptyList(), hidden = true)
        add(5, type, byteArrayOf(0, 0, 0, 0), listOf(config to true, ispe(8, 8)), hidden = true)
        references += Triple("cdsc", 2L, longArrayOf(1))
        references += Triple("cdsc", 3L, longArrayOf(1))
        references += Triple("cdsc", 4L, longArrayOf(5))
    }.build()

    @Test
    fun aHeicGivesItsThreePayloads() {
        for (offset in listOf(0, 6)) {
            val m = ImageKodec.readMetadata(file("heic", listOf("mif1", "heic"), "hvc1", offset))
            assertContentEquals(tiff, m.exif, "offset $offset")
            assertEquals(xmp, m.xmp)
            assertContentEquals(icc, m.icc)
        }
    }

    @Test
    fun anAvifGivesThemToo() {
        val m = ImageKodec.readMetadata(file("avif", listOf("mif1", "avif"), "av01", 6))
        assertContentEquals(tiff, m.exif)
        assertEquals(xmp, m.xmp)
        assertContentEquals(icc, m.icc)
    }

    /** The XMP of an AVIF whose packet [data] names the content encoding [encoding] (#344). */
    private fun xmpOf(data: ByteArray, encoding: String?): String? = HeifBuilder().apply {
        add(1, "av01", ByteArray(4), listOf(box("av1C", byteArrayOf(0x81.toByte(), 0, 0, 0)) to true, ispe(16, 16)))
        add(2, "mime", data, emptyList(), hidden = true, contentType = "application/rdf+xml", contentEncoding = encoding)
        references += Triple("cdsc", 2L, longArrayOf(1))
    }.build().let { ImageKodec.readMetadata(it).xmp }

    @Test
    fun aCompressedPacketIsUnpacked() {
        val packet = xmp.encodeToByteArray()
        val zlib = FlateCodecs.ZLIB.compress(packet)
        for (name in listOf(null, "", "identity")) assertEquals(xmp, xmpOf(packet, name), "$name")
        assertEquals(xmp, xmpOf(zlib, "deflate"))
        assertEquals(xmp, xmpOf(zlib, "compress_zlib"))
        assertEquals(xmp, xmpOf(FlateCodecs.DEFLATE.compress(packet), "deflate"), "raw data")
        assertEquals(xmp, xmpOf(FlateCodecs.GZIP.compress(packet), "gzip"))
        assertEquals(xmp, xmpOf(BrotliCodecs.BROTLI.compress(packet), "br"))
        assertEquals(xmp, xmpOf(zlib, "Deflate"), "the names of HTTP have no case")
    }

    @Test
    fun aPacketThatDoesNotUnpackGivesNone() {
        val packet = xmp.encodeToByteArray()
        assertNull(xmpOf(packet, "zstd"), "an unknown name")
        for (name in listOf("deflate", "gzip", "br", "compress_zlib")) assertNull(xmpOf(packet, name), "$name on plain text")
        // 17 MiB of spaces, past the 16 MiB that the compressed boxes of a JPEG XL file may give.
        val large = ByteArray(17 shl 20) { 0x20 }
        assertNull(xmpOf(FlateCodecs.ZLIB.compress(large), "deflate"))
        assertNull(xmpOf(FlateCodecs.DEFLATE.compress(large), "deflate"))
        assertNull(xmpOf(FlateCodecs.GZIP.compress(large), "gzip"))
        assertNull(xmpOf(BrotliCodecs.BROTLI.compress(large), "br"))
    }

    /** The sample of #344, whose packet `exiftool -b -XMP` prints. */
    @Test
    fun aDeflatePacketOfAnAvifIsRead() {
        val avif = Base64.Mime.decode(DEFLATE_AVIF)
        assertEquals(true, ImageKodec.readMetadata(avif).xmp?.startsWith("<x:xmpmeta"))
    }

    @Test
    fun aFileWithoutMetadataGivesNone() {
        val bare = HeifBuilder("heic", listOf("mif1", "heic")).apply {
            add(1, "hvc1", ByteArray(4), listOf(box("hvcC", AnnexB.hvcC(emptyList())) to true, ispe(16, 16)))
        }.build()
        val m = ImageKodec.readMetadata(bare)
        assertNull(m.exif)
        assertNull(m.xmp)
        assertNull(m.icc)
    }
}

/** An AVIF of 8 by 8 pixels whose XMP packet has the content encoding `deflate`. */
private const val DEFLATE_AVIF = "AAAAHGZ0eXBhdmlmAAAAAG1pZjFhdmlmbWlhZgAAAU1tZXRhAAAAAAAAACFoZGxyAAAAAAAAAABwaWN0AAAAAAAAAAAAAAAAAAAAAA5waXRtAAAAAAABAAAAMGlsb2MBAA" +
    "AARAAAAgABAAAAAAABAAABcQAAAB4AAgAAAAAAAQAAAgkAAABoAAAAVGlpbmYAAAAAAAIAAAAVaW5mZQIAAAAAAQAAYXYwMQAAAAAxaW5mZQIAAAAAAgAAbWltZQBhcHBs" +
    "aWNhdGlvbi9yZGYreG1sAGRlZmxhdGUAAAAAGmlyZWYAAAAAAAAADmNkc2MAAgABAAEAAAB0aXBycAAAAFVpcGNvAAAAFmF2MUOBAAwACggYCL9sgIaDQgAAABRpc3BlAA" +
    "AAAAAAAAgAAAAIAAAAEHBpeGkAAAAAAwgICAAAABNjb2xybmNseAABAA0ABoAAAAAXaXBtYQAAAAAAAAABAAEEgQIDBAAAAJhtZGF0CggYCL9sgIaDQjISF1AKKKKBAAAI" +
    "RmiVdxEqn/mAPHg6eG1wbWV0YSB4bWxuczp4PSJhZG9iZTpuczptZXRhLyI+PHJkZjpSREYgeG1sbnM6cmRmPSJodHRwOi8vd3d3LnczLm9yZy8xOTk5LzAyLzIyLXJkZi" +
    "1zeW50YXgtbnMjIi8+PC94OnhtcG1ldGE+AAAAcG1kYXR42rOpsKrILchNLUlUqMjNySu2qrBVSkzJT0q1ArJBwvpKdjZFKWlWQS5uUBVAnq1SRklJgZW+fnl5uV65sV5+" +
    "Ubq+oaWlpb6Bkb6RkS5QhW5xZV5JYoVuXrGykr6djT7cGjsAyTQmFw=="
