package io.github.yuroyami.imagekodec.codec.jxl

import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.JxlEncodeOptions
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteBitmap16
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.codec.MetadataIo
import io.github.yuroyami.imagekodec.internal.color.IccForward

/**
 * The samples of one picture to encode: [colors] colour planes (gray, or red, green and blue, or
 * C, M and Y), then black when [black] is set, then alpha when [alpha] is set, each of [w] by [h]
 * samples of [bits] bits.
 */
internal class JxlEncPicture(
    val w: Int, val h: Int, val bits: Int, val colors: Int, val alpha: Boolean, val planes: Array<IntArray>, val black: Boolean = false,
) {
    companion object {
        fun of(bitmap: KiteBitmap, keepAlpha: Boolean = bitmap.hasTransparency(), allowGray: Boolean = true): JxlEncPicture {
            val argb = bitmap.argb
            val gray = allowGray && argb.all { p -> ((p ushr 16) and 0xFF) == (p and 0xFF) && ((p ushr 8) and 0xFF) == (p and 0xFF) }
            val colors = if (gray) 1 else 3
            val planes = Array(colors + if (keepAlpha) 1 else 0) { IntArray(argb.size) }
            for (i in argb.indices) {
                val p = argb[i]
                if (gray) {
                    planes[0][i] = p and 0xFF
                } else {
                    planes[0][i] = (p ushr 16) and 0xFF
                    planes[1][i] = (p ushr 8) and 0xFF
                    planes[2][i] = p and 0xFF
                }
                if (keepAlpha) planes[colors][i] = p ushr 24
            }
            return JxlEncPicture(bitmap.width, bitmap.height, 8, colors, keepAlpha, planes)
        }

        /** With [narrowGray], red, green and blue that are equal in every pixel become one gray plane. */
        fun of(bitmap: KiteBitmap16, narrowGray: Boolean = false): JxlEncPicture {
            val n = bitmap.width * bitmap.height
            val ch = bitmap.channels
            val s = bitmap.samples
            val gray = ch <= 2 || (narrowGray && (0 until n).all { s[it * ch] == s[it * ch + 1] && s[it * ch] == s[it * ch + 2] })
            val colors = if (gray) 1 else 3
            // Alpha is the bitmap's last channel, whatever the count of the colours before it.
            val planes = Array(colors + if (bitmap.hasAlpha) 1 else 0) { c ->
                val from = if (c == colors) ch - 1 else c
                IntArray(n) { s[it * ch + from].toInt() and 0xFFFF }
            }
            return JxlEncPicture(bitmap.width, bitmap.height, 16, colors, bitmap.hasAlpha, planes)
        }
    }
}

/**
 * Writes JPEG XL (ISO/IEC 18181-1 and -2) from the encoder's own design: Modular for lossless
 * pictures and for alpha, VarDCT in XYB for lossy colour, and frames with durations for
 * animations. It reuses the decoder's definitions of what both sides share.
 */
internal object JxlEncoder {

    /** The largest side a frame may have, which keeps every count below the decoder's ceilings. */
    private const val MAX_SIDE = 1 shl 18

