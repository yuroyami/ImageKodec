package io.github.yuroyami.imagekodec

/** How a JPEG XR encode stores the colour of each macroblock (T.832 INTERNAL_CLR_FMT). */
public enum class JxrChroma {
    /** 4:4:4 from quality 50 up and for 16-bit samples, 4:2:0 below, as `JxrEncApp` chooses. */
    Auto,

    /** Every chroma sample kept (YUV 4:4:4). */
    Full,

    /** Chroma halved across and down (YUV 4:2:0), for 8-bit colour. */
    Half,
}

/**
 * The settings of a JPEG XR encode (#181), for [ImageKodec.encodeJxr], [ImageKodec.encodeJxr16] and
 * [ImageKodec.encodeJxrCmyk].
 *
 * @property quality 0 to 100, higher is better, as `JxrEncApp -q` reads a value of [quality]
 *   divided by 100: it picks the quantizer of each band and channel. Ignored when [lossless].
 * @property lossless code with a quantizer of 1, without overlap filtering: the file decodes to
 *   the input exactly, at every depth and channel count.
 * @property chroma 4:4:4 or 4:2:0 colour; lossless and 16-bit encodes always keep it full.
 * @property overlap the overlap filtering of T.832 (OVERLAP_MODE): 0 for none, 1 for the first
 *   level, 2 for both levels; null picks 1 from quality 50 up and 2 below, as `JxrEncApp` does,
 *   and 0 when [lossless].
 * @property chromaQuality the quality of the two chroma channels on their own, or null for the
 *   offset from [quality] that the encoder picks: a quantizer per channel.
 * @property planarAlpha store alpha as a codestream of its own after the image (T.832 A.7.17),
 *   as `JxrEncApp` does by default, or with false, as a plane interleaved with the colour,
 *   macroblock by macroblock.
 * @property alphaLossless code alpha exactly, as `JxrEncApp` does by default; otherwise at
 *   [alphaQuality].
 * @property alphaQuality 0 to 100, the quality of a lossy alpha plane.
 * @property tileSize the side of a tile in pixels, a multiple of 16, or 0 for one tile. Each tile
 *   is a packet of its own that the index table points to; the overlap filter runs across tile
 *   edges (soft tiles).
 * @property tileQualities a quality for each tile in raster order, overriding [quality] there:
 *   quantizers per tile. Null keeps one quantizer for the whole image.
 * @property frequencyOrder write each tile as four packets, DC, lowpass, highpass and flexbits
 *   (T.832 FREQUENCY_MODE_CODESTREAM_FLAG), which a decoder can stop reading early, in place of
 *   one packet in spatial order.
 */
public class JxrEncodeOptions private constructor(builder: Builder) {
    public val quality: Int = builder.quality
    public val lossless: Boolean = builder.lossless
    public val chroma: JxrChroma = builder.chroma
    public val overlap: Int? = builder.overlap
    public val chromaQuality: Int? = builder.chromaQuality
    public val planarAlpha: Boolean = builder.planarAlpha
    public val alphaLossless: Boolean = builder.alphaLossless
    public val alphaQuality: Int = builder.alphaQuality
    public val tileSize: Int = builder.tileSize
    // A copy of the list given, so the options stay as they were checked.
    public val tileQualities: List<Int>? = builder.tileQualities?.toList()
    public val frequencyOrder: Boolean = builder.frequencyOrder

    init {
        require(quality in 0..100) { "quality must be 0 to 100, was $quality" }
        require(overlap == null || overlap in 0..2) { "overlap must be 0, 1 or 2, was $overlap" }
        require(chromaQuality == null || chromaQuality in 0..100) { "chromaQuality must be 0 to 100, was $chromaQuality" }
        require(alphaQuality in 0..100) { "alphaQuality must be 0 to 100, was $alphaQuality" }
        require(tileSize >= 0 && tileSize % 16 == 0) { "tileSize must be a multiple of 16, was $tileSize" }
        tileQualities?.forEach { require(it in 0..100) { "tile qualities must be 0 to 100, one was $it" } }
        require(tileQualities == null || !lossless) { "tileQualities needs a lossy encode" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `JxrEncodeOptions { quality = 80 }`.
     *
     * Inside the braces a name means the [Builder]'s property before any of the class around them, so
     * `quality = quality` sets nothing there: write `this@Page.quality` for the property of a class `Page`.
     *
     * @throws IllegalArgumentException if a value is out of its range
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use JxrEncodeOptions { quality = 80 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        quality: Int = 90,
        lossless: Boolean = false,
        chroma: JxrChroma = JxrChroma.Auto,
        overlap: Int? = null,
        chromaQuality: Int? = null,
        planarAlpha: Boolean = true,
        alphaLossless: Boolean = true,
        alphaQuality: Int = 90,
        tileSize: Int = 0,
        tileQualities: List<Int>? = null,
        frequencyOrder: Boolean = false,
    ) : this(
        Builder().also {
            it.quality = quality
            it.lossless = lossless
            it.chroma = chroma
            it.overlap = overlap
            it.chromaQuality = chromaQuality
            it.planarAlpha = planarAlpha
            it.alphaLossless = alphaLossless
            it.alphaQuality = alphaQuality
            it.tileSize = tileSize
            it.tileQualities = tileQualities
            it.frequencyOrder = frequencyOrder
        },
    )

    /** The values for [JxrEncodeOptions], which says what they mean. Each is at its default until it is set. */
    public class Builder {
        public var quality: Int = 90
        public var lossless: Boolean = false
        public var chroma: JxrChroma = JxrChroma.Auto
        public var overlap: Int? = null
        public var chromaQuality: Int? = null
        public var planarAlpha: Boolean = true
        public var alphaLossless: Boolean = true
        public var alphaQuality: Int = 90
        public var tileSize: Int = 0
        public var tileQualities: List<Int>? = null
        public var frequencyOrder: Boolean = false

        /**
         * The [JxrEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): JxrEncodeOptions = JxrEncodeOptions(this)
    }
}
