package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * The order in which a JPEG 2000 codestream lays out its packets (T.800 B.12.1): by quality
 * layer, resolution, component and precinct, in the order of the letters. [LRCP] gives a file
 * that sharpens as it loads, [RLCP] and [RPCL] one that grows in size, [PCRL] one that fills in
 * by area, and [CPRL] one component after another.
 */
public enum class Jp2Progression {
    /** Layer, resolution, component, precinct: the default, quality first. */
    LRCP,

    /** Resolution, layer, component, precinct. */
    RLCP,

    /** Resolution, precinct, component, layer. */
    RPCL,

    /** Precinct, component, resolution, layer. */
    PCRL,

    /** Component, precinct, resolution, layer. */
    CPRL,
}

/**
 * How [ImageKodec.encodeJp2] writes a JPEG 2000 file (#180). Every parameter has a default, so name
 * only those to change. The defaults write a lossy JP2 file at [quality] 75: the 9/7 wavelet over
 * five resolution levels, one tile, code-blocks of 64 by 64, one quality layer in [Jp2Progression.LRCP]
 * order.
 *
 * @property quality 0 to 100, higher is better: the lossy target when [ratios] is empty. The encoder
 *   aims at a peak signal-to-noise ratio of `20 + 0.28 * quality` dB over all components, as
 *   `opj_compress -q` aims at the ratio it is given: 34 dB at 50, 41 dB at 75, 48 dB at 100. It
 *   truncates code-block passes after a rate and distortion sort (T.800 Annex J) until the
 *   estimated error reaches the target.
 *   The numbers of the formats mean different things: on photos, 50, 75 and 90 look about as good as
 *   [ImageKodec.encodeJpeg] at 20, 80 and 95. It depends much on the picture at 50 and 75.
 * @property lossless true for the reversible 5/3 wavelet and colour transform with nothing
 *   truncated: the decode returns every sample exactly. [quality] is then not used.
 * @property ratios the compression ratio of each quality layer, raw size over coded size, the first
 *   layer the most compressed, as `opj_compress -r 40,20,10` takes them; each at least 1 and none
 *   larger than the one before. The raw size is width times height times components times bits a
 *   sample over 8. Empty for the [quality] target. With [lossless], they give the layers before a
 *   last one that holds everything.
 * @property layers the quality layers when [ratios] is empty, 1 to 100: the last meets [quality] or
 *   holds the lossless image, and each one before it is about half the size of the next.
 * @property codestreamOnly true for a bare codestream (J2K), as a PDF embeds one, without the JP2
 *   boxes; the metadata, the colour space and the channel definitions are then not written.
 * @property tileWidth the width of a tile, or 0 for one tile as wide as the image
 * @property tileHeight the height of a tile, or 0 for one tile as tall as the image
 * @property levels the wavelet decomposition levels, 0 to 32. A tile too small for them gets as many
 *   as its shorter side allows, so `ImageKodec.decodeReduced` can drop each one.
 * @property codeBlockWidth the width of a code-block, a power of two from 4 to 1024
 * @property codeBlockHeight the height of a code-block, a power of two from 4 to 1024; the two
 *   together at most 4096 samples
 * @property precinctSize the side of a precinct on each resolution, a power of two from 2 to 32768,
 *   or 0 for one precinct a resolution
 * @property progression the packet order
 * @property effort 1 to 3, higher is slower. 1 sizes the layers from the code-block bytes alone and
 *   quantizes more coarsely. 2 sizes each layer exactly, packet headers included. 3 does what 2
 *   does and, for a lossless tile of three or more components, also codes the tile without the
 *   colour transform and keeps the smaller.
 * @property bypass the selective arithmetic coding bypass (code-block style 0x01): the significance
 *   and refinement passes below the fourth bit plane are written raw, which is faster to decode
 * @property resetContexts reset the coding contexts after each pass (code-block style 0x02)
 * @property terminateEachPass end the arithmetic coder after each pass (code-block style 0x04)
 * @property verticalCausal vertically causal contexts (code-block style 0x08)
 * @property segmentationSymbols a segmentation symbol after each cleanup pass (code-block style 0x20)
 * @property sopMarkers an SOP marker before each packet, for resynchronisation
 * @property ephMarkers an EPH marker after each packet header
 * @property bitsPerSample the bit depth of each component, 1 to 16, or 0 for the bitmap's own: 8 for
 *   a [KiteBitmap], 16 for a [KiteBitmap16]. A sample is scaled to it and rounded, so a
 *   [KiteBitmap16] that [ImageKodec.decode16] read from a 12-bit file encodes losslessly at 12 bits.
 *   At most 8 for a [KiteBitmap].
 * @property highThroughput the high-throughput block coder of HTJ2K (ITU-T T.814, code-block style
 *   0x40) in place of Part 1's arithmetic coder. On photo-like pictures ImageKodec decodes such a file
 *   1.3 to 4 times as fast, and it is 4 to 35 percent larger at the same PSNR. A lossless one encodes
 *   about three times as fast; a lossy one takes up to twice as long, since the encoder codes every
 *   HT set a block could take before it picks one. The codestream gets a `CAP` segment, and a JP2
 *   file the `jph ` brand, so a reader of Part 1 alone refuses it. Each code-block is one HT set: a
 *   cleanup pass and, lossy, the SigProp and MagRef passes below it. The file has one quality layer, and [bypass],
 *   [resetContexts], [terminateEachPass] and [segmentationSymbols], which only the arithmetic coder
 *   has, stay off; [verticalCausal] still applies.
 */
