package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * The settings of a GIF encode (#235), for [ImageKodec.encodeGif].
 *
 * @property dither spreads the error of each pixel over its neighbours (Floyd-Steinberg) where the
 *   quantisation loses colours, which is what keeps a photograph from banding. It changes nothing
 *   when the palette holds every colour, since there is no error to spread.
 */
public class GifEncodeOptions private constructor(builder: Builder) {
    public val dither: Boolean = builder._dither

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `GifEncodeOptions { dither = false }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var dither` in front of the braces is set instead of the builder's: write `this.dither` there.
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    override fun toString(): String = "GifEncodeOptions(dither=$dither)"

    /**
     * The values for [GifEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _dither: Boolean = true
            private set
        public var dither: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _dither
            set(value) { _dither = value }

        /** The [GifEncodeOptions] with these values. */
        @Throws(IllegalArgumentException::class)
        public fun build(): GifEncodeOptions = GifEncodeOptions(this)
    }
}
