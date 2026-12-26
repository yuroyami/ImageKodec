package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.internal.FrameGuard
import io.github.yuroyami.imagekodec.internal.DecodedFrames
import io.github.yuroyami.imagekodec.internal.FrameHook
import io.github.yuroyami.imagekodec.internal.Salvage
import io.github.yuroyami.imagekodec.internal.keptPixels
import io.github.yuroyami.imagekodec.internal.kept
import io.github.yuroyami.imagekodec.internal.ofCanvas
import io.github.yuroyami.imagekodec.internal.ofFresh
import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.deflate.Inflate
import io.github.yuroyami.archivekodec.codec.deflate.InflateBlockListener
import io.github.yuroyami.archivekodec.codec.deflate.InflateError
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.codec.deflate.InflateOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Zlib as ArchiveZlib
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteBitmap16
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.ByteReader
import io.github.yuroyami.imagekodec.internal.flate.InflateSource
import io.github.yuroyami.imagekodec.internal.flate.MAX_ARRAY
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import io.github.yuroyami.imagekodec.internal.sourceOver
import io.github.yuroyami.imagekodec.internal.sourceOver16

/**
 * PNG decoder (W3C PNG spec / RFC 2083), ported against `stb_image.h`'s
 * `stbi__parse_png_file` with the spec as ground truth. Scope:
 *
 *  - all five color types: gray (0), RGB (2), palette (3), gray+alpha (4), RGBA (6)
 *  - all legal bit depths; [decode16] keeps 16-bit samples whole, and [decode]
 *    reduces them to their high byte (stb's 8-bit
 *    behaviour), sub-byte gray scales by sample replication (1/2/4-bit → ×255/×85/×17)
 *  - all five row filters (None/Sub/Up/Average/Paeth)
 *  - `tRNS` transparency for types 0/2 (color-key) and 3 (per-entry alpha); one that
 *    does not fit the image, and a `PLTE` outside type 3, is ignored, as libpng ignores it
 *  - CRC verification on the chunks we consume (IHDR/PLTE/tRNS/IDAT/acTL/fcTL/fdAT);
 *    ancillary chunks we skip are not CRC-checked: real-world writers get those
 *    wrong, and stb doesn't check any CRC at all. [decode] and [decode16] skip the
 *    three APNG chunks the same way, since a still needs none of them (#281)
 *  - APNG: `acTL`/`fcTL`/`fdAT`, both dispose and blend operations, frame rects,
 *    and the rule that decides whether the default image is also frame zero
 *
 * Adam7 interlacing is fully supported: each of the seven passes unfilters
 * independently and scatters into the final image. Apple's CgBI variant, which
 * Xcode writes into iOS apps, decodes too: see [CGBI].
 *
 * [decode] always returns the **default image** (the `IDAT` one), which is what
 * every non-APNG-aware viewer shows and what the spec asks for. [decodeAnimation]
 * is where the frame sequence comes from.
 */
internal object PngDecoder {

    private const val MAX_DIMENSION = 1 shl 24       // 16M px per side
    private const val MAX_PIXELS = 1L shl 28         // 268M px ≈ 1 GiB of ARGB; bomb guard

    // The IHDR size checks, shared with the probe so the two agree on what a header allows (#82).

    /** The PNG specification allows 1 to 2^31 - 1 a side: anything else is a broken header. */
    internal fun checkDimensions(width: Long, height: Long) {
        if (width !in 1..Int.MAX_VALUE.toLong() || height !in 1..Int.MAX_VALUE.toLong()) {
            throw ImageDecodeException("PNG: bad dimensions ${width}x$height")
        }
    }

    /** Why a size the format allows is past this decoder's absolute limits, or null. */
    internal fun sizeLimit(width: Long, height: Long): String? =
        if (width > MAX_DIMENSION || height > MAX_DIMENSION || width * height > MAX_PIXELS) "PNG: ${width}x$height exceeds safety limits" else null

    /** Why [width] by [height] pixels of [bitsPerPixel] cannot come from [inputBytes] bytes, or null. */
    internal fun budgetRefusal(width: Int, height: Int, bitsPerPixel: Int, inputBytes: Int): String? = when {
        // The inflated rows, one filter byte each, must fit in one array, or no target can
        // decode the image at all (#127). Adam7 adds a few filter bytes; unpack checks those.
        height.toLong() * (1 + (width.toLong() * bitsPerPixel + 7) / 8) > MAX_ARRAY ->
            "PNG: ${width}x$height at $bitsPerPixel bits per pixel inflates past the largest array"
        Budget.fits(width, height, inputBytes, bitsPerPixel) -> null
        else -> "PNG: ${width}x$height cannot come from $inputBytes bytes at $bitsPerPixel bits per pixel"
    }

    /**
     * Whether a tRNS of [length] bytes says something about an image of [colorType] whose palette, read
     * so far, has [paletteEntries]. libpng ignores any other with a warning, and the image can do without (#282).
     */
    internal fun trnsFits(colorType: Int, length: Int, paletteEntries: Int): Boolean = when (colorType) {
        0 -> length == 2
        2 -> length == 6
        3 -> length in 1..paletteEntries
        else -> false
    }

    /** The samples a pixel of [colorType], once the header's pair of colour type and [bitDepth] is one the format has. */
    internal fun channelsOf(colorType: Int, bitDepth: Int): Int {
        val channels = when (colorType) {
            0 -> 1; 2 -> 3; 3 -> 1; 4 -> 2; 6 -> 4
            else -> throw ImageDecodeException("PNG: unknown color type $colorType")
        }
        val legalDepths = when (colorType) {
            0 -> intArrayOf(1, 2, 4, 8, 16)
            3 -> intArrayOf(1, 2, 4, 8)
            else -> intArrayOf(8, 16)
        }
        if (bitDepth !in legalDepths) {
            throw ImageDecodeException("PNG: bit depth $bitDepth is illegal for color type $colorType")
        }
        return channels
    }

    /** How many bytes of rows are read at a time. */
    private const val BAND_BYTES = 64 * 1024

    private const val MAX_TOTAL_PIXELS = 1L shl 28   // most frames an acTL may claim

    // APNG dispose_op / blend_op wire values (APNG spec).
    private const val DISPOSE_NONE = 0
    private const val DISPOSE_BACKGROUND = 1
    private const val DISPOSE_PREVIOUS = 2
    private const val BLEND_SOURCE = 0
    private const val BLEND_OVER = 1

    // --- public entry points ----------------------------------------------------

    /** The default image. With [salvage], a fault from the first `IDAT` on goes there and the rows that can be read come back. */
    fun decode(data: ByteArray, cancel: (() -> Unit)? = null, salvage: Salvage? = null): KiteBitmap {
        val png = parse(data, wantAnimation = false, salvage = salvage)
        return KiteBitmap(png.width, png.height, renderSubImage(png, png.width, png.height, png.idat, cancel, salvage))
    }

    /**
     * The default image at 16 bits a sample, in the channels the file stores once a
     * palette is looked up: gray, gray and alpha, RGB or RGBA, with a tRNS color key
     * adding an alpha channel. Narrower samples replicate up, as [decode] replicates
     * them to 8 bits, so its narrowing to the high byte gives exactly [decode]'s pixels.
     */
    fun decode16(data: ByteArray, cancel: (() -> Unit)? = null): KiteBitmap16 {
        val png = parse(data, wantAnimation = false)
        val channels = channels16(png)
        return KiteBitmap16(png.width, png.height, channels, renderSubImage16(png, png.width, png.height, png.idat, channels, cancel))
    }

