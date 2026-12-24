package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals

/** Chroma halved across and only one or two samples wide is repeated, as libjpeg repeats it (#315). */
class JpegNarrowTest {

    @Test
    fun narrowChromaIsRepeated() {
        for (subsampling in listOf(JpegSubsampling.S420, JpegSubsampling.S422)) for (width in 1..4) {
            val height = 16
            // Squares of 2 by 2 pixels in two colours, each with its own chroma sample.
            val source = KiteBitmap(width, height, IntArray(width * height) { i ->
                if ((i % width / 2 + i / width / 2) % 2 == 0) argb(0xFF, 0xC0, 0x20, 0x40) else argb(0xFF, 0x20, 0x60, 0xC0)
            })
            val c = ImageKodec.decodeJpegComponents(ImageKodec.encodeJpeg(source, JpegEncodeOptions(quality = 95, subsampling = subsampling)))
            val down = if (subsampling == JpegSubsampling.S420) 2 else 1
            for (y in 0 until height) for (x in 0 until width) for (k in 1..2) {
                assertEquals(c[x / 2 * 2, y / down * down, k], c[x, y, k], "$subsampling, $width wide, ($x,$y), component $k")
            }
        }
    }
}
