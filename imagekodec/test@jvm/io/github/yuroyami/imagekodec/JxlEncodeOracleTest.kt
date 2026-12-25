package io.github.yuroyami.imagekodec

import org.junit.Assume.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The JPEG XL encoder (#179) against libjxl's djxl, which must read every file it writes:
 *
 * - a lossless file, 8 or 16 bits, gray or colour, with or without alpha, reads in djxl to
 *   exactly the input;
 * - a lossy file reads in djxl as in ImageKodec's decoder, within the bounds `JxlOracleTest`
 *   holds the decoder to for an old djxl, and stays close to the input;
 * - an animation reads in djxl frame for frame, with the delays it was given.
 *
 * libjxl here may be 0.7.0, whose djxl writes the file's own depth; a lossy file is then held
 * at 8 bits. Skips without djxl, unless IMAGEKODEC_REQUIRE_ORACLES is 1.
 */
class JxlEncodeOracleTest {

    private fun run(vararg args: String): Pair<Int, String> {
        // Every tool runs under timeout -s KILL where the system has it, so no run outlives the test.
        val kill = Tools.find("timeout")
        val command = if (kill != null) listOf(kill.path, "-s", "KILL", "300") + args else args.toList()
        val proc = ProcessBuilder(command).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        if (!proc.waitFor(320, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return -1 to ""
        }
        return proc.exitValue() to out.toString()
    }

    private fun temp(ext: String) = File.createTempFile("kite-jxlenc", ext).apply { deleteOnExit() }

    /** djxl's reading of [jxl] as a PNG, at 16 bits where [deep]. */
    private fun djxl(jxl: ByteArray, deep: Boolean = false): KiteBitmap16 {
        val input = temp(".jxl").apply { writeBytes(jxl) }
        val out = temp(".png")
        val (code, text) = run(Tools.require("djxl").path, input.path, out.path, *(if (deep) arrayOf("--bits_per_sample=16") else emptyArray()))
        assertEquals(0, code, "djxl could not read the file: $text")
        return ImageKodec.decode16(out.readBytes())
    }

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    private fun synthetic(w: Int, h: Int, alpha: Boolean, gray: Boolean, seed: Int): KiteBitmap {
        val random = kotlin.random.Random(seed)
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val n = random.nextInt(-6, 7)
            val r = (x * 255 / w + n).coerceIn(0, 255)
            val g = if (gray) r else (y * 255 / h - n).coerceIn(0, 255)
            val b = if (gray) r else ((x + y) * 3 % 256)
            val a = if (alpha) (if ((x / 9 + y / 7) % 4 == 0) 0 else (x * 2 + y) and 0xFF) else 0xFF
            argb(a, r, g, b)
        })
    }

    /** The samples of [b] as a 16-bit picture of its own channels: what djxl writes for an 8-bit file. */
    private fun channelsOf(b: KiteBitmap, gray: Boolean, alpha: Boolean): ShortArray {
        val ch = (if (gray) 1 else 3) + (if (alpha) 1 else 0)
        val out = ShortArray(b.argb.size * ch)
        var at = 0
        for (p in b.argb) {
            val r = (p ushr 16) and 0xFF
            if (gray) out[at++] = (r * 257).toShort() else {
                out[at++] = (r * 257).toShort()
                out[at++] = (((p ushr 8) and 0xFF) * 257).toShort()
                out[at++] = ((p and 0xFF) * 257).toShort()
            }
            if (alpha) out[at++] = ((p ushr 24) * 257).toShort()
        }
        return out
    }

    @Test
    fun losslessFilesReadExactlyInDjxl() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        val pictures = listOf(
            Triple("photo", PhotoScenes.landscape(300, 200).bitmap, false),
            Triple("alpha", synthetic(131, 77, alpha = true, gray = false, seed = 1), false),
            Triple("gray", synthetic(97, 300, alpha = false, gray = true, seed = 2), true),
            Triple("gray alpha", synthetic(64, 64, alpha = true, gray = true, seed = 3), true),
            Triple("one pixel", KiteBitmap(1, 1, intArrayOf(argb(0x40, 1, 2, 3))), false),
            Triple("few colours", KiteBitmap(70, 50, IntArray(3500) { if ((it / 7 + it / 350) % 3 == 0) argb(255, 200, 10, 10) else argb(255, 5, 6, 7) }), false),
        )
        for ((name, b, gray) in pictures) {
            for (effort in 1..3) {
                val jxl = ImageKodec.encodeJxl(b, JxlEncodeOptions(lossless = true, effort = effort))
                val got = djxl(jxl)
                val alpha = b.hasTransparency()
                assertEquals((if (gray) 1 else 3) + (if (alpha) 1 else 0), got.channels, "$name channels")
                assertContentEquals(channelsOf(b, gray, alpha), got.samples, "$name, effort $effort: djxl reads other samples")
            }
        }
    }

    /** djxl turns the picture by the orientation of the image header, which is the EXIF tag's (#214). */
    @Test
    fun djxlShowsEveryOrientationUpright() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        val stored = synthetic(40, 20, alpha = false, gray = false, seed = 4)
        val other = synthetic(40, 20, alpha = false, gray = false, seed = 5)
        val options = JxlEncodeOptions(lossless = true)
        for (o in Orientation.entries) {
            val exif = byteArrayOf(0x49, 0x49, 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, o.exifValue.toByte(), 0, 0, 0, 0, 0, 0, 0)
            val metadata = ImageMetadata(exif = exif)
            val upright = stored.oriented(o)
            val got = djxl(ImageKodec.encodeJxl(stored, options, metadata))
            assertEquals(upright.width to upright.height, got.width to got.height, "$o")
            assertContentEquals(channelsOf(upright, gray = false, alpha = false), got.samples, "$o")

            val animation = KiteAnimation(40, 20, listOf(KiteFrame(stored, 40, 0), KiteFrame(other, 40, 0)), 0)
            val input = temp(".jxl").apply { writeBytes(ImageKodec.encodeJxl(animation, options, metadata)) }
            val out = temp(".apng")
            val (code, text) = run(Tools.require("djxl").path, input.path, out.path)
            assertEquals(0, code, "$o: djxl could not read the animation: $text")
            val frames = ImageKodec.decodeAnimation(out.readBytes()).frames
            assertContentEquals(upright.argb, frames[0].bitmap.argb, "$o, frame 1")
            assertContentEquals(other.oriented(o).argb, frames[1].bitmap.argb, "$o, frame 2")
        }
    }

    @Test
    fun sixteenBitLosslessFilesReadExactlyInDjxl() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        for (channels in 1..4) {
            val w = 83
            val h = 41
            val random = kotlin.random.Random(channels)
            val samples = ShortArray(w * h * channels) { i ->
                val x = (i / channels) % w
                ((x * 700 + random.nextInt(0, 300) + (i % channels) * 9000) and 0xFFFF).toShort()
            }
            val b = KiteBitmap16(w, h, channels, samples)
            val jxl = ImageKodec.encodeJxl16(b, JxlEncodeOptions(lossless = true))
            val got = djxl(jxl)
            assertEquals(channels, got.channels, "$channels channels")
            assertContentEquals(samples, got.samples, "$channels channels: djxl reads other samples")
        }
    }

    @Test
    fun metadataGoesIntoTheContainer() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        val b = synthetic(40, 30, alpha = false, gray = false, seed = 9)
        val icc = Tools.profile("sRGB.icc")?.readBytes()
        val meta = ImageMetadata(exif = byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0), xmp = "<x:xmpmeta/>", icc = icc)
        val jxl = ImageKodec.encodeJxl(b, JxlEncodeOptions(lossless = true), meta)
        assertEquals(ImageFormat.JXL, ImageKodec.detect(jxl))
        assertContentEquals(channelsOf(b, false, false), djxl(jxl).samples, "a file with metadata")
        assertContentEquals(b.argb, ImageKodec.decode(jxl).argb)
        if (icc != null) assertContentEquals(icc, ImageKodec.probe(jxl).colorProfile?.icc, "the ICC profile")
    }

    /** Holds ImageKodec's reading of a lossy [jxl] to djxl's within two 8-bit levels, the bound JxlOracleTest sets for an old djxl. */
    private fun checkLossy(name: String, jxl: ByteArray, source: KiteBitmap) {
        val want = djxl(jxl)
        val got = ImageKodec.decode16(jxl)
        assertEquals(Triple(want.width, want.height, want.channels), Triple(got.width, got.height, got.channels), "$name shape")
        val bound = 2 * 257
        val d = worst(want, got)
        assertTrue(d <= bound, "$name: ImageKodec reads it $d of 65535 away from djxl")
        // And the picture is the source's, near enough for its distance.
        val back = ImageKodec.decode(jxl)
        if (source.width >= 8 && source.height >= 8) {
            val score = ImageKodec.ssimulacra2(source, back)
            assertTrue(score > 50.0, "$name scores $score against its source")
        } else {
            // SSIMULACRA 2 takes no picture under 8 pixels a side.
            val off = source.argb.indices.sumOf { i -> (0..2).sumOf { abs(((source.argb[i] ushr (8 * it)) and 255) - ((back.argb[i] ushr (8 * it)) and 255)) } } / (3.0 * source.argb.size)
            assertTrue(off < 16, "$name is $off levels away from its source on average")
        }
    }

    @Test
    fun lossyFilesReadInDjxlAsInImageKodec() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        val photo = PhotoScenes.landscape(300, 200).bitmap
        for (effort in 1..3) for (d in listOf(0.5, 1.0, 3.0, 8.0)) {
            checkLossy("photo d$d e$effort", ImageKodec.encodeJxl(photo, JxlEncodeOptions(distance = d, effort = effort)), photo)
        }
        val cases = listOf(
            "alpha" to synthetic(131, 77, alpha = true, gray = false, seed = 4),
            "gray" to synthetic(97, 70, alpha = false, gray = true, seed = 5),
            "tiny" to synthetic(5, 3, alpha = false, gray = false, seed = 6),
            "one pixel" to KiteBitmap(1, 1, intArrayOf(argb(0xFF, 200, 30, 90))),
            "groups" to PhotoScenes.city(600, 300).bitmap,
        )
        for ((name, b) in cases) checkLossy(name, ImageKodec.encodeJxl(b, 85), b)
        val deep = KiteBitmap16(64, 48, 4, ShortArray(64 * 48 * 4) { ((it * 2731) and 0xFFFF).toShort() })
        val jxl = ImageKodec.encodeJxl16(deep, JxlEncodeOptions(quality = 90))
        assertEquals(4, djxl(jxl).channels, "a 16-bit lossy file with alpha")
    }

    @Test
    fun animationsPlayInDjxlFrameForFrame() {
        assumeTrue("djxl is not installed", Tools.hasAll("djxl"))
        val a = synthetic(48, 36, alpha = false, gray = false, seed = 21)
        val b = KiteBitmap(48, 36, a.argb.copyOf().also { for (y in 4 until 20) for (x in 10 until 30) it[y * 48 + x] = argb(255, 250, 20, 90) })
        val c = synthetic(48, 36, alpha = false, gray = false, seed = 22)
        val anim = KiteAnimation(48, 36, listOf(KiteFrame(a, 120, 12), KiteFrame(b, 300, 30), KiteFrame(c, 50, 5)), 0)
        val jxl = ImageKodec.encodeJxl(anim, JxlEncodeOptions(lossless = true))
        val input = temp(".jxl").apply { writeBytes(jxl) }
        val out = temp(".apng")
        val (code, text) = run(Tools.require("djxl").path, input.path, out.path)
        assertEquals(0, code, "djxl could not read the animation: $text")
        val played = ImageKodec.decodeAnimation(out.readBytes())
        assertEquals(3, played.frames.size, "djxl's frames")
        for (i in 0 until 3) {
            assertContentEquals(anim.frames[i].bitmap.argb, played.frames[i].bitmap.argb, "frame $i in djxl")
            assertEquals(anim.frames[i].delayMillis, played.frames[i].delayMillis, "delay of frame $i in djxl")
        }
    }

    private fun worst(a: KiteBitmap16, b: KiteBitmap16): Int {
        var worst = 0
        for (i in a.samples.indices) worst = maxOf(worst, abs((a.samples[i].toInt() and 0xFFFF) - (b.samples[i].toInt() and 0xFFFF)))
        return worst
    }
}