    /**
     * Hands [band] the rows from [from] to [until] of the default image, a few at a time from the top, as [decode] or
     * with [wide] as [decode16] gives them (#332). An 8-bit band is used again for the next one. Returns false, with no
     * band handed on, for an interlaced file, whose rows come in seven passes, and with [grayOnly] for one of a colour
     * type with colour. The data after row [until] is not read, so a fault there does not show.
     */
    fun bands(
        data: ByteArray, from: Int, until: Int, wide: Boolean, grayOnly: Boolean, cancel: (() -> Unit)?,
        band: (KiteBitmap?, KiteBitmap16?) -> Unit,
    ): Boolean {
        val png = parse(data, wantAnimation = false)
        if (png.interlace != 0 || grayOnly && png.colorType != 0 && png.colorType != 4) return false
        val channels = channels16(png)
        var last: KiteBitmap? = null
        val rows = RowReader(png, png.idat, inflatedSize(png, png.width, png.height), cancel)
        rows.read(png.width, png.height, until, 0, 1, png.width, { d, base, w, h, rowBytes, _, _, _ ->
            if (wide) {
                val samples = ShortArray(w * h * channels)
                expand16(png, d, base, w, h, rowBytes, samples, channels, 0, 1, w, cancel)
                band(null, KiteBitmap16(w, h, channels, samples))
            } else {
                val out = last?.takeIf { it.height == h } ?: KiteBitmap(w, h, IntArray(w * h)).also { last = it }
                expand(png, d, base, w, h, rowBytes, out.argb, 0, 1, w, cancel)
                band(out, null)
            }
        }, from)
        if (until == png.height) rows.end()
        return true
    }

    /**
     * Decode an APNG's frame sequence, fully composited. A PNG without `acTL`
     * decodes as a single frame holding the default image, so this is total over
     * every PNG [decode] accepts, up to the frame limits.
     *
     * A fault in the animation ends it, as the APNG specification recommends: the frames
     * before the fault are the result, or the default image when there are none (#284).
     *
     * Only the first [maxFrames] frames decode. [cancellationCheck] runs within each
     * frame, as [decode] runs it, and after it is composited, and may throw to abandon a
     * decode whose result no longer matters.
     */
    fun decodeAnimation(
        data: ByteArray,
        maxFrames: Int = Int.MAX_VALUE,
        cancellationCheck: (() -> Unit)? = null,
        frameHook: FrameHook? = null,
    ): DecodedFrames {
        val png = parse(data, wantAnimation = true, maxFrames = maxFrames)

        if (png.frames.isEmpty()) return defaultImageAlone(png, frameHook, cancellationCheck)

        val frames = if (png.frames.size > maxFrames) png.frames.subList(0, maxFrames) else png.frames
        // Every frame composites onto the whole canvas, so both checks run before the canvas exists.
        FrameGuard.inputRelative("APNG", data.size, png.bitDepth * png.channels, frameHook.keptPixels(png.width, png.height)).apply {
            keep(frames.size, png.width, png.height)
            plan(frames.size, png.width.toLong() * png.height)
        }

        val mapWide = frameHook?.mapWide?.takeIf { png.bitDepth == 16 }
        val canvas = if (mapWide == null) Canvas8(png, frameHook) else Canvas16(png, mapWide)
        val out = ArrayList<KiteFrame>(frames.size)

        for (frame in frames) {
            if (frame.disposeOp == DISPOSE_PREVIOUS) canvas.save()
            try {
                canvas.draw(frame, cancellationCheck)
            } catch (_: ImageDecodeException) {
                if (out.isEmpty()) return defaultImageAlone(png, frameHook, cancellationCheck)
                break
            }
            out.add(
                frameHook.kept(
                    KiteFrame(
                        bitmap = canvas.shown(),
                        delayMillis = frame.delayMillis,
                        delayRawCentiseconds = frame.delayCentiseconds,
                    ),
                ),
            )

            when (frame.disposeOp) {
                DISPOSE_BACKGROUND -> canvas.clear(frame)
                DISPOSE_PREVIOUS -> canvas.restore()
                else -> Unit
            }
            cancellationCheck?.invoke()
        }

        return DecodedFrames(png.width, png.height, out, png.loopCount)
    }

    private fun defaultImageAlone(png: Png, frameHook: FrameHook?, cancel: (() -> Unit)?): DecodedFrames {
        val mapWide = frameHook?.mapWide?.takeIf { png.bitDepth == 16 }
        val still = if (mapWide == null) {
            frameHook.ofFresh(KiteBitmap(png.width, png.height, renderSubImage(png, png.width, png.height, png.idat, cancel)))
        } else {
            val channels = channels16(png)
            mapWide(KiteBitmap16(png.width, png.height, channels, renderSubImage16(png, png.width, png.height, png.idat, channels, cancel)))
        }
        return DecodedFrames(
            width = png.width,
            height = png.height,
            frames = listOf(frameHook.kept(KiteFrame(still, delayMillis = 0, delayRawCentiseconds = 0))),
            loopCount = 1,
        )
    }

    // --- parsed structure -------------------------------------------------------

    private class Frame(
        val width: Int,
        val height: Int,
        val xOffset: Int,
        val yOffset: Int,
        val delayMillis: Int,
        val delayCentiseconds: Int,
        val disposeOp: Int,
        val blendOp: Int,
        /** zlib parts for this frame: `IDAT` for the default image, `fdAT` payloads otherwise. */
        val data: List<Part>,
    )

    /** Image data of one chunk, the bytes of [bytes] from [from] to [until], in the file itself. */
    private class Part(val bytes: ByteArray, val from: Int, val until: Int) {
        val size: Int get() = until - from
    }

    private class Png(
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val colorType: Int,
        val channels: Int,
        val interlace: Int,
        val palette: IntArray?,
        val paletteAlpha: IntArray?,
        val trnsGray: Int,
        val trnsR: Int,
        val trnsG: Int,
        val trnsB: Int,
        val idat: List<Part>,
        val frames: List<Frame>,
        val loopCount: Long,
        val cgbi: Boolean = false,
        /** How many bytes of [idat] come before the first chunk with a wrong checksum or length or behind a gap, or -1 without one. */
        val sureBytes: Int = -1,
        salvaged: Boolean = false,
    ) {
        /** The palette with the alpha of its tRNS. In a salvage, an index past its end is transparent. */
        val colours: IntArray? = palette?.let { p ->
            val all = if (paletteAlpha == null) p else IntArray(p.size) { (p[it] and 0x00FFFFFF) or (paletteAlpha[it] shl 24) }
            if (salvaged) all.copyOf(maxOf(all.size, 1 shl bitDepth)) else all
        }
    }

    /**
     * Apple's CgBI PNG, which Xcode's `pngcrush -iphone` writes. It has no public specification;
     * this is how `pngcrush -revert-iphone-optimizations` and every reader that undoes it take it:
     * a `CgBI` chunk comes before `IHDR`, the `IDAT` stream is raw deflate (RFC 1951) without the
     * zlib header and Adler-32, and the samples of colour types 2 and 6 are stored blue first,
     * BGR and BGRA, with the colour of type 6 premultiplied by its alpha. The decoder inflates the
     * raw stream, swaps red and blue back, and divides by alpha as associated alpha is divided
     * elsewhere here. Xcode writes 8-bit samples only, so a CgBI file of 16-bit colour, which no
     * tool writes and nothing could be checked against, is refused.
     */
    private const val CGBI = "CgBI"

    // --- container parse --------------------------------------------------------

