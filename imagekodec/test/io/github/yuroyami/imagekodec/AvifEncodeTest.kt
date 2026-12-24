package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.Av1EncodeSettings
import io.github.yuroyami.imagekodec.codec.avif.Av1Encoder
import io.github.yuroyami.imagekodec.codec.avif.Av1HeifEncoder
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.AvifItem
import io.github.yuroyami.imagekodec.codec.avif.AvifProperty
import io.github.yuroyami.imagekodec.codec.avif.CoreAv1
import io.github.yuroyami.imagekodec.codec.avif.HeifPlaneMaker
import io.github.yuroyami.imagekodec.codec.avif.HeifRgbSource
import io.github.yuroyami.imagekodec.codec.avif.fourccName
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A white page with a 64 by 64 pattern of random black pixels at each (x, y, seed) of [patterns]. */
internal fun repeatedPatterns(w: Int, h: Int, patterns: List<Triple<Int, Int, Int>>): KiteBitmap {
    val argb = IntArray(w * h) { -1 }
    for ((x, y, seed) in patterns) {
        val random = Random(seed)
        for (i in 0 until 64 * 64) if (random.nextBoolean()) argb[(y + i / 64) * w + x + i % 64] = 0xFF000000.toInt()
    }
    return KiteBitmap(w, h, argb)
}

/**
 * `encodeAvif` and `encodeAvif16` (#176) on every target: the AV1 encoder of the core through the HEIF writer, read
 * back by the core's AVIF decoder. Lossless returns every input exactly (edge sizes, gray, alpha, fewer and more than
 * 256 colours, 8 to 12 bits); lossy stays within a bound; fixed inputs keep a committed hash, which also holds every
 * target to the same bytes; the cancellation check stops an encode.
 */
class AvifEncodeTest {

    @AfterTest
    fun restore() {
        ImageKodec.setTileRunner(TileRunner.Serial)
    }

