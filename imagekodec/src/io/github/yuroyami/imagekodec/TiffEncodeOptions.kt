package io.github.yuroyami.imagekodec

import kotlin.jvm.JvmSynthetic

/** How [ImageKodec.encodeTiff] compresses each strip or tile (TIFF 6.0 Compression, tag 259). */
public enum class TiffCompression {
    /** Compression 1: the samples as they are. Every reader takes it. */
    None,

    /** Compression 32773: Apple's byte run-length coding, each row packed alone (TIFF 6.0 section 9). */
    PackBits,

    /** Compression 5: LZW with TIFF's early change of code width (TIFF 6.0 section 13). */
    Lzw,

    /** Compression 8: zlib's Deflate, as the TIFF Technical Notes define Adobe Deflate. The default. */
    Deflate,

    /**
     * Compression 4: CCITT Group 4 (ITU-T T.6) for a bi-level page, as scanners and fax software
     * write documents. Each strip or tile is coded alone and ends with EOFB.
     */
    CcittG4,

    /**
     * Compression 3: CCITT Group 3 one-dimensional (ITU-T T.4 Modified Huffman) for a bi-level
     * page, each row after an EOL, with T4Options 0.
     */
    CcittG3,

    /**
     * Compression 7: baseline JPEG as TIFF Technical Note 2 defines it, for 8-bit gray or colour
     * without alpha. The quantization and Huffman tables sit once in JPEGTables, and each strip or
     * tile is an abbreviated JPEG stream. Colour is stored as YCbCr (photometric 6). Lossy.
     */
    Jpeg,

    /**
     * Compression 50000: Zstandard, as libtiff writes it (#338). For large strips or tiles: close to Deflate in
     * size at the lower efforts and well under it at `effort` 3, and quick to decode. It is an extension of
     * libtiff and not part of TIFF 6.0, so a reader without libtiff may refuse the file.
     */
    Zstd,

    /**
     * Compression 34925: LZMA2 in an xz stream, as libtiff writes it (#338). Often the smallest file, and
     * the slowest to encode and decode. It is an extension of libtiff and not part of TIFF 6.0, so a
     * reader without libtiff may refuse the file.
     */
    Lzma,
}

/** The kind of samples [ImageKodec.encodeTiff] writes (TIFF 6.0 PhotometricInterpretation, tag 262). */
public enum class TiffPhotometric {
    /**
     * Gray (photometric 1) when every pixel is gray, RGB (photometric 2) otherwise, as the calls
     * without options write; bi-level with a CCITT compression. An ICC profile in the metadata
     * describes the channels of the samples, so with an RGB profile a gray page is written as RGB, and
     * a gray profile refuses a page with colour (#263).
     */
    Auto,

    /**
     * One bit a pixel, WhiteIsZero (photometric 0) as fax files are. A pixel is black when its luma
     * (BT.601 weights), laid over white by its alpha, is below half, as [ImageKodec.encodeCcitt]
     * decides, so this is lossy for anything but a black and white page. An RGB profile does not
     * describe its one channel and is left out.
     */
    BiLevel,

    /**
     * One sample a pixel, BlackIsZero (photometric 1). A pixel that is not gray is stored as its
     * luma, `(77 R + 150 G + 29 B + 128) / 256` (BT.601 weights in 256ths), so a gray
     * page is kept exactly. Refused with an RGB profile in the metadata.
     */
    Gray,

    /**
     * A palette (photometric 3) of the page's colours in the order they first appear, at 1, 2, 4
     * or 8 bits a pixel, the fewest that hold them. Lossless; needs an opaque page of at most 256
     * colours. Refused with a gray profile in the metadata.
     */
    Palette,

    /** Red, green and blue (photometric 2), even for a gray page. Refused with a gray profile in the metadata. */
    Rgb,
}