public class Jp2EncodeOptions private constructor(builder: Builder) {
    public val quality: Int = builder._quality
    public val lossless: Boolean = builder._lossless
    // A copy of the list given, so the options stay as they were checked.
    public val ratios: List<Double> = builder._ratios.toList()
    public val layers: Int = builder._layers
    public val codestreamOnly: Boolean = builder._codestreamOnly
    public val tileWidth: Int = builder._tileWidth
    public val tileHeight: Int = builder._tileHeight
    public val levels: Int = builder._levels
    public val codeBlockWidth: Int = builder._codeBlockWidth
    public val codeBlockHeight: Int = builder._codeBlockHeight
    public val precinctSize: Int = builder._precinctSize
    public val progression: Jp2Progression = builder._progression
    public val effort: Int = builder._effort
    public val bypass: Boolean = builder._bypass
    public val resetContexts: Boolean = builder._resetContexts
    public val terminateEachPass: Boolean = builder._terminateEachPass
    public val verticalCausal: Boolean = builder._verticalCausal
    public val segmentationSymbols: Boolean = builder._segmentationSymbols
    public val sopMarkers: Boolean = builder._sopMarkers
    public val ephMarkers: Boolean = builder._ephMarkers
    public val bitsPerSample: Int = builder._bitsPerSample
    public val highThroughput: Boolean = builder._highThroughput