    private fun parse(data: ByteArray, wantAnimation: Boolean, maxFrames: Int = Int.MAX_VALUE, salvage: Salvage? = null): Png {
        val r = ByteReader(data)

        // 8-byte signature: \x89 P N G \r \n \x1a \n (sniffed upstream, re-checked here
        // because decoders must stand alone).
        val sig = intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (expected in sig) {
            if (r.u8() != expected) throw ImageDecodeException("not a PNG: bad signature")
        }

        // --- IHDR ---------------------------------------------------------------
        var chunk = readChunkHeader(r)
        val cgbi = chunk.type == CGBI
        if (cgbi) {
            // The CgBI chunk's flags say nothing a reader needs; its CRC is ordinary.
            val flags = r.bytes(chunk.length)
            verifyCrc(r, CGBI, flags)
            chunk = readChunkHeader(r)
        }
        if (chunk.type != "IHDR" || chunk.length != 13) {
            throw ImageDecodeException("PNG: first chunk must be IHDR(13), got ${chunk.type}(${chunk.length})")
        }
        val ihdr = r.bytes(13)
        verifyCrc(r, "IHDR", ihdr)

        val h = ByteReader(ihdr)
        val widthL = h.u32be()
        val heightL = h.u32be()
        val bitDepth = h.u8()
        val colorType = h.u8()
        if (h.u8() != 0) throw ImageDecodeException("PNG: unknown compression method")
        if (h.u8() != 0) throw ImageDecodeException("PNG: unknown filter method")
        val interlace = h.u8()

        checkDimensions(widthL, heightL)
        sizeLimit(widthL, heightL)?.let { throw ImageDecodeException(it) }
        val width = widthL.toInt()
        val height = heightL.toInt()
        if (interlace != 0 && interlace != 1) {
            throw ImageDecodeException("PNG: unknown interlace method $interlace")
        }

        val channels = channelsOf(colorType, bitDepth)
        budgetRefusal(width, height, bitDepth * channels, data.size)?.let { throw ImageDecodeException(it) }
        if (cgbi && (colorType == 2 || colorType == 6) && bitDepth != 8) {
            throw UnsupportedImageException("PNG: a CgBI file of $bitDepth-bit colour (Xcode writes 8 bits only)")
        }

        // --- remaining chunks ---------------------------------------------------
        var palette: IntArray? = null            // 0xFFRRGGBB entries
        var paletteAlpha: IntArray? = null       // parallel alpha, 255 default
        var trnsGray = -1                        // color-key at native depth, type 0
        var trnsR = -1; var trnsG = -1; var trnsB = -1   // color-key, type 2
        val idat = ArrayList<Part>()
        var sureBytes = -1
        var sawEnd = false

        // APNG state. `pending` is the fcTL whose data chunks haven't arrived yet.
        var loopCount = 1L
        var declaredFrames = -1
        val frames = ArrayList<Frame>()
        var pending: PendingFrame? = null
        var pendingData = ArrayList<Part>()
        var defaultImageIsFrame = false

        fun flushPending() {
            val p = pending ?: return
            frames.add(p.toFrame(pendingData))
            pending = null
            pendingData = ArrayList()
        }

        // Takes in the data of an APNG chunk, or throws for a fault in it.
        fun animationChunk(raw: ByteArray, at: Int) {
            val f = ByteReader(raw)
            when (chunk.type) {
                "acTL" -> {
                    if (raw.size != 8) throw ImageDecodeException("PNG: acTL length ${raw.size}")
                    val n = f.u32be()
                    if (n <= 0 || n > MAX_TOTAL_PIXELS) throw ImageDecodeException("PNG: acTL frame count $n")
                    declaredFrames = n.toInt()
                    // Keep the complete field used by deployed APNG writers.
                    loopCount = f.u32be()
                }
                "fcTL" -> {
                    if (raw.size != 26) throw ImageDecodeException("PNG: fcTL length ${raw.size}")
                    f.skip(4)                                  // sequence number: ordering is the chunk order
                    val fw = f.u32be().toInt()
                    val fh = f.u32be().toInt()
                    val fx = f.u32be().toInt()
                    val fy = f.u32be().toInt()
                    val delayNum = f.u16be()
                    val delayDen = f.u16be()
                    val dispose = f.u8()
                    val blend = f.u8()

                    if (fw <= 0 || fh <= 0) throw ImageDecodeException("PNG: fcTL empty frame ${fw}x$fh")
                    // Add in Long: an offset near Int.MAX_VALUE makes the Int sum wrap negative.
                    if (fx < 0 || fy < 0 || fx.toLong() + fw > width || fy.toLong() + fh > height) {
                        throw ImageDecodeException(
                            "PNG: fcTL rect ${fw}x$fh at ($fx, $fy) leaves the ${width}x$height canvas",
                        )
                    }
                    if (dispose > DISPOSE_PREVIOUS) throw ImageDecodeException("PNG: fcTL dispose_op $dispose")
                    if (blend > BLEND_OVER) throw ImageDecodeException("PNG: fcTL blend_op $blend")
                    // An fcTL *before* IDAT means the default image is also frame 0, whole.
                    if (idat.isEmpty()) {
                        if (fw != width || fh != height) throw ImageDecodeException("PNG: fcTL of ${fw}x$fh for the ${width}x$height default image")
                        defaultImageIsFrame = true
                    }

                    // delay_den 0 means 100 (the field's documented default).
                    val den = if (delayDen == 0) 100 else delayDen
                    val millis = (delayNum.toLong() * 1000 / den).toInt()

                    pending = PendingFrame(fw, fh, fx, fy, millis, dispose, blend)
                }
                else -> {
                    if (raw.size < 4) throw ImageDecodeException("PNG: fdAT length ${raw.size}")
                    if (pending == null) throw ImageDecodeException("PNG: fdAT without a preceding fcTL")
                    // First 4 bytes are the sequence number, the rest is IDAT-shaped data.
                    pendingData.add(Part(data, at + 4, at + raw.size))
                }
            }
        }

        // Set by the first fault in an APNG chunk. The frames so far stay, and the rest of the
        // animation is passed over (#284).
        var animationEnded = false

        // Set when image data may be missing in front of the next IDAT, because its chunk was passed over
        // under another name. Only a checksum over all the data can vouch for what follows (#201).
        var gap = false

        // Passes over the chunk. A salvage verifies it, which skipChunk does not: with a damaged type it may be
        // a tRNS, without which the picture is opaque, or an IDAT. Behind the first IDAT it can only be the
        // latter, and then the data tells whether something is missing (#201).
        fun passOver() {
            if (salvage == null) return skipChunk(r, chunk)
            try {
                verifyCrc(r, chunk.type, r.bytes(chunk.length))
            } catch (e: ImageDecodeException) {
                if (idat.isEmpty()) salvage.report(e)
                gap = true
            }
        }

        // Reads the next chunk, and sets sawEnd when no more are needed.
        fun nextChunk() {
            chunk = readChunkHeader(r)
            if (chunk.type != "IDAT" && idat.isNotEmpty()) gap = true
            if (chunk.type in ANIMATION_CHUNKS) {
                if (!wantAnimation || animationEnded) {
                    skipChunk(r, chunk)
                    return
                }
                // An fcTL opens the next frame. The default image is a whole frame, so any of the
                // three chunks after it ends that one.
                if (chunk.type == "fcTL" || pendingData.firstOrNull() === DEFAULT_IMAGE_MARKER) flushPending()
                // The default image and maxFrames frames are complete, so the rest of the
                // file is not wanted, not even this chunk.
                if (chunk.type == "fcTL" && frames.size >= maxFrames && idat.isNotEmpty()) {
                    sawEnd = true
                    return
                }
                // A chunk cut off by the end of the file is a fault of the file, not of the animation.
                val at = r.pos
                val raw = r.bytes(chunk.length)
                try {
                    verifyCrc(r, chunk.type, raw)
                    animationChunk(raw, at)
                } catch (_: ImageDecodeException) {
                    animationEnded = true
                    pending = null
                    pendingData = ArrayList()
                }
                return
            }
            when (chunk.type) {
                // Outside a palette image it only suggests colours for a small display.
                "PLTE" -> if (colorType != 3) passOver() else {
                    // A second palette would outgrow the alpha array that tRNS sized for the first.
                    if (palette != null) throw ImageDecodeException("PNG: more than one PLTE chunk")
                    if (chunk.length % 3 != 0 || chunk.length > 256 * 3) {
                        throw ImageDecodeException("PNG: PLTE length ${chunk.length} invalid")
                    }
                    val raw = r.bytes(chunk.length)
                    verifyCrc(r, "PLTE", raw)
                    palette = IntArray(raw.size / 3) { i ->
                        val rr = raw[i * 3].toInt() and 0xFF
                        val g = raw[i * 3 + 1].toInt() and 0xFF
                        val b = raw[i * 3 + 2].toInt() and 0xFF
                        (0xFF shl 24) or (rr shl 16) or (g shl 8) or b
                    }
                }
                "tRNS" -> if (!trnsFits(colorType, chunk.length, palette?.size ?: 0)) passOver() else {
                    val raw = r.bytes(chunk.length)
                    try {
                        verifyCrc(r, "tRNS", raw)
                    } catch (e: ImageDecodeException) {
                        if (salvage == null) throw e
                        // Without it the picture still has its colours.
                        salvage.report(e)
                        return
                    }
                    val t = ByteReader(raw)
                    when (colorType) {
                        3 -> paletteAlpha = IntArray(palette!!.size) { if (it < raw.size) raw[it].toInt() and 0xFF else 255 }
                        0 -> trnsGray = t.u16be()
                        else -> { trnsR = t.u16be(); trnsG = t.u16be(); trnsB = t.u16be() }
                    }
                }
                "IDAT" -> {
                    // Of a chunk that the end of the file cuts off, a salvage takes what is there.
                    val toEnd = salvage != null && chunk.length > r.remaining - 4
                    val at = r.pos
                    r.skip(if (salvage != null) minOf(chunk.length, r.remaining) else chunk.length)
                    val raw = Part(data, at, r.pos)
                    // With the end chunk inside it, the file is not cut and the length is wrong.
                    if (sureBytes < 0 && (gap || toEnd && holdsEndChunk(raw))) sureBytes = idat.sumOf { it.size }
                    idat.add(raw)
                    r.require(4)
                    try {
                        verifyCrc(r, "IDAT", data, raw.from, raw.size)
                    } catch (e: ImageDecodeException) {
                        if (salvage == null) throw e
                        salvage.report(e)
                        if (sureBytes < 0) sureBytes = idat.sumOf { it.size } - raw.size
                    }
                    // The default image belongs to the frame opened by the last fcTL,
                    // if that fcTL came first.
                    if (defaultImageIsFrame && pending != null && pendingData.isEmpty()) {
                        pendingData.add(DEFAULT_IMAGE_MARKER)
                    }
                }
                "IEND" -> {
                    r.skip(4)   // CRC of empty data; constant, nothing to protect
                    sawEnd = true
                }
                // Ancillary chunk we don't consume (tEXt, gAMA, pHYs, …).
                else -> passOver()
            }
        }
        while (!sawEnd) {
            try {
                nextChunk()
            } catch (e: ImageDecodeException) {
                if (salvage == null || idat.isEmpty()) throw e
                salvage.report(e)
                break
            }
        }
        flushPending()

        if (colorType == 3 && palette == null) throw ImageDecodeException("PNG: palette image without PLTE")
        if (idat.isEmpty()) throw ImageDecodeException("PNG: no IDAT data")

        // Resolve the default-image placeholder now that IDAT is complete. A frame that never
        // received data is a fault too, and so is one past the count that acTL declares.
        val resolved = frames.takeWhile { it.data.isNotEmpty() }.take(if (declaredFrames > 0) declaredFrames else Int.MAX_VALUE).map { f ->
            Frame(
                f.width, f.height, f.xOffset, f.yOffset,
                f.delayMillis, f.delayCentiseconds, f.disposeOp, f.blendOp,
                f.data.flatMap { part -> if (part === DEFAULT_IMAGE_MARKER) idat else listOf(part) },
            )
        }

        return Png(
            width, height, bitDepth, colorType, channels, interlace,
            palette, paletteAlpha, trnsGray, trnsR, trnsG, trnsB,
            idat, resolved, loopCount, cgbi, sureBytes, salvage != null,
        )
    }

