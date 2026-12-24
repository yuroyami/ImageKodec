package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.JpegEncoder
import io.github.yuroyami.imagekodec.codec.JpegRepack
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [ImageKodec.repackJpeg] writes the coefficients of a JPEG again with tables built for it (#132):
 * the output is smaller and decodes to the same pixels, baseline or progressive.
 */
class JpegRepackTest {

    /** A photo-like image: gradients, edges and noise, at a size that leaves partial MCUs. */
    private fun photo(width: Int, height: Int, seed: Int): KiteBitmap {
        val random = Random(seed)
        return KiteBitmap(width, height, IntArray(width * height) {
            val x = it % width
            val y = it / width
            val edge = if ((x / 13 + y / 9) % 3 == 0) 60 else 0
            val r = (x * 255 / width + edge + random.nextInt(24)).coerceIn(0, 255)
            val g = (y * 255 / height + random.nextInt(24)).coerceIn(0, 255)
            val b = ((x + y) * 128 / (width + height) + edge + random.nextInt(24)).coerceIn(0, 255)
            0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
        })
    }

    private fun check(input: ByteArray, what: String) {
        val pixels = ImageKodec.decode(input).argb
        for (progressive in listOf(false, true)) {
            val out = ImageKodec.repackJpeg(input, progressive)
            assertTrue(out.size < input.size, "$what, progressive=$progressive: ${out.size} is not smaller than ${input.size}")
            assertContentEquals(pixels, ImageKodec.decode(out).argb, "$what, progressive=$progressive: the pixels changed")
            assertEquals(if (progressive) 0xC2 else 0xC0, frameMarker(out), what)
            // A repacked file read back gives the same coefficients again.
            val again = ImageKodec.repackJpeg(out, !progressive)
            assertContentEquals(pixels, ImageKodec.decode(again).argb, "$what: repacked twice")
        }
    }

    private fun frameMarker(data: ByteArray): Int {
        var at = 2
        while (true) {
            val marker = data[at + 1].toInt() and 0xFF
            if (marker in 0xC0..0xC2) return marker
            at += 2 + (((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF))
        }
    }

    @Test
    fun the_encoders_output_gets_smaller_with_the_same_pixels() {
        check(ImageKodec.encodeJpeg(photo(203, 117, 1), 50), "4:2:0 at quality 50")
        check(ImageKodec.encodeJpeg(photo(99, 141, 2), 90), "4:2:0 at quality 90")
        check(ImageKodec.encodeJpeg(photo(64, 40, 3), 97), "4:4:4 at quality 97")
        check(JpegEncoder.encode(photo(77, 53, 4), 85, null, gray = true), "gray")
    }

    @Test
    fun segments_and_a_gain_map_after_the_image_stay() {
        val gainXmp = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/" hdrgm:Version="1.0" hdrgm:GainMapMax="1"/></rdf:RDF></x:xmpmeta>"""
        val gainMap = ImageKodec.encodeJpeg(photo(30, 20, 5), 90, ImageMetadata(xmp = gainXmp))
        val icc = ByteArray(300) { (it * 3).toByte() }.also { it[2] = 1; it[3] = 44 }
        val file = ImageKodec.encodeJpeg(photo(120, 80, 6), 90, ImageMetadata(icc = icc, gainMap = GainMap(gainMap)))
        val out = ImageKodec.repackJpeg(file)
        assertTrue(out.size < file.size)
        val metadata = ImageKodec.readMetadata(out)
        assertContentEquals(icc, metadata.icc)
        assertContentEquals(gainMap, assertNotNull(metadata.gainMap).jpeg, "the gain map, found through the moved MPF offsets")
        assertContentEquals(ImageKodec.decode(file).argb, ImageKodec.decode(out).argb)
    }

    @Test
    fun a_quantization_table_replaced_between_scans_leaves_the_file_unchanged() {
        val same = nonInterleavedJpeg(120, 88, listOf(0x11, 0x11, 0x11))
        val replaced = nonInterleavedJpeg(120, 88, listOf(0x11, 0x11, 0x11), qualities = listOf(80, 40, 40))
        for (progressive in listOf(false, true)) {
            val out = ImageKodec.repackJpeg(same, progressive)
            assertTrue(out.size < same.size)
            assertContentEquals(ImageKodec.decode(same).argb, ImageKodec.decode(out).argb)
            assertSame(replaced, ImageKodec.repackJpeg(replaced, progressive))
        }
    }

    @Test
    fun large_sampling_factors_keep_a_scan_for_each_component() {
        for (factors in listOf(listOf(0x22, 0x22, 0x22), listOf(0x42, 0x21, 0x12))) {
            val file = nonInterleavedJpeg(200, 136, factors)
            val pixels = ImageKodec.decode(file).argb
            for (progressive in listOf(false, true)) {
                val out = ImageKodec.repackJpeg(file, progressive)
                assertTrue(out.size < file.size, "$factors, progressive=$progressive")
                assertContentEquals(pixels, ImageKodec.decode(out).argb, "$factors, progressive=$progressive")
                // T.81 B.2.3: ten blocks at most in the MCU of an interleaved scan, and these hold twelve.
                val scans = (0 until out.size - 4).filter { out[it] == 0xFF.toByte() && out[it + 1] == 0xDA.toByte() }
                assertTrue(scans.all { out[it + 4].toInt() == 1 }, "$factors, progressive=$progressive")
            }
        }
    }

    @Test
    fun a_file_with_16_bit_tables_is_not_baseline() {
        // The same tables with 16-bit entries, which T.81 Table B.4 allows from SOF1 on.
        val file = ImageKodec.encodeJpeg(photo(120, 88, 10), 60)
        var wide = file.copyOf(2)
        var at = 2
        while (file[at + 1] != 0xDA.toByte()) {
            val end = at + 2 + (((file[at + 2].toInt() and 0xFF) shl 8) or (file[at + 3].toInt() and 0xFF))
            when (file[at + 1].toInt() and 0xFF) {
                0xDB -> for (table in at + 4 until end step 65) {
                    val entries = (1..64).flatMap { listOf(0, file[table + it]) }.toByteArray()
                    wide += jpegSegment(0xDB, byteArrayOf((0x10 or file[table].toInt()).toByte()) + entries)
                }
                0xC0 -> wide += jpegSegment(0xC1, file.copyOfRange(at + 4, end))
                else -> wide += file.copyOfRange(at, end)
            }
            at = end
        }
        wide += file.copyOfRange(at, file.size)
        val pixels = ImageKodec.decode(file).argb
        val sequential = ImageKodec.repackJpeg(wide)
        val progressive = ImageKodec.repackJpeg(wide, progressive = true)
        assertEquals(0xC1, frameMarker(sequential))
        assertEquals(0xC2, frameMarker(progressive))
        assertEquals(0xC1, frameMarker(assertNotNull(JpegRepack.rewrite(progressive, progressive = false))))
        for (out in listOf(wide, sequential, progressive)) assertContentEquals(pixels, ImageKodec.decode(out).argb)
    }

    @Test
    fun a_damaged_file_is_refused_without_a_fault() {
        val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        val whole = ImageKodec.encodeJpeg(photo(16, 16, 11), 90)
        // A short segment at the end of the file, where a read past its body is out of bounds.
        val scan = (0 until whole.size).first { whole[it] == 0xFF.toByte() && whole[it + 1] == 0xDA.toByte() }
        for (start in listOf(soi, whole.copyOf(scan))) for (marker in listOf(0xC0, 0xC1, 0xC2, 0xC4, 0xDA, 0xDB, 0xDD)) {
            for (size in 0..20) for (fill in listOf(0, 1, 8, 0x11, 0xFF)) {
                val file = start + jpegSegment(marker, ByteArray(size) { fill.toByte() })
                assertNull(JpegRepack.rewriteChecked(file, false), "${marker.toString(16)}, $size bytes of $fill")
            }
        }
        // A whole Huffman table, then a second one cut short.
        for (size in 1..16) assertNull(JpegRepack.rewriteChecked(soi + jpegSegment(0xC4, ByteArray(17 + size)), false), "$size bytes")
        // A frame header that claims 65535 by 65535 pixels asks for gigabytes of coefficients.
        val frame = (0 until whole.size).first { whole[it] == 0xFF.toByte() && whole[it + 1] == 0xC0.toByte() }
        val vast = whole.copyOf().also { for (i in 5..8) it[frame + i] = 0xFF.toByte() }
        assertNull(JpegRepack.rewriteChecked(vast, true))
        // An MPF segment that ends with its signature at the end of the file.
        val mpf = soi + jpegSegment(0xE2, byteArrayOf(0x4D, 0x50, 0x46, 0))
        assertNull(ImageKodec.readMetadata(mpf).gainMap)
        assertNull(ImageKodec.motionPhoto(mpf + byteArrayOf(0xFF.toByte(), 0xD9.toByte())))
    }

    @Test
    fun what_it_cannot_shrink_comes_back_as_it_is() {
        val png = ImageKodec.encodePng(photo(8, 8, 7))
        assertSame(png, ImageKodec.repackJpeg(png))
        val truncated = ImageKodec.encodeJpeg(photo(40, 40, 8), 90).let { it.copyOf(it.size / 3) }
        assertSame(truncated, ImageKodec.repackJpeg(truncated))
        val optimal = ImageKodec.repackJpeg(ImageKodec.encodeJpeg(photo(40, 40, 9), 90))
        assertSame(optimal, ImageKodec.repackJpeg(optimal), "already optimal tables")
    }
}
