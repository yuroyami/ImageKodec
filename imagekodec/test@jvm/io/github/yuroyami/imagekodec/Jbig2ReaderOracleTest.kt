package io.github.yuroyami.imagekodec

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The pages of [Jbig2Fixtures] against PDFium, poppler and jbig2dec (#273). `Jbig2FixturesTest` holds
 * this decoder to the pixels each page was written from; here the other decoders say whether those are
 * the pixels the data means. One reader is not enough: jbig2dec shares a mistake this decoder made
 * (#207). PDFium and poppler take the pages as the images of one PDF.
 */
class Jbig2ReaderOracleTest {

    private val fixtures = Jbig2Fixtures.all

    /** The names of the fixtures a reader draws otherwise than they were written, given its page of each. */
    private fun check(reader: Jbig2Reader, page: (Int, Jbig2Fixture) -> BooleanArray?) {
        val wrong = ArrayList<String>()
        var right = 0
        for ((i, f) in fixtures.withIndex()) {
            if (reader !in f.readers) continue
            if (page(i, f).contentEquals(black(f))) right++ else wrong += f.name
        }
        assertTrue(wrong.isEmpty(), "$reader draws other pixels for: ${wrong.joinToString()}")
        println("$right JBIG2 pages: $reader draws each as the writer did")
    }

    /** The pixels [f] was written from, true where black. */
    private fun black(f: Jbig2Fixture): BooleanArray {
        val stride = (f.width + 7) / 8
        return BooleanArray(f.width * f.height) { i ->
            val x = i % f.width
            (f.expected[i / f.width * stride + x / 8].toInt() shr (7 - x % 8)) and 1 == 0
        }
    }

    /** A PDF whose page i holds fixture i alone, as a `JBIG2Decode` image at one point a pixel. */
    private fun pdf(): ByteArray {
        val out = ByteArrayOutputStream()
        val at = ArrayList<Int>()
        fun text(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun obj(dictionary: String, stream: ByteArray? = null): Int {
            at += out.size()
            text("${at.size} 0 obj<<$dictionary${if (stream == null) "" else "/Length ${stream.size}"}>>")
            if (stream != null) { text("stream\n"); out.write(stream); text("\nendstream") }
            text(" endobj\n")
            return at.size
        }
        text("%PDF-1.5\n")
        obj("/Type/Catalog/Pages 2 0 R")
        // Four objects a page, the page itself the last of them.
        val pages = fixtures.indices.joinToString(" ") { "${6 + 4 * it} 0 R" }
        obj("/Type/Pages/Count ${fixtures.size}/Kids[$pages]")
        for (f in fixtures) {
            val globals = obj("", f.globals ?: ByteArray(0))
            val parms = if (f.globals == null) "" else "/DecodeParms<</JBIG2Globals $globals 0 R>>"
            val image = obj(
                "/Type/XObject/Subtype/Image/Width ${f.width}/Height ${f.height}/ColorSpace/DeviceGray" +
                    "/BitsPerComponent 1/Filter/JBIG2Decode$parms", f.stream,
            )
            val content = obj("", "${f.width} 0 0 ${f.height} 0 0 cm /I Do".toByteArray())
            obj("/Type/Page/Parent 2 0 R/MediaBox[0 0 ${f.width} ${f.height}]/Resources<</XObject<</I $image 0 R>>>>/Contents $content 0 R")
        }
        val xref = out.size()
        text("xref\n0 ${at.size + 1}\n0000000000 65535 f \n")
        for (offset in at) text("${offset.toString().padStart(10, '0')} 00000 n \n")
        text("trailer<</Size ${at.size + 1}/Root 1 0 R>>\nstartxref\n$xref\n%%EOF")
        return out.toByteArray()
    }

    private fun inDirectory(test: (File) -> Unit) {
        val dir = Files.createTempDirectory("imagekodec-jbig2-readers").toFile()
        try {
            test(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun popplerDrawsEveryPageAsItWasWritten() {
        assumeTrue("poppler's pdfimages is not installed", Tools.hasAll("pdfimages"))
        inDirectory { dir ->
            File(dir, "pages.pdf").writeBytes(pdf())
            val run = BilevelOracleSupport.run(dir, Tools.require("pdfimages").path, "pages.pdf", "page")
            assertEquals(0, run.exit, run.log)
            check(Jbig2Reader.Poppler) { i, f ->
                val (w, h, page) = BilevelOracleSupport.readPbm(File(dir, "page-${i.toString().padStart(3, '0')}.pbm"))
                page.takeIf { w == f.width && h == f.height }
            }
        }
    }

    @Test
    fun pdfiumDrawsEveryPageAsItWasWritten() {
        assumeTrue("python3 is not installed", Tools.hasAll("python3"))
        inDirectory { dir ->
            val python = Tools.require("python3").path
            val installed = BilevelOracleSupport.run(dir, python, "-c", "import pypdfium2").exit == 0
            if (!installed && System.getenv(Tools.REQUIRE_ENV) == "1") error("python3 has no pypdfium2, and ${Tools.REQUIRE_ENV}=1 forbids skipping")
            assumeTrue("python3 has no pypdfium2", installed)
            File(dir, "pages.pdf").writeBytes(pdf())
            val run = BilevelOracleSupport.run(dir, python, "-c", PDFIUM_SCRIPT)
            assertEquals(0, run.exit, run.log)
            check(Jbig2Reader.PDFium) { i, f ->
                // One byte a pixel, or no file when PDFium refuses the image.
                val page = File(dir, "$i.gray").takeIf { it.exists() }?.readBytes()
                page?.takeIf { it.size == f.width * f.height }?.let { gray -> BooleanArray(gray.size) { gray[it].toInt() and 0xFF < 128 } }
            }
        }
    }

    @Test
    fun jbig2decDrawsEveryPageAsItWasWritten() {
        assumeTrue("jbig2dec is not installed", Tools.hasAll("jbig2dec"))
        inDirectory { dir ->
            check(Jbig2Reader.Jbig2dec) { _, f ->
                File(dir, "page.jb2").writeBytes(f.stream)
                val output = File(dir, "page.pbm").apply { delete() }
                val inputs = if (f.globals == null) arrayOf("page.jb2") else arrayOf("globals.jb2", "page.jb2")
                f.globals?.let { File(dir, "globals.jb2").writeBytes(it) }
                val run = BilevelOracleSupport.run(dir, Tools.require("jbig2dec").path, "-e", "-t", "pbm", "-o", output.name, *inputs)
                if (run.exit != 0 || !output.exists()) return@check null
                val (w, h, page) = BilevelOracleSupport.readPbm(output)
                page.takeIf { w == f.width && h == f.height }
            }
        }
    }

    private companion object {
        /** Writes the image of page i of pages.pdf to i.gray, a byte a pixel, as PDFium's own image decoder gives it. */
        const val PDFIUM_SCRIPT = """
import pypdfium2, pypdfium2.raw as raw
for i, page in enumerate(pypdfium2.PdfDocument("pages.pdf")):
    for image in page.get_objects():
        if image.type != raw.FPDF_PAGEOBJ_IMAGE: continue
        try: bitmap = image.get_bitmap(render=False)
        except pypdfium2.PdfiumError: continue
        step = bitmap.stride // bitmap.width if bitmap.format != raw.FPDFBitmap_Gray else 1
        data = bytes(bitmap.buffer)
        with open(f"{i}.gray", "wb") as out:
            for y in range(bitmap.height):
                out.write(data[y * bitmap.stride:y * bitmap.stride + bitmap.width * step:step])
"""
    }
}