    init {
        require(quality in 0..100) { "quality must be 0 to 100, was $quality" }
        require(layers in 1..MAX_LAYERS) { "layers must be 1 to $MAX_LAYERS, was $layers" }
        require(ratios.size <= MAX_LAYERS) { "ratios must give at most $MAX_LAYERS layers, gave ${ratios.size}" }
        for ((i, r) in ratios.withIndex()) {
            require(r.isFinite() && r >= 1.0) { "ratios[$i] must be at least 1, was $r" }
            require(i == 0 || r <= ratios[i - 1]) { "ratios must not grow from one layer to the next: ${ratios[i - 1]} then $r" }
        }
        require(ratios.isEmpty() || layers == 1 || layers == ratios.size) {
            "layers ($layers) and ratios (${ratios.size} layers) disagree"
        }
        require(!lossless || ratios.size < MAX_LAYERS) { "lossless adds a layer to ratios, which leaves more than $MAX_LAYERS" }
        require(tileWidth >= 0 && tileHeight >= 0) { "tile sides must not be negative: ${tileWidth}x$tileHeight" }
        require(levels in 0..32) { "levels must be 0 to 32, was $levels" }
        require(codeBlockWidth in 4..1024 && codeBlockWidth and (codeBlockWidth - 1) == 0) {
            "codeBlockWidth must be a power of two from 4 to 1024, was $codeBlockWidth"
        }
        require(codeBlockHeight in 4..1024 && codeBlockHeight and (codeBlockHeight - 1) == 0) {
            "codeBlockHeight must be a power of two from 4 to 1024, was $codeBlockHeight"
        }
        require(codeBlockWidth * codeBlockHeight <= 4096) {
            "a code-block holds at most 4096 samples, ${codeBlockWidth}x$codeBlockHeight holds ${codeBlockWidth * codeBlockHeight}"
        }
        require(precinctSize == 0 || (precinctSize in 2..32768 && precinctSize and (precinctSize - 1) == 0)) {
            "precinctSize must be 0 or a power of two from 2 to 32768, was $precinctSize"
        }
        require(effort in 1..3) { "effort must be 1 to 3, was $effort" }
        require(bitsPerSample in 0..16) { "bitsPerSample must be 0 to 16, was $bitsPerSample" }
        if (highThroughput) {
            // An HT set does not nest inside a larger one, so a block cannot grow from layer to layer.
            require(layerCount == 1) { "highThroughput writes one quality layer, not $layerCount" }
            require(!bypass && !resetContexts && !terminateEachPass && !segmentationSymbols) {
                "highThroughput has no arithmetic coder for bypass, resetContexts, terminateEachPass or segmentationSymbols"
            }
        }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `Jp2EncodeOptions { quality = 80 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var quality` in front of the braces is set instead of the builder's: write `this.quality` there.
     *
     * @throws IllegalArgumentException if a parameter is out of the range given here, [ratios] and a
     *   [layers] other than 1 disagree on the number of layers, or [highThroughput] meets more than one
     *   layer or an arithmetic coder style
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use Jp2EncodeOptions { quality = 80 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        quality: Int = 75,
        lossless: Boolean = false,
        ratios: List<Double> = emptyList(),
        layers: Int = 1,
        codestreamOnly: Boolean = false,
        tileWidth: Int = 0,
        tileHeight: Int = 0,
        levels: Int = 5,
        codeBlockWidth: Int = 64,
        codeBlockHeight: Int = 64,
        precinctSize: Int = 0,
        progression: Jp2Progression = Jp2Progression.LRCP,
        effort: Int = 2,
        bypass: Boolean = false,
        resetContexts: Boolean = false,
        terminateEachPass: Boolean = false,
        verticalCausal: Boolean = false,
        segmentationSymbols: Boolean = false,
        sopMarkers: Boolean = false,
        ephMarkers: Boolean = false,
        bitsPerSample: Int = 0,
        highThroughput: Boolean = false,
    ) : this(
        Builder().also {
            it.quality = quality
            it.lossless = lossless
            it.ratios = ratios
            it.layers = layers
            it.codestreamOnly = codestreamOnly
            it.tileWidth = tileWidth
            it.tileHeight = tileHeight
            it.levels = levels
            it.codeBlockWidth = codeBlockWidth
            it.codeBlockHeight = codeBlockHeight
            it.precinctSize = precinctSize
            it.progression = progression
            it.effort = effort
            it.bypass = bypass
            it.resetContexts = resetContexts
            it.terminateEachPass = terminateEachPass
            it.verticalCausal = verticalCausal
            it.segmentationSymbols = segmentationSymbols
            it.sopMarkers = sopMarkers
            it.ephMarkers = ephMarkers
            it.bitsPerSample = bitsPerSample
            it.highThroughput = highThroughput
        },
    )

    /** The quality layers the file holds. */
    internal val layerCount: Int
        get() = when {
            ratios.isEmpty() -> layers
            lossless -> ratios.size + 1
            else -> ratios.size
        }

    override fun toString(): String =
        "Jp2EncodeOptions(quality=$quality, lossless=$lossless, ratios=$ratios, layers=$layers, codestreamOnly=$codestreamOnly, " +
            "tile=${tileWidth}x$tileHeight, levels=$levels, codeBlock=${codeBlockWidth}x$codeBlockHeight, precinctSize=$precinctSize, " +
            "progression=$progression, effort=$effort, bypass=$bypass, resetContexts=$resetContexts, terminateEachPass=$terminateEachPass, " +
            "verticalCausal=$verticalCausal, segmentationSymbols=$segmentationSymbols, sopMarkers=$sopMarkers, ephMarkers=$ephMarkers, " +
            "bitsPerSample=$bitsPerSample, highThroughput=$highThroughput)"

    /**
     * The values for [Jp2EncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _quality: Int = 75
            private set
        public var quality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _quality
            set(value) { _quality = value }

        @get:JvmSynthetic internal var _lossless: Boolean = false
            private set
        public var lossless: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _lossless
            set(value) { _lossless = value }

        @get:JvmSynthetic internal var _ratios: List<Double> = emptyList()
            private set
        public var ratios: List<Double>
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _ratios
            set(value) { _ratios = value }

        @get:JvmSynthetic internal var _layers: Int = 1
            private set
        public var layers: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _layers
            set(value) { _layers = value }

        @get:JvmSynthetic internal var _codestreamOnly: Boolean = false
            private set
        public var codestreamOnly: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _codestreamOnly
            set(value) { _codestreamOnly = value }

        @get:JvmSynthetic internal var _tileWidth: Int = 0
            private set
        public var tileWidth: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _tileWidth
            set(value) { _tileWidth = value }

        @get:JvmSynthetic internal var _tileHeight: Int = 0
            private set
        public var tileHeight: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _tileHeight
            set(value) { _tileHeight = value }

        @get:JvmSynthetic internal var _levels: Int = 5
            private set
        public var levels: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _levels
            set(value) { _levels = value }

        @get:JvmSynthetic internal var _codeBlockWidth: Int = 64
            private set
        public var codeBlockWidth: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _codeBlockWidth
            set(value) { _codeBlockWidth = value }

        @get:JvmSynthetic internal var _codeBlockHeight: Int = 64
            private set
        public var codeBlockHeight: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _codeBlockHeight
            set(value) { _codeBlockHeight = value }

        @get:JvmSynthetic internal var _precinctSize: Int = 0
            private set
        public var precinctSize: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _precinctSize
            set(value) { _precinctSize = value }

        @get:JvmSynthetic internal var _progression: Jp2Progression = Jp2Progression.LRCP
            private set
        public var progression: Jp2Progression
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _progression
            set(value) { _progression = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        @get:JvmSynthetic internal var _bypass: Boolean = false
            private set
        public var bypass: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _bypass
            set(value) { _bypass = value }

        @get:JvmSynthetic internal var _resetContexts: Boolean = false
            private set
        public var resetContexts: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _resetContexts
            set(value) { _resetContexts = value }

        @get:JvmSynthetic internal var _terminateEachPass: Boolean = false
            private set
        public var terminateEachPass: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _terminateEachPass
            set(value) { _terminateEachPass = value }

        @get:JvmSynthetic internal var _verticalCausal: Boolean = false
            private set
        public var verticalCausal: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _verticalCausal
            set(value) { _verticalCausal = value }

        @get:JvmSynthetic internal var _segmentationSymbols: Boolean = false
            private set
        public var segmentationSymbols: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _segmentationSymbols
            set(value) { _segmentationSymbols = value }

        @get:JvmSynthetic internal var _sopMarkers: Boolean = false
            private set
        public var sopMarkers: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _sopMarkers
            set(value) { _sopMarkers = value }

        @get:JvmSynthetic internal var _ephMarkers: Boolean = false
            private set
        public var ephMarkers: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _ephMarkers
            set(value) { _ephMarkers = value }

        @get:JvmSynthetic internal var _bitsPerSample: Int = 0
            private set
        public var bitsPerSample: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _bitsPerSample
            set(value) { _bitsPerSample = value }

        @get:JvmSynthetic internal var _highThroughput: Boolean = false
            private set
        public var highThroughput: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _highThroughput
            set(value) { _highThroughput = value }

        /**
         * The [Jp2EncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): Jp2EncodeOptions = Jp2EncodeOptions(this)
    }
}

/** OpenJPEG's J2K_MAX_LAYERS: the most layers its encoder writes. */
private const val MAX_LAYERS = 100
