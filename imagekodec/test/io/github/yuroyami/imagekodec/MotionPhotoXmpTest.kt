package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The XMP of a Motion Photo is read and rewritten in one pass, since a small file can hold megabytes of it (#212). */
class MotionPhotoXmpTest {

    private val bitmap = KiteBitmap(8, 8, IntArray(64) { 0xFF808080.toInt() })

    private fun filled(size: Int, part: (Int) -> String): String = buildString(size + 100) {
        append("MotionPhoto ")
        var i = 0
        while (length < size) append(part(i++))
    }

    @Test
    fun megabytesOfHostileXmpTakeOnePass() {
        val size = 1 shl 20
        val camera = "http://ns.google.com/photos/1.0/camera/"
        val item = "http://ns.google.com/photos/1.0/container/item/"
        val packets = mapOf(
            "list items never closed" to filled(size) { "<rdf:li " },
            "prefixes of the camera namespace" to filled(size) { "xmlns:a$it=\"$camera\" " },
            "prefixes, then list items" to filled(size / 2) { "xmlns:a$it=\"$item\" " } + filled(size / 2) { "<rdf:li a:b=\"\"></rdf:li>" },
            "directories never closed" to filled(size) { "<Container:Directory>" },
            "elements never closed" to filled(size) { "<Camera:MicroVideo>" },
            "attributes never closed" to filled(size) { "Camera:MicroVideo= \"" },
            "blanks" to "Camera:MotionPhoto xmlns:a" + " ".repeat(size),
            "one long name" to "MotionPhoto:" + "a".repeat(size) + ":" + "xmlns".repeat(size / 5),
        )
        for ((name, xmp) in packets) {
            val time = measureTime {
                ImageKodec.encodeJpeg(bitmap, 90, ImageMetadata(xmp = xmp))
                val file = ImageKodec.encodeAvif(bitmap, HeifEncodeOptions(quality = 50), ImageMetadata(xmp = xmp))
                // The reader walks the same packet once a video box follows.
                assertNull(ImageKodec.motionPhoto(file + byteArrayOf(0, 0, 0, 8) + "mpvd".encodeToByteArray()), name)
            }
            // Linear work takes well under a second; the quadratic one took minutes.
            assertTrue(time < 30.seconds, "$name: $time")
        }
    }

    /** The XMP that an encode of [xmp] writes. */
    private fun written(xmp: String): String? =
        ImageKodec.readMetadata(ImageKodec.encodeJpeg(bitmap, 90, ImageMetadata(xmp = xmp))).xmp

    @Test
    fun everyPrefixAndFormOfTheFieldsGoes() {
        val ns = "xmlns:A=\"http://ns.google.com/photos/1.0/camera/\"\n xmlns:B.b = \"http://ns.google.com/photos/1.0/camera/\" " +
            "xmlns:I=\"http://ns.google.com/photos/1.0/container/item/\""
        assertEquals(
            "<d $ns A:MotionPhoto=\"0\" B.b:MotionPhoto = \"0\" x:MicroVideo=\"1\"><B.b:MotionPhoto>0</B.b:MotionPhoto>" +
                "<rdf:list/><rdf:li I:Semantic=\"GainMap\"/></rdf:li></d>",
            written(
                "<d $ns A:MotionPhoto=\"1\" B.b:MotionPhoto = \" 1 \" A:MicroVideo=\"1\"\tB.b:MicroVideoOffset = \"5\" x:MicroVideo=\"1\">" +
                    "<B.b:MotionPhoto> 1 </B.b:MotionPhoto><GCamera:MicroVideoVersion>1</GCamera:MicroVideoVersion>" +
                    "<rdf:list/><rdf:li I:Semantic=\"GainMap\"/></rdf:li><rdf:li\n I:Semantic=\"MotionPhoto\"></rdf:li></d>",
            ),
        )
    }
}
