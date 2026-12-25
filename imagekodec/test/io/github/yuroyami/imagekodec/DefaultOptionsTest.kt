package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An encoder writes the same file without options and with options left at their defaults (#234). */
class DefaultOptionsTest {

    /** Colour, with more than 256 colours, so that the smallest type of a PNG is RGB, which the short form writes. */
    private val picture = KiteBitmap(48, 40, IntArray(48 * 40) { 0xFF000000.toInt() or ((it * 5) and 0xFF shl 16) or ((it / 48 * 6) shl 8) or (it % 97) })
    private val deep = KiteBitmap16(
        48, 40, 3, ShortArray(48 * 40 * 3) { ((picture.argb[it / 3] ushr (16 - it % 3 * 8) and 0xFF) * 257 + it % 7).toShort() },
    )

    private fun same(format: String, short: ByteArray, withOptions: ByteArray) =
        assertContentEquals(short, withOptions, "$format changes when it is given default options")

    @Test
    fun defaultOptionsChangeNothing() {
        same("PNG", ImageKodec.encodePng(picture), ImageKodec.encodePng(picture, PngEncodeOptions()))
        same("TIFF", ImageKodec.encodeTiff(picture), ImageKodec.encodeTiff(picture, TiffEncodeOptions()))
        same("16-bit TIFF", ImageKodec.encodeTiff16(deep), ImageKodec.encodeTiff16(deep, TiffEncodeOptions()))
        same("BMP", ImageKodec.encodeBmp(picture), ImageKodec.encodeBmp(picture, BmpEncodeOptions()))
        same("JPEG", ImageKodec.encodeJpeg(picture), ImageKodec.encodeJpeg(picture, JpegEncodeOptions()))
        same("JPEG 2000", ImageKodec.encodeJp2(picture), ImageKodec.encodeJp2(picture, Jp2EncodeOptions()))
        same("JPEG XL", ImageKodec.encodeJxl(picture), ImageKodec.encodeJxl(picture, JxlEncodeOptions()))
        same("JPEG XR", ImageKodec.encodeJxr(picture), ImageKodec.encodeJxr(picture, JxrEncodeOptions()))
        same("AVIF", ImageKodec.encodeAvif(picture), ImageKodec.encodeAvif(picture, HeifEncodeOptions()))
        same("CCITT", ImageKodec.encodeCcitt(picture), ImageKodec.encodeCcitt(picture, CcittEncodeOptions()))
        same("JBIG2", ImageKodec.encodeJbig2(picture), ImageKodec.encodeJbig2(picture, Jbig2EncodeOptions()))
    }

    /** WebP has no form without a name or a quality, since the old one was lossless and its default options are not. */
    @Test
    @Suppress("DEPRECATION")
    fun aWebpSaysWhetherItIsLossless() {
        val lossless = ImageKodec.encodeWebpLossless(picture)
        same("lossless WebP", lossless, ImageKodec.encodeWebp(picture, WebpEncodeOptions { this.lossless = true }))
        same("lossy WebP", ImageKodec.encodeWebp(picture, 75), ImageKodec.encodeWebp(picture, WebpEncodeOptions()))
        assertTrue(ImageKodec.decode(lossless).argb.contentEquals(picture.argb))
        assertFalse(ImageKodec.decode(ImageKodec.encodeWebp(picture, 75)).argb.contentEquals(picture.argb))

        val metadata = ImageMetadata { xmp = "<x:xmpmeta xmlns:x='adobe:ns:meta/'/>" }
        same("the old name", ImageKodec.encodeWebp(picture), lossless)
        same("the old name with metadata", ImageKodec.encodeWebp(picture, metadata), ImageKodec.encodeWebpLossless(picture, metadata))
    }
}
