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
}