    private val ANIMATION_CHUNKS = setOf("acTL", "fcTL", "fdAT")

    /** Stand-in for "this frame's pixels are the IDAT default image". */
    private val DEFAULT_IMAGE_MARKER = Part(ByteArray(0), 0, 0)

    private class PendingFrame(
        val width: Int,
        val height: Int,
        val xOffset: Int,
        val yOffset: Int,
        val millis: Int,
        val disposeOp: Int,
        val blendOp: Int,
    ) {
        fun toFrame(data: List<Part>): Frame {
            // Same browser rule GIF gets: "as fast as possible" renders at 100 ms.
            val normalised = if (millis <= 10) 100 else millis
            return Frame(
                width, height, xOffset, yOffset,
                normalised, (millis + 5) / 10, disposeOp, blendOp, data,
            )
        }
    }

    // --- compositing ------------------------------------------------------------

    /** The canvas of an APNG, which starts fully transparent. */
    private interface Canvas {
        /** Draws [frame], honouring its blend op. */
        fun draw(frame: Frame, cancel: (() -> Unit)?)

        /** The picture as it stands, never the live canvas. */
        fun shown(): KiteBitmap

        /** Dispose "background": the frame's own rect goes fully transparent. */
        fun clear(frame: Frame)
        fun save()
        fun restore()
    }

    private class Canvas8(private val png: Png, private val hook: FrameHook?) : Canvas {
        private val pixels = IntArray(png.width * png.height)
        private var saved: IntArray? = null

        override fun draw(frame: Frame, cancel: (() -> Unit)?) {
            val src = renderSubImage(png, frame.width, frame.height, frame.data, cancel)
            for (y in 0 until frame.height) {
                var s = y * frame.width
                var d = (frame.yOffset + y) * png.width + frame.xOffset
                for (x in 0 until frame.width) {
                    val sp = src[s++]
                    pixels[d] = if (frame.blendOp == BLEND_SOURCE) sp else sourceOver(sp, pixels[d])
                    d++
                }
            }
        }

        override fun shown(): KiteBitmap = hook.ofCanvas(png.width, png.height, pixels)

        override fun clear(frame: Frame) {
            for (y in 0 until frame.height) {
                val row = (frame.yOffset + y) * png.width + frame.xOffset
                pixels.fill(0, row, row + frame.width)
            }
        }

        override fun save() {
            saved = pixels.copyOf()
        }

        override fun restore() {
            saved?.copyInto(pixels)
        }
    }

    /** The canvas of a 16-bit file whose colour converts, as RGBA at 16 bits: [map] makes the 8-bit frame of it (#326). */
    private class Canvas16(private val png: Png, private val map: (KiteBitmap16) -> KiteBitmap) : Canvas {
        private val samples = ShortArray(png.width * png.height * 4)
        private var saved: ShortArray? = null

        override fun draw(frame: Frame, cancel: (() -> Unit)?) {
            val channels = channels16(png)
            val src = renderSubImage16(png, frame.width, frame.height, frame.data, channels, cancel)
            val pixel = ShortArray(4)
            for (y in 0 until frame.height) for (x in 0 until frame.width) {
                val s = (y * frame.width + x) * channels
                val d = ((frame.yOffset + y) * png.width + frame.xOffset + x) * 4
                for (k in 0 until 3) pixel[k] = src[if (channels <= 2) s else s + k]
                pixel[3] = if (channels % 2 == 0) src[s + channels - 1] else -1
                if (frame.blendOp == BLEND_SOURCE) pixel.copyInto(samples, d) else sourceOver16(pixel, 0, samples, d)
            }
        }

        override fun shown(): KiteBitmap = map(KiteBitmap16(png.width, png.height, 4, samples))

        override fun clear(frame: Frame) {
            for (y in 0 until frame.height) {
                val row = ((frame.yOffset + y) * png.width + frame.xOffset) * 4
                samples.fill(0, row, row + frame.width * 4)
            }
        }

