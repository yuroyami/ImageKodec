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

    /**
     * An ICC display profile of linear RGB, or [gray], with matrix and curves, or the gray curve, and
     * beside them the A2B [tables] named, each of which gives half the light that the matrix gives.
     */
    fun halvingTables(tables: List<String>, gray: Boolean, version4: Boolean): ByteArray {
        val colorants = listOf(doubleArrayOf(0.4360, 0.2225, 0.0139), doubleArrayOf(0.3851, 0.7169, 0.0971), doubleArrayOf(0.1431, 0.0606, 0.7141))
        val inputs = if (gray) 1 else 3
        fun text(s: String) = s.encodeToByteArray()
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Int) = u16(v ushr 16) + u16(v)
        fun xyz(v: DoubleArray) = v.fold(ByteArray(0)) { acc, x -> acc + u32((x * 65536.0 + 0.5).toInt()) }
        val linear = text("curv") + ByteArray(8)
        val ramp = u16(0) + u16(65535)
        var half = text("mft2") + ByteArray(4) + byteArrayOf(inputs.toByte(), 3, 2, 0)
        for (i in 0 until 9) half += u32(if (i % 4 == 0) 65536 else 0)
        half += u16(2) + u16(2)
        repeat(inputs) { half += ramp }
        for (node in 0 until (1 shl inputs)) for (k in 0 until 3) {
            val full = if (gray) node * ColorMath.D50[k] else (0 until 3).sumOf { ((node shr (2 - it)) and 1) * colorants[it][k] }
            half += u16((full * 0.5 * 32768 + 0.5).toInt())
        }
        repeat(3) { half += ramp }
        half += ByteArray((4 - half.size % 4) % 4)
        val shaper = if (gray) {
            listOf("kTRC" to linear)
        } else {
            listOf("r", "g", "b").mapIndexed { c, name -> "${name}XYZ" to text("XYZ ") + ByteArray(4) + xyz(colorants[c]) } +
                listOf("rTRC" to linear, "gTRC" to linear, "bTRC" to linear)
        }
        val tags = shaper + tables.map { it to half }
        var at = 132 + 12 * tags.size
        var table = u32(tags.size)
        var data = ByteArray(0)
        for ((signature, body) in tags) {
            table += text(signature) + u32(at) + u32(body.size)
            data += body
            at += body.size
        }
        return u32(at) + ByteArray(4) + byteArrayOf(if (version4) 4 else 2, if (version4) 0x30 else 0x40, 0, 0) +
            text(if (gray) "mntrGRAYXYZ " else "mntrRGB XYZ ") + ByteArray(12) + text("acsp") + ByteArray(28) + xyz(ColorMath.D50) +
            ByteArray(48) + table + data
    }
}
