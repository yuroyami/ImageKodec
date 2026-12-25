package io.github.yuroyami.imagekodec

import kotlin.math.log10
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The palette entry [ImageKodec.encodeGif] gives each pixel (#288). */
class GifPaletteTest {

    private fun picture(w: Int, h: Int, f: (Int, Int) -> Int) = KiteBitmap(w, h, IntArray(w * h) { f(it % w, it / w) })

    /** 256 dark shades that share the top five bits of every channel by the hundred, and white. */
    private val dark = picture(256, 40) { x, y -> if (y < 4) -1 else argb(0xFF, 0x20 + x / 16, 0x20 + y % 16, 0x28) }

    private val gradient = picture(200, 120) { x, y -> argb(0xFF, (x + y) / 16, (x + 2 * y) / 14, 40 * (x + y) / 320) }

    private val sky = picture(200, 120) { x, y -> argb(0xFF, 90 + y / 3 + x / 40, 140 + y / 3, 200 + (x + 3 * y) / 12) }

    private fun paletteOf(gif: ByteArray): IntArray = IntArray(2 shl (gif[10].toInt() and 7)) { i ->
        fun u8(at: Int) = gif[at].toInt() and 0xFF
        argb(0xFF, u8(13 + 3 * i), u8(14 + 3 * i), u8(15 + 3 * i))
    }

    private fun distance(a: Int, b: Int): Int = intArrayOf(16, 8, 0).sumOf { s ->
        val d = ((a shr s) and 0xFF) - ((b shr s) and 0xFF)
        d * d
    }

    private fun psnr(a: KiteBitmap, b: KiteBitmap): Double {
        val error = a.argb.indices.sumOf { distance(a.argb[it], b.argb[it]).toLong() }
        return 10 * log10(255.0 * 255 * 3 * a.argb.size / error)
    }

    @Test
    fun everyPixelGetsTheNearestEntry() {
        var seed = 7
        val noise = picture(97, 61) { x, y ->
            seed = seed * 1103515245 + 12345
            argb(0xFF, (x * 2 + ((seed ushr 16) and 63)).coerceAtMost(255), (y * 4 + ((seed ushr 22) and 31)) and 0xFF, seed ushr 24)
        }
        for ((name, bitmap) in listOf("dark" to dark, "gradient" to gradient, "sky" to sky, "noise" to noise)) {
            assertTrue(bitmap.argb.toSet().size > 256, name)
            val gif = ImageKodec.encodeGif(bitmap, GifEncodeOptions { dither = false })
            val palette = paletteOf(gif)
            val back = ImageKodec.decode(gif)
            for (i in bitmap.argb.indices) {
                assertEquals(palette.minOf { distance(it, bitmap.argb[i]) }, distance(back.argb[i], bitmap.argb[i]), "$name, pixel $i")
            }
        }
    }

    @Test
    fun closeColoursStayApart() {
        val back = ImageKodec.decode(ImageKodec.encodeGif(dark, GifEncodeOptions { dither = false }))
        assertTrue(back.argb.toSet().size >= 200, "${back.argb.toSet().size} colours are left of ${dark.argb.toSet().size}")
        val same = dark.argb.indices.count { dark.argb[it] == back.argb[it] }
        assertTrue(same > dark.argb.size * 9 / 10, "$same of ${dark.argb.size} pixels are unchanged")
        for ((name, bitmap, least) in listOf(Triple("gradient", gradient, 48.0), Triple("sky", sky, 46.0))) {
            val score = psnr(bitmap, ImageKodec.decode(ImageKodec.encodeGif(bitmap, GifEncodeOptions { dither = false })))
            assertTrue(score > least, "$name: $score dB")
        }
    }

    /** The palettes of the median cut that sorted a list of the colours, which the faster one has to give (#289). */
    @Test
    fun theMedianCutOfPhotosIsUnchanged() {
        val expected = mapOf(
            "landscape" to 0x45bb7d0bL, "portrait" to 0xd7febe64L, "foliage" to 0x274e18ffL,
            "city" to 0x61df198dL, "night" to 0x86bc5658L, "bokeh" to 0x7234975aL,
        )
        assertEquals(expected.keys, PhotoScenes.all().map { it.name }.toSet())
        for (scene in PhotoScenes.all()) {
            val gif = ImageKodec.encodeGif(scene.bitmap, GifEncodeOptions { dither = false })
            assertEquals(expected[scene.name], crc32(gif, 13, 768), scene.name)
        }
    }

    private fun crc32(data: ByteArray, from: Int, length: Int): Long {
        var crc = -1
        for (i in from until from + length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) { crc = (crc ushr 1) xor (0xEDB88320.toInt() and -(crc and 1)) }
        }
        return crc.inv().toLong() and 0xFFFFFFFFL
    }

    @Test
    fun aRampWithOneClearPixelLosesOneShadeAtMost() {
        // 256 grays and the transparent index are one entry too many, so two grays share one.
        val ramp = picture(256, 4) { x, y -> if (x == 9 && y == 2) 0 else gray(x) }
        for (dither in listOf(false, true)) {
            val back = ImageKodec.decode(ImageKodec.encodeGif(ramp, GifEncodeOptions { this.dither = dither }))
            assertEquals(0, back[9, 2])
            assertTrue(back.argb.filter { it != 0 }.toSet().size >= 254, "dither $dither")
            assertTrue(ramp.argb.indices.count { back.argb[it] != ramp.argb[it] } <= 8, "dither $dither")
        }
        val fits = picture(256, 4) { x, y -> if (x == 9 && y == 2) 0 else gray(x and 0xFE) }
        assertContentEquals(fits.argb, ImageKodec.decode(ImageKodec.encodeGif(fits)).argb)
    }
}
