package io.github.yuroyami.imagekodec

import java.io.File
import org.junit.Assume.assumeTrue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The frames [ImageKodec.encodeGif] writes as rectangles (#290), composited by Pillow and by ffmpeg.
 * A wrong rectangle, disposal or transparent index shows as wrong pixels in at least one of them.
 */
class GifEncodeOracleTest {

    private fun run(vararg args: String): ByteArray {
        val err = File.createTempFile("kite-gif", ".err").apply { deleteOnExit() }
        val proc = ProcessBuilder(args.toList()).redirectError(err).start()
        val out = proc.inputStream.readBytes()
        assertEquals(0, proc.waitFor(), "${args[0]}: ${err.readText()}")
        return out
    }

    /** The loop count or -1, then each frame's duration in milliseconds and its RGBA samples. */
    private val pillowScript = """
import sys, struct
from PIL import Image
im = Image.open(sys.argv[1])
out = sys.stdout.buffer
out.write(struct.pack('<ii', im.n_frames, im.info.get('loop', -1)))
for i in range(im.n_frames):
    im.seek(i)
    out.write(struct.pack('<i', int(round(im.info.get('duration', 0)))))
    out.write(im.convert('RGBA').tobytes())
""".trimIndent()

    private fun check(name: String, frames: List<KiteBitmap>, delays: List<Int>) {
        val w = frames[0].width
        val h = frames[0].height
        val file = File.createTempFile("kite-gif", ".gif").apply { deleteOnExit() }
        file.writeBytes(ImageKodec.encodeGif(KiteAnimation(w, h, frames.mapIndexed { i, b -> KiteFrame(b, delays[i], delays[i] / 10) }, 0)))

        val pillow = run(Tools.require("python3").path, "-c", pillowScript, file.path)
        fun i32(at: Int) = java.nio.ByteBuffer.wrap(pillow, at, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        assertEquals(frames.size, i32(0), "$name: Pillow's frame count")
        assertEquals(0, i32(4), "$name: Pillow's loop")
        val ffmpeg = run(
            Tools.require("ffmpeg").path, "-hide_banner", "-loglevel", "error", "-i", file.path,
            "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgba", "-",
        )
        assertEquals(frames.size * w * h * 4, ffmpeg.size, "$name: ffmpeg's frames")

        for ((n, frame) in frames.withIndex()) {
            assertEquals(delays[n], i32(8 + n * (4 + w * h * 4)), "$name: Pillow's duration of frame $n")
            for ((reader, bytes, start) in listOf(Triple("Pillow", pillow, 12 + n * (4 + w * h * 4)), Triple("ffmpeg", ffmpeg, n * w * h * 4))) {
                for (p in 0 until w * h) {
                    fun u8(c: Int) = bytes[start + 4 * p + c].toInt() and 0xFF
                    val read = if (u8(3) == 0) 0 else argb(u8(3), u8(0), u8(1), u8(2))
                    val expected = frame.argb[p]
                    if (read != expected) {
                        throw AssertionError("$name: $reader reads frame $n pixel (${p % w}, ${p / w}) as ${read.toUInt().toString(16)}, written ${expected.toUInt().toString(16)}")
                    }
                }
            }
        }
    }

    private fun picture(w: Int, h: Int, f: (Int, Int) -> Int) = KiteBitmap(w, h, IntArray(w * h) { f(it % w, it / w) })

    @Test
    fun anOpaqueScene() {
        assumeTrue("python3 or ffmpeg is not installed", Tools.hasAll("python3", "ffmpeg"))
        check("opaque", List(8) { t ->
            picture(64, 40) { x, y ->
                when {
                    x - 5 * t in 6..20 && y - 2 * t in 4..20 -> argb(0xFF, 240, 30 + 10 * t, 50)
                    else -> argb(0xFF, x / 8 * 30, y / 8 * 40, 120)
                }
            }
        }, listOf(50, 70, 100, 20, 1000, 330, 40, 60))
    }

    @Test
    fun aSpriteOnAClearCanvas() {
        assumeTrue("python3 or ffmpeg is not installed", Tools.hasAll("python3", "ffmpeg"))
        check("sprite", List(7) { t ->
            picture(48, 30) { x, y ->
                val dx = x - 8 - 5 * t
                val dy = y - 15
                if (dx * dx + dy * dy < 50) argb(0xFF, 20, 200 - 10 * t, 90) else if (y == 28) argb(0xFF, 90, 90, 90) else 0
            }
        }, List(7) { 40 + 10 * it })
    }

    @Test
    fun aHoleAfterAnOpaqueFirstFrame() {
        assumeTrue("python3 or ffmpeg is not installed", Tools.hasAll("python3", "ffmpeg"))
        check("hole", List(8) { t -> picture(4, 1) { x, _ -> if (x == 2 && t >= 3) 0 else argb(0xFF, 40 * x, 200, 25 * t) } }, List(8) { 50 })
    }

    @Test
    fun randomChangesWithClearPixels() {
        assumeTrue("python3 or ffmpeg is not installed", Tools.hasAll("python3", "ffmpeg"))
        val random = Random(17)
        repeat(12) { n ->
            val w = 3 + random.nextInt(20)
            val h = 3 + random.nextInt(20)
            val clear = listOf(0, 15, 50)[n % 3]
            fun pixel() = if (random.nextInt(100) < clear) 0 else argb(0xFF, random.nextInt(6) * 50, random.nextInt(3) * 100, 40)
            var last = IntArray(w * h) { pixel() }
            val frames = List(8) {
                val now = last
                last = now.copyOf()
                if (random.nextInt(5) > 0) {
                    val x0 = random.nextInt(w)
                    val y0 = random.nextInt(h)
                    for (y in y0..random.nextInt(y0, h)) for (x in x0..random.nextInt(x0, w)) last[y * w + x] = pixel()
                }
                KiteBitmap(w, h, now)
            }
            check("random $n", frames, List(8) { 20 + 10 * random.nextInt(9) })
        }
    }
}
