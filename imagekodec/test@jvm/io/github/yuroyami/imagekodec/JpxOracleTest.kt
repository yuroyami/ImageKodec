package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.JpxDecoder

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * T-44: the pure-Kotlin JPX decoder against OpenJPEG. Fixtures are produced
 * on the fly with opj_compress from a deterministic PPM, decoded with
 * [JpxDecoder], and compared per-pixel against opj_decompress on the same
 * file. Skips cleanly when the OpenJPEG tools are absent.
 */
class JpxOracleTest {

    private val compress get() = Tools.require("opj_compress")
    private val decompress get() = Tools.require("opj_decompress")

    private fun tools(): Boolean = Tools.hasAll("opj_compress", "opj_decompress")

    /** Deterministic 97x61 RGB test card: gradients + blocks + a few edges. */
    private fun ppm(w: Int = 97, h: Int = 61, gray: Boolean = false): File {
        val header = "P${if (gray) 5 else 6}\n$w $h\n255\n".encodeToByteArray()
        val body = ByteArray(w * h * (if (gray) 1 else 3))
        var i = 0
        for (y in 0 until h) for (x in 0 until w) {
            val r = (x * 255 / (w - 1))
            val g = (y * 255 / (h - 1))
            val b = if ((x / 8 + y / 8) % 2 == 0) 230 else 25
            if (gray) body[i++] = ((r + g + b) / 3).toByte()
            else { body[i++] = r.toByte(); body[i++] = g.toByte(); body[i++] = b.toByte() }
        }
        return File.createTempFile("kite-jpx", ".ppm").apply {
            deleteOnExit()
            writeBytes(header + body)
        }
    }

    private fun run(vararg args: String): Int {
        val proc = ProcessBuilder(args.toList()).redirectErrorStream(true).start()
        val out = ByteArrayOutputStream()
        proc.inputStream.copyTo(out)
        if (!proc.waitFor(60, TimeUnit.SECONDS)) { proc.destroyForcibly(); return -1 }
        return proc.exitValue()
    }

