package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Motion Photo's video is found and removed, and the still decodes to the same pixels (#131). */
class MotionPhotoTest {

    private val bitmap = KiteBitmap(8, 8, IntArray(64) { 0xFF000000.toInt() or (it * 0x030507) })

    /** Bytes that stand for an MP4 video of [n] bytes: an ftyp box, then filler. */
    private fun video(n: Int) = ByteArray(n) { (it * 31).toByte() }.also {
        byteArrayOf(0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70).copyInto(it)
    }

    private fun googleXmp(videoLength: Int, gainMapLength: Int? = null): String =
        """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" xmlns:Container="http://ns.google.com/photos/1.0/container/" """ +
            """xmlns:Item="http://ns.google.com/photos/1.0/container/item/" GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" """ +
            """GCamera:MotionPhotoPresentationTimestampUs="500000"><Container:Directory><rdf:Seq>""" +
            """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/></rdf:li>""" +
            (gainMapLength?.let { """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="GainMap" Item:Length="$it"/></rdf:li>""" } ?: "") +
            """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength" Item:Padding="0"/></rdf:li>""" +
            """</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""

    @Test
    fun a_google_motion_photo_loses_its_video_and_keeps_its_pixels() {
        val clip = video(5000)
        val still = withXmp(ImageKodec.encodeJpeg(bitmap, 90), googleXmp(clip.size))
        val photo = still + clip
        val info = assertNotNull(ImageKodec.motionPhoto(photo))
        assertEquals(MotionPhotoInfo.Format.GOOGLE_MOTION_PHOTO, info.format)
        assertEquals(still.size, info.videoOffset)
        assertEquals(clip.size, info.videoLength)

        val cut = ImageKodec.removeMotion(photo)
        assertNull(ImageKodec.motionPhoto(cut), "the still photo still has a video")
        assertContentEquals(ImageKodec.decode(photo).argb, ImageKodec.decode(cut).argb)
        assertTrue(cut.size < still.size + 100, "the still photo is ${cut.size} bytes for a ${still.size}-byte JPEG")
        val xmp = assertNotNull(ImageKodec.readMetadata(cut).xmp)
        assertTrue("GCamera:MotionPhoto=\"0\"" in xmp, xmp)
        assertFalse("video/mp4" in xmp, "the video item stays in the directory")
        assertTrue("Item:Semantic=\"Primary\"" in xmp)
    }

    @Test
    fun a_gain_map_and_its_bytes_stay() {
        val clip = video(3000)
        val gainMap = ImageKodec.encodeJpeg(KiteBitmap(4, 4, IntArray(16) { 0xFF808080.toInt() }), 80)
        val still = withXmp(ImageKodec.encodeJpeg(bitmap, 90), googleXmp(clip.size, gainMap.size))
        val cut = ImageKodec.removeMotion(still + gainMap + clip)
        val xmp = assertNotNull(ImageKodec.readMetadata(cut).xmp)
        assertTrue("Item:Semantic=\"GainMap\"" in xmp, "the gain map item went")
        assertContentEquals(gainMap, cut.copyOfRange(cut.size - gainMap.size, cut.size), "the gain map's bytes went")
    }

    @Test
    fun the_older_micro_video_format_is_found_too() {
        val clip = video(2000)
        val xmp = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
            """<rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" GCamera:MicroVideo="1" GCamera:MicroVideoVersion="1" """ +
            """GCamera:MicroVideoOffset="${clip.size}" GCamera:MicroVideoPresentationTimestampUs="0"/></rdf:RDF></x:xmpmeta>"""
        val photo = withXmp(ImageKodec.encodeJpeg(bitmap, 90), xmp) + clip
        assertEquals(MotionPhotoInfo.Format.GOOGLE_MICRO_VIDEO, ImageKodec.motionPhoto(photo)?.format)
        val cut = ImageKodec.removeMotion(photo)
        assertFalse("MicroVideo" in ImageKodec.readMetadata(cut).xmp.orEmpty())
        assertNull(ImageKodec.motionPhoto(cut))
    }

    @Test
    fun a_samsung_trailer_is_cut_at_the_end_of_the_jpeg() {
        val still = ImageKodec.encodeJpeg(bitmap, 90)
        val clip = video(1500)
        val photo = still + "MotionPhoto_Data".encodeToByteArray() + clip
        val info = assertNotNull(ImageKodec.motionPhoto(photo))
        assertEquals(MotionPhotoInfo.Format.SAMSUNG, info.format)
        assertEquals(clip.size, info.videoLength)
        assertContentEquals(still, ImageKodec.removeMotion(photo))
    }

    @Test
    fun a_photo_saved_again_promises_no_video() {
        val large = KiteBitmap(200, 150, IntArray(200 * 150) { 0xFF000000.toInt() or (it * 40503 and 0xFFFFFF) })
        val photo = withXmp(ImageKodec.encodeJpeg(large, 90), googleXmp(3000)) + video(3000)
        val metadata = ImageKodec.readMetadata(photo)
        val files = listOf(
            ImageKodec.encodeJpeg(large, 85, metadata),
            ImageKodec.encodeJpeg(large, JpegEncodeOptions(quality = 85), metadata),
            ImageKodec.encodeAvif(bitmap, HeifEncodeOptions(quality = 60), metadata),
        )
        for (file in files) {
            assertNull(ImageKodec.motionPhoto(file))
            assertContentEquals(file, ImageKodec.removeMotion(file))
            val xmp = assertNotNull(ImageKodec.readMetadata(file).xmp)
            assertFalse("MotionPhoto=\"1\"" in xmp, xmp)
            assertFalse("Semantic=\"MotionPhoto\"" in xmp, xmp)
            assertTrue("Item:Semantic=\"Primary\"" in xmp, xmp)
        }
    }

    @Test
    fun an_item_of_the_directory_written_as_elements_goes_too() {
        val item = """<rdf:li rdf:parseType="Resource"><Container:Item rdf:parseType="Resource"><Item:Semantic>MotionPhoto</Item:Semantic>""" +
            """<Item:Length>700</Item:Length></Container:Item></rdf:li>"""
        val xmp = googleXmp(700).replace(Regex("""<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4".*?</rdf:li>"""), item)
        val photo = withXmp(ImageKodec.encodeJpeg(bitmap, 90), xmp) + video(700)
        assertEquals(700, ImageKodec.motionPhoto(photo)?.videoLength)
        assertFalse("Semantic>MotionPhoto" in assertNotNull(ImageKodec.readMetadata(ImageKodec.removeMotion(photo)).xmp))
    }

    @Test
    fun xmp_that_names_a_video_where_none_starts_is_not_believed() {
        val jpeg = ImageKodec.encodeJpeg(bitmap, 90)
        val micro = """<rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" GCamera:MicroVideo="1" GCamera:MicroVideoOffset="%"/>"""
        for (length in listOf(1, 7, 300, 1000, Int.MAX_VALUE)) for (xmp in listOf(googleXmp(length), micro.replace("%", "$length"))) {
            // An editor kept the packet and wrote no video, or another trailer.
            for (file in listOf(withXmp(jpeg, xmp), withXmp(jpeg, xmp) + ByteArray(300))) {
                assertNull(ImageKodec.motionPhoto(file), "length $length")
                assertContentEquals(file, ImageKodec.removeMotion(file))
            }
        }
        // The length of the whole file.
        var file = withXmp(jpeg, googleXmp(1000))
        file = withXmp(jpeg, googleXmp(file.size))
        assertNull(ImageKodec.motionPhoto(file))
        assertContentEquals(file, ImageKodec.removeMotion(file))
        // A video that would start inside the photo.
        val inside = withXmp(jpeg, googleXmp(1000) + "0000ftyp" + " ".repeat(1200))
        val at = (0..inside.size - 4).first { inside.copyOfRange(it, it + 4).contentEquals("ftyp".encodeToByteArray()) }
        val lying = withXmp(jpeg, googleXmp(inside.size - at + 4) + "0000ftyp" + " ".repeat(1200))
        assertEquals(inside.size, lying.size)
        assertNull(ImageKodec.motionPhoto(lying))
    }

    /** An Ultra HDR photo as [ImageKodec.encodeJpeg] writes it: the MPF segment first, then the gain map after the image. */
    private fun ultraHdr(): ByteArray {
        val gray = KiteBitmap(16, 16, IntArray(256) { 0xFF808080.toInt() })
        val gainMap = ImageKodec.encodeJpeg(gray, 90, ImageMetadata(xmp = """<x hdrgm:Version="1.0" hdrgm:GainMapMax="2"/>"""))
        val main = KiteBitmap(64, 64, IntArray(4096) { 0xFF000000.toInt() or (it * 40503 and 0xFFFFFF) })
        return ImageKodec.encodeJpeg(main, 90, ImageMetadata(gainMap = GainMap(gainMap)))
    }

    @Test
    fun the_gain_map_of_a_samsung_photo_stays() {
        val photo = ultraHdr()
        val index = "SEFH".encodeToByteArray() + ByteArray(20) + byteArrayOf(24, 0, 0, 0) + "SEFT".encodeToByteArray()
        val file = photo + "MotionPhoto_Data".encodeToByteArray() + ByteArray(500) { 7 } + index
        val info = assertNotNull(ImageKodec.motionPhoto(file))
        assertEquals(MotionPhotoInfo.Format.SAMSUNG, info.format)
        assertEquals(photo.size + 16, info.videoOffset)
        assertEquals(500, info.videoLength)
        assertContentEquals(photo, ImageKodec.removeMotion(file))
    }

    /** [jpeg], from [ultraHdr], with [xmp] in a segment after its MPF segment, whose offset to the gain map grows by it. */
    private fun withXmpAfterMpf(jpeg: ByteArray, xmp: String): ByteArray {
        val mpf = (0 until jpeg.size - 4).first { jpeg.copyOfRange(it, it + 4).contentEquals(byteArrayOf(0x4D, 0x50, 0x46, 0)) }
        val segment = withXmp(byteArrayOf(0xFF.toByte(), 0xD8.toByte()), xmp).let { it.copyOfRange(2, it.size) }
        val end = mpf - 4 + 90
        val out = jpeg.copyOfRange(0, end) + segment + jpeg.copyOfRange(end, jpeg.size)
        // The offset of the second MP Entry: 50 bytes of header and directory, one entry of 16, attributes and size.
        val at = mpf + 4 + 50 + 16 + 8
        val offset = (0..3).fold(0) { v, i -> (v shl 8) or (out[at + i].toInt() and 0xFF) } + segment.size
        for (i in 0..3) out[at + i] = (offset ushr (24 - 8 * i)).toByte()
        return out
    }

    @Test
    fun the_gain_map_is_found_after_the_video_goes_whatever_the_order_of_the_segments() {
        val photo = ultraHdr()
        val gainMap = assertNotNull(ImageKodec.readMetadata(photo).gainMap).jpeg
        val clip = video(100)
        for (still in listOf(withXmp(photo, googleXmp(clip.size, gainMap.size)), withXmpAfterMpf(photo, googleXmp(clip.size, gainMap.size)))) {
            assertContentEquals(gainMap, ImageKodec.readMetadata(still).gainMap?.jpeg)
            val cut = ImageKodec.removeMotion(still + clip)
            assertTrue(cut.size < still.size)
            assertContentEquals(gainMap, ImageKodec.readMetadata(cut).gainMap?.jpeg)
            assertContentEquals(gainMap, cut.copyOfRange(cut.size - gainMap.size, cut.size))
            assertContentEquals(ImageKodec.decode(photo).argb, ImageKodec.decode(cut).argb)
            // The first MP Entry gives the size of the main image as it is now.
            val mpf = (0 until cut.size - 4).first { cut.copyOfRange(it, it + 4).contentEquals(byteArrayOf(0x4D, 0x50, 0x46, 0)) }
            assertEquals(cut.size - gainMap.size, (0..3).fold(0) { v, i -> (v shl 8) or (cut[mpf + 4 + 50 + 4 + i].toInt() and 0xFF) })
        }
    }

    @Test
    fun a_photo_without_a_video_comes_back_as_it_is() {
        val still = ImageKodec.encodeJpeg(bitmap, 90)
        assertNull(ImageKodec.motionPhoto(still))
        assertContentEquals(still, ImageKodec.removeMotion(still))
    }
}
