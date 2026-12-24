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
}
