package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a PNG decode allocates in a process that has decoded other colour types before (#280). */
class PngAllocationTest {

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocated(block: () -> Unit): Long {
        val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
        block()
        return threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
    }

    @Test
    fun aDecodeAllocatesItsBuffersAndNoObjectsPerPixel() {
        val w = 400
        val h = 300
        val colour = KiteBitmap(w, h, IntArray(w * h) { (0xFF shl 24) or (it * 0x9E3779 and 0xFFFFFF) })
        val alpha = KiteBitmap(w, h, IntArray(w * h) { ((it and 0xFF) shl 24) or (it * 31 and 0xFFFFFF) })
        val gray = KiteBitmap(w, h, IntArray(w * h) { (0xFF shl 24) or ((it * 7 and 0xFF) * 0x010101) })
        val few = KiteBitmap(w, h, IntArray(w * h) { (0xFF shl 24) or ((it * it / 977 and 0x7F) * 0x01FE03 and 0xFFFFFF) })
        fun file(b: KiteBitmap, type: PngColorType, interlace: Boolean) =
            ImageKodec.encodePng(b, PngEncodeOptions(colorType = type, interlace = interlace, effort = 1))
        for (interlace in listOf(false, true)) {
            // The order matters: each type is new to a decoder that is already compiled for the ones before it.
            val files = listOf(
                Triple("RGB", file(colour, PngColorType.Rgb, interlace), 3),
                Triple("gray", file(gray, PngColorType.Gray, interlace), 1),
                Triple("palette", file(few, PngColorType.Palette, interlace), 1),
                Triple("RGBA", file(alpha, PngColorType.Rgba, interlace), 4),
            )
            for ((name, data, channels) in files) {
                repeat(40) { ImageKodec.decode(data) }
                repeat(20) { ImageKodec.decode16(data) }
                val inflated = h * (1L + w * channels) + if (interlace) h else 0
                // The inflater's output grows by doubling, so its buffers take up to three times the rows.
                val buffers = 3 * inflated + 2L * data.size + SLACK
                val bytes = allocated { ImageKodec.decode(data) }
                assertTrue(bytes <= buffers + 4L * w * h, "decode of $name, interlace $interlace: $bytes bytes, and its buffers take ${buffers + 4L * w * h}")
                // Two bytes a sample; a palette gives RGB.
                val samples = 2L * w * h * if (name == "palette") 3 else channels
                val deep = allocated { ImageKodec.decode16(data) }
                assertTrue(deep <= buffers + samples, "decode16 of $name, interlace $interlace: $deep bytes, and its buffers take ${buffers + samples}")
            }
        }
    }

    private companion object {
        /** The streaming inflater's window, buffers and tables, one band of rows and the chunk headers. */
        const val SLACK = 576L * 1024
    }
}
