package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Vectors from `gen_gif_vectors.py`: a minimal independent GIF writer whose LZW
 * stream is literal-only with periodic CLEAR codes (the "uncompressed GIF"
 * technique), so these pin container semantics: color tables, interlacing,
 * transparency, disposal compositing, delays, loop count. Dictionary-growth LZW
 * paths are pinned by the jvmTest ImageIO round-trip, which uses a real encoder.
 *
 * Palette used throughout: 0=red, 1=green, 2=blue, 3=yellow.
 */
class GifDecoderTest {

    private val STATIC_3X2 = "47494638396103000200910000ff000000ff000000ffffff002c00000000030002000002050443710453003b"
    private val INTERLACED_8X8 = "47494638396108000800a200000000001111112222223333334444445555556666667777772c0000000008000800400327080000080044484444482222282262686666681611181111383333383355585555587777787797003b"
    private val STATIC_TRANSPARENT_2X2 = "47494638396102000200910000ff000000ff000000ffffff0021f90401000001002c000000000200020000020404c37005003b"
    private val ANIM_KEEP_2F = "47494638396102000200910000ff000000ff000000ffffff0021ff0b4e45545343415045322e30030103000021f90404050000002c0000000002000200000204044110050021f90404000000002c000000000200020000020414455105003b"
    private val ANIM_DISPOSE_BG = "47494638396102000200910000ff000000ff000000ffffff0021ff0b4e45545343415045322e30030100000021f904080a0000002c0000000002000200000204044110050021f904000a0000002c01000100010001000002025401003b"
    private val ANIM_DISPOSE_PREV = "47494638396102000200910000ff000000ff000000ffffff0021f904040a0000002c0000000002000200000204044110050021f9040c0a0000002c000000000100010000020254010021f904040a0000002c01000100010001000002024c01003b"
    private val ANIM_LCT = "47494638396101000200910000ff000000ff000000ffffff0021f90404000000002c000000000100020000020204530021f90404000000002c000000000100020080ffffff00000002020c51003b"
    private val ANIM_TRANSPARENT_OVERLAY = "47494638396102000200910000ff000000ff000000ffffff0021f90404000000002c0000000002000200000204044371050021f90405000001002c000000000200020000020414c33005003b"
    private val GIF87A_1X2 = "47494638376101000200910000ff000000ff000000ffffff002c00000000010002000002021c55003b"
    private val TRUNCATED = "47494638396103000200910000ff000000ff000000ff"
    private val NO_COLOR_TABLE = "474946383961010001000000002c00000000010001000002024401003b"

    private val red = argb(0xFF, 0xFF, 0, 0)
    private val green = argb(0xFF, 0, 0xFF, 0)
    private val blue = argb(0xFF, 0, 0, 0xFF)
    private val yellow = argb(0xFF, 0xFF, 0xFF, 0)

    @Test
    fun staticFrame() {
        val bm = ImageKodec.decode(hex(STATIC_3X2))
        assertEquals(3, bm.width)
        assertEquals(2, bm.height)
        assertContentEquals(intArrayOf(red, green, blue, yellow, red, green), bm.argb)
    }

    @Test
    fun staticIsSingleFrameAnimation() {
        val anim = ImageKodec.decodeAnimation(hex(STATIC_3X2))
        assertFalse(anim.isAnimated)
        assertEquals(1, anim.frames.size)
        assertEquals(1L, anim.loopCount)
    }

    @Test
    fun interlacedRowsComeBackInNaturalOrder() {
        // Pixel value = row index (8 grays); interlaced storage must undo to natural.
        val bm = ImageKodec.decode(hex(INTERLACED_8X8))
        for (y in 0 until 8) {
            val v = 0x11 * y
            for (x in 0 until 8) {
                assertEquals(argb(0xFF, v, v, v), bm[x, y], "($x,$y)")
            }
        }
    }

