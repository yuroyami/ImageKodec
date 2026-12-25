package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A probe reads the orientation of a PNG or a WebP in place, and does not copy the EXIF block it is in. */
class ExifAllocationTest {

    @Test
    fun aLargeExifBlockCostsAProbeNothing() {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val exif = MetadataFixtures.exif(6).copyOf(16 shl 20)
        val bitmap = KiteBitmap(4, 4, IntArray(16) { 0xFF336699.toInt() })
        for ((name, file) in listOf(
            "PNG" to ImageKodec.encodePng(bitmap, ImageMetadata(exif = exif)),
            "WebP" to ImageKodec.encodeWebpLossless(bitmap, ImageMetadata(exif = exif)),
        )) {
            assertEquals(Orientation.Rotate90, ImageKodec.probe(file).orientation, name)
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
            ImageKodec.probe(file)
            val bytes = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
            assertTrue(bytes < 1 shl 20, "$name: a probe allocated $bytes bytes for an EXIF block of ${exif.size}")
        }
    }
}
