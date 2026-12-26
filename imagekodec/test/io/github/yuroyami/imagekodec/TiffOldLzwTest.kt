package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * TIFF strips whose LZW codes are packed from the lowest bit and grow one step later, as writers before TIFF 6.0
 * made them (#340). [OLD_LZW] is a file that libtiff's `tiffcp` reads to the same pixels.
 */
class TiffOldLzwTest {

    @Test
    fun aGrayFileOfTheOldStyleDecodes() {
        val gray = ImageKodec.decode(Base64.decode(OLD_LZW)).argb.map { it and 0xFF }
        assertEquals(List(24 * 16) { i -> (i % 24 * 8) xor (i / 24 * 5) }, gray)
    }

    /** Strips of [rows] rows of [src], whose colour is differenced as Predictor 2 has it, packed by [options]. */
    private fun rgbFile(src: KiteBitmap, rows: Int, options: LzwOptions, fillOrder: Int): ByteArray {
        val strips = (0 until src.height step rows).map { top ->
            val raw = ByteArray(src.width * 3 * minOf(rows, src.height - top))
            fun sample(at: Int, c: Int) = src.argb[at] ushr (16 - 8 * c)
            for (i in raw.indices) {
                val at = top * src.width + i / 3
                val left = if (at % src.width == 0) 0 else sample(at - 1, i % 3)
                raw[i] = (sample(at, i % 3) - left).toByte()
            }
            val packed = Lzw.encode(raw, options)
            if (fillOrder == 2) ByteArray(packed.size) { i -> (0..7).fold(0) { v, b -> v or (((packed[i].toInt() shr b) and 1) shl (7 - b)) }.toByte() } else packed
        }
        return tiffFile(
            listOf(
                Triple(256, 4, longArrayOf(src.width.toLong())), Triple(257, 4, longArrayOf(src.height.toLong())),
                Triple(258, 3, longArrayOf(8, 8, 8)), Triple(259, 3, longArrayOf(5)), Triple(262, 3, longArrayOf(2)),
                Triple(266, 3, longArrayOf(fillOrder.toLong())), Triple(277, 3, longArrayOf(3)), Triple(278, 4, longArrayOf(rows.toLong())),
                Triple(317, 3, longArrayOf(2)),
            ),
            strips,
        )
    }

    /** A little-endian TIFF of [fields] as tag, type and values, and of [strips]. */
    private fun tiffFile(fields: List<Triple<Int, Int, LongArray>>, strips: List<ByteArray>): ByteArray {
        var out = byteArrayOf(0x49, 0x49, 42, 0, 0, 0, 0, 0)
        fun bytes(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * it)).toByte() }
        val offsets = LongArray(strips.size)
        for ((i, s) in strips.withIndex()) {
            offsets[i] = out.size.toLong()
            out += s
        }
        val all = (fields + Triple(273, 4, offsets) + Triple(279, 4, LongArray(strips.size) { strips[it].size.toLong() })).sortedBy { it.first }
        var directory = bytes(all.size.toLong(), 2)
        for ((tag, type, values) in all) {
            val unit = if (type == 3) 2 else 4
            var body = ByteArray(0)
            for (v in values) body += bytes(v, unit)
            directory += bytes(tag.toLong(), 2) + bytes(type.toLong(), 2) + bytes(values.size.toLong(), 4)
            if (body.size <= 4) {
                directory += body.copyOf(4)
            } else {
                directory += bytes(out.size.toLong(), 4)
                out += body
            }
        }
        bytes(out.size.toLong(), 4).copyInto(out, 4)
        return out + directory + ByteArray(4)
    }

    @Test
    fun anRgbFileWithThePredictorDecodesInBothStyles() {
        // Noise fills the table, so the codes reach their full length and the table starts anew.
        val src = EncoderFixtures.card(90, 61, alpha = false, gray = false)
        for (options in listOf(LzwOptions.TIFF_OLD_STYLE, LzwOptions.DEFAULT)) for (rows in listOf(61, 7)) for (fillOrder in listOf(1, 2)) {
            assertContentEquals(src.argb, ImageKodec.decode(rgbFile(src, rows, options, fillOrder)).argb, "$options, $rows rows, fill order $fillOrder")
        }
    }
}

/** 24 by 16 gray pixels in one strip of old-style LZW. */
private const val OLD_LZW = "SUkqAMwBAAAAASCAgAEEChg4gCCBggUMGjh4ACGChAkUKli4CjSo0KFEixo9ijSp0qVMmzp9CjWq1KlUq1q9FAjQIEGFCB0ylAjRIkWNGD1yFAnSJEmVKF2yHhz4cOHFiR" +
    "83nhz5cuXNmT93Hh36dOnVqV+3KHAgwIAGDxIsqHAhwoQOHzJsKHEixIgWL1KsMkRIECBHjBQhskRJEiRPnDRhMkVKFChXrFShPFhwYMCHDRcmvFhxYsSPHTdmPFlyZMiX" +
    "LVemRqyYsWPAggkbxqyZs2fIkilbRq2atWvQokmbUIDAAQMBAAwQ0IDBAwcJECxQUIHCBQsRIEyQWpToUaNBgQ4V2pTpU6dJkS5VWpXqVatRoU6VZOgQoUKCBgEK5OgRo0" +
    "aKFiFKyKKLKKpIookgitzwwwkvXPDBAQ/c8ccZb1zxxRFP3PLLKa9c8skhj/BAAwskcEABAwTwQQcbZHBBBRNE8EILK6RwQgkjhASRRBRZhJFGHHkEkEAEGYSQQgw5BJNM" +
    "NNmEk048+RjhhBVemOGGHX4Y4IAFHpjggg0+GOOMNd6Y4449/iwxxBZTrDHGHnMsMMAGE6wwwg4zLDPMNtOsM84+8wQEAAkAAAEEAAEAAAAYAAAAAQEEAAEAAAAQAAAAAg" +
    "EEAAEAAAAIAAAAAwEEAAEAAAAFAAAABgEEAAEAAAABAAAAEQEEAAEAAAAIAAAAFQEEAAEAAAABAAAAFgEEAAEAAAAQAAAAFwEEAAEAAADDAQAAAAAAAA=="
