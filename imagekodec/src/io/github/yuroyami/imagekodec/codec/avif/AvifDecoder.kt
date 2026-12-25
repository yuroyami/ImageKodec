package io.github.yuroyami.imagekodec.codec.avif

import io.github.yuroyami.imagekodec.internal.FrameGuard
import io.github.yuroyami.imagekodec.internal.DecodedFrames
import io.github.yuroyami.imagekodec.internal.FrameHook
import io.github.yuroyami.imagekodec.internal.keptPixels
import io.github.yuroyami.imagekodec.internal.kept
import io.github.yuroyami.imagekodec.internal.ofFresh
import io.github.yuroyami.imagekodec.AuxiliaryImage
import io.github.yuroyami.imagekodec.BandScaler
import io.github.yuroyami.imagekodec.ColorProfile
import io.github.yuroyami.imagekodec.ExperimentalHeifCodecApi
import io.github.yuroyami.imagekodec.HeifCodec
import io.github.yuroyami.imagekodec.HeifCodecInfo
import io.github.yuroyami.imagekodec.HeifCodecSession
import io.github.yuroyami.imagekodec.HeifGainMap
import io.github.yuroyami.imagekodec.HeifPictureCheck
import io.github.yuroyami.imagekodec.HeifPlanes
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.ImageFormat
import io.github.yuroyami.imagekodec.ImageInfo
import io.github.yuroyami.imagekodec.ImageTooLargeException
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteBitmap16
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.codec.AppleMakerNote
import io.github.yuroyami.imagekodec.codec.MetadataIo
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.ALPHA_URN
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.ALPHA_URN_HEVC
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.ALTR
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.AUXL
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.DIMG
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.GRID
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.HVC1
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.HVCC
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.IDEN
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.MIAF
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.LHV1
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.IOVL
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.PREM
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.SATO
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.THMB
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer.Companion.TMAP

/**
 * AVIF (AV1 Image File Format 1.1) and HEIC: picks what to show, decodes its coded data, builds a
 * derived image from its inputs, converts it to RGB and joins its alpha.
 *
 * What to show follows libavif: the major brand `avif` shows the primary item, `avis` the image
 * sequence, and any other brand the sequence when the file has one ([AvifContainer.shownTrack]).
 * Of the primary item, it shows the first item of the primary item's `altr` group this reader can
 * show. A `grid` joins its tiles before the conversion to RGB, as libavif and libheif do; a
 * sample transform (`sato`) computes its samples from its inputs'; a tone-mapped image (`tmap`)
 * shows its base image, as a reader that does not tone map does; and an overlay (`iovl`) draws
 * its inputs in RGB on its canvas.
 *
 * The clean aperture (`clap`) crops the image. Rotation (`irot`) and mirroring (`imir`) are to an
 * AVIF what the EXIF orientation is to a JPEG, so they are reported as [ImageInfo.orientation]
 * and applied when a caller asks. All three apply in the order MIAF fixes: crop, rotate, mirror.
 */
@OptIn(ExperimentalHeifCodecApi::class)
internal object AvifDecoder {

    /** What [decode] shows, and what [probe] says of it. */
    private class Plan(
        val c: AvifContainer,
        val item: AvifItem?,
        val track: AvifTrack?,
        val alphaItem: AvifItem?,
        val alphaTrack: AvifTrack?,
        val premultiplied: Boolean,
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val crop: IntArray?,
        val orientation: Orientation,
        val frameCount: Int,
        val loopCount: Long,
        val icc: ByteArray?,
        val cicp: AvifCicp?,
        val unsupported: String?,
        val contentLight: IntArray? = null,
        val masteringDisplay: IntArray? = null,
        /** What the plan's item is made of, for an item. */
        val shown: Shown? = null,
        /** Whether the canvas of an overlay is not opaque where no input covers it (#249). */
        val clearCanvas: Boolean = false,
    ) {
        /** What the file declares: an alpha image or track, or a canvas that is not opaque. An input's alpha shows the canvas. */
        val hasAlpha: Boolean get() = alphaItem != null || alphaTrack != null || clearCanvas
    }

    /**
     * An item and what stands between it and its samples. A derived image takes the output images of its inputs, which
     * are their reconstructed images after their own transforms (ISO/IEC 23008-12 6.3). An `iden` item and a tone-mapped
     * one add no samples, so the item shows those of [core], the first item under it of another type, after the
     * transforms [steps]: the core's first, then those of each `iden` above it (#247).
     *
     * [alpha] is the alpha image of the item, or of its base image for a tone-mapped one. It covers the picture after
     * the first [alphaSteps] of the transforms.
     */
    class Shown(
        val core: AvifItem,
        val steps: List<AvifProperty>,
        val alpha: AvifItem?,
        val alphaSteps: List<AvifProperty>,
        val premultiplied: Boolean,
    )

    fun probe(data: ByteArray): ImageInfo = labelled(data) {
        val p = plan(data, probing = true)
        val pages = if (p.track != null) emptyList() else pageItems(p.c)
        info(data, p, maxOf(1, pages.size)).also { info ->
            stereoPair(p.c, pages)?.let { (left, right) ->
                info.stereoLeftPage = left
                info.stereoRightPage = right
            }
        }
    }

    /** What [probe] says of page [page], a top-level image of the file (#168). */
    fun probePage(data: ByteArray, page: Int): ImageInfo = labelled(data) {
        if (page == 0) return@labelled probe(data)
        val c = AvifContainer.parse(data)
        val pages = pageItems(c)
        require(page < pages.size) { "page $page asked of a HEIF file of ${maxOf(1, pages.size)} pages" }
        info(data, itemPlan(c, base(c, pages[page], 0)), pages.size, page)
    }

    /** Page [page] of [data], at 16 bits with [wide] and else at 8: the primary image for 0, else another top-level image (#168). */
    fun decodePage(data: ByteArray, page: Int, wide: Boolean, cancel: (() -> Unit)?): Pair<KiteBitmap?, KiteBitmap16?> = labelled(data) {
        val p = if (page == 0) {
            plan(data, probing = false)
        } else {
            val c = AvifContainer.parse(data)
            val pages = pageItems(c)
            require(page < pages.size) { "page $page asked of a HEIF file of ${maxOf(1, pages.size)} pages" }
            itemPlan(c, base(c, pages[page], 0))
        }
        val r = render(p, wide, cancel)
        r.narrow to r.wide
    }

    /**
     * The top-level images of a HEIF file, the primary first: image items that are not hidden and
     * that no thumbnail, auxiliary, description or derivation reference uses, and of an `altr`
     * group only the member the primary is (#168).
     */
    private fun pageItems(c: AvifContainer): List<AvifItem> {
        val used = HashSet<Long>()
        for (r in c.references) {
            when (r.type) {
                THMB, AUXL, AvifContainer.CDSC -> used += r.from
                DIMG -> used.addAll(r.to.toList())
            }
        }
        for (g in c.groups) if (g.type == ALTR) used.addAll(g.entities.filter { it != c.primary })
        val images = c.items.values.filter { item ->
            !item.hidden && item.id !in used &&
                (item.type in DERIVED_TYPES || codecOf(item) != null || item.type == HVC1 || item.type == LHV1)
        }
        val primary = images.firstOrNull { it.id == c.primary }
        return listOfNotNull(primary) + images.filter { it !== primary }.sortedBy { it.id }
    }

    /** The pages of the left and right images of a `ster` entity group, ISO/IEC 23008-12 6.8.6.2. */
    private fun stereoPair(c: AvifContainer, pages: List<AvifItem>): Pair<Int, Int>? {
        val group = c.groups.firstOrNull { it.type == STER && it.entities.size == 2 } ?: return null
        val left = pages.indexOfFirst { it.id == group.entities[0] }
        val right = pages.indexOfFirst { it.id == group.entities[1] }
        return if (left >= 0 && right >= 0) left to right else null
    }

    private val STER = fourcc("ster")

    /** The description [probe] gives of plan [p]. */
    private fun info(data: ByteArray, p: Plan, pageCount: Int, page: Int = 0): ImageInfo {
        val owners = if (page == 0) primaryImages(p.c) else listOfNotNull(p.item)
        val thumb = thumbnails(p.c, owners).maxByOrNull { it.second.first.toLong() * it.second.second }
        return ImageInfo(
            format = AvifContainer.heifFormat(data) ?: ImageFormat.AVIF,
            width = p.crop?.get(2) ?: p.width,
            height = p.crop?.get(3) ?: p.height,
            bitDepth = p.bitDepth,
            hasAlpha = p.hasAlpha,
            frameCount = p.frameCount,
            loopCount = p.loopCount,
            orientation = p.orientation,
            isDecodable = p.unsupported == null,
            unsupportedReason = p.unsupported,
            pageCount = pageCount,
            colorProfile = if (p.icc != null || p.cicp != null || p.contentLight != null || p.masteringDisplay != null) {
                ColorProfile { icc = p.icc; cicp = p.cicp?.toIntArray(); contentLight = p.contentLight; masteringDisplay = p.masteringDisplay }
            } else {
                null
            },
        ).also { info ->
            if (thumb != null) {
                info.thumbnailWidth = thumb.second.first
                info.thumbnailHeight = thumb.second.second
            }
        }
    }

    /** [cancel] runs once a row of superblocks of each AV1 picture the image is made of (#123). */
    fun decode(data: ByteArray, cancel: (() -> Unit)? = null): KiteBitmap = labelled(data) { render(plan(data, probing = false), wide = false, cancel).bitmap }

    fun decode16(data: ByteArray, cancel: (() -> Unit)? = null): KiteBitmap16 = labelled(data) { render(plan(data, probing = false), wide = true, cancel).wide!! }

    /** The reason [unsupported] gives a HEVC item while no codec reads it. */
    const val NEEDS_HEIC_MODULE = "HEIC item of type 'hvc1' needs the imagekodec-heic module: add it and call ImageKodecHeic.install()"

    /** The reason [unsupported] gives a HEVC image sequence while no codec reads it. */
    const val NEEDS_HEIC_MODULE_TRACK = "HEIC image sequence of sample entry 'hvc1' needs the imagekodec-heic module: add it and call ImageKodecHeic.install()"

    /**
     * Runs [block] and names the format of a HEIC file in its errors. The reader is shared with
     * AVIF, whose name its messages start with.
     */
    private inline fun <T> labelled(data: ByteArray, block: () -> T): T {
        try {
            return block()
        } catch (e: ImageDecodeException) {
            val message = e.message ?: throw e
            if (!message.startsWith("AVIF") || AvifContainer.heifFormat(data) != ImageFormat.HEIC) throw e
            val text = "HEIC" + message.removePrefix("AVIF")
            throw when (e) {
                is UnsupportedImageException -> UnsupportedImageException(text, e)
                is ImageTooLargeException -> ImageTooLargeException(text, e)
                else -> ImageDecodeException(text, e)
            }
        }
    }

    /**
     * Every frame of an image sequence with its duration, or a still image as one frame. The samples
     * decode in decoding order from the first, as each predicts from the ones before it, and the
     * codec gives their pictures in output order, which for HEVC with B pictures is not the decoding
     * order. The [rank]th picture out is the [rank]th sample by composition time (`ctts`), whose
     * timing it takes. The alpha track decodes beside the colour track picture by picture. A frame
     * coded at another size than the first, which AV1 allows mid-sequence, is scaled to the first
     * frame's size, as a player shows every frame in one window.
     */
    fun decodeAnimation(data: ByteArray, maxFrames: Int, cancellationCheck: (() -> Unit)?, frameHook: FrameHook? = null): DecodedFrames =
        labelled(data) { animation(data, maxFrames, cancellationCheck, frameHook) }