        override fun save() {
            saved = samples.copyOf()
        }

        override fun restore() {
            saved?.copyInto(samples)
        }
    }

    // --- sub-image pipeline -----------------------------------------------------

    /**
     * Inflate, unfilter and expand one sub-image: the whole default image, or a
     * single APNG frame. Every frame shares the file's bit depth, colour type,
     * palette and interlace method; only the dimensions and the data differ.
     */
    private fun renderSubImage(
        png: Png, width: Int, height: Int, parts: List<Part>, cancel: (() -> Unit)?, salvage: Salvage? = null,
    ): IntArray {
        val argb = IntArray(width * height)
        unpack(png, width, height, parts, cancel, salvage) { d, base, w, h, rowBytes, first, step, rowStep ->
            expand(png, d, base, w, h, rowBytes, argb, first, step, rowStep, cancel)
        }
        return argb
    }

    /** The channels [renderSubImage16] gives of [png]. */
    private fun channels16(png: Png): Int = when (png.colorType) {
        0 -> if (png.trnsGray >= 0) 2 else 1
        2 -> if (png.trnsR >= 0) 4 else 3
        3 -> if (png.paletteAlpha != null) 4 else 3
        4 -> 2
        else -> 4
    }

    /** [renderSubImage] at 16 bits, in [channels] samples a pixel. */
    private fun renderSubImage16(png: Png, width: Int, height: Int, parts: List<Part>, channels: Int, cancel: (() -> Unit)?): ShortArray {
        val samples = ShortArray(width * height * channels)
        unpack(png, width, height, parts, cancel, null) { d, base, w, h, rowBytes, first, step, rowStep ->
            expand16(png, d, base, w, h, rowBytes, samples, channels, first, step, rowStep, cancel)
        }
        return samples
    }

    /** What takes unfiltered rows: [height] rows from [base] in [d], with the final index of the first pixel and the steps to the next pixel and row. */
    private fun interface Region {
        fun take(d: ByteArray, base: Int, width: Int, height: Int, rowBytes: Int, first: Int, step: Int, rowStep: Int)
    }

    /** The bytes of a row of [w] pixels, without its filter byte. */
    private fun rowBytesFor(png: Png, w: Int) = ((w.toLong() * png.channels * png.bitDepth + 7) / 8).toInt()

    /** The filter's "previous pixel" step: whole bytes for depths >= 8, one byte for packed sub-byte rows (the filters operate on bytes, not samples). */
    private fun filterUnit(png: Png) = maxOf(1, (png.channels * png.bitDepth) / 8)

    /**
     * How many bytes [width] by [height] pixels inflate to, which the header says exactly: each row is one filter
     * byte and its samples. Interlaced files are the sum over the seven Adam7 passes, each an independent
     * sub-image with its own filter bytes.
     */
    private fun inflatedSize(png: Png, width: Int, height: Int): Long {
        var total = 0L
        if (png.interlace == 0) {
            total = height.toLong() * (1 + rowBytesFor(png, width))
        } else {
            for (p in 0 until 7) {
                val wp = passWidth(width, p)
                val hp = passHeight(height, p)
                if (wp > 0 && hp > 0) total += hp.toLong() * (1 + rowBytesFor(png, wp))
            }
        }
        if (total > MAX_ARRAY) throw ImageDecodeException("PNG: $total inflated bytes do not fit in one array")
        return total
    }

    /**
     * Inflates and unfilters [parts], handing [region] the unfiltered rows with their place in the picture. The
     * steps are numbers and not a function of x and y, which would box three objects a pixel (#280). [cancel] runs
     * for every 64 KiB of rows or 64 of them (#123), and as often while they expand (#227).
     * With [salvage], the rows that can be read come, from the top of the picture or pass.
     */
    private fun unpack(png: Png, width: Int, height: Int, parts: List<Part>, cancel: (() -> Unit)?, salvage: Salvage?, region: Region) {
        if (salvage != null) return salvageRows(png, width, height, parts, cancel, salvage, region)
        val rows = RowReader(png, parts, inflatedSize(png, width, height), cancel)
        if (png.interlace == 0) {
            rows.read(width, height, height, 0, 1, width, region)
        } else {
            // Adam7: each pass unfilters and expands independently, scattering its
            // pixels to (xStart + x*xStep, yStart + y*yStep) in the final image.
            for (p in 0 until 7) {
                val wp = passWidth(width, p)
                val hp = passHeight(height, p)
                if (wp == 0 || hp == 0) continue
                rows.read(wp, hp, hp, PASS_Y_START[p] * width + PASS_X_START[p], PASS_X_STEP[p], PASS_Y_STEP[p] * width, region)
            }
        }
        rows.end()
    }

