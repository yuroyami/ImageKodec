package io.github.yuroyami.imagekodec

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/** Narrow JPEGs with subsampled chroma against libjpeg-turbo's djpeg, whose upsampling depends on the width (#315). */
class JpegNarrowOracleTest {

    @Test
    fun narrowFilesMatchDjpeg() {
        assumeTrue("djpeg not found", Tools.hasAll("djpeg"))
        val random = Random(315)
        for (subsampling in listOf(JpegSubsampling.S420, JpegSubsampling.S422)) for (width in 1..6) for (height in listOf(1, 2, 3, 40)) {
            val from = IntArray(3) { random.nextInt(256) }
            val to = IntArray(3) { random.nextInt(256) }
            val source = KiteBitmap(width, height, IntArray(width * height) { i ->
                val at = i / width + i % width
                (0..2).fold(0xFF) { v, c -> (v shl 8) or (from[c] + (to[c] - from[c]) * at / (width + height)) }
            })
            val file = File.createTempFile("narrow", ".jpg").apply { deleteOnExit() }
            file.writeBytes(ImageKodec.encodeJpeg(source, JpegEncodeOptions(quality = 90, subsampling = subsampling, grayscale = JpegGrayscale.Never)))
            val process = ProcessBuilder(Tools.require("djpeg").path, "-dct", "int", file.path).start()
            val ppm = process.inputStream.readBytes()
            assertTrue(process.waitFor() == 0, "djpeg failed")
            val pixels = ppm.size - width * height * 3
            val ours = ImageKodec.decode(file.readBytes()).argb
            for (i in ours.indices) for (c in 0..2) {
                val expected = ppm[pixels + 3 * i + c].toInt() and 0xFF
                val actual = (ours[i] shr (16 - 8 * c)) and 0xFF
                assertTrue(abs(expected - actual) <= 2, "$subsampling, ${width}x$height, pixel $i, colour $c: $actual, djpeg $expected")
            }
        }
    }
}
