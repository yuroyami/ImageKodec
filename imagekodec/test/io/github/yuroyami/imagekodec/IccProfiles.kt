package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.color.ColorMath
import io.github.yuroyami.imagekodec.internal.color.IccWriter

/** ICC profiles of common colour spaces, built here, so that every target has them. */
internal object IccProfiles {

    private val D65 = doubleArrayOf(0.3127, 0.3290)
    private val SRGB_CURVE = doubleArrayOf(2.4, 1 / 1.055, 0.055 / 1.055, 1 / 12.92, 0.04045)

    private fun rgb(primaries: DoubleArray, curve: DoubleArray) = IccWriter.matrixShaper(ColorMath.rgbToD50(primaries, D65)!!, curve)

    val displayP3 = rgb(doubleArrayOf(0.680, 0.320, 0.265, 0.690, 0.150, 0.060), SRGB_CURVE)
    val srgb = rgb(doubleArrayOf(0.64, 0.33, 0.30, 0.60, 0.15, 0.06), SRGB_CURVE)
    val adobeRgb = rgb(doubleArrayOf(0.640, 0.330, 0.210, 0.710, 0.150, 0.060), doubleArrayOf(563 / 256.0))

    /** BT.2020's primaries, with the inverse of BT.709's OETF. */
    val rec2020 = rgb(doubleArrayOf(0.708, 0.292, 0.170, 0.797, 0.131, 0.046), doubleArrayOf(1 / 0.45, 1 / 1.099, 0.099 / 1.099, 1 / 4.5, 0.081))

    val rgb = listOf("sRGB" to srgb, "Display P3" to displayP3, "Adobe RGB" to adobeRgb, "Rec. 2020" to rec2020)

    val gray = listOf("gray, gamma 1.0" to gray(1.0), "gray, gamma 1.8" to gray(1.8), "gray, gamma 2.2" to gray(2.2))

    /** A gray display profile of ICC.1 version 4.3 with a pure power curve. */
    fun gray(gamma: Double): ByteArray {
        fun text(s: String) = s.encodeToByteArray()
        fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun fixed(v: Double) = u32((v * 65536.0 + 0.5).toInt())
        val d50 = fixed(ColorMath.D50[0]) + fixed(ColorMath.D50[1]) + fixed(ColorMath.D50[2])
        val desc = text("mluc") + ByteArray(4) + u32(1) + u32(12) + text("enUS") + u32(8) + u32(28) + byteArrayOf(0, 'g'.code.toByte(), 0, 'r'.code.toByte(), 0, 'a'.code.toByte(), 0, 'y'.code.toByte())
        val tags = listOf("desc" to desc, "wtpt" to text("XYZ ") + ByteArray(4) + d50, "kTRC" to text("para") + ByteArray(8) + fixed(gamma))
        var at = 132 + 12 * tags.size
        var table = u32(tags.size)
        var data = ByteArray(0)
        for ((signature, body) in tags) {
            table += text(signature) + u32(at) + u32(body.size)
            data += body
            at += body.size
        }
        return u32(at) + ByteArray(4) + byteArrayOf(4, 0x30, 0, 0) + text("mntrGRAYXYZ ") + ByteArray(12) + text("acsp") +
            ByteArray(28) + d50 + ByteArray(48) + table + data
    }
}
