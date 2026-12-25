package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An ICC profile that goes over from the metadata of another file describes the samples the encoder
 * writes, or stays out (#283).
 */
class MetadataProfileTest {

    private val profiles = ColorConversionTest()
    private val gray = profiles.grayGamma22
    private val rgb = profiles.displayP3
    private val cmyk = profiles.cmykV2

    private val ramp = KiteBitmap(16, 16, IntArray(256) { (0xFF shl 24) or (it * 0x010101) })
    private val clearRamp = KiteBitmap(16, 16, IntArray(256) { (if (it == 9) 0x40 shl 24 else 0xFF shl 24) or (it * 0x010101) })
    private val colour = KiteBitmap(16, 16, IntArray(256) { (0xFF shl 24) or (it % 16 * 0x100000) or (it / 16 * 0x000F0A) })

    private fun space(icc: ByteArray) = icc.decodeToString(16, 20)

    private fun wide(b: KiteBitmap): KiteBitmap16 {
        val opaque = !b.hasTransparency()
        val gray = b !== colour
        val c = (if (gray) 1 else 3) + if (opaque) 0 else 1
        return KiteBitmap16(b.width, b.height, c, ShortArray(b.argb.size * c) {
            val p = b.argb[it / c]
            val v = if (!opaque && it % c == c - 1) p ushr 24 else (p ushr (16 - 8 * (it % c))) and 0xFF
            (v * 257).toShort()
        })
    }

    private fun moving(b: KiteBitmap) = KiteAnimation(16, 16, listOf(KiteFrame(b, 40, 4), KiteFrame(KiteBitmap(16, 16, b.argb.reversedArray()), 40, 4)), 0)

    private val writers = listOf<Pair<String, (KiteBitmap, ImageMetadata) -> ByteArray>>(
        "JPEG" to { b, m -> ImageKodec.encodeJpeg(b, 95, m) },
        "Jpegli" to { b, m -> ImageKodec.encodeJpeg(b, 95, m, JpegEncoderKind.Jpegli) },
        "JPEG with options" to { b, m -> ImageKodec.encodeJpeg(b, JpegEncodeOptions(quality = 95), m) },
        "gray JPEG" to { b, m -> ImageKodec.encodeJpeg(b, JpegEncodeOptions(quality = 95, grayscale = JpegGrayscale.Always), m) },
        "colour JPEG" to { b, m -> ImageKodec.encodeJpeg(b, JpegEncodeOptions(quality = 95, grayscale = JpegGrayscale.Never), m) },
        "lossless JPEG" to { b, m -> ImageKodec.encodeJpeg16(wide(b), JpegEncodeOptions(lossless = true, precision = 16), m) },
        "PNG" to { b, m -> ImageKodec.encodePng(b, m) },
        "WebP" to { b, m -> ImageKodec.encodeWebpLossless(b, m) },
        "lossy WebP" to { b, m -> ImageKodec.encodeWebp(b, WebpEncodeOptions(quality = 90), m) },
        "animated WebP" to { b, m -> ImageKodec.encodeWebp(moving(b), WebpEncodeOptions(lossless = true), m) },
        "GIF" to { b, m -> ImageKodec.encodeGif(b, m) },
        "BMP" to { b, m -> ImageKodec.encodeBmp(b, BmpEncodeOptions(), m) },
        "JPEG XR" to { b, m -> ImageKodec.encodeJxr(b, JxrEncodeOptions(lossless = true), m) },
        "16-bit JPEG XR" to { b, m -> ImageKodec.encodeJxr16(wide(b), JxrEncodeOptions(lossless = true), m) },
        "AVIF" to { b, m -> ImageKodec.encodeAvif(b, HeifEncodeOptions(lossless = true), m) },
        "lossy AVIF" to { b, m -> ImageKodec.encodeAvif(b, HeifEncodeOptions(quality = 90), m) },
        "16-bit AVIF" to { b, m -> ImageKodec.encodeAvif16(wide(b), HeifEncodeOptions(lossless = true), m) },
        "animated AVIF" to { b, m -> ImageKodec.encodeAvif(moving(b), HeifEncodeOptions(lossless = true), m) },
    )

    /** Writers with options that refuse a gray profile on pixels with colour, instead of dropping it. */
    private val strict = listOf<Pair<String, (KiteBitmap, ImageMetadata) -> ByteArray>>(
        "TIFF" to { b, m -> ImageKodec.encodeTiff(b, TiffEncodeOptions(), m) },
        "16-bit TIFF" to { b, m -> ImageKodec.encodeTiff16(wide(b), TiffEncodeOptions(), m) },
        "JP2" to { b, m -> ImageKodec.encodeJp2(b, Jp2EncodeOptions(lossless = true), m) },
        "JPEG XL" to { b, m -> ImageKodec.encodeJxl(b, JxlEncodeOptions(lossless = true), m) },
        "PNG with options" to { b, m -> ImageKodec.encodePng(b, PngEncodeOptions(), m) },
        "16-bit PNG" to { b, m -> ImageKodec.encodePng16(wide(b), PngEncodeOptions(), m) },
        "APNG" to { b, m -> ImageKodec.encodePng(moving(b), PngEncodeOptions(), m) },
    )

    /** One channel or three: what a colour engine gets of the samples the file stores. */
    private fun channels(data: ByteArray): Int {
        val stored = ImageKodec.probe(data).colorChannels
        if (stored != 0) return stored
        // The probe leaves an AVIF open. Its AV1 configurations say it: alpha is always monochrome, so any other is colour.
        val text = CharArray(data.size) { (data[it].toInt() and 0xFF).toChar() }.concatToString()
        val configurations = Regex("av1C").findAll(text).map { data[it.range.last + 3].toInt() }.toList()
        assertTrue(configurations.isNotEmpty(), "no AV1 configuration")
        return if (configurations.all { it and 0x10 != 0 }) 1 else 3
    }

    @Test
    fun everyWriterGivesTheFileAProfileOfItsSamples() {
        for ((picture, b) in listOf("ramp" to ramp, "ramp with alpha" to clearRamp, "colour" to colour)) {
            for (icc in listOf(gray, rgb, cmyk)) {
                for ((name, write) in writers + if (b === colour && icc === gray) emptyList() else strict) {
                    val label = "$name of the $picture with a ${space(icc)} profile"
                    val data = write(b, ImageMetadata(xmp = "<x:xmpmeta/>", icc = icc))
                    val written = ImageKodec.readMetadata(data).icc
                    if (written != null) {
                        assertContentEquals(icc, written, label)
                        assertEquals(if (channels(data) == 1) "GRAY" else "RGB ", space(written), label)
                    }
                    if (icc === cmyk) assertNull(written, label)
                    // A gray picture is written in colour for an RGB profile (#263, #305), unless the options ask for one component.
                    if (icc === rgb && name != "gray JPEG") assertNotNull(written, label)
                }
            }
        }
    }

    /** A gray picture keeps its gray profile where the format has gray samples, so its colours stay. */
    @Test
    fun aGrayPictureWithAGrayProfileIsWrittenGray() {
        val metadata = ImageMetadata(icc = gray)
        val want = ImageKodec.convertToSrgb(ramp, ColorProfile(icc = gray)).argb
        for ((name, write) in writers.filter { it.first in setOf("JPEG", "Jpegli", "JPEG with options", "lossless JPEG", "PNG", "AVIF", "JPEG XR") } + strict) {
            val data = write(ramp, metadata)
            assertContentEquals(gray, ImageKodec.readMetadata(data).icc, name)
            assertEquals(1, channels(data), name)
            val got = ImageKodec.decode(data, colorTarget = ColorTarget.Srgb()).argb
            // The DCT files round, and the curve is steep at the dark end.
            val bound = if (name == "JPEG" || name == "Jpegli" || name == "JPEG with options") 6 else 1
            for (i in want.indices) assertTrue(kotlin.math.abs((want[i] and 0xFF) - (got[i] and 0xFF)) <= bound, "$name, pixel $i: ${got[i] and 0xFF} for ${want[i] and 0xFF}")
        }
        val png = ImageKodec.encodePng(clearRamp, metadata)
        assertContentEquals(gray, ImageKodec.readMetadata(png).icc)
        assertContentEquals(clearRamp.argb, ImageKodec.decode(png).argb)
    }

    /** A gray picture keeps the colours an RGB profile gives it: 64 of a gamma of 1.0 is 137 in sRGB. */
    @Test
    fun aGrayPictureWithAnRgbProfileKeepsItsColours() {
        val linear = ProfileFixtures.rgb(1.0)
        val lossy = setOf("JPEG", "Jpegli", "JPEG with options", "colour JPEG", "lossy WebP", "lossy AVIF", "JP2")
        for ((name, write) in writers.filter { it.first != "gray JPEG" } + strict) {
            val data = write(ramp, ImageMetadata(icc = linear))
            assertContentEquals(linear, ImageKodec.readMetadata(data).icc, name)
            val got = ImageKodec.decode(data, colorTarget = ColorTarget.Srgb()).argb[64] and 0xFF
            assertTrue(got in if (name in lossy) 131..143 else 136..138, "$name: $got")
        }
    }

    /** `decode16` gives a gray AVIF or JPEG as equal red, green and blue, which go into a gray PNG beside the gray profile. */
    @Test
    fun equalChannelsWithAGrayProfileMakeAGrayPng() {
        fun check(name: String, file: ByteArray) {
            val metadata = ImageKodec.readMetadata(file)
            assertContentEquals(gray, metadata.icc, name)
            for (from in listOf(ImageKodec.decode16(file), ImageKodec.decode16(file).inColour())) {
                val label = "$name of ${from.channels} channels"
                val png = ImageKodec.encodePng16(from, PngEncodeOptions(), metadata)
                assertContentEquals(gray, ImageKodec.readMetadata(png).icc, label)
                val back = ImageKodec.decode16(png)
                assertEquals(if (from.hasAlpha) 2 else 1, back.channels, label)
                assertContentEquals(from.inColour().samples, back.inColour().samples, label)
            }
        }
        val m = ImageMetadata(icc = gray)
        for ((picture, b) in listOf("ramp" to ramp, "ramp with alpha" to clearRamp)) {
            check("AVIF $picture", ImageKodec.encodeAvif(b, HeifEncodeOptions(lossless = true), m))
            check("16-bit AVIF $picture", ImageKodec.encodeAvif16(wide(b), HeifEncodeOptions(lossless = true), m))
            check("PNG $picture", ImageKodec.encodePng(b, PngEncodeOptions(), m))
        }
        check("JPEG", ImageKodec.encodeJpeg(ramp, 95, m))
        assertFailsWith<IllegalArgumentException> { ImageKodec.encodePng16(wide(colour), PngEncodeOptions(), m) }
    }

    /** The same samples with gray repeated as red, green and blue. */
    private fun KiteBitmap16.inColour(): KiteBitmap16 {
        if (channels > 2) return this
        val from = channels
        val to = from + 2
        return KiteBitmap16(width, height, to, ShortArray(width * height * to) { samples[it / to * from + if (from == 2 && it % to == 3) 1 else 0] })
    }

    /** CMYK ink keeps its CMYK profile, and loses one of another space. */
    @Test
    fun inkKeepsItsProfile() {
        val ink = ByteArray(16 * 16 * 4) { (it * 5).toByte() }
        for ((name, write) in listOf<Pair<String, (ImageMetadata) -> ByteArray>>(
            "TIFF" to { ImageKodec.encodeTiffCmyk(16, 16, ink, metadata = it) },
            "JPEG XR" to { ImageKodec.encodeJxrCmyk(16, 16, ink, metadata = it) },
        )) {
            assertContentEquals(cmyk, ImageKodec.readMetadata(write(ImageMetadata(icc = cmyk))).icc, name)
            assertNull(ImageKodec.readMetadata(write(ImageMetadata(icc = rgb))).icc, name)
        }
    }
}
