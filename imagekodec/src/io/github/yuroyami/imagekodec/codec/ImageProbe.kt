package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.ImageFormat
import io.github.yuroyami.imagekodec.ImageInfo
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.codec.avif.AvifDecoder
import io.github.yuroyami.imagekodec.codec.jxl.JxlDecoder
import io.github.yuroyami.imagekodec.codec.jxr.JxrDecoder
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.ByteReader

/**
 * Header-only inspection: dimensions, depth, alpha, frame count and orientation
 * without decoding a single pixel. Backs `ImageKodec.probe`.
 *
 * Each format gets the cheapest walk that still gives an exact answer:
 *
 *  - PNG/APNG: IHDR, plus the chunk walk up to the first data chunk for `tRNS`
 *    and `acTL` (frame count and loop count live there), and on to the `eXIf` chunk
 *  - JPEG: marker walk to the first SOF, plus the APP1 EXIF orientation
 *  - GIF: logical screen descriptor, then the block walk counting image
 *    descriptors: sub-block payloads are skipped, never LZW-decoded
 *  - JPEG 2000: main and tile-part marker headers, with packet bytes skipped
 *  - BMP/TIFF/WebP: fixed header fields (and, for WebP, the ANMF count and the `EXIF` chunk)
 *  - AVIF: the boxes of the file and the AV1 headers of what it shows, with no tile decoded
 *  - JPEG XL: the image header, the ICC profile and each frame's header and table of contents
 *  - JPEG XR: the file directory and the codestream's image and plane headers
 *
 * [ImageInfo.isDecodable] mirrors the decoders' feature refusals, so a Coil-style
 * "should I claim this file?" question is one call rather than a hand-rolled
 * header sniff per format. It answers about features, not about integrity: a
 * truncated or corrupt file whose headers declare supported features can still
 * probe as decodable and then fail during decoding.
 */
internal object ImageProbe {

    fun probe(data: ByteArray): ImageInfo = when (ImageFormat.sniff(data)) {
        ImageFormat.PNG -> png(data)
        ImageFormat.JPEG -> jpeg(data).also { info ->
            // The EXIF thumbnail's size, from its own frame header (#150).
            jpegThumbnail(data)?.let { t ->
                val size = try {
                    jpeg(t)
                } catch (_: ImageDecodeException) {
                    null
                }
                if (size != null) {
                    info.thumbnailWidth = size.width
                    info.thumbnailHeight = size.height
                }
            }
        }
        ImageFormat.GIF -> gif(data)
        ImageFormat.BMP -> bmp(data)
        ImageFormat.TIFF -> tiff(data)
        ImageFormat.JP2 -> jp2(data)
        ImageFormat.WEBP -> webp(data)
        ImageFormat.AVIF, ImageFormat.HEIC -> AvifDecoder.probe(data)
        ImageFormat.JXL -> JxlDecoder.probe(data)
        ImageFormat.JXR -> JxrDecoder.probe(data)
        null -> throw ImageDecodeException(
            "unrecognised image format (${data.size} bytes)",
        )
    }

    /**
     * The orientation of the EXIF block that `readMetadata` gives for the same file, read as
     * `ImageMetadata.upright` reads it, so that a copied block can always be set upright (#213).
     */
    private fun orientation(data: ByteArray, exif: IntRange?): Orientation =
        Orientation.fromExif(exif?.let { MetadataIo.orientation(data, it) } ?: 1)

    // --- PNG --------------------------------------------------------------------

    private fun png(data: ByteArray): ImageInfo {
        val r = ByteReader(data, pos = 8)

        var width = 0
        var height = 0
        var depth = 8
        var colorType = 0
        var hasTrns = false
        var paletteEntries = 0
        var frames = 1
        var loops = 1L
        var sawIhdr = false
        var cgbi = false
        var limit: String? = null
        val color = ColorChunks.Png()

        walk@ while (r.remaining >= 8) {
            val len = r.u32be()
            if (len > Int.MAX_VALUE.toLong()) throw ImageDecodeException("PNG: absurd chunk length $len")
            val type = r.bytes(4).decodeToString()
            val n = len.toInt()
            when (type) {
                "CgBI" -> { cgbi = true; r.skip(minOf(n, r.remaining)) }
                "IHDR" -> {
                    if (n != 13) throw ImageDecodeException("PNG: IHDR length $n")
                    val h = ByteReader(r.bytes(13))
                    val w = h.u32be()
                    val hh = h.u32be()
                    PngDecoder.checkDimensions(w, hh)
                    limit = PngDecoder.sizeLimit(w, hh)
                    width = w.toInt()
                    height = hh.toInt()
                    depth = h.u8()
                    colorType = h.u8()
                    sawIhdr = true
                }
                "PLTE" -> { paletteEntries = n / 3; r.skip(minOf(n, r.remaining)) }
                "tRNS" -> { hasTrns = hasTrns || PngDecoder.trnsFits(colorType, n, paletteEntries); r.skip(minOf(n, r.remaining)) }
                // One of another length is not an acTL, and the file is a still (#281).
                "acTL" -> if (n != 8) r.skip(minOf(n, r.remaining)) else {
                    val a = ByteReader(r.bytes(n))
                    frames = a.u32be().toInt()
                    // Preserve the complete APNG play field, including compatibility counts.
                    loops = a.u32be()
                }
                // Pixel data begins: everything we care about is legally before it.
                "IDAT", "fdAT", "IEND" -> break@walk
                // Read in place: a copy of the chunk would be as large as the profile (#269).
                "iCCP" -> {
                    if (n > r.remaining) break@walk
                    color.takeIccp(data, r.pos, r.pos + n)
                    r.skip(n)
                }
                "sRGB", "gAMA", "cHRM", "cICP", "cLLi", "mDCv" -> {
                    if (n > r.remaining) break@walk
                    color.take(type, r.bytes(n))
                }
                else -> r.skip(minOf(n, r.remaining))
            }
            if (r.remaining < 4) break@walk
            r.skip(4)   // CRC; probing does not verify (the decoder does)
        }

        if (!sawIhdr) throw ImageDecodeException("PNG: no IHDR")
        if (frames < 1) {
            frames = 1
            loops = 1
        }
        val channels = PngDecoder.channelsOf(colorType, depth)
        val reason = when {
            limit != null -> limit
            cgbi && (colorType == 2 || colorType == 6) && depth != 8 -> "PNG: a CgBI file of $depth-bit colour (Xcode writes 8 bits only)"
            else -> PngDecoder.budgetRefusal(width, height, depth * channels, data.size)
        }

        return ImageInfo(
            format = ImageFormat.PNG,
            width = width,
            height = height,
            bitDepth = depth,
            hasAlpha = colorType == 4 || colorType == 6 || hasTrns,
            frameCount = frames,
            loopCount = loops,
            orientation = orientation(data, MetadataIo.pngExif(data)),
            isDecodable = reason == null,
            unsupportedReason = reason,
            colorProfile = color.profile(),
        ).also { it.colorChannels = if (colorType == 0 || colorType == 4) 1 else 3 }
    }

