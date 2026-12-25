package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * AVIF files (#41) written by libavif's avifenc, read through [ImageKodec] and compared with
 * libavif's own reading of them: every subsampling and depth, both ranges, the matrices, alpha
 * straight and premultiplied, grids and the first frame of a sequence.
 *
 * The reference is `tools/avif_rgb.c`, compiled here against the installed libavif, which
 * converts through libavif's built-in float path with bilinear chroma rather than through
 * libyuv's fixed point, as avifdec does. That path computes in single precision and this
 * library in double, so an 8-bit sample may differ by one level. At 16 bits each sample is
 * also held to the 8-bit sample [ImageKodec.decode] gives, so it may sit up to half a level
 * of 8 bits from libavif's.
 *
 * libavif leaves the clean aperture, rotation and mirror to its caller; libheif's heif-convert
 * applies all three, so it checks the geometry on 4:4:4 files, where the two libraries convert
 * alike. Skips cleanly without avifenc, heif-convert, a C compiler and libavif's headers.
 */
class AvifOracleTest {

    private fun run(vararg args: String): Pair<Int, String> {
        val proc = ProcessBuilder(args.toList()).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        if (!proc.waitFor(300, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return -1 to ""
        }
        return proc.exitValue() to out.toString()
    }

    private fun temp(ext: String) = File.createTempFile("kite-avif", ext).apply { deleteOnExit() }

    /** The libavif reference reader, built once from `tools/avif_rgb.c`. */
    private val reader: File? by lazy { Tools.build("avif_rgb.c", "-lavif") }

    private fun tools(): Boolean = Tools.hasAll("avifenc", "heif-convert") && reader != null

    /** A source with smooth gradients, hard edges and, for [alpha], a ramp of opacity reaching 0. */
    private fun source(width: Int, height: Int, alpha: Boolean): File {
        val argb = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val r = x * 255 / (width - 1)
            val g = if ((x / 9 + y / 7) % 2 == 0) 230 else 20
            val b = y * 255 / (height - 1)
            val a = if (alpha) (x + y) * 255 / (width + height - 2) else 255
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return temp(".png").apply { writeBytes(ImageKodec.encodePng(KiteBitmap(width, height, argb))) }
    }

    private fun encode(vararg args: String): ByteArray {
        val out = temp(".avif")
        val quality = if ("-l" in args) emptyArray() else arrayOf("-q", "60")
        val (code, text) = run(Tools.require("avifenc").path, "-s", "8", *quality, *args, out.path)
        assertEquals(0, code, "avifenc failed: $text")
        return out.readBytes()
    }

    /** libavif's reading of [data] at [depth] bits, before any crop or orientation. */
    private fun reference(data: ByteArray, depth: Int): KiteBitmap16 {
        val input = temp(".avif").apply { writeBytes(data) }
        val out = temp(".raw")
        val (code, text) = run(reader!!.path, input.path, "$depth", out.path)
        assertEquals(0, code, "libavif could not read the file: $text")
        val b = out.readBytes()
        fun u32(at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8) or
            ((b[at + 2].toInt() and 255) shl 16) or ((b[at + 3].toInt() and 255) shl 24)
        val w = u32(0)
        val h = u32(4)
        val channels = u32(8)
        val samples = ShortArray(w * h * channels) { i ->
            if (depth == 8) ((b[12 + i].toInt() and 255) * 257).toShort()
            else ((b[12 + 2 * i].toInt() and 255) or ((b[13 + 2 * i].toInt() and 255) shl 8)).toShort()
        }
        return KiteBitmap16(w, h, channels, samples)
    }

    private fun widen(b: KiteBitmap, channels: Int): KiteBitmap16 =
        KiteBitmap16(b.width, b.height, channels, ShortArray(b.width * b.height * channels) { i ->
            val px = b.argb[i / channels]
            val c = i % channels
            val v = if (c == 3) px ushr 24 else (px ushr (16 - 8 * c)) and 255
            (v * 257).toShort()
        })

    /**
     * [got] within [tolerance] of [want] in every sample. With [premultiplied] the colour is
     * compared multiplied by its alpha, as it is shown: libavif rounds a premultiplied 4:4:4 image's
     * colour to 8 bits before dividing by alpha, which a nearly transparent pixel magnifies.
     */
    private fun assertClose(name: String, got: KiteBitmap16, want: KiteBitmap16, tolerance: Int, premultiplied: Boolean = false) {
        assertEquals(Triple(want.width, want.height, want.channels), Triple(got.width, got.height, got.channels), "$name shape")
        fun sample(b: KiteBitmap16, i: Int): Int {
            val v = b.samples[i].toInt() and 0xFFFF
            if (!premultiplied || b.channels != 4 || i % 4 == 3) return v
            val a = b.samples[i - i % 4 + 3].toInt() and 0xFFFF
            return ((v.toLong() * a + 32767) / 65535).toInt()
        }
        var worst = 0
        var at = 0
        for (i in want.samples.indices) {
            val d = kotlin.math.abs(sample(got, i) - sample(want, i))
            if (d > worst) {
                worst = d
                at = i
            }
        }
        assertTrue(worst <= tolerance, "$name differs from libavif by $worst at pixel ${at / want.channels}, channel ${at % want.channels}")
    }

    /** [data] read by ImageKodec at 8 and 16 bits and by libavif, and probed. */
    private fun check(name: String, data: ByteArray, frames: Int = 1, premultiplied: Boolean = false) {
        val narrow = ImageKodec.decode(data)
        val wide = ImageKodec.decode16(data)
        val ref8 = reference(data, 8)
        val ref16 = reference(data, 16)
        assertClose("$name at 8 bits", widen(narrow, ref8.channels), ref8, if (premultiplied) 3 * 257 else 257, premultiplied)
        assertClose("$name at 16 bits", wide, ref16, if (premultiplied) 3 * 257 else 1, premultiplied)
        assertContentEquals(narrow.argb, wide.toBitmap().argb, "$name: decode16 does not narrow to decode")
        val info = ImageKodec.probe(data)
        assertEquals(ImageFormat.AVIF, info.format, name)
        assertEquals(narrow.width to narrow.height, info.width to info.height, "$name probe size")
        assertEquals(ref8.channels == 4, info.hasAlpha, "$name probe alpha")
        assertEquals(frames, info.frameCount, "$name frame count")
        assertTrue(info.isDecodable, "$name: ${info.unsupportedReason}")
    }

    @Test
    fun subsamplingsDepthsAndRanges() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val src = source(203, 117, alpha = false)
        for (yuv in listOf("420", "422", "444", "400")) {
            for (depth in listOf(8, 10, 12)) {
                check("$yuv at $depth bits", encode("-y", yuv, "-d", "$depth", src.path))
            }
        }
        check("limited range", encode("-y", "420", "-r", "limited", src.path))
        check("lossless", encode("-l", src.path))
    }

    @Test
    fun matrices() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val src = source(160, 96, alpha = false)
        // BT.709, BT.601, BT.2020, chromaticity-derived, FCC, SMPTE 240, unspecified, identity, YCgCo.
        for (cicp in listOf("1/13/1", "1/13/5", "9/16/9", "12/13/12", "4/13/4", "7/13/7", "2/2/2", "1/13/0", "2/2/8")) {
            val yuv = if (cicp.endsWith("/0") || cicp.endsWith("/8")) "444" else "420"
            val data = encode("-y", yuv, "--cicp", cicp, src.path)
            check("matrix $cicp", data)
            val reported = ImageKodec.probe(data).colorProfile?.cicp?.toList()
            assertEquals(cicp.split("/").map { it.toInt() } + 1, reported, "matrix $cicp reported")
        }
    }

    @Test
    fun alpha() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val src = source(201, 149, alpha = true)
        check("alpha 4:2:0", encode("-y", "420", src.path))
        check("alpha 4:2:2 10-bit", encode("-y", "422", "-d", "10", src.path))
        check("premultiplied alpha", encode("-y", "420", "-p", src.path), premultiplied = true)
        check("premultiplied 12-bit 4:4:4", encode("-y", "444", "-d", "12", "-p", src.path), premultiplied = true)
    }

    @Test
    fun gridsAndSequences() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        check("grid 2x2", encode("-y", "420", "-g", "2x2", source(256, 192, alpha = false).path))
        check("grid 3x2 with alpha", encode("-y", "420", "-g", "3x2", source(192, 128, alpha = true).path))
        check("grid 4:4:4 10-bit", encode("-y", "444", "-d", "10", "-g", "3x2", source(150, 100, alpha = false).path))
        val frames = List(3) { source(120, 80, alpha = false).path }
        check("sequence", encode("-y", "420", *frames.toTypedArray()), frames = 3)
    }

    /** Frame [t] of a scene that moves: a gradient sliding under a square that crosses it. */
    private fun movingFrame(width: Int, height: Int, t: Int, alpha: Boolean): File {
        val argb = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val inSquare = x - 4 * t in 10..40 && y - 2 * t in 8..30
            val r = if (inSquare) 240 else ((x + 3 * t) * 255 / (width + 30)) and 255
            val g = if (inSquare) 40 else if (((x + t) / 9 + y / 7) % 2 == 0) 200 else 30
            val b = if (inSquare) 60 else (y * 255 / (height - 1))
            val a = if (alpha) (if (inSquare) 255 else (x + y + 5 * t) * 255 / (width + height + 40)) else 255
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return temp(".png").apply { writeBytes(ImageKodec.encodePng(KiteBitmap(width, height, argb))) }
    }

    /** libavif's reading of every frame of [data]: its repetition count, timescale, and each frame's duration and samples. */
    private class Sequence(val repetitionCount: Int, val timescale: Long, val durations: List<Long>, val frames: List<KiteBitmap16>)

    private fun referenceSequence(data: ByteArray): Sequence {
        val input = temp(".avif").apply { writeBytes(data) }
        val out = temp(".raw")
        val (code, text) = run(reader!!.path, input.path, "8", out.path, "all")
        assertEquals(0, code, "libavif could not read the sequence: $text")
        val b = out.readBytes()
        fun u32(at: Int) = (b[at].toInt() and 255) or ((b[at + 1].toInt() and 255) shl 8) or
            ((b[at + 2].toInt() and 255) shl 16) or ((b[at + 3].toInt() and 255) shl 24)
        val count = u32(0)
        var at = 12
        val durations = ArrayList<Long>()
        val frames = ArrayList<KiteBitmap16>()
        repeat(count) {
            durations += u32(at).toLong() and 0xFFFFFFFFL
            val w = u32(at + 4)
            val h = u32(at + 8)
            val channels = u32(at + 12)
            val base = at + 16
            frames += KiteBitmap16(w, h, channels, ShortArray(w * h * channels) { i -> ((b[base + i].toInt() and 255) * 257).toShort() })
            at = base + w * h * channels
        }
        return Sequence(u32(4), u32(8).toLong(), durations, frames)
    }

    private fun checkAnimation(name: String, data: ByteArray, premultiplied: Boolean = false) {
        val ref = referenceSequence(data)
        val animation = ImageKodec.decodeAnimation(data)
        assertEquals(ref.frames.size, animation.frames.size, "$name frame count")
        assertEquals(ref.frames.size, ImageKodec.probe(data).frameCount, "$name probed frame count")
        // libavif counts repetitions after the first play, -1 for ever and -2 when the file does not say.
        val plays = if (ref.repetitionCount < 0) 0L else ref.repetitionCount + 1L
        assertEquals(plays, animation.loopCount, "$name loop count")
        assertEquals(plays, ImageKodec.probe(data).loopCount, "$name probed loop count")
        for ((i, frame) in animation.frames.withIndex()) {
            val want = ref.frames[i]
            assertClose("$name frame $i", widen(frame.bitmap, want.channels), want, if (premultiplied) 3 * 257 else 257, premultiplied)
            val millis = (ref.durations[i] * 1000 + ref.timescale / 2) / ref.timescale
            assertEquals(if (millis <= 10) 100 else millis.toInt(), frame.delayMillis, "$name frame $i delay")
        }
        assertContentEquals(animation.frames[0].bitmap.argb, ImageKodec.decode(data).argb, "$name: decode shows the first frame")
        assertEquals(2, ImageKodec.decodeAnimation(data, maxFrames = 2).frames.size, "$name: maxFrames")
    }

    @Test
    fun animations() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val plain = List(8) { movingFrame(160, 96, it, alpha = false).path }
        val withAlpha = List(6) { movingFrame(150, 90, it, alpha = true).path }
        checkAnimation("4:2:0 sequence", encode("-y", "420", *plain.toTypedArray()))
        checkAnimation(
            "4:4:4 10-bit sequence that plays three times",
            encode("-y", "444", "-d", "10", "--timescale", "25", "--duration", "3", "--repetition-count", "2", *plain.toTypedArray()),
        )
        checkAnimation("sequence with a key frame every third frame", encode("-y", "420", "-k", "3", *plain.toTypedArray()))
        checkAnimation("sequence with alpha", encode("-y", "420", *withAlpha.toTypedArray()))
        checkAnimation("sequence with premultiplied alpha", encode("-y", "444", "-p", *withAlpha.toTypedArray()), premultiplied = true)
        checkAnimation("4:0:0 12-bit sequence", encode("-y", "400", "-d", "12", "--repetition-count", "0", *plain.toTypedArray()))
    }

    @Test
    fun geometryAsLibheifShowsIt() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val src = source(90, 60, alpha = false)
        val cases = mutableListOf<Array<String>>()
        for (rotation in 0..3) for (mirror in listOf(null, 0, 1)) {
            if (rotation == 0 && mirror == null) continue
            cases += (listOf("--irot", "$rotation") + (mirror?.let { listOf("--imir", "$it") } ?: emptyList())).toTypedArray()
        }
        cases += arrayOf("--crop", "10,6,50,40")
        cases += arrayOf("--crop", "10,6,50,40", "--irot", "1", "--imir", "1")
        for (transform in cases) {
            val name = transform.joinToString(" ")
            val data = encode("-y", "444", *transform, src.path)
            val input = temp(".avif").apply { writeBytes(data) }
            val out = temp(".png")
            val (code, text) = run(Tools.require("heif-convert").path, input.path, out.path)
            assertEquals(0, code, "heif-convert failed: $text")
            val heif = ImageKodec.decode(out.readBytes())
            val ours = ImageKodec.decode(data, applyOrientation = true)
            assertEquals(heif.width to heif.height, ours.width to ours.height, "$name size")
            val info = ImageKodec.probe(data)
            assertEquals(heif.width to heif.height, info.displayWidth to info.displayHeight, "$name probe")
            var worst = 0
            for (i in heif.argb.indices) for (c in 0 until 3) {
                worst = maxOf(worst, kotlin.math.abs(((heif.argb[i] ushr (8 * c)) and 255) - ((ours.argb[i] ushr (8 * c)) and 255)))
            }
            assertTrue(worst <= 1, "$name differs from libheif by $worst")
        }
    }

    @Test
    fun iccProfilesAreReported() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        // A profile need not describe the pixels for this: any well-formed ICC payload is carried as is.
        val profile = temp(".icc").apply { writeBytes(MINIMAL_PROFILE) }
        val data = encode("-y", "420", "--icc", profile.path, source(64, 48, alpha = false).path)
        assertContentEquals(MINIMAL_PROFILE, ImageKodec.probe(data).colorProfile?.icc)
        check("with an ICC profile", data)
    }

    private companion object {
        /** A minimal ICC v2 header with an empty tag table: 128 bytes of header and a zero tag count. */
        val MINIMAL_PROFILE: ByteArray = ByteArray(132).also { p ->
            val size = 132
            p[0] = (size ushr 24).toByte(); p[1] = (size ushr 16).toByte(); p[2] = (size ushr 8).toByte(); p[3] = size.toByte()
            p[8] = 2
            "mntr".forEachIndexed { i, ch -> p[12 + i] = ch.code.toByte() }
            "RGB ".forEachIndexed { i, ch -> p[16 + i] = ch.code.toByte() }
            "XYZ ".forEachIndexed { i, ch -> p[20 + i] = ch.code.toByte() }
            "acsp".forEachIndexed { i, ch -> p[36 + i] = ch.code.toByte() }
        }
    }

    /** Derived images whose inputs have transforms or alpha of their own, as heif-convert shows them (#247, #248). */
    @Test
    fun derivedImagesAsLibheifShowsThem() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val picture = KiteBitmap(64, 32, IntArray(64 * 32) { i -> if (i % 64 < 32 && i / 64 < 16) 0xFFFF0000.toInt() else 0xFF0000FF.toInt() })
        val coded = HeifParts.coded(ImageKodec.encodeAvif(picture, HeifEncodeOptions(quality = 95, chroma = HeifChroma.Yuv444)))
        fun file(build: HeifBuilder.() -> Unit) = HeifBuilder().apply(build).build()
        val transforms = listOf(
            "irot 1" to arrayOf(HeifParts.irot(1)), "irot 2" to arrayOf(HeifParts.irot(2)), "irot 3" to arrayOf(HeifParts.irot(3)),
            "imir 1" to arrayOf(HeifParts.imir(1)), "clap" to arrayOf(HeifParts.clap(40, 20, -8, -4)),
            "clap, irot, imir" to arrayOf(HeifParts.clap(40, 20, -8, -4), HeifParts.irot(1), HeifParts.imir(0)),
        )
        val files = ArrayList<Pair<String, ByteArray>>()
        for ((name, steps) in transforms) {
            files += "the item with $name" to file { add(1, coded, *steps) }
            files += "iden of $name" to file {
                add(1, "iden", ByteArray(0), listOf(HeifParts.ispe(64, 32)))
                add(2, coded, *steps)
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            files += "iovl of $name" to file {
                add(1, "iovl", HeifParts.overlay(64, 64, listOf(0, 0, 0, 65535), 0 to 0), listOf(HeifParts.ispe(64, 64)))
                add(2, coded, *steps)
                references += Triple("dimg", 1L, longArrayOf(2))
            }
        }
        val gray = KiteBitmap(64, 32, IntArray(64 * 32) { 0xFF404040.toInt() })
        val alpha = HeifParts.coded(ImageKodec.encodeAvif(gray, HeifEncodeOptions(lossless = true)))
        // The alpha of the item itself, of an overlay (#248), and of the input of an iden.
        for (owner in listOf("av01" to 1L, "iovl" to 1L, "iden" to 2L)) files += "${owner.first} with alpha" to file {
            val data = if (owner.first == "iovl") HeifParts.overlay(64, 32, listOf(0, 0, 0, 65535), 0 to 0) else ByteArray(0)
            if (owner.first == "av01") add(1, coded) else add(1, owner.first, data, listOf(HeifParts.ispe(64, 32)))
            if (owner.first != "av01") {
                add(2, coded)
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            add(3, HeifParts.Coded(alpha.data, alpha.properties + HeifParts.alphaType))
            references += Triple("auxl", 3L, longArrayOf(owner.second))
        }
        if (heifConvertAbortsOnOverlayAlpha()) {
            println("iovl with alpha: left out, this libheif aborts on it with its aom decoder")
            files.removeAll { it.first == "iovl with alpha" }
        }
        for ((name, data) in files) {
            val input = temp(".avif").apply { writeBytes(data) }
            val out = temp(".png")
            val (code, text) = run(Tools.require("heif-convert").path, input.path, out.path)
            assertEquals(0, code, "$name: heif-convert failed: $text")
            val heif = ImageKodec.decode(out.readBytes())
            val ours = ImageKodec.decode(data, applyOrientation = true)
            assertEquals(heif.width to heif.height, ours.width to ours.height, "$name size")
            assertEquals(heif.width to heif.height, ImageKodec.probe(data).let { it.displayWidth to it.displayHeight }, "$name probe")
            var worst = 0
            for (i in heif.argb.indices) for (c in 0 until 4) {
                worst = maxOf(worst, kotlin.math.abs(((heif.argb[i] ushr (8 * c)) and 255) - ((ours.argb[i] ushr (8 * c)) and 255)))
            }
            assertTrue(worst <= 2, "$name differs from libheif by $worst")
        }
    }

    /**
     * True for libheif 1.21.0 to 1.21.2 without its dav1d plugin. Their aom decoder allocates an image without the
     * file's security limits, and an overlay's canvas has them, so moving a coded alpha into the canvas fails the
     * assertion `m_limits_context == limits_context`. An overlay with alpha that libheif 1.21.2 writes itself
     * aborts it as well, and with the dav1d plugin it reads both files.
     */
    private fun heifConvertAbortsOnOverlayAlpha(): Boolean {
        val tool = Tools.require("heif-convert").path
        if (!Regex("""^1\.21\.[0-2]$""", RegexOption.MULTILINE).containsMatchIn(run(tool, "--version").second)) return false
        return !run(tool, "--list-decoders").second.contains("- dav1d")
    }

    @Test
    fun aGrayGridOfOddTiles() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools())
        val tiles = List(4) { k ->
            temp(".png").apply { writeBytes(ImageKodec.encodePng(KiteBitmap(65, 65, IntArray(65 * 65) { i -> 0xFF000000.toInt() or ((i % 65 * 2 + i / 65 + k * 30) and 0xFF) * 0x010101 }))) }.path
        }
        check("gray grid of 65x65 tiles", encode("-y", "400", "-g", "2x2", *tiles.toTypedArray()))
        check("gray 2x1 grid of 65x65 tiles", encode("-y", "400", "-g", "2x1", *tiles.take(2).toTypedArray()))
    }

    /** Every level of 10 and 12 bits, read as avifdec reads it and written so that avifdec reads it back (#252). */
    @Test
    fun everyLevelOfADeepFile() {
        assumeTrue("libavif, libheif or a C compiler not installed", tools() && Tools.hasAll("avifdec"))
        for (depth in listOf(10, 12)) {
            val max = (1 shl depth) - 1
            val side = 1 shl (depth / 2)
            val ramp = ShortArray(max + 1) { ((it * 65535 + max / 2) / max).toShort() }
            // Three equal channels, because avifenc 1.3.0 reads a 16-bit gray PNG wrong: it takes the samples as if
            // they already had the depth of the AVIF, and 10 bits come out as 17 levels.
            val rgb = ShortArray(ramp.size * 3) { ramp[it / 3] }
            val png = temp(".png").apply { writeBytes(ImageKodec.encodePng16(KiteBitmap16(side, side, 3, rgb))) }
            fun levels(data: ByteArray): IntArray {
                val input = temp(".avif").apply { writeBytes(data) }
                val out = temp(".png")
                val (code, text) = run(Tools.require("avifdec").path, "-d", "16", input.path, out.path)
                assertEquals(0, code, "avifdec failed: $text")
                val b = ImageKodec.decode16(out.readBytes())
                return IntArray(max + 1) { b.samples[it * b.channels].toInt() and 0xFFFF }
            }
            val theirs = encode("-l", "-d", "$depth", "-y", "400", "-r", "full", png.path)
            val want = levels(theirs)
            assertEquals(max + 1, want.toSet().size, "avifdec's levels of $depth bits")
            val got = ImageKodec.decode16(theirs)
            for (i in 0..max) assertTrue(kotlin.math.abs((got.samples[i * got.channels].toInt() and 0xFFFF) - want[i]) <= 1, "$depth bits: level $i")
            val ours = levels(ImageKodec.encodeAvif16(KiteBitmap16(side, side, 1, ramp), HeifEncodeOptions(lossless = true, bitDepth = depth)))
            assertContentEquals(want, ours, "$depth bits: levels of a lossless encodeAvif16")
        }
    }
}
