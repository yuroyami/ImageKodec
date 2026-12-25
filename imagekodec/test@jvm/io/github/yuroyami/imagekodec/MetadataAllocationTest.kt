package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/** Reading the metadata of a file that has none copies none of its pixels (#225). */
class MetadataAllocationTest {

    @Test
    fun readMetadataDoesNotCopyTheImageData() {
        var state = 1
        val noise = KiteBitmap(300, 200, IntArray(60_000) { state = state * 1103515245 + 12345; (0xFF shl 24) or (state ushr 8) })
        val animation = KiteAnimation(300, 200, listOf(KiteFrame(noise, 50, 5), KiteFrame(KiteBitmap(300, 200, noise.argb.reversedArray()), 50, 5)), 0)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for ((name, data) in listOf(
            "PNG" to ImageKodec.encodePng(noise),
            "APNG" to ImageKodec.encodePng(animation),
            "WebP" to ImageKodec.encodeWebpLossless(noise),
            "animated WebP" to ImageKodec.encodeWebp(animation, WebpEncodeOptions(lossless = true)),
        )) {
            assertTrue(data.size > 100_000, "$name of ${data.size} bytes")
            var least = Long.MAX_VALUE
            repeat(9) {
                val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
                val metadata = ImageKodec.readMetadata(data)
                least = minOf(least, threads.getThreadAllocatedBytes(Thread.currentThread().id) - before)
                assertTrue(metadata.isEmpty)
            }
            assertTrue(least < 10_000, "readMetadata of a $name of ${data.size} bytes allocated $least")
        }
    }
}