    fun encode(bitmap: KiteBitmap, options: JxlEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray =
        encodePicture(JxlEncPicture.of(bitmap), options, described(metadata), cancel)

    fun encode16(bitmap: KiteBitmap16, options: JxlEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray =
        described(metadata).let { m ->
            encodePicture(JxlEncPicture.of(bitmap, narrowGray = isGray(m.icc)), options, m, cancel)
        }

    /** The colour space of the samples a profile describes, from its header (ICC.1 7.2.6). */
    private fun profileSpace(icc: ByteArray): String = if (icc.size < 20) "" else icc.decodeToString(16, 20)

    private fun isGray(icc: ByteArray?): Boolean = icc != null && profileSpace(icc) == "GRAY"

    /**
     * [metadata] without a profile of another space than gray or RGB. A CMYK photo decodes to sRGB,
     * so the profile of its ink says nothing of the pixels.
     */
    private fun described(metadata: ImageMetadata): ImageMetadata {
        val space = profileSpace(metadata.icc ?: return metadata)
        if (space == "GRAY" || space == "RGB ") return metadata
        return ImageMetadata(exif = metadata.exif, xmp = metadata.xmp)
    }

    /**
     * A lossless CMYK file (#189): [ink] holds cyan, magenta, yellow and black of each pixel at
     * [bits] bits, from no ink (0) to full, and [alpha] one straight sample a pixel when given.
     * [icc] is the CMYK profile the colour encoding must carry (18181-1 A.4). JPEG XL stores ink as
     * libjxl does, 1 for none and 0 for full (its CMS reads a sample v as 100 - 100 v percent of
     * ink), so each sample is stored inverted: C, M and Y as the colour channels, K as a kBlack
     * extra channel. [checkProfile] false lets a test write a file of another profile, which a
     * decoder must refuse.
     */
    fun encodeCmyk(
        width: Int, height: Int, bits: Int, ink: IntArray, alpha: IntArray?, icc: ByteArray,
        options: JxlEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?, checkProfile: Boolean = true,
    ): ByteArray {
        require(bits == 8 || bits == 16) { "JPEG XL CMYK of $bits bits" }
        require(!checkProfile || (icc.size >= 128 && icc.decodeToString(16, 20) == "CMYK")) { "JPEG XL CMYK needs a CMYK profile" }
        require(options.lossless) { "JPEG XL CMYK is written lossless" }
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE) { "JPEG XL: ${width}x$height" }
        val n = width * height
        require(ink.size.toLong() == n * 4L) { "${ink.size} ink samples for $width by $height pixels" }
        require(alpha == null || alpha.size == n) { "${alpha?.size} alpha samples for $width by $height pixels" }
        val max = (1 shl bits) - 1
        val planes = Array(4 + if (alpha != null) 1 else 0) { c ->
            if (c == 4) alpha!!.copyOf() else IntArray(n) { max - ink[it * 4 + c] }
        }
        val picture = JxlEncPicture(width, height, bits, 3, alpha != null, planes, black = true)
        val withIcc = ImageMetadata(exif = metadata.exif, xmp = metadata.xmp, icc = icc)
        return encodePicture(picture, options, withIcc, cancel)
    }

    fun encode(animation: KiteAnimation, options: JxlEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray {
        for (f in animation.frames) {
            require(f.bitmap.width == animation.width && f.bitmap.height == animation.height) {
                "JPEG XL: frame of ${f.bitmap.width}x${f.bitmap.height} on a canvas of ${animation.width}x${animation.height}"
            }
            require(f.delayMillis >= 0) { "JPEG XL: frame delay ${f.delayMillis} ms is negative" }
        }
        require(animation.loopCount <= 0xFFFFFFFFL) { "JPEG XL: play count ${animation.loopCount} does not fit 32 bits" }
        // Every frame shares one header, so alpha and colour are decided over all of them.
        val alpha = animation.frames.any { it.bitmap.hasTransparency() }
        val gray = animation.frames.all { fr -> fr.bitmap.argb.all { p -> ((p ushr 16) and 0xFF) == (p and 0xFF) && ((p ushr 8) and 0xFF) == (p and 0xFF) } }
        // A frame of no ticks is a layer that a decoder composes and never shows (18181-1 C.2), so a
        // frame of 0 ms, as fast as possible, gets the shortest time a shown frame can have.
        val durations = LongArray(animation.frames.size) { maxOf(1L, animation.frames[it].delayMillis.toLong()) }
        return encodePictures(durations.size, durations, animation.loopCount, options, described(metadata), cancel) {
            JxlEncPicture.of(animation.frames[it].bitmap, alpha, gray)
        }
    }

    private fun encodePicture(picture: JxlEncPicture, options: JxlEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray =
        encodePictures(1, null, 0, options, metadata, cancel) { picture }

    /**
     * Encodes [count] pictures as one still (no [durations]) or as an animation in ticks of one
     * millisecond. [pictureAt] is asked for each in turn, and only the one before is kept, so an
     * animation takes no more room the more frames it has (#309). A frame that differs from the
     * one before only inside a rectangle is coded as that rectangle over the frame before.
     */
    private fun encodePictures(
        count: Int,
        durations: LongArray?,
        loops: Long,
        options: JxlEncodeOptions,
        metadata: ImageMetadata,
        cancel: (() -> Unit)?,
        pictureAt: (Int) -> JxlEncPicture,
    ): ByteArray {
        var picture = pictureAt(0)
        require(picture.w <= MAX_SIDE && picture.h <= MAX_SIDE) { "JPEG XL: ${picture.w}x${picture.h} passes the encoder's side limit of $MAX_SIDE" }
        val lossless = options.lossless
        val icc = metadata.icc
        val grayProfile = isGray(icc)
        require(!grayProfile || picture.colors == 1) { "JPEG XL: a gray ICC profile cannot describe a picture with colour" }
        val tag = metadata.exif?.let(MetadataIo::orientation)
        val image = JxlEncImage(
            width = picture.w,
            height = picture.h,
            bits = picture.bits,
            // A profile's colour space has as many channels as the samples beside it need, and a lossy
            // file has three of XYB whatever this says.
            gray = picture.colors == 1 && if (icc == null) lossless else grayProfile,
            alpha = picture.alpha,
            xyb = !lossless,
            animation = if (durations != null) intArrayOf(1000, 1) else null,
            loops = loops,
            icc = icc,
            black = picture.black,
            toLinear = if (lossless || icc == null) null else requireNotNull(IccForward.of(icc, JxlEncMath::pow)) {
                "JPEG XL: a lossy file holds absolute colour, and the ICC profile that gives it cannot be read"
            },
            orientation = options.orientation ?: tag?.let(Orientation::fromExif) ?: Orientation.Normal,
        )
        val bw = JxlBitWriter(1 shl 16)
        JxlEncHeaders.writeImageHeader(bw, image)
        var previous: JxlEncPicture? = null
        for (index in 0 until count) {
            cancel?.invoke()
            if (index > 0) picture = pictureAt(index)
            val isLast = index == count - 1
            val duration = durations?.get(index) ?: 0L
            // In an animation each frame is kept, so the next may cover only what changed.
            val save = if (durations != null && !isLast) 1 else 0
            var rect = intArrayOf(0, 0, picture.w, picture.h)
            if (previous != null) rect = changedRect(previous, picture) ?: intArrayOf(0, 0, 1, 1)
            val cropped = rect[0] != 0 || rect[1] != 0 || rect[2] != picture.w || rect[3] != picture.h
            val part = if (cropped) crop(picture, rect) else picture
            val frame = JxlEncFrame(
                modular = lossless,
                x0 = rect[0],
                y0 = rect[1],
                cropWidth = if (cropped) rect[2] else 0,
                cropHeight = if (cropped) rect[3] else 0,
                source = 1,
                duration = duration,
                isLast = isLast,
                saveAsReference = save,
            )
            if (lossless) writeModularFrame(bw, image, frame, part, options.effort, cancel)
            else JxlVarDctEncoder.writeFrame(bw, image, frame, part, options, cancel)
            previous = picture
        }
        val codestream = bw.toByteArray()
        // Readers of the EXIF block alone must not turn the picture another way than the header does.
        val exif = metadata.exif?.let { if (tag == null) it else MetadataIo.withOrientation(it, image.orientation.exifValue) }
        val xmp = metadata.xmp?.encodeToByteArray()
        if (exif == null && xmp == null && !options.container) return codestream
        return JxlEncHeaders.container(codestream, exif, xmp)
    }

    /** The smallest rectangle (x, y, width, height) outside which [b] equals [a], or null when they are equal. */
    private fun changedRect(a: JxlEncPicture, b: JxlEncPicture): IntArray? {
        val w = a.w
        var x0 = w
        var y0 = a.h
        var x1 = -1
        var y1 = -1
        for (y in 0 until a.h) {
            for (x in 0 until w) {
                val i = y * w + x
                var same = true
                for (c in a.planes.indices) if (a.planes[c][i] != b.planes[c][i]) {
                    same = false
                    break
                }
                if (same) continue
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                y1 = y
            }
        }
        if (x1 < 0) return null
        return intArrayOf(x0, y0, x1 - x0 + 1, y1 - y0 + 1)
    }

    private fun crop(p: JxlEncPicture, r: IntArray): JxlEncPicture {
        val planes = Array(p.planes.size) { c ->
            val out = IntArray(r[2] * r[3])
            for (y in 0 until r[3]) p.planes[c].copyInto(out, y * r[2], (r[1] + y) * p.w + r[0], (r[1] + y) * p.w + r[0] + r[2])
            out
        }
        return JxlEncPicture(r[2], r[3], p.bits, p.colors, p.alpha, planes)
    }

    /** The dimensions a decoder computes for a frame of [w] by [h]. */
    fun frameDim(w: Int, h: Int, modular: Boolean, groupSizeShift: Int = 1) = JxlFrameDim(w, h, groupSizeShift, 0, 0, modular, 1)

    /** Writes one lossless Modular frame of [picture]: its header, table of contents and sections. */
    private fun writeModularFrame(bw: JxlBitWriter, image: JxlEncImage, frame: JxlEncFrame, picture: JxlEncPicture, effort: Int, cancel: (() -> Unit)?) {
        JxlEncHeaders.writeFrameHeader(bw, image, frame)
        val dim = frameDim(picture.w, picture.h, true)
        val sections = modularSections(dim, picture, image.gray, effort, cancel)
        JxlEncHeaders.writeSections(bw, sections)
    }

    private fun modularSections(dim: JxlFrameDim, p: JxlEncPicture, gray: Boolean, effort: Int, cancel: (() -> Unit)?): List<ByteArray> {
        // The frame keeps one colour channel for a gray image and three otherwise.
        val colorPlanes = if (gray) 1 else 3
        val src = ArrayList<IntArray>()
        for (c in 0 until colorPlanes) src.add(p.planes[if (p.colors == 1) 0 else c])
        if (p.black) src.add(p.planes[p.colors])
        if (p.alpha) src.add(p.planes[p.colors + if (p.black) 1 else 0])
        val candidates = JxlModularTransforms.candidates(src, p.w, p.h, colorPlanes, p.bits, effort)
        var best: List<ByteArray>? = null
        for (cand in candidates) {
            cancel?.invoke()
            val sections = layoutModular(dim, cand, effort, cancel)
            if (best == null || sections.sumOf { it.size } < best.sumOf { it.size }) best = sections
        }
        return best!!
    }

    /** The sections of a Modular frame whose channels, after their transforms, are [t]. */
    private fun layoutModular(dim: JxlFrameDim, t: JxlModularTransforms.Result, effort: Int, cancel: (() -> Unit)?): List<ByteArray> {
        val asm = JxlFrameAssembler(dim, effort)
        val lfQuant = JxlBitWriter(1)
        lfQuant.bool(true)
        asm.global.add(lfQuant)
        asm.global.add(JxlFrameAssembler.TreeMarker)
        val channels = t.channels
        var codedEnd = channels.size
        for (i in channels.indices) {
            if (i >= t.metaChannels && (channels[i].w > dim.groupDim || channels[i].h > dim.groupDim)) {
                codedEnd = i
                break
            }
        }
        asm.global.add(JxlModStream(0, channels, t.transforms, codedEnd))
        addGroupStreams(asm, dim, channels, codedEnd)
        return asm.finish(cancel)
    }

    /** Adds to each group's section the parts of [channels] from [begin] on that lie in the group. */
    fun addGroupStreams(asm: JxlFrameAssembler, dim: JxlFrameDim, channels: List<JxlEncChannel>, begin: Int) {
        if (begin >= channels.size) return
        val size = dim.groupDim
        for (g in 0 until dim.numGroups) {
            val gx = (g % dim.xsizeGroups) * size
            val gy = (g / dim.xsizeGroups) * size
            val part = ArrayList<JxlEncChannel>()
            for (c in begin until channels.size) {
                val fc = channels[c]
                val rx = gx shr fc.hshift
                val ry = gy shr fc.vshift
                val rw = minOf(size shr fc.hshift, fc.w - rx)
                val rh = minOf(size shr fc.vshift, fc.h - ry)
                if (rw <= 0 || rh <= 0) continue
                part.add(fc.part(rx, ry, rw, rh))
            }
            if (part.isNotEmpty()) asm.group(g).add(JxlModStream(asm.passGroupStream(g), part))
        }
    }
}