    /** A [w] by [h] picture of gradients, a disc and seeded noise, with varied alpha when [alpha]. */
    private fun photo(w: Int, h: Int, alpha: Boolean = false, seed: Int = 3): KiteBitmap {
        var s = seed * 2654435761.toInt() + 1
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            s = s * 1103515245 + 12345
            val n = (s ushr 16) and 15
            val x = i % w
            val y = i / w
            val disc = (x - w / 2) * (x - w / 2) + (y - h / 3) * (y - h / 3) < w * h / 8
            val r = (x * 255 / maxOf(1, w - 1) + n).coerceIn(0, 255)
            val g = (y * 255 / maxOf(1, h - 1) + (if (disc) 60 else 0)).coerceIn(0, 255)
            val b = ((x + y) * 3 + n * 2).coerceIn(0, 255)
            val a = if (alpha) (if (disc) 255 else (x * 7 + y * 3) and 0xFF) else 255
            (a shl 24) or (r shl 16) or (g shl 8) or b
        })
    }

    private fun gray(b: KiteBitmap) = KiteBitmap(b.width, b.height, IntArray(b.argb.size) { i ->
        val p = b.argb[i]
        (p and 0xFF000000.toInt()) or (((p ushr 8) and 0xFF) * 0x010101)
    })

    /** Four colours in blocks, as a chart or a screenshot has. */
    private fun fewColours(w: Int, h: Int) = KiteBitmap(w, h, IntArray(w * h) { i ->
        val c = ((i % w) / 3 + (i / w) / 2) % 4
        intArrayOf(0xFF102030.toInt(), 0xFFF0E0D0.toInt(), 0xFF20C040.toInt(), 0xFFC02060.toInt())[c]
    })

    @Test
    fun losslessReturnsEveryPixel() {
        for ((name, b) in listOf(
            "1x1" to photo(1, 1), "one row" to photo(19, 1), "one column" to photo(1, 11), "odd with alpha" to photo(25, 13, alpha = true),
            "transparent" to KiteBitmap(5, 3, IntArray(15)), "gray" to gray(photo(14, 9)), "gray with alpha" to gray(photo(14, 9, alpha = true)),
            "four colours" to fewColours(23, 17), "many colours" to photo(40, 30),
        )) {
            for (depth in listOf(8, 10, 12)) {
                val file = ImageKodec.encodeAvif(b, HeifEncodeOptions(lossless = true, bitDepth = depth, effort = 1))
                assertContentEquals(b.argb, ImageKodec.decode(file).argb, "$name at $depth bits")
            }
        }
    }

    @Test
    fun sixteenBitLosslessReturnsWhatItsDepthHolds() {
        var s = 5
        for (channels in 1..4) for (depth in listOf(10, 12)) {
            val samples = ShortArray(9 * 7 * channels) {
                s = s * 1103515245 + 12345
                (s ushr 9).toShort()
            }
            val options = HeifEncodeOptions(lossless = true, bitDepth = depth, effort = 1)
            val once = ImageKodec.decode16(ImageKodec.encodeAvif16(KiteBitmap16(9, 7, channels, samples), options))
            val twice = ImageKodec.decode16(ImageKodec.encodeAvif16(once, options))
            assertContentEquals(once.samples, twice.samples, "$channels channels at $depth bits")
        }
    }

    @Test
    fun lossyStaysCloseToTheSource() {
        // Measured worst mean absolute error a channel at quality 90: about 2 levels; the bound leaves room.
        for ((name, b) in listOf("photo" to photo(48, 40), "odd" to photo(33, 17, alpha = true), "gray" to gray(photo(30, 20)))) {
            for (effort in 1..3) {
                val out = ImageKodec.decode(ImageKodec.encodeAvif(b, HeifEncodeOptions(quality = 90, effort = effort)))
                assertEquals(b.width, out.width)
                assertEquals(b.height, out.height)
                var sum = 0L
                for (i in b.argb.indices) for (shift in intArrayOf(0, 8, 16, 24)) {
                    sum += abs(((b.argb[i] ushr shift) and 0xFF) - ((out.argb[i] ushr shift) and 0xFF))
                }
                val mean = sum.toDouble() / (b.argb.size * 4)
                assertTrue(mean < 4.0, "$name at effort $effort: mean error $mean")
            }
        }
    }

    private fun primary(file: ByteArray): Pair<AvifContainer, AvifItem> = AvifContainer.parse(file).let { it to it.items.getValue(it.primary!!) }

    /**
     * Firefox's parser reads neither a grid nor a clean aperture, and AV1 needs neither below level 6.0 (#243): the
     * colour and the alpha are each one item of the picture's own size, whatever the chroma.
     */
    @Test
    fun oneItemOfThePicturesOwnSizeByDefault() {
        for ((w, h) in listOf(600 to 600, 601 to 601, 7 to 5, 1 to 1)) for (chroma in HeifChroma.entries) {
            val name = "${w}x$h $chroma"
            val file = ImageKodec.encodeAvif(flat(w, h), HeifEncodeOptions(chroma = chroma, effort = 1))
            val (c, item) = primary(file)
            assertEquals(2, c.items.size, "$name: the colour and the alpha")
            for (i in c.items.values) {
                assertEquals("av01", fourccName(i.type), name)
                val ispe = i.property<AvifProperty.Extent>()!!
                assertEquals(w.toLong() to h.toLong(), ispe.width to ispe.height, name)
                assertEquals(null, i.property<AvifProperty.CleanAperture>(), name)
            }
            assertTrue(!item.hidden)
            val out = ImageKodec.decode(file)
            assertEquals(w to h, out.width to out.height, name)
        }
        // Past 16384 wide no level that AVIF allows holds the picture, so it is a grid.
        val (_, wide) = primary(ImageKodec.encodeAvif(flat(16385, 3), HeifEncodeOptions(effort = 1)))
        assertEquals("grid", fourccName(wide.type))
        val (_, asked) = primary(ImageKodec.encodeAvif(flat(130, 90), HeifEncodeOptions(tileSize = 64, effort = 1)))
        assertEquals("grid", fourccName(asked.type))
    }

    /** A page whose text fills a thirtieth of it: its flat margins do not hide the text from the screen content tools (#243). */
    @OptIn(ExperimentalHeifCodecApi::class)
    @Test
    fun aPageWithWideMarginsIsScreenContent() {
        val w = 512
        val h = 256
        val luma = ShortArray(w * h) { i ->
            val x = i % w
            val y = i / w
            if (x in 128 until 192 && y in 64 until 128 && (x / 2 + y / 3) % 5 < 2) 20 else 240
        }
        val encoder = Av1Encoder(HeifPlanes(w, h, 8, 8, 0, 0, arrayOf(luma), intArrayOf(w), true), Av1EncodeSettings(117, 2, null), null)
        encoder.encode()
        assertTrue(encoder.chosenFilters!!.allowScreenContentTools)
    }

    /**
     * AV1 codes no copy from 2048 pixels away or more, and no vector further than that from the one predicted for it: a
     * picture that repeats at its two ends, and one whose neighbouring blocks repeat what lies far to the left and far
     * to the right, encode without either (#243).
     */
    @Test
    fun aPictureThatRepeatsFarApartEncodes() {
        for ((w, h) in listOf(2000 to 64, 2160 to 64, 2400 to 64, 64 to 2400, 2560 to 1440)) {
            repeats(w, h, listOf(Triple(0, 0, 1), Triple(w - 64, h - 64, 1)))
        }
        repeats(3328, 512, listOf(Triple(0, 0, 1), Triple(3264, 0, 2), Triple(1536, 448, 1), Triple(1600, 448, 2)))
    }

    /** The furthest vectors the search takes are coded: straight up, and two neighbours 2048 pixels apart (#243). */
    @Test
    fun aCopyReachesAsFarAsItsVectorCodes() {
        val up = repeats(64, 2048, listOf(Triple(0, 0, 1), Triple(0, 1984, 1)))
        val upApart = repeats(64, 2048, listOf(Triple(0, 0, 1), Triple(0, 1984, 2)))
        assertTrue(up * 3 < upApart * 2, "a repeat 1984 above takes $up bytes, and a pattern of its own $upApart")
        val across = repeats(2176, 512, listOf(Triple(0, 0, 1), Triple(2112, 0, 2), Triple(1024, 448, 1), Triple(1088, 448, 2)))
        val acrossApart = repeats(2176, 512, listOf(Triple(0, 0, 1), Triple(2112, 0, 2), Triple(1024, 448, 3), Triple(1088, 448, 4)))
        assertTrue(across * 3 < acrossApart * 2, "repeats 1024 to each side take $across bytes, and patterns of their own $acrossApart")
    }

    /** Encodes [repeatedPatterns], checks that no pixel comes back on the other side of gray, and returns the file's size. */
    private fun repeats(w: Int, h: Int, patterns: List<Triple<Int, Int, Int>>): Int {
        val b = repeatedPatterns(w, h, patterns)
        val file = ImageKodec.encodeAvif(b, HeifEncodeOptions(quality = 50, effort = 2))
        val out = ImageKodec.decode(file)
        assertEquals(w to h, out.width to out.height)
        assertEquals(0, b.argb.indices.count { ((b.argb[it] xor out.argb[it]) and 0x8000) != 0 }, "${w}x$h: pixels on the wrong side of gray")
        return file.size
    }

    /** The core's encoder takes planes made whole to its superblocks without a copy, and writes what it writes for others (#243). */
    @OptIn(ExperimentalHeifCodecApi::class)
    @Test
    fun planesMadeWholeCodeAsTheOthersDo() {
        val source = HeifRgbSource(photo(75, 37, alpha = true))
        val parameters = HeifEncodeParameters(quality = 60, lossless = false, effort = 2)
        for ((subX, subY) in listOf(0 to 0, 1 to 0, 1 to 1)) {
            val plain = HeifPlaneMaker(source, 8, false, subX, subY)
            val whole = HeifPlaneMaker(source, 8, false, subX, subY, block = CoreAv1.BLOCK)
            for ((a, b) in listOf(plain.colour(0, 0, 75, 37) to whole.colour(0, 0, 75, 37), plain.alpha(0, 0, 75, 37) to whole.alpha(0, 0, 75, 37))) {
                assertEquals(75 to 128, a.strides[0] to b.strides[0])
                assertContentEquals(Av1HeifEncoder.encode(a, parameters, null).data, Av1HeifEncoder.encode(b, parameters, null).data, "$subX $subY")
            }
        }
    }

    /** Two flat halves, translucent, which code fast. */
    private fun flat(w: Int, h: Int) = KiteBitmap(w, h, IntArray(w * h) { if (it % w <= w / 2) 0x80C06030.toInt() else 0xFF3060C0.toInt() })

    /**
     * A checkerboard of single pixels lies above the frequencies a 64 by 64 transform codes, so such a block codes
     * no residual however large its error, which once stopped the search before a smaller transform (#329).
     */
    @Test
    fun aCheckerboardOfSinglePixelsKeepsItsPattern() {
        for ((contrast, quality) in listOf(22 to 20, 10 to 50, 22 to 50, 45 to 50, 22 to 80)) for (effort in 1..2) {
            val source = KiteBitmap(128, 128, IntArray(128 * 128) { i ->
                0xFF000000.toInt() or ((if (((i % 128) xor (i / 128)) and 1 == 0) 128 + contrast else 128 - contrast) * 0x010101)
            })
            val out = ImageKodec.decode(ImageKodec.encodeAvif(source, HeifEncodeOptions(quality = quality, effort = effort)))
            for (y in 0 until 128 step 64) for (x in 0 until 128 step 64) {
                var kept = 0
                for (v in y until y + 64) for (u in x until x + 64) {
                    val sample = out.argb[v * 128 + u] and 0xFF
                    kept += if ((u xor v) and 1 == 0) sample else -sample
                }
                val amplitude = kept / 4096.0
                assertTrue(amplitude > contrast / 2.0, "$contrast at effort $effort and quality $quality: $amplitude left at ($x, $y)")
            }
        }
    }

    @Test
    fun aReversingTileRunnerWritesTheSameBytes() {
        val bitmap = photo(150, 70, alpha = true)
        val options = HeifEncodeOptions(tileSize = 64, effort = 1)
        val serial = ImageKodec.encodeAvif(bitmap, options)
        ImageKodec.setTileRunner { jobs -> for (job in jobs.asReversed()) job.run() }
        assertContentEquals(serial, ImageKodec.encodeAvif(bitmap, options))
    }

    @Test
    fun theBytesOfFixedInputsKeepTheirHash() {
        val files = listOf(
            ImageKodec.encodeAvif(photo(37, 21, alpha = true), 50),
            ImageKodec.encodeAvif(photo(70, 50), HeifEncodeOptions(quality = 80, effort = 1, chroma = HeifChroma.Yuv444)),
            ImageKodec.encodeAvif(photo(40, 33), HeifEncodeOptions(quality = 30, effort = 3, chroma = HeifChroma.Yuv422)),
            ImageKodec.encodeAvif(fewColours(30, 20), HeifEncodeOptions(lossless = true)),
            ImageKodec.encodeAvif16(KiteBitmap16(5, 4, 2, ShortArray(40) { (it * 1601).toShort() }), HeifEncodeOptions(quality = 60)),
        )
        val hashes = files.map { f -> PictureHash.md5(f).joinToString("") { b -> (b.toInt() and 0xFF).toString(16).padStart(2, '0') } }
        assertEquals(EXPECTED, hashes)
    }

    @Test
    fun theCancellationCheckStopsTheEncode() {
        val stop = IllegalStateException("stop")
        var calls = 0
        val thrown = runCatching {
            ImageKodec.encodeAvif(photo(130, 70), HeifEncodeOptions(effort = 1), cancellationCheck = { if (++calls == 3) throw stop })
        }.exceptionOrNull()
        assertTrue(thrown === stop, "$thrown")
    }

    @Test
    fun hostileArgumentsThrow() {
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeAvif(photo(2, 2), 101) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeAvif(photo(2, 2), -1) }
    }

    private companion object {
        /** The MD5 of each file, written on the JVM; every other target must write the same bytes. */
        val EXPECTED = listOf(
            "9e0ce415aeaabd0803ecad4c14558485",
            "00485b3bd9d493e803629080b113871b",
            "f871e971453e11b1d677a15d55ba106a",
            "0a02a9e27160c4c81846950096e103fd",
            "819aab2cf7089fa993612b293f3268d1",
        )
    }
}
