package io.github.yuroyami.imagekodec

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The GIF writer codes only what changes from frame to frame (#290), and the frames read back whole. */
class GifAnimationEncodeTest {

    private fun animation(frames: List<KiteBitmap>, loops: Long = 0) =
        KiteAnimation(frames[0].width, frames[0].height, frames.map { KiteFrame(it, 50, 5) }, loops)

    /** The one bit of alpha a GIF has: a pixel is clear or opaque. */
    private fun asGif(bitmap: KiteBitmap) = IntArray(bitmap.argb.size) {
        val p = bitmap.argb[it]
        if (p ushr 24 < 128) 0 else p or (0xFF shl 24)
    }

    private fun assertRoundTrip(name: String, frames: List<KiteBitmap>, gif: ByteArray = ImageKodec.encodeGif(animation(frames))) {
        val back = ImageKodec.decodeAnimation(gif)
        assertEquals(frames.size, back.frames.size, name)
        for ((i, frame) in back.frames.withIndex()) {
            assertContentEquals(asGif(frames[i]), frame.bitmap.argb, "$name, frame $i")
            assertEquals(50, frame.delayMillis, "$name, frame $i")
        }
    }

    /** The rectangle of each frame, as x, y, width, height. */
    private fun rectangles(gif: ByteArray): List<List<Int>> {
        fun u8(at: Int) = gif[at].toInt() and 0xFF
        fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
        val out = ArrayList<List<Int>>()
        var at = 13 + 3 * (2 shl (u8(10) and 7))
        while (u8(at) != 0x3B) {
            if (u8(at) == 0x2C) {
                out += List(4) { u16(at + 1 + 2 * it) }
                at += 11
            } else {
                at += 2
            }
            while (u8(at) != 0) at += 1 + u8(at)
            at++
        }
        return out
    }

    @Test
    fun aMovingSquareTakesLittleMoreThanAStill() {
        val w = 400
        val h = 300
        val random = Random(1)
        val background = IntArray(w * h) { argb(0xFF, (it % w) / 40 * 20 + random.nextInt(2) * 8, it / w / 30 * 20, 60) }
        val frames = List(40) { f ->
            KiteBitmap(w, h, background.copyOf().also { p ->
                for (y in 0 until 20) for (x in 0 until 20) p[(100 + y) * w + f * 8 + x] = -1
            })
        }
        val gif = ImageKodec.encodeGif(animation(frames))
        val still = ImageKodec.encodeGif(frames[0])
        assertTrue(gif.size < 100_000 && gif.size < 3 * still.size, "${gif.size} bytes, a still ${still.size}")
        assertRoundTrip("square", frames, gif)
        // The square moves by 8 pixels, so a frame covers where it was and where it is.
        assertEquals(listOf(listOf(0, 0, w, h)) + List(39) { listOf(8 * it, 100, 28, 20) }, rectangles(gif))
    }

    @Test
    fun framesWithClearPixelsRoundTrip() {
        val random = Random(290)
        repeat(400) { n ->
            val w = 1 + random.nextInt(9)
            val h = 1 + random.nextInt(9)
            val colours = IntArray(1 + random.nextInt(12)) { random.nextInt() or (0xFF shl 24) }
            fun pixel(clear: Int) = if (random.nextInt(100) < clear) random.nextInt() and 0x7FFFFFFF else colours[random.nextInt(colours.size)]
            val clear = listOf(0, 10, 60)[n % 3]
            var last = IntArray(w * h) { pixel(clear) }
            val frames = ArrayList<KiteBitmap>()
            repeat(1 + random.nextInt(6)) {
                frames += KiteBitmap(w, h, last)
                last = last.copyOf()
                // No change at all, a few pixels, or a rectangle.
                when (random.nextInt(4)) {
                    0 -> {}
                    1 -> repeat(1 + random.nextInt(3)) { last[random.nextInt(w * h)] = pixel(clear) }
                    else -> {
                        val x0 = random.nextInt(w)
                        val y0 = random.nextInt(h)
                        for (y in y0..random.nextInt(y0, h)) for (x in x0..random.nextInt(x0, w)) last[y * w + x] = pixel(clear)
                    }
                }
            }
            assertRoundTrip("animation $n", frames)
        }
    }

    @Test
    fun aSecondLoopShowsTheSameFrames() {
        // A player that keeps the canvas at the end of a loop must not show the last frame through the first.
        fun sprite(at: Int) = KiteBitmap(12, 5, IntArray(60) { if (it % 12 in at..at + 2 && it / 12 in 1..3) argb(0xFF, 200, 30, 60) else 0 })
        val frames = List(4) { sprite(it * 3) }
        val gif = ImageKodec.encodeGif(animation(frames))
        assertRoundTrip("one loop", frames, gif)
        var at = 13 + 3 * (2 shl (gif[10].toInt() and 7))
        while ((gif[at + 1].toInt() and 0xFF) == 0xFF) at += 19        // the loop extension
        val twice = gif.copyOf(gif.size - 1) + gif.copyOfRange(at, gif.size)
        assertRoundTrip("two loops", frames + frames, twice)
    }

    @Test
    fun aFullPaletteKeepsEveryColour() {
        // 256 colours leave no entry for a transparent index, so unchanged pixels are written again.
        val frames = List(3) { t -> KiteBitmap(32, 16, IntArray(512) { if (it in 40 * t..40 * t + 3) gray(255) else gray(it and 0xFF) }) }
        assertEquals(256, frames.flatMap { it.argb.toList() }.toSet().size)
        assertRoundTrip("256 colours", frames)
        assertRoundTrip("255 colours", frames.map { f -> KiteBitmap(32, 16, IntArray(512) { if (f.argb[it] == gray(7)) gray(8) else f.argb[it] }) })
    }

    @Test
    fun pixelsThatDoNotChangeKeepTheirDither() {
        val scene = PhotoScenes.landscape(160, 120).bitmap
        val frames = List(4) { t ->
            KiteBitmap(160, 120, scene.argb.copyOf().also { p -> for (y in 0 until 12) for (x in 0 until 12) p[(50 + y) * 160 + 20 * t + x] = argb(0xFF, 250, 20 * t, 40) })
        }
        val gif = ImageKodec.encodeGif(animation(frames))
        val back = ImageKodec.decodeAnimation(gif).frames
        for (i in 1 until 4) for (p in scene.argb.indices) {
            if (frames[i].argb[p] == frames[i - 1].argb[p]) assertEquals(back[i - 1].bitmap.argb[p], back[i].bitmap.argb[p], "frame $i, pixel $p")
        }
        assertTrue(gif.size < ImageKodec.encodeGif(frames[0]).size * 5 / 4, "${gif.size} bytes")
    }

    @Test
    fun anOpaqueAnimationProbesAsOpaque() {
        val frames = List(3) { t -> KiteBitmap(20, 20, IntArray(400) { if (it % 20 == t) -1 else argb(0xFF, it / 20 * 9, 40, 90) }) }
        assertEquals(false, ImageKodec.probe(ImageKodec.encodeGif(animation(frames))).hasAlpha)
    }

    /** Whether the first graphic control block declares a transparent index. */
    private fun firstFrameDeclaresTransparency(gif: ByteArray): Boolean {
        var at = 13 + 3 * (2 shl (gif[10].toInt() and 7))
        while ((gif[at + 1].toInt() and 0xFF) == 0xFF) at += 19        // the loop extension
        assertEquals(0xF9, gif[at + 1].toInt() and 0xFF)
        return gif[at + 3].toInt() and 1 == 1
    }

    @Test
    fun anOpaqueFirstFrameDeclaresTheClearPixelsOfALaterOne() {
        // Pillow takes the canvas of the whole animation from the first frame.
        fun frames(hole: Int) = List(8) { t -> KiteBitmap(4, 1, IntArray(4) { if (it == 2 && t >= 3) hole else argb(0xFF, 40 * it, 200, 25 * t) }) }
        val holed = ImageKodec.encodeGif(animation(frames(0)))
        assertTrue(firstFrameDeclaresTransparency(holed))
        assertEquals(true, ImageKodec.probe(holed).hasAlpha)
        assertRoundTrip("hole", frames(0), holed)

        val opaque = ImageKodec.encodeGif(animation(frames(-1)))
        assertEquals(false, firstFrameDeclaresTransparency(opaque))
        assertEquals(false, ImageKodec.probe(opaque).hasAlpha)
        assertRoundTrip("opaque", frames(-1), opaque)
    }

    @Test
    fun aLongAnimationThatHardlyChangesStaysWithinTheDecodersLimits() {
        // The decoder takes 4096 pixels for each byte of the file, and these frames need a few dozen bytes each.
        val a = KiteBitmap(600, 500, IntArray(300_000) { argb(0xFF, 30, 30, 30) })
        val b = KiteBitmap(600, 500, a.argb.copyOf().also { for (y in 0 until 12) it[(100 + y) * 600 + 80] = -1 })
        val clear = KiteBitmap(600, 500, IntArray(300_000))
        val dot = KiteBitmap(600, 500, IntArray(300_000).also { it[1234] = -1 })
        for ((name, frames) in listOf("cursor" to List(120) { if (it % 2 == 0) a else b }, "blinking dot" to List(120) { if (it % 2 == 0) dot else clear })) {
            val gif = ImageKodec.encodeGif(animation(frames))
            assertEquals(120, ImageKodec.framesThatFit(gif), "$name: ${gif.size} bytes")
            var i = 0
            ImageKodec.decodeAnimationFrames(gif) { assertContentEquals(frames[i++].argb, it.bitmap.argb, "$name, frame ${i - 1}") }
            assertEquals(120, i, name)
        }
    }
}
