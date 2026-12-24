package io.github.yuroyami.imagekodec

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the GIF reader and writer allocate, which the JVM counts for each thread. */
class GifMemoryTest {

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    @Test
    fun encodingAPictureOfManyColoursAllocatesALittleForEachPixel() {
        // Nearly every pixel has a colour of its own, so the count of colours is at its largest (#289).
        val random = Random(289)
        val bitmap = KiteBitmap(1000, 700, IntArray(700_000) { i ->
            argb(0xFF, (i % 1000 / 5 + random.nextInt(56)), (i / 1000 / 4 + random.nextInt(80)), random.nextInt(256))
        })
        assertTrue(bitmap.argb.toSet().size > 500_000)
        repeat(2) { ImageKodec.encodeGif(bitmap) }
        val bytes = allocated { ImageKodec.encodeGif(bitmap) }
        println("GIF of 700,000 pixels: $bytes bytes allocated")
        assertTrue(bytes < 50L * bitmap.argb.size, "$bytes bytes")
    }

    @Test
    fun aProfileIsProbedForNoMoreThanItsMetadataCosts() {
        val gif = GifFiles.gif(4, 4, listOf(GifFiles.Frame(0, 0, 4, 4, IntArray(16))))
        val at = 13 + 3 * 4
        val size = 4 shl 20
        val blocks = ByteArray(size / 255 * 256 + size % 255 + 2) { if (it % 256 == 0) -1 else it.toByte() }
        blocks[size / 255 * 256] = (size % 255).toByte()
        blocks[blocks.size - 1] = 0
        val extension = byteArrayOf(0x21, 0xFF.toByte(), 11) + "ICCRGBG1012".encodeToByteArray() + blocks
        val one = gif.copyOf(at) + extension + gif.copyOfRange(at, gif.size)
        val two = gif.copyOf(at) + extension + extension + gif.copyOfRange(at, gif.size)
        for ((name, file) in listOf("one profile" to one, "two profiles" to two)) {
            assertEquals(size, ImageKodec.probe(file).colorProfile?.icc?.size, name)
            ImageKodec.readMetadata(file)
            val probe = allocated { ImageKodec.probe(file) }
            val metadata = allocated { ImageKodec.readMetadata(file) }
            println("$name of $size bytes: probe $probe bytes allocated, readMetadata $metadata")
            assertTrue(probe <= metadata, "$name: probe $probe bytes, readMetadata $metadata")
            assertTrue(probe < size * 3L / 2, "$name: probe $probe bytes")
        }
    }
}
