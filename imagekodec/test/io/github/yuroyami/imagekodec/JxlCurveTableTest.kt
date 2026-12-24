package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.jxl.JxlCurveTable
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tables that stand in for the transfer functions of a JPEG XL picture (#307) against the functions themselves. */
class JxlCurveTableTest {

    private fun srgb(x: Double) = 1.055 * x.pow(1.0 / 2.4) - 0.055

    private fun pq(x: Double): Double {
        val p = x.pow(2610.0 / 16384.0)
        return ((3424.0 / 4096.0 + 2413.0 / 128.0 * p) / (1.0 + 2392.0 / 128.0 * p)).pow(2523.0 / 32.0)
    }

    @Test
    fun theTablesStayWithinAFloatOfTheirCurves() {
        val curves = listOf<Triple<String, IntRange, (Double) -> Double>>(
            Triple("sRGB", -9..3, ::srgb),
            Triple("BT.709", -6..3) { 1.099 * it.pow(0.45) - 0.099 },
            Triple("PQ", -24..3, ::pq),
            Triple("gamma 2.6", -17..3) { it.pow(1 / 2.6) },
        )
        for ((name, range, curve) in curves) {
            val table = JxlCurveTable(range.first, range.last, curve)
            var worst = 0.0
            // Steps that share nothing with the pieces, and the edges of each octave.
            var x = 2.0.pow(range.first)
            while (x < 9.0) {
                worst = maxOf(worst, abs(table.at(x) / curve(x) - 1))
                x *= 1.00037
            }
            for (e in range) for (near in listOf(0.99999999, 1.0, 1.00000001)) {
                val edge = 2.0.pow(e) * near
                worst = maxOf(worst, abs(table.at(edge) / curve(edge) - 1))
            }
            assertTrue(worst < 1e-9, "$name: $worst away")
        }
    }

    @Test
    fun aSampleOutsideTheTableGoesThroughTheCurve() {
        val table = JxlCurveTable(-9, 3, ::srgb)
        for (x in listOf(1e-30, 0.001, 8.0, 1e6, 1e60)) assertEquals(srgb(x), table.at(x))
        assertTrue(table.at(Double.NaN).isNaN())
        assertEquals(Double.POSITIVE_INFINITY, table.at(Double.POSITIVE_INFINITY))
    }

    /** What the pixels see: the same byte for each of 100,000 samples from black to white. */
    @Test
    fun theSrgbTableGivesTheSameBytes() {
        val table = JxlCurveTable(-9, 3, ::srgb)
        for (i in 314..100_000) {
            val x = (i / 100_000f).toDouble()
            assertEquals((srgb(x).toFloat() * 255 + 0.5f).toInt(), (table.at(x).toFloat() * 255 + 0.5f).toInt(), "$x")
        }
    }
}
