package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/**
 * How the chroma of a HEIF picture is stored: at half the luma's width and height ([Yuv420]), at half
 * its width ([Yuv422]), or at full size ([Yuv444]). A gray picture stores no chroma at all, whatever
 * this says.
 */
public enum class HeifChroma {
    /** Chroma at half the width and half the height, as cameras and phones write it. */
    Yuv420,

    /** Chroma at half the width. */
    Yuv422,

    /** Chroma at full size: sharper colour edges, larger files. */
    Yuv444,
}

/**
 * The settings of a HEIF encode (#174), for [ImageKodec.encodeHeic], [ImageKodec.encodeHeic16],
 * [ImageKodec.encodeAvif] and [ImageKodec.encodeAvif16] (#176).
 * Every parameter has a default, so name only the ones to change:
 *
 * ```kotlin
 * val heic = ImageKodec.encodeHeic(bitmap, HeifEncodeOptions { quality = 80; chroma = HeifChroma.Yuv444 })
 * ```
 *
 * @property quality 0 to 100, higher is better and larger. The HEVC encoder codes at a QP of 46 less half
 *   the quality, rounded up, and at least 1 (46 at 0, 21 at 50, 6 at 80, 1 from 90 on), so that a quality
 *   gives about the SSIMULACRA 2 score of libheif's `heif-enc -q` at the same number. The AV1 encoder codes at
 *   a base_q_idx of 240 at 0, 117 at 50, 43 at 80 and 1 from 97 on, straight between, so that 50 and 80 give
 *   about the SSIMULACRA 2 score of libavif's `avifenc -q 50` and `-q 80`.
 *   The numbers of the formats mean different things: on photos, 30, 50 and 80 look about as good as
 *   [ImageKodec.encodeJpeg] at 25, 45 and 80 in an AVIF, and at 45, 80 and 98 in a HEIC.
 * @property lossless codes the picture so that it decodes to exactly the input: RGB through the identity
 *   matrix of ITU-T H.273 in 4:4:4, or gray in 4:0:0, with [quality] and [chroma] ignored. A 16-bit
 *   input keeps exactly the samples a picture of [bitDepth] bits can give back through
 *   [ImageKodec.decode16]; other values move to the nearest of those.
 * @property chroma the chroma subsampling of a lossy colour picture. The default, 4:2:0, averages each
 *   2 by 2 block of chroma, centred where the decoder's upsampling expects it.
 * @property bitDepth the bits of each coded sample: 8, 10 or 12, or null for 8 from a [KiteBitmap] and
 *   for 10 lossy or 12 lossless from a [KiteBitmap16].
 * @property effort 1 (fast) to 3 (thorough). 1 tests few intra modes and no transform skip, 2 adds 64 by
 *   64 coding units, one level of transform split and rate-distortion optimised quantization, and 3 tests
 *   every mode and two levels of transform split with no early stops.
 *   In AV1, 1 tries one mode a block, square partitions down to 8 by 8 and two transform types; 2 adds
 *   filter intra, a transform split, 4 by 4 blocks, more transform types, a level search, loop
 *   restoration and, on screen content, intra block copy; 3 adds a second mode, angle deltas,
 *   rectangular partitions, a second split and every transform type throughout. In the inter frames of an
 *   AV1 sequence (#177), 1 predicts from the frame before alone, in a narrow motion search; 2 adds the frame
 *   before that, the two averaged, and a wider search; 3 searches wider still and codes more candidates.
 * @property tileSize 0, the default, leaves the choice to the codec. HEVC writes a picture longer than 512
 *   as a `grid` of 512, as phones do. AV1 writes one coded picture, as libavif does, because some readers,
 *   Firefox among them, do not read a grid; only a picture past level 6.0, the most the AVIF specification
 *   allows one coded image (35,651,584 pixels, 16384 wide, 8704 high), becomes a grid of 512. One picture of
 *   12 megapixels needs a heap of about 240 MB, and a grid of 512 about 160: ask for 512 where memory is
 *   short, as in an Android app.
 *   Any other value is the longest side of the tiles of a grid, a multiple of 8 from 64 to 8192: a picture
 *   wider or taller than this is written as a `grid` of tiles of this size, which the tile runner of
 *   [ImageKodec.setTileRunner] encodes, and the edge tiles are padded by repeating the last row and
 *   column. A picture that is shorter than a tile in one direction gets tiles that are shorter there, by
 *   its own size rounded up to a multiple of 64. Null writes one coded picture of any size the codec's levels hold.
 * @property thumbnailSize the longest side of a thumbnail item to write beside the image, scaled down
 *   from it, or null for none. A picture no larger than this gets no thumbnail.
 * @property orientation how to show the stored pixels, as `irot` and `imir` properties: a reader that
 *   applies them, as [ImageKodec.decode] with `applyOrientation` does, shows `bitmap.oriented(orientation)`.
 *   An EXIF block written with the image takes the same orientation, so the two never disagree.
 * @property keyFrameInterval for an animation (#177): above 0, a picture coded on its own, which a player can
 *   start from, at least every that many frames; 0, the default, codes the first frame alone that way and
 *   every later one from those before it, which is smallest. Still pictures ignore it.
 */
