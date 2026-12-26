package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.Av1Codec
import io.github.yuroyami.imagekodec.codec.avif.Av1HeifEncoder
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.AvifProperty
import io.github.yuroyami.imagekodec.codec.avif.HeifCodecs
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.FrameGuard
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A GIF of [frames] frames of one pixel each on a [width] by [height] screen, padded with a comment
 * to exactly [size] bytes when [size] is given. Every frame composites onto the whole screen.
 */
internal fun sparseGif(width: Int, height: Int, frames: Int, size: Int = 0): ByteArray {
    fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
    val head = "GIF89a".encodeToByteArray() + le16(width) + le16(height) + byteArrayOf(0x80.toByte(), 0, 0) +
        byteArrayOf(0, 0, 0, -1, -1, -1)
    val frame = byteArrayOf(0x2C) + le16(0) + le16(0) + le16(1) + le16(1) + byteArrayOf(0) + byteArrayOf(2, 2, 0x44, 0x01, 0)
    val base = head.size + frames * frame.size + 1
    var comment = ByteArray(0)
    if (size > 0) {
        // A comment of n bytes costs n, a length byte for each block of 255, and three bytes around them.
        val n = (0..size).first { base + 3 + it + (it + 254) / 255 >= size }
        check(base + 3 + n + (n + 254) / 255 == size) { "no comment pads the GIF to $size bytes" }
        comment = byteArrayOf(0x21, 0xFE.toByte()) + (0 until n step 255).flatMap { start ->
            val len = minOf(255, n - start)
            listOf(len.toByte()) + List(len) { 'x'.code.toByte() }
        }.toByteArray() + byteArrayOf(0)
    }
    val out = head + comment + ByteArray(frames * frame.size) { frame[it % frame.size] } + byteArrayOf(0x3B)
    if (size > 0) check(out.size == size)
    return out
}

/** The frame checks of animated decodes (#199): memory for the frames kept, work for the frames decoded. */
@OptIn(ExperimentalHeifCodecApi::class)
class FrameLimitsTest {

    @AfterTest
    fun restore() {
        Budget.limits = Budget.Limits()
        HeifCodecs.reset()
    }

    private fun moving(w: Int, h: Int, frames: Int, alpha: Boolean = false, delay: Int = 100) =
        KiteAnimation(w, h, (0 until frames).map { t ->
            KiteFrame(KiteBitmap(w, h, IntArray(w * h) { i ->
                val a = if (alpha) 0x40 + (i * 7 + t * 13) % 0xC0 else 0xFF
                (a shl 24) or (((i % w + t * 3) * 9 and 0xFF) shl 16) or (((i / w) * 7 and 0xFF) shl 8) or (t * 40 and 0xFF)
            }), delay, delay / 10)
        }, loopCount = 0)

    @Test
    fun theFullScaleRuleIsTheOldRule() {
        for (bytes in listOf(0, 1, 100, 255, 256, 65_536, 65_537, 1 shl 20, 1 shl 26, Int.MAX_VALUE)) {
            for (bits in listOf(1, 2, 4, 8, 16, 32, 64)) {
                assertEquals(Budget.pixelCap(bytes, bits), Budget.keptCap(bytes, bits, inputRelative = true), "$bytes bytes at $bits bits")
                assertEquals(Budget.MAX_PIXELS, Budget.keptCap(bytes, bits, inputRelative = false))
                // A frame the full decode keeps is a frame it decodes, so a work cap below the kept cap
                // would refuse a scaled decode that the full decode accepts.
                assertTrue(Budget.keptCap(bytes, bits, true) <= Budget.workCap(bytes, bits, Budget.MIN_PIXELS))
                assertTrue(Budget.keptCap(bytes, bits, false) <= Budget.workCap(bytes, bits, Budget.MAX_PIXELS))
            }
        }
    }

    @Test
    fun theWorkCapFollowsTheInputUpToItsCeiling() {
        assertEquals(Budget.MIN_PIXELS, Budget.workCap(0, 8, Budget.MIN_PIXELS))
        assertEquals(76_800L * 4096, Budget.workCap(76_800, 8, Budget.MIN_PIXELS))
        assertEquals(1000L * 4096 * 8, Budget.workCap(1000, 1, Budget.MIN_PIXELS))
        assertEquals(Budget.MAX_WORK, Budget.workCap(Int.MAX_VALUE, 8, Budget.MIN_PIXELS))
        assertEquals(Budget.MAX_PIXELS, Budget.workCap(1, 8, Budget.MAX_PIXELS))
    }

