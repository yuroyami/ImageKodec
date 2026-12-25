package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.jxl.JxlEncMath
import io.github.yuroyami.imagekodec.internal.color.ColorMath
import io.github.yuroyami.imagekodec.internal.color.IccWriter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The JPEG XL encoder (#179) read back by ImageKodec's own decoder: lossless files at every
 * effort, depth and channel count return their input exactly, lossy files stay close to it,
 * animations keep their frames, delays and play count, and fixed inputs give committed bytes
 * on every target.
 */
class JxlEncoderTest {

    private companion object {
        val HASHES = listOf(0xf8bda472d0429c1uL, 0x23ac0c09a67fa1c0uL, 0x19a4e04592567cf8uL, 0x30dcef7ea70290c1uL)
    }

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun photo(w: Int, h: Int, alpha: Boolean, seed: Int = 0x2545F491): KiteBitmap {
        var state = seed
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
            val n = state and 7
            argb(
                if (alpha) (x * 5 + y * 3 + n) and 0xFF else 0xFF,
                (x * 255 / maxOf(1, w - 1) + n) and 0xFF, (y * 255 / maxOf(1, h - 1) + n) and 0xFF, ((x + y) * 2 + n) and 0xFF,
            )
        })
    }

    private fun lossless(effort: Int) = JxlEncodeOptions(lossless = true, effort = effort)

    private fun roundTrip(name: String, b: KiteBitmap, effort: Int = 2): ByteArray {
        val data = ImageKodec.encodeJxl(b, lossless(effort))
        assertEquals(ImageFormat.JXL, ImageKodec.detect(data), name)
        assertContentEquals(b.argb, ImageKodec.decode(data).argb, "$name, effort $effort")
        return data
    }

    @Test
    fun losslessEdgeCasesReadBackExactly() {
        for (effort in 1..3) {
            roundTrip("one pixel", KiteBitmap(1, 1, intArrayOf(argb(0x12, 0x34, 0x56, 0x78))), effort)
            roundTrip("one row", KiteBitmap(5, 1, IntArray(5) { argb(0xFF, it * 50, 0, 0) }), effort)
            roundTrip("one column", KiteBitmap(1, 9, IntArray(9) { argb(0xFF, 0, it * 20, 0) }), effort)
            roundTrip("odd photo", photo(97, 61, alpha = false), effort)
            roundTrip("alpha", photo(64, 80, alpha = true), effort)
            roundTrip("transparent", KiteBitmap(13, 7, IntArray(91)), effort)
            roundTrip("gray", KiteBitmap(31, 17, IntArray(31 * 17) { val v = (it * 7) and 0xFF; argb(0xFF, v, v, v) }), effort)
        }
    }

    @Test
    fun losslessColourCountsReadBackExactly() {
        for (colors in listOf(1, 2, 3, 17, 256, 257, 1000, 1025)) {
            val w = 61
            val h = 37
            val b = KiteBitmap(w, h, IntArray(w * h) { i ->
                val c = (i * 7919L % colors).toInt()
                argb(if (c % 3 == 0) 0x80 else 0xFF, c * 37 and 0xFF, (c shr 2) * 91 and 0xFF, c * 13 and 0xFF)
            })
            roundTrip("$colors colours", b)
        }
    }

    @Test
    fun losslessImagesOfSeveralGroupsReadBackExactly() {
        roundTrip("several groups", photo(530, 270, alpha = true), effort = 1)
        roundTrip("several groups", photo(300, 520, alpha = false), effort = 2)
    }

    @Test
    fun lossless16BitReadsBackExactly() {
        for (channels in 1..4) {
            val w = 45
            val h = 29
            var state = 77
            val samples = ShortArray(w * h * channels) {
                state = state * 1103515245 + 12345
                ((it * 523 + (state ushr 20)) and 0xFFFF).toShort()
            }
            val b = KiteBitmap16(w, h, channels, samples)
            for (effort in 1..3) {
                val data = ImageKodec.encodeJxl16(b, lossless(effort))
                val back = ImageKodec.decode16(data)
                assertEquals(channels, back.channels, "$channels channels")
                assertContentEquals(samples, back.samples, "$channels channels, effort $effort")
            }
        }
    }

    /**
     * The mean difference of the colour channels between two bitmaps of one size, in levels.
     * The largest difference says little: XYB quantizes blue coarsely, and a blue edge of 255
     * levels in the test pictures comes back with an error of a hundred levels or more.
     */
    private fun meanError(a: KiteBitmap, b: KiteBitmap): Double {
        var sum = 0L
        for (i in a.argb.indices) for (s in 0 until 24 step 8) {
            sum += kotlin.math.abs(((a.argb[i] ushr s) and 0xFF) - ((b.argb[i] ushr s) and 0xFF))
        }
        return sum / (3.0 * a.argb.size)
    }

    @Test
    fun lossyEdgeCasesStayCloseToTheirSource() {
        val cases = listOf(
            "one pixel" to KiteBitmap(1, 1, intArrayOf(argb(0xFF, 0x34, 0x56, 0x78))),
            "one row" to photo(37, 1, alpha = false),
            "one column" to photo(1, 29, alpha = false),
            "odd photo" to photo(97, 61, alpha = false),
            "alpha" to photo(64, 80, alpha = true),
            "transparent" to KiteBitmap(13, 7, IntArray(91)),
            "several groups" to photo(300, 270, alpha = false),
        )
        for (effort in 1..3) for ((name, b) in cases) {
            val data = ImageKodec.encodeJxl(b, JxlEncodeOptions(quality = 95, effort = effort))
            val back = ImageKodec.decode(data)
            assertEquals(b.width to b.height, back.width to back.height, name)
            // Alpha is lossless next to lossy colour.
            for (i in b.argb.indices) assertEquals(b.argb[i] ushr 24, back.argb[i] ushr 24, "$name alpha at $i")
            val e = meanError(b, back)
            assertTrue(e <= 5.0, "$name, effort $effort: $e levels away on average")
        }
        val deep = KiteBitmap16(33, 17, 3, ShortArray(33 * 17 * 3) { ((it * 977) and 0x7FFF).toShort() })
        val back = ImageKodec.decode16(ImageKodec.encodeJxl16(deep, JxlEncodeOptions(distance = 0.5)))
        assertEquals(3, back.channels)
    }

    @Test
    fun animationsKeepFramesDelaysAndPlayCount() {
        val a = photo(40, 30, alpha = true, seed = 1)
        val b = KiteBitmap(40, 30, a.argb.copyOf().also { for (y in 5 until 12) for (x in 8 until 20) it[y * 40 + x] = argb(0xFF, 9, 200, 30) })
        val c = photo(40, 30, alpha = false, seed = 3)
        val anim = KiteAnimation(40, 30, listOf(KiteFrame(a, 100, 10), KiteFrame(b, 250, 25), KiteFrame(b, 40, 4), KiteFrame(c, 70, 7)), 3)
        val data = ImageKodec.encodeJxl(anim, JxlEncodeOptions(lossless = true))
        val back = ImageKodec.decodeAnimation(data)
        assertEquals(4, back.frames.size)
        assertEquals(3L, back.loopCount)
        for (i in 0 until 4) {
            assertContentEquals(anim.frames[i].bitmap.argb, back.frames[i].bitmap.argb, "frame $i")
            assertEquals(anim.frames[i].delayMillis, back.frames[i].delayMillis, "delay $i")
        }
        val lossy = ImageKodec.decodeAnimation(ImageKodec.encodeJxl(anim, JxlEncodeOptions(quality = 95)))
        assertEquals(4, lossy.frames.size)
        for (i in 0 until 4) assertTrue(meanError(anim.frames[i].bitmap, lossy.frames[i].bitmap) <= 5.0, "lossy frame $i: ${meanError(anim.frames[i].bitmap, lossy.frames[i].bitmap)}")
    }

    /** JPEG XL composes a frame of no duration and never shows it, so a delay of 0 must not become one (#301). */
    @Test
    fun framesOfNoDelayAreAllShown() {
        fun frame(seed: Int, delay: Int) = KiteFrame(KiteBitmap(16, 16, IntArray(256) { (0xFF shl 24) or ((seed * 77 + it * 3) and 0xFFFFFF) }), delay, 0)
        for (delays in listOf(listOf(0, 0, 0, 0, 0), listOf(0, 0, 40, 0, 40), listOf(40, 0))) {
            val anim = KiteAnimation(16, 16, delays.mapIndexed(::frame), 0)
            for (lossless in listOf(true, false)) {
                val data = ImageKodec.encodeJxl(anim, JxlEncodeOptions(lossless = lossless))
                assertEquals(delays.size, ImageKodec.probe(data).frameCount, "$delays, lossless $lossless")
                val back = ImageKodec.decodeAnimation(data)
                assertEquals(delays.size, back.frames.size, "$delays, lossless $lossless")
                // The decoder gives a frame of 10 ms or less the 100 ms that browsers show it for.
                assertEquals(delays.map { if (it == 0) 100 else it }, back.frames.map { it.delayMillis })
                if (lossless) for (i in delays.indices) assertContentEquals(anim.frames[i].bitmap.argb, back.frames[i].bitmap.argb, "$delays, frame $i")
            }
        }
    }

    /**
     * XYB holds absolute colour, so the encoder has to read the samples through their profile, or the
     * decoder, which goes back through it, gives others (#304).
     */
    @Test
    fun aLossyFileKeepsTheColoursOfItsProfile() {
        val colours = listOf(0xC83C3C, 0x3CB43C, 0x3C3CC8, 0xD2B48C, 0x808080, 0x202020, 0xFFFFFF, 0x000000, 0x5AC8D2)
        // Flat patches of 32 by 32, so what is left of the loss is the colour's own.
        val patches = KiteBitmap(96, 96, IntArray(96 * 96) { (0xFF shl 24) or colours[it / 96 / 32 * 3 + it % 96 / 32] })
        for ((name, icc) in IccProfiles.rgb) for (effort in 1..2) {
            val data = ImageKodec.encodeJxl(patches, JxlEncodeOptions(distance = 0.5, effort = effort), ImageMetadata(icc = icc))
            assertContentEquals(icc, ImageKodec.probe(data).colorProfile?.icc, name)
            assertPatches(name, patches, ImageKodec.decode(data))
            val deep = KiteBitmap16(96, 96, 3, ShortArray(96 * 96 * 3) { (((patches.argb[it / 3] ushr (16 - 8 * (it % 3))) and 0xFF) * 257).toShort() })
            val wide = ImageKodec.encodeJxl16(deep, JxlEncodeOptions(distance = 0.5, effort = effort), ImageMetadata(icc = icc))
            assertPatches("$name, 16 bits", patches, ImageKodec.decode16(wide).toBitmap())
        }
        val grays = KiteBitmap(96, 96, IntArray(96 * 96) { (0xFF shl 24) or ((it / 96 / 32 * 3 + it % 96 / 32) * 24 + 48) * 0x010101 })
        for ((name, icc) in IccProfiles.gray) {
            val data = ImageKodec.encodeJxl(grays, JxlEncodeOptions(distance = 0.5), ImageMetadata(icc = icc))
            assertPatches(name, grays, ImageKodec.decode(data))
            assertEquals(1, ImageKodec.decode16(data).channels, "$name: a gray profile describes one channel")
        }
        // A second round starts where the first ended.
        var again = patches
        repeat(3) { again = ImageKodec.decode(ImageKodec.encodeJxl(again, JxlEncodeOptions(quality = 95), ImageMetadata(icc = IccProfiles.displayP3))) }
        assertPatches("three rounds", patches, again)
    }

    private fun assertPatches(name: String, want: KiteBitmap, got: KiteBitmap) {
        var worst = 0
        for (i in want.argb.indices) for (s in 0 until 24 step 8) {
            worst = maxOf(worst, kotlin.math.abs(((want.argb[i] ushr s) and 0xFF) - ((got.argb[i] ushr s) and 0xFF)))
        }
        assertTrue(worst <= 2, "$name: $worst levels away from the source")
    }

    /** What the encoder cannot read it refuses, where it wrote the colours of another space before (#304). */
    @Test
    fun aLossyFileRefusesAProfileItCannotRead() {
        val b = photo(16, 16, alpha = false)
        val lossy = JxlEncodeOptions()
        val damaged = IccProfiles.displayP3.copyOf().also { "XXXX".encodeToByteArray().copyInto(it, 36) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJxl(b, lossy, ImageMetadata(icc = damaged)) }
        val gray = ImageMetadata(icc = IccProfiles.gray[0].second)
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJxl(b, lossy, gray) }
        // Ink's profile says nothing of the sRGB pixels a CMYK photo decodes to, so it stays out.
        val cmyk = ImageMetadata(xmp = "<x/>", icc = IccProfiles.displayP3.copyOf().also { "CMYK".encodeToByteArray().copyInto(it, 16) })
        val data = ImageKodec.encodeJxl(b, lossy, cmyk)
        assertEquals(null, ImageKodec.probe(data).colorProfile?.icc)
        assertEquals("<x/>", ImageKodec.readMetadata(data).xmp)
        assertContentEquals(ImageKodec.decode(ImageKodec.encodeJxl(b, lossy)).argb, ImageKodec.decode(data).argb)
    }

    /** Curves and matrices that a hostile profile makes huge, infinite or not a number still end in a file. */
    @Test
    fun aHostileProfileDoesNotStopTheEncoder() {
        val b = photo(16, 16, alpha = false)
        for (curve in listOf(doubleArrayOf(-30000.0), doubleArrayOf(30000.0), doubleArrayOf(30000.0, 30000.0, 30000.0, 0.0, 0.0), doubleArrayOf(0.0))) {
            val icc = IccWriter.matrixShaper(ColorMath.SRGB_TO_D50, curve)
            val data = ImageKodec.encodeJxl(b, JxlEncodeOptions(effort = 1), ImageMetadata(icc = icc))
            assertEquals(16, ImageKodec.decode(data).width)
        }
        val huge = IccWriter.matrixShaper(DoubleArray(9) { if (it % 4 == 0) 30000.0 else 1.0 }, doubleArrayOf(1.0))
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJxl(b, JxlEncodeOptions(), ImageMetadata(icc = huge)) }
    }

    /** A colour engine takes as many channels as the profile's space has, so the file must hold as many (#305). */
    @Test
    fun aLosslessFileHasTheChannelsOfItsProfile() {
        val options = JxlEncodeOptions(lossless = true)
        val ramp = KiteBitmap(64, 64, IntArray(64 * 64) { (0xFF shl 24) or ((it % 64 * 4) * 0x010101) })
        val clear = KiteBitmap(64, 64, ramp.argb.copyOf().also { it[70] = 0x40808080 })
        val gray = IccProfiles.gray[1].second
        for (effort in 1..3) for (b in listOf(ramp, clear)) for (icc in listOf(IccProfiles.srgb, IccProfiles.displayP3, gray)) {
            val data = ImageKodec.encodeJxl(b, JxlEncodeOptions(lossless = true, effort = effort), ImageMetadata(icc = icc))
            assertContentEquals(b.argb, ImageKodec.decode(data).argb)
            assertContentEquals(icc, ImageKodec.probe(data).colorProfile?.icc)
            val colours = if (icc === gray) 1 else 3
            assertEquals(colours + if (b === clear) 1 else 0, ImageKodec.decode16(data).channels)
            assertEquals(if (icc === gray) "GRAY" else "RGB ", icc.decodeToString(16, 20))
        }
        // The two more channels are equal to the first, so they cost next to nothing.
        val plain = photo(96, 96, alpha = false).let { p -> KiteBitmap(96, 96, IntArray(p.argb.size) { (0xFF shl 24) or ((p.argb[it] and 0xFF) * 0x010101) }) }
        val one = ImageKodec.encodeJxl(plain, options, ImageMetadata(icc = gray)).size
        val three = ImageKodec.encodeJxl(plain, options, ImageMetadata(icc = IccProfiles.srgb)).size
        assertTrue(three < one + one / 20 + 600, "$three bytes with an RGB profile, $one with a gray one")

        // At 16 bits the bitmap's channels give way to the profile's.
        val deep = KiteBitmap16(20, 10, 2, ShortArray(400) { (it * 163).toShort() })
        val wide = ImageKodec.decode16(ImageKodec.encodeJxl16(deep, options, ImageMetadata(icc = IccProfiles.srgb)))
        assertEquals(4, wide.channels)
        for (i in 0 until 200) for (c in 0 until 4) assertEquals(deep.samples[i * 2 + if (c == 3) 1 else 0], wide.samples[i * 4 + c])
        val narrow = ImageKodec.decode16(ImageKodec.encodeJxl16(wide, options, ImageMetadata(icc = gray)))
        assertEquals(2, narrow.channels)
        assertContentEquals(deep.samples, narrow.samples)

        val colour = photo(16, 16, alpha = false)
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJxl(colour, options, ImageMetadata(icc = gray)) }
        // Frames share a header, so one with colour makes the animation colour.
        val animation = KiteAnimation(16, 16, listOf(KiteFrame(KiteBitmap(16, 16, IntArray(256) { -1 }), 40, 0), KiteFrame(colour, 40, 0)), 0)
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJxl(animation, options, ImageMetadata(icc = gray)) }
        val moving = KiteAnimation(16, 16, List(2) { KiteFrame(KiteBitmap(16, 16, IntArray(256) { p -> (0xFF shl 24) or ((p + it) and 0xFF) * 0x010101 }), 40, 0) }, 0)
        val frames = ImageKodec.decodeAnimation(ImageKodec.encodeJxl(moving, options, ImageMetadata(icc = IccProfiles.displayP3))).frames
        for (i in 0 until 2) assertContentEquals(moving.frames[i].bitmap.argb, frames[i].bitmap.argb)
    }

    /** An EXIF block of the orientation tag alone. */
    private fun exif(orientation: Int) = "II".encodeToByteArray() +
        byteArrayOf(42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0, 0)

    /** A JPEG XL reader turns the picture by the header and does not look at the EXIF tag (#214). */
    @Test
    fun theHeaderHoldsTheOrientation() {
        val stored = photo(40, 24, alpha = false)
        val deep = KiteBitmap16(24, 8, 1, ShortArray(192) { (it * 321).toShort() })
        val animation = KiteAnimation(40, 24, listOf(KiteFrame(stored, 40, 0), KiteFrame(photo(40, 24, alpha = true), 60, 0)), 3)
        for (o in Orientation.entries) for (lossless in listOf(true, false)) {
            val name = "$o, lossless $lossless"
            val options = JxlEncodeOptions(lossless = lossless, effort = 1)
            val tagged = ImageMetadata(exif = exif(o.exifValue))
            val data = ImageKodec.encodeJxl(stored, options, tagged)
            assertEquals(o, ImageKodec.probe(data).orientation, name)
            assertContentEquals(tagged.exif, ImageKodec.readMetadata(data).exif, name)
            if (lossless) {
                assertContentEquals(stored.argb, ImageKodec.decode(data).argb, name)
                assertContentEquals(stored.oriented(o).argb, ImageKodec.decode(data, applyOrientation = true).argb, name)
            }
            assertEquals(o, ImageKodec.probe(ImageKodec.encodeJxl16(deep, options, tagged)).orientation, name)
            val moving = ImageKodec.encodeJxl(animation, options, tagged)
            assertEquals(o, ImageKodec.probe(moving).orientation, name)
            assertEquals(listOf(40, 60), ImageKodec.decodeAnimation(moving).frames.map { it.delayMillis }, name)

            // The option serves a caller without EXIF, and leads where there is some.
            val given = JxlEncodeOptions { this.lossless = lossless; effort = 1; orientation = o }
            val bare = ImageKodec.encodeJxl(stored, given)
            assertEquals(o, ImageKodec.probe(bare).orientation, name)
            assertEquals(null, ImageKodec.readMetadata(bare).exif, name)
            val both = ImageKodec.encodeJxl(stored, given, ImageMetadata(exif = exif(6)))
            assertEquals(o, ImageKodec.probe(both).orientation, name)
            assertContentEquals(exif(o.exifValue), ImageKodec.readMetadata(both).exif, name)
        }
        // A tag outside 1 to 8 names no orientation.
        assertEquals(Orientation.Normal, ImageKodec.probe(ImageKodec.encodeJxl(stored, JxlEncodeOptions(), ImageMetadata { exif = exif(9) })).orientation)
    }

    @Test
    fun cancellationStopsTheEncode() {
        class Stop : RuntimeException()
        for (lossless in listOf(true, false)) {
            var calls = 0
            assertFailsWith<Stop> {
                ImageKodec.encodeJxl(photo(300, 300, alpha = true), JxlEncodeOptions(lossless = lossless), ImageMetadata()) {
                    if (++calls == 3) throw Stop()
                }
            }
        }
    }

    private fun fnv(data: ByteArray): Long {
        var h = -0x340d631b7bdddcdbL
        for (b in data) h = (h xor (b.toLong() and 0xFF)) * 0x100000001b3L
        return h
    }

    /** Fixed inputs give the same bytes on every target, so the encoder's arithmetic is the same everywhere. */
    @Test
    fun outputIsTheSameOnEveryTarget() {
        val photo = photo(83, 57, alpha = true, seed = 99)
        val got = listOf(
            fnv(ImageKodec.encodeJxl(photo, JxlEncodeOptions(lossless = true, effort = 1))),
            fnv(ImageKodec.encodeJxl(photo, JxlEncodeOptions(lossless = true, effort = 3))),
            fnv(ImageKodec.encodeJxl(photo, JxlEncodeOptions(quality = 80, effort = 1))),
            fnv(ImageKodec.encodeJxl(photo, JxlEncodeOptions(quality = 60, effort = 3))),
        )
        println("JXL ENCODER HASHES ${got.joinToString { "0x" + it.toULong().toString(16) + "uL" }}")
        assertEquals(HASHES, got.map { it.toULong() })
    }

    /** The cube root starts from the bits of a Float, so each third of a power of two and the ends of its range count (#306). */
    @Test
    fun theCubeRootIsExactToTheLastBits() {
        assertEquals(0.0, JxlEncMath.cbrt(0.0))
        assertEquals(-3.0, JxlEncMath.cbrt(-27.0), 1e-15)
        var x = 1e-60
        while (x < 1e60) {
            val r = JxlEncMath.cbrt(x)
            assertTrue(kotlin.math.abs(r * r * r / x - 1) < 3e-15, "the cube of the root of $x")
            x *= 1.0173
        }
    }

    @Test
    fun badOptionsAreRefused() {
        assertFailsWith<IllegalArgumentException> { JxlEncodeOptions(quality = 101) }
        assertFailsWith<IllegalArgumentException> { JxlEncodeOptions(distance = 0.05) }
        assertFailsWith<IllegalArgumentException> { JxlEncodeOptions(effort = 0) }
        assertTrue(JxlEncodeOptions(quality = 90).effectiveDistance in 0.999..1.001)
    }
}
