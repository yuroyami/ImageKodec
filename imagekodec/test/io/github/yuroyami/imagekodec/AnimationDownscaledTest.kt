package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** decodeAnimationDownscaledTo gives the same animation as a full decode scaled after it (#193). */
class AnimationDownscaledTest {

    /** Frames of noise with some clear pixels, so every scale and turn moves distinct values. */
    private fun moving(w: Int, h: Int, frames: Int): KiteAnimation {
        var s = 4242
        return KiteAnimation(w, h, (0 until frames).map { t ->
            KiteFrame(KiteBitmap(w, h, IntArray(w * h) {
                s = s * 1103515245 + 12345 + t
                val a = if ((s ushr 7) % 5 == 0) 0 else 0xFF
                (a shl 24) or ((s ushr 3) and 0xFFFFFF)
            }), delayMillis = 40 + 10 * t, delayRawCentiseconds = 4 + t)
        }, loopCount = 3)
    }

    private val source = moving(37, 23, 4)

    private val files: Map<String, ByteArray> by lazy {
        mapOf(
            "GIF" to ImageKodec.encodeGif(source, GifEncodeOptions { dither = false }),
            "APNG" to ImageKodec.encodePng(source),
            "WebP" to ImageKodec.encodeWebp(source, WebpEncodeOptions(lossless = true)),
            "AVIF" to ImageKodec.encodeAvif(source, HeifEncodeOptions(lossless = true, effort = 1)),
            "JXL" to ImageKodec.encodeJxl(source, JxlEncodeOptions(lossless = true)),
            "JXL fixture" to JxlFixtures.animation,
        )
    }

    private fun assertSame(expected: KiteAnimation, actual: KiteAnimation, label: String) {
        assertEquals(expected.width, actual.width, "$label width")
        assertEquals(expected.height, actual.height, "$label height")
        assertEquals(expected.loopCount, actual.loopCount, "$label loop count")
        assertEquals(expected.frames.size, actual.frames.size, "$label frame count")
        expected.frames.zip(actual.frames).forEachIndexed { i, (e, a) ->
            assertEquals(e.delayMillis, a.delayMillis, "$label frame $i delay")
            assertEquals(e.delayRawCentiseconds, a.delayRawCentiseconds, "$label frame $i raw delay")
            assertEquals(e.bitmap.width, a.bitmap.width, "$label frame $i width")
            assertEquals(e.bitmap.height, a.bitmap.height, "$label frame $i height")
            assertContentEquals(e.bitmap.argb, a.bitmap.argb, "$label frame $i pixels")
        }
    }

    private fun check(data: ByteArray, w: Int, h: Int, label: String, applyOrientation: Boolean = false, maxFrames: Int = Int.MAX_VALUE) {
        val expected = ImageKodec.decodeAnimation(data, applyOrientation, maxFrames).downscaledTo(w, h)
        val actual = ImageKodec.decodeAnimationDownscaledTo(data, w, h, applyOrientation, maxFrames)
        assertSame(expected, actual, "$label at ${w}x$h")
    }

    @Test
    fun everyAnimatedFormatScalesToTheSamePixels() {
        for ((name, data) in files) {
            val full = ImageKodec.decodeAnimation(data)
            val targets = listOf(full.width to full.height, 1 to 1, full.width / 4 + 1 to full.height / 3 + 1, full.width - 1 to full.height - 1)
            for ((w, h) in targets) check(data, w, h, name)
            check(data, full.width / 2, full.height / 2, "$name first two frames", maxFrames = 2)
        }
    }

    @Test
    fun theProbedSizeIsTheDecodedCanvas() {
        // The frame-by-frame path scales to the size the header gives, so the two must agree.
        for ((name, data) in files) {
            val info = ImageKodec.probe(data)
            val full = ImageKodec.decodeAnimation(data)
            assertEquals(info.width to info.height, full.width to full.height, name)
        }
    }

    @Test
    fun aTurnedAnimationScalesAndTurnsAsTheFullDecodeDoes() {
        for (orientation in listOf(2, 3, 5, 6, 7, 8)) {
            val data = ImageKodec.encodePng(source, PngEncodeOptions(), ImageMetadata(exif = MetadataFixtures.exif(orientation)))
            val upright = ImageKodec.decodeAnimation(data, applyOrientation = true)
            for ((w, h) in listOf(upright.width to upright.height, 9 to 5, 5 to 9, 12 to 7, upright.width - 1 to upright.height - 2)) {
                if (w > upright.width || h > upright.height) continue
                check(data, w, h, "APNG with orientation $orientation", applyOrientation = true)
            }
        }
    }

    @Test
    fun aConvertedProfileScalesToTheSamePixels() {
        val data = ImageKodec.encodePng(source, PngEncodeOptions(), ImageMetadata(icc = ColorConversionTest().displayP3))
        for (target in listOf(ColorTarget.Source, ColorTarget.Srgb())) {
            val expected = ImageKodec.decodeAnimation(data, colorTarget = target).downscaledTo(10, 6)
            val actual = ImageKodec.decodeAnimationDownscaledTo(data, 10, 6, colorTarget = target)
            assertSame(expected, actual, "APNG with a profile, $target")
        }
    }

    @Test
    fun aStillScalesAsTheFullDecodeDoes() {
        val still = ImageKodec.encodePng(source.frames[0].bitmap)
        check(still, 10, 6, "PNG still")
        check(files.getValue("GIF"), 10, 6, "one GIF frame", maxFrames = 1)
    }

    @Test
    fun aTargetOutsideTheAnimationIsRefused() {
        val gif = files.getValue("GIF")
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationDownscaledTo(gif, 38, 23) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationDownscaledTo(gif, 0, 23) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationDownscaledTo(gif, 10, 6, maxFrames = 0) }
    }
}