    @Test
    fun transparentIndexLeavesCanvasEmpty() {
        val bm = ImageKodec.decode(hex(STATIC_TRANSPARENT_2X2))
        assertContentEquals(intArrayOf(red, 0, 0, yellow), bm.argb)
        assertTrue(bm.hasTransparency())
    }

    @Test
    fun twoFramesDelaysAndLoopCount() {
        val anim = ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F))
        assertTrue(anim.isAnimated)
        assertEquals(2, anim.frames.size)
        assertEquals(4L, anim.loopCount)

        assertContentEquals(IntArray(4) { red }, anim.frames[0].bitmap.argb)
        assertContentEquals(IntArray(4) { blue }, anim.frames[1].bitmap.argb)

        // 5 cs → 50 ms honest; 0 cs → browser-clamped 100 ms, raw preserved.
        assertEquals(50, anim.frames[0].delayMillis)
        assertEquals(5, anim.frames[0].delayRawCentiseconds)
        assertEquals(100, anim.frames[1].delayMillis)
        assertEquals(0, anim.frames[1].delayRawCentiseconds)
        assertEquals(150, anim.durationMillis)
    }

    @Test
    fun disposeToBackgroundClearsOnlyThatRect() {
        val anim = ImageKodec.decodeAnimation(hex(ANIM_DISPOSE_BG))
        assertEquals(0L, anim.loopCount)   // NETSCAPE 0 = forever
        // f1: full red, disposal=2. Presented as-is.
        assertContentEquals(IntArray(4) { red }, anim.frames[0].bitmap.argb)
        // Before f2, f1's rect (everything) clears to transparent; f2 = blue at (1,1).
        assertContentEquals(intArrayOf(0, 0, 0, blue), anim.frames[1].bitmap.argb)
    }

    @Test
    fun disposeToPreviousRestoresCanvas() {
        val anim = ImageKodec.decodeAnimation(hex(ANIM_DISPOSE_PREV))
        // f1 full red (keep)
        assertContentEquals(IntArray(4) { red }, anim.frames[0].bitmap.argb)
        // f2: blue 1x1 at (0,0), disposal=restore-previous → presented red with blue corner
        assertContentEquals(intArrayOf(blue, red, red, red), anim.frames[1].bitmap.argb)
        // f3: canvas restored to full red first, then green at (1,1)
        assertContentEquals(intArrayOf(red, red, red, green), anim.frames[2].bitmap.argb)
    }

    @Test
    fun localColorTableOverridesGlobal() {
        val anim = ImageKodec.decodeAnimation(hex(ANIM_LCT))
        val white = argb(0xFF, 0xFF, 0xFF, 0xFF)
        val black = argb(0xFF, 0, 0, 0)
        assertContentEquals(intArrayOf(red, green), anim.frames[0].bitmap.argb)
        assertContentEquals(intArrayOf(black, white), anim.frames[1].bitmap.argb)
    }

    @Test
    fun transparentOverlayShowsPreviousFrameThrough() {
        val anim = ImageKodec.decodeAnimation(hex(ANIM_TRANSPARENT_OVERLAY))
        assertContentEquals(intArrayOf(red, green, blue, yellow), anim.frames[0].bitmap.argb)
        // f2 covers the full rect but only (0,0) is opaque (blue); index 1 is transparent.
        assertContentEquals(intArrayOf(blue, green, blue, yellow), anim.frames[1].bitmap.argb)
    }

    @Test
    fun gif87aWithoutAnyExtensions() {
        val bm = ImageKodec.decode(hex(GIF87A_1X2))
        assertContentEquals(intArrayOf(yellow, blue), bm.argb)
    }

    @Test
    fun missingTrailerAtACompleteFrameBoundaryPreservesTheAnimation() {
        for (vector in listOf(STATIC_3X2, ANIM_KEEP_2F, ANIM_DISPOSE_BG, ANIM_DISPOSE_PREV,
            ANIM_LCT, ANIM_TRANSPARENT_OVERLAY)) {
            val full = hex(vector)
            assertEquals(0x3b, full.last().toInt())
            val shortened = full.copyOf(full.size - 1)
            val expected = ImageKodec.decodeAnimation(full)
            val actual = ImageKodec.decodeAnimation(shortened)
            assertEquals(expected.loopCount, actual.loopCount)
            assertEquals(expected.frames.size, actual.frames.size)
            for (i in actual.frames.indices) {
                assertEquals(expected.frames[i].delayMillis, actual.frames[i].delayMillis)
                assertEquals(expected.frames[i].delayRawCentiseconds, actual.frames[i].delayRawCentiseconds)
                assertContentEquals(expected.frames[i].bitmap.argb, actual.frames[i].bitmap.argb)
            }
            assertContentEquals(ImageKodec.decode(full).argb, ImageKodec.decode(shortened).argb)
            assertEquals(expected.frames.size, ImageKodec.probe(shortened).frameCount)
        }
    }

    @Test
    fun eofWithoutAFrameOrInsideFrameDataIsStillAnError() {
        val full = hex(STATIC_3X2)
        for (end in listOf(25, full.size - 2, full.size - 4)) {
            val cut = full.copyOf(end)
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(cut) }
            assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(cut) }
        }
        val unfinishedExtension = full.copyOf(full.size - 1) + byteArrayOf(0x21, 0xf9.toByte(), 4, 0)
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(unfinishedExtension) }
    }

    @Test
    fun truncatedThrowsDecodeError() {
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(hex(TRUNCATED)) }
    }

    @Test
    fun missingColorTableThrows() {
        val e = assertFailsWith<ImageDecodeException> { ImageKodec.decode(hex(NO_COLOR_TABLE)) }
        assertTrue("color table" in e.message!!)
    }

    @Test
    fun decodeAnimationOnStaticFormatWrapsSingleFrame() {
        // decodeAnimation must be total over static formats too.
        val anim = ImageKodec.decodeAnimation(hexBmp())
        assertEquals(1, anim.frames.size)
        assertEquals(0, anim.frames[0].delayMillis)
        assertFalse(anim.isAnimated)
    }

    @Test
    fun cancellationCheckRunsBetweenFramesAndAborts() {
        class Abort : RuntimeException()

        var calls = 0
        assertFailsWith<Abort> {
            ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F)) {
                calls++
                throw Abort()
            }
        }
        assertEquals(1, calls, "decode must stop at the first check, not finish the file")

        // A check that never throws changes nothing about the result.
        calls = 0
        val anim = ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F)) { calls++ }
        assertEquals(2, anim.frames.size)
        // Once before the decode, then in the LZW data of each frame and after it (#227).
        assertEquals(5, calls)
    }

    @Test
    fun maxFramesStopsTheDecodeAndReadsNothingPastIt() {
        val full = ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F))
        val first = ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F), maxFrames = 1)
        assertEquals(1, first.frames.size)
        assertContentEquals(full.frames[0].bitmap.argb, first.frames[0].bitmap.argb)
        assertEquals(full.frames[0].delayMillis, first.frames[0].delayMillis)
        assertEquals(full.loopCount, first.loopCount)
        assertEquals(2, ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F), maxFrames = 5).frames.size)

        // The second frame's last sub-block is cut short: the whole file fails, its first frame does not.
        val cut = hex(ANIM_KEEP_2F).let { it.copyOf(it.size - 3) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(cut) }
        assertContentEquals(full.frames[0].bitmap.argb, ImageKodec.decodeAnimation(cut, maxFrames = 1).frames[0].bitmap.argb)

        assertFailsWith<IllegalArgumentException> { ImageKodec.decodeAnimation(hex(ANIM_KEEP_2F), maxFrames = 0) }
    }

    /** A 1x1 screen with a two-entry table and one frame that declares [frameWidth] by [frameHeight]. */
    private fun gifWithFrame(frameWidth: Int, frameHeight: Int, lzw: String = "0200"): ByteArray {
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
        return "GIF89a".encodeToByteArray() +
            le16(1) + le16(1) + byteArrayOf(0x80.toByte(), 0, 0) +          // screen, table flag, 2 entries
            hex("000000ffffff") +                                           // black, white
            byteArrayOf(0x2C) + le16(0) + le16(0) + le16(frameWidth) + le16(frameHeight) + byteArrayOf(0) +
            hex(lzw) +                                                      // min code size 2, no data
            byteArrayOf(0x3B)
    }

    @Test
    fun aFrameRectangleTheInputCannotHoldIsRejectedBeforeItIsAllocated() {
        // 65535 * 65535 wraps to a negative Int, and 32768 * 32768 is a gigabyte. Neither may
        // reach the LZW buffer, so the message has to come from the frame check.
        for (side in intArrayOf(65535, 32768)) {
            val e = assertFailsWith<ImageDecodeException>("frame $side x $side") { ImageKodec.decode(gifWithFrame(side, side)) }
            assertTrue(e.message!!.contains("frame"), "message should name the frame: ${e.message}")
        }
    }

    @Test
    fun framesAreCountedAgainstTheInputSize() {
        // Every frame keeps a full canvas, so 20 one-pixel frames on a 1024 by 1024 screen
        // hold 80 MiB of pixels and cost about 16 bytes of input each.
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
        var bytes = "GIF89a".encodeToByteArray() + le16(1024) + le16(1024) +
            byteArrayOf(0x80.toByte(), 0, 0) + hex("000000ffffff")
        repeat(20) {
            bytes += byteArrayOf(0x2C) + le16(0) + le16(0) + le16(1) + le16(1) + byteArrayOf(0) +
                byteArrayOf(2, 2, 0x44, 0x01, 0)                          // min code size 2: one pixel, index 0
        }
        bytes += byteArrayOf(0x3B)
        val e = assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(bytes) }
        assertTrue(e.message!!.contains("cannot come from"), "message should name the problem: ${e.message}")
        // Scaled frames keep little memory, but every frame still composites onto the whole canvas.
        for (side in listOf(1, 16)) {
            assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimationDownscaledTo(bytes, side, side) }
        }
    }

    @Test
    fun aFrameLargerThanTheScreenIsStillClipped() {
        // Real files do this, so the size check must not treat it as an error. The frame
        // is 2x2, the screen 1x1, and the LZW data is four pixels of index 1: white.
        val bitmap = ImageKodec.decode(gifWithFrame(2, 2, lzw = "02" + "03" + "8c2d99" + "00"))
        assertEquals(1, bitmap.width)
        assertEquals(argb(0xFF, 0xFF, 0xFF, 0xFF), bitmap[0, 0])
    }

    @Test
    fun aScreenWithoutASizeTakesTheExtentOfTheFirstFrame() {
        // Pillow gives each missing side the far edge of the first frame, its offset included (#291).
        val four = IntArray(16) { it / 4 }
        for ((name, screen, at) in listOf(
            Triple("no size", 0 to 0, 0 to 0), Triple("no size, frame moved", 0 to 0, 2 to 1),
            Triple("no width", 0 to 7, 1 to 2), Triple("no height", 7 to 0, 1 to 2),
        )) {
            val gif = GifFiles.gif(screen.first, screen.second, listOf(
                GifFiles.Frame(at.first, at.second, 4, 4, four, delay = 5), GifFiles.Frame(1, 1, 6, 6, IntArray(36) { 3 }, delay = 5),
            ))
            val width = if (screen.first == 0) at.first + 4 else screen.first
            val height = if (screen.second == 0) at.second + 4 else screen.second
            val animation = ImageKodec.decodeAnimation(gif)
            val info = ImageKodec.probe(gif)
            assertEquals(listOf(width, height, width, height), listOf(animation.width, animation.height, info.width, info.height), name)
            assertTrue(info.isDecodable, name)
            val first = animation.frames[0].bitmap
            for (y in 0 until height) for (x in 0 until width) {
                val expected = if (x - at.first in 0..3 && y - at.second in 0..3) GifFiles.PALETTE[y - at.second] else 0
                assertEquals(expected, first[x, y], "$name ($x, $y)")
            }
            assertEquals(GifFiles.PALETTE[3], animation.frames[1].bitmap[width - 1, height - 1], name)
            assertContentEquals(first.argb, ImageKodec.decode(gif).argb, name)
        }
        val empty = GifFiles.gif(0, 0, emptyList())
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(empty) }
        assertFailsWith<ImageDecodeException> { ImageKodec.probe(empty) }
        // A frame the file cannot hold does not become a screen either.
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(gifWithFrame(65535, 65535).also { it.fill(0, 6, 10) }) }
    }

    @Test
    fun aCodeSizeOfOneDecodes() {
        val palette = intArrayOf(gray(0), gray(255))
        // One pixel, a pattern of long matches, and noise that fills the table of 4096 codes several times.
        var seed = 5
        val noise = IntArray(300 * 200) { seed = seed * 1103515245 + 12345; (seed ushr 16) and 1 }
        for ((name, width, indices) in listOf(
            Triple("one", 1, intArrayOf(1)), Triple("two", 2, intArrayOf(1, 0)), Triple("flat", 50, IntArray(2500) { 1 }),
            Triple("pattern", 40, IntArray(1600) { if (it % 7 < 3) 1 else 0 }), Triple("noise", 300, noise),
        )) {
            val gif = GifFiles.gif(width, indices.size / width, listOf(GifFiles.Frame(0, 0, width, indices.size / width, indices)), palette, codeSize = 1)
            assertContentEquals(IntArray(indices.size) { palette[indices[it]] }, ImageKodec.decode(gif).argb, name)
            assertTrue(ImageKodec.probe(gif).isDecodable)
        }
    }

    @Test
    fun damagedDataOfCodeSizeOneIsAnError() {
        // The codes are 2 (clear), 3 (end), 0 and 1, then 4 and up for what the data has built.
        for ((name, data) in listOf(
            "no data" to byteArrayOf(), "end at once" to byteArrayOf(0b1110), "too few pixels" to byteArrayOf(0b11_01_10.toByte()),
            "a code not built yet" to byteArrayOf(0b0111_01_10, 0),
        )) {
            val gif = GifFiles.gif(2, 2, emptyList(), intArrayOf(gray(0), gray(255))).let { it.copyOf(it.size - 1) } +
                byteArrayOf(0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0, 1) + GifFiles.subBlocks(data) + byteArrayOf(0x3B)
            assertFailsWith<ImageDecodeException>(name) { ImageKodec.decode(gif) }
        }
        for (size in listOf(0, 9, 255)) {
            val gif = GifFiles.gif(1, 1, listOf(GifFiles.Frame(0, 0, 1, 1, intArrayOf(0)))).also { it[it.size - 1 - 1 - 2 - 1 - 1] = size.toByte() }
            assertFailsWith<ImageDecodeException>("code size $size") { ImageKodec.decode(gif) }
        }
    }

    /** Tiny 1x1 24-bit BMP built inline. */
    private fun hexBmp(): ByteArray {
        val out = ArrayList<Byte>()
        fun u8(v: Int) = out.add((v and 0xFF).toByte())
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Int) { u16(v); u16(v ushr 16) }
        u8('B'.code); u8('M'.code); u32(58); u32(0); u32(54)
        u32(40); u32(1); u32(1); u16(1); u16(24); u32(0); u32(0); u32(0); u32(0); u32(0); u32(0)
        u8(0x30); u8(0x20); u8(0x10); u8(0)   // one BGR pixel + row padding
        return out.toByteArray()
    }
}
