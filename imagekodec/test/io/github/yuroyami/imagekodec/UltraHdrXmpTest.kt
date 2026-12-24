package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.UltraHdr
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The gain map fields of an XMP packet go in one pass, since a caller may hand an encoder megabytes of hostile text. */
class UltraHdrXmpTest {

    // The regexes the scan replaced: right, and quadratic on text like the packets below.
    private val directory = Regex("""<Container:Directory>[\s\S]*?</Container:Directory>""")
    private val field = Regex("""[ \t\n\u000B\u000C\r]+(?:xmlns:)?hdrgm(?::\w+)?="[^"]*"""")
    private val element = Regex("""<hdrgm:(\w+)\b[^>]*?(?:/>|>[\s\S]*?</hdrgm:\1>)""")

    private fun byRegex(xmp: String): String {
        if (!xmp.contains("hdrgm") && !xmp.contains("GainMap") || xmp.contains("hdrgm:GainMapMax")) return xmp
        return directory.replace(element.replace(field.replace(xmp, ""), "")) { if (it.value.contains("GainMap")) "" else it.value }
    }

    private fun check(xmp: String) {
        assertEquals(byRegex(xmp), UltraHdr.withoutHdr(xmp), xmp)
        val list = UltraHdr.withDirectory("<Container:Directory>GainMap</Container:Directory>", 77)
        assertEquals(directory.replace(xmp) { if (it.value.contains("GainMap")) list else it.value }, UltraHdr.withDirectory(xmp, 77), xmp)
    }

    @Test
    fun realPacketsLoseTheSameBytes() {
        val elements = """<rdf:Description rdf:about="" xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/">
            <hdrgm:Version>1.0</hdrgm:Version><hdrgm:BaseRenditionIsHDR>False</hdrgm:BaseRenditionIsHDR>
            <hdrgm:GainMapMin><rdf:Seq><rdf:li>-0.1</rdf:li><rdf:li>0.2</rdf:li></rdf:Seq></hdrgm:GainMapMin>
            <hdrgm:Gamma rdf:resource="x"/><dc:title>kept</dc:title></rdf:Description>""" + " ".repeat(2048) + """<?xpacket end="w"?>"""
        val packets = listOf(GainMapTest().primaryXmp, GainMapTest().gainMapXmp, elements, motionPhotoXmp(1000, 500), motionPhotoXmp(1000))
        for (xmp in packets) {
            check(xmp)
            check(xmp.replace("><", ">\n  <").replace(" ", "\r\n\t "))
        }
        val still = UltraHdr.withoutHdr(elements)
        assertTrue("hdrgm" !in still && "<dc:title>kept</dc:title>" in still, still)
    }

    @Test
    fun anyOrderOfThePartsGivesWhatTheRegexesGave() {
        val parts = listOf(
            " ", "\n\t", "xmlns:", "hdrgm", ":", "hdrgm:a", "=\"", "\"", "x", "hdrgm=\"u\"", " hdrgm:Version=\"1.0\"", " xmlns:hdrgm=\"u\"",
            "<hdrgm:a", "<hdrgm:a>", "<hdrgm:ab>", "<hdrgm:a/>", "<hdrgm:a b=\"c\"/>", "</hdrgm:a>", "</hdrgm:ab>", "</hdrgm:", "/", ">", "/>", "-", "<b>",
            "<Container:Directory>", "</Container:Directory>", "GainMap",
        )
        val random = Random(130)
        repeat(20_000) { check(buildString { repeat(1 + random.nextInt(24)) { append(parts[random.nextInt(parts.size)]) } }) }
    }

    @Test
    fun megabytesOfHostileXmpTakeOnePass() {
        val size = 1 shl 20
        fun filled(start: String, part: (Int) -> String) = buildString {
            append(start)
            var i = 0
            while (length < size) append(part(i++))
        }
        val packets = mapOf(
            "blanks" to "hdrgm" + " ".repeat(size),
            "tags never ended" to filled("hdrgm ") { "<hdrgm:a " },
            "tags that end at the last byte" to filled("hdrgm ") { "<hdrgm:a " } + ">",
            "elements never closed" to filled("hdrgm ") { "<hdrgm:a$it>" },
            "directories never closed" to filled("GainMap ") { "<Container:Directory>" },
            "fields with no quote" to filled("hdrgm ") { " hdrgm:a=" },
            "one long name" to "hdrgm:" + "a".repeat(size),
        )
        val bitmap = KiteBitmap(8, 8, IntArray(64) { 0xFF808080.toInt() })
        for ((name, xmp) in packets) {
            // Linear work takes well under a second; the regexes took over a minute for a sixteenth of it.
            val time = measureTime { ImageKodec.encodeJpeg(bitmap, 90, ImageMetadata(xmp = xmp)) }
            assertTrue(time < 30.seconds, "$name: $time")
        }
    }

    @Test
    fun imagesThatOverlapAreNotReadAgainAndAgain() {
        // 4000 entries that all name the same large image, which is no gain map.
        val count = 4000
        val image = ByteArray(4 shl 20).also { hex("ffd8ffda").copyInto(it) }
        val body = 4 + 8 + 2 + 12 + 4 + count * 16
        val mpf = ByteArray(body)
        fun put(at: Int, vararg bytes: Int) = bytes.forEachIndexed { i, b -> mpf[at + i] = b.toByte() }
        fun long(at: Int, v: Int) = put(at, v ushr 24, v ushr 16, v ushr 8, v)
        put(0, 0x4D, 0x50, 0x46, 0, 0x4D, 0x4D, 0, 0x2A); long(8, 8)
        put(12, 0, 1, 0xB0, 2, 0, 7); long(18, count * 16); long(22, 26)
        val tiff = 2 + 4 + 4
        val start = 2 + 4 + body + 2
        for (i in 1 until count) { long(4 + 26 + i * 16 + 4, image.size); long(4 + 26 + i * 16 + 8, start - tiff) }
        val file = hex("ffd8") + jpegSegment(0xE2, mpf) + hex("ffd9") + image
        val time = measureTime { assertEquals(null, ImageKodec.readMetadata(file).gainMap) }
        assertTrue(time < 5.seconds, "$time")
    }
}
