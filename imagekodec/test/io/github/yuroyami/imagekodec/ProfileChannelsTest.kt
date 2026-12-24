package io.github.yuroyami.imagekodec

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An ICC profile describes as many channels as its colour space has, so a TIFF or a JP2 file holds that
 * many: three for the RGB profile of a black and white photo, one for a gray profile (#263).
 */
class ProfileChannelsTest {

    private val ramp = KiteBitmap(8, 8, IntArray(64) { 0xFF000000.toInt() or (it * 0x040404) })
    private val clear = KiteBitmap(8, 8, ramp.argb.copyOf().also { it[9] = 0x40242424 })
    private val colour = KiteBitmap(8, 8, IntArray(64) { 0xFF000000.toInt() or (it * 0x040201) })
    private val rgb = ProfileFixtures.rgb(1.8)
    private val gray = ProfileFixtures.gray(1.8)

    private fun srgb(file: ByteArray): IntArray = ImageKodec.decode(file, colorTarget = ColorTarget.Srgb()).argb

    private val lossless = Jp2EncodeOptions(lossless = true)

    @Test
    fun aGrayPictureKeepsTheColoursOfAnRgbProfile() {
        for (bitmap in listOf(ramp, clear)) {
            val metadata = ImageMetadata(icc = rgb)
            val want = srgb(ImageKodec.encodePng(bitmap, metadata))
            assertTrue(want[30] and 255 != bitmap.argb[30] and 255, "the profile changes the samples")
            for ((name, file) in listOf(
                "TIFF" to ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata),
                "TIFF in tiles" to ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(TiffCompression.Lzw, tileWidth = 16, tileLength = 16), metadata),
                "JP2" to ImageKodec.encodeJp2(bitmap, lossless, metadata),
                "JPH" to ImageKodec.encodeJp2(bitmap, Jp2EncodeOptions(lossless = true, highThroughput = true), metadata),
            )) {
                assertEquals(3, ImageKodec.probe(file).colorChannels, name)
                assertContentEquals(rgb, ImageKodec.readMetadata(file).icc, name)
                assertContentEquals(bitmap.argb, ImageKodec.decode(file).argb, name)
                assertContentEquals(want, srgb(file), name)
            }
        }
        val metadata = ImageMetadata(icc = rgb)
        val want = srgb(ImageKodec.encodePng(ramp, metadata))
        val jpeg = ImageKodec.encodeTiff(ramp, TiffEncodeOptions(TiffCompression.Jpeg, quality = 100), metadata)
        assertEquals(3, ImageKodec.probe(jpeg).colorChannels)
        for ((i, p) in srgb(jpeg).withIndex()) assertTrue(abs((p and 255) - (want[i] and 255)) <= 4, "JPEG TIFF, pixel $i")
    }

    @Test
    fun aGrayProfileKeepsOneChannelAndRefusesColour() {
        val metadata = ImageMetadata(icc = gray)
        for (bitmap in listOf(ramp, clear)) {
            for (file in listOf(ImageKodec.encodeTiff(bitmap, TiffEncodeOptions(), metadata), ImageKodec.encodeJp2(bitmap, lossless, metadata))) {
                assertEquals(1, ImageKodec.probe(file).colorChannels)
                assertContentEquals(gray, ImageKodec.readMetadata(file).icc)
                assertContentEquals(bitmap.argb, ImageKodec.decode(file).argb)
            }
        }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJp2(colour, lossless, metadata) }
        for (photometric in listOf(TiffPhotometric.Auto, TiffPhotometric.Rgb, TiffPhotometric.Palette)) {
            assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff(colour, TiffEncodeOptions(photometric = photometric), metadata) }
        }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff(colour, TiffEncodeOptions(TiffCompression.Jpeg), metadata) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff(listOf(ramp, colour), TiffEncodeOptions(), metadata) }
        // Asked for gray samples, the encoder makes them of any picture.
        val made = ImageKodec.encodeTiff(colour, TiffEncodeOptions(photometric = TiffPhotometric.Gray), metadata)
        assertContentEquals(gray, ImageKodec.readMetadata(made).icc)
    }

    @Test
    fun aFixedPhotometricThatDisagreesWithTheProfileIsRefused() {
        val metadata = ImageMetadata(icc = rgb)
        for (compression in listOf(TiffCompression.Deflate, TiffCompression.Jpeg)) {
            assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff(ramp, TiffEncodeOptions(compression, TiffPhotometric.Gray), metadata) }
        }
        for (photometric in listOf(TiffPhotometric.Rgb, TiffPhotometric.Palette)) {
            val file = ImageKodec.encodeTiff(ramp, TiffEncodeOptions(photometric = photometric), metadata)
            assertContentEquals(rgb, ImageKodec.readMetadata(file).icc)
            assertContentEquals(ramp.argb, ImageKodec.decode(file).argb)
        }
        // A page of black and white alone goes without an RGB profile, whose ends are black and white as well.
        val fax = ImageKodec.encodeTiff(ramp, TiffEncodeOptions(TiffCompression.CcittG4), metadata)
        assertNull(ImageKodec.readMetadata(fax).icc)
        assertContentEquals(gray, ImageKodec.readMetadata(ImageKodec.encodeTiff(ramp, TiffEncodeOptions(TiffCompression.CcittG4), ImageMetadata(icc = gray))).icc)
    }

    @Test
    fun everyPageFollowsTheProfile() {
        val file = ImageKodec.encodeTiff(listOf(ramp, colour, clear), TiffEncodeOptions(), ImageMetadata(icc = rgb))
        for ((i, page) in listOf(ramp, colour, clear).withIndex()) {
            assertEquals(3, ImageKodec.probePage(file, i).colorChannels, "page $i")
            assertContentEquals(page.argb, ImageKodec.decodePage(file, i).argb, "page $i")
        }
        // Without a profile a gray page is gray, as before.
        val plain = ImageKodec.encodeTiff(listOf(ramp, colour), TiffEncodeOptions())
        assertEquals(listOf(1, 3), (0..1).map { ImageKodec.probePage(plain, it).colorChannels })
        assertEquals(1, ImageKodec.probe(ImageKodec.encodeJp2(ramp, lossless)).colorChannels)
    }

    @Test
    fun wideSamplesFollowTheProfile() {
        val one = KiteBitmap16(5, 4, 1, ShortArray(20) { (it * 3271).toShort() })
        val two = KiteBitmap16(5, 4, 2, ShortArray(40) { (it * 1571).toShort() })
        fun expanded(b: KiteBitmap16): KiteBitmap16 {
            val n = b.channels + 2
            return KiteBitmap16(b.width, b.height, n, ShortArray(20 * n) { i ->
                b.samples[i / n * b.channels + if (n == 4 && i % n == 3) 1 else 0]
            })
        }
        fun files(b: KiteBitmap16, m: ImageMetadata) = listOf(
            "TIFF" to ImageKodec.encodeTiff16(b, TiffEncodeOptions(), m),
            "TIFF pages" to ImageKodec.encodeTiff16(listOf(b, b), TiffEncodeOptions(), m),
            "JP2" to ImageKodec.encodeJp2Wide(b, lossless, m),
        )
        for (b in listOf(one, two)) {
            val wide = expanded(b)
            for ((name, file) in files(b, ImageMetadata(icc = rgb))) {
                val back = ImageKodec.decode16(file)
                assertEquals(wide.channels, back.channels, name)
                assertContentEquals(wide.samples, back.samples, name)
                assertContentEquals(rgb, ImageKodec.readMetadata(file).icc, name)
            }
            // Equal red, green and blue are gray to a gray profile.
            for ((name, file) in files(wide, ImageMetadata(icc = gray))) {
                val back = ImageKodec.decode16(file)
                assertEquals(b.channels, back.channels, name)
                assertContentEquals(b.samples, back.samples, name)
            }
        }
        val colours = KiteBitmap16(5, 4, 3, ShortArray(60) { (it * 1571).toShort() })
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff16(colours, TiffEncodeOptions(), ImageMetadata(icc = gray)) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeJp2Wide(colours, lossless, ImageMetadata(icc = gray)) }
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodeTiff16(one, TiffEncodeOptions(photometric = TiffPhotometric.Gray), ImageMetadata(icc = rgb)) }
    }

    @Test
    fun aJp2FileWithoutAPlaceForTheProfileStaysGray() {
        // A bare codestream holds no profile, and a CMYK one does not describe the bitmap.
        val plain = Jp2EncodeOptions(lossless = true, codestreamOnly = true)
        for (icc in listOf(rgb, gray)) assertContentEquals(ImageKodec.encodeJp2(ramp, plain), ImageKodec.encodeJp2(ramp, plain, ImageMetadata(icc = icc)))
        assertContentEquals(ImageKodec.encodeJp2(colour, plain), ImageKodec.encodeJp2(colour, plain, ImageMetadata(icc = gray)))
        for (bitmap in listOf(ramp, colour)) {
            assertContentEquals(ImageKodec.encodeJp2(bitmap, lossless), ImageKodec.encodeJp2(bitmap, lossless, ImageMetadata(icc = ProfileFixtures.cmyk())))
        }
    }
}
