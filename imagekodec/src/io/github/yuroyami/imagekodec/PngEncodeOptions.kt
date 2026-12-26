package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * The colour type a PNG is written in (PNG, Third Edition, 6.1), for [PngEncodeOptions].
 */
public enum class PngColorType {
    /**
     * The smallest type that holds the image exactly: gray at 1, 2, 4, 8 or 16 bits, a palette
     * of up to 256 colours, RGB, or the same with alpha, and a `tRNS` colour key in place of an
     * alpha channel when every transparent pixel is one colour that no opaque pixel has.
     */
    Auto,

    /** Gray, with a `tRNS` colour key when the image is transparent in the way [Auto] describes. */
    Gray,

    /** Gray with an alpha channel. */
    GrayAlpha,

    /** RGB, with a `tRNS` colour key when the image is transparent in the way [Auto] describes. */
    Rgb,

    /** RGB with an alpha channel. */
    Rgba,

    /** Indices into a palette of up to 256 colours, their alpha in `tRNS` when any is not opaque. */
    Palette,
}

/**
 * How [ImageKodec.encodePng] writes a PNG (#182). Every choice is lossless: the file decodes to
 * exactly the pixels it was given, so a [colorType] or [bitDepth] that cannot hold the image
 * makes the encode throw rather than change a pixel.
 *
 * - [colorType]: [PngColorType.Auto] (the default) picks the smallest type that holds the image;
 *   another value fixes the type.
 * - [bitDepth]: bits a sample, or null for the fewest that hold the image. Gray takes 1, 2, 4, 8
 *   or 16; a palette 1, 2, 4 or 8; gray with alpha, RGB and RGBA 8 or 16. [PngColorType.Auto]
 *   takes null only.
 * - [interlace]: writes Adam7 interlace (PNG, Third Edition, 8.2), which a browser draws coarse
 *   first. The file is usually a little larger.
 * - [effort]: from 1 (fast) to 3 (thorough), default 2. At 1, [PngColorType.Auto] takes the
 *   type of fewest bytes before compression, and the rows are filtered by the rule of PNG, Third
 *   Edition, 12.8 (no filter for a palette or samples under 8 bits, one chosen a row otherwise)
 *   and compressed with a short match search: two to four times as fast as 2, and 5 to 10
 *   percent larger on photographs. At 2, Auto also tries the best type without a palette, and each type
 *   is compressed three ways, filtered a row at a time and unfiltered with the usual search, and
 *   filtered with Huffman coding alone, the smallest kept: never larger than the call without
 *   options. At 3, every type that holds the image, both palette orders (by frequency and by
 *   luminance), and six filter choices are tried with a short match search and with Huffman coding alone, and
 *   the best four are compressed again with a search for a near-optimal result: 8 to 10 times slower than 2
 *   and 7 to 16 percent smaller on photographs. The output is the same on every platform at every effort.
 */
public class PngEncodeOptions private constructor(builder: Builder) {
    public val colorType: PngColorType = builder._colorType
    public val bitDepth: Int? = builder._bitDepth
    public val interlace: Boolean = builder._interlace
    public val effort: Int = builder._effort

    init {
        require(effort in 1..3) { "effort must be 1 to 3, was $effort" }
        if (bitDepth != null) {
            val allowed = when (colorType) {
                PngColorType.Auto -> intArrayOf()
                PngColorType.Gray -> intArrayOf(1, 2, 4, 8, 16)
                PngColorType.Palette -> intArrayOf(1, 2, 4, 8)
                else -> intArrayOf(8, 16)
            }
            require(bitDepth in allowed) {
                if (colorType == PngColorType.Auto) "bitDepth must be null with PngColorType.Auto, was $bitDepth"
                else "bitDepth $bitDepth is not one $colorType takes (${allowed.joinToString()})"
            }
        }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `PngEncodeOptions { effort = 3 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var effort` in front of the braces is set instead of the builder's: write `this.effort` there.
     *
     * @throws IllegalArgumentException if [bitDepth] is not one [colorType] takes, or [effort] is
     *   outside 1..3
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use PngEncodeOptions { effort = 3 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        colorType: PngColorType = PngColorType.Auto,
        bitDepth: Int? = null,
        interlace: Boolean = false,
        effort: Int = 2,
    ) : this(
        Builder().also {
            it.colorType = colorType
            it.bitDepth = bitDepth
            it.interlace = interlace
            it.effort = effort
        },
    )

    override fun toString(): String =
        "PngEncodeOptions(colorType=$colorType, bitDepth=$bitDepth, interlace=$interlace, effort=$effort)"

    /**
     * The values for [PngEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _colorType: PngColorType = PngColorType.Auto
            private set
        public var colorType: PngColorType
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _colorType
            set(value) { _colorType = value }

        @get:JvmSynthetic internal var _bitDepth: Int? = null
            private set
        public var bitDepth: Int?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _bitDepth
            set(value) { _bitDepth = value }

        @get:JvmSynthetic internal var _interlace: Boolean = false
            private set
        public var interlace: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _interlace
            set(value) { _interlace = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        /**
         * The [PngEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): PngEncodeOptions = PngEncodeOptions(this)
    }
}