    /** [parts] one after the other, read from the file in place. */
    private class PartsSource(private val parts: List<Part>, private val cancel: (() -> Unit)?) : ByteSource {
        private var part = 0
        private var at = parts[0].from

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            // Blocks without output come this way too.
            cancel?.invoke()
            while (at == parts[part].until) {
                if (part == parts.lastIndex) return -1
                at = parts[++part].from
            }
            val n = minOf(length, parts[part].until - at)
            parts[part].bytes.copyInto(into, offset, at, at + n)
            at += n
            return n
        }
    }

    /**
     * The rows of [parts], inflated as they are read and unfiltered a band at a time, so that only the band and the
     * row above it are in memory (#331). [expected] is the size of all of them.
     */
    private class RowReader(private val png: Png, private val parts: List<Part>, private val expected: Long, private val cancel: (() -> Unit)?) {
        private val source by lazy(LazyThreadSafetyMode.NONE) {
            val limits = ArchiveLimits {
                maxUncompressedBytes = expected
                maxCompressionRatio = Int.MAX_VALUE
            }
            when {
                // A streaming inflater takes 256 KiB, too much for each of many small frames.
                expected <= BAND_BYTES -> ByteSource.of(small(limits))
                png.cgbi -> InflateSource(limits, trailer = 0) { PartsSource(parts, cancel) }
                else -> Zlib.source(limits) { PartsSource(parts, cancel) }
            }
        }

        /** All the rows of a small picture. */
        private fun small(bounds: ArchiveLimits): ByteArray {
            val compressed = concat(parts)
            if (!png.cgbi) return Zlib.decompress(compressed, maximumSize = expected, cancel = cancel, checkAdler = false)
            return Inflate.inflate(compressed, InflateOptions {
                limits = bounds
                sizeHint = expected
                allowTrailingData = true
                if (cancel != null) onBlock = InflateBlockListener { _, _ -> cancel() }
            }).output
        }

        private var inflated = 0L

        /**
         * Hands [region] rows of [w] pixels up to row [until] of an image or pass of [h] rows. The pixels are to go to
         * [first], [step] apart, and the rows [rowStep] apart. Rows above [from] are read and not handed on.
         */
        fun read(w: Int, h: Int, until: Int, first: Int, step: Int, rowStep: Int, region: Region, from: Int = 0) {
            val rowBytes = rowBytesFor(png, w)
            val stride = 1 + rowBytes
            val most = minOf(h, 64, maxOf(1, BAND_BYTES / stride))
            // The row above a band stays in front of it.
            val band = ByteArray((stride.toLong() * (1 + most)).let { if (it > MAX_ARRAY) throw ImageDecodeException("PNG: rows of $rowBytes bytes do not fit in memory") else it.toInt() })
            var y = 0
            // CgBI colour is made ordinary in place, and the filters of the next row run on the stored bytes.
            val stored = if (png.cgbi) ByteArray(stride) else null
            while (y < until) {
                val rows = minOf(most, until - y)
                fill(band, stride, rows * stride)
                val done = unfilter(band, stride, rows, rowBytes, filterUnit(png), cancel, top = y)
                if (done < rows) throw badFilter(band[(1 + done) * stride], y + done)
                stored?.let { band.copyInto(it, 0, rows * stride, (rows + 1) * stride) }
                val skip = (from - y).coerceIn(0, rows)
                if (skip < rows) {
                    if (png.cgbi) cgbiToRgb(png, band, (1 + skip) * stride, w, rows - skip, rowBytes)
                    region.take(band, (1 + skip) * stride, w, rows - skip, rowBytes, first + (y + skip) * rowStep, step, rowStep)
                }
                if (stored != null) stored.copyInto(band) else band.copyInto(band, 0, rows * stride, (rows + 1) * stride)
                y += rows
            }
        }

        private fun fill(into: ByteArray, offset: Int, length: Int) {
            var at = 0
            try {
                while (at < length) {
                    if (at > 0) cancel?.invoke()
                    val n = source.read(into, offset + at, minOf(length - at, BAND_BYTES))
                    if (n < 0) throw ImageDecodeException("PNG: inflated to $inflated bytes, expected $expected")
                    at += n
                    inflated += n
                }
            } catch (e: ArchiveException) {
                throw inflateFailed(e)
            }
        }

        /** Checks that the data ends with the last row. A wrong Adler-32 and bytes after the stream are let through. */
        fun end() {
            try {
                source.read(ByteArray(1), 0, 1)
            } catch (e: ArchiveException) {
                throw inflateFailed(e)
            }
        }
    }

    private fun inflateFailed(e: ArchiveException) = ImageDecodeException("PNG: IDAT inflate failed: ${e.message}", e)

    private fun badFilter(type: Byte, row: Int) = ImageDecodeException("PNG: unknown filter type ${type.toInt() and 0xFF} in row $row")

    /** [unpack] for a file that may be damaged. It unpacks into one array, since the faults decide which rows of it to trust. */
    private fun salvageRows(png: Png, width: Int, height: Int, parts: List<Part>, cancel: (() -> Unit)?, salvage: Salvage, region: Region) {
        val expected = inflatedSize(png, width, height)
        var sure = expected
        val inflated = inflatePart(png, concat(parts), expected, cancel, salvage) { sure = it }
        salvage.start(height)
        var stopped = false

        // Unfilters the [h] rows at [ofs] and hands them on. In the picture they are [yStep] apart from [yStart] on.
        fun rows(ofs: Int, w: Int, h: Int, rowBytes: Int, yStart: Int, yStep: Int, first: Int, step: Int) {
            fun whole(bytes: Long) = ((bytes - ofs) / (1 + rowBytes)).coerceIn(0, h.toLong()).toInt()
            val there = if (stopped) 0 else whole(inflated.size.toLong())
            val done = unfilter(inflated, ofs, there, rowBytes, filterUnit(png), cancel)
            if (done < there) {
                salvage.report(badFilter(inflated[ofs + done * (1 + rowBytes)], done))
                stopped = true
            }
            if (png.cgbi) cgbiToRgb(png, inflated, ofs, w, done, rowBytes)
            for (y in minOf(done, whole(sure)) until h) salvage.lose(yStart + y * yStep)
            loseBadIndices(png, inflated, ofs, w, done, rowBytes) { y, e ->
                salvage.report(e)
                salvage.lose(yStart + y * yStep)
            }
            region.take(inflated, ofs, w, done, rowBytes, first, step, yStep * width)
        }

        if (png.interlace == 0) {
            rows(0, width, height, rowBytesFor(png, width), 0, 1, 0, 1)
        } else {
            var ofs = 0
            for (p in 0 until 7) {
                val wp = passWidth(width, p)
                val hp = passHeight(height, p)
                if (wp == 0 || hp == 0) continue
                val rb = rowBytesFor(png, wp)
                rows(ofs, wp, hp, rb, PASS_Y_START[p], PASS_Y_STEP[p], PASS_Y_START[p] * width + PASS_X_START[p], PASS_X_STEP[p])
                ofs += hp * (1 + rb)
            }
        }
    }

    /**
     * What [compressed] gives before its first fault, at most one byte past [expected]. [sure] takes how
     * many bytes of it the checksums vouch for: all, unless [Png.sureBytes] doubts some. Then it is what the
     * DEFLATE blocks before those gave, or all again if the Adler-32 of the whole data is right.
     */
    private fun inflatePart(
        png: Png, compressed: ByteArray, expected: Long, cancel: (() -> Unit)?, salvage: Salvage, sure: (Long) -> Unit,
    ): ByteArray {
        val doubted = png.sureBytes >= 0
        val most = minOf(expected + 1, MAX_ARRAY)
        var before = 0L
        var blockStart = 0
        val options = InflateOptions {
            limits = ArchiveLimits { maxUncompressedBytes = most }
            stopAfterBytes = most
            sizeHint = expected
            allowTrailingData = true
            keepPartialOutput = true
            verifyChecksum = doubted
            onBlock = InflateBlockListener { read, written ->
                blockStart = read
                if (read <= png.sureBytes) before = written
                cancel?.invoke()
            }
        }
        val result = try {
            if (png.cgbi) Inflate.inflate(compressed, options) else ArchiveZlib.decompress(compressed, options)
        } catch (e: ArchiveException) {
            salvage.report(ImageDecodeException("PNG: IDAT inflate failed: ${e.message}", e))
            sure(0)
            return ByteArray(0)
        }
        val tail = cutStoredBlock(compressed, result.error, blockStart, most - result.output.size)
        val output = if (tail.isEmpty()) result.output else result.output + tail
        val size = output.size.toLong()
        result.error?.let { salvage.report(ImageDecodeException("PNG: IDAT inflate failed: ${it.message}", it)) }
        if (size != expected) {
            salvage.report(ImageDecodeException("PNG: inflated to ${if (size > expected) "more than " else ""}${minOf(size, expected)} bytes, expected $expected"))
        }
        if (!doubted || !png.cgbi && result.error == null && size == expected) {
            sure(size)
        } else {
            // A CgBI file has no Adler-32, so nothing above may have noticed.
            salvage.report(ImageDecodeException("PNG: image data is missing before an IDAT chunk"))
            sure(before)
        }
        return output
    }

    /**
     * The bytes, [most] at the most, of a stored block that the end of [compressed] cuts off. ArchiveKodec
     * gives none of them, and its [error] then points right behind the length and its complement. These are
     * 4 bytes, and stand at [blockStart] or one byte after it, as the 3 bits before them may be in the byte that
     * the last block ends in. The place tells them from a header that is cut itself, and the bytes would not:
     * a flush leaves 00 00 FF FF in front of it, and pixels can be FF FF 00 00. For a cut block of another
     * kind the error points at the end, where nothing is left to take.
     */
    private fun cutStoredBlock(compressed: ByteArray, error: ArchiveException?, blockStart: Int, most: Long): ByteArray {
        val at = (error as? InflateException)?.takeIf { it.error == InflateError.DATA_DID_NOT_TERMINATE }?.offset ?: return ByteArray(0)
        if (at - blockStart !in 4..5 || at >= compressed.size) return ByteArray(0)
        val from = at.toInt()
        val length = (compressed[from - 4].toInt() and 0xFF) or ((compressed[from - 3].toInt() and 0xFF) shl 8)
        if (length <= compressed.size - from) return ByteArray(0)
        return compressed.copyOfRange(from, from + minOf((compressed.size - from).toLong(), most).toInt())
    }

    /** Calls [lose] for each of the [height] rows at [base] that names a colour outside the palette. */
    private inline fun loseBadIndices(
        png: Png, d: ByteArray, base: Int, width: Int, height: Int, rowBytes: Int, lose: (Int, ImageDecodeException) -> Unit,
    ) {
        val entries = png.palette?.size ?: return
        if (entries >= 1 shl png.bitDepth) return
        for (y in 0 until height) {
            val rowStart = base + y * (1 + rowBytes) + 1
            for (x in 0 until width) {
                val index = sample(d, rowStart, x, png.bitDepth)
                if (index >= entries) {
                    lose(y, badIndex(index, entries))
                    break
                }
            }
        }
    }

    /**
     * The unfiltered rows of a CgBI region at [base] made ordinary: BGR and BGRA become RGB and
     * RGBA, and premultiplied colour is divided by its alpha, rounded, with no colour under an
     * alpha of 0. Filters run on the stored bytes, so this follows the unfiltering.
     */
    private fun cgbiToRgb(png: Png, d: ByteArray, base: Int, width: Int, height: Int, rowBytes: Int) {
        if (png.colorType != 2 && png.colorType != 6) return
        val n = png.channels
        val alpha = png.colorType == 6
        for (y in 0 until height) {
            var at = base + y * (1 + rowBytes) + 1
            repeat(width) {
                val b = d[at].toInt() and 0xFF
                var g = d[at + 1].toInt() and 0xFF
                var r = d[at + 2].toInt() and 0xFF
                var blue = b
                if (alpha) {
                    val a = d[at + 3].toInt() and 0xFF
                    r = unpremultiply(r, a)
                    g = unpremultiply(g, a)
                    blue = unpremultiply(blue, a)
                }
                d[at] = r.toByte()
                d[at + 1] = g.toByte()
                d[at + 2] = blue.toByte()
                at += n
            }
        }
    }

    private fun unpremultiply(v: Int, a: Int): Int = if (a == 0) 0 else minOf(255, (v * 255 + a / 2) / a)

    // Adam7 pass geometry (PNG spec §8.2).
    private val PASS_X_START = intArrayOf(0, 4, 0, 2, 0, 1, 0)
    private val PASS_Y_START = intArrayOf(0, 0, 4, 0, 2, 0, 1)
    private val PASS_X_STEP = intArrayOf(8, 8, 4, 4, 2, 2, 1)
    private val PASS_Y_STEP = intArrayOf(8, 8, 8, 4, 4, 2, 2)

    private fun passWidth(w: Int, p: Int): Int {
        val start = PASS_X_START[p]
        val step = PASS_X_STEP[p]
        return if (w <= start) 0 else (w - start + step - 1) / step
    }

    private fun passHeight(h: Int, p: Int): Int {
        val start = PASS_Y_START[p]
        val step = PASS_Y_STEP[p]
        return if (h <= start) 0 else (h - start + step - 1) / step
    }

    // -------------------------------------------------------------------------

    private class ChunkHeader(val length: Int, val type: String)

    private fun readChunkHeader(r: ByteReader): ChunkHeader {
        val length = r.u32be()
        if (length < 0 || length > Int.MAX_VALUE.toLong()) {
            throw ImageDecodeException("PNG: chunk length $length out of range")
        }
        val type = buildString {
            repeat(4) {
                val c = r.u8()
                if (c !in 0x41..0x7A) throw ImageDecodeException("PNG: corrupt chunk type byte $c")
                append(c.toChar())
            }
        }
        return ChunkHeader(length.toInt(), type)
    }

    /** Pass over the data and CRC of [chunk] without verifying: see class doc. */
    private fun skipChunk(r: ByteReader, chunk: ChunkHeader) {
        r.skip(chunk.length)
        r.skip(4)
    }

    /** Whether the length and type of an `IEND` chunk stand in [data]. */
    private fun holdsEndChunk(part: Part): Boolean {
        val data = part.bytes
        for (at in part.from + 7 until part.until) {
            if (data[at] != 'D'.code.toByte() || data[at - 1] != 'N'.code.toByte()) continue
            if (data[at - 2] != 'E'.code.toByte() || data[at - 3] != 'I'.code.toByte()) continue
            if ((at - 7..at - 4).all { data[it].toInt() == 0 }) return true
        }
        return false
    }

    /** Consume the 4-byte chunk CRC and check it against type + data. */
    private fun verifyCrc(r: ByteReader, type: String, chunkData: ByteArray, from: Int = 0, length: Int = chunkData.size) {
        val stored = r.u32be()
        val crc = Crc32()
        crc.update(ByteArray(4) { type[it].code.toByte() })
        crc.update(chunkData, from, length)
        if (crc.value() != stored) {
            throw ImageDecodeException(
                "PNG: CRC mismatch in $type chunk (corrupt file)",
            )
        }
    }

    private fun concat(parts: List<Part>): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var at = 0
        for (p in parts) {
            p.bytes.copyInto(out, at, p.from, p.until)
            at += p.size
        }
        return out
    }

    /**
     * Reverse the per-row filters in place for a region starting at [base]
     * (the whole image, or one Adam7 pass). Layout: `height` rows of
     * `1 + rowBytes`, first byte = filter type. After this runs, the filter bytes
     * are stale and the sample bytes are raw. The region starts at row [top] of the image or pass, and
     * the row above it, if there is one, lies in front of [base]. Returns the row of the region it stops
     * at for an unknown filter type, or [height].
     */
    private fun unfilter(d: ByteArray, base: Int, height: Int, rowBytes: Int, fUnit: Int, cancel: (() -> Unit)?, top: Int = 0): Int {
        for (row in 0 until height) {
            val y = top + row
            if ((y and 63) == 0) cancel?.invoke()
            val rowStart = base + row * (1 + rowBytes) + 1
            val prevStart = rowStart - (1 + rowBytes)
            val filter = d[rowStart - 1].toInt() and 0xFF

            when (filter) {
                0 -> Unit
                1 -> { // Sub: + raw[x - fUnit]
                    for (i in fUnit until rowBytes) {
                        d[rowStart + i] = (d[rowStart + i] + d[rowStart + i - fUnit]).toByte()
                    }
                }
                2 -> { // Up: + prior[x]
                    if (y > 0) for (i in 0 until rowBytes) {
                        d[rowStart + i] = (d[rowStart + i] + d[prevStart + i]).toByte()
                    }
                }
                3 -> { // Average: + floor((left + up) / 2)
                    for (i in 0 until rowBytes) {
                        val left = if (i >= fUnit) d[rowStart + i - fUnit].toInt() and 0xFF else 0
                        val up = if (y > 0) d[prevStart + i].toInt() and 0xFF else 0
                        d[rowStart + i] = (d[rowStart + i] + ((left + up) ushr 1)).toByte()
                    }
                }
                4 -> { // Paeth
                    for (i in 0 until rowBytes) {
                        val a = if (i >= fUnit) d[rowStart + i - fUnit].toInt() and 0xFF else 0
                        val b = if (y > 0) d[prevStart + i].toInt() and 0xFF else 0
                        val c = if (y > 0 && i >= fUnit) d[prevStart + i - fUnit].toInt() and 0xFF else 0
                        val p = a + b - c
                        val pa = if (p >= a) p - a else a - p
                        val pb = if (p >= b) p - b else b - p
                        val pc = if (p >= c) p - c else c - p
                        val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                        d[rowStart + i] = (d[rowStart + i] + pred).toByte()
                    }
                }
                else -> return row
            }
        }
        return height
    }

    /** Sample number [s] of the row at [rowStart], at its native depth of [bitDepth] bits. */
    private fun sample(d: ByteArray, rowStart: Int, s: Int, bitDepth: Int): Int = when (bitDepth) {
        8 -> d[rowStart + s].toInt() and 0xFF
        16 -> ((d[rowStart + s * 2].toInt() and 0xFF) shl 8) or (d[rowStart + s * 2 + 1].toInt() and 0xFF)
        else -> {
            val bitPos = s * bitDepth
            val byte = d[rowStart + (bitPos ushr 3)].toInt() and 0xFF
            val shift = 8 - bitDepth - (bitPos and 7)
            (byte ushr shift) and ((1 shl bitDepth) - 1)
        }
    }

    /**
     * Expand an unfiltered region ([width]×[height] pixels starting at [base]) into
     * [argb]: its first pixel at [first], the next ones [step] apart and the rows [rowStep]
     * apart, which is 1 and the image's width for normal files and the pass scatter for Adam7.
     */
    private fun expand(
        png: Png,
        d: ByteArray, base: Int, width: Int, height: Int, rowBytes: Int,
        argb: IntArray,
        first: Int, step: Int, rowStep: Int,
        cancel: (() -> Unit)?,
    ) {
        for (y in 0 until height) {
            if (y and 63 == 0) cancel?.invoke()
            val rowStart = base + y * (1 + rowBytes) + 1
            val at = first + y * rowStep
            if (png.bitDepth == 8) expandRow8(png, d, rowStart, width, argb, at, step) else expandRow(png, d, rowStart, width, argb, at, step)
        }
    }

    /** One row of 8-bit samples, the depth nearly every file has, in a loop of its own for each colour type. */
    private fun expandRow8(png: Png, d: ByteArray, rowStart: Int, width: Int, argb: IntArray, first: Int, step: Int) {
        var s = rowStart
        var at = first
        when (png.colorType) {
            0 -> {
                val key = png.trnsGray
                repeat(width) {
                    val g = d[s++].toInt() and 0xFF
                    argb[at] = (if (g == key) 0 else 0xFF shl 24) or (g * 0x010101)
                    at += step
                }
            }
            2 -> {
                val keyR = png.trnsR
                val keyG = png.trnsG
                val keyB = png.trnsB
                repeat(width) {
                    val r = d[s].toInt() and 0xFF
                    val g = d[s + 1].toInt() and 0xFF
                    val b = d[s + 2].toInt() and 0xFF
                    s += 3
                    argb[at] = (if (r == keyR && g == keyG && b == keyB) 0 else 0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    at += step
                }
            }
            3 -> {
                val colours = png.colours!!
                repeat(width) {
                    val index = d[s++].toInt() and 0xFF
                    if (index >= colours.size) throw badIndex(index, colours.size)
                    argb[at] = colours[index]
                    at += step
                }
            }
            4 -> repeat(width) {
                argb[at] = (d[s + 1].toInt() shl 24) or ((d[s].toInt() and 0xFF) * 0x010101)
                s += 2
                at += step
            }
            else -> repeat(width) {
                argb[at] = (d[s + 3].toInt() shl 24) or ((d[s].toInt() and 0xFF) shl 16) or
                    ((d[s + 1].toInt() and 0xFF) shl 8) or (d[s + 2].toInt() and 0xFF)
                s += 4
                at += step
            }
        }
    }

    /** [expandRow8] at every other depth: 1, 2 and 4 bits, and 16. */
    private fun expandRow(png: Png, d: ByteArray, rowStart: Int, width: Int, argb: IntArray, first: Int, step: Int) {
        val bitDepth = png.bitDepth

        // Scale a native-depth sample to 8-bit by replication, or a 16-bit one to its high
        // byte. A color key compares the native sample.
        fun scale(v: Int): Int = when (bitDepth) {
            1 -> v * 255
            2 -> v * 85
            4 -> v * 17
            else -> v ushr 8
        }

        var at = first
        when (png.colorType) {
            0 -> for (x in 0 until width) {
                val raw = sample(d, rowStart, x, bitDepth)
                argb[at] = (if (raw == png.trnsGray) 0 else 0xFF shl 24) or (scale(raw) * 0x010101)
                at += step
            }
            2 -> for (x in 0 until width) {
                val rr = sample(d, rowStart, x * 3, bitDepth)
                val gg = sample(d, rowStart, x * 3 + 1, bitDepth)
                val bb = sample(d, rowStart, x * 3 + 2, bitDepth)
                val a = if (rr == png.trnsR && gg == png.trnsG && bb == png.trnsB) 0 else 0xFF
                argb[at] = (a shl 24) or (scale(rr) shl 16) or (scale(gg) shl 8) or scale(bb)
                at += step
            }
            3 -> {
                val colours = png.colours!!
                for (x in 0 until width) {
                    val index = sample(d, rowStart, x, bitDepth)
                    if (index >= colours.size) throw badIndex(index, colours.size)
                    argb[at] = colours[index]
                    at += step
                }
            }
            4 -> for (x in 0 until width) {
                val g = scale(sample(d, rowStart, x * 2, bitDepth))
                val a = scale(sample(d, rowStart, x * 2 + 1, bitDepth))
                argb[at] = (a shl 24) or (g * 0x010101)
                at += step
            }
            else -> for (x in 0 until width) {
                val rr = scale(sample(d, rowStart, x * 4, bitDepth))
                val gg = scale(sample(d, rowStart, x * 4 + 1, bitDepth))
                val bb = scale(sample(d, rowStart, x * 4 + 2, bitDepth))
                val aa = scale(sample(d, rowStart, x * 4 + 3, bitDepth))
                argb[at] = (aa shl 24) or (rr shl 16) or (gg shl 8) or bb
                at += step
            }
        }
    }

    private fun badIndex(index: Int, entries: Int) = ImageDecodeException("PNG: palette index $index out of $entries entries")

    /**
     * [expand] at 16 bits a sample into [out], [channels] a pixel: narrower samples and
     * palette entries replicate up (an 8-bit `v` becomes `v * 257`), and a color key
     * gives an alpha of 0 or 65535.
     */
    private fun expand16(
        png: Png,
        d: ByteArray, base: Int, width: Int, height: Int, rowBytes: Int,
        out: ShortArray,
        channels: Int,
        first: Int, step: Int, rowStep: Int,
        cancel: (() -> Unit)?,
    ) {
        val stride = 1 + rowBytes
        val bitDepth = png.bitDepth

        fun scale(v: Int): Int = when (bitDepth) {
            1 -> v * 65535
            2 -> v * 21845
            4 -> v * 4369
            8 -> v * 257
            else -> v
        }

        for (y in 0 until height) {
            if (y and 63 == 0) cancel?.invoke()
            val rowStart = base + y * stride + 1
            var at = (first + y * rowStep) * channels
            for (x in 0 until width) {
                when (png.colorType) {
                    0 -> {
                        val raw = sample(d, rowStart, x, bitDepth)
                        out[at] = scale(raw).toShort()
                        if (channels == 2) out[at + 1] = (if (raw == png.trnsGray) 0 else 65535).toShort()
                    }
                    2 -> {
                        val rr = sample(d, rowStart, x * 3, bitDepth)
                        val gg = sample(d, rowStart, x * 3 + 1, bitDepth)
                        val bb = sample(d, rowStart, x * 3 + 2, bitDepth)
                        out[at] = scale(rr).toShort()
                        out[at + 1] = scale(gg).toShort()
                        out[at + 2] = scale(bb).toShort()
                        if (channels == 4) {
                            out[at + 3] = (if (rr == png.trnsR && gg == png.trnsG && bb == png.trnsB) 0 else 65535).toShort()
                        }
                    }
                    3 -> {
                        val pal = png.palette!!
                        val idx = sample(d, rowStart, x, bitDepth)
                        if (idx >= pal.size) throw badIndex(idx, pal.size)
                        val p = pal[idx]
                        out[at] = (((p ushr 16) and 0xFF) * 257).toShort()
                        out[at + 1] = (((p ushr 8) and 0xFF) * 257).toShort()
                        out[at + 2] = ((p and 0xFF) * 257).toShort()
                        if (channels == 4) out[at + 3] = ((png.paletteAlpha!![idx]) * 257).toShort()
                    }
                    4 -> {
                        out[at] = scale(sample(d, rowStart, x * 2, bitDepth)).toShort()
                        out[at + 1] = scale(sample(d, rowStart, x * 2 + 1, bitDepth)).toShort()
                    }
                    else -> for (c in 0 until 4) out[at + c] = scale(sample(d, rowStart, x * 4 + c, bitDepth)).toShort()
                }
                at += step * channels
            }
        }
    }
}
