package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.internal.Budget

/** Header inspection and raster allocation must make the same size decision. */
internal object Jp2Limits {
    /**
     * Xsiz and Ysiz have 32 bits, but the decoder keeps coordinates of the reference grid in Ints. No
     * picture needs more: one that ends past 2^31 - 1 is a small one moved far from the origin.
     */
    fun areaRefusal(xsiz: Long, ysiz: Long): String? =
        if (xsiz <= Int.MAX_VALUE && ysiz <= Int.MAX_VALUE) null
        else "JPEG 2000: SIZ image area ends at ($xsiz, $ysiz), past ${Int.MAX_VALUE} on the reference grid"

    fun sizeRefusal(width: Int, height: Int, inputBytes: Int): String? =
        if (Budget.fits(width, height, inputBytes)) null
        else "JPEG 2000: SIZ image ${width}x$height exceeds safety limits (${Budget.pixelCap(inputBytes)}-pixel budget)"

    /** The components that the pixel budget allows for. A file of more, or of larger ones, has fewer pixels to spend. */
    private const val BUDGET_COMPONENTS = 4

    /** Why the [samples] of all components together cannot come from [inputBytes] bytes, or null: the decoder keeps every one. */
    fun sampleRefusal(samples: Long, inputBytes: Int): String? {
        val cap = Budget.pixelCap(inputBytes) * BUDGET_COMPONENTS
        return if (samples <= cap) null else "JPEG 2000: $samples samples in all components exceed safety limits ($cap-sample budget)"
    }

    /** The precincts a tile may always have, and for each byte of its data. */
    private const val MIN_PRECINCTS = 1L shl 14
    private const val PRECINCTS_PER_BYTE = 4

    /**
     * Why a tile of [precincts] precincts cannot come from [tileBytes] bytes, or null. The header of a packet ends on a byte
     * boundary, so a whole tile has a byte or more for each precinct. The margin is for a tile that is cut off.
     */
    fun precinctRefusal(precincts: Long, tileBytes: Int): String? =
        if (precincts <= maxOf(MIN_PRECINCTS, tileBytes.toLong() * PRECINCTS_PER_BYTE)) null
        else "JPEG 2000: a tile of $precincts precincts cannot come from $tileBytes bytes"
}
