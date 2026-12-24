package io.github.yuroyami.imagekodec.internal.color

/**
 * The samples of an RGB or gray ICC profile into linear sRGB, the way [IccInverse] comes back: device
 * values to D50 XYZ through the profile's device-to-PCS table, A2B0, or else through its curves and
 * colorants, and from there through sRGB's primaries, with no black point compensation. The lossy JPEG
 * XL encoder takes a picture with a profile of its own to XYB this way (#304).
 */
internal class IccForward private constructor(
    /** 1 for a gray profile, 3 for RGB. */
    val channels: Int,
    private val curves: Array<IccCurve>?,
    /** For a profile of curves: each channel's linear light to linear sRGB, row by row. A gray profile has its one channel in the first column. */
    val matrix: DoubleArray?,
    private val lut: IccLut?,
) {
    /** Whether [table] and [matrix] make the conversion; otherwise [convert] does, a colour at a time. */
    val isShaper: Boolean get() = lut == null

    /** The linear light of every sample of [channel] from 0 to [max], for a profile of curves. */
    fun table(channel: Int, max: Int): DoubleArray {
        val curve = curves!![channel]
        return DoubleArray(max + 1) { bounded(curve.eval(it.toDouble() / max)) }
    }

    /** [device], from 0 to 1 a channel, as linear sRGB. */
    fun convert(device: DoubleArray): DoubleArray {
        val rgb = ColorMath.apply(ColorMath.D50_TO_SRGB, lut!!.toXyz(device))
        for (c in 0 until 3) rgb[c] = bounded(rgb[c])
        return rgb
    }

    companion object {
        /** Past what any real profile gives: the primaries of ACES stay below 3. */
        private const val LIMIT = 16.0

        /** [v], which a hostile curve can make infinite or not a number, within [LIMIT]. */
        private fun bounded(v: Double): Double = if (v > -LIMIT) (if (v < LIMIT) v else LIMIT) else -LIMIT

        /**
         * The conversion of [icc], or null when it is not an RGB or gray profile this reads. The curves
         * use [pow], as [IccProfile.parse] says.
         */
        fun of(icc: ByteArray, pow: PowerFunction): IccForward? {
            val p = IccProfile.parse(icc, pow) ?: return null
            if (p.deviceClass == "link" || p.deviceClass == "abst" || p.deviceClass == "nmcl") return null
            if (p.pcs != "XYZ " && p.pcs != "Lab ") return null
            val channels = when (p.colorSpace) {
                "GRAY" -> 1
                "RGB " -> 3
                else -> return null
            }
            IccLut.read(p, "A2B0")?.let { return IccForward(channels, null, null, it) }
            val (curves, colorants) = SrgbConverter.shaper(p) ?: return null
            val d = ColorMath.D50
            val matrix = ColorMath.multiply(ColorMath.D50_TO_SRGB, colorants ?: doubleArrayOf(d[0], 0.0, 0.0, d[1], 0.0, 0.0, d[2], 0.0, 0.0))
            if (matrix.any { !(it > -LIMIT && it < LIMIT) }) return null
            return IccForward(channels, curves, matrix, null)
        }
    }
}