/**
 * The settings of a TIFF encode (#184), for [ImageKodec.encodeTiff], [ImageKodec.encodeTiff16] and
 * [ImageKodec.encodeTiffCmyk]. The defaults give the bytes the calls without options give.
 *
 * Compression, photometric and depth must fit together: the CCITT compressions take a bi-level
 * page only (and [TiffPhotometric.Auto] then means bi-level), [TiffCompression.Jpeg] takes 8-bit
 * gray or colour without alpha, and a palette or bi-level page takes 8-bit pixels. A combination
 * that does not fit throws [IllegalArgumentException] from the encode, naming it.
 *
 * @property compression how each strip or tile is compressed.
 * @property photometric the kind of samples written.
 * @property predictor difference each sample from the one to its left first (TIFF Predictor 2),
 *   which makes the file smaller on photographs. Used with [TiffCompression.Lzw], [TiffCompression.Deflate],
 *   [TiffCompression.Zstd] and [TiffCompression.Lzma] on samples of 8 or 16 bits, and never on palette
 *   indices; ignored otherwise.
 * @property quality 0 to 100, higher is better: the JPEG quality, as [ImageKodec.encodeJpeg] reads
 *   it (0 is read as 1). From 91 up the chroma is kept whole (YCbCr 4:4:4), below it is halved
 *   both ways (4:2:0). Used by [TiffCompression.Jpeg] only.
 * @property rowsPerStrip the rows in each strip, or 0 for strips of about 8 KiB of samples, as the
 *   calls without options write, or of about 256 KiB for [TiffCompression.Zstd] and [TiffCompression.Lzma],
 *   which gain little on short ones. A JPEG strip that is not the last must hold a whole number of
 *   rows of blocks: a multiple of 16 rows at 4:2:0 and of 8 at 4:4:4.
 * @property tileWidth the width of each tile, a positive multiple of 16, or 0 to write strips.
 * @property tileLength the height of each tile, a positive multiple of 16, or 0 to write strips.
 *   The tiles at the right and bottom edges are written whole, padded with zero samples (or, under
 *   JPEG, with the edge pixels).
 * @property effort how hard [TiffCompression.Deflate], [TiffCompression.Zstd] and [TiffCompression.Lzma] work for a
 *   small file, from 1 (fast) to 3 (thorough), default 2. Zstandard takes level 3, 9 or 19 and LZMA preset 1, 6 or
 *   the extreme 9. With Deflate, at 1 each strip or tile is compressed with a short match search: up to
 *   three times as fast as 2, and 2 to 20 percent larger. At 2 it takes the usual search. At 3 it is
 *   compressed three ways, with the usual search, with one for a near-optimal result, and with Huffman coding
 *   alone, and the smallest is kept: about six times slower than 2, 2 to 23 percent smaller, and never larger. These figures are from the photo-like and flat
 *   pictures of the tests, and other pictures can lie outside them. Every effort is lossless, and gives
 *   the same bytes on every platform. The other compressions ignore it.
 */
public class TiffEncodeOptions private constructor(builder: Builder) {
    public val compression: TiffCompression = builder._compression
    public val photometric: TiffPhotometric = builder._photometric
    public val predictor: Boolean = builder._predictor
    public val quality: Int = builder._quality
    public val rowsPerStrip: Int = builder._rowsPerStrip
    public val tileWidth: Int = builder._tileWidth
    public val tileLength: Int = builder._tileLength
    public val effort: Int = builder._effort

    init {
        require(quality in 0..100) { "TIFF: quality must be 0 to 100, was $quality" }
        require(rowsPerStrip >= 0) { "TIFF: rowsPerStrip must not be negative, was $rowsPerStrip" }
        require(tileWidth >= 0 && tileWidth % 16 == 0) { "TIFF: tileWidth must be a multiple of 16, was $tileWidth" }
        require(tileLength >= 0 && tileLength % 16 == 0) { "TIFF: tileLength must be a multiple of 16, was $tileLength" }
        require((tileWidth == 0) == (tileLength == 0)) {
            "TIFF: tileWidth and tileLength must both be 0 (strips) or both be set, were $tileWidth and $tileLength"
        }
        require(effort in 1..3) { "TIFF: effort must be 1 to 3, was $effort" }
        require(tileWidth == 0 || rowsPerStrip == 0) { "TIFF: rowsPerStrip is for strips, but tiles of ${tileWidth}x$tileLength were asked for" }
    }

