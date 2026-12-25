package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The EXIF orientation of a PNG and a WebP turns the picture as a JPEG's does, in every decode call (#213). */
class ExifOrientationTest {

    private fun picture(seed: Int) = KiteBitmap(24, 14, IntArray(24 * 14) { (0xFF shl 24) or ((it * 0x050B07 + seed * 0x3355) and 0xFFFFFF) })

    private fun metadata(orientation: Int) = ImageMetadata(exif = MetadataFixtures.exif(orientation))

    private val moving = KiteAnimation(24, 14, listOf(KiteFrame(picture(0), 40, 4), KiteFrame(picture(9), 50, 5)), loopCount = 0)

    /** [png] with its eXIf chunk after the image data, where PNG allows it too. */
    internal fun exifLast(png: ByteArray): ByteArray {
        var at = 8
        while (png.decodeToString(at + 4, at + 8) != "eXIf") at += 12 + be32(png, at)
        val end = at + 12 + be32(png, at)
        val iend = png.size - 12
        return png.copyOfRange(0, at) + png.copyOfRange(end, iend) + png.copyOfRange(at, end) + png.copyOfRange(iend, png.size)
    }

    private fun be32(d: ByteArray, at: Int) = (0 until 4).fold(0) { v, i -> (v shl 8) or (d[at + i].toInt() and 0xFF) }

    /** Files that hold [picture] as stored, with the tag [orientation]. */
    private fun files(orientation: Int): List<Pair<String, ByteArray>> {
        val m = metadata(orientation)
        return listOf(
            "PNG" to ImageKodec.encodePng(picture(0), m),
            "PNG with its eXIf last" to exifLast(ImageKodec.encodePng(picture(0), m)),
            "interlaced PNG" to ImageKodec.encodePng(picture(0), PngEncodeOptions(interlace = true), m),
            "APNG" to ImageKodec.encodePng(moving, PngEncodeOptions(), m),
            "WebP" to ImageKodec.encodeWebpLossless(picture(0), m),
            "lossy WebP" to ImageKodec.encodeWebp(picture(0), WebpEncodeOptions(quality = 80), m),
            "animated WebP" to ImageKodec.encodeWebp(moving, WebpEncodeOptions(lossless = true), m),
        )
    }

    private fun assertSame(want: KiteBitmap, got: KiteBitmap, label: String) {
        assertEquals(want.width to want.height, got.width to got.height, label)
        assertContentEquals(want.argb, got.argb, label)
    }

    @Test
    fun everyDecodeCallTurnsThePicture() {
        for (o in Orientation.entries) for ((name, data) in files(o.exifValue)) {
            val label = "$name, $o"
            val info = ImageKodec.probe(data)
            assertEquals(o, info.orientation, label)
            assertEquals(24 to 14, info.width to info.height, label)

            val stored = ImageKodec.decode(data)
            assertEquals(24 to 14, stored.width to stored.height, label)
            val upright = stored.oriented(o)
            assertSame(upright, ImageKodec.decode(data, applyOrientation = true), label)
            assertSame(upright, ImageKodec.decodePage(data, 0, applyOrientation = true), "$label: page")
            assertSame(upright, ImageKodec.decode16(data, applyOrientation = true).toBitmap(), "$label: 16 bits")
            assertSame(upright.scaled(9, 9), ImageKodec.decodeScaled(data, 9, 9, applyOrientation = true), "$label: scaled")
            val w = upright.width / 2
            val h = upright.height / 2
            assertSame(upright.downscaledTo(w, h), ImageKodec.decodeDownscaledTo(data, w, h, applyOrientation = true), "$label: downscaled")

            val frames = ImageKodec.decodeAnimation(data).frames.map { it.bitmap.oriented(o) }
            val whole = ImageKodec.decodeAnimation(data, applyOrientation = true)
            val small = ImageKodec.decodeAnimationDownscaledTo(data, w, h, applyOrientation = true)
            assertEquals(info.displayWidth to info.displayHeight, whole.width to whole.height, label)
            val handed = ArrayList<KiteBitmap>()
            ImageKodec.decodeAnimationFrames(data, applyOrientation = true) { handed += it.bitmap }
            assertEquals(frames.size, whole.frames.size, label)
            assertEquals(frames.size, handed.size, label)
            for ((i, frame) in frames.withIndex()) {
                assertSame(frame, whole.frames[i].bitmap, "$label: frame $i")
                assertSame(frame, handed[i], "$label: frame $i handed out")
                assertSame(frame.downscaledTo(w, h), small.frames[i].bitmap, "$label: frame $i downscaled")
            }
        }
    }