    private fun animation(data: ByteArray, maxFrames: Int, cancellationCheck: (() -> Unit)?, frameHook: FrameHook?): DecodedFrames {
        val p = plan(data, probing = false)
        val track = p.track
        if (track == null) {
            // A still checks as decode does, once a row of superblocks of each picture it is made of (#170).
            val picture = render(p, wide = false, cancellationCheck).bitmap
            val still = frameHook.ofFresh(picture)
            return DecodedFrames(picture.width, picture.height, listOf(frameHook.kept(KiteFrame(still, delayMillis = 0, delayRawCentiseconds = 0))), loopCount = 1)
        }
        p.unsupported?.let { throw UnsupportedImageException(it) }
        val c = p.c
        val count = minOf(track.sizes.size, maxFrames)
        val width = p.crop?.get(2) ?: p.width
        val height = p.crop?.get(3) ?: p.height
        // Each frame decodes and converts at its coded size, before the crop, so the work check counts that size.
        val guard = FrameGuard.absolute("AVIF", data.size, frameHook.keptPixels(width, height))
        guard.keep(count, width, height)
        guard.plan(if (p.alphaTrack != null) 2 * count else count, p.width.toLong() * p.height)
        val check = SequenceCheck(guard, p.width, p.height)
        val color = TrackReader(c, track, cancellationCheck, check)
        val alpha = p.alphaTrack?.let { TrackReader(c, it, cancellationCheck, check) }
        val timescale = if (track.timescale > 0) track.timescale else 1L
        fun timed(bitmap: KiteBitmap, index: Int): KiteFrame {
            val duration = track.presentedDuration(index)
            val millis = ((duration * 1000 + timescale / 2) / timescale).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return KiteFrame(
                bitmap,
                // A duration of 0 means as fast as possible; clamp it as browsers do.
                delayMillis = if (millis <= 10) 100 else millis,
                delayRawCentiseconds = ((duration * 100 + timescale / 2) / timescale).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }
        val bitmaps = ArrayList<KiteBitmap>(count)
        var skipped = 0
        for (rank in 0 until count) {
            val colorPlanes = color.next()
            if (colorPlanes == null) {
                // A stream that starts at a CRA picture drops its RASL pictures, as H.265 8.1.3 allows.
                // They come before the CRA in output order, so the pictures shown are the last ones by
                // composition time. A track that shows no picture at all is damaged.
                // Only HEVC skips pictures this way; an AV1 sample that shows no frame is damage.
                if (rank == 0 || track.sampleEntry == AV01_ENTRY) {
                    throw ImageDecodeException("AVIF: the ${track.sizes.size} samples of track ${track.id} show $rank frames")
                }
                skipped = track.sizes.size - rank
                break
            }
            val alphaPlanes = alpha?.let {
                it.next() ?: throw ImageDecodeException("AVIF: the alpha track has ${it.track.sizes.size} samples for ${track.sizes.size} frames")
            }
            val mapWide = frameHook?.mapWide
            val frame = convert(colorPlanes, alphaPlanes, p.premultiplied, p.cicp ?: AvifCicp(2, 2, 2, colorPlanes.fullRange), wide = mapWide != null)
            val resized = colorPlanes.width != p.width || colorPlanes.height != p.height
            val shown = if (mapWide != null) {
                val whole = if (resized) resampled(frame.wide!!, p.width, p.height) else frame.wide!!
                mapWide(p.crop?.let { cropped(whole, it) } ?: whole)
            } else {
                val whole = if (resized) resampled(frame.bitmap, p.width, p.height) else frame.bitmap
                frameHook.ofFresh(p.crop?.let { cropped(whole, it) } ?: whole)
            }
            // Pictures dropped at the start show only at the end of the stream, so a sink gets the delays of a
            // stream that drops none, and the result below has the final ones.
            bitmaps += frameHook.kept(timed(shown, rank)).bitmap
        }
        val frames = bitmaps.mapIndexed { rank, bitmap -> timed(bitmap, rank + skipped) }
        return DecodedFrames(width, height, frames, p.loopCount)
    }

    /**
     * The pictures of [track] in output order: it hands the codec one sample at a time in decoding
     * order, and the codec's pictures wait in a queue, which holds no more than the codec's reorder
     * delay. [cancel] runs before each sample after the first, and as the codec decodes one (#227).
     */
    private class TrackReader(
        private val c: AvifContainer,
        val track: AvifTrack,
        private val cancel: (() -> Unit)?,
        private val check: PictureCheck? = null,
    ) {
        private val session = trackCodec(track).let { codec ->
            val config = configuration(track.properties, codec)
            if (check == null) codec.open(config) else codec.open(config, check)
        }
        private val queue = ArrayDeque<HeifPlanes>()
        private var nextSample = 0
        private var flushed = false

        /** The next picture in output order, or null when the track has no more. */
        fun next(): AvifPlanes? {
            while (queue.isEmpty()) {
                if (nextSample < track.sizes.size) {
                    if (nextSample > 0) cancel?.invoke()
                    queue.addAll(session.decodeInOutputOrder(c.sampleData(track, nextSample), cancel))
                    nextSample++
                } else if (!flushed) {
                    flushed = true
                    queue.addAll(session.flush())
                } else {
                    return null
                }
            }
            val picture = queue.removeFirst()
            check?.afterDecode(picture.width, picture.height)
            return planesOf(picture)
        }
    }

    /** Refuses a picture past the size a decode allows before it decodes, and adds its size to [guard]'s work. */
    private abstract class PictureCheck(private val guard: FrameGuard) : HeifPictureCheck {
        private var reported = false

        override fun beforePicture(width: Int, height: Int) {
            reported = true
            count(width, height)
        }

        /** A codec that does not report its pictures has each one counted after its decode. */
        fun afterDecode(width: Int, height: Int) {
            if (!reported) count(width, height)
        }

        private fun count(width: Int, height: Int) {
            checkSize(width, height)
            guard.add(width.toLong() * height)
        }

        protected abstract fun checkSize(width: Int, height: Int)
    }

    /**
     * The check of one image sequence, shared by its colour and alpha tracks. A picture may be as large as
     * the first one, [width] by [height], rounded up to whole 64-sample blocks as a codec may code it.
     */
    private class SequenceCheck(guard: FrameGuard, width: Int, height: Int) : PictureCheck(guard) {
        private val maxWidth = (width + 63) and 63.inv()
        private val maxHeight = (height + 63) and 63.inv()

        override fun checkSize(width: Int, height: Int) {
            if (width <= 0 || height <= 0 || width > maxWidth || height > maxHeight) {
                throw ImageTooLargeException("AVIF: a picture of $width by $height is larger than the first picture of the sequence")
            }
        }
    }

    /**
     * The check of one still of [shown] size in a file of [bytes] bytes. Its data may code pictures before the one it
     * shows, each with a size of its own: lower layers, or frames that are only referred to (#274).
     */
    private class StillCheck(private val shown: Pair<Int, Int>, bytes: Int) :
        PictureCheck(FrameGuard("AVIF", bytes, 1, Budget.MAX_PIXELS, Budget.workCap(bytes, 8, MIN_WORK), inputRelative = false)) {
        override fun checkSize(width: Int, height: Int) = checkCoded(width, height, shown)
    }

    /**
     * The pictures that the data of one item codes, as its headers name them: how many [pixels] they have together, and the
     * size of the largest. The plan of a file adds up those of all its items, so what it refuses does not depend on
     * which tile decodes first, and [probe] refuses the same (#274).
     */
    class CodedPictures : HeifPictureCheck {
        var pixels = 0L
            private set
        var largest = 0 to 0
            private set

        override fun beforePicture(width: Int, height: Int) {
            val size = width.toLong() * height
            pixels += size
            if (size > largest.first.toLong() * largest.second) largest = width to height
        }
    }

    // ---- codecs -----------------------------------------------------------------------

    /** The registered codec of [item]'s type, or null for a derived image or an unknown type. */
    private fun codecOf(item: AvifItem): HeifCodec? = HeifCodecs.forItem(item.type)

    private fun trackCodec(track: AvifTrack): HeifCodec = HeifCodecs.forSampleEntry(track.sampleEntry)
        ?: throw UnsupportedImageException("AVIF track of sample entry '${fourccName(track.sampleEntry)}'")

    /** The payload of the property among [properties] that configures [codec], or null. */
    private fun configuration(properties: List<AvifProperty>, codec: HeifCodec): ByteArray? {
        val type = fourcc(codec.configurationType)
        for (p in properties) {
            if (p is AvifProperty.Av1Config && type == AV1C) return p.payload
            if (p is AvifProperty.Other && p.type == type) return p.payload
        }
        return null
    }

    private val AV1C = fourcc("av1C")
    private val AV01_ENTRY = fourcc("av01")

    /** What [codec] reads from [item]'s configuration and data, or null when the data is cut off. Each item is read once. */
    private fun inspect(c: AvifContainer, item: AvifItem, codec: HeifCodec): HeifCodecInfo? {
        c.inspected[item.id]?.let { return it }
        val span = c.itemSpanOrNull(item) ?: return null
        val pictures = CodedPictures()
        return inspect(item, codec, span, pictures).also {
            c.inspected[item.id] = it
            c.pictures[item.id] = pictures
        }
    }

    private fun inspect(item: AvifItem, codec: HeifCodec, span: AvifSpan, check: HeifPictureCheck): HeifCodecInfo {
        val config = configuration(item.properties, codec)
        return if (codec === Av1Codec) Av1Codec.inspect(config, span, operatingPoint(item), layer(item), check) else codec.inspect(config, span.data, span.start, span.end, check)
    }

    private fun operatingPoint(item: AvifItem): Int = item.property<AvifProperty.OperatingPoint>()?.index ?: 0

    private fun layer(item: AvifItem): Int = item.property<AvifProperty.LayerSelector>()?.layer ?: 0xFFFF

    private fun HeifCodecInfo.cicp(): AvifCicp? = matrixCoefficients?.let {
        AvifCicp(colorPrimaries ?: 2, transferCharacteristics ?: 2, it, fullRange ?: false)
    }

    /**
     * [p] as the planes the container reader works on. A chroma depth that differs from the luma
     * depth, which Main 10 allows, is scaled to the luma depth.
     */
    private fun planesOf(p: HeifPlanes): AvifPlanes {
        if (p.width <= 0 || p.height <= 0 || p.width.toLong() * p.height > Budget.MAX_PIXELS) {
            throw ImageDecodeException("AVIF: a codec gave a picture of ${p.width} by ${p.height}")
        }
        val planes = if (p.planes.size == 3 && p.bitDepthChroma != p.bitDepthLuma) {
            val shift = p.bitDepthLuma - p.bitDepthChroma
            arrayOf(p.planes[0]) + Array(2) { k ->
                val src = p.planes[k + 1]
                ShortArray(src.size) { i ->
                    val v = src[i].toInt() and 0xFFFF
                    (if (shift > 0) v shl shift else v ushr -shift).toShort()
                }
            }
        } else {
            p.planes
        }
        return AvifPlanes(p.width, p.height, p.bitDepthLuma, p.subX, p.subY, planes, p.strides, p.fullRange)
    }

    /** [b] resampled to [w] by [h], bilinearly, with the sample centres aligned. */
    private fun resampled(b: KiteBitmap, w: Int, h: Int): KiteBitmap {
        val out = IntArray(w * h)
        resample(b.width, b.height, w, h, 4, { at, k -> (b.argb[at] ushr (8 * k)) and 255 }) { at, k, v ->
            out[at] = out[at] or (v.coerceIn(0, 255) shl (8 * k))
        }
        return KiteBitmap(w, h, out)
    }

    private fun resampled(b: KiteBitmap16, w: Int, h: Int): KiteBitmap16 {
        val n = b.channels
        val out = ShortArray(w * h * n)
        resample(b.width, b.height, w, h, n, { at, k -> b.samples[at * n + k].toInt() and 0xFFFF }) { at, k, v ->
            out[at * n + k] = v.coerceIn(0, 65535).toShort()
        }
        return wideBitmap(w, h, n, out)
    }

    /** Resamples [sw] by [sh] pixels to [w] by [h]: [sample] reads a channel of a pixel, [put] takes one of the result. */
    private inline fun resample(sw: Int, sh: Int, w: Int, h: Int, channels: Int, sample: (Int, Int) -> Int, put: (Int, Int, Int) -> Unit) {
        for (y in 0 until h) {
            val fy = ((y + 0.5) * sh / h - 0.5).coerceIn(0.0, (sh - 1).toDouble())
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, sh - 1)
            val wy = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5) * sw / w - 0.5).coerceIn(0.0, (sw - 1).toDouble())
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, sw - 1)
                val wx = fx - x0
                for (k in 0 until channels) {
                    val top = sample(y0 * sw + x0, k) * (1 - wx) + sample(y0 * sw + x1, k) * wx
                    val bottom = sample(y1 * sw + x0, k) * (1 - wx) + sample(y1 * sw + x1, k) * wx
                    put(y * w + x, k, (top * (1 - wy) + bottom * wy + 0.5).toInt())
                }
            }
        }
    }

    // ---- thumbnails ----------------------------------------------------------------

    /** The thumbnail [decodeThumbnail] gives: its picture, its own orientation and colour. */
    class Thumbnail(val bitmap: KiteBitmap, val orientation: Orientation, val icc: ByteArray?, val cicp: IntArray?)

    /**
     * The primary item and, when it is a tone-mapped image, the base image it shows: what belongs to either of
     * them, a thumbnail or an auxiliary image, belongs to the picture (#251).
     */
    private fun primaryImages(c: AvifContainer): List<AvifItem> {
        val out = LinkedHashSet<AvifItem>()
        var at = c.primary?.let { c.items[it] }
        while (at != null && out.add(at)) at = if (at.type == TMAP) passedOn(c, at) else null
        return out.toList()
    }

    /**
     * The items that a `thmb` reference names as thumbnails of one of [items], each with its size after its clean
     * aperture. A thumbnail that is a tone-mapped image gives its base image, as the picture itself does.
     */
    private fun thumbnails(c: AvifContainer, items: List<AvifItem>): List<Pair<AvifItem, Pair<Int, Int>>> =
        items.flatMap { c.referencesTo(it.id, THMB) }.distinct().mapNotNull { c.items[it] }.mapNotNull { t ->
            try {
                val image = base(c, t, 0)
                val s = shown(c, image)
                val (w, h) = itemSize(c, s.core, 0)
                val crop = geometry(w, h, s.steps).first
                image to (if (crop != null) crop[2] to crop[3] else w to h)
            } catch (_: ImageDecodeException) {
                null
            }
        }

    /**
     * The thumbnail of the primary item to show for a box of [maxWidth] by [maxHeight]: the smallest
     * that reaches the box in one side, else the largest, among those this build decodes (#150).
     * Null when the file has none; [UnsupportedImageException] when it has only ones it cannot decode.
     */
    fun thumbnail(data: ByteArray, maxWidth: Int, maxHeight: Int, cancel: (() -> Unit)?): Thumbnail? = labelled(data) {
        val c = AvifContainer.parse(data)
        val all = thumbnails(c, primaryImages(c))
        if (all.isEmpty()) return@labelled null
        val (covering, smaller) = all.partition { (_, size) -> size.first >= maxWidth || size.second >= maxHeight }
        fun area(t: Pair<AvifItem, Pair<Int, Int>>) = t.second.first.toLong() * t.second.second
        var reason: String? = null
        // The plan of a derived thumbnail looks at all of its inputs, so only the ones that may be shown are planned.
        val chosen = (covering.sortedBy(::area) + smaller.sortedByDescending(::area)).take(MAX_THUMBNAILS).firstNotNullOfOrNull { (t, _) ->
            itemPlan(c, t).takeIf { p ->
                if (reason == null) reason = p.unsupported
                p.unsupported == null
            }
        } ?: throw UnsupportedImageException(reason!!)
        val shown = render(chosen, wide = false, cancel).bitmap
        Thumbnail(shown, chosen.orientation, chosen.icc, chosen.cicp?.toIntArray())
    }

    /** The thumbnails that [thumbnail] tries, the best first. A real file has a handful. */
    private const val MAX_THUMBNAILS = 32

    // ---- auxiliary images and gain maps (#153, #154) ---------------------------------

    const val APPLE_GAIN_MAP_URN = "urn:com:apple:photo:2020:aux:hdrgainmap"

    /**
     * The auxiliary images of [c]'s primary image, in the order of the `auxl` references that tie
     * them to it: items with an `auxC` property, the image itself left out.
     */
    private fun auxiliaryItems(c: AvifContainer): List<AvifItem> {
        val owners = primaryImages(c).mapTo(LinkedHashSet()) { it.id }
        val out = LinkedHashMap<Long, AvifItem>()
        for (owner in owners) {
            for (id in c.referencesTo(owner, AUXL)) {
                if (id in owners || id in out) continue
                val item = c.items[id] ?: continue
                if (item.property<AvifProperty.AuxType>() != null) out[id] = item
            }
        }
        return out.values.toList()
    }

    /** What [io.github.yuroyami.imagekodec.ImageKodec.auxiliaryImages] lists. */
    fun auxiliaryImages(data: ByteArray): List<AuxiliaryImage> = labelled(data) {
        val c = AvifContainer.parse(data)
        auxiliaryItems(c).map { item ->
            val aux = item.property<AvifProperty.AuxType>()!!
            val (w, h) = itemSize(c, item, 0)
            AuxiliaryImage(aux.urn, w, h, itemDepth(c, item, 0), aux.subtype.copyOf())
        }
    }

    /** Auxiliary image [index] of [data]: the first plane of its item, each sample widened to 16 bits. */
    fun decodeAuxiliary(data: ByteArray, index: Int, cancel: (() -> Unit)?): KiteBitmap16 = labelled(data) {
        val c = AvifContainer.parse(data)
        val items = auxiliaryItems(c)
        require(index in items.indices) { "auxiliary image $index asked of a file with ${items.size}" }
        val item = items[index]
        (unsupported(c, item, 0) ?: frames(c, item, 0) ?: tooMuchWork(c, item, null))?.let { throw UnsupportedImageException(it) }
        widened(planes(c, item, 0, cancel))
    }

    /** Plane 0 of [p] at 16 bits, an n-bit sample `v` as `v * 65535 / (2^n - 1)` rounded to the nearest. */
    private fun widened(p: AvifPlanes): KiteBitmap16 {
        if (p.depth !in 1..16) throw ImageDecodeException("AVIF: a picture of ${p.depth} bits")
        val max = (1L shl p.depth) - 1
        val plane = p.planes[0]
        val stride = p.strides[0]
        val out = ShortArray(p.width * p.height)
        for (y in 0 until p.height) for (x in 0 until p.width) {
            val v = minOf((plane[y * stride + x].toInt() and 0xFFFF).toLong(), max)
            out[y * p.width + x] = ((v * 65535 + max / 2) / max).toInt().toShort()
        }
        return wideBitmap(p.width, p.height, 1, out)
    }

    /**
     * The gain map of [data]'s primary image: that of a `tmap` item that is the primary item or
     * that has the primary item as its base image, else the Apple auxiliary image, else null.
     */
    fun gainMap(data: ByteArray, cancel: (() -> Unit)?): HeifGainMap? = labelled(data) {
        val c = AvifContainer.parse(data)
        val primary = c.primary?.let { c.items[it] } ?: return@labelled null
        val tmap = if (primary.type == TMAP) {
            primary
        } else {
            c.items.values.firstOrNull { it.type == TMAP && c.referencesFrom(it.id, DIMG).firstOrNull() == primary.id }
        }
        if (tmap != null) {
            val ids = c.referencesFrom(tmap.id, DIMG)
            // ISO/IEC 23008-12 6.6.2.4: the base image, then the gain map image.
            if (ids.size != 2) throw ImageDecodeException("AVIF: tone-mapped item ${tmap.id} has ${ids.size} inputs, not a base image and a gain map")
            val map = c.items[ids[1]] ?: throw ImageDecodeException("AVIF: tone-mapped item ${tmap.id} refers to a missing item ${ids[1]}")
            if (map.id == tmap.id) throw ImageDecodeException("AVIF: tone-mapped item ${tmap.id} is its own gain map")
            val metadata = AvifToneMap.read(c.itemData(tmap))
            return@labelled HeifGainMap(HeifGainMap.Form.Iso21496, gainMapBitmap(c, map, cancel), metadata, null, null, null)
        }
        val apple = auxiliaryItems(c).firstOrNull { it.property<AvifProperty.AuxType>()?.urn == APPLE_GAIN_MAP_URN } ?: return@labelled null
        val bitmap = gainMapBitmap(c, apple, cancel)
        val tags = MetadataIo.read(data).exif?.let { AppleMakerNote.tags(it, setOf(33, 48)) } ?: emptyMap()
        val m33 = tags[33]
        val m48 = tags[48]
        val headroom = if (m33 != null && m48 != null) AppleMakerNote.headroom(m33, m48) else null
        HeifGainMap(HeifGainMap.Form.Apple, bitmap, null, m33, m48, headroom)
    }

    /** The samples of gain map image [item], converted as [decode16] converts a picture: one channel for a monochrome image. */
    private fun gainMapBitmap(c: AvifContainer, item: AvifItem, cancel: (() -> Unit)?): KiteBitmap16 {
        (unsupported(c, item, 0) ?: frames(c, item, 0) ?: tooMuchWork(c, item, null))?.let { throw UnsupportedImageException(it) }
        val p = planes(c, item, 0, cancel)
        val out16 = ShortArray(p.width * p.height * 3)
        AvifColor.convert(p, itemCicp(c, item, 0) ?: AvifCicp(2, 2, 2, p.fullRange), null, false, null, out16)
        if (!p.monochrome) return wideBitmap(p.width, p.height, 3, out16)
        return wideBitmap(p.width, p.height, 1, ShortArray(p.width * p.height) { out16[it * 3] })
    }

    // ---- choosing what to show ------------------------------------------------------

    /**
     * The plan for [data]. With [probing], an item whose data lies past the end of [data], as in
     * the first bytes of a file a loader peeks at, is described from its properties alone.
     */
    private fun plan(data: ByteArray, probing: Boolean): Plan {
        val c = AvifContainer.parse(data)
        AvifContainer.shownTrack(c)?.let { return trackPlan(c, it, probing) }
        val primaryId = c.primary ?: throw ImageDecodeException("AVIF: no primary item and no image sequence")
        val primary = c.items[primaryId] ?: throw ImageDecodeException("AVIF: the primary item $primaryId is not described in 'iinf'")
        // An 'altr' group lists alternatives in order of preference: show the first this reader can.
        val group = c.groups.firstOrNull { it.type == ALTR && primaryId in it.entities }
        val candidates = (group?.entities?.toList()?.mapNotNull { c.items[it] } ?: emptyList()).ifEmpty { listOf(primary) }
        val chosen = candidates.firstOrNull { unsupported(c, it, 0) == null } ?: primary
        return itemPlan(c, base(c, chosen, 0))
    }

    /** The item whose samples [item] shows: a tone-mapped image shows its base image. */
    private fun base(c: AvifContainer, item: AvifItem, depth: Int): AvifItem {
        if (item.type != TMAP) return item
        if (depth > MAX_DEPTH) throw UnsupportedImageException("AVIF derived images nested more than $MAX_DEPTH deep")
        val base = c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] }
            ?: throw ImageDecodeException("AVIF: tone-mapped item ${item.id} has no base image")
        return base(c, base, depth + 1)
    }

    private const val MAX_DEPTH = 8

    /** The one image that an `iden` item or a tone-mapped one shows, or null for an item with samples of its own. */
    private fun passedOn(c: AvifContainer, item: AvifItem): AvifItem? =
        if (item.type != IDEN && item.type != TMAP) null else c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] }

    /** What [item] shows. A chain that is too long or broken ends where it is, for [unsupported] to refuse. */
    private fun shown(c: AvifContainer, item: AvifItem): Shown = c.shown.getOrPut(item.id) { newlyShown(c, item) }

    private fun newlyShown(c: AvifContainer, item: AvifItem): Shown {
        val chain = arrayListOf(item)
        while (chain.size <= MAX_DEPTH) chain += passedOn(c, chain.last()) ?: break
        // A tone-mapped image shows its base image as that is, without its own properties.
        val owners = chain.filter { it.type != TMAP }.ifEmpty { listOf(item) }
        fun steps(items: List<AvifItem>) = items.asReversed().flatMap { transforms(c, it) }
        // An identity shows its own alpha image and not that of its input, as libheif does.
        val alpha = alphaOf(c, owners[0])
        return Shown(
            chain.last(), steps(owners), alpha, steps(owners.drop(1)),
            alpha != null && alpha.id in c.referencesFrom(owners[0].id, PREM),
        )
    }

    private val DERIVED_TYPES = setOf(GRID, IOVL, SATO, TMAP, IDEN)

    private fun inputs(c: AvifContainer, item: AvifItem): List<AvifItem> =
        c.referencesFrom(item.id, DIMG).map { id ->
            c.items[id] ?: throw ImageDecodeException("AVIF: derived item ${item.id} refers to a missing item $id")
        }

    /** Why [item] cannot be shown, from its description in the container. Each item and depth is checked once. */
    private fun unsupported(c: AvifContainer, item: AvifItem, depth: Int): String? {
        val key = item.id * (MAX_DEPTH + 2) + depth
        if (c.checked.containsKey(key)) return c.checked[key]
        return uncheckedReason(c, item, depth).also { c.checked[key] = it }
    }

    private fun uncheckedReason(c: AvifContainer, item: AvifItem, depth: Int): String? {
        if (depth > MAX_DEPTH) return "AVIF derived images nested more than $MAX_DEPTH deep"
        val codec = codecOf(item)
        if (item.type == HVC1 && codec == null) return NEEDS_HEIC_MODULE
        if (item.type == LHV1) return "HEIC with layered HEVC ('lhv1')"
        if (item.type !in DERIVED_TYPES && codec == null) return "AVIF item of type '${fourccName(item.type)}'"
        item.unknownEssential.firstOrNull()?.let { return "AVIF item property '${fourccName(it)}' marked essential" }
        if (codec != null) {
            // A JPEG item may carry its tables in the stream, so 'jpgC' is optional (ISO/IEC 23008-12 H.3).
            return if (configuration(item.properties, codec) == null && codec !== JpegItemCodec) {
                "AVIF item ${item.id} of type '${codec.itemType}' without '${codec.configurationType}'"
            } else {
                null
            }
        }
        return when (item.type) {
            GRID, IOVL, SATO, TMAP, IDEN -> {
                val ids = c.referencesFrom(item.id, DIMG)
                if (ids.isEmpty()) return "AVIF derived item ${item.id} without inputs"
                if (item.type == IDEN && ids.size != 1) return "AVIF identity item ${item.id} with ${ids.size} inputs"
                if (item.type == TMAP) {
                    return c.items[ids[0]]?.let { unsupported(c, it, depth + 1) } ?: "AVIF tone-mapped item without its base image"
                }
                if (item.type == SATO) {
                    c.itemHeadOrNull(item, AvifSampleTransform.MAX_BYTES)?.let { d -> AvifSampleTransform.unsupported(d, ids.size)?.let { return it } }
                    item.property<AvifProperty.PixelInfo>()?.depths?.firstOrNull()?.let { d -> AvifSampleTransform.depthRefusal(d)?.let { return it } }
                }
                for (id in ids.toSet()) {
                    val input = c.items[id] ?: return "AVIF derived item ${item.id} refers to a missing item $id"
                    unsupported(c, input, depth + 1)?.let { return it }
                    if (item.type != IDEN && shown(c, input).core.type == IOVL) return "AVIF derived item ${item.id} made from an overlay"
                    if (item.type == IOVL) shown(c, input).alpha?.let { a -> alphaReason(c, a, depth + 1)?.let { return it } }
                }
                null
            }
            else -> "AVIF item of type '${fourccName(item.type)}'"
        }
    }

    /** Why alpha image [alpha] cannot be shown, from its description. */
    private fun alphaReason(c: AvifContainer, alpha: AvifItem, depth: Int): String? =
        unsupported(c, alpha, depth) ?: if (shown(c, alpha).core.type == IOVL) "AVIF alpha image ${alpha.id} made from an overlay" else null

    private fun alphaOf(c: AvifContainer, item: AvifItem): AvifItem? =
        c.referencesTo(item.id, AUXL).mapNotNull { c.items[it] }.firstOrNull {
            val urn = it.property<AvifProperty.AuxType>()?.urn
            urn == ALPHA_URN || urn == ALPHA_URN_HEVC
        }

    private fun itemPlan(c: AvifContainer, item: AvifItem): Plan {
        var reason = unsupported(c, item, 0)
        val shown = shown(c, item)
        val alpha = shown.alpha
        if (reason == null && alpha != null) reason = alphaReason(c, alpha, 0)
        val size = itemSize(c, shown.core, 0)
        val cicp = itemCicp(c, item, 0)
        if (reason == null) reason = cicp?.let { AvifColor.unsupported(it.matrix, it.transfer) }
        if (reason == null) reason = frames(c, item, 0)
        if (reason == null && alpha != null) reason = frames(c, alpha, 0)
        if (reason == null) reason = tooMuchWork(c, shown.core, alpha)
        val (crop, orientation) = geometry(size.first, size.second, shown.steps)
        return Plan(
            c, item, null, alpha, null, shown.premultiplied, size.first, size.second, itemDepth(c, item, 0), crop,
            orientation,
            frameCount = 1, loopCount = 1, icc = itemIcc(c, item, 0), cicp = cicp, unsupported = reason,
            contentLight = itemProperty<AvifProperty.ContentLight>(c, item)?.let { intArrayOf(it.maxContent * 10000, it.maxFrameAverage * 10000) },
            masteringDisplay = itemProperty<AvifProperty.MasteringDisplay>(c, item)?.values,
            shown = shown,
            clearCanvas = shown.core.type == IOVL && overlayOf(c, shown.core)?.let { it.fill[3] != 65535 } == true,
        )
    }

    private fun trackPlan(c: AvifContainer, track: AvifTrack, probing: Boolean): Plan {
        val codec = HeifCodecs.forSampleEntry(track.sampleEntry) ?: return missingCodecPlan(c, track)
        val config = configuration(track.properties, codec)
        val alpha = c.tracks.firstOrNull { t ->
            t !== track && HeifCodecs.forSampleEntry(t.sampleEntry) != null && (t.auxType == ALPHA_URN || t.auxType == ALPHA_URN_HEVC) &&
                t.references.any { it.type == AUXL && track.id in it.to }
        }
        val first = c.sampleSpanOrNull(track, 0)
        if (first == null && !probing) throw ImageDecodeException("AVIF: the first frame of track ${track.id} extends past the end of the file")
        val headers = first?.let { codec.inspect(config, it.data, it.start, it.end) }
        val nclx = track.properties.firstOrNull { it is AvifProperty.Nclx } as AvifProperty.Nclx?
        val cicp = nclx?.let { AvifCicp(it.primaries, it.transfer, it.matrix, it.fullRange) } ?: headers?.cicp()
        // A sequence's first frame is a key frame: what follows it is what decodeAnimation reads.
        val reason = headers?.unsupportedReason ?: cicp?.let { AvifColor.unsupported(it.matrix, it.transfer) }
        val premultiplied = alpha != null &&
            (track.references.any { it.type == PREM && alpha.id in it.to } || alpha.references.any { it.type == PREM && track.id in it.to })
        val width = headers?.width?.takeIf { it > 0 } ?: track.width
        val height = headers?.height?.takeIf { it > 0 } ?: track.height
        if (width <= 0 || height <= 0) throw ImageDecodeException("AVIF: track ${track.id} has no size")
        val crop = (track.properties.firstOrNull { it is AvifProperty.CleanAperture } as AvifProperty.CleanAperture?)
            ?.let { cleanAperture(it, width, height) }
        return Plan(
            c, null, track, null, alpha, premultiplied, width, height,
            headers?.bitDepthLuma ?: config?.let { codec.inspect(it, null).bitDepthLuma } ?: 8, crop,
            orientation(
                track.properties.firstOrNull { it is AvifProperty.Rotation } as AvifProperty.Rotation?,
                track.properties.firstOrNull { it is AvifProperty.Mirror } as AvifProperty.Mirror?,
            ),
            frameCount = track.sizes.size, loopCount = track.playCount,
            icc = (track.properties.firstOrNull { it is AvifProperty.Icc } as AvifProperty.Icc?)?.profile,
            cicp = cicp, unsupported = reason,
            contentLight = (track.properties.firstOrNull { it is AvifProperty.ContentLight } as AvifProperty.ContentLight?)
                ?.let { intArrayOf(it.maxContent * 10000, it.maxFrameAverage * 10000) },
            masteringDisplay = (track.properties.firstOrNull { it is AvifProperty.MasteringDisplay } as AvifProperty.MasteringDisplay?)?.values,
        )
    }

    /** An HEVC track while no codec reads it: its size from its sample entry, and the module it needs. */
    private fun missingCodecPlan(c: AvifContainer, track: AvifTrack): Plan {
        val hvcC = track.properties.firstOrNull { it is AvifProperty.Other && it.type == HVCC } as AvifProperty.Other?
        val depth = hvcC?.let { AvifContainer.hevcConfigDepths(it.payload) }?.get(1) ?: 8
        return Plan(
            c, null, track, null, null, false, track.width, track.height, depth, null, Orientation.Normal,
            frameCount = track.sizes.size, loopCount = track.playCount, icc = null, cicp = null,
            unsupported = NEEDS_HEIC_MODULE_TRACK.replace("'hvc1'", "'${fourccName(track.sampleEntry)}'"),
        )
    }

    /** Why the coded data of [item], or of an item it is derived from, cannot be decoded. Each item and depth is read once. */
    private fun frames(c: AvifContainer, item: AvifItem, depth: Int): String? {
        val key = item.id * (MAX_DEPTH + 2) + depth
        if (c.framesChecked.containsKey(key)) return c.framesChecked[key]
        return uncheckedFrames(c, item, depth).also { c.framesChecked[key] = it }
    }

    private fun uncheckedFrames(c: AvifContainer, item: AvifItem, depth: Int): String? {
        if (depth > MAX_DEPTH) return null
        val codec = codecOf(item)
        if (codec != null) {
            // Data a probe cannot see yet is checked when it decodes.
            val h = inspect(c, item, codec) ?: return null
            if (h.unsupportedReason == null && h.width > 0 && h.height > 0) checkedSize(item, h, c.pictures[item.id])
            return h.unsupportedReason
        }
        val ids = c.referencesFrom(item.id, DIMG)
        val used = if (item.type == TMAP) ids.take(1) else ids.toSet()
        return used.firstNotNullOfOrNull { id -> c.items[id]?.let { frames(c, it, depth + 1) ?: inputReason(c, item, it, depth + 1) } }
    }

    /** Why [item] cannot be made from its [input], though the input itself decodes. */
    private fun inputReason(c: AvifContainer, item: AvifItem, input: AvifItem, depth: Int): String? = when (item.type) {
        IOVL -> itemCicp(c, input, depth)?.let { AvifColor.unsupported(it.matrix, it.transfer) }
            ?: shown(c, input).alpha?.let { frames(c, it, depth) }
        // A grid and a sample transform work on planes, where the transforms have to fall between chroma samples.
        GRID, SATO -> generateSequence(input) { passedOn(c, it) }.take(MAX_DEPTH + 1).firstNotNullOfOrNull { at ->
            val (subX, subY) = subsampling(c, at, depth)
            if (subX == 0 && subY == 0) return@firstNotNullOfOrNull null
            val (w, h) = itemSize(c, at, depth)
            val (crop, orientation) = geometry(w, h, transforms(c, at))
            if (HeifGeometry.keepsChroma(crop, orientation, w, h, subX, subY)) null
            else "AVIF derived item ${item.id} from item ${at.id}, which is cropped or turned across a chroma sample"
        }
        else -> null
    }

    /**
     * Why making the picture of [item] and its [alpha] image takes too long or keeps too much in memory, or null. A few
     * bytes of a derived image name a whole input again, so its size alone does not bound the work: a small file can
     * draw one large flat picture tens of thousands of times. The data of one coded picture may also code many that
     * never show, and the tiles of a grid may share that data (#274).
     */
    private fun tooMuchWork(c: AvifContainer, item: AvifItem, alpha: AvifItem?): String? {
        val count = WorkCount(c)
        val work = count.work(item, 0) + (alpha?.let { count.work(it, 0) } ?: 0)
        val limit = Budget.workCap(c.data.size, 8, MIN_WORK)
        if (work > limit) {
            val what = if (item.type in DERIVED_TYPES) "derived item ${item.id} whose inputs come" else "item ${item.id} whose pictures come"
            return "AVIF $what to $work pixels of work, more than $limit"
        }
        val most = Budget.limits.maxPixels
        return if (count.kept > most) "AVIF derived item ${item.id} that keeps ${count.kept} pixels of its inputs in memory, more than $most" else null
    }

    /** The work any derived image may take: that of the largest grid and its alpha image. */
    private const val MIN_WORK = 2 * Budget.MAX_PIXELS

    /** The tokens of a sample transform that take about as long as converting one pixel. */
    private const val TOKENS_PER_PIXEL = 4

    /** The inputs of a sample transform that [WorkCount.kept] leaves out: the two halves of a picture of 16 bits. */
    private const val FREE_INPUTS = 2

    /** Counts what the images of [c] cost to make, from their headers. */
    private class WorkCount(private val c: AvifContainer) {
        private val seen = HashSet<Long>()

        /** The pixels of the pictures that stay in memory for a later use, or while the image made from them is made. */
        var kept = 0L
            private set

        /**
         * The work of making [item], in pixels: those of each picture that the coded items under it code, which decode once, and those of each
         * use of an input. An item made before counts nothing. One that is damaged counts nothing either, since it fails first.
         */
        fun work(item: AvifItem, depth: Int): Long {
            if (depth > MAX_DEPTH || !seen.add(item.id)) return 0
            try {
                if (item.type == IOVL) return overlay(item, depth)
                val pixels = pixels(itemSize(c, item, depth))
                if (c.isShared(item.id)) kept += pixels
                if (item.type !in DERIVED_TYPES) return maxOf(pixels, c.pictures[item.id]?.pixels ?: 0)
                return derived(item, depth, pixels)
            } catch (_: ImageDecodeException) {
                return 0
            }
        }

        private fun overlay(item: AvifItem, depth: Int): Long {
            var total = 0L
            val uses = HashMap<Long, Int>()
            for (layer in layers(c, item) ?: return 0) {
                // Each use converts what shows, through tables of one entry for each sample value.
                total += layer.part[2].toLong() * layer.part[3] + (1L shl itemDepth(c, layer.shown.core, 0))
                val use = (uses[layer.source.id] ?: 0) + 1
                uses[layer.source.id] = use
                val pixels = layer.width.toLong() * layer.height
                val alpha = layer.shown.alpha
                if (use == 2) kept += (if (c.isShared(layer.shown.core.id)) 0 else pixels) + (if (alpha != null) pixels else 0)
                if (use > 1) continue
                total += work(layer.shown.core, depth + 1)
                if (alpha != null) total += pixels + work(alpha, depth + 1)
            }
            return total
        }

        private fun derived(item: AvifItem, depth: Int, pixels: Long): Long {
            var total = 0L
            val sizes = LinkedHashMap<Long, Long>()
            val ids = c.referencesFrom(item.id, DIMG).let { if (item.type == TMAP) it.take(1) else it }
            var nested = false
            for (id in ids) {
                val input = c.items[id] ?: continue
                val made = work(input, depth + 1)
                val used = sizes.getOrPut(id) {
                    try {
                        pixels(outputSize(c, input, depth + 1))
                    } catch (_: ImageDecodeException) {
                        0
                    }
                }
                // The first use of a coded picture is no work beside its decode, or the largest grid with alpha would be refused.
                total += if (input.type in DERIVED_TYPES) made + used else maxOf(made, used)
                nested = nested || input.type in DERIVED_TYPES
            }
            // The canvas of a grid waits while a derived tile makes its own.
            if (item.type == GRID && nested && !c.isShared(item.id)) kept += pixels
            if (item.type == SATO) {
                val tokens = c.itemHeadOrNull(item, AvifSampleTransform.MAX_BYTES)?.let { AvifSampleTransform.work(it, ids.size) } ?: 0
                total += (sizes[ids[0]] ?: 0) * tokens / TOKENS_PER_PIXEL
                kept += sizes.values.drop(FREE_INPUTS).sum()
            }
            return total
        }

        private fun pixels(size: Pair<Int, Int>): Long = size.first.toLong() * size.second
    }

    /**
     * One use of an input of an overlay: [source] shows as [shown], whose stored picture of [width] by [height] is cut
     * to [crop] and turned by [orientation]. [part] of the cut picture (left, top, width and height) lies on the canvas,
     * whose place for the shown top left corner is ([x], [y]).
     */
    private class Layer(
        val source: AvifItem, val shown: Shown, val width: Int, val height: Int, val crop: IntArray, val orientation: Orientation,
        val part: IntArray, val x: Long, val y: Long,
    )

    /** The inputs of overlay [item] that lie on its canvas at least in part, in drawing order, or null when the file is cut off before its data. */
    private fun layers(c: AvifContainer, item: AvifItem): List<Layer>? {
        class Input(val shown: Shown, val width: Int, val height: Int, val crop: IntArray, val orientation: Orientation, val undo: Orientation)

        val sources = inputs(c, item)
        val ov = AvifOverlay.read(c.itemHeadOrNull(item, AvifOverlay.maxBytes(sources.size)) ?: return null, sources.size)
        val read = HashMap<Long, Input>()
        val out = ArrayList<Layer>()
        for ((index, source) in sources.withIndex()) {
            val i = read.getOrPut(source.id) {
                val shown = shown(c, source)
                val (w, h) = itemSize(c, shown.core, 1)
                val (crop, orientation) = geometry(w, h, shown.steps)
                Input(shown, w, h, crop ?: intArrayOf(0, 0, w, h), orientation, HeifGeometry.inverse(orientation))
            }
            val (x, y) = ov.offsets[index]
            val part = HeifGeometry.visible(i.orientation, i.undo, i.crop[2], i.crop[3], x, y, ov.width, ov.height) ?: continue
            out += Layer(source, i.shown, i.width, i.height, i.crop, i.orientation, part, x, y)
        }
        return out
    }

    /** The chroma subsampling of the planes of [item], as far as its headers can be read: none for gray and 4:4:4. */
    private fun subsampling(c: AvifContainer, item: AvifItem, depth: Int): Pair<Int, Int> = c.subsamplings.get(item.id) { newSubsampling(c, item, depth) }

    private fun newSubsampling(c: AvifContainer, item: AvifItem, depth: Int): Pair<Int, Int> {
        if (depth > MAX_DEPTH) return 0 to 0
        codecOf(item)?.let { codec ->
            return when (inspect(c, item, codec)?.chromaFormat) {
                1 -> 1 to 1
                2 -> 1 to 0
                else -> 0 to 0
            }
        }
        val input = c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] } ?: return 0 to 0
        val (subX, subY) = subsampling(c, input, depth + 1)
        return if (geometry(1, 1, transforms(c, input)).second.swapsAxes) subY to subX else subX to subY
    }

    /** The header of `grid` item [item], or null when the file is cut off before it. */
    private fun gridOf(c: AvifContainer, item: AvifItem): AvifGrid? =
        c.grids.get(item.id) { c.itemHeadOrNull(item, AvifGrid.MAX_BYTES)?.let { AvifGrid.read(it) } }

    /** The header of `iovl` item [item], without the offsets of its inputs, or null when the file is cut off before it. */
    private fun overlayOf(c: AvifContainer, item: AvifItem): AvifOverlay? =
        c.overlays.get(item.id) { c.itemHeadOrNull(item, AvifOverlay.maxBytes(0))?.let { AvifOverlay.read(it, 0) } }

    /** The size of [item]'s output image: [itemSize] after its transforms. */
    private fun outputSize(c: AvifContainer, item: AvifItem, depth: Int): Pair<Int, Int> {
        val (w, h) = itemSize(c, item, depth)
        val (crop, orientation) = geometry(w, h, transforms(c, item))
        val cw = crop?.get(2) ?: w
        val ch = crop?.get(3) ?: h
        return if (orientation.swapsAxes) ch to cw else cw to ch
    }

    /** The size of [item]'s reconstructed image, before its own transforms. */
    private fun itemSize(c: AvifContainer, item: AvifItem, depth: Int): Pair<Int, Int> = c.sizes.get(item.id) { newItemSize(c, item, depth) }

    private fun newItemSize(c: AvifContainer, item: AvifItem, depth: Int): Pair<Int, Int> {
        if (depth > MAX_DEPTH) throw UnsupportedImageException("AVIF derived images nested more than $MAX_DEPTH deep")
        when (item.type) {
            GRID -> gridOf(c, item)?.let { return it.width to it.height }
            IDEN -> c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] }?.let { return outputSize(c, it, depth + 1) }
            IOVL -> overlayOf(c, item)?.let { return it.width to it.height }
            TMAP -> return outputSize(c, base(c, item, depth), depth + 1)
        }
        val ispe = item.property<AvifProperty.Extent>()
        if (ispe != null) {
            // MIAF (ISO/IEC 23000-22, 7.3.6.3) has the ispe of a coded item match its reconstructed
            // size. Where a damaged file disagrees, the frame is what decodes, so probe reports it (#124).
            val codec = codecOf(item)
            if (codec != null) {
                val coded = try {
                    inspect(c, item, codec)
                } catch (_: ImageDecodeException) {
                    null
                }
                if (coded != null && coded.width > 0 && coded.height > 0) return checkedSize(item, coded, c.pictures[item.id])
            }
            // The same ceiling as a grid or an overlay, so probe promises no size past it.
            if (ispe.width !in 1..MAX_SIDE || ispe.height !in 1..MAX_SIDE || ispe.width * ispe.height > Budget.MAX_PIXELS) {
                throw ImageDecodeException("AVIF: item ${item.id} is ${ispe.width} by ${ispe.height}")
            }
            return ispe.width.toInt() to ispe.height.toInt()
        }
        val codec = codecOf(item)
        if (codec != null) {
            val h = inspect(c, item, codec) ?: throw ImageDecodeException("AVIF: item ${item.id} has no 'ispe' and its data is cut off")
            return checkedSize(item, h, c.pictures[item.id])
        }
        val first = c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] }
            ?: throw ImageDecodeException("AVIF: item ${item.id} has no size")
        return outputSize(c, first, depth + 1)
    }

    private const val MAX_SIDE = 65536L

    /**
     * The size a coded item shows: its 'ispe' where the picture is larger in both directions, as Sony's
     * HEIC thumbnails code 1664 by 1088 samples under an ispe of 1616 by 1080 with no conformance
     * window, else the coded size (#150). The samples past the ispe are the encoder's padding.
     */
    private fun shownSize(ispe: AvifProperty.Extent?, coded: Pair<Int, Int>): Pair<Int, Int> {
        if (ispe == null || ispe.width < 1 || ispe.height < 1) return coded
        // Compared as Long: an ispe past 2^31 must not wrap to a negative size.
        return if (ispe.width <= coded.first && ispe.height <= coded.second) ispe.width.toInt() to ispe.height.toInt() else coded
    }

    /** [p] cut to the [size] that [shownSize] gives; the planes stay, read through their strides. */
    private fun shown(p: AvifPlanes, size: Pair<Int, Int>): AvifPlanes =
        if (size.first == p.width && size.second == p.height) p
        else AvifPlanes(size.first, size.second, p.depth, p.subX, p.subY, p.planes, p.strides, p.fullRange)

    /**
     * Refuses a coded picture of [width] by [height] that passes the ceiling, or lies far past the size [shown]
     * of its item. The samples past the shown size are padding, and the layers under the shown one are smaller.
     * Where a picture is several times larger than the shown one, its header is damaged, and it would take
     * hundreds of megabytes for a picture of a few pixels (#274).
     */
    private fun checkCoded(width: Int, height: Int, shown: Pair<Int, Int>) {
        val coded = width.toLong() * height
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE || coded > Budget.MAX_PIXELS) {
            throw ImageDecodeException("AVIF: a coded picture of $width by $height")
        }
        if (coded > Budget.MIN_PIXELS && coded / 4 > shown.first.toLong() * shown.second) {
            throw ImageTooLargeException("AVIF: a coded picture of $width by $height for an item of ${shown.first} by ${shown.second}")
        }
    }

    /** The size [item] shows where [h] is what its codec reads from its data, and [pictures] what that data codes. */
    private fun checkedSize(item: AvifItem, h: HeifCodecInfo, pictures: CodedPictures?): Pair<Int, Int> {
        val shown = shownSize(item.property<AvifProperty.Extent>(), h.width to h.height)
        checkCoded(h.width, h.height, shown)
        if (pictures != null && pictures.pixels > 0) checkCoded(pictures.largest.first, pictures.largest.second, shown)
        return shown
    }

    private fun itemDepth(c: AvifContainer, item: AvifItem, depth: Int): Int = c.depths.get(item.id) { newItemDepth(c, item, depth) }

    private fun newItemDepth(c: AvifContainer, item: AvifItem, depth: Int): Int {
        if (depth > MAX_DEPTH) return 8
        if (item.type == SATO) item.property<AvifProperty.PixelInfo>()?.depths?.firstOrNull()?.let { return it }
        codecOf(item)?.let { codec -> configuration(item.properties, codec)?.let { return codec.inspect(it, null).bitDepthLuma } }
        // An HEVC item's depth is in the fixed header of its 'hvcC', which the core reads itself.
        if (item.type == HVC1) {
            item.properties.firstNotNullOfOrNull { p -> (p as? AvifProperty.Other)?.takeIf { it.type == HVCC }?.payload }
                ?.let { AvifContainer.hevcConfigDepths(it) }?.let { return it[1] }
        }
        val next = if (item.type == TMAP) base(c, item, depth) else c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] }
        return next?.let { itemDepth(c, it, depth + 1) } ?: 8
    }

    /**
     * [item]'s transformative properties as they apply: in MIAF's fixed order when the file has the
     * `miaf` brand, else in the order of their association (#167). A tone-mapped item shows its base image without its own.
     */
    private fun transforms(c: AvifContainer, item: AvifItem): List<AvifProperty> = when {
        item.type == TMAP -> emptyList()
        MIAF in c.brands ->
            listOfNotNull(item.property<AvifProperty.CleanAperture>(), item.property<AvifProperty.Rotation>(), item.property<AvifProperty.Mirror>())
        else -> item.properties.filter { it is AvifProperty.CleanAperture || it is AvifProperty.Rotation || it is AvifProperty.Mirror }
            .also { if (it.size > MAX_TRANSFORMS) throw UnsupportedImageException("AVIF item ${item.id} cropped and turned ${it.size} times") }
    }

    /** The transforms one item may have. A picture needs three, and every item made from this one applies them again. */
    private const val MAX_TRANSFORMS = 16

    /** The crop and orientation that [steps] give a picture of [width] by [height]. */
    private fun geometry(width: Int, height: Int, steps: List<AvifProperty>): Pair<IntArray?, Orientation> =
        HeifGeometry.fold(width, height, steps, ::cleanAperture, ::orientation)

    /** The colour code points of [item]: its own `nclx`, else its first input's, else its AV1 sequence header's. */
    private fun itemCicp(c: AvifContainer, item: AvifItem, depth: Int): AvifCicp? = c.colours.get(item.id) { newItemCicp(c, item, depth) }

    private fun newItemCicp(c: AvifContainer, item: AvifItem, depth: Int): AvifCicp? {
        if (depth > MAX_DEPTH) return null
        // A tone-mapped item's own description is that of the picture it does not show.
        if (item.type == TMAP) return passedOn(c, item)?.let { itemCicp(c, it, depth + 1) }
        // A JPEG item's samples are the RGB its decoder gives, whatever an nclx says of its YCbCr.
        if (item.type == AvifContainer.JPEG) return AvifCicp(item.property<AvifProperty.Nclx>()?.primaries ?: 2, 13, 0, true)
        item.property<AvifProperty.Nclx>()?.let { return AvifCicp(it.primaries, it.transfer, it.matrix, it.fullRange) }
        val codec = codecOf(item)
        if (codec != null) return inspect(c, item, codec)?.cicp()
        val first = c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] } ?: return null
        return itemCicp(c, first, depth + 1)
    }

    /** [item]'s property of type [T], or that of the first image a derived image is made from. */
    private inline fun <reified T : AvifProperty> itemProperty(c: AvifContainer, item: AvifItem): T? {
        var at = item
        repeat(MAX_DEPTH + 1) {
            at.property<T>()?.let { return it }
            if (codecOf(at) != null) return null
            at = c.referencesFrom(at.id, DIMG).firstOrNull()?.let { c.items[it] } ?: return null
        }
        return null
    }

    private fun itemIcc(c: AvifContainer, item: AvifItem, depth: Int): ByteArray? {
        item.property<AvifProperty.Icc>()?.let { return it.profile }
        if (codecOf(item) != null || depth > MAX_DEPTH) return null
        val first = c.referencesFrom(item.id, DIMG).firstOrNull()?.let { c.items[it] } ?: return null
        return itemIcc(c, first, depth + 1)
    }

    /**
     * The orientation that displays an image turned [rotation] times 90 degrees anticlockwise
     * and then mirrored, top for bottom on axis 0 and left for right on axis 1, as an EXIF
     * orientation: the image turned clockwise by some quarter turns, then flipped left for right.
     */
    private fun orientation(rotation: AvifProperty.Rotation?, mirror: AvifProperty.Mirror?): Orientation {
        // A turn of a quarters anticlockwise is -a clockwise.
        var turns = (-(rotation?.angle ?: 0)) and 3
        var flipped = false
        if (mirror != null) {
            flipped = true
            // Top for bottom is left for right after a half turn.
            if (mirror.axis == 0) turns = (turns + 2) and 3
        }
        return when (turns) {
            0 -> if (flipped) Orientation.FlipHorizontal else Orientation.Normal
            1 -> if (flipped) Orientation.Transpose else Orientation.Rotate90
            2 -> if (flipped) Orientation.FlipVertical else Orientation.Rotate180
            else -> if (flipped) Orientation.Transverse else Orientation.Rotate270
        }
    }

    /**
     * The rectangle of a clean aperture (ISO/IEC 14496-12 section 12.1.4) as libavif derives it:
     * centred on the image's centre plus the offset, with whole-sample sides and corner. One that
     * names no such rectangle inside the image is left out, as a reader that cannot apply it would.
     */
    private fun cleanAperture(p: AvifProperty.CleanAperture, width: Int, height: Int): IntArray? {
        if (p.widthD <= 0 || p.heightD <= 0 || p.horizOffD <= 0 || p.vertOffD <= 0 || p.widthN < 0 || p.heightN < 0) return null
        if (p.widthN % p.widthD != 0L || p.heightN % p.heightD != 0L) return null
        val w = p.widthN / p.widthD
        val h = p.heightN / p.heightD
        // left = width / 2 + horizOff - w / 2, kept in halves of a sample over horizOffD.
        val left2 = (width - w) * p.horizOffD + 2 * p.horizOffN
        val top2 = (height - h) * p.vertOffD + 2 * p.vertOffN
        if (left2 % (2 * p.horizOffD) != 0L || top2 % (2 * p.vertOffD) != 0L) return null
        val left = left2 / (2 * p.horizOffD)
        val top = top2 / (2 * p.vertOffD)
        if (w <= 0 || h <= 0 || left < 0 || top < 0 || left + w > width || top + h > height) return null
        if (left == 0L && top == 0L && w == width.toLong() && h == height.toLong()) return null
        return intArrayOf(left.toInt(), top.toInt(), w.toInt(), h.toInt())
    }

    // ---- decoding -------------------------------------------------------------------

    /** A picture at 16 bits, which rounds to the one [decode] gives. */
    private fun wideBitmap(width: Int, height: Int, channels: Int, samples: ShortArray): KiteBitmap16 =
        KiteBitmap16(width, height, channels, samples).also { it.rounds = true }

    /** A decoded picture at 8 bits, at 16, or both. */
    private class Rendered(val narrow: KiteBitmap?, val wide: KiteBitmap16?) {
        val bitmap: KiteBitmap get() = narrow!!
    }

    private fun render(p: Plan, wide: Boolean, cancel: (() -> Unit)? = null): Rendered {
        p.unsupported?.let { throw UnsupportedImageException(it) }
        val c = p.c
        val out = if (p.shown?.core?.type == IOVL) {
            overlay(c, p.shown.core, alphaPlanes(c, p.shown, p.width, p.height, 0, cancel), p.premultiplied, p.hasAlpha, wide, cancel)
        } else {
            val color = if (p.track != null) trackPlanes(c, p.track, cancel) else planes(c, p.shown!!.core, 0, cancel)
            val alpha = if (p.alphaTrack != null) trackPlanes(c, p.alphaTrack, cancel) else p.shown?.let { alphaPlanes(c, it, p.width, p.height, 0, cancel) }
            convert(color, alpha, p.premultiplied, p.cicp ?: AvifCicp(2, 2, 2, color.fullRange), wide)
        }
        val width = out.narrow?.width ?: out.wide!!.width
        val height = out.narrow?.height ?: out.wide!!.height
        val crop = p.crop?.takeIf { it[0] + it[2] <= width && it[1] + it[3] <= height } ?: return out
        return Rendered(out.narrow?.let { cropped(it, crop) }, out.wide?.let { cropped(it, crop) })
    }

    // ---- reducing a grid while it decodes (#151) ------------------------------------------

    /**
     * Whether [downscaledGrid] reduces [data] band by band: a still image whose shown item is a
     * `grid` of coded tiles, with no alpha, or an alpha item that is coded or is a grid of coded
     * tiles laid out as the colour grid's.
     */
    fun reducesWhileDecoding(data: ByteArray): Boolean = try {
        banded(plan(data, probing = false))
    } catch (_: ImageDecodeException) {
        false
    }

    private fun banded(p: Plan): Boolean {
        if (p.track != null || p.alphaTrack != null || p.unsupported != null) return false
        val item = p.shown!!.core.takeIf { it.type == GRID } ?: return false
        val c = p.c
        // An alpha image that covers the picture after a transform is put back under the stored samples whole.
        if (p.alphaItem != null && p.shown.alphaSteps.isNotEmpty()) return false
        if (inputs(c, item).any { codecOf(it) == null }) return false
        val alpha = p.alphaItem ?: return true
        if (codecOf(alpha) != null) return true
        if (alpha.type != GRID || inputs(c, alpha).any { codecOf(it) == null }) return false
        val g = AvifGrid.read(c.itemHead(item, AvifGrid.MAX_BYTES))
        val a = AvifGrid.read(c.itemHead(alpha, AvifGrid.MAX_BYTES))
        return g.rows == a.rows && g.columns == a.columns && g.width == a.width && g.height == a.height
    }

    /**
     * [data] as `decode(data).downscaledTo(width, height)` gives it, with [transform] applied to
     * each band of rows after the conversion to RGB, as the facade converts colour before it scales.
     * The grid decodes one row of tiles at a time, its rows convert to RGB once the chroma rows
     * their upsampling reads are in, and they go to a [BandScaler] and are dropped, so the picture
     * never exists at full size. With [wide], each band also comes at 16 bits a sample, as
     * [decode16] gives it. Null when [reducesWhileDecoding] is false, when the size is not a
     * reduction, when [grayOnly] and the picture is in colour, or when the alpha grid's tiles are
     * not the size of the colour grid's: the caller then decodes in full.
     */
    fun downscaledGrid(
        data: ByteArray,
        width: Int,
        height: Int,
        wide: Boolean,
        grayOnly: Boolean,
        cancel: (() -> Unit)?,
        transform: (KiteBitmap, KiteBitmap16?) -> KiteBitmap,
    ): KiteBitmap? = labelled(data) {
        val p = plan(data, probing = false)
        if (!banded(p)) return@labelled null
        val c = p.c
        val item = p.shown!!.core
        val crop = p.crop ?: intArrayOf(0, 0, p.width, p.height)
        val (cropLeft, cropTop, shownWidth, shownHeight) = crop.toList()
        if (width !in 1..shownWidth || height !in 1..shownHeight || (width == shownWidth && height == shownHeight)) return@labelled null
        val grid = AvifGrid.read(c.itemHead(item, AvifGrid.MAX_BYTES))
        val tiles = inputs(c, item)
        fun tile(t: AvifItem): AvifPlanes {
            cancel?.invoke()
            return outputPlanes(c, t, 1, cancel)
        }
        val color = AvifGridWindow(grid, tiles.size, maxPlanes = 3, tile = { tile(tiles[it]) }, parallel = parallelTiles(c, tiles))
        val alphaItem = p.alphaItem
        val alphaGrid = alphaItem?.takeIf { it.type == GRID }?.let { a ->
            val alphaTiles = inputs(c, a)
            AvifGridWindow(
                AvifGrid.read(c.itemHead(a, AvifGrid.MAX_BYTES)), alphaTiles.size, maxPlanes = 1, tile = { tile(alphaTiles[it]) },
                prepare = ::fullRangeAlpha, parallel = parallelTiles(c, alphaTiles),
            )
        }
        val scaler = BandScaler(shownWidth, shownHeight, width, height)
        val w = grid.width
        val h = grid.height
        var alphaWhole: AvifPlanes? = null
        var cicp: AvifCicp? = null
        var done = 0
        for (row in 0 until grid.rows) {
            color.load(row)
            alphaGrid?.load(row)
            val f = color.first!!
            if (row == 0) {
                if (grayOnly && !f.monochrome) return@labelled null
                if (alphaGrid != null && alphaGrid.first!!.height != f.height) return@labelled null
                cicp = p.cicp ?: AvifCicp(2, 2, 2, f.fullRange)
            }
            // A luma row of 4:2:0 reads the chroma row below its own when it is odd, which the next row of tiles holds.
            val end = if (row == grid.rows - 1) h else color.loaded - (if (!f.monochrome && f.subY != 0) 1 else 0)
            if (alphaItem != null && alphaGrid == null && alphaWhole == null) {
                alphaWhole = fullRangeAlpha(planes(c, alphaItem, 0, cancel)).also { a ->
                    checkAlpha(a, w, h)
                }
            }
            val alpha = alphaGrid?.view() ?: alphaWhole
            val alphaTop = alphaGrid?.top ?: 0
            val image = color.view()
            val channels = if (alpha != null) 4 else 3
            val bandRows = maxOf(1, BAND_PIXELS / w)
            var from = maxOf(done, cropTop)
            val until = minOf(end, cropTop + shownHeight)
            while (from < until) {
                val to = minOf(until, from + bandRows)
                val out8 = IntArray(w * (to - from))
                val out16 = if (wide) ShortArray(w * (to - from) * channels) else null
                AvifColor.convert(image, cicp!!, alpha, p.premultiplied, out8, out16, from, to, color.top, alphaTop)
                val band = transform(KiteBitmap(w, to - from, out8), out16?.let { wideBitmap(w, to - from, channels, it) })
                for (j in from until to) scaler.add(band.argb, (j - from) * w + cropLeft)
                from = to
            }
            done = end
        }
        scaler.result()
    }

    /** About how many pixels [downscaledGrid] and [overlay] convert at once: a band of rows this size or one row. */
    private const val BAND_PIXELS = 1 shl 16

    private fun convert(color: AvifPlanes, alpha: AvifPlanes?, premultiplied: Boolean, cicp: AvifCicp, wide: Boolean): Rendered {
        val a = alpha?.let { fullRangeAlpha(it) }
        if (a != null) checkAlpha(a, color.width, color.height)
        val out8 = if (wide) null else IntArray(color.width * color.height)
        val channels = if (a != null) 4 else 3
        val out16 = if (wide) ShortArray(color.width * color.height * channels) else null
        AvifColor.convert(color, cicp, a, premultiplied, out8, out16)
        return Rendered(out8?.let { KiteBitmap(color.width, color.height, it) }, out16?.let { wideBitmap(color.width, color.height, channels, it) })
    }

    private fun checkAlpha(alpha: AvifPlanes, width: Int, height: Int) {
        if (alpha.width != width || alpha.height != height) {
            throw ImageDecodeException("AVIF: the alpha image is ${alpha.width} by ${alpha.height}, the colour image $width by $height")
        }
    }

    /** An alpha plane in full range: limited range was allowed by AVIF 1.0, and libavif stretches it. */
    private fun fullRangeAlpha(p: AvifPlanes): AvifPlanes {
        if (p.fullRange) return p
        val plane = p.planes[0]
        val out = ShortArray(plane.size) { AvifColor.limitedToFull(p.depth, plane[it].toInt() and 0xFFFF).toShort() }
        return AvifPlanes(p.width, p.height, p.depth, p.subX, p.subY, arrayOf(out), p.strides.copyOf(1), true)
    }

    private fun cropped(b: KiteBitmap, r: IntArray): KiteBitmap {
        val (x0, y0, w, h) = r.toList()
        val out = IntArray(w * h)
        for (y in 0 until h) b.argb.copyInto(out, y * w, (y0 + y) * b.width + x0, (y0 + y) * b.width + x0 + w)
        return KiteBitmap(w, h, out)
    }

    private fun cropped(b: KiteBitmap16, r: IntArray): KiteBitmap16 {
        val (x0, y0, w, h) = r.toList()
        val ch = b.channels
        val out = ShortArray(w * h * ch)
        for (y in 0 until h) b.samples.copyInto(out, y * w * ch, ((y0 + y) * b.width + x0) * ch, ((y0 + y) * b.width + x0 + w) * ch)
        return wideBitmap(w, h, ch, out)
    }

    /**
     * The first frame of [track] as it plays. That is the picture of the first sample, unless a
     * picture decoded after it shows before it, as a leading picture of HEVC can; then the frame
     * comes from the sequence decoded in output order.
     */
    private fun trackPlanes(c: AvifContainer, track: AvifTrack, cancel: (() -> Unit)? = null): AvifPlanes {
        if (track.sizes.isEmpty()) throw ImageDecodeException("AVIF: track ${track.id} has no samples")
        val codec = trackCodec(track)
        val config = configuration(track.properties, codec)
        val first = c.sampleSpan(track, 0)
        val h = codec.inspect(config, first.data, first.start, first.end)
        if (track.presentationOrder[0] != 0) {
            val check = StillCheck(h.width to h.height, c.data.size)
            return TrackReader(c, track, cancel, check).next() ?: throw ImageDecodeException("AVIF: track ${track.id} shows no frame")
        }
        return still(codec, config, first, StillCheck(h.width to h.height, c.data.size), 0, 0xFFFF, cancel)
    }

    /**
     * The picture that [span] shows, decoded by [codec] under [check]. The core's own AV1 decoder reads it in place; a
     * session takes an array.
     */
    private fun still(codec: HeifCodec, config: ByteArray?, span: AvifSpan, check: StillCheck, operatingPoint: Int, layer: Int, cancel: (() -> Unit)?): AvifPlanes {
        if (codec === Av1Codec) return planesOf(Av1Codec.still(config, span, operatingPoint, layer, check, cancel))
        return planesOf(codec.open(config, check).decode(span.bytes(), cancel) ?: throw ImageDecodeException("AVIF: an item of type '${codec.itemType}' shows no picture"))
    }

    /**
     * Whether the tile runner may decode [tiles] at the same time (#152): only coded items that no
     * other input names, since those go through the shared cache of [AvifContainer.decoded] and a
     * derived tile would hand its own inputs to the runner from inside a job.
     */
    private fun parallelTiles(c: AvifContainer, tiles: List<AvifItem>): Boolean =
        tiles.all { it.type !in DERIVED_TYPES && !c.isShared(it.id) }

    /** The YUV or gray planes of [item], before conversion to RGB. */
    private fun planes(c: AvifContainer, item: AvifItem, depth: Int, cancel: (() -> Unit)? = null): AvifPlanes {
        if (!c.isShared(item.id)) return uncachedPlanes(c, item, depth, cancel)
        return c.decoded.getOrPut(item.id) { uncachedPlanes(c, item, depth, cancel) }
    }

    private fun uncachedPlanes(c: AvifContainer, item: AvifItem, depth: Int, cancel: (() -> Unit)?): AvifPlanes {
        if (depth > MAX_DEPTH) throw UnsupportedImageException("AVIF derived images nested more than $MAX_DEPTH deep")
        return when (item.type) {
            in DERIVED_TYPES -> derivedPlanes(c, item, depth, cancel)
            else -> {
                val codec = codecOf(item) ?: throw UnsupportedImageException("AVIF item of type '${fourccName(item.type)}'")
                val config = configuration(item.properties, codec)
                if (config == null && codec !== JpegItemCodec) throw ImageDecodeException("AVIF: item ${item.id} has no '${codec.configurationType}'")
                val data = c.itemSpan(item)
                // The plan has read every item's headers; one it did not is read without keeping it, as a tile runner
                // may be running this.
                val pictures = c.pictures[item.id] ?: CodedPictures()
                val shown = checkedSize(item, c.inspected[item.id] ?: inspect(item, codec, data, pictures), pictures)
                val planes = still(codec, config, data, StillCheck(shown, c.data.size), operatingPoint(item), layer(item), cancel)
                shown(planes, shownSize(item.property<AvifProperty.Extent>(), planes.width to planes.height))
            }
        }
    }

    /** The planes of [item] after its own transforms, as an image derived from it takes them (#247). */
    private fun outputPlanes(c: AvifContainer, item: AvifItem, depth: Int, cancel: (() -> Unit)?): AvifPlanes {
        val p = planes(c, item, depth, cancel)
        val (crop, orientation) = geometry(p.width, p.height, transforms(c, item))
        return HeifGeometry.transformed(p, crop, orientation)
    }

    /** The alpha image of [s] under its core's [width] by [height] stored samples, or null when it has none. */
    private fun alphaPlanes(c: AvifContainer, s: Shown, width: Int, height: Int, depth: Int, cancel: (() -> Unit)?): AvifPlanes? {
        val p = planes(c, s.alpha ?: return null, depth, cancel)
        val (crop, orientation) = geometry(width, height, s.alphaSteps)
        return HeifGeometry.undone(p, crop, orientation, width, height)
    }

    private fun derivedPlanes(c: AvifContainer, item: AvifItem, depth: Int, cancel: (() -> Unit)?): AvifPlanes {
        return when (item.type) {
            GRID -> {
                val tiles = inputs(c, item)
                AvifGrid.assemble(AvifGrid.read(c.itemHead(item, AvifGrid.MAX_BYTES)), tiles.size, parallelTiles(c, tiles)) {
                    cancel?.invoke()
                    outputPlanes(c, tiles[it], depth + 1, cancel)
                }
            }
            SATO -> {
                val made = HashMap<Long, AvifPlanes>()
                val sources = inputs(c, item).map { made.getOrPut(it.id) { outputPlanes(c, it, depth + 1, cancel) } }
                val bits = item.property<AvifProperty.PixelInfo>()?.depths?.firstOrNull()
                    ?: throw ImageDecodeException("AVIF: sample transform item ${item.id} has no 'pixi'")
                val full = item.property<AvifProperty.Nclx>()?.fullRange ?: sources.first().fullRange
                AvifSampleTransform.apply(c.itemHead(item, AvifSampleTransform.MAX_BYTES), sources, bits, full, cancel)
            }
            TMAP -> outputPlanes(c, base(c, item, depth), depth + 1, cancel)
            IDEN -> outputPlanes(c, inputs(c, item).first(), depth + 1, cancel)
            else -> throw UnsupportedImageException("AVIF item of type '${fourccName(item.type)}'")
        }
    }

    /**
     * An overlay: its canvas filled with its colour, then each input drawn at its offset, in
     * order, over what is under it. The inputs are converted to RGB with their own colour
     * properties first, so this works in 16 bits and narrows once. Only the part of
     * each that lies on the canvas converts, a band of rows at a time, so that no input exists in RGB at its full size
     * (#328) and one that hardly shows costs little. The overlay's own [alpha] image
     * then multiplies the canvas's opacity (#248), and divides its colour when that is [premultiplied].
     * The result has an alpha channel when the file declares one, [hasAlpha].
     */
    private fun overlay(c: AvifContainer, item: AvifItem, alpha: AvifPlanes?, premultiplied: Boolean, hasAlpha: Boolean, wide: Boolean, cancel: (() -> Unit)?): Rendered {
        val layers = layers(c, item)
        val ov = overlayOf(c, item)
        if (layers == null || ov == null) throw ImageDecodeException("AVIF: overlay item ${item.id} extends past the end of the file")
        val w = ov.width
        val h = ov.height
        val canvas = ShortArray(w * h * 4)
        for (i in 0 until w * h) for (k in 0 until 4) canvas[i * 4 + k] = ov.fill[k].toShort()
        val uses = HashMap<Long, Int>()
        for (layer in layers) uses[layer.source.id] = (uses[layer.source.id] ?: 0) + 1
        val kept = HashMap<Long, Pair<AvifPlanes, AvifPlanes?>>()
        for (layer in layers) {
            cancel?.invoke()
            val id = layer.source.id
            val (color, inputAlpha) = kept[id] ?: layerPlanes(c, layer, cancel)
            val left = uses.getValue(id) - 1
            uses[id] = left
            if (left > 0) kept[id] = color to inputAlpha else kept -= id
            drawLayer(layer, color, itemCicp(c, layer.source, 0) ?: AvifCicp(2, 2, 2, color.fullRange), inputAlpha, canvas, w)
        }
        if (alpha != null) mask(canvas, w, h, alpha, premultiplied)
        val whole = wideBitmap(w, h, 4, canvas)
        if (!wide) return Rendered(whole.toBitmap(), null)
        return Rendered(null, if (hasAlpha) whole else wideBitmap(w, h, 3, ShortArray(w * h * 3) { canvas[(it / 3) * 4 + it % 3] }))
    }

    /** Multiplies the opacity of the RGBA pixels of [canvas], [w] by [h] of them, by [alpha], whose colour it divides when [premultiplied]. */
    private fun mask(canvas: ShortArray, w: Int, h: Int, alpha: AvifPlanes, premultiplied: Boolean) {
        checkAlpha(alpha, w, h)
        val a = fullRangeAlpha(alpha)
        val max = (1L shl a.depth) - 1
        for (y in 0 until h) for (x in 0 until w) {
            val v = minOf(a.sample(0, y * a.strides[0] + x).toLong(), max)
            val d = (y * w + x) * 4
            if (premultiplied && v < max) {
                for (k in 0 until 3) {
                    canvas[d + k] = if (v == 0L) 0 else minOf(((canvas[d + k].toInt() and 0xFFFF) * max + v / 2) / v, 65535L).toShort()
                }
            }
            canvas[d + 3] = (((canvas[d + 3].toInt() and 0xFFFF) * v + max / 2) / max).toShort()
        }
    }

    /** The colour and the alpha samples that [layer] draws. */
    private fun layerPlanes(c: AvifContainer, layer: Layer, cancel: (() -> Unit)?): Pair<AvifPlanes, AvifPlanes?> {
        val color = planes(c, layer.shown.core, 1, cancel)
        if (color.width != layer.width || color.height != layer.height) {
            throw ImageDecodeException("AVIF: item ${layer.source.id} decodes to ${color.width} by ${color.height}, not ${layer.width} by ${layer.height}")
        }
        val alpha = alphaPlanes(c, layer.shown, color.width, color.height, 1, cancel)?.let { fullRangeAlpha(it) }
        if (alpha != null) checkAlpha(alpha, color.width, color.height)
        return color to alpha
    }

    /** Converts the part of [layer] that lies on [canvas], of [w] RGBA pixels a row, and draws it, a band of rows at a time. */
    private fun drawLayer(layer: Layer, color: AvifPlanes, cicp: AvifCicp, alpha: AvifPlanes?, canvas: ShortArray, w: Int) {
        val (px, py, pw, ph) = layer.part.toList()
        val left = layer.crop[0] + px
        val top = layer.crop[1]
        val channels = if (alpha != null) 4 else 3
        val rows = maxOf(1, BAND_PIXELS / pw)
        val band = ShortArray(minOf(rows, ph) * pw * channels)
        for (from in py until py + ph step rows) {
            val to = minOf(from + rows, py + ph)
            AvifColor.convert(color, cicp, alpha, layer.shown.premultiplied, null, band, top + from, top + to, left = left, right = left + pw)
            draw(band, channels, layer, from, to, canvas, w)
        }
    }

    /** Draws rows [from] to [to] of the cut picture of [layer] on [canvas]. [band] holds its part of them, [channels] samples a pixel. */
    private fun draw(band: ShortArray, channels: Int, layer: Layer, from: Int, to: Int, canvas: ShortArray, w: Int) {
        val (px, _, pw, _) = layer.part.toList()
        val step = HeifGeometry.steps(layer.orientation, layer.crop[2], layer.crop[3])
        for (y in from until to) {
            for (x in px until px + pw) {
                val cx = layer.x + step[0] + step[2] * x + step[4] * y
                val cy = layer.y + step[1] + step[3] * x + step[5] * y
                val s = ((y - from) * pw + x - px) * channels
                val d = ((cy * w + cx) * 4).toInt()
                val sa = if (channels == 4) band[s + 3].toInt() and 0xFFFF else 65535
                if (sa == 65535) {
                    for (k in 0 until 3) canvas[d + k] = band[s + k]
                    canvas[d + 3] = (-1).toShort()
                    continue
                }
                // Source over, in straight alpha, with alphas as fractions of 1.
                val a = sa / 65535.0
                val b = (canvas[d + 3].toInt() and 0xFFFF) / 65535.0 * (1 - a)
                val outA = a + b
                for (k in 0 until 3) {
                    val sc = (band[s + k].toInt() and 0xFFFF).toDouble()
                    val dc = (canvas[d + k].toInt() and 0xFFFF).toDouble()
                    val v = if (outA == 0.0) 0.0 else (sc * a + dc * b) / outA
                    canvas[d + k] = (v + 0.5).toInt().coerceIn(0, 65535).toShort()
                }
                canvas[d + 3] = (outA * 65535 + 0.5).toInt().coerceIn(0, 65535).toShort()
            }
        }
    }
}
