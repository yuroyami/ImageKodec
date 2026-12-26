package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * How [ImageKodec.encodeJxl] writes a JPEG XL file (#179).
 *
 * A lossy file is coded with VarDCT in the XYB colour space. Its loss is set by [distance], in
 * the units of `cjxl -d`: 1.0 is about visually lossless, larger is smaller and worse. When
 * [distance] is null it comes from [quality] as `cjxl -q` maps it: `0.1 + (100 - quality) * 0.09`
 * from 30 up, so 90 gives 1.0 and 100 gives 0.1, and
 * `53 / 3000 * quality^2 - 23 / 20 * quality + 25` below 30, so 0 gives 25.
 *
 * A [lossless] file is coded with Modular and decodes to exactly the input, at every depth and
 * channel count; [quality] and [distance] are then ignored.
 *
 * @property quality 0 to 100, higher is better; used when [distance] is null.
 *   The numbers of the formats mean different things: on photos, 50, 75 and 90 look about as good as
 *   [ImageKodec.encodeJpeg] at 70, 80 and 90.
 * @property distance the loss, 0.1 to 25, or null to take it from [quality].
 * @property lossless code the image so that it decodes to exactly the input.
 * @property effort 1 (fast) to 3 (thorough). Lossless: 1 tries one predictor and a small tree,
 *   2 tries six predictors, both palette and colour transform for images of few colours, and a
 *   tree of up to 256 leaves, 3 tries every predictor and colour transform and a tree of up to
 *   1024 leaves that may test the channels before. Lossy: 1 uses 8 by 8 transforms only, 2 also
 *   16 by 16, 16 by 8 and 8 by 16, and 3 also the 32 by 32 transforms.
 * @property container wrap the codestream in the ISO BMFF container of ISO/IEC 18181-2 even when
 *   there is no metadata to carry; with metadata the container is always written.
 * @property orientation how to show the stored pixels, in the image header (#214), or null to take
 *   it from the EXIF block of the metadata. A JPEG XL reader goes by the header and not by the EXIF
 *   tag, so an EXIF block written with an orientation given here takes the same one.
 * @property compressMetadata write EXIF and XMP compressed with Brotli (#342), each where that makes it
 *   smaller, in `brob` boxes as `cjxl` does. Set it to false for a reader that knows only the plain `Exif`
 *   and `xml ` boxes.
 */
public class JxlEncodeOptions private constructor(builder: Builder) {
    public val quality: Int = builder._quality
    public val distance: Double? = builder._distance
    public val lossless: Boolean = builder._lossless
    public val effort: Int = builder._effort
    public val container: Boolean = builder._container
    public val orientation: Orientation? = builder._orientation
    public val compressMetadata: Boolean = builder._compressMetadata

    init {
        require(quality in 0..100) { "JPEG XL quality must be 0 to 100, was $quality" }
        require(distance == null || (distance >= 0.1 && distance <= 25.0)) { "JPEG XL distance must be 0.1 to 25, was $distance" }
        require(effort in 1..3) { "JPEG XL effort must be 1 to 3, was $effort" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `JxlEncodeOptions { quality = 80 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var quality` in front of the braces is set instead of the builder's: write `this.quality` there.
     *
     * @throws IllegalArgumentException if a value is out of its range, or two do not go together
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use JxlEncodeOptions { quality = 80 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        quality: Int = 90,
        distance: Double? = null,
        lossless: Boolean = false,
        effort: Int = 2,
        container: Boolean = false,
    ) : this(
        Builder().also {
            it.quality = quality
            it.distance = distance
            it.lossless = lossless
            it.effort = effort
            it.container = container
        },
    )

    /** The distance a lossy encode uses: [distance], or the one [quality] maps to. */
    public val effectiveDistance: Double
        get() = distance ?: if (quality >= 30) 0.1 + (100 - quality) * 0.09 else 53.0 / 3000.0 * quality * quality - 23.0 / 20.0 * quality + 25.0

    override fun toString(): String =
        "JxlEncodeOptions(quality=$quality, distance=$distance, lossless=$lossless, effort=$effort, container=$container, orientation=$orientation, " +
            "compressMetadata=$compressMetadata)"

    /**
     * The values for [JxlEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _quality: Int = 90
            private set
        public var quality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _quality
            set(value) { _quality = value }

        @get:JvmSynthetic internal var _distance: Double? = null
            private set
        public var distance: Double?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _distance
            set(value) { _distance = value }

        @get:JvmSynthetic internal var _lossless: Boolean = false
            private set
        public var lossless: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _lossless
            set(value) { _lossless = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        @get:JvmSynthetic internal var _container: Boolean = false
            private set
        public var container: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _container
            set(value) { _container = value }

        @get:JvmSynthetic internal var _orientation: Orientation? = null
            private set
        public var orientation: Orientation?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _orientation
            set(value) { _orientation = value }

        @get:JvmSynthetic internal var _compressMetadata: Boolean = true
            private set
        public var compressMetadata: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _compressMetadata
            set(value) { _compressMetadata = value }

        /**
         * The [JxlEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): JxlEncodeOptions = JxlEncodeOptions(this)
    }
}
