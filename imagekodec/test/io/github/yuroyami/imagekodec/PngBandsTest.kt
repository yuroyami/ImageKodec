package io.github.yuroyami.imagekodec

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Thumbnails and regions of a PNG come from its rows as they decode, and equal those of the whole picture (#332, #334). */
class PngBandsTest {

    private val w = 211
    private val h = 173
    private val random = Random(332)

    private fun picture(pixel: (Int) -> Int) = KiteBitmap(w, h, IntArray(w * h) { pixel(it) })

    private val colour = picture { (0xFF shl 24) or random.nextInt(1 shl 24) }
    private val clear = picture { random.nextInt() }
    private val gray = picture { gray(random.nextInt(256)) }

    private fun files(): List<Pair<String, ByteArray>> {
        val few = IntArray(200) { (0xFF shl 24) or it * 70001 and 0xFFFFFF or (0xFF shl 24) }
        return listOf(
            "RGB" to ImageKodec.encodePng(colour),
            "RGBA" to ImageKodec.encodePng(clear),
            "gray" to ImageKodec.encodePng(gray, PngEncodeOptions { colorType = PngColorType.Gray }),
            "gray with alpha" to ImageKodec.encodePng(picture { (random.nextInt(256) shl 24) or (gray.argb[it] and 0xFFFFFF) }, PngEncodeOptions { colorType = PngColorType.GrayAlpha }),
            "palette" to ImageKodec.encodePng(picture { few[random.nextInt(200)] }, PngEncodeOptions { colorType = PngColorType.Palette }),
            "2 colours" to ImageKodec.encodePng(picture { few[random.nextInt(2)] }, PngEncodeOptions { colorType = PngColorType.Palette }),
            "4 colours" to ImageKodec.encodePng(picture { few[random.nextInt(4)] }, PngEncodeOptions { colorType = PngColorType.Palette }),
            "interlaced" to ImageKodec.encodePng(colour, PngEncodeOptions { interlace = true }),
        ) + (1..4).map { n -> "16 bits, $n channels" to ImageKodec.encodePng16(KiteBitmap16(w, h, n, ShortArray(w * h * n) { random.nextInt().toShort() })) }
    }

    /** What decodeReduced gives for a format that decodes in full first. */
    private fun reduced(whole: KiteBitmap, reduction: Int) = ImageKodec.decodeReduced(ImageKodec.encodeWebpLossless(whole), reduction)

    @Test
    fun aThumbnailOfEachColourTypeEqualsTheFullDecodeScaled() {
        for ((name, png) in files()) {
            val whole = ImageKodec.decode(png)
            for ((mw, mh) in listOf(1 to 1, 50 to 40, 210 to 173, 211 to 172)) {
                assertContentEquals(whole.scaled(mw, mh).argb, ImageKodec.decodeScaled(png, mw, mh).argb, "$name in ${mw}x$mh")
                assertContentEquals(whole.downscaledTo(mw, mh).argb, ImageKodec.decodeDownscaledTo(png, mw, mh).argb, "$name at ${mw}x$mh")
            }
            assertContentEquals(whole.argb, ImageKodec.decodeScaled(png, 500, 500).argb, name)
            assertContentEquals(whole.argb, ImageKodec.decodeDownscaledTo(png, w, h).argb, name)
            for (r in listOf(1, 2, 4, 8)) assertContentEquals(reduced(whole, r).argb, ImageKodec.decodeReduced(png, r).argb, "$name reduced by $r")
        }
    }

    @Test
    fun aRegionOfEachColourTypeEqualsTheFullDecodeCropped() {
        for ((name, png) in files()) {
            val whole = ImageKodec.decode(png)
            repeat(12) {
                val x = random.nextInt(w)
                val y = random.nextInt(h)
                val rw = 1 + random.nextInt(w - x)
                val rh = 1 + random.nextInt(h - y)
                assertContentEquals(whole.cropped(x, y, rw, rh).argb, ImageKodec.decodeRegion(png, x, y, rw, rh).argb, "$name, ${rw}x$rh at $x, $y")
            }
            assertContentEquals(whole.argb, ImageKodec.decodeRegion(png, 0, 0, w, h).argb, name)
        }
    }

    @Test
    fun theOrientationTurnsThumbnailsAndRegions() {
        for (orientation in 1..8) {
            val exif = byteArrayOf(0x49, 0x49, 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0, 0)
            for (file in listOf(ImageKodec.encodePng(colour, ImageMetadata { this.exif = exif }), ImageKodec.encodeTiff(colour, TiffEncodeOptions(), ImageMetadata { this.exif = exif }))) {
                val whole = ImageKodec.decode(file, applyOrientation = true)
                assertEquals(if (orientation >= 5) h else w, whole.width, "orientation $orientation")
                assertContentEquals(whole.scaled(60, 60).argb, ImageKodec.decodeScaled(file, 60, 60, applyOrientation = true).argb, "orientation $orientation")
                assertContentEquals(whole.downscaledTo(31, 77).argb, ImageKodec.decodeDownscaledTo(file, 31, 77, applyOrientation = true).argb, "orientation $orientation")
                assertContentEquals(
                    whole.cropped(11, 47, 80, 23).argb, ImageKodec.decodeRegion(file, 11, 47, 80, 23, applyOrientation = true).argb, "orientation $orientation",
                )
            }
        }
    }

    @Test
    fun coloursConvertBandByBand() {
        val profile = ImageMetadata { icc = IccProfiles.displayP3 }
        val target = ColorTarget.Srgb()
        val deep = KiteBitmap16(w, h, 3, ShortArray(w * h * 3) { random.nextInt().toShort() })
        for ((name, file) in listOf(
            "PNG" to ImageKodec.encodePng(clear, profile), "16-bit PNG" to ImageKodec.encodePng16(deep, PngEncodeOptions(), profile),
            "TIFF" to ImageKodec.encodeTiff(colour, TiffEncodeOptions(), profile), "16-bit TIFF" to ImageKodec.encodeTiff16(deep, TiffEncodeOptions(), profile),
        )) {
            val whole = ImageKodec.decode(file, colorTarget = target)
            assertContentEquals(whole.scaled(70, 70).argb, ImageKodec.decodeScaled(file, 70, 70, colorTarget = target).argb, name)
            assertContentEquals(whole.cropped(20, 90, 100, 50).argb, ImageKodec.decodeRegion(file, 20, 90, 100, 50, colorTarget = target).argb, name)
        }
    }

    @Test
    fun aRegionOutsideThePictureIsRefused() {
        for (file in listOf(ImageKodec.encodePng(colour), ImageKodec.encodeTiff(colour), ImageKodec.encodeBmp(colour))) {
            for ((x, y, rw, rh) in listOf(listOf(-1, 0, 5, 5), listOf(0, 0, 0, 5), listOf(200, 0, 12, 5), listOf(0, 170, 5, 4), listOf(Int.MAX_VALUE, 0, 5, 5))) {
                assertFailsWith<IllegalArgumentException>("$x, $y, $rw, $rh") { ImageKodec.decodeRegion(file, x, y, rw, rh) }
            }
            assertContentEquals(colour.cropped(3, 4, 50, 60).argb, ImageKodec.decodeRegion(file, 3, 4, 50, 60).argb)
        }
    }

    @Test
    fun aSizeThatOnlyTheHeaderClaimsTakesNoMemory() {
        for ((cw, ch) in listOf(2_046_820_359 to 7, 7 to 2_046_820_359, 0x7000_0000 to 0x7000_0000, 60_000 to 60_000)) {
            val file = PNG_SIGNATURE + pngHeader(cw, ch, 8, 2) + pngChunk("IDAT", ByteArray(20)) + pngChunk("IEND", ByteArray(0))
            assertFailsWith<ImageDecodeException>("$cw x $ch") { ImageKodec.decodeReduced(file, 4) }
            assertFailsWith<ImageDecodeException>("$cw x $ch") { ImageKodec.decodeScaled(file, 5, 5) }
            assertFailsWith<ImageDecodeException>("$cw x $ch") { ImageKodec.decodeDownscaledTo(file, 5, 5) }
            assertFailsWith<ImageDecodeException>("$cw x $ch") { ImageKodec.decodeRegion(file, 0, 0, cw, ch) }
        }
    }

    @Test
    fun damageIsFoundInARegionToo() {
        val png = ImageKodec.encodePng(colour)
        val cut = png.copyOf(png.size * 3 / 4)
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(cut) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeScaled(cut, 20, 20) }
        // The chunk that holds the rows ends early too, so the file is refused before any row.
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeRegion(cut, 0, 0, 50, 50) }
    }

    @Test
    fun aPictureOfFewerRowsThanTheReductionIsReduced() {
        val flat = KiteBitmap(50, 3, IntArray(150) { argb(255, it, 255 - it, it * 7 and 255) })
        for (reduction in listOf(2, 4, 8)) assertContentEquals(flat.reducedBy(reduction).argb, ImageKodec.decodeReduced(ImageKodec.encodePng(flat), reduction).argb)
    }
}
