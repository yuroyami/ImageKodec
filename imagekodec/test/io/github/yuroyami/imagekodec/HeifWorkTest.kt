package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import io.github.yuroyami.imagekodec.HeifParts.clap
import io.github.yuroyami.imagekodec.HeifParts.imir
import io.github.yuroyami.imagekodec.HeifParts.irot
import io.github.yuroyami.imagekodec.HeifParts.ispe
import io.github.yuroyami.imagekodec.internal.Budget
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Small HEIF files that name their items many times. The times here are generous: before each fix the same call took many
 * times as long, and grew with the square of the count or with the size of an input that hardly shows.
 */
class HeifWorkTest {

    private val black = listOf(0, 0, 0, 65535)

    /** 64 by 64 pixels, each another colour, with 4:2:0 chroma. */
    private val tile = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(64, 64, IntArray(4096) { i -> 0xFF000000.toInt() or (i % 64 * 4 shl 16) or (i / 64 * 4 shl 8) or (i * 37 and 0xFF) }), 80))

    @AfterTest
    fun restoreLimits() {
        Budget.limits = Budget.Limits()
    }

    private fun file(build: HeifBuilder.() -> Unit) = HeifBuilder().apply(build).build()

    /** Item [id] as a square grid of 256 times item [input], a square of [side] pixels. */
    private fun HeifBuilder.squareGrid(id: Int, input: Int, side: Int) {
        add(id, "grid", HeifParts.grid(16, 16, side * 16, side * 16), listOf(ispe(side * 16, side * 16)), hidden = id != primary)
        references += Triple("dimg", id.toLong(), LongArray(256) { input.toLong() })
    }

    /** Every call of the facade refuses [file], and probe says so. */
    private fun assertRefused(file: ByteArray, reason: String) {
        val info = ImageKodec.probe(file)
        assertFalse(info.isDecodable)
        assertTrue(reason in info.unsupportedReason!!, info.unsupportedReason)
        for (call in listOf<() -> Any?>(
            { ImageKodec.decode(file) }, { ImageKodec.decode16(file) }, { ImageKodec.decodeReduced(file, 2) }, { ImageKodec.decodeDownscaledTo(file, 8, 8) },
        )) {
            assertTrue(reason in assertFailsWith<UnsupportedImageException> { call() }.message!!)
        }
    }

    @Test
    fun longReferenceListsAreReadOnce() {
        val count = 65535
        val f = file {
            add(1, "iovl", HeifParts.overlay(16, 16, black, *Array(count) { 15 to 15 }), listOf(ispe(16, 16)))
            add(2, tile)
            add(3, tile, HeifParts.alphaType)
            references += Triple("dimg", 1L, LongArray(count) { 2 })
            repeat(4) { references += Triple("auxl", 3L, LongArray(count) { if (it == count - 1) 2 else 9 }) }
        }
        val probed = measureTime { assertTrue(ImageKodec.probe(f).isDecodable) }
        assertTrue(probed < 5.seconds, "probe took $probed")
        val decoded = measureTime { assertEquals(16, ImageKodec.decode(f).width) }
        assertTrue(decoded < 20.seconds, "decode took $decoded")
    }

    /** References of another kind stand between an item and those it asks for, as `cdsc` does for a description. */
    @Test
    fun manyReferencesOfAnotherKindDoNotSlowEachLookup() {
        val count = 20000
        val drawn = HeifParts.overlay(16, 16, black, *Array(count) { 15 to 15 })
        for ((type, data, input) in listOf(Triple("iovl", drawn, 2L), Triple("iovl", drawn, 3L), Triple("grid", HeifParts.grid(1, 1, 64, 64), 2L))) {
            val f = file {
                add(1, type, data, listOf(ispe(if (type == "iovl") 16 else 64, if (type == "iovl") 16 else 64)))
                add(2, "iden", ByteArray(0), listOf(irot(1)), hidden = true)
                add(3, tile)
                references += Triple("dimg", 1L, LongArray(count) { input })
                references += Triple("dimg", 2L, longArrayOf(3))
                repeat(count) { references += Triple("cdsc", 4L, longArrayOf(5)) }
            }
            val took = measureTime {
                assertTrue(ImageKodec.probe(f).isDecodable)
                // The grid of one tile names 20,000.
                if (type == "iovl") ImageKodec.decode(f) else assertFailsWith<ImageDecodeException> { ImageKodec.decode(f) }
            }
            assertTrue(took < 20.seconds, "$type of item $input took $took")
        }
    }

    @Test
    fun anOverlayConvertsOnlyWhatItsCanvasShows() {
        val f = file {
            add(1, "iovl", HeifParts.overlay(16, 16, black, *Array(20000) { -500 to -500 }), listOf(ispe(16, 16)))
            squareGrid(2, 3, 64)
            add(3, tile)
            references += Triple("dimg", 1L, LongArray(20000) { 2 })
        }
        val once = file {
            squareGrid(1, 2, 64)
            add(2, tile)
        }
        val took = measureTime { assertContentEquals(ImageKodec.decode(once).cropped(500, 500, 16, 16).argb, ImageKodec.decode(f).argb) }
        assertTrue(took < 60.seconds, "decode took $took")
    }

    /** The cut goes through the chroma of a 4:2:0 picture, whose upsampling reads the samples past the cut. */
    @Test
    fun aPartOfAnInputDrawsAsItDoesInTheWholePicture() {
        val alpha = KiteBitmap(64, 64, IntArray(4096) { 0xFF000000.toInt() or (it * 7 and 0xFF) * 0x010101 })
        val mask = HeifParts.coded(ImageKodec.encodeAvif(alpha, HeifEncodeOptions(lossless = true)))
        val turns = listOf(emptyList(), listOf(irot(1)), listOf(irot(2)), listOf(irot(3)), listOf(imir(0)), listOf(clap(40, 30, 4, 5), irot(1), imir(1)))
        for ((n, steps) in turns.withIndex()) for (withAlpha in listOf(false, true)) for ((x, y) in listOf(-13 to -21, 9 to 7, -5 to 11, 0 to 0)) {
            fun overlay(size: Int, dx: Int, dy: Int) = ImageKodec.decode16(file {
                add(1, "iovl", HeifParts.overlay(size, size, listOf(0, 0, 0, 0), dx to dy), listOf(ispe(size, size)))
                add(2, tile, *steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
                if (withAlpha) {
                    add(3, mask, HeifParts.alphaType, *steps.toTypedArray())
                    references += Triple("auxl", 3L, longArrayOf(2))
                }
            })
            val whole = overlay(120, 30, 30)
            val part = overlay(25, x, y)
            for (py in 0 until 25) for (px in 0 until 25) {
                val at = (py - y + 30) * 120 + px - x + 30
                for (k in 0 until 4) assertEquals(whole.samples[at * 4 + k], part.samples[(py * 25 + px) * 4 + k], "turn $n, alpha $withAlpha, ($x, $y): ($px, $py) channel $k")
            }
        }
    }

    @Test
    fun aDerivedImageThatTakesTooMuchWorkIsRefused() {
        // Each use shows the whole input, so that cutting it to the canvas does not help.
        val f = file {
            add(1, "iovl", HeifParts.overlay(1024, 1024, black, *Array(1100) { 0 to 0 }), listOf(ispe(1024, 1024)))
            squareGrid(2, 3, 64)
            add(3, tile)
            references += Triple("dimg", 1L, LongArray(1100) { 2 })
        }
        assertRefused(f, "pixels of work")
        // A grid of one row, one pixel high, whose tiles are not.
        val tall = file {
            add(1, "grid", byteArrayOf(0, 1, 0, 3) + HeifParts.be32(65536) + HeifParts.be32(1), listOf(ispe(65536, 1)))
            squareGrid(2, 3, 1024)
            squareGrid(3, 4, 64)
            add(4, tile)
            references += Triple("dimg", 1L, LongArray(4) { 2 })
        }
        assertRefused(tall, "pixels of work")
        // 127 powers for each sample.
        val powers = file {
            val tokens = byteArrayOf(1) + ByteArray(254) { if (it % 2 == 0) 1 else 135.toByte() }
            add(1, "sato", byteArrayOf(2, 255.toByte()) + tokens, listOf(ispe(1024, 1024), HeifParts.box("pixi", ByteArray(4) + byteArrayOf(3, 8, 8, 8)) to false))
            squareGrid(2, 3, 64)
            add(3, tile)
            references += Triple("dimg", 1L, longArrayOf(2))
        }
        assertRefused(powers, "pixels of work")
    }

    /** The header of a derived image is read once and without what follows it, however many items show that image. */
    @Test
    fun paddingAfterAHeaderIsNotRead() {
        val count = 2000
        val padding = ByteArray(4 * 1024 * 1024)
        for ((type, header) in listOf("grid" to HeifParts.grid(1, 1, 64, 64), "iovl" to HeifParts.overlay(64, 64, black, 0 to 0))) {
            val f = file {
                shared = true
                add(1, "iovl", HeifParts.overlay(16, 16, black, *Array(count) { 15 to 15 }), listOf(ispe(16, 16)))
                add(2, type, header + padding, listOf(ispe(64, 64)), hidden = true)
                add(3, tile)
                for (i in 0 until count) {
                    add(4 + i, "iden", ByteArray(0), emptyList(), hidden = true)
                    references += Triple("dimg", 4L + i, longArrayOf(2))
                }
                references += Triple("dimg", 1L, LongArray(count) { 4L + it })
                references += Triple("dimg", 2L, longArrayOf(3))
            }
            val took = measureTime { assertEquals(type == "grid", ImageKodec.probe(f).isDecodable) }
            assertTrue(took < 5.seconds, "probe of a $type took $took")
            if (type == "grid") assertEquals(16, ImageKodec.decode(f).width)
        }
    }

    @Test
    fun thePicturesKeptForALaterUseHaveALimit() {
        // 20 pictures of 4096 by 4096 pixels, each needed again after the others.
        val f = file {
            shared = true
            add(1, "iovl", HeifParts.overlay(16, 16, black, *Array(40) { -2048 to -2048 }), listOf(ispe(16, 16)))
            squareGrid(2, 3, 64)
            add(3, tile)
            for (i in 0 until 20) {
                add(4 + i, "grid", HeifParts.grid(4, 4, 4096, 4096), listOf(ispe(4096, 4096)), hidden = true)
                references += Triple("dimg", 4L + i, LongArray(16) { 2 })
            }
            references += Triple("dimg", 1L, LongArray(40) { 4L + it % 20 })
        }
        assertRefused(f, "in memory")
        val small = file {
            add(1, "iovl", HeifParts.overlay(16, 16, black, 0 to 0, 0 to 0, 1 to 1, 1 to 1), listOf(ispe(16, 16)))
            add(2, tile)
            add(3, tile)
            references += Triple("dimg", 1L, longArrayOf(2, 2, 3, 3))
        }
        Budget.limits = Budget.Limits(maxPixels = 2 * 64 * 64)
        assertTrue(ImageKodec.probe(small).isDecodable)
        assertEquals(16, ImageKodec.decode(small).width)
        Budget.limits = Budget.Limits(maxPixels = 2 * 64 * 64 - 1)
        assertRefused(small, "keeps 8192 pixels of its inputs in memory")
    }

    /** Tiles that are one coded picture stored once, as an encoder may write a flat image, stay under both limits. */
    @Test
    fun codedItemsMayShareTheirBytesUpToALimit() {
        val large = HeifParts.Coded(tile.data + ByteArray(512 * 1024), tile.properties)
        fun file(count: Int) = file {
            shared = true
            add(1, "grid", HeifParts.grid(1, 1, 64, 64), listOf(ispe(64, 64)))
            for (i in 0 until count) add(2 + i, "av01", large.data, large.properties, hidden = true)
            references += Triple("dimg", 1L, longArrayOf(2))
        }
        assertEquals(64, ImageKodec.decode(file(100)).width)
        val refused = file(200)
        for (call in listOf<() -> Any?>({ ImageKodec.probe(refused) }, { ImageKodec.decode(refused) }, { ImageKodec.decode16(refused) })) {
            assertTrue("the coded items and samples hold" in assertFailsWith<ImageDecodeException> { call() }.message!!)
        }
    }

    @Test
    fun samplesMayShareTheirBytesUpToALimit() {
        val sample = tile.data + ByteArray(512 * 1024)
        fun sequence(count: Int) = HeifBuilder("avis", listOf("avis", "msf1")).apply {
            shared = true
            primary = null
            addTrack(1, "av01", 64, 64, tile.properties.first().first, List(count) { sample })
        }.build()
        val few = sequence(100)
        assertTrue(few.size < 600 * 1024)
        assertEquals(100, ImageKodec.probe(few).frameCount)
        assertEquals(3, ImageKodec.decodeAnimation(few, maxFrames = 3).frames.size)
        assertTrue("the coded items and samples hold" in assertFailsWith<ImageDecodeException> { ImageKodec.probe(sequence(200)) }.message!!)
    }

    @Test
    fun anItemTurnedAGreatManyTimesIsRefused() {
        fun turned(times: Int) = HeifBuilder("avif", listOf("avif", "mif1")).apply {
            shared = true
            val turn = irot(1)
            add(1, tile, *Array(times) { turn })
        }.build()
        assertEquals(64, ImageKodec.decode(turned(16)).width)
        for (call in listOf<(ByteArray) -> Any?>({ ImageKodec.probe(it) }, { ImageKodec.decode(it) })) {
            assertTrue("turned 17 times" in assertFailsWith<UnsupportedImageException> { call(turned(17)) }.message!!)
        }
    }

    /** Without a limit, the entries of one item in `ipma` add up. libheif 1.17.6 goes by the first one too, and libavif 1.0.4 refuses the file. */
    @Test
    fun anItemAssociatedTwiceKeepsItsFirstProperties() {
        val f = file {
            add(1, tile, irot(1))
            add(2, tile, irot(1), imir(0))
        }
        val once = f.copyOf()
        val at = (0 until f.size - 4).first { f.decodeToString(it, it + 4) == "ipma" } + 12
        val second = at + 3 + f[at + 2]
        assertEquals(2, f[second + 1].toInt())
        f[second + 1] = 1
        assertEquals(ImageKodec.probe(once).orientation, ImageKodec.probe(f).orientation)
        assertContentEquals(ImageKodec.decode(once, applyOrientation = true).argb, ImageKodec.decode(f, applyOrientation = true).argb)
    }

    @Test
    fun onlyThumbnailsThatMayBeShownArePlanned() {
        val uses = 20000
        val small = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(16, 16, IntArray(256) { -1 })))
        val f = file {
            shared = true
            add(1, tile)
            add(2, "iovl", HeifParts.overlay(32, 32, black, *Array(uses) { 31 to 31 }), listOf(ispe(32, 32)), hidden = true)
            add(3, small)
            val nothing = ByteArray(0)
            for (i in 0 until 2000) {
                add(4 + i, "iden", nothing, emptyList(), hidden = true)
                references += Triple("dimg", 4L + i, longArrayOf(2))
                references += Triple("thmb", 4L + i, longArrayOf(1))
            }
            references += Triple("dimg", 2L, LongArray(uses) { 3 })
        }
        lateinit var shown: KiteBitmap
        val took = measureTime { shown = ImageKodec.decodeThumbnail(f)!! }
        assertEquals(32, shown.width)
        assertTrue(took < 20.seconds, "decodeThumbnail took $took")
        // The best fit cannot be shown, so the next one is.
        val fallback = file {
            add(1, tile)
            add(2, "sato", byteArrayOf(2, 1, 40), listOf(ispe(32, 32)), hidden = true)
            add(3, small)
            references += Triple("dimg", 2L, longArrayOf(3))
            for (t in 2L..3L) references += Triple("thmb", t, longArrayOf(1))
        }
        assertEquals(16, ImageKodec.decodeThumbnail(fallback)!!.width)
    }

    @Test
    fun aSampleTransformTakesTheInputsItsTokensCanName() {
        fun transform(inputs: Int) = file {
            add(1, "sato", byteArrayOf(2, 1, 1), listOf(ispe(64, 64), HeifParts.box("pixi", ByteArray(4) + byteArrayOf(3, 8, 8, 8)) to false))
            add(2, tile)
            references += Triple("dimg", 1L, LongArray(inputs) { 2 })
        }
        assertTrue(ImageKodec.probe(transform(32)).isDecodable)
        assertEquals(64, ImageKodec.decode(transform(32)).width)
        assertRefused(transform(33), "33 inputs")
    }

    @Test
    fun theWorkOfAnOverlayCountsItsInputsOnceAndWhatShowsOfEachUse() {
        val f = file {
            add(1, "iovl", HeifParts.overlay(100, 64, black, 0 to 0, 90 to 0, 200 to 0), listOf(ispe(100, 64)))
            add(2, tile)
            references += Triple("dimg", 1L, longArrayOf(2, 2, 2))
        }
        val work = 64L * 64 + 64 * 64 + 10 * 64 + 2 * 256
        Budget.limits = Budget.Limits(maxWork = work)
        assertTrue(ImageKodec.probe(f).isDecodable)
        assertEquals(100, ImageKodec.decode(f).width)
        Budget.limits = Budget.Limits(maxWork = work - 1)
        assertRefused(f, "$work pixels of work")
    }

    /** So the largest grid, of 2^28 pixels, stays far from the limit of 2^30 with its alpha. */
    @Test
    fun aGridCountsEachOfItsTilesOnce() {
        val f = file {
            add(1, "grid", HeifParts.grid(1, 2, 128, 64), listOf(ispe(128, 64)))
            add(2, tile)
            add(3, tile)
            add(4, "grid", HeifParts.grid(1, 2, 128, 64), listOf(ispe(128, 64), HeifParts.alphaType), hidden = true)
            add(5, tile)
            add(6, tile)
            references += Triple("dimg", 1L, longArrayOf(2, 3))
            references += Triple("dimg", 4L, longArrayOf(5, 6))
            references += Triple("auxl", 4L, longArrayOf(1))
        }
        val work = 4L * 64 * 64
        Budget.limits = Budget.Limits(maxWork = work)
        assertTrue(ImageKodec.probe(f).isDecodable)
        assertEquals(128, ImageKodec.decode(f).width)
        Budget.limits = Budget.Limits(maxWork = work - 1)
        assertRefused(f, "$work pixels of work")
    }

    /** The three fields of an `iloc` extent may have no bytes, so its count of extents costs nothing to raise. */
    @Test
    fun extentsWithoutBytesAreNotListed() {
        fun full(type: String, payload: ByteArray) = HeifParts.box(type, ByteArray(4) + payload)
        fun file(entries: Int, extents: Int, declared: Boolean): ByteArray {
            var infe = ByteArray(0)
            for (id in 1..if (declared) entries else 1) {
                infe += HeifParts.box("infe", byteArrayOf(2, 0, 0, 0) + HeifParts.be16(id) + HeifParts.be16(0) + "av01".encodeToByteArray() + byteArrayOf(0))
            }
            var iloc = HeifParts.be16(0) + HeifParts.be16(entries)
            for (i in 1..entries) iloc += HeifParts.be16(if (declared) i else 9999) + HeifParts.be16(0) + HeifParts.be16(extents)
            val hdlr = full("hdlr", ByteArray(4) + "pict".encodeToByteArray() + ByteArray(13))
            val items = full("iinf", HeifParts.be16(if (declared) entries else 1) + infe)
            return HeifParts.box("ftyp", "avif".encodeToByteArray() + ByteArray(4) + "avifmif1miaf".encodeToByteArray()) +
                full("meta", hdlr + full("pitm", HeifParts.be16(1)) + full("iloc", iloc) + items)
        }
        for (declared in listOf(true, false)) {
            for (call in listOf<(ByteArray) -> Any?>({ ImageKodec.probe(it) }, { ImageKodec.decode(it) })) {
                val message = assertFailsWith<ImageDecodeException> { call(file(400, 0xFFFF, declared)) }.message!!
                assertTrue("lists 65535 extents of 0 bytes" in message, message)
            }
        }
    }
}
