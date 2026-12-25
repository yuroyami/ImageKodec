package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * How [ImageKodec.encodeCcitt] writes fax data. The parameters are the ones PDF's `CCITTFaxDecode`
 * filter and [io.github.yuroyami.imagekodec.codec.CcittFax.decode] take, with PDF's defaults except
 * for [k], so a reader given the same values reads the data back.
 *
 * - [k] selects the coding: negative is Group 4 (ITU-T T.6), the default and the smallest; 0 is
 *   Group 3 one-dimensional (T.4 Modified Huffman); a positive value is Group 3 two-dimensional,
 *   each row coded alone followed by up to `k - 1` rows coded against the row above. T.4 uses 2 at
 *   standard resolution and 4 at fine.
 * - [encodedByteAlign] starts each row on a byte, its EOL included. TIFF compression 2 is Group 3
 *   one-dimensional with this set and no EOL.
 * - [blackIs1] is the polarity the reader is told: it does not change the coded data.
 * - [endOfLine] writes an EOL before each Group 3 row, as TIFF compression 3 and fax machines expect.
 *   T.6 has no EOL, so Group 4 refuses it.
 * - [endOfBlock] ends the data with EOFB in Group 4 and RTC in Group 3, so a reader given no row
 *   count knows where the page ends.
 */
public class CcittEncodeOptions private constructor(builder: Builder) {
    public val k: Int = builder._k
    public val encodedByteAlign: Boolean = builder._encodedByteAlign
    public val blackIs1: Boolean = builder._blackIs1
    public val endOfLine: Boolean = builder._endOfLine
    public val endOfBlock: Boolean = builder._endOfBlock

    init {
        require(k >= 0 || !endOfLine) { "CCITT: Group 4 (k < 0) has no EOL, so endOfLine must be false" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `CcittEncodeOptions { k = 4 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var k` in front of the braces is set instead of the builder's: write `this.k` there.
     *
     * @throws IllegalArgumentException if [k] is negative and [endOfLine] is set
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use CcittEncodeOptions { k = 4 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        k: Int = -1,
        encodedByteAlign: Boolean = false,
        blackIs1: Boolean = false,
        endOfLine: Boolean = false,
        endOfBlock: Boolean = true,
    ) : this(
        Builder().also {
            it.k = k
            it.encodedByteAlign = encodedByteAlign
            it.blackIs1 = blackIs1
            it.endOfLine = endOfLine
            it.endOfBlock = endOfBlock
        },
    )

    override fun toString(): String =
        "CcittEncodeOptions(k=$k, encodedByteAlign=$encodedByteAlign, blackIs1=$blackIs1, " +
            "endOfLine=$endOfLine, endOfBlock=$endOfBlock)"

    /**
     * The values for [CcittEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _k: Int = -1
            private set
        public var k: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _k
            set(value) { _k = value }

        @get:JvmSynthetic internal var _encodedByteAlign: Boolean = false
            private set
        public var encodedByteAlign: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _encodedByteAlign
            set(value) { _encodedByteAlign = value }

        @get:JvmSynthetic internal var _blackIs1: Boolean = false
            private set
        public var blackIs1: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _blackIs1
            set(value) { _blackIs1 = value }

        @get:JvmSynthetic internal var _endOfLine: Boolean = false
            private set
        public var endOfLine: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _endOfLine
            set(value) { _endOfLine = value }

        @get:JvmSynthetic internal var _endOfBlock: Boolean = true
            private set
        public var endOfBlock: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _endOfBlock
            set(value) { _endOfBlock = value }

        /**
         * The [CcittEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): CcittEncodeOptions = CcittEncodeOptions(this)
    }
}

/**
 * How [ImageKodec.encodeJbig2] writes a page. Every choice is lossless: it changes the size and the
 * time, never the pixels.
 *
 * - [template] is the generic region template of ITU-T T.88 6.2.5.3, from 0 to 3, with its nominal
 *   adaptive pixels. Template 0 looks at 16 pixels around each one and codes text smallest; 1, 2 and
 *   3 look at 13, 10 and 10 and code faster with fewer contexts to learn.
 * - [typicalPrediction] (TPGDON, T.88 6.2.5.7) codes a row equal to the row above in one bit. It
 *   makes the blank rows of a page nearly free and costs one bit a row elsewhere.
 * - [mmr] codes the region with T.6 (Group 4) instead of the arithmetic coder. It is faster to read
 *   and larger, and it leaves [template] and [typicalPrediction] unused.
 * - [standalone] writes a JBIG2 file (T.88 Annex D, sequential organisation), with its file header
 *   and its end-of-page and end-of-file segments. The default is the embedded stream that PDF's
 *   `JBIG2Decode` filter takes, which has none of them and needs no global stream.
 */
public class Jbig2EncodeOptions private constructor(builder: Builder) {
    public val template: Int = builder._template
    public val typicalPrediction: Boolean = builder._typicalPrediction
    public val mmr: Boolean = builder._mmr
    public val standalone: Boolean = builder._standalone

    init {
        require(template in 0..3) { "JBIG2: template $template is outside 0 to 3" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `Jbig2EncodeOptions { mmr = true }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var mmr` in front of the braces is set instead of the builder's: write `this.mmr` there.
     *
     * @throws IllegalArgumentException if [template] is outside 0 to 3
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use Jbig2EncodeOptions { mmr = true }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        template: Int = 0,
        typicalPrediction: Boolean = true,
        mmr: Boolean = false,
        standalone: Boolean = false,
    ) : this(
        Builder().also {
            it.template = template
            it.typicalPrediction = typicalPrediction
            it.mmr = mmr
            it.standalone = standalone
        },
    )

    override fun toString(): String =
        "Jbig2EncodeOptions(template=$template, typicalPrediction=$typicalPrediction, mmr=$mmr, standalone=$standalone)"

    /**
     * The values for [Jbig2EncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _template: Int = 0
            private set
        public var template: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _template
            set(value) { _template = value }

        @get:JvmSynthetic internal var _typicalPrediction: Boolean = true
            private set
        public var typicalPrediction: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _typicalPrediction
            set(value) { _typicalPrediction = value }

        @get:JvmSynthetic internal var _mmr: Boolean = false
            private set
        public var mmr: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _mmr
            set(value) { _mmr = value }

        @get:JvmSynthetic internal var _standalone: Boolean = false
            private set
        public var standalone: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _standalone
            set(value) { _standalone = value }

        /**
         * The [Jbig2EncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): Jbig2EncodeOptions = Jbig2EncodeOptions(this)
    }
}
