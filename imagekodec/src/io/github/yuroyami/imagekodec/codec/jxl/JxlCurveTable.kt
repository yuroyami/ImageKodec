package io.github.yuroyami.imagekodec.codec.jxl

/**
 * A smooth curve as cubic pieces, for a transfer function that runs on every sample of a picture (#307).
 * It covers the inputs from 2 to the power [low] to 2 to the power [high]. Each octave there has
 * [PIECES] pieces of equal width, which the leading bits of a `Float` number, so finding one takes no
 * search. The pieces of a power curve stay within 1e-10 of [exact], relative to its value: far below
 * the step of the `Float` that holds the result. Outside the range [exact] itself answers.
 */
internal class JxlCurveTable(low: Int, high: Int, private val exact: (Double) -> Double) {

    private val base = (low + FLOAT_BIAS) shl PIECE_BITS
    private val count = (high - low) shl PIECE_BITS

    /** For each piece: its centre, then the four factors of the cubic in the distance from there. */
    private val pieces = DoubleArray(count * FIELDS)

    init {
        for (octave in low until high) {
            // A power of two is exact, however it is reached.
            var start = 1.0
            repeat(if (octave < 0) -octave else octave) { start = if (octave < 0) start / 2 else start * 2 }
            val half = start / (2 * PIECES)
            for (i in 0 until PIECES) {
                val at = (((octave - low) shl PIECE_BITS) + i) * FIELDS
                val centre = start + (2 * i + 1) * half
                // The cubic through the curve at the Chebyshev nodes, whose error is about the smallest a cubic has.
                val near = NODE_NEAR * half
                val far = NODE_FAR * half
                val nearMean = (exact(centre + near) + exact(centre - near)) / 2
                val farMean = (exact(centre + far) + exact(centre - far)) / 2
                val nearSlope = (exact(centre + near) - exact(centre - near)) / (2 * near)
                val farSlope = (exact(centre + far) - exact(centre - far)) / (2 * far)
                val squares = far * far - near * near
                val second = (farMean - nearMean) / squares
                val third = (farSlope - nearSlope) / squares
                pieces[at] = centre
                pieces[at + 1] = nearMean - second * near * near
                pieces[at + 2] = nearSlope - third * near * near
                pieces[at + 3] = second
                pieces[at + 4] = third
            }
        }
    }

    /** The curve at [x], which must be above zero or not a number. */
    fun at(x: Double): Double {
        val piece = (x.toFloat().toRawBits() ushr (FLOAT_FRACTION - PIECE_BITS)) - base
        if (piece < 0 || piece >= count) return exact(x)
        val i = piece * FIELDS
        val d = x - pieces[i]
        return pieces[i + 1] + d * (pieces[i + 2] + d * (pieces[i + 3] + d * pieces[i + 4]))
    }

    private companion object {
        const val PIECE_BITS = 6
        const val PIECES = 1 shl PIECE_BITS
        const val FIELDS = 5

        const val FLOAT_BIAS = 127
        const val FLOAT_FRACTION = 23

        /** The cosines of 3 and 1 eighths of pi, the nodes of a cubic between -1 and 1. */
        const val NODE_NEAR = 0.38268343236508977
        const val NODE_FAR = 0.9238795325112867
    }
}
