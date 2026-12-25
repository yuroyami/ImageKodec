package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.AvifProperty
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An ICC profile describes as many channels as its colour space has, so a file with one holds that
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

    /** The channels of a JPEG, JPEG XR or HEIF file's samples: a HEIF one says them of its primary item in `pixi`. */
    private fun channels(file: ByteArray): Int = when (ImageKodec.detect(file)) {
        ImageFormat.AVIF -> AvifContainer.parse(file).let { c -> c.items.getValue(c.primary!!).property<AvifProperty.PixelInfo>()!!.depths.size }
        else -> ImageKodec.probe(file).colorChannels
    }

    private val exactHeif = HeifEncodeOptions(lossless = true, thumbnailSize = 4)

    /** The writers of JPEG, JPEG XR and AVIF files that choose the channels themselves (#263). */
    private fun choosing(b: KiteBitmap, m: ImageMetadata) = listOf(
        "JPEG" to ImageKodec.encodeJpeg(b, JpegEncodeOptions(quality = 100), m),
        "Jpegli" to ImageKodec.encodeJpeg(b, JpegEncodeOptions(quality = 100, encoder = JpegEncoderKind.Jpegli), m),
        "lossless JPEG" to ImageKodec.encodeJpeg(b, JpegEncodeOptions(lossless = true), m),
        "JPEG XR" to ImageKodec.encodeJxr(b, JxrEncodeOptions(lossless = true), m),
        "AVIF" to ImageKodec.encodeAvif(b, exactHeif, m),
        "AVIF grid" to ImageKodec.encodeAvif(b.scaled80(), HeifEncodeOptions(lossless = true, tileSize = 64), m),
        "AVIF sequence" to ImageKodec.encodeAvif(KiteAnimation(8, 8, listOf(KiteFrame(b, 10, 1), KiteFrame(b, 10, 1)), 0), HeifEncodeOptions(lossless = true), m),
    )

    /** The bitmap repeated to 80 by 80, more than one tile. */
    private fun KiteBitmap.scaled80() = KiteBitmap(80, 80, IntArray(6400) { argb[it / 80 % 8 * 8 + it % 8] })

    @Test
    fun everyWriterThatChoosesItsChannelsFollowsTheProfile() {
        for ((name, file) in choosing(ramp, ImageMetadata(icc = rgb))) {
            assertEquals(3, channels(file), name)
            assertContentEquals(rgb, ImageKodec.readMetadata(file).icc, name)
            val stored = ImageKodec.decode(file)
            val want = ImageKodec.convertToSrgb(stored, ColorProfile(icc = rgb))
            assertTrue(want.argb[30] and 255 != stored.argb[30] and 255, "$name: the profile changes the samples")
            for ((i, p) in srgb(file).withIndex()) assertTrue(abs((p and 255) - (want.argb[i] and 255)) <= 1, "$name, pixel $i")
        }
        for ((name, file) in choosing(ramp, ImageMetadata(icc = gray))) {
            assertEquals(1, channels(file), name)
            assertContentEquals(gray, ImageKodec.readMetadata(file).icc, name)
        }
        for ((name, file) in choosing(ramp, ImageMetadata())) assertEquals(1, channels(file), name)
    }

    @Test
    fun wideSamplesOfTheOtherWritersFollowTheProfile() {
        val one = KiteBitmap16(5, 4, 1, ShortArray(20) { (it * 3271).toShort() })
        val three = KiteBitmap16(5, 4, 3, ShortArray(60) { (it / 3 * 3271).toShort() })
        fun files(b: KiteBitmap16, icc: ByteArray) = ImageMetadata(icc = icc).let { m ->
            listOf(
                "JPEG" to ImageKodec.encodeJpeg16(b, JpegEncodeOptions(lossless = true, precision = 16), m),
                "JPEG XR" to ImageKodec.encodeJxr16(b, JxrEncodeOptions(lossless = true), m),
                "AVIF" to ImageKodec.encodeAvif16(b, HeifEncodeOptions(lossless = true), m),
            )
        }
        for (b in listOf(one, three)) {
            for ((icc, count) in listOf(rgb to 3, gray to 1)) {
                for ((name, file) in files(b, icc)) {
                    assertEquals(count, channels(file), name)
                    assertContentEquals(icc, ImageKodec.readMetadata(file).icc, name)
                    val back = ImageKodec.decode16(file)
                    if (name != "AVIF") for (i in 0 until 20) assertEquals(one.samples[i], back.samples[i * back.channels], "$name, pixel $i")
                }
            }
        }
    }
}
