package io.github.yuroyami.imagekodec

/**
 * The metadata of a photo that a re-encode can carry over (#129): the [exif] block, the [xmp]
 * packet and the [icc] colour profile. [ImageKodec.readMetadata] reads them from every format that
 * carries them, and the encoders that take an [ImageMetadata] write what their format has a place
 * for (#186), so a re-encoded camera photo keeps its capture date, its place, its camera and its
 * colours. A GIF keeps no EXIF, and a BMP only the profile.
 *
 * The arrays are kept as given, not copied: treat them as read-only.
 *
 * @property exif the EXIF block: the TIFF structure that follows `Exif\0\0` in a JPEG APP1
 *   segment, as a PNG `eXIf` chunk stores it, or null.
 * @property xmp the XMP packet, as text, or null.
 * @property icc the ICC profile, or null. An encoder leaves out a profile that is not of the colour
 *   space it writes, such as the CMYK one of a photo that a decode turned into RGB (#283).
 * @property gainMap the gain map of an Ultra HDR JPEG, or null (#130).
 */
public class ImageMetadata private constructor(builder: Builder) {
    public val exif: ByteArray? = builder.exif
    public val xmp: String? = builder.xmp
    public val icc: ByteArray? = builder.icc
    public val gainMap: GainMap? = builder.gainMap

    /** With every field null. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `ImageMetadata { exif = block }`.
     *
     * Inside the braces a name means the [Builder]'s property before any of the class around them, so
     * `exif = exif` sets nothing there: write `this@Page.exif` for the property of a class `Page`.
     */
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the fields added since. */
    @Deprecated("Use ImageMetadata { exif = block }. This constructor cannot take new fields.")
    public constructor(
        exif: ByteArray? = null,
        xmp: String? = null,
        icc: ByteArray? = null,
        gainMap: GainMap? = null,
    ) : this(
        Builder().also {
            it.exif = exif
            it.xmp = xmp
            it.icc = icc
            it.gainMap = gainMap
        },
    )

    /** True when there is nothing to write. */
    public val isEmpty: Boolean get() = exif == null && xmp == null && icc == null && gainMap == null

    /**
     * This metadata with the EXIF orientation set to 1, for pixels that a decode with
     * `applyOrientation = true` has already turned upright: a copied orientation would turn the
     * photo a second time. A [gainMap] turns the same way, or is left out when it cannot be
     * decoded. Metadata with no EXIF block, or an EXIF block with no orientation, comes back as it is.
     */
    public fun upright(): ImageMetadata {
        val block = exif ?: return this
        val orientation = Orientation.fromExif(io.github.yuroyami.imagekodec.codec.MetadataIo.orientation(block) ?: return this)
        val fixed = io.github.yuroyami.imagekodec.codec.MetadataIo.withOrientation(block, 1) ?: return this
        // The gain map is stored the way the main image is, so it turns with the pixels (#130).
        val turned = if (orientation == Orientation.Normal) gainMap else gainMap?.let { io.github.yuroyami.imagekodec.codec.UltraHdr.oriented(it, orientation) }
        // Inside the braces this@ImageMetadata is the builder, since the constructor's name labels its lambda.
        val own = this
        return ImageMetadata {
            exif = fixed
            xmp = own.xmp
            icc = own.icc
            gainMap = turned
        }
    }

    override fun toString(): String =
        "ImageMetadata(exif=${exif?.size ?: 0} bytes, xmp=${xmp?.length ?: 0} chars, icc=${icc?.size ?: 0} bytes, gainMap=$gainMap)"

    /** The values for [ImageMetadata], which says what they mean. Each is at its default until it is set. */
    public class Builder {
        public var exif: ByteArray? = null
        public var xmp: String? = null
        public var icc: ByteArray? = null
        public var gainMap: GainMap? = null

        /** The [ImageMetadata] with these values. */
        public fun build(): ImageMetadata = ImageMetadata(this)
    }
}
