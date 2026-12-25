package io.github.yuroyami.imagekodec

import com.sun.management.ThreadMXBean
import org.junit.Assume.assumeTrue
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * What a lossless WebP of a photo costs (#294): the CPU time and the size of each effort against
 * `cwebp -lossless`, printed as a table, and the heap the default effort allocates.
 */
class WebpLosslessBenchmarkTest {

    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private fun encode(b: KiteBitmap, effort: Int) = ImageKodec.encodeWebp(b, WebpEncodeOptions(lossless = true, effort = effort))

    /** cwebp's file size and the wall time of its fastest run, which is never less than its CPU time. */
    private fun cwebp(b: KiteBitmap): Pair<Int, Double> {
        val dir = kotlin.io.path.createTempDirectory("kite-cwebp").toFile()
        try {
            val source = dir.resolve("in.png").apply { writeBytes(ImageKodec.encodePng(b)) }
            val target = dir.resolve("out.webp")
            val best = (1..3).minOf {
                val start = System.nanoTime()
                val proc = ProcessBuilder(Tools.require("cwebp").path, "-quiet", "-lossless", source.path, "-o", target.path).redirectErrorStream(true).start()
                val log = proc.inputStream.readBytes().decodeToString()
                assertTrue(proc.waitFor(120, TimeUnit.SECONDS) && proc.exitValue() == 0, log)
                (System.nanoTime() - start) / 1e6
            }
            return target.length().toInt() to best
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aPhotoTakesAFewTimesTheTimeOfCwebp() {
        assumeTrue("cwebp not installed", Tools.hasAll("cwebp"))
        println("| picture | cwebp bytes | cwebp ms | effort 1 | ms | effort 2 | ms | effort 3 | ms |")
        println("|---|---|---|---|---|---|---|---|---|")
        var ours = 0L
        var theirs = 0L
        var ourTime = 0.0
        var theirTime = 0.0
        for (scene in PhotoScenes.all()) {
            val (size, time) = cwebp(scene.bitmap)
            val row = StringBuilder("| ${scene.name} | $size | %.0f |".format(time))
            for (effort in 1..3) {
                var best = Double.MAX_VALUE
                var data = ByteArray(0)
                repeat(3) {
                    val start = bean.currentThreadCpuTime
                    data = encode(scene.bitmap, effort)
                    best = minOf(best, (bean.currentThreadCpuTime - start) / 1e6)
                }
                assertContentEquals(scene.bitmap.argb, ImageKodec.decode(data).argb, scene.name)
                row.append(" ${data.size} | %.0f |".format(best))
                if (effort == 2) {
                    ours += data.size
                    ourTime += best
                }
            }
            println(row)
            theirs += size
            theirTime += time
        }
        println("effort 2: $ours bytes in %.0f ms, cwebp: $theirs bytes in %.0f ms".format(ourTime, theirTime))
        assertTrue(ours <= theirs * 1.15, "$ours bytes against cwebp's $theirs")
        assertTrue(ourTime <= theirTime * 5, "$ourTime ms against cwebp's $theirTime ms")
    }

    @Test
    fun aPhotoAllocatesLittleBesideItsPixels() {
        val b = PhotoScenes.foliage(1000, 1000).bitmap
        encode(b, 2)
        val before = bean.getThreadAllocatedBytes(Thread.currentThread().id)
        encode(b, 2)
        val perPixel = (bean.getThreadAllocatedBytes(Thread.currentThread().id) - before) / 1e6
        println("lossless WebP: %.1f bytes allocated for each pixel".format(perPixel))
        assertTrue(perPixel < 200, "$perPixel bytes for each pixel")
    }
}
