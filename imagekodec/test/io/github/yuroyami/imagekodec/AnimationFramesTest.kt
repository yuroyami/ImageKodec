package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.Budget
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** decodeAnimationFrames hands out the frames that the calls which keep them return (#200). */
class AnimationFramesTest {

    @AfterTest
    fun restore() {
        Budget.limits = Budget.Limits()
    }

    private val source = KiteAnimation(37, 23, (0 until 4).map { t ->
        KiteFrame(KiteBitmap(37, 23, IntArray(37 * 23) { i ->
            val a = if ((i + t) % 5 == 0) 0 else 0xFF
            (a shl 24) or ((i * 7919 * (t + 1)) and 0xFFFFFF)
        }), delayMillis = 40 + 10 * t, delayRawCentiseconds = 4 + t)
    }, loopCount = 3)

    private val files: Map<String, ByteArray> by lazy {
        mapOf(
            "GIF" to ImageKodec.encodeGif(source, GifEncodeOptions { dither = false }),
            "APNG" to ImageKodec.encodePng(source),
            "turned APNG" to ImageKodec.encodePng(source, PngEncodeOptions(), ImageMetadata(exif = MetadataFixtures.exif(6))),
            "WebP" to ImageKodec.encodeWebp(source, WebpEncodeOptions(lossless = true)),
            "AVIF" to ImageKodec.encodeAvif(source, HeifEncodeOptions(lossless = true, effort = 1)),
            "JXL" to ImageKodec.encodeJxl(source, JxlEncodeOptions(lossless = true)),
            "PNG still" to ImageKodec.encodePng(source.frames[0].bitmap),
            "WebP still" to ImageKodec.encodeWebpLossless(source.frames[0].bitmap),
            "AVIF still" to ImageKodec.encodeAvif(source.frames[0].bitmap, HeifEncodeOptions(lossless = true, effort = 1)),
            "JXL still" to ImageKodec.encodeJxl(source.frames[0].bitmap, JxlEncodeOptions(lossless = true)),
            "BMP still" to ImageKodec.encodeBmp(source.frames[0].bitmap),
        )
    }

    private fun assertSame(expected: KiteAnimation, timing: KiteAnimationTiming, frames: List<KiteFrame>, label: String) {
        assertEquals(expected.width to expected.height, timing.width to timing.height, "$label size")
        assertEquals(expected.loopCount, timing.loopCount, "$label loop count")
        assertEquals(expected.frames.map { it.delayMillis }, timing.delaysMillis, "$label delays")
        assertEquals(expected.frames.size, timing.frameCount, "$label frame count")
        assertEquals(expected.frames.size, frames.size, "$label frames handed out")
        expected.frames.zip(frames).forEachIndexed { i, (e, a) ->
            assertEquals(e.delayMillis, a.delayMillis, "$label frame $i delay")
            assertEquals(e.delayRawCentiseconds, a.delayRawCentiseconds, "$label frame $i raw delay")
            assertEquals(e.bitmap.width to e.bitmap.height, a.bitmap.width to a.bitmap.height, "$label frame $i size")
            assertContentEquals(e.bitmap.argb, a.bitmap.argb, "$label frame $i pixels")
        }
    }

    @Test
    fun theFramesAreThoseOfAFullDecode() {
        for ((name, data) in files) for (maxFrames in listOf(1, 2, Int.MAX_VALUE)) {
            val frames = ArrayList<KiteFrame>()
            val timing = ImageKodec.decodeAnimationFrames(data, applyOrientation = true, maxFrames = maxFrames) { frames += it }
            assertSame(ImageKodec.decodeAnimation(data, applyOrientation = true, maxFrames = maxFrames), timing, frames, "$name, at most $maxFrames")
        }
    }

    @Test
    fun theScaledFramesAreThoseOfAScaledDecode() {
        for ((name, data) in files) for ((w, h) in listOf(9 to 7, 23 to 23)) {
            val frames = ArrayList<KiteFrame>()
            val timing = ImageKodec.decodeAnimationFrames(data, w, h, applyOrientation = true) { frames += it }
            assertSame(ImageKodec.decodeAnimationDownscaledTo(data, w, h, applyOrientation = true), timing, frames, "$name at ${w}x$h")
        }
    }

    /** A turned AVIF still stated the size of a picture turned twice (#236). */
    @Test
    fun aTurnedFileStatesTheSizeOfItsFrames() {
        val still = source.frames[0].bitmap
        val heif = HeifEncodeOptions(effort = 1, orientation = Orientation.Rotate90)
        val exif = ImageMetadata(exif = MetadataFixtures.exif(6))
        val turned = mapOf(
            "AVIF still" to ImageKodec.encodeAvif(still, heif),
            "AVIF" to ImageKodec.encodeAvif(source, heif),
            "PNG still" to ImageKodec.encodePng(still, exif),
            "APNG" to ImageKodec.encodePng(source, PngEncodeOptions(), exif),
            "WebP still" to ImageKodec.encodeWebpLossless(still, exif),
            "WebP" to ImageKodec.encodeWebp(source, WebpEncodeOptions(effort = 1), exif),
            "JXL still" to ImageKodec.encodeJxl(still, JxlEncodeOptions { orientation = Orientation.Rotate90 }),
            "JXL" to ImageKodec.encodeJxl(source, JxlEncodeOptions { orientation = Orientation.Rotate90 }),
            "JPEG" to ImageKodec.encodeJpeg(still, JpegEncodeOptions(), exif),
        )
        for ((name, data) in turned) for (upright in listOf(true, false)) {
            val label = "$name, upright $upright"
            val size = ImageKodec.decode(data, applyOrientation = upright).let { it.width to it.height }
            assertEquals(if (upright) 23 to 37 else 37 to 23, size, label)
            val animation = ImageKodec.decodeAnimation(data, applyOrientation = upright)
            assertEquals(size, animation.width to animation.height, label)
            val timing = ImageKodec.decodeAnimationFrames(data, applyOrientation = upright) { assertEquals(size, it.bitmap.width to it.bitmap.height, label) }
            assertEquals(size, timing.width to timing.height, "$label, handed out")
        }
    }

    @Test
    fun theFrameLimitsRefuseTheSameFiles() {
        for (name in listOf("GIF", "APNG", "WebP", "AVIF", "JXL")) {
            val data = files.getValue(name)
            Budget.limits = Budget.Limits(maxPixels = 3L * 37 * 23)
            assertFailsWith<ImageTooLargeException>(name) { ImageKodec.decodeAnimation(data) }
            assertFailsWith<ImageTooLargeException>(name) { ImageKodec.decodeAnimationFrames(data) {} }
            assertEquals(3, ImageKodec.decodeAnimationFrames(data, maxFrames = 3) {}.frameCount, name)
            assertEquals(4, ImageKodec.decodeAnimationFrames(data, 9, 7) {}.frameCount, name)
            Budget.limits = Budget.Limits()
        }
    }

    @Test
    fun aCancelBetweenTwoFramesStopsTheDecode() {
        class Cancelled : RuntimeException()
        for (name in listOf("GIF", "APNG", "WebP", "AVIF", "JXL")) {
            var cancelled = false
            var handedOut = 0
            assertFailsWith<Cancelled>(name) {
                ImageKodec.decodeAnimationFrames(files.getValue(name), cancellationCheck = { if (cancelled) throw Cancelled() }) {
                    handedOut++
                    cancelled = true
                }
            }
            assertEquals(1, handedOut, name)
        }
    }

    @Test
    fun whatTheCallbackThrowsReachesTheCaller() {
        for ((name, data) in files) {
            var handedOut = 0
            val thrown = IllegalStateException("stop")
            val caught = assertFailsWith<IllegalStateException>(name) {
                ImageKodec.decodeAnimationFrames(data) { handedOut++; throw thrown }
            }
            assertEquals<Any>(thrown, caught, name)
            assertEquals(1, handedOut, name)
        }
    }

    @Test
    fun aBadArgumentIsRefused() {
        val gif = files.getValue("GIF")
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationFrames(gif, maxFrames = 0) {} }
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationFrames(gif, 38, 23) {} }
        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimationFrames(gif, 0, 23) {} }
    }
}