    @Test
    fun theGuardNeverOverflows() {
        val guard = FrameGuard.absolute("test", 0, 1)
        assertFailsWith<ImageTooLargeException> { guard.plan(Int.MAX_VALUE, Long.MAX_VALUE) }
        assertFailsWith<ImageTooLargeException> { guard.add(Long.MAX_VALUE) }
        assertFailsWith<ImageTooLargeException> { guard.add(-1) }
        assertFailsWith<ImageTooLargeException> { guard.keep(Int.MAX_VALUE, 1, 1) }
        guard.add(Budget.MAX_PIXELS)
        assertFailsWith<ImageTooLargeException> { guard.add(1) }
    }

    @Test
    fun maxFramesBringsAnAnimationBackWithinTheCaps() {
        val data = sparseGif(1024, 1024, 40)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data) }
        val fit = ImageKodec.framesThatFit(data)
        assertTrue(fit in 1 until 40, "$fit frames")
        assertEquals(fit, ImageKodec.decodeAnimation(data, maxFrames = fit).frames.size)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data, maxFrames = fit + 1) }
        val scaledFit = ImageKodec.framesThatFit(data, 16, 16)
        assertEquals(scaledFit, ImageKodec.decodeAnimationDownscaledTo(data, 16, 16, maxFrames = scaledFit).frames.size)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimationDownscaledTo(data, 16, 16, maxFrames = scaledFit + 1) }
        assertEquals(1, ImageKodec.framesThatFit(ImageKodec.encodePng(KiteBitmap(2, 2, IntArray(4)))))
    }

    /** [data] with every `clap` box set to a crop of one sample in the middle of a 64 by 64 picture. */
    private fun croppedToOneSample(data: ByteArray): ByteArray {
        val out = data.copyOf()
        val type = "clap".encodeToByteArray()
        var found = 0
        for (i in 0..out.size - 36) {
            if ((0 until 4).any { out[i + it] != type[it] }) continue
            // widthN, widthD, heightN, heightD, horizOffN, horizOffD, vertOffN, vertOffD
            val fields = intArrayOf(1, 1, 1, 1, -63, 2, -63, 2)
            for ((k, v) in fields.withIndex()) for (b in 0 until 4) out[i + 4 + k * 4 + b] = (v ushr (24 - 8 * b)).toByte()
            found++
        }
        check(found > 0) { "the file has no clap box" }
        return out
    }

    @Test
    fun anAvifCropCannotHideTheDecodeWork() {
        // 63 by 63 in 4:2:0 codes 64 by 64 and crops with 'clap', which the test narrows to one sample. The core codes the
        // odd size itself with its own AV1 encoder, but pads it and writes the 'clap' for any registered one (#243).
        ImageKodec.registerHeifEncoder(object : HeifEncoder by Av1HeifEncoder {})
        val frames = 6
        val data = croppedToOneSample(ImageKodec.encodeAvif(moving(63, 63, frames), HeifEncodeOptions(quality = 60, effort = 1)))
        val whole = ImageKodec.decodeAnimation(data)
        assertEquals(1 to 1, whole.width to whole.height)
        assertEquals(frames, whole.frames.size)
        // Each frame decodes 64 by 64 samples, whatever the crop keeps.
        Budget.limits = Budget.Limits(maxWork = frames * 64L * 64 - 1)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data) }
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimationDownscaledTo(data, 1, 1) }
        Budget.limits = Budget.Limits(maxWork = frames * 64L * 64)
        assertEquals(frames, ImageKodec.decodeAnimation(data).frames.size)
    }

    private fun av1Track(data: ByteArray): Pair<AvifProperty.Av1Config, List<ByteArray>> {
        val c = AvifContainer.parse(data)
        val track = c.tracks.first { it.auxType == null }
        val config = track.properties.filterIsInstance<AvifProperty.Av1Config>().first()
        return config to (0 until track.sizes.size).map { c.sampleData(track, it) }
    }

    @Test
    fun aLaterLargerAv1PictureIsRefusedBeforeItDecodes() {
        val (smallConfig, small) = av1Track(ImageKodec.encodeAvif(moving(32, 32, 2), HeifEncodeOptions(quality = 60, effort = 1)))
        val (bigConfig, big) = av1Track(ImageKodec.encodeAvif(moving(64, 64, 2), HeifEncodeOptions(quality = 60, effort = 1)))
        // The key frame of the larger stream, after its own sequence header.
        val larger = bigConfig.configObus + big[0]

        // Without a check the session decodes the larger picture.
        val open = Av1Codec.open(smallConfig.payload)
        open.decodeInOutputOrder(small[0], null)
        assertEquals(64, open.decodeInOutputOrder(larger, null).single().width)

        val seen = ArrayList<Pair<Int, Int>>()
        val session = Av1Codec.open(smallConfig.payload, HeifPictureCheck { w, h ->
            seen += w to h
            if (w > 32 || h > 32) throw ImageTooLargeException("a picture of $w by $h")
        })
        assertEquals(1, session.decodeInOutputOrder(small[0], null).size)
        assertFailsWith<ImageTooLargeException> { session.decodeInOutputOrder(larger, null) }
        assertEquals(listOf(32 to 32, 64 to 64), seen)
    }

    @Test
    fun anAv1FrameShownAgainIsReported() {
        val (config, samples) = av1Track(ImageKodec.encodeAvif(moving(32, 32, 2), HeifEncodeOptions(quality = 60, effort = 1)))
        var reports = 0
        val session = Av1Codec.open(config.payload, HeifPictureCheck { _, _ -> reports++ })
        session.decodeInOutputOrder(samples[0], null)
        assertEquals(1, reports)
        // A temporal delimiter, then a frame header that shows the frame in slot 0 again.
        val showExisting = byteArrayOf(0x12, 0x00, 0x1A, 0x01, 0x88.toByte())
        assertEquals(1, session.decodeInOutputOrder(showExisting, null).size)
        assertEquals(2, reports)
    }

    @Test
    fun theAlphaTrackRunsTheCancellationCheck() {
        val frames = 3
        val data = ImageKodec.encodeAvif(moving(16, 16, frames, alpha = true), HeifEncodeOptions(quality = 60, effort = 1))
        var calls = 0
        ImageKodec.decodeAnimation(data, cancellationCheck = { calls++ })
        // One before the decode (#227). Then each of the two tracks checks before every sample after the
        // first, and for the one row of superblocks of each sample.
        assertEquals(1 + 2 * (frames - 1) + 2 * frames, calls)
    }

    /**
     * One shown frame of 16 by 16 after 20 that last no time, which blend into it unseen. The encoder wrote
     * it from delays of 0, and gives those a tick since #301, so the file is kept here.
     */
    private val hiddenFramesJxl: ByteArray = Base64.decode(
        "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" +
        "FmZ55dCkAM4MIDgNARerNxBJ6ViUAA",
    )

    @Test
    fun jpegXlFramesThatAreNotShownCountAsWork() {
        val hidden = 20
        val data = hiddenFramesJxl
        assertEquals(1, ImageKodec.decodeAnimation(data).frames.size)
        Budget.limits = Budget.Limits(maxWork = 16L * 16 * 10)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data) }
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimationDownscaledTo(data, 4, 4) }
        Budget.limits = Budget.Limits(maxWork = 16L * 16 * (hidden + 1))
        assertEquals(1, ImageKodec.decodeAnimation(data).frames.size)
    }

    /** A still decode makes the hidden frames before the one it shows too. */
    @Test
    fun jpegXlFramesThatAreNotShownCountAsWorkInAStillDecode() {
        val data = hiddenFramesJxl
        val work = 16L * 16 * 21
        Budget.limits = Budget.Limits(maxWork = work)
        assertTrue(ImageKodec.probe(data).isDecodable)
        assertEquals(16, ImageKodec.decode(data).width)
        Budget.limits = Budget.Limits(maxWork = work - 1)
        val reason = "$work pixels of work"
        assertTrue(reason in ImageKodec.probe(data).unsupportedReason.orEmpty())
        for (call in listOf<() -> Any?>(
            { ImageKodec.decode(data) }, { ImageKodec.decode16(data) }, { ImageKodec.decodeReduced(data, 2) },
            { ImageKodec.decodeScaled(data, 5, 5) }, { ImageKodec.decodeDownscaledTo(data, 4, 4) },
            { ImageKodec.decodeRegion(data, 1, 1, 4, 4) },
        )) {
            assertTrue(reason in assertFailsWith<ImageTooLargeException> { call() }.message.orEmpty())
        }
    }

    /** A frame may stick out of the screen, and the whole of it is unpacked before it is cut. */
    @Test
    fun aGifFrameLargerThanItsScreenCountsItsOwnPixels() {
        val side = 64
        val frame = GifFiles.Frame(0, 0, side, side, IntArray(side * side))
        val data = GifFiles.gif(1, 1, List(5) { frame })
        assertEquals(5, ImageKodec.decodeAnimation(data).frames.size)
        assertEquals(5, ImageKodec.framesThatFit(data))
        Budget.limits = Budget.Limits(maxWork = 3L * side * side)
        assertEquals(3, ImageKodec.framesThatFit(data))
        assertEquals(3, ImageKodec.decodeAnimation(data, maxFrames = 3).frames.size)
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data) }
        assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimation(data, maxFrames = 4) }
    }

    private class Stop : RuntimeException()

    @Test
    fun jpegXlFramesThatAreNotShownCanBeCancelled() {
        val data = hiddenFramesJxl
        var calls = 0
        ImageKodec.decodeAnimation(data, cancellationCheck = { calls++ })
        assertTrue(calls > 0, "the frames that are not shown never ran the cancellation check")
        assertFailsWith<Stop> { ImageKodec.decodeAnimation(data, cancellationCheck = { throw Stop() }) }
    }
}
