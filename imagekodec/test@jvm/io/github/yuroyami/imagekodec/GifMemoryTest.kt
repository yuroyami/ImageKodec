package io.github.yuroyami.imagekodec

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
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
}
