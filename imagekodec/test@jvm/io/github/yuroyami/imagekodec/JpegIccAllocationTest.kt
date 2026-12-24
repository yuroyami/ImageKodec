package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** A profile split over as many segments as a JPEG allows costs a probe a few copies of it, not one per segment (#298). */
class JpegIccAllocationTest {

    @Test
    fun aProbeAllocatesAFewTimesTheFile() {
        val jpeg = ImageKodec.encodeJpeg(KiteBitmap(16, 16, IntArray(256) { 0xFF336699.toInt() }), 90)
        val profile = ByteArray(255 * 65_519) { (it * 31 ushr 7).toByte() }
        val file = ByteArray(jpeg.size + 255 * 65_537)
        jpeg.copyInto(file, 0, 0, 2)
        var at = 2
        for (k in 0 until 255) {
            (byteArrayOf(-1, 0xE2.toByte(), -1, -1) + "ICC_PROFILE\u0000".encodeToByteArray() + byteArrayOf((k + 1).toByte(), -1)).copyInto(file, at)
            profile.copyInto(file, at + 18, k * 65_519, (k + 1) * 65_519)
            at += 65_537
        }
        jpeg.copyInto(file, at, 2)

        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        fun allocated(block: () -> Unit): Long {
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
            block()
            return threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
        }
        assertContentEquals(profile, ImageKodec.probe(file).colorProfile?.icc)
        assertContentEquals(profile, ImageKodec.readMetadata(file).icc)
        val probe = allocated { ImageKodec.probe(file) }
        val read = allocated { ImageKodec.readMetadata(file) }
        assertTrue(probe < 3L * file.size, "probe allocated $probe bytes for a file of ${file.size}")
        assertTrue(read < 3L * file.size, "readMetadata allocated $read bytes for a file of ${file.size}")
    }
}
