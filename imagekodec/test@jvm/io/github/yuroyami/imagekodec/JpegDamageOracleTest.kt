package io.github.yuroyami.imagekodec

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Damaged JPEGs against libjpeg-turbo's djpeg, whose picture of such a file is what users expect:
 * T.81 does not say what a decoder shows (#208).
 */
class JpegDamageOracleTest {

    private val dir = Files.createTempDirectory("jpeg-damage").toFile()

    private val width = 97
    private val height = 61

    private fun cjpeg(vararg options: String): ByteArray {
        assumeTrue("cjpeg and djpeg not found", Tools.hasAll("cjpeg", "djpeg"))
        val ppm = File(dir, "in.ppm")
        val pixels = ByteArray(width * height * 3)
        for (y in 0 until height) for (x in 0 until width) {
            val at = (y * width + x) * 3
            pixels[at] = (x * 2 + y).toByte()
            pixels[at + 1] = (y * 4).coerceAtMost(255).toByte()
            pixels[at + 2] = if ((x / 9 + y / 7) % 2 == 0) 40 else 200.toByte()
        }
        ppm.writeBytes("P6\n$width $height\n255\n".toByteArray() + pixels)
        val out = File(dir, "out.jpg")
        val process = ProcessBuilder(listOf(Tools.require("cjpeg").path, *options, "-outfile", out.path, ppm.path)).redirectErrorStream(true).start()
        val text = process.inputStream.readBytes().decodeToString()
        assertEquals(0, process.waitFor(), text)
        return out.readBytes()
    }

    /** What djpeg makes of [jpeg]. It writes the picture of a damaged file and exits with 2, its code for a warning. */
    private fun djpeg(jpeg: ByteArray): IntArray {
        val file = File(dir, "damaged.jpg").apply { writeBytes(jpeg) }
        val process = ProcessBuilder(Tools.require("djpeg").path, "-dct", "int", file.path).redirectError(File(dir, "log")).start()
        val ppm = process.inputStream.readBytes()
        process.waitFor()
        val at = ppm.size - width * height * 3
        assertTrue(at > 0, "djpeg wrote no picture: ${File(dir, "log").readText()}")
        return IntArray(width * height) { i -> (0..2).fold(0xFF) { v, c -> (v shl 8) or (ppm[at + 3 * i + c].toInt() and 0xFF) } }
    }

    /** Holds the decode of [jpeg] to djpeg's, but for the pixels that [missing] says no block of the file gives. */
    private fun check(name: String, jpeg: ByteArray, bound: Int = 3, missing: (x: Int, y: Int) -> Boolean = { _, _ -> false }) {
        val expected = djpeg(jpeg)
        val actual = ImageKodec.decode(jpeg).argb
        var worst = 0
        for (i in expected.indices) if (!missing(i % width, i / width)) for (shift in intArrayOf(0, 8, 16)) {
            worst = maxOf(worst, abs(((expected[i] shr shift) and 0xFF) - ((actual[i] shr shift) and 0xFF)))
        }
        assertTrue(worst <= bound, "$name: $worst levels from djpeg")
    }

    private fun restarts(jpeg: ByteArray): List<Int> =
        (0 until jpeg.size - 1).filter { jpeg[it] == 0xFF.toByte() && (jpeg[it + 1].toInt() and 0xFF) in 0xD0..0xD7 }

    @Test
    fun aLostRestartInterval() {
        val jpeg = cjpeg("-quality", "85", "-restart", "2B")
        check("whole", jpeg)
        val at = restarts(jpeg)
        val first = at.size / 2
        val across = (width + 15) / 16
        for (lost in 1..2) {
            // Two MCUs of 16 by 16 an interval. libjpeg-turbo repeats the last MCU there, where this
            // decoder leaves gray, and the chroma upsampling carries either one pixel out.
            val gap = 2 * (first + 1) until 2 * (first + 1 + lost)
            check("$lost lost", jpeg.copyOf(at[first]) + jpeg.copyOfRange(at[first + lost], jpeg.size)) { x, y ->
                gap.any { x in it % across * 16 - 1..it % across * 16 + 16 && y in it / across * 16 - 1..it / across * 16 + 16 }
            }
        }
    }
}
