package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Restart markers count from 0 to 7, so a decoder can see that an interval is missing and put the
 * rest of the picture where it belongs, as libjpeg's jpeg_resync_to_restart does (#208).
 */
class JpegRestartLossTest {

    private val side = 64

    private val source = KiteBitmap(side, side, IntArray(side * side) { i ->
        val x = i % side
        val y = i / side
        argb(0xFF, x * 4, y * 4, (x xor y) * 4)
    })

    /** Offsets of the restart markers of [jpeg]'s only scan. */
    private fun restarts(jpeg: ByteArray): List<Int> =
        (0 until jpeg.size - 1).filter { jpeg[it] == 0xFF.toByte() && (jpeg[it + 1].toInt() and 0xFF) in 0xD0..0xD7 }

    /** [jpeg] without the [count] intervals that restart marker [first] and the ones after it start, markers included. */
    private fun without(jpeg: ByteArray, first: Int, count: Int): ByteArray {
        val at = restarts(jpeg)
        return jpeg.copyOf(at[first]) + jpeg.copyOfRange(at[first + count], jpeg.size)
    }

    // Four blocks an interval, half a row of blocks; the lossless file has two rows of samples an interval.
    private val files = listOf(
        "baseline" to JpegEncodeOptions(subsampling = JpegSubsampling.S444, restartInterval = 4),
        "gray" to JpegEncodeOptions(grayscale = JpegGrayscale.Always, restartInterval = 4),
        "arithmetic" to JpegEncodeOptions(subsampling = JpegSubsampling.S444, arithmetic = true, restartInterval = 4),
        "lossless" to JpegEncodeOptions(lossless = true, restartInterval = 128),
        "lossless arithmetic" to JpegEncodeOptions(lossless = true, arithmetic = true, restartInterval = 128),
    )

    @Test
    fun theRestOfThePictureStaysInPlace() {
        for ((name, options) in files) {
            val jpeg = ImageKodec.encodeJpeg(source, options)
            val whole = ImageKodec.decode(jpeg)
            for (count in 1..2) {
                val lost = ImageKodec.decode(without(jpeg, first = 2, count = count))
                // Marker 2 starts the fourth interval.
                val gap = 3 until 3 + count
                var different = 0
                for (y in 0 until side) for (x in 0 until side) {
                    val interval = if (options.lossless) y / 2 else (y / 8 * 8 + x / 8) / 4
                    if (interval in gap) {
                        if (lost[x, y] != whole[x, y]) different++
                    } else {
                        assertEquals(whole[x, y], lost[x, y], "$name without $count, ($x,$y)")
                    }
                }
                assertTrue(different > 0, "$name without $count: the gap cannot decode")
            }
        }
    }

    @Test
    fun aProgressiveFileLosesOneScansDetailAlone() {
        val jpeg = ImageKodec.encodeJpeg(source, JpegEncodeOptions(grayscale = JpegGrayscale.Always, progressive = true, restartInterval = 4))
        val whole = ImageKodec.decode(jpeg)
        // Every scan holds fifteen restart markers, so these gaps are in the second scan, whose
        // refinements then meet coefficients that are not there, and in the last one.
        for (first in listOf(17, restarts(jpeg).size - 13)) {
            val lost = ImageKodec.decode(without(jpeg, first, count = 1))
            for (y in 0 until side) for (x in 0 until side) {
                if ((y / 8 * 8 + x / 8) / 4 != 3) assertEquals(whole[x, y], lost[x, y], "marker $first, ($x,$y)")
            }
            assertFalse(lost.argb.contentEquals(whole.argb), "marker $first: the gap cannot decode")
        }
    }

    @Test
    fun aRepeatedIntervalIsPassedOver() {
        val jpeg = ImageKodec.encodeJpeg(source, JpegEncodeOptions(subsampling = JpegSubsampling.S444, restartInterval = 4))
        val at = restarts(jpeg)
        val repeated = jpeg.copyOf(at[4]) + jpeg.copyOfRange(at[3], jpeg.size)
        assertContentEquals(ImageKodec.decode(jpeg).argb, ImageKodec.decode(repeated).argb)
    }

    @Test
    fun surplusDataBeforeAMarkerStaysInItsInterval() {
        val jpeg = ImageKodec.encodeJpeg(source, JpegEncodeOptions(subsampling = JpegSubsampling.S444, restartInterval = 4))
        val at = restarts(jpeg)[3]
        // The second insert holds FF 45, a marker below SOF0, which no segment of a JPEG starts with.
        for (surplus in listOf(ByteArray(12) { 0x55 }, hex("5555ff4555555555"))) {
            val padded = jpeg.copyOf(at) + surplus + jpeg.copyOfRange(at, jpeg.size)
            assertContentEquals(ImageKodec.decode(jpeg).argb, ImageKodec.decode(padded).argb)
        }
    }
}