    /** Bytes behind the end that the RIFF header gives are no part of a WebP. */
    @Test
    fun anExifChunkBehindTheRiffIsNotRead() {
        for (odd in listOf(false, true)) {
            val tagged = ImageKodec.encodeWebpLossless(picture(0), metadata(6))
            var at = 12
            while (tagged.decodeToString(at, at + 4) != "EXIF") {
                val length = (0 until 4).fold(0) { v, i -> v or ((tagged[at + 4 + i].toInt() and 0xFF) shl (8 * i)) }
                at += 8 + length + (length and 1)
            }
            // The same bytes, with a RIFF that ends before the chunk or in its first bytes.
            val end = at - 8 + if (odd) 4 else 0
            for (i in 0 until 4) tagged[4 + i] = (end ushr (8 * i)).toByte()
            assertEquals(Orientation.Normal, ImageKodec.probe(tagged).orientation)
            assertNull(ImageKodec.readMetadata(tagged).exif)
            assertSame(picture(0), ImageKodec.decode(tagged, applyOrientation = true), "odd=$odd")
        }
    }

    /** What the documentation tells a caller to do: decode upright, and write with `upright()`. */
    @Test
    fun aPictureWrittenUprightIsNotTurnedAgain() {
        for (o in Orientation.entries) for ((name, data) in files(o.exifValue)) {
            val upright = ImageKodec.decode(data, applyOrientation = true)
            val kept = ImageKodec.readMetadata(data).upright()
            for ((format, again) in listOf(
                "PNG" to ImageKodec.encodePng(upright, kept),
                "WebP" to ImageKodec.encodeWebpLossless(upright, kept),
            )) {
                val label = "$name, $o, written as $format"
                assertEquals(Orientation.Normal, ImageKodec.probe(again).orientation, label)
                assertSame(upright, ImageKodec.decode(again, applyOrientation = true), label)
            }
        }
    }

    /** A block the probe reads a turn from is one that `upright()` can set straight, and any other turns nothing. */
    @Test
    fun aDamagedBlockTurnsNothing() {
        val exif = MetadataFixtures.exif(6)
        val blocks = listOf(
            "value 0" to MetadataFixtures.exif(0), "value 9" to MetadataFixtures.exif(9), "empty" to ByteArray(0),
        ) + (1 until 60).map { "cut to $it bytes" to exif.copyOf(it) } +
            listOf(0x7FFFFFFF, -1, 0, exif.size).map { at -> "directory at $at" to exif.copyOf().also { d -> for (i in 0 until 4) d[4 + i] = (at ushr (24 - 8 * i)).toByte() } }
        for ((name, block) in blocks) {
            val m = ImageMetadata(exif = block)
            for ((format, data) in listOf("PNG" to ImageKodec.encodePng(picture(0), m), "WebP" to ImageKodec.encodeWebpLossless(picture(0), m))) {
                val orientation = ImageKodec.probe(data).orientation
                if (name.startsWith("value")) assertEquals(Orientation.Normal, orientation, "$format, $name")
                val again = ImageKodec.encodePng(picture(0), ImageKodec.readMetadata(data).upright())
                assertEquals(Orientation.Normal, ImageKodec.probe(again).orientation, "$format, $name")
                assertSame(picture(0).oriented(orientation), ImageKodec.decode(data, applyOrientation = true), "$format, $name")
            }
        }
        // Without the end of the chunk there is no block to go by, and the probe still answers.
        val png = ImageKodec.encodePng(picture(0), metadata(6))
        assertEquals(Orientation.Normal, ImageKodec.probe(png.copyOf(60)).orientation)
    }
}
