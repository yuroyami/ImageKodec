package io.github.yuroyami.imagekodec

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * APNG vectors are built here rather than pasted as hex: the animation chunks
 * are a thin layer over ordinary PNG, so a builder that writes `acTL`/`fcTL`/
 * `fdAT` by the spec is both the vector source and a readable restatement of
 * the format. Every expectation below is a hand-computed composite.
 */
class ApngDecoderTest {

    // --- builder ----------------------------------------------------------------

    private class Sub(
        val width: Int,
        val height: Int,
        val x: Int = 0,
        val y: Int = 0,
        val pixels: IntArray,                  // 0xAARRGGBB, row-major
        val delayNum: Int = 10,
        val delayDen: Int = 100,
        val dispose: Int = 0,
        val blend: Int = 0,
    )

    private fun chunk(type: String, body: ByteArray): ByteArray {
        val out = ByteArray(12 + body.size)
        val n = body.size
        out[0] = ((n ushr 24) and 0xFF).toByte()
        out[1] = ((n ushr 16) and 0xFF).toByte()
        out[2] = ((n ushr 8) and 0xFF).toByte()
        out[3] = (n and 0xFF).toByte()
        for (i in 0..3) out[4 + i] = type[i].code.toByte()
        body.copyInto(out, 8)
        val crc = Crc32()
        crc.update(ByteArray(4) { type[it].code.toByte() })
        crc.update(body)
        val v = crc.value()
        out[8 + n] = ((v ushr 24) and 0xFF).toByte()
        out[9 + n] = ((v ushr 16) and 0xFF).toByte()
        out[10 + n] = ((v ushr 8) and 0xFF).toByte()
        out[11 + n] = (v and 0xFF).toByte()
        return out
    }

