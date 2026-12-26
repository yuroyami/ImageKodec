package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/** What the calls that read a PNG or a TIFF in bands allocate for a large picture (#331, #332, #333, #334). */
class BandMemoryTest {

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun assertAllocates(megabytes: Int, what: String, block: () -> Unit) {
        block()
        val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
        block()
        val used = (threads.getThreadAllocatedBytes(Thread.currentThread().id) - before) / 1_000_000.0
        println("$what allocates $used MB")
        assertTrue(used < megabytes, "$what allocates $used MB, more than $megabytes")
    }

    private fun photo(w: Int, h: Int): KiteBitmap {
        val random = Random(1)
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            fun c(f: Double) = (128 + 100 * sin(i % w * f) * cos(i / w * f * 0.7) + random.nextInt(5)).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (c(0.004) shl 16) or (c(0.006) shl 8) or c(0.009)
        })
    }

    @Test
    fun aPngOfTwelveMegapixels() {
        val png = ImageKodec.encodePng(photo(4000, 3000), PngEncodeOptions { effort = 1 })
        assertAllocates(70, "decode of a PNG") { ImageKodec.decode(png) }
        assertAllocates(15, "decodeScaled of a PNG") { ImageKodec.decodeScaled(png, 200, 200) }
        assertAllocates(15, "decodeReduced of a PNG") { ImageKodec.decodeReduced(png, 8) }
        assertAllocates(15, "decodeRegion of a PNG") { ImageKodec.decodeRegion(png, 1500, 1000, 1000, 1000) }
    }

    @Test
    fun aTiffOfOneStrip() {
        val photo = photo(3200, 2400)
        for (method in listOf(TiffCompression.Deflate, TiffCompression.Lzw, TiffCompression.PackBits, TiffCompression.Zstd, TiffCompression.None)) {
            val tiff = ImageKodec.encodeTiff(photo, TiffEncodeOptions { compression = method; rowsPerStrip = 2400; effort = 1 })
            assertAllocates(20, "decodeScaled of a $method strip") { ImageKodec.decodeScaled(tiff, 200, 200) }
            assertAllocates(20, "decodeRegion of a $method strip") { ImageKodec.decodeRegion(tiff, 1000, 1000, 1000, 1000) }
        }
    }

    @Test
    fun aPngEncodeKeepsNoArrayOfItsRows() {
        val photo = photo(4000, 3000)
        val size = ImageKodec.encodePng(photo).size
        // The file in the compressor's output, which doubles as it grows, and twice more as a chunk and as the result.
        assertAllocates(size / 1_000_000 * 7 + 10, "encodePng of a file of $size bytes") { ImageKodec.encodePng(photo) }
    }
}