    // --- JPEG -------------------------------------------------------------------

    /** The JPEG thumbnail in the EXIF block of the JPEG [data], or null. */
    fun jpegThumbnail(data: ByteArray): ByteArray? = MetadataIo.jpegExif(data)?.let { Exif.thumbnailFromTiff(it) }

    private val LOSSLESS_SOF = intArrayOf(0xC3, 0xC7, 0xCB, 0xCF)

    internal fun jpeg(data: ByteArray): ImageInfo {
        val r = ByteReader(data, pos = 2)
        // A hierarchical image's DHP segment gives its full size; its first frame may be smaller.
        var hierarchy: ByteArray? = null
        while (true) {
            // Stray bytes and stuffed zeros before a marker are passed over, as the decoder passes them.
            if (r.u8() != 0xFF) continue
            var marker = r.u8()
            while (marker == 0xFF) marker = r.u8()

            when (marker) {
                0x00, 0x01, in 0xD0..0xD8 -> continue                     // standalone, no segment
                0xD9, 0xDA -> throw ImageDecodeException("JPEG: no frame header before the scan")
            }

            val len = r.u16be()
            if (len < 2) throw ImageDecodeException("JPEG: segment length $len")
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (!isSof && marker != 0xDE) {
                r.skip(len - 2)
                continue
            }
            val payload = r.bytes(len - 2)
            if (marker == 0xDE) {
                hierarchy = payload
                continue
            }

            val f = ByteReader(hierarchy ?: payload)
            val precision = f.u8()
            val height = f.u16be()
            val width = f.u16be()
            val components = f.u8()
            // Each component: its id, its sampling factors, its quantization table.
            val factors = IntArray(components) {
                f.u8()
                f.u8().also { f.u8() }
            }
            val unsupported = JpegDecoder.unsupportedFrame(marker, precision, height, factors)
            // Such a height stands after the first scan, so the headers have no size to give.
            if (height == 0 && unsupported != null) throw UnsupportedImageException("$unsupported is not supported")
            if (width == 0) throw ImageDecodeException("JPEG: zero width")
            if (marker in LOSSLESS_SOF && precision !in 2..16) throw ImageDecodeException("JPEG: bad lossless precision $precision")
            val why = unsupported ?: Budget.refusal("JPEG", width, height, data.size)

            return ImageInfo(
                format = ImageFormat.JPEG,
                width = width,
                height = height,
                bitDepth = precision,
                // JPEG has no alpha channel. CMYK/YCCK carry a fourth ink, not alpha.
                hasAlpha = false,
                frameCount = 1,
                loopCount = 1,
                orientation = Exif.orientationFromJpeg(data) ?: Orientation.Normal,
                isDecodable = why == null,
                unsupportedReason = why,
                colorProfile = ColorChunks.profile(ColorChunks.jpegIcc(data)),
            ).also { it.colorChannels = components }
        }
    }

    // --- GIF --------------------------------------------------------------------

    /** How many frames of the GIF [data], from the first one, decode within [cap] pixels of work. */
    fun gifFramesWithin(data: ByteArray, cap: Long): Int {
        var work = 0L
        var fit = 0
        gif(data) { pixels ->
            work += pixels
            if (work <= cap) fit++
        }
        return fit
    }

