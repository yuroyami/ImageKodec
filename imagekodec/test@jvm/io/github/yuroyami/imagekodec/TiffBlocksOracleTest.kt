package io.github.yuroyami.imagekodec

import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The strips of [TiffBlocksTest]read as libtiff's
 * RGBA interface (`tiff2rgba`) reads it. Skips cleanly when the tools are absent.
 */
class TiffBlocksOracleTest {

    private fun run(vararg args: String) {
        val log = temp(".log")
        val process = ProcessBuilder(*args).redirectErrorStream(true).redirectOutput(log).start()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("${args[0]} did not end")
        }
        assertEquals(0, process.exitValue(), "${args.joinToString(" ")}: ${log.readText()}")
    }

    private fun temp(ext: String) = File.createTempFile("kite-blocks", ext).apply { deleteOnExit() }

    private fun assertAsLibtiff(bytes: ByteArray, label: String, tolerance: Int = 0) {
        val input = temp(".tif").apply { writeBytes(bytes) }
        val output = temp(".tif")
        run(Tools.require("tiff2rgba").path, "-c", "none", input.path, output.path)
        val reference = assertNotNull(ImageIO.read(output), label)
        val ours = ImageKodec.decode(bytes)
        assertEquals(reference.width to reference.height, ours.width to ours.height, label)
        for (y in 0 until ours.height) for (x in 0 until ours.width) {
            val expected = reference.getRGB(x, y)
            for (shift in intArrayOf(24, 16, 8, 0)) {
                val d = abs(((expected ushr shift) and 0xFF) - ((ours[x, y] ushr shift) and 0xFF))
                assertTrue(d <= tolerance, "$label at $x, $y: ${expected.toUInt().toString(16)}, was ${ours[x, y].toUInt().toString(16)}")
            }
        }
        input.delete()
        output.delete()
    }

    /** libtiff converts YCbCr through 16-bit fixed-point tables, a level away from the exact conversion on some values. */
    @Test
    fun subsampledYcbcrStripsMatchLibtiff() {
        assumeTrue("tiff2rgba not installed", Tools.hasAll("tiff2rgba"))
        for ((subH, subV) in listOf(2 to 1, 4 to 1, 1 to 2, 2 to 2, 4 to 2, 4 to 4)) {
            // libtiff before 4.7.2 misreads the clipped unit at the right of 4:4 rows (see TiffOracleTest),
            // so those pages end on a whole one; TiffBlocksTest checks the clipped ones.
            val width = if (subV == 4) 96 else 97
            // 61 rows make the last strip shorter than the others at each of these heights.
            for (rows in listOf(4, 8, 16, 61)) for (compression in listOf(1, 8)) {
                assertAsLibtiff(TiffBlocksTest.Subsampled(width, 61, subH, subV, rows, compression).file,
                    "$subH x $subV, $rows rows a strip, compression $compression", tolerance = 1)
            }
        }
    }

    @Test
    fun paddedStripsMatchLibtiff() {
        assumeTrue("tiff2rgba not installed", Tools.hasAll("tiff2rgba"))
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) {
            assertAsLibtiff(TiffBlocksTest().paddedStrips(compression), "compression $compression")
            assertAsLibtiff(TiffBlocksTest().overfullStrip(compression), "compression $compression, 300 rows for 10")
        }
    }

    @Test
    fun aStripWithoutAByteCountMatchesLibtiff() {
        assumeTrue("tiff2rgba not installed", Tools.hasAll("tiff2rgba"))
        for (compression in listOf(1, 5, 8, 32773, 34925, 50000)) {
            val page = TiffBlocksTest().wholePage(compression)
            assertAsLibtiff(tiffFile(page), "compression $compression, no tag")
            assertAsLibtiff(tiffFile(TiffPage(page.tags, page.strips, listOf(0))), "compression $compression, a count of 0")
        }
    }

    @Test
    fun oneSampleFormatForThreeSamplesMatchesLibtiff() {
        assumeTrue("tiff2rgba not installed", Tools.hasAll("tiff2rgba"))
        val page = TiffBlocksTest().wholePage(1)
        assertAsLibtiff(tiffFile(TiffPage(page.tags + (339 to listOf(1)), page.strips)), "SampleFormat 1")
    }
}
