package io.github.yuroyami.imagekodec

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The pages that list the formats name every one of [ImageFormat] (#231). */
class FormatListTest {

    /** Exhaustive, so that a new format does not compile until it has a name here. */
    private fun name(format: ImageFormat): Regex = when (format) {
        // "JPEG" is the start of three other names too.
        ImageFormat.JPEG -> Regex("""\bJPEG\b(?! (2000|XL|XR))""")
        ImageFormat.WEBP -> Regex("""\bWebP\b""")
        ImageFormat.JP2 -> Regex("""\bJPEG 2000\b""")
        ImageFormat.JXL -> Regex("""\bJPEG XL\b""")
        ImageFormat.JXR -> Regex("""\bJPEG XR\b""")
        ImageFormat.PNG, ImageFormat.GIF, ImageFormat.BMP, ImageFormat.TIFF, ImageFormat.AVIF, ImageFormat.HEIC -> Regex("""\b${format.name}\b""")
    }

    private fun read(path: String): String = listOf(File("../$path"), File(path)).first { it.isFile }.readText()

    /** The first cell of each table row of [path]. */
    private fun rows(path: String): String =
        read(path).lines().filter { it.startsWith("| ") }.joinToString("\n") { it.split('|')[1] }

    private fun check(place: String, text: String) =
        assertEquals(emptyList(), ImageFormat.entries.filterNot { name(it) in text }, "$place does not name these")

    @Test
    fun everyListOfFormatsIsWhole() {
        check("the table of README.md", rows("README.md"))
        check("the introduction of README.md", read("README.md").substringBefore("\n## "))
        check("the table of docs/decoding.md", rows("docs/decoding.md"))
        check("the introduction of docs/index.md", read("docs/index.md").substringBefore("</div>"))
        check("the description of mkdocs.yml", read("mkdocs.yml").lines().first { it.startsWith("site_description:") })
        check("imagekodec/Module.md", read("imagekodec/Module.md"))
        check("the POM description of imagekodec/module.yaml", read("imagekodec/module.yaml").substringAfter("description: >-").substringBefore("\n\n"))
    }
}
