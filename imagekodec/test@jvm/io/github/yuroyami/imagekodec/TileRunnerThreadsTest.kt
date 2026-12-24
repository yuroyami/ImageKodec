package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.HeifCodecs
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * The tile runner on four threads of an executor (#152): a hundred decodes of each grid give the
 * pixels of the serial decode, and the jobs really run on more than one thread. An encode of a grid
 * gives the bytes of the serial encode, also when its tiles end together (#246, #255).
 */
@OptIn(ExperimentalHeifCodecApi::class)
class TileRunnerThreadsTest {

    @AfterTest
    fun restore() {
        ImageKodec.setTileRunner(TileRunner.Serial)
        HeifCodecs.reset()
    }

    @Test
    fun fourThreadsGiveTheSamePixelsInAHundredRuns() {
        ImageKodec.registerHeifCodec(HashTileCodec)
        val files = listOf(
            "the libavif grid" to AvifFixtures.grid,
            "an 8 by 8 grid of 4:2:0 at 10 bits" to HashTileCodec.grid(format = 1, depth = 10, rows = 8, columns = 8, tileWidth = 64, tileHeight = 48),
            "4:2:2 with an alpha grid" to HashTileCodec.grid(format = 2, alpha = HashTileCodec.AlphaKind.GRID, premultiplied = true),
        )
        val pool = Executors.newFixedThreadPool(4)
        try {
            val threads = ConcurrentHashMap.newKeySet<Long>()
            for ((label, file) in files) {
                ImageKodec.setTileRunner(TileRunner.Serial)
                val info = ImageKodec.probe(file)
                val full = ImageKodec.decode(file).argb
                val reduced = ImageKodec.decodeDownscaledTo(file, info.width / 3, info.height / 3).argb
                ImageKodec.setTileRunner { jobs ->
                    jobs.map { job ->
                        pool.submit {
                            threads += Thread.currentThread().id
                            job.run()
                        }
                    }.forEach { it.get() }
                }
                repeat(100) { run ->
                    assertContentEquals(full, ImageKodec.decode(file).argb, "$label, run $run")
                    assertContentEquals(reduced, ImageKodec.decodeDownscaledTo(file, info.width / 3, info.height / 3).argb, "$label reduced, run $run")
                }
            }
            assertTrue(threads.size > 1, "the jobs ran on ${threads.size} thread")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun tilesThatEndTogetherWriteTheSerialBytes() {
        // Four tiles of colour, then four of alpha, each four leaving the encoder at the same moment.
        val barrier = CyclicBarrier(4)
        val together = object : HeifEncoder by RawHeifCodec {
            override fun encode(planes: HeifPlanes, parameters: HeifEncodeParameters, cancellationCheck: (() -> Unit)?): HeifCodedPicture =
                RawHeifCodec.encode(planes, parameters, cancellationCheck).also { barrier.await() }
        }
        val bitmap = KiteBitmap(256, 64, IntArray(256 * 64) { (it % 256 shl 24) or 0x808080 })
        val options = HeifEncodeOptions(tileSize = 64)
        ImageKodec.registerHeifEncoder(RawHeifCodec)
        val serial = ImageKodec.encodeHeic(bitmap, options)
        ImageKodec.registerHeifEncoder(together)
        val pool = Executors.newFixedThreadPool(4)
        try {
            ImageKodec.setTileRunner { jobs -> jobs.map { pool.submit(it::run) }.forEach { it.get() } }
            repeat(1000) { run -> assertContentEquals(serial, ImageKodec.encodeHeic(bitmap, options), "run $run") }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun anAvifGridEncodesToTheSerialBytesInAHundredRuns() {
        val bitmap = KiteBitmap(130, 70, IntArray(130 * 70) { i -> ((i % 130) shl 24) or ((i / 130 * 3) shl 16) or ((i * 7 and 0xFF) shl 8) or (i % 90) })
        val options = HeifEncodeOptions(quality = 50, tileSize = 64)
        val serial = ImageKodec.encodeAvif(bitmap, options)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val threads = ConcurrentHashMap.newKeySet<Long>()
            ImageKodec.setTileRunner { jobs ->
                jobs.map { job ->
                    pool.submit {
                        threads += Thread.currentThread().id
                        job.run()
                    }
                }.forEach { it.get() }
            }
            repeat(100) { run -> assertContentEquals(serial, ImageKodec.encodeAvif(bitmap, options), "run $run") }
            assertTrue(threads.size > 1, "the jobs ran on ${threads.size} thread")
        } finally {
            pool.shutdownNow()
        }
    }
}