public class HeifEncodeOptions private constructor(builder: Builder) {
    public val quality: Int = builder._quality
    public val lossless: Boolean = builder._lossless
    public val chroma: HeifChroma = builder._chroma
    public val bitDepth: Int? = builder._bitDepth
    public val effort: Int = builder._effort
    public val tileSize: Int? = builder._tileSize
    public val thumbnailSize: Int? = builder._thumbnailSize
    public val orientation: Orientation = builder._orientation
    public val keyFrameInterval: Int = builder._keyFrameInterval

    init {
        require(quality in 0..100) { "HEIF quality $quality is not in 0..100" }
        require(bitDepth == null || bitDepth == 8 || bitDepth == 10 || bitDepth == 12) { "HEIF bit depth $bitDepth is not 8, 10 or 12" }
        require(effort in 1..3) { "HEIF effort $effort is not in 1..3" }
        require(tileSize == null || tileSize == 0 || (tileSize in 64..8192 && tileSize % 8 == 0)) { "HEIF tile size $tileSize is not 0 or a multiple of 8 from 64 to 8192" }
        require(thumbnailSize == null || thumbnailSize in 1..8192) { "HEIF thumbnail size $thumbnailSize is not in 1..8192" }
        require(keyFrameInterval >= 0) { "HEIF key frame interval $keyFrameInterval is negative" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `HeifEncodeOptions { quality = 80 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var quality` in front of the braces is set instead of the builder's: write `this.quality` there.
     *
     * @throws IllegalArgumentException when a value is out of its range
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use HeifEncodeOptions { quality = 80 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        quality: Int = 50,
        lossless: Boolean = false,
        chroma: HeifChroma = HeifChroma.Yuv420,
        bitDepth: Int? = null,
        effort: Int = 2,
        tileSize: Int? = 0,
        thumbnailSize: Int? = null,
        orientation: Orientation = Orientation.Normal,
        keyFrameInterval: Int = 0,
    ) : this(
        Builder().also {
            it.quality = quality
            it.lossless = lossless
            it.chroma = chroma
            it.bitDepth = bitDepth
            it.effort = effort
            it.tileSize = tileSize
            it.thumbnailSize = thumbnailSize
            it.orientation = orientation
            it.keyFrameInterval = keyFrameInterval
        },
    )

    override fun toString(): String =
        "HeifEncodeOptions(quality=$quality, lossless=$lossless, chroma=$chroma, bitDepth=$bitDepth, effort=$effort, " +
            "tileSize=$tileSize, thumbnailSize=$thumbnailSize, orientation=$orientation, keyFrameInterval=$keyFrameInterval)"

    /**
     * The values for [HeifEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _quality: Int = 50
            private set
        public var quality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _quality
            set(value) { _quality = value }

        @get:JvmSynthetic internal var _lossless: Boolean = false
            private set
        public var lossless: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _lossless
            set(value) { _lossless = value }

        @get:JvmSynthetic internal var _chroma: HeifChroma = HeifChroma.Yuv420
            private set
        public var chroma: HeifChroma
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _chroma
            set(value) { _chroma = value }

        @get:JvmSynthetic internal var _bitDepth: Int? = null
            private set
        public var bitDepth: Int?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _bitDepth
            set(value) { _bitDepth = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        @get:JvmSynthetic internal var _tileSize: Int? = 0
            private set
        public var tileSize: Int?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _tileSize
            set(value) { _tileSize = value }

        @get:JvmSynthetic internal var _thumbnailSize: Int? = null
            private set
        public var thumbnailSize: Int?
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _thumbnailSize
            set(value) { _thumbnailSize = value }

        @get:JvmSynthetic internal var _orientation: Orientation = Orientation.Normal
            private set
        public var orientation: Orientation
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _orientation
            set(value) { _orientation = value }

        @get:JvmSynthetic internal var _keyFrameInterval: Int = 0
            private set
        public var keyFrameInterval: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _keyFrameInterval
            set(value) { _keyFrameInterval = value }

        /**
         * The [HeifEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): HeifEncodeOptions = HeifEncodeOptions(this)
    }
}
