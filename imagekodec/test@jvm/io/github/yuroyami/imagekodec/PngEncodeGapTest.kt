package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/** The longest time an encode of a PNG goes on without a call of the check, in CPU time (#335). */
class PngEncodeGapTest {

    @Test
    fun noGapIsHalfASecond() {
        val threads = ManagementFactory.getThreadMXBean()
        val photo = PhotoScenes.landscape(2048, 1536).bitmap
        for (effort in 1..3) {
            val start = threads.currentThreadCpuTime
            var last = start
            var longest = 0L
            val check = {
                val now = threads.currentThreadCpuTime
                longest = maxOf(longest, now - last)
                last = now
            }
            ImageKodec.encodePng(photo, PngEncodeOptions { this.effort = effort }, cancellationCheck = check)
            check()
            println("PNG effort $effort: longest gap ${longest / 1_000_000} ms of ${(last - start) / 1_000_000} ms")
            assertTrue(longest < 500_000_000, "effort $effort: ${longest / 1_000_000} ms without a check")
        }
    }
}
