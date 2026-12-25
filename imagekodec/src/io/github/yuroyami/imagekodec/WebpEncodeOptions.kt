package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * How [ImageKodec.encodeWebp] writes a WebP (#178): lossy at quality 75, unless [lossless] is set.
 * [ImageKodec.encodeWebpLossless] is the short form for a lossless one.
 *
 * With [lossless] the image goes into a `VP8L` chunk and decodes to the exact pixels it came from;
 * [quality], [sharpYuv], [alphaQuality] and [alphaFilter] then do nothing. Otherwise the colour goes
 * into a lossy `VP8 ` chunk, in YUV 4:2:0, and any alpha into an `ALPH` chunk beside it.
 *
 * @property lossless write the lossless format instead of the lossy one.
 * @property quality 0 to 100, higher is better and larger, with the meaning of `cwebp -q`: the same
 *   number gives about the same quantizer as libwebp chooses.
 *   The numbers of the formats mean different things: on photos, 50, 75 and 90 look about as good as
 *   [ImageKodec.encodeJpeg] at 45, 60 and 80.
 * @property effort 1 (fast) to 3 (thorough). For a lossy file it stands for `cwebp -m 2`, `-m 4` and
 *   `-m 6`. Every effort chooses each macroblock's modes by distortion plus the bits they cost. 1 codes in full
 *   only the three 4x4 modes whose prediction alone looks best, in one pass. 2 codes every mode, and
 *   adds a first pass that measures the token statistics, so the decisions of the second pass
 *   weigh the costs the frame will have. 3 also chooses each coefficient's level, among the
 *   nearest, the one below and zero, by distortion plus bits, about three times as slow as 2.
 *   A lossless image and the alpha of a lossy one are coded through the transforms that an estimate
 *   finds best. 1 looks at fewer pixels and fewer earlier runs to copy. 2 codes a small picture, a
 *   drawing or a screenshot in every way it knows and keeps the smallest. 3 does that for every
 *   picture and takes about three times as long as 2 (#294).
 * @property sharpYuv convert to YUV 4:2:0 by an iterative search that keeps colour edges sharper
 *   after the decoder's upsampling, as `cwebp -sharp_yuv` does. Slower to encode.
 * @property alphaQuality 0 to 100: 100 keeps the alpha exact, and a lower value reduces the alpha to
 *   fewer levels, down to 2 at 0, as `cwebp -alpha_q` does. Fully opaque and fully transparent
 *   pixels stay exact at every value.
 * @property alphaFilter how the alpha plane is predicted before its lossless coding.
 * @property background the background colour, as ARGB, that an animation's `ANIM` chunk carries. A
 *   player may show it outside the frames; ImageKodec and libwebp start from a transparent canvas.
 */
public class WebpEncodeOptions private constructor(builder: Builder) {
    public val lossless: Boolean = builder._lossless
    public val quality: Int = builder._quality
    public val effort: Int = builder._effort
    public val sharpYuv: Boolean = builder._sharpYuv
    public val alphaQuality: Int = builder._alphaQuality
    public val alphaFilter: WebpAlphaFilter = builder._alphaFilter
    public val background: Int = builder._background

    init {
        require(quality in 0..100) { "a WebP quality is 0 to 100, not $quality" }
        require(effort in 1..3) { "a WebP effort is 1 to 3, not $effort" }
        require(alphaQuality in 0..100) { "a WebP alpha quality is 0 to 100, not $alphaQuality" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `WebpEncodeOptions { quality = 80 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var quality` in front of the braces is set instead of the builder's: write `this.quality` there.
     *
     * @throws IllegalArgumentException if [quality], [effort] or [alphaQuality] is out of range
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use WebpEncodeOptions { quality = 80 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        lossless: Boolean = false,
        quality: Int = 75,
        effort: Int = 2,
        sharpYuv: Boolean = false,
        alphaQuality: Int = 100,
        alphaFilter: WebpAlphaFilter = WebpAlphaFilter.Fast,
        background: Int = 0,
    ) : this(
        Builder().also {
            it.lossless = lossless
            it.quality = quality
            it.effort = effort
            it.sharpYuv = sharpYuv
            it.alphaQuality = alphaQuality
            it.alphaFilter = alphaFilter
            it.background = background
        },
    )

    override fun toString(): String =
        "WebpEncodeOptions(lossless=$lossless, quality=$quality, effort=$effort, sharpYuv=$sharpYuv, " +
            "alphaQuality=$alphaQuality, alphaFilter=$alphaFilter, background=${background.toUInt().toString(16)})"

    /**
     * The values for [WebpEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _lossless: Boolean = false
            private set
        public var lossless: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _lossless
            set(value) { _lossless = value }

        @get:JvmSynthetic internal var _quality: Int = 75
            private set
        public var quality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _quality
            set(value) { _quality = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        @get:JvmSynthetic internal var _sharpYuv: Boolean = false
            private set
        public var sharpYuv: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _sharpYuv
            set(value) { _sharpYuv = value }

        @get:JvmSynthetic internal var _alphaQuality: Int = 100
            private set
        public var alphaQuality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _alphaQuality
            set(value) { _alphaQuality = value }

        @get:JvmSynthetic internal var _alphaFilter: WebpAlphaFilter = WebpAlphaFilter.Fast
            private set
        public var alphaFilter: WebpAlphaFilter
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _alphaFilter
            set(value) { _alphaFilter = value }

        @get:JvmSynthetic internal var _background: Int = 0
            private set
        public var background: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _background
            set(value) { _background = value }

        /**
         * The [WebpEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): WebpEncodeOptions = WebpEncodeOptions(this)
    }
}

/** The prediction filter of a lossy WebP's alpha plane (the `ALPH` chunk's filtering method). */
public enum class WebpAlphaFilter {
    /** No prediction: the levels are coded as they are. */
    None,

    /** One of the horizontal, vertical and gradient filters, picked by a quick estimate of its cost. */
    Fast,

    /** Every filter, and no filter, each coded in full, and the smallest kept. Slower. */
    Best,
}
