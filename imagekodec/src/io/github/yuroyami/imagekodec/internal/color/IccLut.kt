package io.github.yuroyami.imagekodec.internal.color

/**
 * A lookup table of ICC.1 between device values and the PCS (10.10 lut8Type, 10.11 lut16Type,
 * 10.12 lutAToBType and 10.13 lutBToAType), as lcms2 reads one into a floating-point pipeline:
 * every stage works on values from 0 to 1, and a table is interpolated as cmsintrp.c interpolates
 * it. An A2B table gives the PCS, Lab or XYZ, in lcms2's normalized encoding, which [toXyz]
 * decodes; a B2A table takes the PCS in that encoding, which [fromXyz] makes, and gives device
 * values.
 */
internal class IccLut private constructor(
    val inputs: Int,
    val outputs: Int,
    private val stages: Array<Stage>,
    /** The PCS is Lab, and with [legacyLab], in v2's 16-bit encoding (L* 100 at 0xFF00). */
    private val lab: Boolean,
    private val legacyLab: Boolean,
) {
    /** A step of the table, which takes its values from the front of an array and leaves its results there. */
    private fun interface Stage {
        fun run(v: DoubleArray)
    }

    /**
     * What goes from stage to stage. A picture has millions of colours, so a conversion allocates
     * nothing, and one table converts one colour at a time.
     */
    private val values = DoubleArray(maxOf(inputs, outputs, 3))

    /** [device], 0 to 1 a channel, as D50 XYZ, through an A2B table. */
    fun toXyz(device: DoubleArray): DoubleArray = DoubleArray(3).also { toXyz(device, it) }

    /** [toXyz] into [xyz]. */
    fun toXyz(device: DoubleArray, xyz: DoubleArray) {
        val v = values
        device.copyInto(v, 0, 0, inputs)
        for (i in stages.indices) stages[i].run(v)
        if (!lab) {
            // u1Fixed15, as lcms2's MAX_ENCODEABLE_XYZ normalizes it.
            for (k in 0 until 3) xyz[k] = v[k] * MAX_ENCODEABLE_XYZ
            return
        }
        // _cmsStageAllocLabV2ToV4 for lut16Type, then the v4 encoding: L* over 0 to 100, a* and b* over -128 to 127.
        val f = if (legacyLab) 65535.0 / 65280.0 else 1.0
        ColorMath.labToXyz(v[0] * f * 100.0, v[1] * f * 255.0 - 128.0, v[2] * f * 255.0 - 128.0, xyz)
    }

    /**
     * D50 [xyz] as device values from 0 to 1, unclamped, through a B2A table: the PCS in the
     * encoding the table takes (v2's Lab ahead of a lut16Type, as lcms2's _cmsReadOutputLUT puts
     * it), then the table's stages.
     */
    fun fromXyz(xyz: DoubleArray): DoubleArray {
        val v = values
        if (lab) {
            val l = ColorMath.xyzToLab(xyz)
            val f = if (legacyLab) 65280.0 / 65535.0 else 1.0
            v[0] = l[0] / 100.0 * f
            v[1] = (l[1] + 128.0) / 255.0 * f
            v[2] = (l[2] + 128.0) / 255.0 * f
        } else {
            for (k in 0 until 3) v[k] = xyz[k] / MAX_ENCODEABLE_XYZ
        }
        for (i in stages.indices) stages[i].run(v)
        return v.copyOf(outputs)
    }

    /**
     * The colour lookup table of [grid] points along each input, [outputs] 16-bit values a
     * node, first input slowest, interpolated as lcms2 interpolates every table an ICC
     * profile holds, even in its floating-point pipeline (EvaluateCLUTfloatIn16): the inputs
     * rounded to 16 bits, then in fixed point linear in one dimension, bilinear in two,
     * tetrahedral in three, and in more, linear between two tables of one dimension fewer
     * along the first. With [trilinear], a table of three inputs is trilinear instead, as
     * lcms2 reads a table indexed by Lab (ChangeInterpolationToTrilinear).
     */
    private class Clut(
        private val grid: IntArray,
        private val outputs: Int,
        private val table: ShortArray,
        private val trilinear: Boolean,
    ) : Stage {
        private val inputs = grid.size

        /** The stride of each input in the table, the last input fastest (lcms2's opta, reversed). */
        private val stride = IntArray(inputs).also {
            var s = outputs
            for (k in inputs - 1 downTo 0) {
                it[k] = s
                s *= grid[k]
            }
        }
        private val input = IntArray(inputs)
        private val result = IntArray(outputs)

        /** For each input ahead of the last three, the second of the two results it lies between. */
        private val second = Array(maxOf(inputs - 3, 0)) { IntArray(outputs) }

        override fun run(v: DoubleArray) {
            for (k in 0 until inputs) input[k] = quickSaturateWord(v[k] * 65535.0)
            eval(0, 0, result)
            for (o in 0 until outputs) v[o] = result[o] / 65535.0
        }

        private fun node(at: Int): Int = table[at].toInt() and 0xFFFF

        /** Input [k] along its side of the grid, the cell above the 16 bits of the place in it. */
        private fun position(k: Int): Int = toFixedDomain(input[k] * (grid[k] - 1))

        /** The step to the next node along input [k], or none from the last one. */
        private fun step(k: Int): Int = if (input[k] == 0xFFFF) 0 else stride[k]

        /**
         * TetrahedralInterp16 over the three inputs from [first], or, with [exact] off, the
         * three-dimensional step of Eval4Inputs, which rounds its sum another way. The colour
         * lies on a path of three edges from the cell's origin to its far corner, along the
         * input with the largest rest first.
         */
        private fun tetrahedral(first: Int, base: Int, out: IntArray, exact: Boolean) {
            val fx = position(first)
            val fy = position(first + 1)
            val fz = position(first + 2)
            val rx = fx and 0xFFFF
            val ry = fy and 0xFFFF
            val rz = fz and 0xFFFF
            val x = step(first)
            val y = step(first + 1)
            val z = step(first + 2)
            val p0 = base + stride[first] * (fx shr 16) + stride[first + 1] * (fy shr 16) + stride[first + 2] * (fz shr 16)
            val p3 = p0 + x + y + z
            val p1: Int
            val p2: Int
            val r1: Int
            val r2: Int
            val r3: Int
            if (rx >= ry) {
                if (ry >= rz) {
                    p1 = p0 + x; p2 = p1 + y; r1 = rx; r2 = ry; r3 = rz
                } else if (rx >= rz) {
                    p1 = p0 + x; p2 = p1 + z; r1 = rx; r2 = rz; r3 = ry
                } else {
                    p1 = p0 + z; p2 = p1 + x; r1 = rz; r2 = rx; r3 = ry
                }
            } else if (rx >= rz) {
                p1 = p0 + y; p2 = p1 + x; r1 = ry; r2 = rx; r3 = rz
            } else if (ry >= rz) {
                p1 = p0 + y; p2 = p1 + z; r1 = ry; r2 = rz; r3 = rx
            } else {
                p1 = p0 + z; p2 = p1 + y; r1 = rz; r2 = ry; r3 = rx
            }
            for (o in 0 until outputs) {
                val c0 = node(p0 + o)
                val c1 = node(p1 + o)
                val c2 = node(p2 + o)
                val rest = (c1 - c0) * r1 + (c2 - c1) * r2 + (node(p3 + o) - c2) * r3
                out[o] = if (exact) {
                    val t = rest + 0x8001
                    (c0 + ((t + (t shr 16)) shr 16)) and 0xFFFF
                } else {
                    (c0 + ((toFixedDomain(rest) + 0x8000) shr 16)) and 0xFFFF
                }
            }
        }

        /**
         * TrilinearInterp16: along the first input at the four corners of the cell's other
         * two, then along the second, then the third, each step rounded to 16 bits.
         */
        private fun trilinear(out: IntArray) {
            val fx = position(0)
            val fy = position(1)
            val fz = position(2)
            val rx = fx and 0xFFFF
            val ry = fy and 0xFFFF
            val rz = fz and 0xFFFF
            val x = step(0)
            val y = step(1)
            val z = step(2)
            val origin = stride[0] * (fx shr 16) + stride[1] * (fy shr 16) + stride[2] * (fz shr 16)
            for (o in 0 until outputs) {
                val p = origin + o
                val dx00 = lerp(rx, node(p), node(p + x))
                val dx01 = lerp(rx, node(p + z), node(p + x + z))
                val dx10 = lerp(rx, node(p + y), node(p + x + y))
                val dx11 = lerp(rx, node(p + y + z), node(p + x + y + z))
                out[o] = lerp(rz, lerp(ry, dx00, dx10), lerp(ry, dx01, dx11))
            }
        }

        private fun eval(first: Int, base: Int, out: IntArray) {
            when (inputs - first) {
                1 -> {
                    // LinLerp1D and Eval1Input
                    val f = position(first)
                    val k0 = base + (f shr 16) * stride[first]
                    val k1 = k0 + step(first)
                    for (o in 0 until outputs) out[o] = lerp(f and 0xFFFF, node(k0 + o), node(k1 + o))
                }
                2 -> {
                    // BilinearInterp16
                    val fx = position(first)
                    val fy = position(first + 1)
                    val rx = fx and 0xFFFF
                    val ry = fy and 0xFFFF
                    val x = step(first)
                    val y = step(first + 1)
                    val origin = base + stride[first] * (fx shr 16) + stride[first + 1] * (fy shr 16)
                    for (o in 0 until outputs) {
                        val p = origin + o
                        out[o] = lerp(ry, lerp(rx, node(p), node(p + x)), lerp(rx, node(p + y), node(p + x + y)))
                    }
                }
                3 -> if (trilinear && first == 0) trilinear(out) else tetrahedral(first, base, out, exact = first == 0)
                else -> {
                    // Eval4Inputs and up: linear along the first input between two tables.
                    val f = position(first)
                    val k0 = base + stride[first] * (f shr 16)
                    val upper = second[first]
                    eval(first + 1, k0, out)
                    eval(first + 1, k0 + step(first), upper)
                    for (o in 0 until outputs) out[o] = lerp(f and 0xFFFF, out[o], upper[o])
                }
            }
        }
    }

    companion object {
        /** The largest XYZ the PCS encodes, 1 + 32767/32768, which lcms2's pipelines scale XYZ by. */
        private const val MAX_ENCODEABLE_XYZ = 1.0 + 32767.0 / 32768.0

        /** cmsintrp.c's 16.16 fixed point: a cell index times the grid's domain, spread over 0x10000 a cell. */
        private fun toFixedDomain(a: Int) = a + (a + 0x7FFF) / 0xFFFF

        /** LinearInterp: [l] to [h] at [a] of 0x10000. */
        private fun lerp(a: Int, l: Int, h: Int) = ((((h - l) * a + 0x8000) shr 16) + l) and 0xFFFF

        /** _cmsQuickSaturateWord: [d] rounded to 16 bits, its fraction first rounded to 16 bits as lcms2's magic-number floor does. */
        fun quickSaturateWord(d: Double): Int {
            val v = d + 0.5
            if (v <= 0.0) return 0
            if (v >= 65535.0) return 0xFFFF
            return (kotlin.math.round(v * 65536.0) / 65536.0).toInt()
        }

        private fun curves(curves: List<IccCurve>): Stage {
            val all = curves.toTypedArray()
            return Stage { v -> for (k in all.indices) v[k] = all[k].eval(v[k]) }
        }

        /** A 3 by 3 matrix and an offset, applied to the values from 0 to 1. */
        private fun matrix(m: DoubleArray, offset: DoubleArray) = Stage { v ->
            ColorMath.apply(m, v, v)
            for (r in 0 until 3) v[r] += offset[r]
        }

        /** The A2B tag [signature] of [profile], or null when it is absent, damaged or not device to PCS. */
        fun read(profile: IccProfile, signature: String): IccLut? = parse(profile, signature, toPcs = true)

        /** The B2A tag [signature] of [profile], or null when it is absent, damaged or not PCS to device. */
        fun readOutput(profile: IccProfile, signature: String): IccLut? = parse(profile, signature, toPcs = false)

        /**
         * A table of [profile] of lut8Type, lut16Type, or, as [toPcs] asks, lutAToBType or lutBToAType.
         * Its device side has the channels of the profile's colour space and its PCS side three.
         */
        private fun parse(profile: IccProfile, signature: String, toPcs: Boolean): IccLut? {
            val (at, size) = profile.tag(signature) ?: return null
            val d = profile.bytes()
            val end = at + size
            if (size < 32) return null
            fun u8(i: Int) = d[i].toInt() and 0xFF
            fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
            fun s15f16(i: Int) = (((u16(i) shl 16) or u16(i + 2))).toDouble() / 65536.0
            fun u32(i: Int) = ((u16(i).toLong() shl 16) or u16(i + 2).toLong())
            val type = CharArray(4) { u8(at + it).toChar() }.concatToString()
            val lab = profile.pcs == "Lab "
            val device = when (profile.colorSpace) {
                "GRAY" -> 1
                "RGB ", "Lab ", "XYZ ", "YCbr", "HSV ", "HLS ", "Yxy ", "Luv ", "CMY " -> 3
                "CMYK" -> 4
                else -> profile.colorSpace.takeIf { it.endsWith("CLR") }?.substring(0, 1)?.toIntOrNull(16) ?: return null
            }
            val expectedInputs = if (toPcs) device else 3
            val expectedOutputs = if (toPcs) 3 else device
            // lcms2 interpolates a table indexed by Lab, the PCS of a B2A table, trilinearly (_cmsReadOutputLUT).
            val trilinear = lab && !toPcs
            return when (type) {
                "mft1", "mft2" -> {
                    val sixteen = type == "mft2"
                    // The matrix ends at byte 48, and the lengths of the tables of a lut16Type follow it.
                    if (size < if (sixteen) 52 else 48) return null
                    val inputs = u8(at + 8)
                    val outputs = u8(at + 9)
                    val grid = u8(at + 10)
                    // No grid points means no table, which only a space of as many channels on both sides can do without.
                    if (inputs != expectedInputs || outputs != expectedOutputs || grid == 1 || (grid == 0 && inputs != outputs)) return null
                    val e = DoubleArray(9) { s15f16(at + 12 + 4 * it) }
                    val inEntries = if (sixteen) u16(at + 48) else 256
                    val outEntries = if (sixteen) u16(at + 50) else 256
                    // Type_LUT16_Read's bounds.
                    if (inEntries < 2 || outEntries < 2 || inEntries > 0x7FFF || outEntries > 0x7FFF) return null
                    var p = at + if (sixteen) 52 else 48
                    val width = if (sixteen) 2 else 1
                    fun value(i: Int): Int = if (sixteen) u16(i) else u8(i) * 257
                    var nodes = 1L
                    // Fifteen inputs of 255 points pass a Long, so stop at what a tag could hold.
                    repeat(inputs) {
                        nodes *= grid
                        if (nodes > Int.MAX_VALUE) return null
                    }
                    val need = (inputs.toLong() * inEntries + nodes * outputs + outputs.toLong() * outEntries) * width
                    if (need > end - p) return null
                    val stages = ArrayList<Stage>()
                    // lcms2 applies the matrix of a three-input table that is not the identity (Type_LUT16_Read).
                    val identity = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
                    if (inputs == 3 && !e.contentEquals(identity)) stages += matrix(e, DoubleArray(3))
                    val inCurves = List(inputs) { k -> IccCurve.Table(IntArray(inEntries) { value(p + (k * inEntries + it) * width) }) }
                    p += inputs * inEntries * width
                    val table = ShortArray((nodes * outputs).toInt()) { value(p + it * width).toShort() }
                    p += (nodes * outputs).toInt() * width
                    val outCurves = List(outputs) { k -> IccCurve.Table(IntArray(outEntries) { value(p + (k * outEntries + it) * width) }) }
                    stages += curves(inCurves)
                    if (grid > 0) stages += Clut(IntArray(inputs) { grid }, outputs, table, trilinear)
                    stages += curves(outCurves)
                    IccLut(inputs, outputs, stages.toTypedArray(), lab, legacyLab = lab && sixteen)
                }
                "mAB ", "mBA " -> {
                    if ((type == "mAB ") != toPcs) return null
                    val inputs = u8(at + 8)
                    val outputs = u8(at + 9)
                    if (inputs != expectedInputs || outputs != expectedOutputs) return null
                    val offB = u32(at + 12)
                    val offMatrix = u32(at + 16)
                    val offM = u32(at + 20)
                    val offClut = u32(at + 24)
                    val offA = u32(at + 28)
                    // Every element lies inside the tag, so an offset past its end is damage.
                    if (listOf(offB, offMatrix, offM, offClut, offA).any { it > size }) return null
                    fun curveSet(offset: Long, n: Int): List<IccCurve>? {
                        var p = at + offset.toInt()
                        return List(n) {
                            val (curve, next) = profile.curveAt(p, end) ?: return null
                            p = next
                            curve
                        }
                    }
                    // The A curves sit on the device side, the B curves on the PCS side, and the matrix
                    // with its M curves between the B curves and the table, whichever way the tag goes.
                    val pcsSide = 3
                    val curvesA = if (offA != 0L) curves(curveSet(offA, device) ?: return null) else null
                    val table = if (offClut != 0L) {
                        val c = at + offClut.toInt()
                        if (c + 20 > end) return null
                        val grid = IntArray(inputs) { u8(c + it) }
                        if (grid.any { it < 2 }) return null
                        val precision = u8(c + 16)
                        if (precision != 1 && precision != 2) return null
                        var nodes = 1L
                        for (g in grid) {
                            nodes *= g
                            if (nodes > Int.MAX_VALUE) return null
                        }
                        if (nodes * outputs * precision > end - c - 20) return null
                        val samples = ShortArray((nodes * outputs).toInt()) {
                            (if (precision == 2) u16(c + 20 + 2 * it) else u8(c + 20 + it) * 257).toShort()
                        }
                        Clut(grid, outputs, samples, trilinear)
                    } else if (inputs != outputs) {
                        return null
                    } else {
                        null
                    }
                    val curvesM = if (offM != 0L) curves(curveSet(offM, pcsSide) ?: return null) else null
                    val matrixStage = if (offMatrix != 0L) {
                        val m = at + offMatrix.toInt()
                        if (m + 48 > end) return null
                        matrix(DoubleArray(9) { s15f16(m + 4 * it) }, DoubleArray(3) { s15f16(m + 36 + 4 * it) })
                    } else {
                        null
                    }
                    if (offB == 0L) return null
                    val curvesB = curves(curveSet(offB, pcsSide) ?: return null)
                    // ICC.1 10.12 and 10.13: A, CLUT, M, matrix, B to the PCS, and the reverse from it.
                    val order = listOf(curvesA, table, curvesM, matrixStage, curvesB)
                    val stages = (if (toPcs) order else order.reversed()).filterNotNull()
                    IccLut(inputs, outputs, stages.toTypedArray(), lab, legacyLab = false)
                }
                else -> null
            }
        }
    }
}
