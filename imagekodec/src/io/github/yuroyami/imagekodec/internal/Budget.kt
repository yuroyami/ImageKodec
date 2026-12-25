package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.imagekodec.ImageTooLargeException

/**
 * Output ceilings and loose input-relative bounds where packed sample storage
 * gives those bounds meaning. VP8L singleton codes and CCITT reference rows can
 * emit pixels without a corresponding number of input bits; they use only the
 * absolute ceiling. Other codecs may still refuse unusually compressed files.
 */
internal object Budget {

    /** Absolute ceiling: 268M pixels, about 1 GiB of ARGB. */
    const val MAX_PIXELS: Long = 1L shl 28

    /** Ceiling of one side, for the decoders whose formats can declare a longer one. */
    const val MAX_SIDE: Int = 1 shl 24

    /** Always allow at least this much, so tiny inputs are never over-restricted. */
    const val MIN_PIXELS: Long = 1L shl 20

    /** Loose byte expansion bound; DEFLATE copies at most 258 bytes per symbol. */
    const val EXPANSION: Long = 4096

    /**
     * Expansion bound for Zstandard and LZMA. A zstd RLE block writes 128 KiB from 4 bytes, so
     * 32,768:1 is its limit. LZMA stays below about 7,500:1.
     */
    const val EXPANSION_ZSTD_LZMA: Long = 32768

    /** Packed samples smaller than a byte represent several pixels per decoded byte. */
    fun pixelCap(inputBytes: Int, bitsPerPixel: Int = 8, expansion: Long = EXPANSION): Long {
        require(inputBytes >= 0 && bitsPerPixel > 0 && expansion > 0)
        val perByte = expansion * 8 / minOf(bitsPerPixel, 8)
        return minOf(MAX_PIXELS, maxOf(MIN_PIXELS, inputBytes.toLong() * perByte))
    }

    fun fits(width: Int, height: Int, inputBytes: Int, bitsPerPixel: Int = 8, expansion: Long = EXPANSION): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= pixelCap(inputBytes, bitsPerPixel, expansion)

    fun fitsAbsolute(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS

    /**
     * Why a [width] by [height] image is refused for its size alone, or null: one message for a decoder and the
     * probe, so that the two agree. Without [inputBytes] only the absolute ceilings count.
     */
    fun refusal(label: String, width: Int, height: Int, inputBytes: Int? = null, bitsPerPixel: Int = 8, expansion: Long = EXPANSION): String? = when {
        width > MAX_SIDE || height > MAX_SIDE || width.toLong() * height > MAX_PIXELS -> "$label: ${width}x$height exceeds safety limits"
        inputBytes != null && !fits(width, height, inputBytes, bitsPerPixel, expansion) ->
            "$label: ${width}x$height cannot come from $inputBytes bytes"
        else -> null
    }

    /** Ceiling of decode work for one animation, in decoded pixels summed over its frames. */
    const val MAX_WORK: Long = 1L shl 30

    /** The ceilings the frame checks use. Tests lower them to reach a refusal with a small file. */
    internal class Limits(val maxPixels: Long = MAX_PIXELS, val maxWork: Long = MAX_WORK)

    internal var limits: Limits = Limits()

    /**
     * The frames an animation may keep, in pixels: input-relative for GIF and APNG, which pass
     * [inputRelative], else the absolute ceiling.
     */
    fun keptCap(inputBytes: Int, bitsPerPixel: Int, inputRelative: Boolean): Long =
        minOf(limits.maxPixels, if (inputRelative) pixelCap(inputBytes, bitsPerPixel) else MAX_PIXELS)

    /**
     * The decode work an animation may take, in decoded pixels: [EXPANSION] pixels for each input
     * byte, at least [floor], at most [Limits.maxWork].
     */
    fun workCap(inputBytes: Int, bitsPerPixel: Int, floor: Long): Long {
        require(inputBytes >= 0 && bitsPerPixel > 0 && floor > 0)
        val perByte = EXPANSION * 8 / minOf(bitsPerPixel, 8)
        return minOf(limits.maxWork, maxOf(floor, inputBytes.toLong() * perByte))
    }

    /** True when [frames] frames of [pixels] each stay within [cap]. Division keeps the product from overflowing a Long. */
    fun framesFit(pixels: Long, frames: Int, cap: Long): Boolean =
        pixels > 0 && frames > 0 && pixels <= cap / frames
}

/**
 * The two frame checks of one animation decode. The kept check bounds the frames the result holds:
 * [frames] x [keptPixels] within [keptCap]. The work check bounds the decode: the decoded pixels,
 * summed over every frame the decoder makes, within [workCap]. Both throw [ImageTooLargeException].
 */
internal class FrameGuard(
    private val label: String,
    private val inputBytes: Int,
    private val keptPixels: Long,
    private val keptCap: Long,
    private val workCap: Long,
    private val inputRelative: Boolean,
) {
    /** The decoded pixels counted so far. */
    var work: Long = 0L
        private set

    /** Checks [frames] kept frames. */
    fun keep(frames: Int, width: Int, height: Int) {
        if (!Budget.framesFit(keptPixels, frames, keptCap)) {
            val reason = if (inputRelative) "cannot come from $inputBytes bytes" else "exceed the output safety limit"
            throw ImageTooLargeException("$label: $frames frames of ${width}x$height $reason")
        }
    }

    /** Checks the work of [frames] frames of [pixels] each before any of them decodes. */
    fun plan(frames: Int, pixels: Long) {
        if (!Budget.framesFit(pixels, frames, workCap - work)) refuse(frames.toLong(), pixels)
    }

    /** Checks the work already summed for a plan, such as the frame sizes of a header walk. */
    fun planTotal(frames: Int, total: Long) {
        if (total > workCap - work) throw ImageTooLargeException("$label: decoding $frames frames passes the work limit of $workCap pixels")
    }

    /** Counts one frame of [pixels] decoded pixels before its decode starts. */
    fun add(pixels: Long) {
        if (pixels < 0 || pixels > workCap - work) refuse(1, pixels)
        work += pixels
    }

    private fun refuse(frames: Long, pixels: Long): Nothing =
        throw ImageTooLargeException("$label: decoding $frames frames of $pixels pixels passes the work limit of $workCap pixels")

    companion object {
        /** The guard of GIF and APNG: both caps follow the input size, with a work floor of [Budget.MIN_PIXELS]. */
        fun inputRelative(label: String, inputBytes: Int, bitsPerPixel: Int, keptPixels: Long): FrameGuard = FrameGuard(
            label, inputBytes, keptPixels, Budget.keptCap(inputBytes, bitsPerPixel, inputRelative = true),
            Budget.workCap(inputBytes, bitsPerPixel, Budget.MIN_PIXELS), inputRelative = true,
        )

        /** The guard of WebP, AVIF, HEIC and JPEG XL: an absolute memory cap and a work floor of [Budget.MAX_PIXELS]. */
        fun absolute(label: String, inputBytes: Int, keptPixels: Long): FrameGuard = FrameGuard(
            label, inputBytes, keptPixels, Budget.keptCap(inputBytes, 8, inputRelative = false),
            Budget.workCap(inputBytes, 8, Budget.MAX_PIXELS), inputRelative = false,
        )
    }
}