    /** [onFrame] gets the work of each frame in turn, as [GifDecoder.frameWork] counts it. */
    private fun gif(data: ByteArray, onFrame: ((Long) -> Unit)? = null): ImageInfo {
        var icc: ByteArray? = null
        val r = ByteReader(data, pos = 6)
        var width = r.u16le()
        var height = r.u16le()
        val packed = r.u8()
        r.skip(2)
        if (packed and 0x80 != 0) r.skip(3 shl ((packed and 0x07) + 1))

        var frames = 0
        var loops = 1L
        var alpha = false
        var firstFrame: String? = null

        // The part of the screen that is clear before the next frame: all of it at first, later what a
        // disposal cleared. A frame that leaves some of it uncovered, or draws over it with a
        // transparent index, shows clear pixels (#239). A transparent index over an opaque screen
        // shows the frame before, so it declares nothing.
        var screen = GifArea(0, 0, width, height)
        var clear = screen
        var disposal = 0
        var transparentIndex = false

        try {
            walk@ while (r.remaining > 0) {
                when (r.u8()) {
                    0x2C -> {                                    // image descriptor
                        val left = r.u16le()
                        val top = r.u16le()
                        val right = left + r.u16le()
                        val bottom = top + r.u16le()
                        if (frames == 0 && screen.isEmpty) {     // no size: the decoder takes the first frame's edge
                            if (width == 0) width = right
                            if (height == 0) height = bottom
                            screen = GifArea(0, 0, width, height)
                            clear = screen
                        }
                        // A later frame that is refused still leaves a decode of the first one.
                        if (frames == 0) firstFrame = GifDecoder.frameRefusal(right - left, bottom - top, data.size)
                        val frame = GifArea(left, top, right, bottom).within(screen)
                        if (!clear.isEmpty && (transparentIndex || !frame.covers(clear))) alpha = true
                        clear = when (disposal) {
                            2 -> frame
                            3 -> clear
                            else -> GifArea(0, 0, 0, 0)
                        }
                        disposal = 0
                        transparentIndex = false
                        val fPacked = r.u8()
                        if (fPacked and 0x80 != 0) r.skip(3 shl ((fPacked and 0x07) + 1))
                        r.skip(1)                                // LZW minimum code size
                        skipSubBlocks(r)                         // compressed data, never decoded
                        frames++
                        onFrame?.invoke(GifDecoder.frameWork(width, height, right - left, bottom - top))
                    }
                    0x21 -> {                                    // extension
                        val label = r.u8()
                        if (label == 0xF9) {                     // graphic control
                            val size = r.u8()
                            if (size >= 1) {
                                val flags = r.u8()
                                transparentIndex = flags and 0x01 != 0
                                disposal = (flags ushr 2) and 0x07
                                r.skip(size - 1)
                            }
                            skipSubBlocks(r)
                        } else if (label == 0xFF) {              // application
                            GifLooping.readApplication(r, if (icc == null) { data -> icc = data } else null)?.let { loops = it }
                        } else {
                            skipSubBlocks(r)
                        }
                    }
                    0x3B -> break@walk                           // trailer
                    else -> break@walk                           // junk: stop, report what we have
                }
            }
        } catch (e: ImageDecodeException) {
            // The data ends inside a header. The frames before it decode, so they count (#300).
            if (frames == 0) throw e
        }

        if (width == 0 || height == 0) throw ImageDecodeException("GIF: zero dimension ${width}x$height")
        val reason = Budget.refusal("GIF", width, height, data.size) ?: firstFrame

        return ImageInfo(
            format = ImageFormat.GIF,
            width = width,
            height = height,
            bitDepth = 8,
            hasAlpha = alpha,
            frameCount = maxOf(1, frames),
            loopCount = loops,
            orientation = Orientation.Normal,
            // [GifDecoder] implements every GIF87a/89a feature and throws no
            // UnsupportedImageException, so a header read can rule out nothing but
            // the size. A malformed file still fails at decode.
            isDecodable = reason == null,
            unsupportedReason = reason,
            colorProfile = ColorChunks.profile(icc),
        ).also { it.colorChannels = 3 }
    }

    /** A rectangle of a GIF's screen, [right] and [bottom] outside it. */
    private class GifArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val isEmpty: Boolean get() = left >= right || top >= bottom

