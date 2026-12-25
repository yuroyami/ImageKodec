package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * The settings of a BMP encode (#184), for [ImageKodec.encodeBmp]. The defaults give the bytes the
 * call without options gives.
 *
 * @property bitsPerPixel the depth of each pixel: null picks 24 for an opaque bitmap and 32 for
 *   one with alpha, as the call without options does. 1, 4 and 8 write a palette of the bitmap's
 *   colours in the order they first appear, and need an opaque bitmap of at most 2, 16 or 256
 *   colours. 16 writes 5 bits each of red, green and blue (BI_RGB), each rounded to the nearest of
 *   its 32 levels, so it is lossy for most bitmaps. 24 is BI_RGB and needs an opaque bitmap. 32 is
 *   BI_BITFIELDS under a BITMAPV4HEADER with an alpha mask. Every depth but 16 is lossless.
 * @property rle compress the palette indices with BI_RLE8 at 8 bits or BI_RLE4 at 4 bits. Every
 *   pixel is written, with no delta jumps, so a reader leaves no hole.
 */
public class BmpEncodeOptions private constructor(builder: Builder) {
    public val bitsPerPixel: Int? = builder._bitsPerPixel
    public val rle: Boolean = builder._rle

    init {
        require(bitsPerPixel == null || bitsPerPixel in intArrayOf(1, 4, 8, 16, 24, 32)) {
            "BMP: bitsPerPixel must be 1, 4, 8, 16, 24 or 32, was $bitsPerPixel"
        }
        require(!rle || bitsPerPixel == 4 || bitsPerPixel == 8) { "BMP: RLE needs 4 or 8 bits a pixel, was $bitsPerPixel" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `BmpEncodeOptions { bitsPerPixel = 8 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var bitsPerPixel` in front of the braces is set instead of the builder's: write `this.bitsPerPixel` there.
     *
     * @throws IllegalArgumentException if [bitsPerPixel] is not one of 1, 4, 8, 16, 24 and 32, or [rle]
     *   is asked for at a depth other than 4 or 8
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use BmpEncodeOptions { bitsPerPixel = 8 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        bitsPerPixel: Int? = null,
        rle: Boolean = false,
    ) : this(
        Builder().also {
            it.bitsPerPixel = bitsPerPixel
            it.rle = rle
        },
    )

    override fun toString(): String = "BmpEncodeOptions(bitsPerPixel=$bitsPerPixel, rle=$rle)"

    /**
     * The values for [BmpEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _bitsPerPixel: Int? = null
            private set
        public var bitsPerPixel: Int?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _bitsPerPixel
            set(value) { _bitsPerPixel = value }

        @get:JvmSynthetic internal var _rle: Boolean = false
            private set
        public var rle: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _rle
            set(value) { _rle = value }

        /**
         * The [BmpEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): BmpEncodeOptions = BmpEncodeOptions(this)
    }
}
