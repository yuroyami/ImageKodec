package io.github.yuroyami.imagekodec

/**
 * How a decoded image relates to the scene it was captured from: the EXIF
 * `Orientation` tag (TIFF tag 274), which phone cameras write instead of
 * physically rotating pixels. A portrait photo is usually stored landscape with
 * [Rotate90] set, so anything that draws raw decoded pixels shows it sideways.
 *
 * [KiteBitmap.oriented] applies one of these; [ImageInfo.orientation] and
 * `ImageKodec.decode(applyOrientation = true)` are where they come from.
 *
 * The [exifValue]s are the wire numbers 1..8. Anything else in a file is
 * treated as [Normal], which is what every renderer does with garbage here.
 */
public enum class Orientation(public val exifValue: Int) {
    /** Stored as displayed. */
    Normal(1),

    /** Mirrored left-to-right. */
    FlipHorizontal(2),

    /** Upside down. */
    Rotate180(3),

    /** Mirrored top-to-bottom. */
    FlipVertical(4),

    /** Mirrored across the main diagonal (transpose): rows become columns. */
    Transpose(5),

    /** Rotate a quarter turn clockwise to display. */
    Rotate90(6),

    /** Mirrored across the anti-diagonal (transverse). */
    Transverse(7),

    /** Rotate a quarter turn counter-clockwise to display. */
    Rotate270(8),
    ;

    /**
     * True when applying this swaps width and height ([Transpose], [Rotate90],
     * [Transverse], [Rotate270]). Useful for laying out before you decode.
     */
    public val swapsAxes: Boolean
        get() = this == Transpose || this == Rotate90 || this == Transverse || this == Rotate270

    public companion object {
        /** Map an EXIF wire value to an [Orientation]; anything invalid is [Normal]. */
        public fun fromExif(value: Int): Orientation =
            entries.firstOrNull { it.exifValue == value } ?: Normal
    }
}

/**
 * What a file says about itself, read from its header alone: no pixel decode, no
 * multi-megabyte allocation. This is what you want for laying out a grid before
 * the images arrive, rejecting an upload that's 20000 px wide, or deciding
 * whether a decoder should claim a file at all.
 *
 * ```kotlin
 * val info = ImageKodec.probe(bytes)
 * if (info.width.toLong() * info.height > budget) reject()
 * grid.reserve(info.displayWidth, info.displayHeight)   // orientation applied
 * ```
 *
 * Cost is proportional to the header, not the image: a few hundred bytes for
 * PNG/JPEG/BMP/TIFF/WebP. GIF walks frame descriptors while skipping compressed
 * sub-blocks. The EXIF block of a WebP stands after the image, and that of a PNG
 * can, so [orientation] needs the whole file there; chunks are skipped, not read.
 * APNG reports the frame count declared by `acTL`; only animation
 * decoding validates that the complete frame sequence matches that declaration.
 *
 * @property format the container, same value [ImageKodec.detect] returns
 * @property width stored pixel width, before [orientation]
 * @property height stored pixel height, before [orientation]
 * @property bitDepth bits per channel as stored (8 for most things, 1..16 for PNG/TIFF)
 * @property hasAlpha the file declares an alpha channel or transparency. This is
 *   what the container says, not a pixel scan: an RGBA PNG whose pixels are all
 *   opaque still reports true. Use [KiteBitmap.hasTransparency] for the truth.
 *   A GIF counts as transparent when a frame can leave a part of the screen clear:
 *   by a transparent index, by covering less than the screen, or by a disposal.
 * @property frameCount number of animation frames; 1 for stills, and 1 for every
 *   page of a TIFF, whose pages are separate images rather than frames
 * @property loopCount total animation plays, normalized across formats: 0 = forever,
 *   1 for stills. Long preserves the full unsigned APNG play field.
 * @property orientation the orientation the file declares, [Orientation.Normal] when absent:
 *   the EXIF tag of a JPEG, PNG, WebP or TIFF, or what the format has in its place. A JPEG 2000,
 *   GIF or BMP file has none
 * @property isDecodable whether this build's [ImageKodec.decode] can actually
 *   produce pixels for this file. False means the format or a specific feature
 *   isn't implemented, or the size is past the decoder's limits; [unsupportedReason]
 *   names it. It is also false for WebP data
 *   that ends before its first image chunk, because nothing yet says what the image holds.
 * @property unsupportedReason human-readable reason when [isDecodable] is false
 * @property pageCount number of pages: every image file directory in a TIFF's
 *   main chain, every top-level image of a HEIC or AVIF file (its images that are
 *   no thumbnail, auxiliary image, tile or other alternative of the primary, the
 *   primary first), and 1 for every other format. The other fields describe the page
 *   that was probed, the first unless [ImageKodec.probePage] asked for another.
 * @property colorProfile what the file declares about its color space (an embedded
 *   ICC profile, and PNG's sRGB, gamma, chromaticity and cICP chunks), or null
 *   when it declares nothing. A decode applies it only when its `colorTarget` asks;
 *   without one, decoded samples are the file's own.
 */