    private fun be32(v: Int) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte(),
    )

    private fun be16(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    /** RGBA scanlines with filter type 0, zlib-wrapped: the payload of IDAT/fdAT. */
    private fun imageData(sub: Sub): ByteArray {
        val rowBytes = sub.width * 4
        val raw = ByteArray(sub.height * (1 + rowBytes))
        var o = 0
        for (y in 0 until sub.height) {
            raw[o++] = 0                                       // filter: None
            for (x in 0 until sub.width) {
                val p = sub.pixels[y * sub.width + x]
                raw[o++] = ((p ushr 16) and 0xFF).toByte()
                raw[o++] = ((p ushr 8) and 0xFF).toByte()
                raw[o++] = (p and 0xFF).toByte()
                raw[o++] = ((p ushr 24) and 0xFF).toByte()
            }
        }
        return Zlib.compress(raw)
    }

    private fun fctl(seq: Int, sub: Sub): ByteArray =
        be32(seq) + be32(sub.width) + be32(sub.height) + be32(sub.x) + be32(sub.y) +
            be16(sub.delayNum) + be16(sub.delayDen) +
            byteArrayOf(sub.dispose.toByte(), sub.blend.toByte())

    /**
     * Build an APNG. [defaultImage] becomes the IDAT; when [defaultIsFirstFrame]
     * it is also animation frame 0 and [frames] supplies the rest, otherwise the
     * whole of [frames] is the animation and IDAT is a still fallback.
     */
    private fun apng(
        width: Int,
        height: Int,
        defaultImage: Sub,
        frames: List<Sub>,
        defaultIsFirstFrame: Boolean,
        loops: Int = 0,
        declaredFrames: Int = -1,
    ): ByteArray {
        val out = ArrayList<Byte>()
        fun add(b: ByteArray) = b.forEach { out.add(it) }

        add(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        add(chunk("IHDR", be32(width) + be32(height) + byteArrayOf(8, 6, 0, 0, 0)))

        val animationFrames = if (defaultIsFirstFrame) 1 + frames.size else frames.size
        add(chunk("acTL", be32(if (declaredFrames >= 0) declaredFrames else animationFrames) + be32(loops)))

        var seq = 0
        if (defaultIsFirstFrame) add(chunk("fcTL", fctl(seq++, defaultImage)))
        add(chunk("IDAT", imageData(defaultImage)))
        for (f in frames) {
            add(chunk("fcTL", fctl(seq++, f)))
            add(chunk("fdAT", be32(seq++) + imageData(f)))
        }
        add(chunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    private fun solid(w: Int, h: Int, color: Int, x: Int = 0, y: Int = 0, delayNum: Int = 10, dispose: Int = 0, blend: Int = 0) =
        Sub(w, h, x, y, IntArray(w * h) { color }, delayNum = delayNum, dispose = dispose, blend = blend)

    private val red = argb(0xFF, 0xFF, 0, 0)
    private val green = argb(0xFF, 0, 0xFF, 0)
    private val blue = argb(0xFF, 0, 0, 0xFF)

    // --- tests ------------------------------------------------------------------

    @Test
    fun aDamagedLaterFrameDoesNotFailTheFramesBeforeIt() {
        // Three frames, the default image first. maxFrames stops the parse at the second
        // fcTL, so a broken checksum or a cut inside a later fdAT is never read (#114).
        val file = apng(2, 2, solid(2, 2, red), listOf(solid(2, 2, green), solid(2, 2, blue)), defaultIsFirstFrame = true)
        val badCrc = file.copyOf().also { it[it.size - 12 - 1] = (it[it.size - 12 - 1].toInt() xor 1).toByte() }
        assertEquals(2, ImageKodec.decodeAnimation(badCrc).frames.size)
        val lastFdat = file.size - 12 - 4 - 10
        val cut = file.copyOf(lastFdat)
        for (damaged in listOf(badCrc, cut)) {
            for (n in 1..2) {
                val anim = ImageKodec.decodeAnimation(damaged, maxFrames = n)
                assertEquals(n, anim.frames.size)
                assertEquals(red, anim.frames[0].bitmap[0, 0])
            }
        }
        assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(cut) }
        assertEquals(green, ImageKodec.decodeAnimation(cut, maxFrames = 2).frames[1].bitmap[0, 0])
    }

    @Test
    fun aFileWithFewerFramesThanItDeclaresGivesThoseItHas() {
        val file = apng(2, 2, solid(2, 2, red), listOf(solid(2, 2, green)), defaultIsFirstFrame = true, declaredFrames = 3)
        assertEquals(2, ImageKodec.decodeAnimation(file).frames.size)
        assertEquals(1, ImageKodec.decodeAnimation(file, maxFrames = 1).frames.size)
    }

    @Test
    fun plainPngIsASingleFrameAnimation() {
        val still = ImageKodec.encodePng(KiteBitmap(3, 2, IntArray(6) { red }))
        val anim = ImageKodec.decodeAnimation(still)
        assertEquals(1, anim.frames.size)
        assertEquals(3, anim.width)
        assertEquals(2, anim.height)
        assertEquals(1L, anim.loopCount)
        assertTrue(!anim.isAnimated)
    }

    @Test
    fun defaultImageCanBeFrameZero() {
        val bytes = apng(
            width = 2, height = 1,
            defaultImage = solid(2, 1, red),
            frames = listOf(solid(2, 1, green)),
            defaultIsFirstFrame = true,
            loops = 3,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(2, anim.frames.size)
        assertEquals(3L, anim.loopCount)
        assertEquals(red, anim.frames[0].bitmap[0, 0])
        assertEquals(green, anim.frames[1].bitmap[0, 0])
    }

    @Test
    fun defaultImageCanSitOutsideTheAnimation() {
        val bytes = apng(
            width = 2, height = 1,
            defaultImage = solid(2, 1, red),
            frames = listOf(solid(2, 1, green), solid(2, 1, blue)),
            defaultIsFirstFrame = false,
        )
        // decode() shows what a non-APNG viewer shows: the default image.
        assertEquals(red, ImageKodec.decode(bytes)[0, 0])

        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(2, anim.frames.size)
        assertEquals(green, anim.frames[0].bitmap[0, 0])
        assertEquals(blue, anim.frames[1].bitmap[0, 0])
    }

    @Test
    fun frameRectsCompositeOntoTheCanvas() {
        val bytes = apng(
            width = 2, height = 2,
            defaultImage = solid(2, 2, red),
            frames = listOf(solid(1, 1, green, x = 1, y = 1)),
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        val f1 = anim.frames[1].bitmap
        assertEquals(red, f1[0, 0])
        assertEquals(red, f1[1, 0])
        assertEquals(red, f1[0, 1])
        assertEquals(green, f1[1, 1], "only the frame rect changes")
    }

    @Test
    fun disposeBackgroundClearsOnlyThatRect() {
        val bytes = apng(
            width = 2, height = 1,
            defaultImage = solid(2, 1, red),
            frames = listOf(
                solid(1, 1, green, x = 0, y = 0, dispose = 1),   // clears its own pixel after showing
                solid(1, 1, blue, x = 1, y = 0),
            ),
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(green, anim.frames[1].bitmap[0, 0])
        // Frame 1 disposed to background, so (0,0) is transparent when frame 2 draws.
        assertEquals(0, anim.frames[2].bitmap[0, 0])
        assertEquals(blue, anim.frames[2].bitmap[1, 0])
    }

    @Test
    fun disposePreviousRestoresTheCanvas() {
        val bytes = apng(
            width = 2, height = 1,
            defaultImage = solid(2, 1, red),
            frames = listOf(
                solid(1, 1, green, x = 0, y = 0, dispose = 2),   // undo after showing
                solid(1, 1, blue, x = 1, y = 0),
            ),
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(green, anim.frames[1].bitmap[0, 0])
        assertEquals(red, anim.frames[2].bitmap[0, 0], "canvas restored to the pre-frame state")
        assertEquals(blue, anim.frames[2].bitmap[1, 0])
    }

    @Test
    fun blendSourceOverwritesAlphaInsteadOfCompositing() {
        val translucent = argb(0x80, 0, 0, 0xFF)
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(Sub(1, 1, pixels = intArrayOf(translucent), blend = 0)),
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(translucent, anim.frames[1].bitmap[0, 0], "SOURCE replaces, alpha and all")
    }

    @Test
    fun blendOverCompositesAgainstWhatIsAlreadyThere() {
        val translucent = argb(0x80, 0, 0, 0xFF)
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(Sub(1, 1, pixels = intArrayOf(translucent), blend = 1)),
            defaultIsFirstFrame = true,
        )
        val p = ImageKodec.decodeAnimation(bytes).frames[1].bitmap[0, 0]
        // Source-over of 50% blue on opaque red, worked by hand from the spec's
        // formula: alpha saturates to 255, red keeps 127/255, blue gains 128/255.
        assertEquals(0xFF, p ushr 24, "alpha")
        assertEquals(127, (p ushr 16) and 0xFF, "red")
        assertEquals(0, (p ushr 8) and 0xFF, "green")
        assertEquals(128, p and 0xFF, "blue")
    }

    @Test
    fun delaysConvertToMillisecondsAndKeepTheirRawCentiseconds() {
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = Sub(1, 1, pixels = intArrayOf(red), delayNum = 5, delayDen = 100),   // 50 ms
            frames = listOf(Sub(1, 1, pixels = intArrayOf(green), delayNum = 1, delayDen = 2)), // 500 ms
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(50, anim.frames[0].delayMillis)
        assertEquals(5, anim.frames[0].delayRawCentiseconds)
        assertEquals(500, anim.frames[1].delayMillis)
        assertEquals(550, anim.durationMillis)
    }

    @Test
    fun zeroDelayGetsTheBrowserClamp() {
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = Sub(1, 1, pixels = intArrayOf(red), delayNum = 0, delayDen = 100),
            frames = listOf(Sub(1, 1, pixels = intArrayOf(green), delayNum = 0, delayDen = 0)),
            defaultIsFirstFrame = true,
        )
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(100, anim.frames[0].delayMillis, "0 cs renders as fast as possible → 100 ms")
        assertEquals(100, anim.frames[1].delayMillis, "delay_den 0 means 100")
    }

    @Test
    fun probeAgreesWithTheAnimationDecoder() {
        val bytes = apng(
            width = 4, height = 3,
            defaultImage = solid(4, 3, red),
            frames = listOf(solid(4, 3, green), solid(4, 3, blue)),
            defaultIsFirstFrame = true,
            loops = 7,
        )
        val info = ImageKodec.probe(bytes)
        val anim = ImageKodec.decodeAnimation(bytes)
        assertEquals(anim.frames.size, info.frameCount)
        assertEquals(anim.loopCount, info.loopCount)
        assertEquals(4, info.width)
        assertEquals(3, info.height)
        assertTrue(info.isAnimated)
        assertTrue(info.hasAlpha, "colour type 6")
    }

    @Test
    fun frameLeavingTheCanvasIsLeftOut() {
        val bytes = apng(
            width = 2, height = 2,
            defaultImage = solid(2, 2, red),
            frames = listOf(solid(2, 2, green, x = 1, y = 0)),   // 2 wide at x=1 in a 2-wide canvas
            defaultIsFirstFrame = true,
        )
        assertEquals(red, ImageKodec.decodeAnimation(bytes).frames.single().bitmap[1, 0])
    }

    @Test
    fun framesAreCountedAgainstTheInputSize() {
        // Every frame keeps a full canvas, so 20 one-pixel frames on a 1024 by 1024 canvas
        // hold 80 MiB of pixels and cost about 60 bytes of input each.
        val bytes = apng(
            width = 1024, height = 1024,
            defaultImage = solid(1, 1, red),
            frames = List(20) { solid(1, 1, green) },
            defaultIsFirstFrame = false,
        )
        val e = assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(bytes) }
        assertTrue(e.message!!.contains("cannot come from"), "message should name the problem: ${e.message}")
        // Scaled frames keep little memory, but every frame still composites onto the whole canvas.
        for (side in listOf(1, 16)) {
            assertFailsWith<ImageTooLargeException> { ImageKodec.decodeAnimationDownscaledTo(bytes, side, side) }
        }
    }

    @Test
    fun frameOffsetThatOverflowsAnIntIsLeftOut() {
        // x + width wraps to a negative Int, which once slipped past the bounds check
        // and reached the canvas write.
        for ((x, y) in listOf(0x7FFFFFFF to 0, 0 to 0x7FFFFFFF)) {
            val bytes = apng(
                width = 1, height = 1,
                defaultImage = solid(1, 1, red),
                frames = listOf(solid(1, 1, green, x = x, y = y)),
                defaultIsFirstFrame = true,
            )
            assertEquals(red, ImageKodec.decodeAnimation(bytes).frames.single().bitmap[0, 0])
        }
    }

    @Test
    fun aFrameCountThatIsTooHighIsNoFault() {
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(solid(1, 1, green)),
            defaultIsFirstFrame = true,
            declaredFrames = 9,
        )
        assertEquals(listOf(red, green), ImageKodec.decodeAnimation(bytes).frames.map { it.bitmap[0, 0] })
    }

    @Test
    fun aFrameWithABadDisposeOpIsLeftOut() {
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(solid(1, 1, green, dispose = 7)),
            defaultIsFirstFrame = true,
        )
        assertEquals(red, ImageKodec.decodeAnimation(bytes).frames.single().bitmap[0, 0])
    }

    @Test
    fun stillDecodeIgnoresTheAnimationChunks() {
        val bytes = apng(
            width = 2, height = 1,
            defaultImage = solid(2, 1, red),
            frames = listOf(solid(2, 1, green)),
            defaultIsFirstFrame = false,
        )
        val bm = ImageKodec.decode(bytes)
        assertEquals(2, bm.width)
        assertEquals(red, bm[0, 0])
        assertEquals(red, bm[1, 0])
    }

    @Test
    fun cancellationStopsBetweenFrames() {
        class Abort : RuntimeException()
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(solid(1, 1, green), solid(1, 1, blue)),
            defaultIsFirstFrame = true,
        )
        var calls = 0
        assertFailsWith<Abort> {
            ImageKodec.decodeAnimation(bytes) {
                calls++
                throw Abort()
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun maxFramesGivesTheFirstFrameOfTheAnimationNotTheDefaultImage() {
        val bytes = apng(
            width = 1, height = 1,
            defaultImage = solid(1, 1, red),
            frames = listOf(solid(1, 1, green), solid(1, 1, blue)),
            defaultIsFirstFrame = false,
            loops = 3,
        )
        val first = ImageKodec.decodeAnimation(bytes, maxFrames = 1)
        assertEquals(1, first.frames.size)
        assertEquals(green, first.frames[0].bitmap[0, 0])
        assertEquals(3L, first.loopCount)
        assertEquals(red, ImageKodec.decode(bytes)[0, 0])
        assertEquals(2, ImageKodec.decodeAnimation(bytes, maxFrames = 2).frames.size)
    }

    /** A still needs none of the animation chunks, so a fault in one does not fail it, as in a reader without APNG (#281). */
    @Test
    fun aDamagedAnimationChunkDoesNotFailTheStill() {
        val still = solid(4, 4, red)
        val head = PNG_SIGNATURE + pngHeader(4, 4, 8, 6)
        val image = chunk("IDAT", imageData(still))
        val end = chunk("IEND", ByteArray(0))
        val fdat = chunk("fdAT", be32(2) + imageData(solid(4, 4, green)))
        val control = chunk("fcTL", fctl(0, still))
        fun spoilt(c: ByteArray) = c.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val files = listOf(
            "a bad checksum in fdAT" to head + chunk("acTL", be32(2) + be32(0)) + control + image + chunk("fcTL", fctl(1, still)) + spoilt(fdat) + end,
            "a bad checksum in fcTL" to head + chunk("acTL", be32(2) + be32(0)) + spoilt(control) + image + chunk("fcTL", fctl(1, still)) + fdat + end,
            "a bad checksum in acTL" to head + spoilt(chunk("acTL", be32(2) + be32(0))) + control + image + end,
            "no frames" to head + chunk("acTL", be32(0) + be32(0)) + image + end,
            "a short acTL" to head + chunk("acTL", ByteArray(1)) + image + end,
            "a short fcTL" to head + chunk("acTL", be32(1) + be32(0)) + chunk("fcTL", ByteArray(3)) + image + end,
            "a short fdAT" to head + chunk("acTL", be32(2) + be32(0)) + control + image + chunk("fcTL", fctl(1, still)) + chunk("fdAT", ByteArray(2)) + end,
        )
        for ((name, data) in files) {
            assertContentEquals(still.pixels, ImageKodec.decode(data).argb, name)
            assertContentEquals(still.pixels, ImageKodec.decode16(data).toBitmap().argb, "$name at 16 bits")
            assertTrue(ImageKodec.probe(data).isDecodable, name)
        }
        assertEquals(1, ImageKodec.probe(files.first { it.first == "a short acTL" }.second).frameCount)
    }

    /**
     * What the APNG specification asks of a decoder that meets an error: drop the frames from there
     * on, and fall back to the static image when none is left (#284).
     */
    @Test
    fun aFaultInTheAnimationEndsItAndKeepsTheFramesBefore() {
        val a = solid(4, 4, red)
        val b = solid(4, 4, green)
        val head = PNG_SIGNATURE + pngHeader(4, 4, 8, 6)
        fun actl(n: Int) = chunk("acTL", be32(n) + be32(5))
        val image = chunk("IDAT", imageData(a))
        val end = chunk("IEND", ByteArray(0))
        fun second(s: Sub = b, data: ByteArray = imageData(s)) = chunk("fcTL", fctl(1, s)) + chunk("fdAT", be32(2) + data)
        val first = chunk("fcTL", fctl(0, a))
        fun spoilt(c: ByteArray) = c.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        fun check(name: String, data: ByteArray, vararg frames: Sub, loops: Long = 5) {
            assertContentEquals(a.pixels, ImageKodec.decode(data).argb, name)
            val animation = ImageKodec.decodeAnimation(data)
            assertEquals(frames.size, animation.frames.size, name)
            for ((i, f) in frames.withIndex()) assertContentEquals(f.pixels, animation.frames[i].bitmap.argb, "$name, frame $i")
            assertEquals(loops, animation.loopCount, name)
            var handed = 0
            ImageKodec.decodeAnimationFrames(data) { assertContentEquals(frames[handed++].pixels, it.bitmap.argb, "$name, frame handed out") }
            assertEquals(frames.size, handed, name)
            assertEquals(frames.size, ImageKodec.decodeAnimationDownscaledTo(data, 2, 2).frames.size, name)
        }
        check("whole", head + actl(2) + first + image + second() + end, a, b)
        check("acTL after the first fcTL", head + first + actl(2) + image + second() + end, a, b)
        // The three files of the issue.
        val wide = Sub(9, 4, pixels = IntArray(36) { green })
        check("a rectangle outside the canvas", head + actl(2) + first + image + second(wide) + end, a)
        check("more frames than declared", head + actl(1) + first + image + second() + end, a)
        check("fewer frames than declared", head + actl(3) + first + image + second() + end, a, b)
        // Every other fault of the three chunks.
        check("a dispose operation of 7", head + actl(2) + first + image + second(solid(4, 4, green, dispose = 7)) + end, a)
        check("a blend operation of 2", head + actl(2) + first + image + second(solid(4, 4, green, blend = 2)) + end, a)
        check("an empty rectangle", head + actl(2) + first + image + second(Sub(0, 4, pixels = IntArray(0)), imageData(b)) + end, a)
        check("a short fcTL", head + actl(2) + first + image + chunk("fcTL", ByteArray(5)) + end, a)
        check("a bad checksum in fcTL", head + actl(2) + first + image + spoilt(chunk("fcTL", fctl(1, b))) + end, a)
        check("a bad checksum in fdAT", head + actl(2) + first + image + chunk("fcTL", fctl(1, b)) + spoilt(chunk("fdAT", be32(2) + imageData(b))) + end, a)
        check("a short fdAT", head + actl(2) + first + image + chunk("fcTL", fctl(1, b)) + chunk("fdAT", ByteArray(3)) + end, a)
        check("fdAT without fcTL", head + actl(2) + first + image + chunk("fdAT", be32(1) + imageData(b)) + end, a)
        check("frame data that does not inflate", head + actl(2) + first + image + second(data = byteArrayOf(1, 2, 3)) + end, a)
        check("frame data of another size", head + actl(3) + first + image + second(data = imageData(solid(2, 2, green))) + second() + end, a)
        // The frames after a fault stay out, whole as they are.
        check("a good frame after the fault", head + actl(3) + first + image + second(wide) + second() + end, a)

        // With no frame before the fault, the static image is left, played once.
        check("no frames declared", head + actl(0) + first + image + second() + end, a, loops = 1)
        check("a short acTL", head + chunk("acTL", ByteArray(4)) + first + image + second() + end, a, loops = 1)
        check("a bad checksum in acTL", head + spoilt(actl(2)) + first + image + second() + end, a, loops = 1)
        check("a first fcTL outside the canvas", head + actl(2) + chunk("fcTL", fctl(0, wide)) + image + second() + end, a, loops = 1)
        check("a first fcTL smaller than the canvas", head + actl(2) + chunk("fcTL", fctl(0, solid(2, 2, red))) + image + second() + end, a, loops = 1)
        check("a first frame apart from the image that is damaged", head + actl(2) + image + second(data = byteArrayOf(9)) + second() + end, a, loops = 1)

        // A fault of the image itself still fails both.
        for (bad in listOf(head + actl(2) + first + spoilt(image) + second() + end, head + actl(2) + first + chunk("IDAT", byteArrayOf(1)) + second() + end)) {
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(bad) }
            assertFailsWith<ImageDecodeException> { ImageKodec.decodeAnimation(bad) }
        }
    }
}