    /** Every value at its default. */
    public constructor() : this(Builder())

    /**
     * What [configure] sets, and the default for the rest: `TiffEncodeOptions { tileWidth = 256; tileLength = 256 }`.
     *
     * The [Builder] is write-only, so to the right of `=` a name is never one of its own. To the left, a
     * local `var tileWidth` in front of the braces is set instead of the builder's: write `this.tileWidth` there.
     *
     * @throws IllegalArgumentException if a value is out of its range, or tiles are asked for together
     *   with [rowsPerStrip]
     */
    @Throws(IllegalArgumentException::class)
    public constructor(configure: Builder.() -> Unit) : this(Builder().apply(configure))

    /** As 0.5.0 had it. It cannot take the options added since. */
    @Deprecated("Use TiffEncodeOptions { tileWidth = 256; tileLength = 256 }. This constructor cannot take new options.")
    @Throws(IllegalArgumentException::class)
    public constructor(
        compression: TiffCompression = TiffCompression.Deflate,
        photometric: TiffPhotometric = TiffPhotometric.Auto,
        predictor: Boolean = true,
        quality: Int = 90,
        rowsPerStrip: Int = 0,
        tileWidth: Int = 0,
        tileLength: Int = 0,
    ) : this(
        Builder().also {
            it.compression = compression
            it.photometric = photometric
            it.predictor = predictor
            it.quality = quality
            it.rowsPerStrip = rowsPerStrip
            it.tileWidth = tileWidth
            it.tileLength = tileLength
        },
    )

    /** Whether the page is written in tiles rather than strips. */
    public val tiled: Boolean get() = tileWidth > 0

    override fun toString(): String =
        "TiffEncodeOptions(compression=$compression, photometric=$photometric, predictor=$predictor, quality=$quality, " +
            "rowsPerStrip=$rowsPerStrip, tileWidth=$tileWidth, tileLength=$tileLength, effort=$effort)"

    /**
     * The values for [TiffEncodeOptions], which says what they mean. Each is at its default until it is set.
     * They can be set but not read. In Swift a read compiles and stops the app, so keep a value
     * you need in a variable of your own.
     */
    public class Builder {
        @get:JvmSynthetic internal var _compression: TiffCompression = TiffCompression.Deflate
            private set
        public var compression: TiffCompression
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _compression
            set(value) { _compression = value }

        @get:JvmSynthetic internal var _photometric: TiffPhotometric = TiffPhotometric.Auto
            private set
        public var photometric: TiffPhotometric
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _photometric
            set(value) { _photometric = value }

        @get:JvmSynthetic internal var _predictor: Boolean = true
            private set
        public var predictor: Boolean
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _predictor
            set(value) { _predictor = value }

        @get:JvmSynthetic internal var _quality: Int = 90
            private set
        public var quality: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _quality
            set(value) { _quality = value }

        @get:JvmSynthetic internal var _rowsPerStrip: Int = 0
            private set
        public var rowsPerStrip: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _rowsPerStrip
            set(value) { _rowsPerStrip = value }

        @get:JvmSynthetic internal var _tileWidth: Int = 0
            private set
        public var tileWidth: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _tileWidth
            set(value) { _tileWidth = value }

        @get:JvmSynthetic internal var _tileLength: Int = 0
            private set
        public var tileLength: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _tileLength
            set(value) { _tileLength = value }

        @get:JvmSynthetic internal var _effort: Int = 2
            private set
        public var effort: Int
            @Deprecated(WRITE_ONLY, level = DeprecationLevel.HIDDEN) get() = _effort
            set(value) { _effort = value }

        /**
         * The [TiffEncodeOptions] with these values.
         *
         * @throws IllegalArgumentException for the values the constructor refuses
         */
        @Throws(IllegalArgumentException::class)
        public fun build(): TiffEncodeOptions = TiffEncodeOptions(this)
    }
}
