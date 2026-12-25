package io.github.yuroyami.imagekodec

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * PNG and WebP files that ExifTool tagged with each orientation, against Pillow's
 * `ImageOps.exif_transpose` (#213): the size and the pixels of the upright picture are the same.
 */
class ExifOrientationOracleTest {

    private val dir = createTempDirectory("orientation-oracle").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun run(vararg command: String): ByteArray {
        val p = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.readBytes()
        check(p.waitFor(120, TimeUnit.SECONDS) && p.exitValue() == 0) { "${command.joinToString(" ")} failed" }
        return out
    }

    private val script = """
import sys, struct
from PIL import Image, ImageOps
im = Image.open(sys.argv[1])
im.load()
im = ImageOps.exif_transpose(im).convert('RGBA')
sys.stdout.buffer.write(struct.pack('>ii', *im.size) + im.tobytes())
""".trimIndent()

    @Test
    fun aTaggedFileIsTurnedAsPillowTurnsIt() {
        assumeTrue(Tools.hasAll("python3", "exiftool"))
        val python = Tools.require("python3").path
        val pillow = ProcessBuilder(python, "-c", "import PIL").start().waitFor() == 0
        if (!pillow && System.getenv(Tools.REQUIRE_ENV) == "1") error("python3 has no Pillow, and ${Tools.REQUIRE_ENV}=1 forbids skipping")
        assumeTrue("python3 has no Pillow", pillow)

        val picture = KiteBitmap(24, 14, IntArray(24 * 14) { (0xFF shl 24) or (it * 0x050B07 and 0xFFFFFF) })
        for ((name, bytes) in listOf("picture.png" to ImageKodec.encodePng(picture), "picture.webp" to ImageKodec.encodeWebpLossless(picture))) {
            for (o in Orientation.entries) {
                val file = File(dir, name).apply { writeBytes(bytes) }
                run(Tools.require("exiftool").path, "-q", "-overwrite_original", "-n", "-EXIF:Orientation=${o.exifValue}", file.path)
                val tagged = file.readBytes()
                assertEquals(o, ImageKodec.probe(tagged).orientation, name)
                val got = ImageKodec.decode(tagged, applyOrientation = true)
                val want = java.nio.ByteBuffer.wrap(run(python, "-c", script, file.path))
                assertEquals(want.getInt() to want.getInt(), got.width to got.height, "$name, $o")
                val rgba = ByteArray(want.remaining()).also { want.get(it) }
                assertContentEquals(rgba, ByteArray(rgba.size) { (got.argb[it / 4] ushr intArrayOf(16, 8, 0, 24)[it % 4]).toByte() }, "$name, $o")
            }
        }
    }
}
