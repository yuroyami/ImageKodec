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
 * T.81 does not say what a decoder shows (#208, #209, #210).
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

    /** The offset just after the scan header that starts the data of [jpeg]'s first scan. */
    private fun firstScan(jpeg: ByteArray): Int {
        var at = 2
        while (true) {
            val end = at + 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
            if (jpeg[at + 1] == 0xDA.toByte()) return end
            at = end
        }
    }

    @Test
    fun aFileThatEndsEarly() {
        val baseline = cjpeg("-quality", "85")
        check("baseline without EOI", baseline.copyOf(baseline.size - 2))
        val scan = firstScan(baseline)
        for (tenth in 1..9) check("baseline cut at $tenth tenths", baseline.copyOf(scan + (baseline.size - scan) * tenth / 10))
        val progressive = cjpeg("-quality", "85", "-progressive")
        check("progressive without EOI", progressive.copyOf(progressive.size - 2))
        // djpeg smooths the blocks whose AC coefficients are missing, so the two part a little.
        check("progressive cut at half", progressive.copyOf(progressive.size / 2), bound = 16)
    }

    @Test
    fun aFileWithoutHuffmanTables() {
        check("no DHT", withoutSegments(cjpeg("-quality", "85"), 0xC4))
    }

    @Test
    fun strayBytesBeforeTheFrame() {
        val jpeg = cjpeg("-quality", "85")
        val frame = (0 until jpeg.size).first { jpeg[it] == 0xFF.toByte() && jpeg[it + 1] == 0xC0.toByte() }
        check("three stray bytes", jpeg.copyOf(frame) + "abc".toByteArray() + jpeg.copyOfRange(frame, jpeg.size))
    }

    @Test
    fun damagedBytesInTheScan() {
        for ((name, jpeg) in listOf("plain" to cjpeg("-quality", "85"), "restarts" to cjpeg("-quality", "85", "-restart", "2B"))) {
            val scan = firstScan(jpeg)
            for (k in 1..12) {
                val at = scan + (jpeg.size - 2 - scan) * k / 13
                // One bit, which moves the codes after it, never into or out of a marker.
                if (listOf(at - 1, at, at + 1).any { jpeg[it] == 0xFF.toByte() }) continue
                val damaged = jpeg.copyOf().also { it[at] = (it[at].toInt() xor 4).toByte() }
                if (damaged[at] == 0xFF.toByte()) continue
                check("$name, byte $at", damaged)
            }
        }
    }
}
