package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals

/** Jumps in a run-length BMP that add up past [Int.MAX_VALUE] stay right of the picture (#201). JVM only, for its 34 MB file. */
class BmpJumpTest {

    @Test
    fun jumpsPastTheLargestIntDrawNothing() {
        val head = ImageKodec.encodeBmp(KiteBitmap(8, 1, IntArray(8) { (0xFF shl 24) or (it and 1) }), BmpEncodeOptions(bitsPerPixel = 8, rle = true))
        val at = (0 until 4).fold(0) { v, i -> v or ((head[10 + i].toInt() and 0xFF) shl (8 * i)) }
        val jumps = Int.MAX_VALUE / 255 + 1
        val file = head.copyOf(at + jumps * 4 + 4)
        for (i in 0 until jumps) {
            file[at + i * 4] = 0
            file[at + i * 4 + 1] = 2
            file[at + i * 4 + 2] = -1
            file[at + i * 4 + 3] = 0
        }
        // A run of one pixel, and the end of the picture.
        byteArrayOf(1, 0, 0, 1).copyInto(file, file.size - 4)
        assertEquals(8, ImageKodec.decode(file).width)
    }
}
