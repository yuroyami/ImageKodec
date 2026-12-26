package io.github.yuroyami.imagekodec

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A JPEG with one readable scan header gives a picture, whatever happens to the file after it (#209).
 * T.81 does not define this; libjpeg and stb_image do it, and so does every browser.
 */
class JpegDamageTest {

    private val side = 64

    private val source = KiteBitmap(side, side, IntArray(side * side) { i ->
        val x = i % side
        val y = i / side
        argb(0xFF, x * 4, y * 4, (x xor y) * 4)
    })

    private val gray = 0xFF808080.toInt()

    private val files = listOf(
        "baseline" to JpegEncodeOptions(quality = 90),
        "progressive" to JpegEncodeOptions(quality = 90, progressive = true),
        "arithmetic" to JpegEncodeOptions(quality = 90, arithmetic = true),
        "arithmetic progressive" to JpegEncodeOptions(quality = 90, arithmetic = true, progressive = true),
        "lossless" to JpegEncodeOptions(lossless = true),
    )

    /** The offset just after the first scan header of [jpeg]. */
    private fun firstScan(jpeg: ByteArray): Int {
        var at = 2
        while (true) {
            val end = at + 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
            if (jpeg[at + 1] == 0xDA.toByte()) return end
            at = end
        }
    }

    /** The mean distance of [a] from [b] over the three colours. */
    private fun distance(a: KiteBitmap, b: KiteBitmap): Double =
        a.argb.indices.sumOf { i -> (0..2).sumOf { abs(((a.argb[i] shr 8 * it) and 0xFF) - ((b.argb[i] shr 8 * it) and 0xFF)) } } / (3.0 * a.argb.size)

    @Test
    fun aFileWithoutItsEndMarkerIsWhole() {
        for ((name, options) in files) {
            val whole = ImageKodec.encodeJpeg(source, options)
            // The end marker gone, then half of it.
            for (missing in 2 downTo 1) {
                val cut = whole.copyOf(whole.size - missing)
                assertContentEquals(ImageKodec.decode(whole).argb, ImageKodec.decode(cut).argb, name)
                assertContentEquals(ImageKodec.decode16(whole).samples, ImageKodec.decode16(cut).samples, name)
                assertContentEquals(ImageKodec.decodeReduced(whole, 4).argb, ImageKodec.decodeReduced(cut, 4).argb, name)
                assertContentEquals(ImageKodec.decodeScaled(whole, 20, 20).argb, ImageKodec.decodeScaled(cut, 20, 20).argb, name)
                assertContentEquals(ImageKodec.decodeJpegComponents(whole).samples, ImageKodec.decodeJpegComponents(cut).samples, name)
            }
        }
    }

    @Test
    fun everyCutAfterTheFirstScanHeaderGivesAPicture() {
        for ((name, options) in files) {
            val whole = ImageKodec.encodeJpeg(source, options)
            val scan = firstScan(whole)
            assertFailsWith<ImageDecodeException>(name) { ImageKodec.decode(whole.copyOf(scan - 1)) }
            for (cut in (1..9).map { whole.size * it / 10 }.filter { it >= scan } + scan) {
                val file = whole.copyOf(cut)
                assertEquals(side, ImageKodec.decode(file).height, "$name at $cut")
                assertEquals(side, ImageKodec.decode16(file).height, "$name at $cut")
                assertEquals(side / 2, ImageKodec.decodeReduced(file, 2).height, "$name at $cut")
                assertEquals(20, ImageKodec.decodeScaled(file, 20, 20).height, "$name at $cut")
                assertEquals(side, ImageKodec.decodeJpegComponents(file).height, "$name at $cut")
            }
        }
    }

    @Test
    fun theRowsBeforeACutAreWhole() {
        // A restart marker after each of the eight rows of blocks counts the rows a cut leaves whole.
        val whole = ImageKodec.encodeJpeg(source, JpegEncodeOptions(subsampling = JpegSubsampling.S444, restartInterval = side / 8))
        val picture = ImageKodec.decode(whole)
        val scan = firstScan(whole)
        for (tenth in 0..9) {
            val cut = scan + (whole.size - 2 - scan) * tenth / 10
            val rows = (scan until cut - 1).count { whole[it] == 0xFF.toByte() && (whole[it + 1].toInt() and 0xFF) in 0xD0..0xD7 }
            val bitmap = ImageKodec.decode(whole.copyOf(cut))
            for (y in 0 until side) for (x in 0 until side) {
                if (y / 8 < rows) assertEquals(picture[x, y], bitmap[x, y], "cut at $tenth tenths, ($x,$y)")
                if (y / 8 > rows) assertEquals(gray, bitmap[x, y], "cut at $tenth tenths, ($x,$y)")
            }
        }
    }

    @Test
    fun aProgressiveFileGetsSofterTheEarlierItIsCut() {
        val whole = ImageKodec.encodeJpeg(source, JpegEncodeOptions(quality = 90, progressive = true))
        val picture = ImageKodec.decode(whole)
        val scan = firstScan(whole)
        val (early, half, late) = listOf(1, 5, 9).map { distance(ImageKodec.decode(whole.copyOf(scan + (whole.size - scan) * it / 10)), picture) }
        assertTrue(late < half && half < early, "$late, $half, $early")
        assertTrue(half < 20, "$half")
    }

    @Test
    fun aDamagedByteInAScanGivesAPicture() {
        val small = KiteBitmap(24, 24, IntArray(24 * 24) { source[it % 24 * 2, it / 24 * 2] })
        for ((name, options) in files + ("restarts" to JpegEncodeOptions(restartInterval = 1))) {
            val whole = ImageKodec.encodeJpeg(small, options)
            // The first scan alone: a progressive file has headers between its scans.
            val scan = firstScan(whole)
            val end = (scan until whole.size - 1).first { whole[it] == 0xFF.toByte() && (whole[it + 1].toInt() and 0xFF) !in listOf(0) + (0xD0..0xD7) }
            for (at in scan until end) for (value in listOf(0xFF, whole[at].toInt() xor 0x5A)) {
                val damaged = whole.copyOf().also { it[at] = value.toByte() }
                assertEquals(24, ImageKodec.decode(damaged).width, "$name, $value at $at")
            }
        }
    }

    @Test
    fun aFalseMarkerInAScanEndsThatScanAlone() {
        val whole = ImageKodec.encodeJpeg(source, JpegEncodeOptions(subsampling = JpegSubsampling.S444))
        val picture = ImageKodec.decode(whole)
        val scan = firstScan(whole)
        val at = scan + (whole.size - scan) / 2
        // A reserved marker, a DQT, a frame, an EXP and an APP0 whose length passes the end of the file.
        for (marker in listOf(0x45, 0xDB, 0xC0, 0xDF, 0xE0)) {
            val bytes = whole.copyOf().also {
                it[at] = 0xFF.toByte()
                it[at + 1] = marker.toByte()
                it[at + 2] = 0xEE.toByte()
            }
            val bitmap = ImageKodec.decode(bytes)
            for (x in 0 until side) for (y in 0 until 8) assertEquals(picture[x, y], bitmap[x, y], "marker $marker, ($x,$y)")
            assertEquals(gray, bitmap[side - 1, side - 1], "marker $marker")
        }
        // The scans after the damaged one still count.
        val progressive = ImageKodec.encodeJpeg(source, JpegEncodeOptions(quality = 90, progressive = true))
        val first = firstScan(progressive)
        val damaged = progressive.copyOf().also { it[first + 60] = 0xFF.toByte(); it[first + 61] = 0x45 }
        val cut = progressive.copyOf(first + 60)
        val target = ImageKodec.decode(progressive)
        assertTrue(distance(ImageKodec.decode(damaged), target) < distance(ImageKodec.decode(cut), target))
    }

    @Test
    fun strayBytesBeforeASegmentArePassedOver() {
        val exif = tiffHeaderWithOffset(8, littleEndian = true) + hex("0100 1201 0300 01000000 06000000 00000000".replace(" ", ""))
        val whole = ImageKodec.encodeJpeg(source, 90, ImageMetadata(exif = exif))
        assertEquals(Orientation.Rotate90, ImageKodec.probe(whole).orientation)
        val picture = ImageKodec.decode(whole)
        // The first segment stays where it is: a file is known as a JPEG by FF D8 FF.
        var at = 4 + (((whole[4].toInt() and 0xFF) shl 8) or (whole[5].toInt() and 0xFF))
        while (true) {
            for (stray in listOf("616263", "00", "ff00", "61ff")) {
                val bytes = whole.copyOf(at) + hex(stray) + whole.copyOfRange(at, whole.size)
                assertContentEquals(picture.argb, ImageKodec.decode(bytes).argb, "$stray at $at")
                assertEquals(Orientation.Rotate90, ImageKodec.probe(bytes).orientation, "$stray at $at")
                assertContentEquals(exif, ImageKodec.readMetadata(bytes).exif, "$stray at $at")
            }
            if (whole[at + 1] == 0xDA.toByte()) break
            at += 2 + (((whole[at + 2].toInt() and 0xFF) shl 8) or (whole[at + 3].toInt() and 0xFF))
        }
    }

    @Test
    fun aHierarchicalFileCutAfterAFrameShowsThatFrame() {
        val w = 23
        val h = 17
        val samples = IntArray(w * h) { (it % w * 5 + it / w * 7) and 0xFF }
        val whole = hierarchicalLosslessJpeg(samples, w, h, 1, 8, levels = 2)
        val picture = ImageKodec.decode(whole)
        assertContentEquals(picture.argb, ImageKodec.decode(whole.copyOf(whole.size - 2)).argb)
        // At, inside and after each EXP segment, which the next frame follows.
        val cuts = (2 until whole.size - 4).filter { whole.copyOfRange(it, it + 4).contentEquals(hex("ffdf0003")) }
        assertEquals(2, cuts.size)
        val distances = cuts.flatMap { listOf(it, it + 3, it + 8) }.map { distance(ImageKodec.decode(whole.copyOf(it)), picture) }
        for (d in distances) assertTrue(d < 12, "$distances")
        assertTrue(distances.last() < distances.first(), "$distances")
        // Behind the frame header after the EXP, and behind the segment that follows it.
        for (cut in cuts) {
            var at = cut + 5
            repeat(2) {
                at += 2 + (whole[at + 2].toInt() and 0xFF) * 256 + (whole[at + 3].toInt() and 0xFF)
                assertTrue(distance(ImageKodec.decode(whole.copyOf(at)), picture) < 12, "cut at $at")
            }
        }
    }
}