    @Test
    fun malformedTileOriginsAreRejectedByOpenjpeg() {
        assumeTrue("OpenJPEG tools not installed", tools())
        val jp2 = File.createTempFile("kite-grid", ".jp2").apply { deleteOnExit() }
        val decoded = File.createTempFile("kite-grid", ".ppm").apply { deleteOnExit() }
        for (bytes in invalidJp2Geometries()) {
            jp2.writeBytes(bytes)
            assertTrue(run(decompress.path, "-i", jp2.path, "-o", decoded.path) != 0)
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(bytes) }
        }
    }

    private class Pnm(val w: Int, val h: Int, val comps: Int, val data: ByteArray)

    private fun readPnm(f: File): Pnm {
        val d = f.readBytes()
        var p = 0
        fun token(): String {
            while (d[p].toInt().toChar().isWhitespace()) p++
            if (d[p].toInt().toChar() == '#') { while (d[p].toInt().toChar() != '\n') p++; return token() }
            val sb = StringBuilder()
            while (p < d.size && !d[p].toInt().toChar().isWhitespace()) sb.append(d[p++].toInt().toChar())
            return sb.toString()
        }
        val magic = token()
        val comps = if (magic == "P6") 3 else 1
        val w = token().toInt(); val h = token().toInt(); val maxval = token().toInt()
        p++ // single whitespace after maxval
        // A 16-bit sample is two bytes, high first: keep its top byte, the 8 bits the decoder returns.
        if (maxval > 255) return Pnm(w, h, comps, ByteArray(w * h * comps) { d[p + 2 * it] })
        return Pnm(w, h, comps, d.copyOfRange(p, p + w * h * comps))
    }

    /** Encode [src] with opj_compress + [extra] args, return the .jp2 file, or with [raw] the bare codestream. */
    private fun encode(src: File, vararg extra: String, raw: Boolean = false): File {
        val jp2 = File.createTempFile("kite-jpx", if (raw) ".j2k" else ".jp2").apply { deleteOnExit() }
        val code = run(compress.absolutePath, "-i", src.absolutePath, "-o", jp2.absolutePath, *extra)
        assertEquals(0, code, "opj_compress failed")
        return jp2
    }

    /** Decode [jp2] with both decoders and return (kite, oracle). */
    private fun both(jp2: File): Pair<JpxDecoder.Result, Pnm> {
        val kite = JpxDecoder.decode(jp2.readBytes())
        assertNotNull(kite, "JpxDecoder returned null")
        val out = File.createTempFile("kite-jpx-ref", if (kite.colorSpace == "DeviceRGB") ".ppm" else ".pgm")
            .apply { deleteOnExit() }
        val code = run(decompress.absolutePath, "-i", jp2.absolutePath, "-o", out.absolutePath)
        assertEquals(0, code, "opj_decompress failed")
        return kite to readPnm(out)
    }

    /** Decode [jp2] with the [levels] finest wavelet levels dropped, by both decoders. */
    private fun bothReduced(jp2: File, levels: Int): Pair<JpxDecoder.Result, Pnm> {
        val kite = JpxDecoder.decode(jp2.readBytes(), 1 shl levels)
        assertNotNull(kite, "JpxDecoder returned null")
        val out = File.createTempFile("kite-jpx-ref", if (kite.colorSpace == "DeviceRGB") ".ppm" else ".pgm")
            .apply { deleteOnExit() }
        val code = run(decompress.absolutePath, "-i", jp2.absolutePath, "-o", out.absolutePath, "-r", "$levels")
        assertEquals(0, code, "opj_decompress -r $levels failed")
        return kite to readPnm(out)
    }

    /**
     * The 9/7 allowance: a level here and there, where OpenJPEG's float arithmetic and our fixed
     * point round a sample to different sides. Rounding once instead of truncating took the mean
     * from 1.03 to under 0.02 (#101), so the mean limit catches a bias the per-sample one cannot.
     */
    private val irreversible = 1
    private val irreversibleMean = 0.05

    private fun compare(tag: String, kite: JpxDecoder.Result, ref: Pnm, tolerance: Int, maxMean: Double = if (tolerance == 0) 0.0 else irreversibleMean) {
        assertEquals(ref.w, kite.width, "$tag width")
        assertEquals(ref.h, kite.height, "$tag height")
        val comps = if (kite.colorSpace == "DeviceRGB") 3 else 1
        assertEquals(ref.comps, comps, "$tag component count")
        var maxDiff = 0
        var sum = 0L
        for (i in kite.pixelBytes.indices) {
            val a = kite.pixelBytes[i].toInt() and 0xFF
            val b = ref.data[i].toInt() and 0xFF
            val diff = if (a > b) a - b else b - a
            if (diff > maxDiff) maxDiff = diff
            sum += diff
        }
        val mean = sum.toDouble() / kite.pixelBytes.size
        println("[T-44] $tag: maxDiff=$maxDiff meanDiff=${(mean * 1000).toInt() / 1000.0}")
        assertTrue(maxDiff <= tolerance, "$tag max per-pixel diff $maxDiff must be <= $tolerance")
        assertTrue(mean <= maxMean, "$tag mean diff $mean must be <= $maxMean")
    }

    @Test
    fun lossless_rgb_53_matches_openjpeg_exactly() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm()) // defaults: reversible 5/3, RCT, LRCP, one tile
        val (kite, ref) = both(jp2)
        compare("lossless-rgb", kite, ref, tolerance = 0)
    }

    @Test
    fun lossless_gray_matches_openjpeg_exactly() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm(gray = true))
        val (kite, ref) = both(jp2)
        compare("lossless-gray", kite, ref, tolerance = 0)
    }

    @Test
    fun rateLimitedReversibleLayersMatchOpenjpegExactly() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        for (gray in listOf(true, false)) {
            val src = ppm(gray = gray)
            for (rate in listOf(2, 4, 8, 16, 32, 64)) {
                val jp2 = encode(src, "-r", "$rate")
                val (kite, ref) = both(jp2)
                compare("rate-$rate gray=$gray", kite, ref, tolerance = 0)
                for (levels in 1..3) {
                    val (reduced, reducedRef) = bothReduced(jp2, levels)
                    compare("rate-$rate gray=$gray reduced-$levels", reduced, reducedRef, tolerance = 0)
                }
            }
        }
    }

    @Test
    fun partialBitplaneVectorsMatchOpenjpegExactly() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        for (size in listOf(16, 32, 64)) {
            val jp2 = File.createTempFile("kite-partial", ".j2k").apply {
                deleteOnExit()
                writeBytes(Jp2ReconstructionTest().encoded(size))
            }
            val (kite, ref) = both(jp2)
            compare("partial-$size", kite, ref, tolerance = 0)
            for (levels in 1..3) {
                val (reduced, reducedRef) = bothReduced(jp2, levels)
                compare("partial-$size reduced-$levels", reduced, reducedRef, tolerance = 0)
            }
        }
    }

    @Test
    fun lossy_97_stays_close_to_openjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm(), "-I", "-r", "10")
        val (kite, ref) = both(jp2)
        compare("lossy-97", kite, ref, tolerance = irreversible)
    }

    @Test
    fun rpcl_progression_and_multiple_layers_decode() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm(), "-p", "RPCL", "-r", "20,10,1")
        val (kite, ref) = both(jp2)
        compare("rpcl-layers", kite, ref, tolerance = 0)
    }

    @Test
    fun tiled_image_decodes() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm(), "-t", "64,64")
        val (kite, ref) = both(jp2)
        compare("tiled", kite, ref, tolerance = 0)
    }

    @Test
    fun explicit_precincts_and_sop_eph_decode() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = encode(ppm(), "-c", "[32,32]", "-SOP", "-EPH")
        val (kite, ref) = both(jp2)
        compare("precincts", kite, ref, tolerance = 0)
    }

    @Test
    fun an_image_whose_origin_is_not_zero_decodes() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        // At (5, 3) the first precinct of a high-pass band starts at an odd sample.
        val (kite, ref) = both(encode(ppm(), "-d", "5,3"))
        compare("offset", kite, ref, tolerance = 0)
    }

    @Test
    fun a_reduced_decode_matches_openjpeg_reduce() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        // Each case at an eighth, a quarter and a half: lossless cases must match exactly.
        val cases = listOf(
            Triple("lossless-rgb", encode(ppm()), 0),
            Triple("lossless-gray", encode(ppm(gray = true)), 0),
            Triple("lossy-97", encode(ppm(), "-I", "-r", "10"), irreversible),
            Triple("rpcl-layers", encode(ppm(), "-p", "RPCL", "-r", "20,10,1"), 0),
            Triple("tiled", encode(ppm(), "-t", "64,64"), 0),
            Triple("precincts", encode(ppm(), "-c", "[32,32]", "-SOP", "-EPH"), 0),
        )
        for ((tag, jp2, tolerance) in cases) {
            for (levels in 1..3) {
                val (kite, ref) = bothReduced(jp2, levels)
                compare("$tag reduced by ${1 shl levels}", kite, ref, tolerance)
            }
        }
    }

    @Test
    fun an_offset_image_matches_openjpeg_where_both_have_pixels() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        // The image starts at (5, 3), so its reduced grid starts part of a sample in. OpenJPEG's
        // reduced image can then be one pixel smaller than the rounded-up size this decoder gives.
        val jp2 = encode(ppm(), "-d", "5,3")
        for (levels in 1..3) {
            val kite = assertNotNull(JpxDecoder.decode(jp2.readBytes(), 1 shl levels), "JpxDecoder returned null")
            val out = File.createTempFile("kite-jpx-ref", ".ppm").apply { deleteOnExit() }
            assertEquals(0, run(decompress.absolutePath, "-i", jp2.absolutePath, "-o", out.absolutePath, "-r", "$levels"))
            val ref = readPnm(out)
            assertEquals((97 + (1 shl levels) - 1) shr levels, kite.width, "width at level $levels")
            assertEquals((61 + (1 shl levels) - 1) shr levels, kite.height, "height at level $levels")
            for (y in 0 until minOf(ref.h, kite.height)) for (x in 0 until minOf(ref.w, kite.width)) for (c in 0 until 3) {
                val a = kite.pixelBytes[(y * kite.width + x) * 3 + c].toInt() and 0xFF
                val b = ref.data[(y * ref.w + x) * 3 + c].toInt() and 0xFF
                assertEquals(b, a, "level $levels, pixel ($x, $y), component $c")
            }
        }
    }

    @Test
    fun a_reduced_decode_allocates_for_the_smaller_image() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        // 1,600 by 1,200 lossy: the dropped levels keep neither coefficients nor samples.
        val bytes = encode(ppm(1600, 1200), "-I", "-r", "20").readBytes()
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        fun allocated(block: () -> Unit): Long {
            val before = bean.getThreadAllocatedBytes(Thread.currentThread().id)
            block()
            return bean.getThreadAllocatedBytes(Thread.currentThread().id) - before
        }
        repeat(2) { JpxDecoder.decode(bytes); JpxDecoder.decode(bytes, 8) } // warm up
        val full = allocated { JpxDecoder.decode(bytes) }
        val eighth = allocated { JpxDecoder.decode(bytes, 8) }
        println("jpx full: $full bytes, 1/8: $eighth bytes")
        assertTrue(eighth < full / 8, "full $full bytes, 1/8 $eighth bytes")
    }

    @Test
    fun a_reduction_past_the_wavelet_levels_averages_the_rest() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        // Two resolutions: one wavelet level. An eighth drops that level, then averages 4 by 4.
        val jp2 = encode(ppm(), "-n", "2")
        val kite = JpxDecoder.decode(jp2.readBytes(), 8)
        assertNotNull(kite, "JpxDecoder returned null")
        val (_, half) = bothReduced(jp2, 1)
        val w = (half.w + 3) / 4
        val h = (half.h + 3) / 4
        assertEquals(w, kite.width)
        assertEquals(h, kite.height)
        for (oy in 0 until h) for (ox in 0 until w) for (c in 0 until 3) {
            var sum = 0
            var count = 0
            for (y in oy * 4 until minOf(oy * 4 + 4, half.h)) for (x in ox * 4 until minOf(ox * 4 + 4, half.w)) {
                sum += half.data[(y * half.w + x) * 3 + c].toInt() and 0xFF
                count++
            }
            val expected = (sum + count / 2) / count
            assertEquals(expected, kite.pixelBytes[(oy * w + ox) * 3 + c].toInt() and 0xFF, "pixel ($ox, $oy), component $c")
        }
    }

    /**
     * A file no OpenJPEG run produced: the ffmpeg-encoded JP2 that `Jp2DecoderTest` and
     * `FuzzTest` share. It used to be a JPX stream cut out of a PDF in a sibling repository,
     * so the test skipped on every checkout without that repository, CI included. The file
     * uses the irreversible 9/7 wavelet, so it gets the same allowance as `lossy-97`.
     */
    @Test
    fun a_jp2_from_another_encoder_matches_openjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val jp2 = File.createTempFile("kite-jpx-ffmpeg", ".jp2").apply {
            deleteOnExit()
            writeBytes(hex(JP2))
        }
        val (kite, ref) = both(jp2)
        compare("ffmpeg-fixture", kite, ref, tolerance = irreversible)
    }

    @Test
    fun all_guard_bit_counts_match_openjpeg_exactly() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        for (guard in 0..7) {
            val jp2 = encode(ppm(gray = true), "-GuardBits", "$guard")
            val (kite, ref) = both(jp2)
            compare("guard-$guard", kite, ref, tolerance = 0)
        }
    }


    /** A [w] by [h] binary PNM of 16-bit samples, [comps] per pixel from [sample]. */
    private fun pnm16(w: Int, h: Int, comps: Int, sample: (x: Int, y: Int, c: Int) -> Int): File {
        val header = "${if (comps == 3) "P6" else "P5"}\n$w $h\n65535\n".encodeToByteArray()
        val body = ByteArray(w * h * comps * 2)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until comps) {
            val v = sample(x, y, c)
            val o = ((y * w + x) * comps + c) * 2
            body[o] = (v shr 8).toByte()
            body[o + 1] = v.toByte()
        }
        return File.createTempFile("kite-jpx-16", if (comps == 3) ".ppm" else ".pgm").apply {
            deleteOnExit()
            writeBytes(header + body)
        }
    }

    /**
     * Full-scale 16-bit content through the 9/7 path, against `opj_decompress` at full size and
     * at every reduction, compared on the top byte of each sample. A full-scale coefficient used
     * to overflow the fixed-point lifting, and half of a checkerboard's samples came out wrong (#101).
     */
    @Test
    fun fullScale16BitIrreversibleMatchesOpenjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val cases = listOf(
            "16-bit checkerboard" to pnm16(64, 48, 1) { x, y, _ -> if ((x + y) % 2 == 1) 65535 else 0 },
            "16-bit sparse" to pnm16(64, 48, 1) { x, y, _ -> if (x % 7 == 3 && y % 5 == 2) 65535 else 0 },
            "16-bit RGB checkerboard" to pnm16(64, 48, 3) { x, y, c -> if (((x + y) % 2 == 1) != (c == 1)) 65535 else 0 },
            "16-bit ramp" to pnm16(97, 61, 1) { x, y, _ -> (x * 677 + y * 331) % 65536 },
        )
        for ((tag, src) in cases) {
            for (extra in listOf(arrayOf("-I"), arrayOf("-I", "-t", "32,32"))) {
                val jp2 = encode(src, *extra)
                val name = "$tag ${extra.joinToString(" ")}"
                val (kite, ref) = both(jp2)
                compare(name, kite, ref, tolerance = irreversible)
                for (levels in 1..3) {
                    val (reduced, reducedRef) = bothReduced(jp2, levels)
                    compare("$name reduced by ${1 shl levels}", reduced, reducedRef, tolerance = irreversible)
                }
            }
        }
    }

    /**
     * Every progression order on files with more than one precinct per resolution: the 97 by 61
     * card from #56, the same in 40 by 40 tiles whose grid and image start off the origin, and a
     * planar raw stream with its chroma subsampled 2x2. The first two must match OpenJPEG exactly;
     * the subsampled one must give back its source, which OpenJPEG cannot write as one PNM.
     */
    @Test
    fun everyProgressionOrderMatchesOpenjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val card = File.createTempFile("kite-jpx-card", ".ppm").apply {
            deleteOnExit()
            val samples = ByteArray(97 * 61 * 3)
            for (y in 0 until 61) for (x in 0 until 97) {
                val o = (y * 97 + x) * 3
                samples[o] = (x * 255 / 96).toByte()
                samples[o + 1] = (y * 255 / 60).toByte()
                samples[o + 2] = (if ((x / 16 + y / 16) % 2 == 0) 230 else 25).toByte()
            }
            writeBytes("P6\n97 61\n255\n".encodeToByteArray() + samples)
        }
        val w = 160
        val h = 112
        fun source(x: Int, y: Int, c: Int) = if (c == 0) (x * 3 + y * 5) % 256 else ((x / 2 * 7) xor (y / 2 * 11) xor (c * 40)) % 256
        val raw = File.createTempFile("kite-jpx-sub", ".raw").apply {
            deleteOnExit()
            val planes = ByteArray(w * h + 2 * (w / 2) * (h / 2))
            var o = 0
            for (y in 0 until h) for (x in 0 until w) planes[o++] = source(x, y, 0).toByte()
            for (c in 1..2) for (y in 0 until h / 2) for (x in 0 until w / 2) planes[o++] = source(2 * x, 2 * y, c).toByte()
            writeBytes(planes)
        }
        for (order in listOf("LRCP", "RLCP", "RPCL", "PCRL", "CPRL")) {
            val precincts = encode(card, "-n", "4", "-b", "8,8", "-c", "[16,16],[16,16],[16,16],[16,16]", "-p", order)
            val tiled = encode(card, "-n", "3", "-c", "[16,16],[16,16],[16,16]", "-t", "40,40", "-T", "3,5", "-d", "3,5", "-p", order)
            // An image that starts off the origin takes its rounded-up size when reduced, where
            // OpenJPEG takes its grid's, so the offset tiles compare at full size only.
            for ((tag, jp2) in listOf("$order precincts" to precincts, "$order tiled" to tiled)) {
                val (kite, ref) = both(jp2)
                compare(tag, kite, ref, tolerance = 0)
            }
            for (levels in 1..2) {
                val (reduced, reducedRef) = bothReduced(precincts, levels)
                compare("$order precincts reduced by ${1 shl levels}", reduced, reducedRef, tolerance = 0)
            }
            // A bare codestream: in a JP2 file, opj_compress labels subsampled components sYCC.
            val sub = encode(raw, "-F", "$w,$h,3,8,u@1x1:2x2:2x2", "-n", "3", "-c", "[32,32],[32,32],[32,32]", "-p", order, raw = true)
            val kite = assertNotNull(JpxDecoder.decode(sub.readBytes()), "$order subsampled")
            for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3) {
                assertEquals(source(x, y, c), kite.pixelBytes[(y * w + x) * 3 + c].toInt() and 0xFF, "$order subsampled at ($x, $y), component $c")
            }
        }
    }

    /** The JP2 header's colour boxes, applied as OpenJPEG applies them, sample for sample (#57). */
    @Test
    fun headerColourBoxesMatchOpenjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        for ((tag, bytes) in Jp2ColorFixtures.converted) {
            val jp2 = File.createTempFile("kite-jpx-colr", ".jp2").apply {
                deleteOnExit()
                writeBytes(bytes)
            }
            val (kite, ref) = both(jp2)
            compare(tag, kite, ref, tolerance = 0)
        }
    }

    /**
     * Subsampled components of an image that starts off the grid of their samples (#258). OpenJPEG's
     * conversion gives the row and the column before the first chroma sample no chroma at all
     * (`sycc420_to_rgb` and `sycc422_to_rgb` pass 0 for both), so those are held to the grid instead,
     * and so are the subsamplings it does not convert, from its own component planes.
     */
    @Test
    fun subsampledComponentsOffTheOriginMatchOpenjpeg() {
        assumeTrue("OpenJPEG tools not found, skipping.", tools())
        val w = 48
        val h = 36
        for ((dx, dy) in listOf(2 to 2, 2 to 1, 1 to 2, 4 to 1, 3 to 2)) for ((ox, oy) in listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1, 3 to 5, 6 to 2)) {
            val cw = w / dx
            val ch = h / dy
            val raw = File.createTempFile("kite-jpx-origin", ".raw").apply {
                deleteOnExit()
                val luma = ByteArray(w * h) { (90 + (it % w) * 2 + it / w).toByte() }
                val chroma = (1..2).map { c -> ByteArray(cw * ch) { (100 + (it % cw) * (c + 1) + (it / cw) * (3 - c)).toByte() } }
                writeBytes(luma + chroma[0] + chroma[1])
            }
            val tag = "${dx}x$dy from ($ox, $oy)"
            val file = encode(raw, "-F", "$w,$h,3,8,u@1x1:${dx}x$dy:${dx}x$dy", "-d", "$ox,$oy", "-n", "3")
            for (levels in 0..2) {
                val planes = componentPlanes(file, levels)
                val ours = ImageKodec.decodeJpxComponents(file.readBytes(), 1 shl levels)
                fun reduced(v: Int) = (v + (1 shl levels) - 1) shr levels
                for (c in 0 until 3) {
                    val sx = if (c == 0) 1 else dx
                    val sy = if (c == 0) 1 else dy
                    val firstX = reduced((ox + sx - 1) / sx)
                    val firstY = reduced((oy + sy - 1) / sy)
                    for (y in 0 until ours.height) for (x in 0 until ours.width) {
                        val px = ((reduced(ox) + x) / sx - firstX).coerceIn(0, planes[c].w - 1)
                        val py = ((reduced(oy) + y) / sy - firstY).coerceIn(0, planes[c].h - 1)
                        assertEquals(planes[c].data[py * planes[c].w + px].toInt() and 0xFF, ours[x, y, c], "$tag at 1/${1 shl levels}, component $c at ($x, $y)")
                    }
                }
            }
            if (dx != 2) continue
            val (kite, ref) = both(file)
            assertEquals(ref.w to ref.h, kite.width to kite.height, tag)
            for (y in (oy % dy) until h) for (x in (ox % dx) until w) for (c in 0 until 3) {
                val i = (y * w + x) * 3 + c
                assertEquals(ref.data[i], kite.pixelBytes[i], "$tag at ($x, $y), channel $c")
            }
        }
    }

    /**
     * Each component of [file] as opj_decompress writes it to PGX, unsigned and 8 bits deep, with [levels]
     * levels dropped. It decodes one component at a time, since it converts all three to RGB together.
     */
    private fun componentPlanes(file: File, levels: Int): List<Pnm> = (0 until 3).map { c ->
        val out = File.createTempFile("kite-jpx-plane", ".pgx").apply { deleteOnExit() }
        assertEquals(0, run(decompress.path, "-i", file.path, "-o", out.path, "-r", "$levels", "-c", "$c"), "opj_decompress failed")
        val plane = File(out.path.removeSuffix(".pgx") + "_0.pgx").apply { deleteOnExit() }
        val d = plane.readBytes()
        val end = d.indexOf('\n'.code.toByte())
        val fields = d.decodeToString(0, end).trim().split(' ')
        assertEquals("8", fields[fields.size - 3], "bits of a PGX sample")
        Pnm(fields[fields.size - 2].toInt(), fields.last().toInt(), 1, d.copyOfRange(end + 1, d.size))
    }
}
