package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import io.github.yuroyami.imagekodec.HeifParts.clap
import io.github.yuroyami.imagekodec.HeifParts.imir
import io.github.yuroyami.imagekodec.HeifParts.irot
import io.github.yuroyami.imagekodec.HeifParts.ispe
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Derived images take their inputs as those show, with their transforms and their alpha (#247 to #251). */
class HeifDerivedTest {

    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val black = listOf(0, 0, 0, 65535)

    /** 64 by 32, red in its top left quarter and blue elsewhere, as #247 describes it. */
    private val corner = KiteBitmap(64, 32, IntArray(64 * 32) { i -> if (i % 64 < 32 && i / 64 < 16) red else blue })

    /** 64 by 32, each pixel another colour. */
    private val scene = KiteBitmap(64, 32, IntArray(64 * 32) { i -> 0xFF000000.toInt() or (i % 64 * 4 shl 16) or (i / 64 * 8 shl 8) or (i * 37 and 0xFF) })

    private fun lossless(b: KiteBitmap) = HeifParts.coded(ImageKodec.encodeAvif(b, HeifEncodeOptions(lossless = true)))

    /** The gray picture of [w] by [h] whose value at (x, y) is [value], as an alpha image. */
    private fun alpha(w: Int, h: Int, value: (Int, Int) -> Int): HeifParts.Coded {
        val gray = KiteBitmap(w, h, IntArray(w * h) { i -> 0xFF000000.toInt() or value(i % w, i / w) * 0x010101 })
        return lossless(gray).let { HeifParts.Coded(it.data, it.properties + HeifParts.alphaType) }
    }

    private fun file(brands: List<String> = listOf("avif", "mif1"), build: HeifBuilder.() -> Unit) = HeifBuilder("avif", brands).apply(build).build()

    /** Every call of the facade shows [file] as [want], turned by its orientation. */
    private fun assertShows(want: KiteBitmap, file: ByteArray, what: String) {
        val info = ImageKodec.probe(file)
        assertTrue(info.isDecodable, "$what: ${info.unsupportedReason}")
        assertEquals(want.width to want.height, info.displayWidth to info.displayHeight, what)
        val stored = ImageKodec.decode(file)
        assertEquals(info.width to info.height, stored.width to stored.height, what)
        assertEquals(want.width to want.height, ImageKodec.decode(file, applyOrientation = true).let { it.width to it.height }, what)
        assertContentEquals(want.argb, ImageKodec.decode(file, applyOrientation = true).argb, what)
        val wide = ImageKodec.decode16(file, applyOrientation = true)
        assertContentEquals(want.argb, wide.toBitmap().argb, "$what at 16 bits")
        assertEquals(info.hasAlpha, wide.hasAlpha, "$what: alpha at 16 bits")
        val half = ImageKodec.decodeDownscaledTo(file, want.width / 2, want.height / 2, applyOrientation = true)
        assertContentEquals(want.downscaledTo(want.width / 2, want.height / 2).argb, half.argb, "$what at half the size")
    }

    private class Case(val name: String, val steps: List<Pair<ByteArray, Boolean>>, val apply: (KiteBitmap) -> KiteBitmap)

    private val cases = listOf(
        Case("irot 1", listOf(irot(1))) { it.rotated270() },
        Case("irot 2", listOf(irot(2))) { it.rotated180() },
        Case("irot 3", listOf(irot(3))) { it.rotated90() },
        Case("imir 0", listOf(imir(0))) { it.flippedVertical() },
        Case("imir 1", listOf(imir(1))) { it.flippedHorizontal() },
        Case("clap", listOf(clap(24, 12, 7, -3))) { it.cropped(27, 7, 24, 12) },
        Case("clap, irot, imir", listOf(clap(24, 12, 7, -3), irot(1), imir(1))) { it.cropped(27, 7, 24, 12).rotated270().flippedHorizontal() },
    )

    @Test
    fun anIdentityItemShowsItsInputWithTheInputsTransforms() {
        for (picture in listOf(corner, scene)) for (case in cases) {
            val coded = lossless(picture)
            val want = case.apply(picture)
            val iden = file {
                add(1, "iden", ByteArray(0), emptyList())
                add(2, coded, *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            assertShows(want, iden, case.name)
            // Its own transforms come after those of the input, and those of an iden between.
            val twice = file {
                add(1, "iden", ByteArray(0), listOf(imir(0)))
                add(2, "iden", ByteArray(0), listOf(irot(3)), hidden = true)
                add(3, coded, *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
                references += Triple("dimg", 2L, longArrayOf(3))
            }
            assertShows(want.rotated90().flippedVertical(), twice, "${case.name}, then irot 3, then imir 0")
        }
    }

    /** [b] drawn at ([x], [y]) on [canvas], opaque. */
    private fun drawn(canvas: KiteBitmap, b: KiteBitmap, x: Int, y: Int): KiteBitmap {
        val out = canvas.argb.copyOf()
        for (j in 0 until b.height) for (i in 0 until b.width) {
            if (x + i in 0 until canvas.width && y + j in 0 until canvas.height) out[(y + j) * canvas.width + x + i] = b[i, j]
        }
        return KiteBitmap(canvas.width, canvas.height, out)
    }

    @Test
    fun anOverlayDrawsItsInputsWithTheirTransforms() {
        val canvas = KiteBitmap(64, 64, IntArray(64 * 64) { 0xFF000000.toInt() })
        for (case in cases) for ((x, y) in listOf(0 to 0, 5 to 9, -11 to -4, 50 to 40)) {
            val shown = case.apply(scene)
            val overlay = file {
                add(1, "iovl", HeifParts.overlay(64, 64, black, x to y), listOf(ispe(64, 64)))
                add(2, lossless(scene), *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            assertShows(drawn(canvas, shown, x, y), overlay, "${case.name} at ($x, $y)")
            val throughIden = file {
                add(1, "iovl", HeifParts.overlay(64, 64, black, x to y), listOf(ispe(64, 64), irot(1)))
                add(2, "iden", ByteArray(0), listOf(imir(1)), hidden = true)
                add(3, lossless(scene), *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
                references += Triple("dimg", 2L, longArrayOf(3))
            }
            assertShows(drawn(canvas, shown.flippedHorizontal(), x, y).rotated270(), throughIden, "${case.name}, then imir 1, at ($x, $y)")
        }
    }

    @Test
    fun aGridAndASampleTransformTakeTheirInputsWithTheirTransforms() {
        for (case in cases) {
            val tile = case.apply(scene)
            val w = tile.width
            val h = tile.height
            val grid = file {
                add(1, "grid", HeifParts.grid(2, 2, 2 * w - 3, 2 * h - 1), listOf(ispe(2 * w - 3, 2 * h - 1)))
                for (id in 2..5) add(id, lossless(scene), *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2, 3, 4, 5))
            }
            assertShows(KiteBitmap(2 * w - 3, 2 * h - 1, IntArray((2 * w - 3) * (2 * h - 1)) { i -> tile[i % (2 * w - 3) % w, i / (2 * w - 3) % h] }), grid, "grid, ${case.name}")
            // The first input, as it is.
            val pixi = HeifParts.box("pixi", byteArrayOf(0, 0, 0, 0, 3, 8, 8, 8)) to false
            val sato = file {
                add(1, "sato", byteArrayOf(2, 1, 1), listOf(pixi, HeifParts.nclx(1, 13, 0, true)))
                add(2, lossless(scene), *case.steps.toTypedArray())
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            assertShows(tile, sato, "sato, ${case.name}")
        }
    }

    @Test
    fun aGridOfSubsampledTilesTurnsWholeChromaSamples() {
        val smooth = KiteBitmap(64, 32, IntArray(64 * 32) { i -> 0xFF000000.toInt() or (i % 64 * 4 shl 16) or (i / 64 * 8 shl 8) or (255 - i % 64 * 3) })
        for (chroma in listOf(HeifChroma.Yuv420, HeifChroma.Yuv422)) {
            val coded = HeifParts.coded(ImageKodec.encodeAvif(smooth, HeifEncodeOptions(quality = 90, chroma = chroma)))
            val flat = ImageKodec.decode(file { add(1, coded) })
            fun grid(vararg steps: Pair<ByteArray, Boolean>, w: Int, h: Int) = file {
                add(1, "grid", HeifParts.grid(1, 1, w, h), listOf(ispe(w, h)))
                add(2, coded, *steps)
                references += Triple("dimg", 1L, longArrayOf(2))
            }
            assertShows(flat.rotated270(), grid(irot(1), w = 32, h = 64), "$chroma, irot 1")
            assertShows(flat.flippedHorizontal(), grid(imir(1), w = 64, h = 32), "$chroma, imir 1")
            // From an odd sample on, the chroma cannot be cut, and probe says so as decode does.
            val odd = grid(clap(32, 16, 1, 1), w = 32, h = 16)
            val info = ImageKodec.probe(odd)
            assertFalse(info.isDecodable, "$chroma")
            assertTrue(info.unsupportedReason!!.contains("chroma sample"), info.unsupportedReason)
            assertFailsWith<UnsupportedImageException> { ImageKodec.decode(odd) }
            assertFailsWith<UnsupportedImageException> { ImageKodec.decodeDownscaledTo(odd, 8, 4) }
        }
    }

    @Test
    fun theAlphaOfAnInputTurnsWithIt() {
        val mask = alpha(64, 32) { x, y -> x * 3 + y }
        for (case in cases) {
            // An iden without an alpha image is opaque, whatever its input has, as libheif shows it.
            val under = file {
                add(1, "iden", ByteArray(0), emptyList())
                add(2, lossless(scene), *case.steps.toTypedArray())
                add(3, mask)
                references += Triple("dimg", 1L, longArrayOf(2))
                references += Triple("auxl", 3L, longArrayOf(2))
            }
            assertShows(case.apply(scene), under, "alpha under iden, ${case.name}")
            // Its own covers what the input shows after its transforms.
            val turned = case.apply(scene)
            val over = file {
                add(1, "iden", ByteArray(0), listOf(irot(2)))
                add(2, lossless(scene), *case.steps.toTypedArray())
                add(3, alpha(turned.width, turned.height) { x, y -> x + 2 * y })
                references += Triple("dimg", 1L, longArrayOf(2))
                references += Triple("auxl", 3L, longArrayOf(1))
            }
            val want = KiteBitmap(turned.width, turned.height, IntArray(turned.argb.size) { i ->
                (turned.argb[i] and 0xFFFFFF) or ((i % turned.width + 2 * (i / turned.width)) shl 24)
            })
            assertShows(want.rotated180(), over, "alpha of iden, ${case.name}")
        }
    }

    @Test
    fun anOverlayInsideAnotherDerivedImageIsReportedAsUnsupported() {
        fun nested(type: String, data: ByteArray) = file {
            add(1, type, data, listOf(ispe(64, 32), HeifParts.box("pixi", byteArrayOf(0, 0, 0, 0, 3, 8, 8, 8)) to false))
            add(2, "iden", ByteArray(0), emptyList(), hidden = true)
            add(3, "iovl", HeifParts.overlay(64, 32, black, 0 to 0), listOf(ispe(64, 32)), hidden = true)
            add(4, lossless(scene))
            references += Triple("dimg", 1L, longArrayOf(2))
            references += Triple("dimg", 2L, longArrayOf(3))
            references += Triple("dimg", 3L, longArrayOf(4))
        }
        for (f in listOf(nested("grid", HeifParts.grid(1, 1, 64, 32)), nested("iovl", HeifParts.overlay(64, 32, black, 0 to 0)), nested("sato", byteArrayOf(2, 1, 1)))) {
            assertFalse(ImageKodec.probe(f).isDecodable)
            assertFailsWith<UnsupportedImageException> { ImageKodec.decode(f) }
        }
        assertShows(scene, nested("iden", ByteArray(0)), "an overlay under two idens")
    }

    @Test
    fun theAlphaImageOfAnOverlayMultipliesItsCanvas() {
        // An opaque canvas takes the alpha as it is.
        val quarter = file {
            add(1, "iovl", HeifParts.overlay(64, 32, black, 0 to 0), listOf(ispe(64, 32)))
            add(2, lossless(scene))
            add(3, alpha(64, 32) { _, _ -> 64 })
            references += Triple("dimg", 1L, longArrayOf(2))
            references += Triple("auxl", 3L, longArrayOf(1))
        }
        assertTrue(ImageKodec.probe(quarter).hasAlpha)
        assertShows(KiteBitmap(64, 32, IntArray(64 * 32) { i -> (scene.argb[i] and 0xFFFFFF) or (64 shl 24) }), quarter, "alpha 64")

        // Half of a canvas that is half clear, turned and cut with the overlay.
        val half = file {
            add(1, "iovl", HeifParts.overlay(80, 40, listOf(65535, 0, 0, 32768), 0 to 0), listOf(ispe(80, 40), clap(60, 40, 10), irot(1)))
            add(2, lossless(scene))
            add(3, alpha(80, 40) { x, _ -> x * 3 })
            references += Triple("dimg", 1L, longArrayOf(2))
            references += Triple("auxl", 3L, longArrayOf(1))
        }
        val whole = KiteBitmap(80, 40, IntArray(80 * 40) { i ->
            val x = i % 80
            val y = i / 80
            if (x < 64 && y < 32) (scene[x, y] and 0xFFFFFF) or (x * 3 shl 24) else ((x * 3 * 32768 + 32767) / 65535 shl 24) or 0xFF0000
        })
        assertShows(whole.cropped(20, 0, 60, 40).rotated270(), half, "a canvas with alpha")
    }

    @Test
    fun aPremultipliedOverlayIsDividedByItsAlpha() {
        val dark = KiteBitmap(64, 32, IntArray(64 * 32) { i -> 0xFF000000.toInt() or (i % 64 shl 16) or (i / 64 shl 8) or 100 })
        val premultiplied = file {
            add(1, "iovl", HeifParts.overlay(64, 32, black, 0 to 0), listOf(ispe(64, 32)))
            add(2, lossless(dark))
            add(3, alpha(64, 32) { x, _ -> if (x < 2) 0 else 128 })
            references += Triple("dimg", 1L, longArrayOf(2))
            references += Triple("auxl", 3L, longArrayOf(1))
            references += Triple("prem", 1L, longArrayOf(3))
        }
        val want = KiteBitmap(64, 32, IntArray(64 * 32) { i ->
            fun divided(v: Int) = (v * 255 + 64) / 128
            if (i % 64 < 2) 0 else (128 shl 24) or (divided(i % 64) shl 16) or (divided(i / 64) shl 8) or divided(100)
        })
        assertShows(want, premultiplied, "premultiplied")
    }

    @Test
    fun anAlphaImageOfAnotherSizeIsRefused() {
        val bad = file {
            add(1, "iovl", HeifParts.overlay(64, 32, black, 0 to 0), listOf(ispe(64, 32)))
            add(2, lossless(scene))
            add(3, alpha(32, 32) { _, _ -> 64 })
            references += Triple("dimg", 1L, longArrayOf(2))
            references += Triple("auxl", 3L, longArrayOf(1))
        }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(bad) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode16(bad) }
    }

    @Test
    fun probeReportsTheAlphaOfAnOverlaysCanvas() {
        fun overlay(fillAlpha: Int, inputAlpha: Boolean) = file {
            add(1, "iovl", HeifParts.overlay(100, 100, listOf(0, 0, 0, fillAlpha), 0 to 0), listOf(ispe(100, 100)))
            add(2, lossless(scene))
            references += Triple("dimg", 1L, longArrayOf(2))
            if (inputAlpha) {
                add(3, alpha(64, 32) { x, _ -> x * 4 })
                references += Triple("auxl", 3L, longArrayOf(2))
            }
        }
        for (fillAlpha in listOf(0, 32768, 65535)) for (inputAlpha in listOf(false, true)) {
            val f = overlay(fillAlpha, inputAlpha)
            val what = "canvas alpha $fillAlpha, input alpha $inputAlpha"
            // Over an opaque canvas the picture stays opaque, whatever its inputs are.
            assertEquals(fillAlpha < 65535, ImageKodec.probe(f).hasAlpha, what)
            assertEquals(fillAlpha < 65535, ImageKodec.decode(f).hasTransparency(), what)
            assertEquals(if (fillAlpha < 65535) 4 else 3, ImageKodec.decode16(f).channels, what)
        }
    }

    @Test
    fun aGrayGridMayHaveTilesOfAnOddSize() {
        // AV1 codes a subsampling of 1 for gray, which has no chroma for it to apply to.
        fun tile(k: Int) = KiteBitmap(17, 19, IntArray(17 * 19) { i -> 0xFF000000.toInt() or ((i * 3 + k * 40) and 0xFF) * 0x010101 })
        val grid = file {
            add(1, "grid", HeifParts.grid(2, 2, 34, 38), listOf(ispe(34, 38)))
            for (k in 0 until 4) add(2 + k, lossless(tile(k)))
            references += Triple("dimg", 1L, longArrayOf(2, 3, 4, 5))
        }
        assertShows(KiteBitmap(34, 38, IntArray(34 * 38) { i -> tile(i / 34 / 19 * 2 + i % 34 / 17)[i % 34 % 17, i / 34 % 19] }), grid, "gray grid")
        // With chroma an odd tile is still refused, as MIAF 7.3.11.4.2 asks.
        val coded = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(17, 19, IntArray(17 * 19) { 0xFF000000.toInt() or it * 0x030507 }), 90))
        val colour = file {
            add(1, "grid", HeifParts.grid(1, 2, 34, 19), listOf(ispe(34, 19)))
            for (id in 2..3) add(id, coded)
            references += Triple("dimg", 1L, longArrayOf(2, 3))
        }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(colour) }
    }

    @Test
    fun probeAndDecodeThumbnailFindTheSameThumbnailOfAToneMappedImage() {
        val small = KiteBitmap(16, 8, IntArray(128) { 0xFF000000.toInt() or it * 0x010203 })
        for (owner in listOf(1L, 2L, 3L)) {
            val f = file {
                add(1, "tmap", byteArrayOf(0, 0, 0, 0), listOf(ispe(64, 32)))
                add(2, lossless(scene), irot(1))
                add(3, lossless(corner))
                add(4, lossless(small), irot(3))
                references += Triple("dimg", 1L, longArrayOf(2, 3))
                references += Triple("thmb", 4L, longArrayOf(owner))
            }
            val info = ImageKodec.probe(f)
            val thumb = ImageKodec.decodeThumbnail(f, applyOrientation = true)
            // The gain map's thumbnail is not the picture's.
            assertEquals(owner != 3L, thumb != null, "owner $owner")
            assertEquals(if (owner != 3L) 16 to 8 else 0 to 0, info.thumbnailWidth to info.thumbnailHeight, "owner $owner")
            if (thumb != null) assertContentEquals(small.rotated90().argb, thumb.argb, "owner $owner")
        }
        // One that is itself an iden shows its input with both turns.
        val derived = file {
            add(1, lossless(scene))
            add(2, "iden", ByteArray(0), listOf(imir(1)), hidden = true)
            add(3, lossless(small), clap(8, 4, 2, 0))
            references += Triple("dimg", 2L, longArrayOf(3))
            references += Triple("thmb", 2L, longArrayOf(1))
        }
        assertEquals(8 to 4, ImageKodec.probe(derived).let { it.thumbnailWidth to it.thumbnailHeight })
        assertContentEquals(small.cropped(6, 2, 8, 4).flippedHorizontal().argb, ImageKodec.decodeThumbnail(derived, applyOrientation = true)!!.argb)
    }
}