        fun within(other: GifArea): GifArea =
            GifArea(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))

        fun covers(other: GifArea): Boolean =
            left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom
    }

    private fun skipSubBlocks(r: ByteReader) {
        while (r.remaining > 0) {
            val n = r.u8()
            if (n == 0) return
            if (n > r.remaining) { r.pos = r.pos + r.remaining; return }
            r.skip(n)
        }
    }

    // --- BMP --------------------------------------------------------------------

    private fun bmp(data: ByteArray): ImageInfo {
        val r = ByteReader(data, pos = 14)
        val dibSize = r.u32le().toInt()

        val width: Int
        val height: Int
        val bpp: Int
        var compression = 0
        when (dibSize) {
            12 -> {                                          // BITMAPCOREHEADER
                width = r.u16le()
                height = r.u16le()
                r.skip(2)
                bpp = r.u16le()
            }
            16, 40, 52, 56, 64, 108, 124 -> {
                width = r.i32le()
                val raw = r.i32le()
                height = if (raw < 0) -raw else raw
                r.skip(2)
                bpp = r.u16le()
                if (dibSize != 16) compression = r.u32le().toInt()
            }
            else -> throw ImageDecodeException("BMP: unknown DIB header size $dibSize")
        }

        // BI_JPEG and BI_PNG: the embedded file is what a decode returns, so its header answers (#17).
        BmpDecoder.embedded(data)?.let { file ->
            val inner = probe(file)
            return ImageInfo(
                format = ImageFormat.BMP,
                width = inner.width,
                height = inner.height,
                bitDepth = inner.bitDepth,
                hasAlpha = inner.hasAlpha,
                frameCount = 1,
                loopCount = 1,
                orientation = inner.orientation,
                isDecodable = inner.isDecodable,
                unsupportedReason = inner.unsupportedReason,
                colorProfile = inner.colorProfile,
            ).also { it.colorChannels = inner.colorChannels }
        }

        if (width <= 0 || height <= 0) throw ImageDecodeException("BMP: bad dimensions ${width}x$height")
        val reason = Budget.refusal("BMP", width, height, data.size)
            ?: BmpDecoder.unsupportedCompression(dibSize, compression)
            ?: if (bpp !in intArrayOf(1, 2, 4, 8, 16, 24, 32)) "BMP with $bpp bpp" else null

        // 32-bit BI_RGB alpha is usually a lie (all zero); BI_BITFIELDS/V4/V5 with
        // an alpha mask is the honest signal. Report the optimistic answer and let
        // the decoder's all-zero-alpha rule settle it.
        val hasAlpha = bpp == 32

        return ImageInfo(
            format = ImageFormat.BMP,
            width = width,
            height = height,
            bitDepth = if (bpp >= 8) 8 else bpp,
            hasAlpha = hasAlpha,
            frameCount = 1,
            loopCount = 1,
            orientation = Orientation.Normal,
            isDecodable = reason == null,
            unsupportedReason = reason,
            colorProfile = ColorChunks.profile(ColorChunks.bmpIcc(data)),
        ).also { it.colorChannels = 3 }
    }

    // --- TIFF -------------------------------------------------------------------

    /** The header of TIFF page [page], with the number of pages in the file. */
    fun tiff(data: ByteArray, page: Int = 0): ImageInfo {
        val chain = TiffDecoder.pages(data)
        require(page in chain.indices) { "TIFF: page $page asked of a file with ${chain.size} page(s)" }
        val r = TiffDecoder.reader(data)
        val le = r.le
        fun u16(at: Int): Int {
            if (at < 0 || at > data.size - 2) throw ImageDecodeException("TIFF: truncated at $at")
            val a = data[at].toInt() and 0xFF
            val b = data[at + 1].toInt() and 0xFF
            return if (le) a or (b shl 8) else (a shl 8) or b
        }
        fun u32(at: Int): Int {
            if (at < 0 || at > data.size - 4) throw ImageDecodeException("TIFF: truncated at $at")
            val lo = u16(if (le) at else at + 2)
            val hi = u16(if (le) at + 2 else at)
            val v = lo.toLong() or (hi.toLong() shl 16)
            if (v > Int.MAX_VALUE) throw ImageDecodeException("TIFF: offset $v out of range")
            return v.toInt()
        }
        // An offset or a count of values, which take 8 bytes in a BigTIFF, as LONG8 values do.
        fun u64(at: Int): Int {
            val v = r.u64(at)
            if (v > Int.MAX_VALUE) throw ImageDecodeException("TIFF: offset out of range at $at")
            return v.toInt()
        }
        fun offset(at: Int): Int = if (r.big) u64(at) else u32(at)

        val ifd = chain[page]
        val count = r.entryCount(ifd).coerceAtMost(data.size.toLong()).toInt()
        var width = 0
        var height = 0
        var bits = 1
        var spp = 1
        var extraSamples: LongArray? = null
        var orientation = Orientation.Normal
        // TIFF defaults, used when the tag is absent. Photometric has none, so -1
        // stands for "the file does not say". That is a malformed-file question
        // rather than a feature-support one, and it is left to the decoder.
        var compression = 1
        var photometric = -1
        var planar = 1
        // YCbCrSubSampling defaults to 2 by 2.
        var subsampled = true
        var jpegProc = 1
        var predictor = 1
        var tiled = false
        var tileWidth = 0
        var tileLength = 0
        var inkSet = 1
        var inks = 4
        var sampleFormats: IntArray? = null
        var referenceOffset = -1
        var referenceType = 0
        var referenceCount = 0L
        var icc: ByteArray? = null

        for (i in 0 until count) {
            val at = ifd + r.countBytes + i * r.entryBytes
            if (at > data.size - r.entryBytes) break
            val tag = u16(at)
            val type = u16(at + 2)
            // A count past an Int belongs to a field that no read here takes, or refuses.
            val n = r.offset(at + 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val slot = at + 4 + r.slot
            // BYTE, SHORT and LONG scalars sit inline; arrays point elsewhere.
            fun scalar(): Int = when (type) {
                1 -> data[slot].toInt() and 0xFF
                3 -> u16(slot)
                4 -> u32(slot)
                16 -> if (r.big) u64(slot) else 0
                else -> 0
            }
            // A count of exactly one is the only shape where the value is both
            // certainly inline and certainly the one TiffDecoder reads. The fields it
            // reads for some pages alone are taken this way, and never refused here.
            fun single(): Int? = if (n == 1 && (type == 1 || type == 3 || type == 4 || (type == 16 && r.big))) scalar() else null
            // The first value of a field that TiffDecoder.single() reads, or null for a count of 0,
            // which stands for the default. It refuses what values() refuses, so the two agree.
            fun first(): Int? {
                val unit = when (type) {
                    1, 2 -> 1
                    3 -> 2
                    4 -> 4
                    5 -> 8
                    16 -> if (r.big) 8 else throw ImageDecodeException("TIFF: unsupported field type $type")
                    else -> throw ImageDecodeException("TIFF: unsupported field type $type")
                }
                if (n == 0) return null
                val size = unit.toLong() * n
                val base = if (size <= r.slot) slot else offset(slot)
                if (base > data.size - size) throw ImageDecodeException("TIFF: field $tag runs past the end of the file")
                return when (type) {
                    1 -> data[base].toInt() and 0xFF
                    3 -> u16(base)
                    4 -> u32(base)
                    16 -> u64(base)
                    else -> throw ImageDecodeException("TIFF: unexpected type $type for tag $tag")
                }
            }
            when (tag) {
                256 -> width = first() ?: 0
                257 -> height = first() ?: 0
                258 -> bits = first() ?: 1
                259 -> compression = first() ?: 1
                262 -> photometric = first() ?: -1
                266 -> {
                    if (type != 3 || n != 1) {
                        throw ImageDecodeException("TIFF: FillOrder (266) requires one SHORT value")
                    }
                    val fillOrder = u16(slot)
                    if (fillOrder != 1 && fillOrder != 2) {
                        throw ImageDecodeException("TIFF: unknown FillOrder $fillOrder")
                    }
                }
                322 -> {
                    tiled = true
                    tileWidth = first() ?: 0
                }
                // Only a page with a TileWidth has its TileLength read.
                323 -> tileLength = try { first() } catch (_: ImageDecodeException) { null } ?: 0
                274 -> {
                    // The decoder does not read this field, so a damaged one costs the turn and not the page.
                    val value = try { first() } catch (_: ImageDecodeException) { null }
                    orientation = Orientation.fromExif(value ?: 1)
                }
                277 -> spp = first() ?: 1
                284 -> planar = first() ?: 1
                530 -> subsampled = n == 2 && type == 3 && (u16(slot) != 1 || u16(slot + 2) != 1)
                512 -> jpegProc = single() ?: jpegProc
                317 -> predictor = first() ?: 1
                332 -> inkSet = single() ?: inkSet
                334 -> inks = single() ?: inks
                338 -> {
                    if (type != 3 || n !in 0..15) {
                        throw ImageDecodeException("TIFF: ExtraSamples requires up to 15 SHORT values")
                    }
                    val base = if (n * 2 <= r.slot) slot else offset(slot)
                    if (base < 0 || base > data.size - n * 2) {
                        throw ImageDecodeException("TIFF: truncated ExtraSamples values")
                    }
                    extraSamples = LongArray(n) { u16(base + it * 2).toLong() }
                }
                339 -> {
                    if (type != 3 || n !in 1..16) {
                        throw ImageDecodeException("TIFF: SampleFormat requires SHORT values for 1 to 16 samples")
                    }
                    val base = if (n * 2 <= r.slot) slot else offset(slot)
                    if (base < 0 || base > data.size - n * 2) {
                        throw ImageDecodeException("TIFF: truncated SampleFormat values")
                    }
                    sampleFormats = IntArray(n) { u16(base + it * 2) }
                }
                532 -> {
                    referenceOffset = slot
                    referenceType = type
                    referenceCount = n.toLong()
                }
                34675 -> if (type == 7 || type == 1) {
                    // InterColorProfile: the ICC profile, inline when it fits the entry.
                    val base = if (n <= r.slot) slot else try { offset(slot) } catch (_: ImageDecodeException) { -1 }
                    if (n > 0 && base >= 0 && base <= data.size - n) icc = data.copyOfRange(base, base + n)
                }
            }
        }

        if (width <= 0 || height <= 0) throw ImageDecodeException("TIFF: bad dimensions ${width}x$height")
        if (bits < 1) throw ImageDecodeException("TIFF: $bits bits per sample")
        if (spp !in 1..16) throw ImageDecodeException("TIFF: samples per pixel $spp out of range")
        val alpha = TiffAlpha(spp, photometric, extraSamples).sample >= 0
        if (referenceOffset >= 0 && (photometric == 2 || photometric == 6)) {
            TiffReferenceBlackWhite.read(data, le, referenceType, referenceCount, referenceOffset, r.big)
        }
        if (sampleFormats != null && sampleFormats.size != 1 && sampleFormats.size != spp) {
            throw ImageDecodeException("TIFF: SampleFormat requires 1 or $spp values, got ${sampleFormats.size}")
        }
        val sampleFormat = TiffDecoder.sampleFormat(sampleFormats?.map { it.toLong() } ?: listOf(1L))
        val reason = Budget.refusal("TIFF", width, height)
            ?: tiffUnsupported(bits, compression, photometric, predictor, sampleFormat)
            ?: when {
                photometric != 5 -> null
                inkSet != 1 -> "TIFF InkSet $inkSet (inks other than CMYK)"
                inks != 4 -> "TIFF with $inks inks (CMYK only)"
                else -> null
            }
            ?: when {
                compression != 7 && compression != 6 && planar == 2 && spp == 3 && photometric == 6 && subsampled ->
                    "TIFF YCbCr in separate planes with subsampled chroma (JPEG only)"
                compression != 6 -> null
                jpegProc == 14 -> "TIFF old-style lossless JPEG"
                spp != 1 && spp != 3 -> "TIFF old-style JPEG with $spp samples per pixel (1 or 3)"
                // The decoder trusts the stream's sampling over the tag; the probe has only the tag.
                planar == 2 && spp > 1 && photometric == 6 && subsampled ->
                    "TIFF old-style JPEG in separate planes with subsampled samples"
                else -> null
            }
            ?: TiffDecoder.samplesRefusal(photometric, spp)
            ?: TiffDecoder.sizeRefusal(width, height, data.size, compression, bits, sampleFormat, spp, separate = planar == 2)
            ?: if (tiled) TiffDecoder.tileRefusal(width, height, tileWidth, tileLength, data.size, compression, bits, spp, separate = planar == 2) else null
        return ImageInfo(
            format = ImageFormat.TIFF,
            width = width,
            height = height,
            bitDepth = bits,
            hasAlpha = alpha,
            frameCount = 1,
            loopCount = 1,
            orientation = orientation,
            isDecodable = reason == null,
            unsupportedReason = reason,
            pageCount = chain.size,
            colorProfile = ColorChunks.profile(icc),
        ).also {
            it.colorChannels = when (photometric) {
                0, 1 -> 1
                2, 3, 6 -> 3
                5 -> 4
                else -> 0
            }
        }
    }

    /**
     * The features [TiffDecoder] refuses, tested in the order the decoder reaches
     * them so probe and decode name the same one. Everything else a TIFF can be
     * wrong about is malformed structure, which only a decode can find.
     */
    private fun tiffUnsupported(
        bits: Int,
        compression: Int,
        photometric: Int,
        predictor: Int,
        sampleFormat: Int,
    ): String? = TiffDecoder.sampleRefusal(bits, sampleFormat, photometric, compression)?.let { "TIFF $it" }
        ?: TiffDecoder.predictorRefusal(predictor, bits, sampleFormat, compression)?.let { "TIFF $it" }
        ?: when {
            compression !in intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 32773, 32946, 34925, 50000) -> "TIFF compression $compression"
            photometric >= 0 && photometric !in intArrayOf(0, 1, 2, 3, 5, 6) -> "TIFF photometric interpretation $photometric"
            else -> null
        }

    // --- JPEG 2000 --------------------------------------------------------------

    private class Jp2Span(val start: Int, val end: Int)

    private fun jp2(data: ByteArray): ImageInfo {
        val boxes = Jp2Color.parse(data) ?: throw ImageDecodeException("JP2: no contiguous codestream box")
        val stream = Jp2Span(boxes.codestreamStart, boxes.codestreamEnd)
        val r = Jp2Headers.Reader(data, stream.start, stream.end, stream.start)
        if (r.u16() != 0xFF4F) r.fail("does not start with SOC")
        if (r.u16() != 0xFF51) r.fail("SIZ must follow SOC")
        r.context = "SIZ"
        val siz = r.pos
        val len = r.u16()
        if (len < 2) r.fail("invalid segment length $len")
        val sizEnd = siz.toLong() + len
        if (sizEnd > stream.end) r.fail("header cut off (segment length $len)")
        r.end = sizEnd.toInt()
        r.u16()
        val xsiz = r.u32long(); val ysiz = r.u32long()
        val xo = r.u32long(); val yo = r.u32long()
        val grid = Jp2TileGrid(xsiz, ysiz, xo, yo, r.u32long(), r.u32long(), r.u32long(), r.u32long())
        val comps = r.u16()
        val ssiz = if (comps > 0 && r.pos < r.end) (r.u8() and 0x7F) + 1 else 8
        val w = xsiz - xo
        val h = ysiz - yo
        if (w <= 0 || h <= 0 || w > Int.MAX_VALUE || h > Int.MAX_VALUE) r.fail("bad image size ${w}x$h")
        val reason = Jp2Limits.areaRefusal(xsiz, ysiz)
            ?: jp2Unsupported(data, stream, siz, r.end, grid.count, comps, w.toInt(), h.toInt())
            ?: Jp2Color.unsupported(boxes)
        // The decoder's own reading of the header boxes says which channel, if any, is opacity,
        // and whether the image decodes to gray or colour.
        val plan = if (comps in 1..16 && Jp2Color.unsupported(boxes) == null) Jp2Color.plan(boxes, comps) else null
        val alpha = plan?.alpha != null || (plan == null && boxes.definitions?.any { it.type == 1 || it.type == 2 } == true)
        return ImageInfo(
            format = ImageFormat.JP2,
            width = w.toInt(),
            height = h.toInt(),
            bitDepth = ssiz,
            hasAlpha = alpha,
            frameCount = 1,
            loopCount = 1,
            orientation = Orientation.Normal,
            isDecodable = reason == null,
            unsupportedReason = reason,
            // The first colour specification is the one a reader uses (I.5.3.3).
            colorProfile = ColorChunks.profile(boxes.colors.firstOrNull()?.icc),
        ).also { info ->
            // So that a profile of the other space is ignored, as for every other format (#118).
            if (plan != null) info.colorChannels = if (plan.space == Jp2Color.Space.GRAY) 1 else 3
        }
    }

    /** Header parameters share the decoder's readers; packet bytes are skipped by Psot. */
    private fun jp2Unsupported(
        data: ByteArray, stream: Jp2Span, siz: Int, sizEnd: Int, tiles: Int, comps: Int, w: Int, h: Int,
    ): String? {
        if (comps !in 1..16) return "JPEG 2000 with $comps components (1 to 16 are decodable)"
        Jp2Limits.sizeRefusal(w, h, data.size)?.let { return it }
        // Xsiz, Ysiz, XOsiz and YOsiz, which the caller has read already.
        val header = Jp2Headers.Reader(data, siz + 4, sizEnd, stream.start)
        val area = LongArray(4) { header.u32long() }
        var samples = 0L
        for (c in 0 until comps) {
            val at = siz + 38 + c * 3
            if (at > sizEnd - 3) break
            val bits = (data[at].toInt() and 0x7F) + 1
            if (bits > 16) return "JPEG 2000 with $bits-bit samples (16-bit maximum)"
            if ((data[at + 1].toInt() and 0xFF) == 0 || (data[at + 2].toInt() and 0xFF) == 0) {
                return "JPEG 2000 with a zero component subsampling factor"
            }
            fun side(end: Long, start: Long, d: Int) = (end + d - 1) / d - (start + d - 1) / d
            samples += side(area[0], area[2], data[at + 1].toInt() and 0xFF) * side(area[1], area[3], data[at + 2].toInt() and 0xFF)
        }
        Jp2Limits.sampleRefusal(samples, data.size)?.let { return it }
        val r = Jp2Headers.Reader(data, sizEnd, stream.end, stream.start)
        var mainPoc = emptyList<Jp2Headers.Poc>()
        val tilePoc = HashMap<Int, List<Jp2Headers.Poc>>()
        val ppm = HashSet<Int>()
        val ppt = HashMap<Int, HashSet<Int>>()
        var inTile = -1
        var tileEnd = stream.end.toLong()
        try {
            while (r.pos <= stream.end - 2) {
                val markerAt = r.pos
                val marker = r.u16()
                if (marker == 0xFFD9) return null
                if (marker == 0xFF93) {
                    if (inTile < 0 || r.pos > tileEnd) return null
                    r.pos = minOf(tileEnd, stream.end.toLong()).toInt()
                    inTile = -1
                    continue
                }
                if (marker in 0xFF30..0xFF3F) continue
                if (marker < 0xFF00) return null
                r.context = Jp2Headers.markerName(marker)
                val len = r.u16()
                if (len < 2) return null
                val segmentEnd = r.pos.toLong() + len - 2
                if (segmentEnd > stream.end || (inTile >= 0 && segmentEnd > tileEnd)) return null
                r.end = segmentEnd.toInt()
                when (marker) {
                    0xFF50 -> Jp2Headers.readCap(r)
                    0xFF59 -> Jp2Headers.readCpf(r)
                    0xFF52 -> Jp2Headers.readCod(r)
                    0xFF53 -> {
                        Jp2Headers.component(r, comps)
                        Jp2Headers.readCoc(r)
                    }
                    0xFF5C -> Jp2Headers.readQuant(r, r.end)
                    0xFF5D -> {
                        Jp2Headers.component(r, comps)
                        Jp2Headers.readQuant(r, r.end)
                    }
                    0xFF5E -> Jp2Headers.readRgn(r, comps)
                    0xFF5F -> {
                        if (inTile >= 0) tilePoc[inTile] = Jp2Headers.readPoc(r, comps, tilePoc[inTile].orEmpty())
                        else mainPoc = Jp2Headers.readPoc(r, comps, mainPoc)
                    }
                    0xFF60, 0xFF61 -> {
                        val seen = if (inTile >= 0) ppt.getOrPut(inTile) { HashSet() } else ppm
                        seen += Jp2Headers.readPacked(r, marker, inTile >= 0, ppm.isNotEmpty(), seen)
                    }
                    0xFF90 -> {
                        if (inTile >= 0 || len != 10) return null
                        val tile = r.u16()
                        if (tile >= tiles) return null
                        val psot = r.u32long()
                        r.u8(); r.u8()
                        inTile = tile
                        tileEnd = if (psot == 0L) stream.end.toLong() else markerAt.toLong() + psot
                        if (tileEnd < r.end.toLong() + 2) return null
                    }
                }
                r.pos = r.end
                r.end = stream.end
                r.context = "codestream"
            }
        } catch (e: io.github.yuroyami.imagekodec.UnsupportedImageException) {
            return e.message
        } catch (e: Jp2ParameterException) {
            return e.message
        } catch (_: ImageDecodeException) {
            // Incomplete headers reveal no further feature declarations; integrity
            // is the decoder's contract, not an implied pixel decode in the probe.
        }
        return null
    }

    // --- WebP -------------------------------------------------------------------

    private fun webp(data: ByteArray): ImageInfo {
        var p = 12                                            // past "RIFF" size "WEBP"
        var width = 0
        var height = 0
        var alpha = false
        var frames = 1
        var loops = 1L
        var animated = false
        var sawAny = false
        var sawImage = false
        var mismatch: String? = null
        var partition: String? = null
        var icc: ByteArray? = null

        fun u16le(at: Int) = (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)
        fun u24le(at: Int) = u16le(at) or ((data[at + 2].toInt() and 0xFF) shl 16)
        fun u32le(at: Int) = u16le(at).toLong() or (u16le(at + 2).toLong() shl 16)

        // The first image of a still has to fill the canvas that a VP8X chunk before it gives.
        fun image(codec: String, w: Int, h: Int) {
            if (!sawAny) {
                width = w
                height = h
                sawAny = true
            } else if (!animated && !sawImage && (w != width || h != height)) {
                mismatch = "WebP: frame dimensions do not match the $codec header"
            }
            sawImage = true
        }

        // The RIFF size counts what follows it, and a decode reads nothing behind that.
        val end = minOf(data.size.toLong(), 8L + u32le(4))
        while (p + 8 <= end) {
            val fourcc = data.copyOfRange(p, p + 4).decodeToString()
            val size = u32le(p + 4)
            val body = p + 8
            // A chunk the data cuts off cannot be skipped, but an image chunk only needs its first
            // bytes, and they are usually there. Stopping before them missed a lossy file whose image
            // chunk starts inside a 64 KiB peek and ends outside it.
            val cutOff = body + size > data.size + 1L
            if (cutOff && fourcc != "VP8 " && fourcc != "VP8L" && fourcc != "ANMF") break

            when (fourcc) {
                "VP8X" -> {
                    if (body + 10 > data.size) break
                    val flags = data[body].toInt() and 0xFF
                    alpha = alpha || (flags and 0x10) != 0
                    animated = (flags and 0x02) != 0
                    width = u24le(body + 4) + 1
                    height = u24le(body + 7) + 1
                    sawAny = true
                }
                "ANIM" -> {
                    if (body + 6 > data.size) break
                    loops = u16le(body + 4).toLong()
                    frames = 0
                }
                "ANMF" -> {
                    frames++
                    // The frame's own image chunk sits past the 16-byte ANMF
                    // header, and only finding it shows the data reaches an image.
                    val frameEnd = minOf(body + size.toInt(), data.size)
                    if (webpFrameIsLossy(data, body + 16, frameEnd) != null) sawImage = true
                }
                "ALPH" -> alpha = true
                "ICCP" -> if (icc == null && !cutOff) icc = data.copyOfRange(body, body + size.toInt())
                "VP8 " -> {
                    // Uncompressed data chunk of a key frame: 3-byte frame tag,
                    // 3-byte start code 9D 01 2A, then 14-bit width and height.
                    if (body + 10 > data.size) break
                    val w = u16le(body + 6) and 0x3FFF
                    val h = u16le(body + 8) and 0x3FFF
                    image("VP8", w, h)
                    if (!animated && partition == null) partition = Vp8Decoder.sizeRefusal(w, h, u24le(body) ushr 5)
                }
                "VP8L" -> {
                    if (body + 5 > data.size) break
                    val bits = u32le(body + 1)
                    image("VP8L", (bits and 0x3FFF).toInt() + 1, ((bits shr 14) and 0x3FFF).toInt() + 1)
                    if (((bits shr 28) and 1L) != 0L) alpha = true
                }
            }
            if (cutOff) break
            // Chunks are padded to an even size.
            p = body + size.toInt() + (size.toInt() and 1)
        }

        if (!sawAny) throw ImageDecodeException("WebP: no VP8/VP8L/VP8X chunk")
        // Without an image chunk the data cannot say which codec the image uses, so it is not decodable.
        if (width <= 0 || height <= 0) throw ImageDecodeException("WebP: no usable image dimensions")
        val reason = Budget.refusal("WebP", width, height)
            ?: mismatch
            ?: partition
            ?: if (!sawImage) "WebP data ends before its first image chunk" else null

        return ImageInfo(
            format = ImageFormat.WEBP,
            width = width,
            height = height,
            bitDepth = 8,
            hasAlpha = alpha,
            frameCount = if (animated) maxOf(1, frames) else 1,
            loopCount = if (animated) loops else 1L,
            orientation = orientation(data, MetadataIo.webpExif(data)),
            isDecodable = reason == null,
            unsupportedReason = reason,
            colorProfile = ColorChunks.profile(icc),
        ).also { it.colorChannels = 3 }
    }

    /**
     * Whether the animation frame between [start] and [end] carries a lossy `VP8 ` image chunk (true)
     * or a lossless `VP8L` one (false), mirroring WebpDecoder's sub-chunk walk. Null when the walk
     * reaches neither, because the frame is malformed or the data ends first.
     */
    private fun webpFrameIsLossy(data: ByteArray, start: Int, end: Int): Boolean? {
        var p = start
        while (p >= 0 && p + 8 <= end && p + 8 <= data.size) {
            when (data.copyOfRange(p, p + 4).decodeToString()) {
                "VP8 " -> return true
                "VP8L" -> return false
            }
            var size = 0L
            for (i in 3 downTo 0) size = (size shl 8) or (data[p + 4 + i].toLong() and 0xFF)
            if (size > Int.MAX_VALUE) return null
            p += 8 + size.toInt() + (size.toInt() and 1)
        }
        return null
    }
}