public class ImageInfo internal constructor(
    public val format: ImageFormat,
    public val width: Int,
    public val height: Int,
    public val bitDepth: Int,
    public val hasAlpha: Boolean,
    public val frameCount: Int,
    public val loopCount: Long,
    public val orientation: Orientation,
    public val isDecodable: Boolean,
    public val unsupportedReason: String? = null,
    public val pageCount: Int = 1,
    public val colorProfile: ColorProfile? = null,
) {
    /** True when [frameCount] > 1. */
    public val isAnimated: Boolean get() = frameCount > 1

    /**
     * The colour channels the image decodes to, known from the header before any decode: 1 for
     * gray, 3 for colour (RGB or YCbCr), 4 for CMYK or YCCK, whose ink a decode converts, and 0
     * where the format cannot say from its header. A palette counts as the
     * colours it holds. For a JPEG 2000 image it follows the colour boxes (`colr`, `pclr`,
     * `cmap`, `cdef`, ITU-T T.800 I.5.3), so it agrees with what the decoder gives, and a
     * renderer can fix an image's colour space when a page loads without decoding it (#119).
     *
     * A colour profile for another space than this does not fit the image and converts nothing.
     */
    public var colorChannels: Int = 0
        internal set

    /**
     * The size of the largest thumbnail the file carries, or 0 by 0 for none: the `thmb` items of a
     * HEIC or AVIF file, or the thumbnail in the EXIF of a JPEG. [ImageKodec.decodeThumbnail]
     * decodes one (#150).
     */
    public var thumbnailWidth: Int = 0
        internal set

    /** See [thumbnailWidth]. */
    public var thumbnailHeight: Int = 0
        internal set

    /**
     * The page of the left-eye image of a stereo pair, such as a spatial photo, or -1: a HEIF file's
     * `ster` entity group names its two images, and each is a page (#168).
     */
    public var stereoLeftPage: Int = -1
        internal set

    /** The page of the right-eye image of a stereo pair, or -1. See [stereoLeftPage]. */
    public var stereoRightPage: Int = -1
        internal set

    /** [width] after [orientation] is applied: what the user will actually see. */
    public val displayWidth: Int get() = if (orientation.swapsAxes) height else width

    /** [height] after [orientation] is applied. */
    public val displayHeight: Int get() = if (orientation.swapsAxes) width else height

    override fun toString(): String = buildString {
        append("ImageInfo($format ${width}x$height")
        if (bitDepth != 8) append(" ${bitDepth}bit")
        if (hasAlpha) append(" alpha")
        if (isAnimated) append(" ${frameCount}f")
        if (pageCount > 1) append(" ${pageCount}p")
        if (orientation != Orientation.Normal) append(" $orientation")
        if (!isDecodable) append(" UNDECODABLE")
        append(")")
    }
}
