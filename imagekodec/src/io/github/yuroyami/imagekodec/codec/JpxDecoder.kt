package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.internal.DecodeCancelled
import io.github.yuroyami.imagekodec.internal.cancellable
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.JpxColorSpecification
import io.github.yuroyami.imagekodec.JpxComponents
import io.github.yuroyami.imagekodec.KiteBitmap16
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.codec.Jp2Headers.Reader as R
import io.github.yuroyami.imagekodec.codec.Jp2Headers.Coding as Cod
import io.github.yuroyami.imagekodec.codec.Jp2Headers.Poc
import io.github.yuroyami.imagekodec.codec.Jp2Headers.Quant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * A pure-Kotlin JPEG 2000 decoder (ITU-T T.800), taking either JP2 container
 * boxes or a raw codestream, all of Part 1. Produces an 8-bpc Gray or RGB
 * raster plus an optional alpha plane from a `cdef` opacity channel.
 *
 * Handled: SIZ/COD/QCD with COC/QCC overrides, multiple tiles and tile-parts,
 * LRCP/RLCP/RPCL/PCRL/CPRL progressions and POC progression order changes, general
 * precincts, tag trees, multi-layer tier-2 packet headers (with SOP/EPH), in the
 * bitstream or packed into PPM or PPT segments, EBCOT tier-1 with every Part 1
 * code-block style (selective arithmetic coding bypass, context reset, termination
 * on each pass, vertically causal contexts, segmentation symbols), RGN regions of
 * interest by the Maxshift method, reversible 5/3 and irreversible 9/7 inverse DWT,
 * RCT and ICT multiple-component transforms, DC level shift, component subsampling
 * by nearest upsample, and bit depths up to 16. The high-throughput block coder of Part 15
 * (HTJ2K, ITU-T T.814) decodes too, one HT set a code-block, beside or in place of EBCOT.
 *
 * Not handled: HT code-blocks mixed with EBCOT ones in one tile-component, HT code-blocks of more
 * than one HT set, and the Part 2 extensions. `ImageKodec.probe` names them, so a caller can find
 * out without attempting a decode.
 */
public object JpxDecoder {

    public class Result(
        public val width: Int,
        public val height: Int,
        public val colorSpace: String,
        /** Interleaved 8-bpc samples: 1 (gray) or 3 (RGB) per pixel. */
        public val pixelBytes: ByteArray,
        /** 8-bit opacity plane ([width]x[height]) from a cdef channel, or null. */
        public val alpha: ByteArray?,
    )

    /**
     * Decode [data] at full size, or null when it is damaged or uses a feature this decoder lacks.
     *
     * [cancellationCheck], when given, runs before each tile and each code block and may throw to
     * stop a decode whose result no longer matters; what it throws comes out of this call as it is.
     */
    public fun decode(data: ByteArray, cancellationCheck: (() -> Unit)? = null): Result? =
        cancellable(cancellationCheck) { cancel -> orNull { decodeOrThrow(data, 0, cancel) } }

    /** [block], or null for any failure but a cancellation, which goes on to the caller. */
    private inline fun <T> orNull(block: () -> T): T? = try {
        block()
    } catch (e: DecodeCancelled) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /**
     * Decode [data] with each side divided by [reduction], rounded up: 1, 2, 4 or 8. The decoder
     * drops the finest wavelet levels, as OpenJPEG's reduce option does, so the full-size samples
     * never exist. Each output sample is the low-pass value at every [reduction]-th sample of the
     * image, not the mean of a block. When a component has fewer levels than that, the decoder
     * drops the levels it has and averages blocks of the result for the rest. [cancellationCheck]
     * runs as for the full decode.
     *
     * @throws IllegalArgumentException if [reduction] is not 1, 2, 4 or 8
     */
    @Throws(IllegalArgumentException::class)
    public fun decode(data: ByteArray, reduction: Int, cancellationCheck: (() -> Unit)? = null): Result? {
        require(reduction == 1 || reduction == 2 || reduction == 4 || reduction == 8) {
            "reduction must be 1, 2, 4 or 8, was $reduction"
        }
        return cancellable(cancellationCheck) { cancel -> orNull { decodeOrThrow(data, reduction.countTrailingZeroBits(), cancel) } }
    }

    /**
     * The decode with no catch at all: a damaged codestream or a missing feature throws
     * [ImageDecodeException], and anything else is a fault that escapes, so a test can tell the two
     * apart where [decode] returns null and the facade reports a decode error for both (#102).
     */
    internal fun decodeChecked(data: ByteArray, reduction: Int): Result = decodeOrThrow(data, reduction.countTrailingZeroBits())

    /** Preserve diagnostic failures for the facade without changing the nullable public API. */
    internal fun decodeForFacade(data: ByteArray, reduction: Int, cancel: (() -> Unit)? = null): Result = try {
        decodeOrThrow(data, reduction.countTrailingZeroBits(), cancel)
    } catch (e: ImageDecodeException) {
        throw e
    } catch (e: Exception) {
        throw ImageDecodeException("JPEG 2000: ${e.message ?: "malformed codestream"}", e)
    }

    /** True when [data] looks like a JP2 container or a raw J2K codestream. */
    public fun isJpx(data: ByteArray): Boolean {
        if (data.size < 4) return false
        if ((data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0x4F) return true // SOC
        return data.size >= 12 && u32(data, 0) == 12L && u32(data, 4) == 0x6A502020L
    }

    private fun u32(d: ByteArray, p: Int): Long =
        ((d[p].toLong() and 0xFF) shl 24) or ((d[p + 1].toLong() and 0xFF) shl 16) or
            ((d[p + 2].toLong() and 0xFF) shl 8) or (d[p + 3].toLong() and 0xFF)

    // ---- JP2 container ------------------------------------------------------

    private class Jp2Info(
        val codestream: ByteArray,
        /** What the JP2 header says the components mean; none of it for a raw codestream. */
        val boxes: Jp2Color.Boxes,
    )

    private fun parseContainer(data: ByteArray): Jp2Info {
        val boxes = Jp2Color.parse(data) ?: throw ImageDecodeException("JPEG 2000: no jp2c codestream box")
        return Jp2Info(data.copyOfRange(boxes.codestreamStart, boxes.codestreamEnd), boxes)
    }

    // ---- codestream headers --------------------------------------------------

    private class Siz(
        val xsiz: Int, val ysiz: Int, val xosiz: Int, val yosiz: Int,
        /** The nominal tile size alone may pass an Int: a tile is clipped to the image (B.3). */
        val xtsiz: Long, val ytsiz: Long, val xtosiz: Int, val ytosiz: Int,
        val grid: Jp2TileGrid,
        val comps: Int, val prec: IntArray, val signed: BooleanArray,
        val dx: IntArray, val dy: IntArray,
    ) {
        val tilesW: Int get() = grid.width
        val tilesH: Int get() = grid.height
    }

    // ---- geometry helpers -----------------------------------------------------

    private fun ceilDiv(a: Int, b: Int): Int = ((a.toLong() + b - 1) / b).toInt()
    private fun ceilShift(a: Int, s: Int): Int = ((a.toLong() + (1L shl s) - 1) shr s).toInt()

    /**
     * Line [k] of a grid of cells 2^[exp] samples wide, on a grid 2^[shift] times coarser. The line that
     * ends the last cell may lie past an Int, where no sample does, so it stops there.
     */
    private fun gridLine(k: Int, exp: Int, shift: Int = 0): Int =
        ((k.toLong() shl exp) shr shift).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    // ---- tag tree -------------------------------------------------------------

    private class TagTree(val w: Int, val h: Int) {
        private val levels: Int
        private val low: IntArray
        private val known: BooleanArray
        private val offs: IntArray
        private val widths: IntArray

        init {
            var lw = w; var lh = h
            val ws = ArrayList<Int>(); val hs = ArrayList<Int>()
            while (true) {
                ws.add(lw); hs.add(lh)
                if (lw == 1 && lh == 1) break
                lw = ceilDiv(lw, 2); lh = ceilDiv(lh, 2)
            }
            levels = ws.size
            widths = ws.toIntArray()
            offs = IntArray(levels)
            var total = 0
            for (l in 0 until levels) { offs[l] = total; total += widths[l] * hs[l] }
            low = IntArray(total)
            known = BooleanArray(total)
        }

        private fun idx(l: Int, x: Int, y: Int) = offs[l] + y * widths[l] + x

        /**
         * The standard tag-tree query (B.10.2): decode bits until it is known
         * whether value(x,y) < [threshold]; true when it is. Node values are
         * lower bounds refined by 0-bits and pinned by a 1-bit.
         */
        fun decode(bio: Bio, x: Int, y: Int, threshold: Int): Boolean {
            var bound = 0
            for (l in levels - 1 downTo 0) {
                val i = idx(l, x shr l, y shr l)
                if (low[i] < bound) low[i] = bound
                while (!known[i] && low[i] < threshold) {
                    if (bio.bit() == 1) known[i] = true else low[i]++
                }
                if (!known[i]) return false // value >= threshold
                bound = low[i]
            }
            return true // leaf value = low[leaf] < threshold
        }

        /**
         * Decode until the leaf's exact value is known (zero-bitplane trees). Returns -1 when the
         * data ends first, because the zero bits past the end never finish a value, or when the
         * value passes any real bit depth.
         */
        fun decodeValue(bio: Bio, x: Int, y: Int): Int {
            var t = 1
            while (!decode(bio, x, y, t)) {
                if (bio.exhausted || t >= MAX_ZERO_BITPLANES) return -1
                t++
            }
            return low[idx(0, x, y)]
        }
    }

    // ---- packet-header bit reader (B.10.1 bit-stuffing) -----------------------

    private class Bio(val d: ByteArray, var pos: Int, val end: Int) {
        private var buf = 0
        private var ct = 0
        private var lastFF = false

        /** True once a read went past [end]: every later bit is a 0 that the data never held. */
        var exhausted = false

        fun bit(): Int {
            if (ct == 0) {
                if (pos >= end) { buf = 0; ct = if (lastFF) 7 else 8; lastFF = false; exhausted = true }
                else {
                    buf = d[pos++].toInt() and 0xFF
                    ct = if (lastFF) 7 else 8
                    lastFF = buf == 0xFF
                }
            }
            ct--
            return (buf shr ct) and 1
        }

        fun bits(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bit() }; return v }

        /** Byte-align at the end of a packet header (consume the stuffed bit). */
        fun align() {
            ct = 0
            if (lastFF) { if (pos < end) pos++; lastFF = false }
        }
    }

    // ---- code-block / precinct / band model -----------------------------------

    /**
     * One codeword segment of a code-block (T.800 D.4.1): the passes that one run of the MQ
     * coder, or of the raw bits of the bypass mode, codes, and the bytes of every layer that
     * added to it.
     */
    private class Segment(val maxPasses: Int) {
        var passes = 0
        val chunks = ArrayList<ByteArray>()

        fun bytes(): ByteArray {
            if (chunks.size == 1) return chunks[0]
            val out = ByteArray(chunks.sumOf { it.size })
            var o = 0
            for (c in chunks) { c.copyInto(out, o); o += c.size }
            return out
        }
    }

    private class CodeBlock(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        var included = false
        var zeroBitplanes = 0
        var lBlock = 3
        val segments = ArrayList<Segment>()

        /**
         * Opens the next segment with as many passes as [style] lets it hold, as OpenJPEG's
         * `opj_t2_init_seg` sizes it: for the HT block coder, one, then two; one with termination on each pass; with the bypass, the
         * ten passes of the first four bitplanes, then the two raw passes and the one MQ pass
         * of each later plane in turn; otherwise all of them.
         */
        fun newSegment(style: Int): Segment {
            val previous = segments.lastOrNull()?.maxPasses
            val max = when {
                // An HT set (T.814): the cleanup pass alone, then SigProp and MagRef together.
                style and Jp2Headers.STYLE_HT != 0 -> if (previous == null) 1 else 2
                style and Jp2Headers.STYLE_TERMALL != 0 -> 1
                style and Jp2Headers.STYLE_BYPASS != 0 -> when (previous) {
                    null -> 10
                    1, 10 -> 2
                    else -> 1
                }
                else -> MAX_SEGMENT_PASSES
            }
            return Segment(max).also { segments += it }
        }
    }

    private class Precinct(val cbW: Int, val cbH: Int, val blocks: List<CodeBlock?>) {
        val inclTree = TagTree(max(1, cbW), max(1, cbH))
        val zeroTree = TagTree(max(1, cbW), max(1, cbH))
    }

    private class Band(
        val orient: Int, // 0=LL 1=HL 2=LH 3=HH
        val x0: Int, val y0: Int, val x1: Int, val y1: Int,
        val precincts: List<Precinct>,
        val stepExp: Int, val stepMant: Int, val guardBits: Int,
        /** False for a band of a level that a reduced decode drops: it keeps no coefficients. */
        keep: Boolean,
    ) {
        var coeffs = if (keep) IntArray(max(0, (x1 - x0)) * max(0, (y1 - y0))) else IntArray(0)
    }

    private class Resolution(
        val r: Int,
        val x0: Int, val y0: Int, val x1: Int, val y1: Int,
        val numPw: Int, val numPh: Int,
        val bands: List<Band>,
    )

    private class TileComp(
        val comp: Int,
        val x0: Int, val y0: Int, val x1: Int, val y1: Int,
        val cod: Jp2Headers.ComponentCoding,
        val resolutions: List<Resolution>,
        /** The RGN segment's Maxshift for this component and tile, 0 without one. */
        val roiShift: Int,
    )

    // ---- main decode -----------------------------------------------------------

    /** The decode with the [levels] finest wavelet levels dropped, as far as every component has them. */
    private fun decodeOrThrow(data: ByteArray, levels: Int, cancel: (() -> Unit)? = null): Result {
        val rec = reconstruct(data, levels, cancel)
        val out = assemble(rec, wide = false).result()
        return if (rec.drop < levels) out.averaged(1 shl (levels - rec.drop)) else out
    }

    /**
     * The decode at full precision for `ImageKodec.decode16`: every component sample at 16 bits,
     * in the channels the color stage gives, gray or RGB, then the opacity channel when there is
     * one. A damaged codestream or a missing feature throws [ImageDecodeException], as for the facade.
     */
    internal fun decode16ForFacade(data: ByteArray, cancel: (() -> Unit)? = null): KiteBitmap16 = try {
        assemble(reconstruct(data, 0, cancel), wide = true).wide()
    } catch (e: ImageDecodeException) {
        throw e
    } catch (e: Exception) {
        throw ImageDecodeException("JPEG 2000: ${e.message ?: "malformed codestream"}", e)
    }

    /**
     * The components of [data] as the codestream stores them, for `ImageKodec.decodeJpxComponents`:
     * after the inverse wavelet, the component transform and the DC level shift, sampled onto the
     * image grid and narrowed to 8 bits as the colour stage narrows them, and before the JP2
     * palette, channel definitions and colour space. A damaged codestream or a missing feature
     * throws [ImageDecodeException], as for the facade; the colour boxes are reported, not applied,
     * so one this decoder cannot apply is no reason to refuse the samples.
     */
    internal fun decodeComponents(data: ByteArray, reduction: Int, cancel: (() -> Unit)? = null): JpxComponents = try {
        val levels = reduction.countTrailingZeroBits()
        val rec = reconstruct(data, levels, cancel)
        val grid = PlaneGrid(rec)
        val n = grid.components
        val w = grid.width
        val h = grid.height
        val samples = ByteArray(w * h * n)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until n) {
            samples[(y * w + x) * n + c] = to8(grid.sample(c, x, y), grid.precision(c)).toByte()
        }
        val colors = rec.jp2.boxes.colors
        val spec = colors.firstOrNull()?.let { JpxColorSpecification(it.method, it.enumerated, it.icc) }
        val depths = IntArray(n) { rec.s.prec[it] }
        val f = 1 shl (levels - rec.drop)
        if (f == 1) {
            JpxComponents(w, h, n, samples, depths, spec)
        } else {
            // Levels a component does not have are averaged away, as [Result.averaged] does.
            val ow = ceilDiv(w, f)
            val oh = ceilDiv(h, f)
            val out = ByteArray(ow * oh * n)
            for (oy in 0 until oh) for (ox in 0 until ow) for (c in 0 until n) {
                var sum = 0
                var count = 0
                for (y in oy * f until min((oy + 1) * f, h)) for (x in ox * f until min((ox + 1) * f, w)) {
                    sum += samples[(y * w + x) * n + c].toInt() and 0xFF
                    count++
                }
                out[(oy * ow + ox) * n + c] = ((sum + count / 2) / count).toByte()
            }
            JpxComponents(ow, oh, n, out, depths, spec)
        }
    } catch (e: ImageDecodeException) {
        throw e
    } catch (e: Exception) {
        throw ImageDecodeException("JPEG 2000: ${e.message ?: "malformed codestream"}", e)
    }

    /** Whether every component of [data] has the wavelet levels [reduction] drops, so no block is averaged. */
    internal fun reducesExactly(data: ByteArray, reduction: Int): Boolean {
        val levels = reduction.countTrailingZeroBits()
        return reconstruct(data, levels).drop == levels
    }

    /**
     * [components] through the colour stage of [data]'s JP2 header, as [decode] runs it on the
     * components it reconstructs: for a test that holds the two to each other. Exact for 8-bit
     * components, which the narrowing to 8 bits keeps as they are.
     */
    internal fun colorStage(data: ByteArray, components: JpxComponents): Result {
        val boxes = Jp2Color.parse(data) ?: throw ImageDecodeException("JPEG 2000: no jp2c codestream box")
        val grid = object : Grid {
            override val components: Int get() = components.componentCount
            override val width: Int get() = components.width
            override val height: Int get() = components.height
            override fun precision(c: Int): Int = 8
            override fun sample(c: Int, x: Int, y: Int): Int = components[x, y, c]
        }
        return assemble(grid, boxes, wide = false).result()
    }

    /** The component planes of a decode and what the color stage needs to lay them out. */
    private class Reconstruction(
        val s: Siz, val jp2: Jp2Info,
        val planes: Array<IntArray>, val planeW: IntArray, val planeH: IntArray,
        /** Where each plane starts on its component's grid, with [drop] levels dropped. */
        val planeX0: IntArray, val planeY0: IntArray,
        /** The output size with [drop] levels dropped. */
        val width: Int, val height: Int, val drop: Int,
    )

    /**
     * Tier-2, tier-1, the inverse wavelet and the component transform of every tile, into one plane per component.
     * [cancel] runs before each tile and each code block (#123).
     */
    private fun reconstruct(data: ByteArray, levels: Int, cancel: (() -> Unit)? = null): Reconstruction {
        val jp2 = parseContainer(data)
        val cs = jp2.codestream
        val r = R(cs, 0)
        if (r.u16() != 0xFF4F) r.fail("missing SOC marker")

        var siz: Siz? = null
        var mainCod: Cod? = null
        val mainCoc = HashMap<Int, Jp2Headers.ComponentCoding>()
        var mainQcd: Quant? = null
        val mainQcc = HashMap<Int, Quant>()
        val tileBodies = HashMap<Int, ArrayList<ByteArray>>()
        val tileCod = HashMap<Int, Cod>()
        val tileCoc = HashMap<Int, HashMap<Int, Jp2Headers.ComponentCoding>>()
        val tileQcd = HashMap<Int, Quant>()
        val tileQcc = HashMap<Int, HashMap<Int, Quant>>()
        val mainRoi = HashMap<Int, Int>()
        val tileRoi = HashMap<Int, HashMap<Int, Int>>()
        var mainPoc: List<Poc>? = null
        val tilePoc = HashMap<Int, List<Poc>>()
        val ppm = HashMap<Int, ByteArray>()
        val ppt = HashMap<Int, HashMap<Int, ByteArray>>()
        // The tile of each tile-part in codestream order, which PPM's chunks follow.
        val partTiles = ArrayList<Int>()

        var inTile = -1
        var tileEnd = 0L

        while (r.pos <= cs.size - 2) {
            val markerAt = r.pos
            val marker = r.u16()
            if (marker == 0xFFD9) break
            if (marker == 0xFF93) {
                if (inTile < 0) r.fail("SOD before SOT")
                if (r.pos > tileEnd) r.fail("SOD crosses the SOT tile-part length")
                val bodyEnd = minOf(tileEnd, cs.size.toLong()).toInt()
                tileBodies.getOrPut(inTile) { ArrayList() }.add(cs.copyOfRange(r.pos, bodyEnd))
                r.pos = bodyEnd
                inTile = -1
                continue
            }
            if (marker in 0xFF30..0xFF3F) continue
            if (marker < 0xFF00) r.fail("invalid marker 0x${marker.toString(16)}")

            r.context = Jp2Headers.markerName(marker)
            val len = r.u16()
            if (len < 2) r.fail("invalid segment length $len")
            val segmentEnd = r.pos.toLong() + len - 2
            if (segmentEnd > cs.size) r.fail("header cut off (segment length $len)")
            if (inTile >= 0 && segmentEnd > tileEnd) r.fail("header crosses the SOT tile-part length")
            // OpenJPEG bounds each marker reader by its payload length. A short
            // header must not read plausible fields from the following marker.
            r.end = segmentEnd.toInt()
            when (marker) {
                0xFF51 -> {
                    r.u16()
                    val xsiz = r.u32long(); val ysiz = r.u32long()
                    val xo = r.u32long(); val yo = r.u32long()
                    val xt = r.u32long(); val yt = r.u32long()
                    val xto = r.u32long(); val yto = r.u32long()
                    val nc = r.u16()
                    if (nc <= 0) r.fail("invalid component count $nc")
                    if (nc > 16) r.unsupported("with $nc components (1 to 16 are decodable)")
                    val prec = IntArray(nc); val signed = BooleanArray(nc)
                    val dx = IntArray(nc); val dy = IntArray(nc)
                    for (c in 0 until nc) {
                        val sample = r.u8()
                        prec[c] = (sample and 0x7F) + 1
                        signed[c] = sample and 0x80 != 0
                        dx[c] = r.u8(); dy[c] = r.u8()
                        if (prec[c] > 16) r.unsupported("with ${prec[c]}-bit samples (16-bit maximum)")
                        if (dx[c] == 0 || dy[c] == 0) r.fail("component $c has a zero subsampling factor")
                    }
                    val grid = Jp2TileGrid(xsiz, ysiz, xo, yo, xt, yt, xto, yto)
                    Jp2Limits.areaRefusal(xsiz, ysiz)?.let { throw UnsupportedImageException("$it at byte ${r.pos}") }
                    // The grid puts both origins at or before the end of the image, so they fit an Int as well.
                    siz = Siz(
                        xsiz.toInt(), ysiz.toInt(), xo.toInt(), yo.toInt(), xt, yt, xto.toInt(), yto.toInt(),
                        grid, nc, prec, signed, dx, dy,
                    )
                }
                0xFF50 -> Jp2Headers.readCap(r)
                0xFF59 -> Jp2Headers.readCpf(r)
                0xFF52 -> {
                    val cod = Jp2Headers.readCod(r)
                    if (inTile >= 0) tileCod[inTile] = cod else mainCod = cod
                }
                0xFF53 -> {
                    val nComps = siz?.comps ?: r.fail("before SIZ")
                    val c = Jp2Headers.component(r, nComps)
                    val coc = Jp2Headers.readCoc(r)
                    if (inTile >= 0) tileCoc.getOrPut(inTile) { HashMap() }[c] = coc else mainCoc[c] = coc
                }
                0xFF5C -> {
                    val q = Jp2Headers.readQuant(r, r.end)
                    if (inTile >= 0) tileQcd[inTile] = q else mainQcd = q
                }
                0xFF5D -> {
                    val nComps = siz?.comps ?: r.fail("before SIZ")
                    val c = Jp2Headers.component(r, nComps)
                    val q = Jp2Headers.readQuant(r, r.end)
                    if (inTile >= 0) tileQcc.getOrPut(inTile) { HashMap() }[c] = q else mainQcc[c] = q
                }
                0xFF5E -> {
                    val (c, shift) = Jp2Headers.readRgn(r, siz?.comps ?: r.fail("before SIZ"))
                    if (inTile >= 0) tileRoi.getOrPut(inTile) { HashMap() }[c] = shift else mainRoi[c] = shift
                }
                0xFF5F -> {
                    val nComps = siz?.comps ?: r.fail("before SIZ")
                    // A tile's changes, over all its tile-parts, replace the main header's (A.6.6).
                    if (inTile >= 0) tilePoc[inTile] = Jp2Headers.readPoc(r, nComps, tilePoc[inTile].orEmpty())
                    else mainPoc = Jp2Headers.readPoc(r, nComps, mainPoc.orEmpty())
                }
                0xFF60, 0xFF61 -> {
                    val tilePpt = if (inTile >= 0) ppt.getOrPut(inTile) { HashMap() } else null
                    val z = Jp2Headers.readPacked(r, marker, inTile >= 0, ppm.isNotEmpty(), (tilePpt ?: ppm).keys)
                    (tilePpt ?: ppm)[z] = cs.copyOfRange(r.pos, r.end)
                }
                0xFF90 -> {
                    if (inTile >= 0) r.fail("missing SOD before the next SOT")
                    if (len != 10) r.fail("invalid segment length $len (expected 10)")
                    val isot = r.u16()
                    val grid = siz?.grid ?: r.fail("before SIZ")
                    if (isot >= grid.count) r.fail("tile index $isot outside ${grid.count} tiles")
                    val psot = r.u32long()
                    r.u8(); r.u8()
                    inTile = isot
                    tileEnd = if (psot == 0L) cs.size.toLong() else markerAt.toLong() + psot
                    if (tileEnd < r.end.toLong() + 2) r.fail("tile-part length $psot leaves no SOD header")
                    partTiles += isot
                }
            }
            r.pos = r.end
            r.end = cs.size
            r.context = "codestream"
        }

        val s = siz ?: r.fail("missing SIZ marker")
        val cod0 = mainCod ?: r.fail("missing COD marker")
        val qcd0 = mainQcd ?: r.fail("missing QCD marker")
        if (inTile >= 0) r.fail("missing SOD marker for tile $inTile")
        if (tileBodies.isEmpty()) r.fail("missing SOT/SOD tile data")

        val imgW = s.xsiz - s.xosiz
        val imgH = s.ysiz - s.yosiz
        if (imgW <= 0 || imgH <= 0) r.fail("SIZ has invalid image dimensions ${imgW}x$imgH")
        Jp2Limits.sizeRefusal(imgW, imgH, data.size)?.let {
            throw ImageDecodeException("$it at byte ${r.pos}")
        }
        val samples = (0 until s.comps).sumOf { c ->
            (ceilDiv(s.xsiz, s.dx[c]) - ceilDiv(s.xosiz, s.dx[c])).toLong() * (ceilDiv(s.ysiz, s.dy[c]) - ceilDiv(s.yosiz, s.dy[c]))
        }
        Jp2Limits.sampleRefusal(samples, data.size)?.let { throw ImageDecodeException(it) }

        // Drop at most the levels that every coding style in the file has (A.6.1 picks one of these
        // per tile and component), and none where the reduced grid of a component would be empty.
        val styles = buildList {
            add(cod0.component); addAll(mainCoc.values); for (cod in tileCod.values) add(cod.component)
            for (m in tileCoc.values) addAll(m.values)
        }
        var drop = minOf(levels, styles.minOf { it.decompositions })
        fun empty(d: Int) = (0 until s.comps).any { c ->
            ceilShift(ceilDiv(s.xsiz, s.dx[c]), d) <= ceilShift(ceilDiv(s.xosiz, s.dx[c]), d) ||
                ceilShift(ceilDiv(s.ysiz, s.dy[c]), d) <= ceilShift(ceilDiv(s.yosiz, s.dy[c]), d)
        }
        while (drop > 0 && empty(drop)) drop--
        // A component subsampled past the image area has no sample at all, even at full size, so it
        // has nothing to show or to convert with the others; OpenJPEG cannot write such an image out
        // either (#102).
        if (empty(drop)) {
            val c = (0 until s.comps).first { c ->
                ceilDiv(s.xsiz, s.dx[c]) <= ceilDiv(s.xosiz, s.dx[c]) || ceilDiv(s.ysiz, s.dy[c]) <= ceilDiv(s.yosiz, s.dy[c])
            }
            throw ImageDecodeException("JPEG 2000: component $c, subsampled by ${s.dx[c]} by ${s.dy[c]}, has no samples in the image")
        }

        // Component output planes at the component's resolution with those levels dropped, and
        // where each starts on that grid (B.5: a level halves the coordinates, rounding up).
        val planeX0 = IntArray(s.comps) { ceilShift(ceilDiv(s.xosiz, s.dx[it]), drop) }
        val planeY0 = IntArray(s.comps) { ceilShift(ceilDiv(s.yosiz, s.dy[it]), drop) }
        val planeW = IntArray(s.comps) { ceilShift(ceilDiv(s.xsiz, s.dx[it]), drop) - planeX0[it] }
        val planeH = IntArray(s.comps) { ceilShift(ceilDiv(s.ysiz, s.dy[it]), drop) - planeY0[it] }
        val planes = Array(s.comps) { IntArray(planeW[it] * planeH[it]) }
        val packed = packedHeaders(r, ppm, ppt, partTiles)

        for ((t, parts) in tileBodies) {
            val body = concat(parts)

            val cod = tileCod[t] ?: cod0
            // Precedence (A.6.1): tile COC > tile COD > main COC > main COD, and the same for
            // quantization and regions of interest.
            fun codFor(c: Int): Jp2Headers.ComponentCoding = tileCoc[t]?.get(c) ?: tileCod[t]?.component ?: mainCoc[c] ?: cod0.component
            fun quantFor(c: Int): Quant = tileQcc[t]?.get(c) ?: tileQcd[t] ?: mainQcc[c] ?: qcd0
            fun roiFor(c: Int): Int = tileRoi[t]?.get(c) ?: mainRoi[c] ?: 0

            cancel?.invoke()
            decodeTile(
                s, t, TileStream(body, packed[t], tilePoc[t] ?: mainPoc), ::codFor, ::quantFor, ::roiFor, cod,
                Planes(planes, planeW, planeH, planeX0, planeY0, drop), cancel,
            )
        }

        // The output is gray or RGB, plus an optional cdef opacity channel. A reduced image takes
        // the rounded-up size; sampling clamps to the plane, so an offset grid repeats its edge.
        return Reconstruction(s, jp2, planes, planeW, planeH, planeX0, planeY0, ceilShift(imgW, drop), ceilShift(imgH, drop), drop)
    }

    /** The component planes of one decode, on the grid with [r] wavelet levels dropped. */
    private class Planes(
        val data: Array<IntArray>, val w: IntArray, val h: IntArray, val x0: IntArray, val y0: IntArray, val r: Int,
    )

    /**
     * What tier-2 reads for one tile: its tile-parts' bodies joined, the packet headers PPM or
     * PPT moved out of them, and the progression order changes that apply to it.
     */
    private class TileStream(val body: ByteArray, val headers: ByteArray?, val pocs: List<Poc>?)

    private fun concat(parts: Collection<ByteArray>): ByteArray {
        if (parts.size == 1) return parts.first()
        val out = ByteArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { p.copyInto(out, o); o += p.size }
        return out
    }

    /**
     * Each tile's packed packet headers (A.7.4, A.7.5). PPT segments join in their Zppt order. PPM
     * segments join in their Zppm order into one run of chunks, each a 32-bit length Nppm and that
     * many bytes, which may cross from one segment into the next; chunk k holds the headers of the
     * k-th tile-part of the codestream, and a tile reads its tile-parts' chunks one after another.
     * A tile whose tile-parts the chunks run out before reads no packets.
     */
    private fun packedHeaders(
        r: R, ppm: Map<Int, ByteArray>, ppt: Map<Int, Map<Int, ByteArray>>, partTiles: List<Int>,
    ): Map<Int, ByteArray> {
        fun inOrder(segments: Map<Int, ByteArray>) = concat(segments.entries.sortedBy { it.key }.map { it.value })
        if (ppm.isEmpty()) return ppt.mapValues { (_, segments) -> inOrder(segments) }
        val run = inOrder(ppm)
        val chunks = HashMap<Int, ArrayList<ByteArray>>()
        var at = 0
        for (t in partTiles) {
            val list = chunks.getOrPut(t) { ArrayList() }
            if (at > run.size - 4) continue
            val n = u32(run, at)
            at += 4
            if (n > run.size - at) r.fail("PPM chunk of $n bytes runs past the packed headers")
            list += run.copyOfRange(at, at + n.toInt())
            at += n.toInt()
        }
        return chunks.mapValues { (_, list) -> concat(list) }
    }

    /**
     * This result with each block of [f] by [f] samples averaged, for levels that a component
     * does not have: `ceil(width / f)` by `ceil(height / f)`, and an edge block averages what
     * it has.
     */
    private fun Result.averaged(f: Int): Result {
        val n = pixelBytes.size / (width * height)
        val w = ceilDiv(width, f)
        val h = ceilDiv(height, f)
        fun average(src: ByteArray, n: Int): ByteArray {
            val out = ByteArray(w * h * n)
            for (oy in 0 until h) for (ox in 0 until w) for (c in 0 until n) {
                var sum = 0
                var count = 0
                for (y in oy * f until min((oy + 1) * f, height)) for (x in ox * f until min((ox + 1) * f, width)) {
                    sum += src[(y * width + x) * n + c].toInt() and 0xFF
                    count++
                }
                out[(oy * w + ox) * n + c] = ((sum + count / 2) / count).toByte()
            }
            return out
        }
        return Result(w, h, colorSpace, average(pixelBytes, n), alpha?.let { average(it, 1) })
    }

    // ---- tile decode -----------------------------------------------------------

    private fun decodeTile(
        s: Siz, t: Int, stream: TileStream,
        codFor: (Int) -> Jp2Headers.ComponentCoding, quantFor: (Int) -> Quant, roiFor: (Int) -> Int, tileCod: Cod,
        out: Planes, cancel: (() -> Unit)?,
    ) {
        val ti = t % s.tilesW
        val tj = t / s.tilesW
        val tx0 = max(s.xtosiz.toLong() + ti.toLong() * s.xtsiz, s.xosiz.toLong()).toInt()
        val ty0 = max(s.ytosiz.toLong() + tj.toLong() * s.ytsiz, s.yosiz.toLong()).toInt()
        val tx1 = min(s.xtosiz.toLong() + (ti + 1L) * s.xtsiz, s.xsiz.toLong()).toInt()
        val ty1 = min(s.ytosiz.toLong() + (tj + 1L) * s.ytsiz, s.ysiz.toLong()).toInt()
        if (tx1 <= tx0 || ty1 <= ty0) return

        // The model below takes hundreds of bytes for each precinct, and a header of a few bytes can ask for one a sample.
        var precincts = 0L
        for (c in 0 until s.comps) {
            val cod = codFor(c)
            for (rr in 0..cod.decompositions) {
                val lev = cod.decompositions - rr
                fun count(t0: Int, t1: Int, d: Int, pp: Int): Long {
                    val from = ceilShift(ceilDiv(t0, d), lev)
                    val to = ceilShift(ceilDiv(t1, d), lev)
                    return if (to > from) (ceilDiv(to, 1 shl pp) - (from shr pp)).toLong() else 0L
                }
                precincts += count(tx0, tx1, s.dx[c], cod.ppx[rr]) * count(ty0, ty1, s.dy[c], cod.ppy[rr])
            }
        }
        Jp2Limits.precinctRefusal(precincts, stream.body.size + (stream.headers?.size ?: 0))?.let { throw ImageDecodeException(it) }

        // Build the component/resolution/band/precinct/code-block model.
        val comps = ArrayList<TileComp>(s.comps)
        for (c in 0 until s.comps) {
            val cod = codFor(c)
            val q = quantFor(c)
            val cx0 = ceilDiv(tx0, s.dx[c]); val cy0 = ceilDiv(ty0, s.dy[c])
            val cx1 = ceilDiv(tx1, s.dx[c]); val cy1 = ceilDiv(ty1, s.dy[c])
            val res = ArrayList<Resolution>(cod.decompositions + 1)
            for (rr in 0..cod.decompositions) {
                val lev = cod.decompositions - rr
                val rx0 = ceilShift(cx0, lev); val ry0 = ceilShift(cy0, lev)
                val rx1 = ceilShift(cx1, lev); val ry1 = ceilShift(cy1, lev)
                val ppx = cod.ppx[rr]; val ppy = cod.ppy[rr]
                val numPw = if (rx1 > rx0) ceilDiv(rx1, 1 shl ppx) - (rx0 shr ppx) else 0
                val numPh = if (ry1 > ry0) ceilDiv(ry1, 1 shl ppy) - (ry0 shr ppy) else 0
                val bands = ArrayList<Band>()
                // Code-block partition exponents within a precinct.
                val cbw = min(cod.cbW, if (rr == 0) ppx else ppx - 1)
                val cbh = min(cod.cbH, if (rr == 0) ppy else ppy - 1)

                fun bandFor(orient: Int, qIndex: Int): Band {
                    val xo = orient and 1
                    val yo = (orient shr 1) and 1
                    val bx0: Int; val by0: Int; val bx1: Int; val by1: Int
                    if (rr == 0) {
                        bx0 = rx0; by0 = ry0; bx1 = rx1; by1 = ry1
                    } else {
                        val l2 = lev + 1
                        // B-15 with its rounding folded in, in Longs: 2^l2 passes an Int at 31 levels.
                        val before = (1L shl l2) - 1
                        val half = 1L shl lev
                        bx0 = ((cx0 - half * xo + before) shr l2).toInt()
                        by0 = ((cy0 - half * yo + before) shr l2).toInt()
                        bx1 = ((cx1 - half * xo + before) shr l2).toInt()
                        by1 = ((cy1 - half * yo + before) shr l2).toInt()
                    }
                    val (se, sm) = stepFor(q, qIndex, rr)
                    // Precincts of this band: derived from the resolution grid.
                    val precincts = ArrayList<Precinct>(max(0, numPw * numPh))
                    val shift = if (rr == 0) 0 else 1
                    for (pj in 0 until numPh) for (pi in 0 until numPw) {
                        // The precinct's grid lines on the resolution grid, in band coordinates. A band
                        // below the top level has half the precinct size (B.6), so halve the grid lines,
                        // not the corners clipped to the resolution: a high-pass band that starts at an
                        // odd sample otherwise loses its first column.
                        val pbx0 = gridLine((rx0 shr ppx) + pi, ppx, shift)
                        val pby0 = gridLine((ry0 shr ppy) + pj, ppy, shift)
                        val pbx1 = gridLine((rx0 shr ppx) + pi + 1, ppx, shift)
                        val pby1 = gridLine((ry0 shr ppy) + pj + 1, ppy, shift)
                        val ibx0 = max(pbx0, bx0); val iby0 = max(pby0, by0)
                        val ibx1 = min(pbx1, bx1); val iby1 = min(pby1, by1)
                        if (ibx1 <= ibx0 || iby1 <= iby0) {
                            precincts.add(Precinct(0, 0, emptyList()))
                            continue
                        }
                        val gw = ceilDiv(ibx1, 1 shl cbw) - (ibx0 shr cbw)
                        val gh = ceilDiv(iby1, 1 shl cbh) - (iby0 shr cbh)
                        val blocks = ArrayList<CodeBlock?>(gw * gh)
                        for (gy in 0 until gh) for (gx in 0 until gw) {
                            val bx = max(ibx0, gridLine((ibx0 shr cbw) + gx, cbw))
                            val by = max(iby0, gridLine((iby0 shr cbh) + gy, cbh))
                            val ex = min(ibx1, gridLine((ibx0 shr cbw) + gx + 1, cbw))
                            val ey = min(iby1, gridLine((iby0 shr cbh) + gy + 1, cbh))
                            blocks.add(if (ex > bx && ey > by) CodeBlock(bx, by, ex, ey) else null)
                        }
                        precincts.add(Precinct(gw, gh, blocks))
                    }
                    return Band(orient, bx0, by0, bx1, by1, precincts, se, sm, q.guardBits, keep = rr <= cod.decompositions - out.r)
                }

                if (rr == 0) {
                    bands.add(bandFor(0, 0))
                } else {
                    bands.add(bandFor(1, 3 * (rr - 1) + 1)) // HL
                    bands.add(bandFor(2, 3 * (rr - 1) + 2)) // LH
                    bands.add(bandFor(3, 3 * (rr - 1) + 3)) // HH
                }
                res.add(Resolution(rr, rx0, ry0, rx1, ry1, numPw, numPh, bands))
            }
            comps.add(TileComp(c, cx0, cy0, cx1, cy1, cod, res, roiFor(c)))
        }

        // Tier-2: walk packets in progression order, filling code-block data.
        readPackets(stream, comps, tileCod, s, tx0, ty0)

        // Tier-1 + dequant + IDWT per component, tile-local and before any shift.
        val samples = comps.map { decodeTileComp(s, it, out.r, cancel) }

        // Multiple-component transform on the tile area, then round, shift and clamp into the planes.
        val rounded = arrayOfNulls<IntArray>(comps.size)
        if (tileCod.mct == 1 && s.comps >= 3) applyInverseMct(samples, tileCod.component.reversible, rounded)
        for ((i, tc) in comps.withIndex()) {
            val c = tc.comp
            finalizeTileComp(s, tc, rounded[i] ?: samples[i].rounded(), samples[i], out.data[c], out.w[c], out.h[c], out.x0[c], out.y0[c])
        }
    }

    private fun stepFor(q: Quant, qIndex: Int, resolution: Int): Pair<Int, Int> = when (q.style) {
        0 -> Pair(q.exps.getOrElse(qIndex) { q.exps.lastOrNull() ?: 8 }, 0)
        // T.800 E-5: LL and the coarsest details keep epsilon0; each finer
        // detail resolution lowers it by one. Remaining synthesis levels run
        // in the opposite direction and cannot be used for this derivation.
        1 -> Pair((q.exps[0] - maxOf(0, resolution - 1)).coerceAtLeast(0), q.mants[0])
        else -> Pair(
            q.exps.getOrElse(qIndex) { q.exps.lastOrNull() ?: 8 },
            q.mants.getOrElse(qIndex) { q.mants.lastOrNull() ?: 0 },
        )
    }

    // ---- tier-2 packet reading ---------------------------------------------------

    private fun readPackets(stream: TileStream, comps: List<TileComp>, cod: Cod, s: Siz, tx0: Int, ty0: Int) {
        val reader = PacketReader(stream.body, stream.headers, cod.sop, cod.eph)
        val maxRes = comps.maxOf { it.resolutions.size }
        val layers = cod.layers
        // Progression order changes may reach a packet twice; it is read where the first one
        // reaches it (A.6.6), as OpenJPEG's packet iterators share one include array.
        val seen = if (stream.pocs != null) HashSet<Long>() else null

        fun packet(l: Int, rr: Int, c: Int, p: Int) {
            val tc = comps.getOrNull(c) ?: return
            val res = tc.resolutions.getOrNull(rr) ?: return
            if (reader.finished || p >= res.numPw * res.numPh) return
            if (seen != null && !seen.add((((l.toLong() shl 6) or rr.toLong()) shl 5 or c.toLong()) shl 32 or p.toLong())) return
            reader.readPacket(res, p, l, tc.cod.cbStyle)
        }

        // The three spatial orders visit each precinct where T.800 B.12.1.3 to B.12.1.5 reach it on
        // the reference grid, which depends on the component's subsampling and the resolution, not
        // on the precinct's ordinal: ordinal k of two resolutions or two components sit apart (#56).
        var all: List<Visit>? = null
        fun visits(order: Int, r0: Int, r1: Int, c0: Int, c1: Int): List<Visit> {
            val every = all ?: ArrayList<Visit>().also { out ->
                for ((c, tc) in comps.withIndex()) for (rr in tc.resolutions.indices) {
                    precinctVisits(tc, rr, s.dx[tc.comp], s.dy[tc.comp], tx0, ty0, c, out)
                }
                all = out
            }
            return every.filter { it.r in r0 until r1 && it.c in c0 until c1 }.sortedWith(
                when (order) {
                    2 -> compareBy<Visit>({ it.r }, { it.y }, { it.x }, { it.c })   // RPCL
                    3 -> compareBy({ it.y }, { it.x }, { it.c }, { it.r })          // PCRL
                    else -> compareBy({ it.c }, { it.y }, { it.x }, { it.r })       // CPRL
                },
            )
        }

        // Without a POC segment the whole tile is one progression in the COD's order.
        for (e in stream.pocs ?: listOf(Poc(0, 0, layers, maxRes, comps.size, cod.progression))) {
            val l1 = min(e.layerEnd, layers)
            val r0 = e.resStart
            val r1 = min(e.resEnd, maxRes)
            val c0 = e.compStart
            val c1 = min(e.compEnd, comps.size)
            // The packets past the end of the data are empty, and a header can declare a thousand for each precinct.
            when (e.progression) {
                0 -> for (l in 0 until l1) for (rr in r0 until r1) for (c in c0 until c1) {
                    if (reader.finished) return
                    val res = comps[c].resolutions.getOrNull(rr) ?: continue
                    for (p in 0 until res.numPw * res.numPh) packet(l, rr, c, p)
                }
                1 -> for (rr in r0 until r1) for (l in 0 until l1) for (c in c0 until c1) {
                    if (reader.finished) return
                    val res = comps[c].resolutions.getOrNull(rr) ?: continue
                    for (p in 0 until res.numPw * res.numPh) packet(l, rr, c, p)
                }
                else -> for (v in visits(e.progression, r0, r1, c0, c1)) {
                    if (reader.finished) return
                    for (l in 0 until l1) packet(l, v.r, v.c, v.p)
                }
            }
        }
    }

    /** Precinct [p] of resolution [r] of component [c], which the spatial orders reach at ([x], [y]) on the reference grid. */
    private class Visit(val c: Int, val r: Int, val p: Int, val y: Long, val x: Long)

    /**
     * Adds to [out] where B.12.1.3 reaches each precinct of resolution [rr] of [tc]: the reference-grid
     * point x = XRsiz * 2^(PPx + N_L - r) * k (B-21) that falls in it, or the tile's own corner for a
     * first precinct that starts before the tile, as its second condition allows. On the
     * resolution's grid the precinct starts at (floor(trx0 / 2^PPx) + i) * 2^PPx, so the point is that
     * start scaled by the component's subsampling and the levels below the resolution.
     */
    private fun precinctVisits(tc: TileComp, rr: Int, dx: Int, dy: Int, tx0: Int, ty0: Int, c: Int, out: MutableList<Visit>) {
        val res = tc.resolutions[rr]
        if (res.x1 <= res.x0 || res.y1 <= res.y0) return
        val lev = tc.cod.decompositions - rr
        val ppx = tc.cod.ppx[rr]
        val ppy = tc.cod.ppy[rr]
        for (j in 0 until res.numPh) {
            val y = maxOf(ty0.toLong(), (((res.y0 shr ppy) + j).toLong() shl ppy) * dy shl lev)
            for (i in 0 until res.numPw) {
                val x = maxOf(tx0.toLong(), (((res.x0 shr ppx) + i).toLong() shl ppx) * dx shl lev)
                out.add(Visit(c, rr, j * res.numPw + i, y, x))
            }
        }
    }

    /**
     * Reads packets one after another from a tile's bitstream. With PPM or PPT the headers come
     * from [headers] instead, and only the bodies, each after its SOP marker, from [d]; EPH
     * follows the header wherever it is (A.8.1, A.8.2).
     */
    private class PacketReader(val d: ByteArray, val headers: ByteArray?, val sop: Boolean, val eph: Boolean) {
        var pos = 0
        private var headerPos = 0

        /** Whether the data has ended, so that no packet is left to read. */
        val finished: Boolean get() = if (headers == null) pos >= d.size else headerPos >= headers.size

        fun readPacket(res: Resolution, p: Int, layer: Int, style: Int) {
            if (finished) return
            if (sop && pos + 6 <= d.size &&
                (d[pos].toInt() and 0xFF) == 0xFF && (d[pos + 1].toInt() and 0xFF) == 0x91
            ) {
                pos += 6
            }
            val src = headers ?: d
            val bio = Bio(src, if (headers != null) headerPos else pos, src.size)
            fun endHeader() {
                bio.align()
                var at = bio.pos
                if (eph && at + 2 <= src.size && (src[at].toInt() and 0xFF) == 0xFF && (src[at + 1].toInt() and 0xFF) == 0x92) at += 2
                if (headers != null) headerPos = at else pos = at
            }
            // Each length the header gives, with the segment it adds to and how many passes.
            val segments = ArrayList<Segment>()
            val passes = ArrayList<Int>()
            val lengths = ArrayList<Int>()

            if (bio.bit() == 0) {
                // Empty packet.
                endHeader()
                return
            }

            for (band in res.bands) {
                val precinct = band.precincts.getOrNull(p) ?: continue
                for (i in precinct.blocks.indices) {
                    val cb = precinct.blocks[i] ?: continue
                    val gx = i % max(1, precinct.cbW)
                    val gy = i / max(1, precinct.cbW)
                    var incl: Boolean
                    if (!cb.included) {
                        incl = precinct.inclTree.decode(bio, gx, gy, layer + 1)
                        if (incl) {
                            cb.zeroBitplanes = precinct.zeroTree.decodeValue(bio, gx, gy)
                            // A header cut off by the end of the data: keep the packets before it and
                            // skip the rest of the tile, as OpenJPEG does with a short stream.
                            if (cb.zeroBitplanes < 0) {
                                pos = d.size
                                if (headers != null) headerPos = headers.size
                                return
                            }
                            cb.lBlock = 3
                        }
                    } else {
                        incl = bio.bit() == 1
                    }
                    if (!incl) continue
                    cb.included = true
                    // Number of new coding passes (B.10.6).
                    var n = when {
                        bio.bit() == 0 -> 1
                        bio.bit() == 0 -> 2
                        else -> {
                            val v = bio.bits(2)
                            if (v < 3) 3 + v
                            else {
                                val v2 = bio.bits(5)
                                if (v2 < 31) 6 + v2 else 37 + bio.bits(7)
                            }
                        }
                    }
                    // Lblock update (unary), then one length for each segment the new passes reach
                    // (B.10.7.2): the open segment first, then as many new ones as the rest fill.
                    while (bio.bit() == 1) cb.lBlock++
                    var segment = cb.segments.lastOrNull()?.takeIf { it.passes < it.maxPasses } ?: cb.newSegment(style)
                    while (true) {
                        val take = min(segment.maxPasses - segment.passes, n)
                        val bits = cb.lBlock + 31 - take.countLeadingZeroBits()
                        // OpenJPEG refuses a length of more than 32 bits ("Invalid bit number"): no data is
                        // that long, and the read would wrap an Int to a negative length (#102).
                        if (bits > 32) throw ImageDecodeException("JPEG 2000: a packet header gives a code-block length of $bits bits")
                        segments += segment
                        passes += take
                        lengths += bio.bits(bits)
                        n -= take
                        if (n == 0) break
                        segment = cb.newSegment(style)
                    }
                }
            }
            endHeader()

            for (k in segments.indices) {
                val len = lengths[k]
                // A length past the data, or a 32-bit one that reads as a negative Int, runs to its end.
                val end = if (len < 0 || len > d.size - pos) d.size else pos + len
                segments[k].chunks += d.copyOfRange(pos, end)
                segments[k].passes += passes[k]
                pos = end
            }
        }
    }

    // ---- tier-1 EBCOT ---------------------------------------------------------

    internal const val CTX_UNI = 18
    internal const val CTX_RLC = 17

    /**
     * ZC context lookup, indexed [orientGroup][h*12 + v*4 + min(d,3)]: h and v
     * clamp to 2, but d must reach 3 because the HH table distinguishes d >= 3
     * (context 8) from d == 2.
     */
    private val ZC_LL = buildZcTable(0)
    private val ZC_HL = buildZcTable(1)
    private val ZC_HH = buildZcTable(2)

    /** The zero-coding table of a band of orientation [orient] (0 LL, 1 HL, 2 LH, 3 HH), which the encoder shares. */
    internal fun zeroCodingTable(orient: Int): IntArray = when (orient) {
        1 -> ZC_HL
        3 -> ZC_HH
        else -> ZC_LL
    }

    /**
     * The sign coding context (T.800 Table D.3) shifted left once, or'd with its XOR bit, from the
     * horizontal and vertical contributions [hc] and [vc], each already clamped to -1, 0 or 1.
     */
    internal fun signContextOf(hc: Int, vc: Int): Int = when {
        hc == 1 && vc == 1 -> 13 shl 1
        hc == 1 && vc == 0 -> 12 shl 1
        hc == 1 && vc == -1 -> 11 shl 1
        hc == 0 && vc == 1 -> 10 shl 1
        hc == 0 && vc == 0 -> 9 shl 1
        hc == 0 && vc == -1 -> (10 shl 1) or 1
        hc == -1 && vc == 1 -> (11 shl 1) or 1
        hc == -1 && vc == 0 -> (12 shl 1) or 1
        else -> (13 shl 1) or 1
    }

    private fun buildZcTable(group: Int): IntArray {
        val t = IntArray(36)
        for (h in 0..2) for (v in 0..2) for (dd in 0..3) {
            val ctx = when (group) {
                0 -> when { // LL and LH
                    h == 2 -> 8
                    h == 1 && v >= 1 -> 7
                    h == 1 && v == 0 && dd >= 1 -> 6
                    h == 1 -> 5
                    v == 2 -> 4
                    v == 1 -> 3
                    dd >= 2 -> 2
                    dd == 1 -> 1
                    else -> 0
                }
                1 -> when { // HL: transpose of LL
                    v == 2 -> 8
                    v == 1 && h >= 1 -> 7
                    v == 1 && h == 0 && dd >= 1 -> 6
                    v == 1 -> 5
                    h == 2 -> 4
                    h == 1 -> 3
                    dd >= 2 -> 2
                    dd == 1 -> 1
                    else -> 0
                }
                else -> when { // HH
                    dd >= 2 && h + v >= 1 -> if (dd >= 3) 8 else 7
                    dd >= 3 -> 8
                    dd == 2 -> 6
                    dd == 1 && h + v >= 2 -> 5
                    dd == 1 && h + v == 1 -> 4
                    dd == 1 -> 3
                    h + v >= 2 -> 2
                    h + v == 1 -> 1
                    else -> 0
                }
            }
            t[h * 12 + v * 4 + dd] = ctx
        }
        return t
    }

    /** The samples of a code-block as its passes leave them, row by row. */
    private class T1(val w: Int, val h: Int) {
        val sign = IntArray(w * h)     // 1 = negative
        val mag = IntArray(w * h)
        /** Bitplane of the last pass that touched the coefficient (for the r=0.5 bias). */
        val lastPlane = IntArray(w * h)
    }

    /**
     * The raw bits of the selective arithmetic coding bypass (D.6), read as OpenJPEG's
     * `opj_mqc_raw_decode` reads them: a byte after 0xFF holds 7 bits, its first bit the stuffed
     * 0, unless it is above 0x8F, a marker, where the data ends; past the end every bit is 1.
     */
    private class RawBits(val d: ByteArray) {
        private var pos = 0
        private var c = 0
        private var ct = 0

        private fun byte(i: Int): Int = if (i < d.size) d[i].toInt() and 0xFF else 0xFF

        fun bit(): Int {
            if (ct == 0) {
                if (c == 0xFF) {
                    if (byte(pos) > 0x8F) { ct = 8 } else { c = byte(pos); pos++; ct = 7 }
                } else {
                    c = byte(pos); pos++; ct = 8
                }
            }
            ct--
            return (c shr ct) and 1
        }
    }

    /** The initial states of T.800 Table D.7: UNIFORM at 46, run-length at 3, the all-zero context at 4. */
    internal fun resetContexts(cx: IntArray) {
        cx.fill(0)
        cx[0] = 4 shl 1
        cx[CTX_RLC] = 3 shl 1
        cx[CTX_UNI] = 46 shl 1
    }

    private fun decodeCodeBlock(cb: CodeBlock, band: Band, cod: Jp2Headers.ComponentCoding, mb: Int, roiShift: Int) {
        if (cb.segments.isEmpty()) return
        val w = cb.x1 - cb.x0
        val h = cb.y1 - cb.y0
        if (w <= 0 || h <= 0) return
        val style = cod.cbStyle

        val t1 = T1(w, h)

        // OpenJPEG's numbps and bpno_plus_one: the block's magnitude bitplanes, and one more than
        // the plane the next pass codes, which an ROI shift (H.1) raises by the shift.
        val numbps = mb - cb.zeroBitplanes
        val plane = roiShift + numbps
        // A magnitude of that many bits, doubled for the half step, must fit an Int. No sample of
        // 16 bits or fewer needs more, so a block that claims more is damaged.
        if (plane > MAX_MAGNITUDE_PLANE + 1) throw ImageDecodeException("JPEG 2000: a code-block with $plane magnitude bitplanes")
        if (style and Jp2Headers.STYLE_HT != 0) {
            val passes = cb.segments.sumOf { it.passes }
            // Placeholder passes and later HT sets (T.814) move the cleanup pass below the plane the
            // zero bit planes give. OpenJPEG 2.5 reads them as empty and ffmpeg 6.1 moves the cleanup
            // pass down by them, so no reading of them could be checked here.
            if (passes > 3 || cb.segments.size > 2) {
                throw UnsupportedImageException("JPEG 2000 HT code-block with $passes coding passes (more than one HT set)")
            }
            HtBlockDecoder.decode(
                cb.segments[0].bytes(), cb.segments.getOrNull(1)?.bytes(), passes, w, h, plane - 1,
                style and Jp2Headers.STYLE_VSC != 0, t1.mag, t1.sign, t1.lastPlane,
            )
        } else {
            decodePasses(cb, BlockPasses(t1, band.orient, style and Jp2Headers.STYLE_VSC != 0), style, plane, numbps)
        }
        finishCodeBlock(cb, band, cod, roiShift, t1, w, h)
    }

    /** The Part 1 coding passes of [cb] from the plane below [start] down (Annex D). */
    private fun decodePasses(cb: CodeBlock, passes: BlockPasses, style: Int, start: Int, numbps: Int) {
        var plane = start
        var passType = 2 // start with cleanup
        val bypass = style and Jp2Headers.STYLE_BYPASS != 0
        val reset = style and Jp2Headers.STYLE_RESET != 0
        val segsym = style and Jp2Headers.STYLE_SEGSYM != 0
        for (segment in cb.segments) {
            if (segment.passes == 0) continue
            val data = segment.bytes()
            // Each segment starts its own decoder (D.4.1); the contexts carry on. The bypass codes
            // the significance and refinement passes after the first four bitplanes raw (D.6).
            val raw = if (bypass && passType < 2 && plane <= numbps - 4) RawBits(data) else null
            var mqDecoder: MqDecoder? = null
            fun mq(): MqDecoder = mqDecoder ?: MqDecoder(data, 0, data.size).also { mqDecoder = it }
            var n = segment.passes
            while (n > 0 && plane >= 1) {
                val bp = plane - 1
                when (passType) {
                    0 -> passes.significance(raw, if (raw == null) mq() else null, bp)
                    1 -> passes.refinement(raw, if (raw == null) mq() else null, bp)
                    else -> {
                        val m = mq()
                        passes.cleanup(m, bp)
                        // The segmentation symbol 1010 after each cleanup pass (D.5): read, not checked,
                        // as OpenJPEG reads it.
                        if (segsym) repeat(4) { m.bit(passes.cx, CTX_UNI) }
                    }
                }
                if (reset && raw == null) resetContexts(passes.cx)
                n--
                if (++passType == 3) { passType = 0; plane-- }
            }
        }
    }

    /** [t1]'s magnitudes with their half steps and ROI shift, into [band]'s coefficients. */
    private fun finishCodeBlock(cb: CodeBlock, band: Band, cod: Jp2Headers.ComponentCoding, roiShift: Int, t1: T1, w: Int, h: Int) {
        // T.800 E.1.1/E.1.2 apply the half step at each coefficient's last decoded plane: a block
        // can stop partway through a plane. As OpenJPEG does, the magnitude is first formed doubled
        // with the half step in its low bits, where an ROI shift (H.1) moves a coefficient at or
        // above 2^s back down. Reversible plane zero stays exact; irreversible magnitudes keep twice
        // the value so the dequantizer can retain its fractional half step.
        val roi = roiShift in 1..30
        val bw = band.x1 - band.x0
        val out = band.coeffs
        for (y in 0 until h) {
            val row = y * w
            val to = (cb.y0 - band.y0 + y) * bw + (cb.x0 - band.x0)
            for (x in 0 until w) {
                val m = t1.mag[row + x]
                if (m == 0) continue
                var v = (m shl 1) or (1 shl t1.lastPlane[row + x])
                if (roi && v >= 1 shl roiShift) v = v shr roiShift
                if (cod.reversible) v = v shr 1
                out[to + x] = if (t1.sign[row + x] == 1) -v else v
            }
        }
    }

    // What a sample's flags hold: which of its eight neighbours are significant, the signs of the four
    // beside it, and its own state.
    private const val WEST = 0x001
    private const val EAST = 0x002
    private const val NORTH = 0x004
    private const val SOUTH = 0x008
    private const val NORTH_WEST = 0x010
    private const val NORTH_EAST = 0x020
    private const val SOUTH_WEST = 0x040
    private const val SOUTH_EAST = 0x080
    private const val NEIGHBOURS = 0x0FF
    private const val WEST_NEGATIVE = 0x100
    private const val EAST_NEGATIVE = 0x200
    private const val NORTH_NEGATIVE = 0x400
    private const val SOUTH_NEGATIVE = 0x800
    private const val SIGNIFICANT = 0x1000

    /** Coded by the significance pass of this bitplane, so its other passes leave the sample out. */
    private const val VISITED = 0x2000
    private const val REFINED = 0x4000
    private const val BELOW = SOUTH or SOUTH_WEST or SOUTH_EAST or SOUTH_NEGATIVE

    /** The zero coding context for each value of the [NEIGHBOURS] flags, by the tables of [zeroCodingTable]. */
    private fun flagTable(zc: IntArray) = IntArray(256) { f ->
        fun n(flag: Int) = if (f and flag != 0) 1 else 0
        val d = n(NORTH_WEST) + n(NORTH_EAST) + n(SOUTH_WEST) + n(SOUTH_EAST)
        zc[(n(WEST) + n(EAST)) * 12 + (n(NORTH) + n(SOUTH)) * 4 + min(d, 3)]
    }

    private val ZC_FLAGS_LL = flagTable(ZC_LL)
    private val ZC_FLAGS_HL = flagTable(ZC_HL)
    private val ZC_FLAGS_HH = flagTable(ZC_HH)

    /** [signContextOf] by the four neighbours' significance in the low half and their signs in the high half. */
    private val SIGN_FLAGS = IntArray(256) { f ->
        fun c(flag: Int) = if (f and flag == 0) 0 else if (f and (flag shl 4) != 0) -1 else 1
        signContextOf((c(WEST) + c(EAST)).coerceIn(-1, 1), (c(NORTH) + c(SOUTH)).coerceIn(-1, 1))
    }

    /**
     * The three coding passes over [t1] (D.3). Every context comes from the neighbours of a sample, and
     * a sample becomes significant once but is asked about in every pass, so it leaves its mark in the
     * flags of its neighbours then, and a pass reads one word a sample. The flags have a border
     * of one sample, where the neighbours of the block's edge leave theirs.
     */
    private class BlockPasses(private val t1: T1, orient: Int, private val causal: Boolean) {
        val cx = IntArray(19).also { resetContexts(it) }
        private val w = t1.w
        private val h = t1.h
        private val stride = w + 2
        private val flags = IntArray(stride * (h + 2))
        private val zc = when (orient) { 1 -> ZC_FLAGS_HL; 3 -> ZC_FLAGS_HH; else -> ZC_FLAGS_LL }

        /**
         * The flags of a sample in row [y] that the contexts read. The vertically causal mode (D.7) hides
         * the row below on the last row of a stripe: the next stripe counts as insignificant, for
         * significance and sign alike.
         */
        private fun seen(f: Int, y: Int): Int = if (causal && y and 3 == 3) f and BELOW.inv() else f

        /** Makes the sample at [i], whose flags are at [at], significant on plane [bp]. */
        private fun found(i: Int, at: Int, negative: Int, bp: Int) {
            val f = flags
            f[at] = f[at] or SIGNIFICANT
            f[at - 1] = f[at - 1] or (EAST or negative * EAST_NEGATIVE)
            f[at + 1] = f[at + 1] or (WEST or negative * WEST_NEGATIVE)
            val up = at - stride
            f[up - 1] = f[up - 1] or SOUTH_EAST
            f[up] = f[up] or (SOUTH or negative * SOUTH_NEGATIVE)
            f[up + 1] = f[up + 1] or SOUTH_WEST
            val down = at + stride
            f[down - 1] = f[down - 1] or NORTH_EAST
            f[down] = f[down] or (NORTH or negative * NORTH_NEGATIVE)
            f[down + 1] = f[down + 1] or NORTH_WEST
            t1.sign[i] = negative
            t1.mag[i] = 1 shl bp
            t1.lastPlane[i] = bp
        }

        /** The sign bit of a sample that the contexts see as [f]. */
        private fun sign(mq: MqDecoder, f: Int): Int {
            val sc = SIGN_FLAGS[(f and 0x0F) or ((f shr 4) and 0xF0)]
            return mq.bit(cx, sc shr 1) xor (sc and 1)
        }

        /** The significance propagation pass, MQ coded, or raw when [raw] is given: its bits then carry no context and the sign no XOR. */
        fun significance(raw: RawBits?, mq: MqDecoder?, bp: Int) {
            for (y0 in 0 until h step 4) for (x in 0 until w) {
                for (y in y0 until min(y0 + 4, h)) {
                    val at = (y + 1) * stride + x + 1
                    val f = seen(flags[at], y)
                    if (f and NEIGHBOURS == 0 || f and SIGNIFICANT != 0) continue
                    flags[at] = flags[at] or VISITED
                    if (raw != null) {
                        if (raw.bit() == 1) found(y * w + x, at, raw.bit(), bp)
                    } else if (mq!!.bit(cx, zc[f and NEIGHBOURS]) == 1) {
                        found(y * w + x, at, sign(mq, f), bp)
                    }
                }
            }
        }

        /** The magnitude refinement pass, MQ coded, or raw when [raw] is given. */
        fun refinement(raw: RawBits?, mq: MqDecoder?, bp: Int) {
            for (y0 in 0 until h step 4) for (x in 0 until w) {
                for (y in y0 until min(y0 + 4, h)) {
                    val at = (y + 1) * stride + x + 1
                    val f = flags[at]
                    // Refine only coefficients significant BEFORE this plane's SPP
                    // (the visited flag marks everything SPP coded this plane).
                    if (f and (SIGNIFICANT or VISITED) != SIGNIFICANT) continue
                    val bit = if (raw != null) raw.bit() else {
                        mq!!.bit(cx, if (f and REFINED != 0) 16 else if (seen(f, y) and NEIGHBOURS != 0) 15 else 14)
                    }
                    flags[at] = f or REFINED
                    val i = y * w + x
                    t1.lastPlane[i] = bp
                    if (bit == 1) t1.mag[i] = t1.mag[i] or (1 shl bp)
                }
            }
        }

        fun cleanup(mq: MqDecoder, bp: Int) {
            for (y0 in 0 until h step 4) for (x in 0 until w) {
                var y = y0
                val top = (y0 + 1) * stride + x + 1
                // Run-length mode: a full stripe of 4 with nothing significant or visited in it, nor
                // any significant neighbour, which is when every ZC context is zero.
                if (h - y0 >= 4) {
                    val column = flags[top] or flags[top + stride] or flags[top + 2 * stride] or seen(flags[top + 3 * stride], 3)
                    if (column and (NEIGHBOURS or SIGNIFICANT or VISITED) == 0) {
                        if (mq.bit(cx, CTX_RLC) == 0) continue // whole column stays insignificant
                        val skipped = (mq.bit(cx, CTX_UNI) shl 1) or mq.bit(cx, CTX_UNI)
                        y = y0 + skipped
                        // The first significant coefficient: sign only (the 1 is implied).
                        val at = top + skipped * stride
                        found(y * w + x, at, sign(mq, seen(flags[at], y)), bp)
                        y++
                    }
                }
                while (y < min(y0 + 4, h)) {
                    val at = (y + 1) * stride + x + 1
                    if (flags[at] and (SIGNIFICANT or VISITED) == 0) {
                        val f = seen(flags[at], y)
                        if (mq.bit(cx, zc[f and NEIGHBOURS]) == 1) found(y * w + x, at, sign(mq, f), bp)
                    }
                    // Clear for the next bitplane's SPP.
                    flags[at] = flags[at] and VISITED.inv()
                    y++
                }
            }
        }
    }

    // ---- component reconstruction ----------------------------------------------

    /**
     * One tile-component reconstructed at the kept resolution, before the MCT and the display
     * shift: [ints] holds the 5/3 integers, [fixed] the 9/7 samples in fixed point with [FRACT]
     * fractional bits. Exactly one of the two is set.
     */
    private class TileSamples(val x0: Int, val y0: Int, val x1: Int, val y1: Int, var ints: IntArray?, var fixed: LongArray?) {
        val w get() = x1 - x0
        val h get() = y1 - y0

        /** The samples rounded to integers: the 9/7 fraction is rounded once, here, half up. */
        fun rounded(): IntArray = ints ?: fixed!!.let { f ->
            IntArray(f.size) { ((f[it] + (1L shl (FRACT - 1))) shr FRACT).toInt() }
        }

        /** The samples in fixed point, the 5/3 integers shifted up. */
        fun fixedPoint(): LongArray = fixed ?: ints!!.let { v -> LongArray(v.size) { v[it].toLong() shl FRACT } }
    }

    private fun decodeTileComp(s: Siz, tc: TileComp, drop: Int, cancel: (() -> Unit)?): TileSamples {
        val cod = tc.cod
        // The resolution that this decode stops at: the full one, or [drop] levels below it.
        val top = cod.decompositions - drop
        // Tier-1 on every code-block of the kept resolutions.
        for (res in tc.resolutions) {
            if (res.r > top) break
            for (band in res.bands) {
                val mb = band.guardBits + band.stepExp - 1
                for (precinct in band.precincts) {
                    for (cb in precinct.blocks) {
                        if (cb != null) {
                            cancel?.invoke()
                            decodeCodeBlock(cb, band, cod, mb, tc.roiShift)
                        }
                    }
                }
            }
        }
        val ll = tc.resolutions[0].bands[0]
        if (cod.reversible) {
            // Inverse DWT: successively synthesize resolutions.
            var current = SubbandGrid(ll.x0, ll.y0, ll.x1, ll.y1, ll.coeffs)
            for (rr in 1..top) current = synthesize(current, tc.resolutions[rr])
            return TileSamples(current.x0, current.y0, current.x1, current.y1, current.data, null)
        }
        // The 9/7 path keeps every coefficient and sample in fixed point, wide enough for any
        // 16-bit image, through the synthesis and the ICT, and rounds once at the end, as
        // OpenJPEG keeps real values through dwt.c and mct.c and rounds in tcd.c (#101).
        val prec = s.prec[tc.comp]
        var current = FixedGrid(ll.x0, ll.y0, ll.x1, ll.y1, LongArray(ll.coeffs.size))
        dequantize(ll, prec, current.data, 0, 1, ll.x1 - ll.x0)
        for (rr in 1..top) current = synthesizeFixed(current, tc.resolutions[rr], prec)
        return TileSamples(current.x0, current.y0, current.x1, current.y1, null, current.data)
    }

    /**
     * [band]'s coefficients times their step size (E.1.1: 2^(Rb - eps_b) * (1 + mu_b / 2^11)), in
     * fixed point. The magnitudes arrive doubled, carrying the half-step bias, hence the /2 folded
     * into the scale. The first goes to [out] at [from], and the others [step] apart in rows [stride] apart. The
     * band's integers are released: the synthesis reads only these.
     */
    private fun dequantize(band: Band, prec: Int, out: LongArray, from: Int, step: Int, stride: Int) {
        val gain = when (band.orient) { 0 -> 0; 3 -> 2; else -> 1 }
        val rb = prec + gain
        val delta = (1.0 + band.stepMant / 2048.0) * pow2((rb - band.stepExp).toDouble()) / 2.0
        val scale = delta * (1L shl FRACT)
        val w = band.x1 - band.x0
        for (y in 0 until band.y1 - band.y0) for (x in 0 until w) {
            val c = band.coeffs[y * w + x]
            if (c == 0) continue
            val v = (c * scale).roundToLong()
            if (v > MAX_FIXED || v < -MAX_FIXED) throw ImageDecodeException("JPEG 2000: a coefficient beyond the range of the 9/7 transform")
            out[from + y * stride + x * step] = v
        }
        band.coeffs = IntArray(0)
    }

    /** [samples], after any MCT, shifted to the unsigned display range and clipped into the component's [plane]. */
    private fun finalizeTileComp(
        s: Siz, tc: TileComp, samples: IntArray, rect: TileSamples, plane: IntArray, pw: Int, ph: Int, px0: Int, py0: Int,
    ) {
        val prec = s.prec[tc.comp]
        // T.800 G.1 restores only unsigned DC shifts, but Result exposes unsigned
        // display channels. Signed components need the same midpoint translation
        // of their centered range before clipping, as in OpenJPEG's output conversion.
        val displayOffset = 1 shl (prec - 1)
        val maxV = (1 shl prec) - 1
        val w = rect.w
        val x0 = max(rect.x0, px0)
        val x1 = min(rect.x1, px0 + pw)
        for (y in max(rect.y0, py0) until min(rect.y1, py0 + ph)) {
            val from = (y - rect.y0) * w - rect.x0
            val to = (y - py0) * pw - px0
            for (x in x0 until x1) plane[to + x] = min(max(samples[from + x] + displayOffset, 0), maxV)
        }
    }

    internal const val FRACT = 13

    /**
     * The largest 9/7 value kept between synthesis levels, in fixed point. One level grows a value
     * at most 141 times, and its largest product, a neighbour sum of up to 57 times this bound
     * against a lifting factor under 2^17, must stay inside a Long: 2^40 leaves room, and a
     * 16-bit image needs about 2^34.
     */
    private const val MAX_FIXED = 1L shl 40

    /** The 9/7 samples clipped to this before the ICT, far outside any display range: its products stay inside a Long. */
    private const val MAX_SAMPLE = 1L shl 34

    /** The highest magnitude bitplane a code-block may start at: doubled, its magnitude still fits an Int. */
    private const val MAX_MAGNITUDE_PLANE = 29

    /**
     * The passes of a segment without termination or bypass, as OpenJPEG sizes it: (37 - 1) * 3 + 1,
     * every pass of the deepest band B.10.6 allows.
     */
    private const val MAX_SEGMENT_PASSES = 109

    /** More zero bitplanes than any sample holds: the header is damaged. */
    private const val MAX_ZERO_BITPLANES = 64

    private fun pow2(e: Double): Double {
        var v = 1.0
        var n = e.toInt()
        while (n > 0) { v *= 2; n-- }
        while (n < 0) { v /= 2; n++ }
        return v
    }

    private class SubbandGrid(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val data: IntArray)

    private class FixedGrid(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val data: LongArray)

    /**
     * Where the first sample of a band of orientation [orient] that starts at ([bx0], [by0]) lands on
     * the grid of [res], [w] samples wide: band sample (u, v) is sample (2u + xo, 2v + yo) of the level
     * above it (F.3.3). The bounds of B-15 make those exactly the samples of the resolution, so the
     * others follow two columns and two rows apart with no test of their own.
     */
    private fun firstOf(res: Resolution, w: Int, orient: Int, bx0: Int, by0: Int): Int =
        (2 * by0 + (orient shr 1) - res.y0) * w + (2 * bx0 + (orient and 1) - res.x0)

    /** [synthesize] for the 9/7 filter, on fixed-point values. */
    private fun synthesizeFixed(ll: FixedGrid, res: Resolution, prec: Int): FixedGrid {
        val x0 = res.x0; val y0 = res.y0; val x1 = res.x1; val y1 = res.y1
        val w = x1 - x0; val h = y1 - y0
        if (w <= 0 || h <= 0) return FixedGrid(x0, y0, x1, y1, LongArray(0))
        val a = LongArray(w * h)
        val lw = ll.x1 - ll.x0
        val first = firstOf(res, w, 0, ll.x0, ll.y0)
        for (y in 0 until ll.y1 - ll.y0) for (x in 0 until lw) a[first + y * 2 * w + 2 * x] = ll.data[y * lw + x]
        for (band in res.bands) dequantize(band, prec, a, firstOf(res, w, band.orient, band.x0, band.y0), 2, 2 * w)

        for (y in 0 until h) liftFixed(a, y * w, w, x0 and 1)
        if (!liftFixedColumns(a, w, h, y0 and 1)) {
            throw ImageDecodeException("JPEG 2000: wavelet samples beyond the range of the 9/7 transform")
        }
        return FixedGrid(x0, y0, x1, y1, a)
    }

    /** One 2D 5/3 synthesis level: LL = [ll] + res.bands (HL/LH/HH) -> next LL. */
    private fun synthesize(ll: SubbandGrid, res: Resolution): SubbandGrid {
        val x0 = res.x0; val y0 = res.y0; val x1 = res.x1; val y1 = res.y1
        val w = x1 - x0; val h = y1 - y0
        if (w <= 0 || h <= 0) return SubbandGrid(x0, y0, x1, y1, IntArray(0))
        val a = IntArray(w * h)
        fun scatter(orient: Int, bx0: Int, by0: Int, bw: Int, bh: Int, data: IntArray) {
            val first = firstOf(res, w, orient, bx0, by0)
            for (y in 0 until bh) for (x in 0 until bw) a[first + y * 2 * w + 2 * x] = data[y * bw + x]
        }
        scatter(0, ll.x0, ll.y0, ll.x1 - ll.x0, ll.y1 - ll.y0, ll.data)
        for (band in res.bands) scatter(band.orient, band.x0, band.y0, band.x1 - band.x0, band.y1 - band.y0, band.coeffs)

        // Horizontal pass on every row, then vertical on every column (T.800 F.3.4:
        // the order is interchangeable for these filters).
        for (y in 0 until h) lift1d(a, y * w, w, x0 and 1)
        liftColumns(a, w, h, y0 and 1)
        return SubbandGrid(x0, y0, x1, y1, a)
    }

    /**
     * In-place 1D synthesis over [n] interleaved samples of [x] from [at] on. Those at even
     * indices of the reference grid are low-pass and the others high-pass; [odd] is 1 when the
     * first one is high-pass. The symmetric extension gives a sample at an end its one neighbour twice.
     */
    internal fun lift1d(x: IntArray, at: Int, n: Int, odd: Int) {
        if (n <= 0) return
        if (n == 1) {
            // T.800 F.3.6 defines the singleton rule before selecting either
            // filter: an odd high-pass sample halves, including fixed-point 9/7.
            if (odd != 0) x[at] = x[at] shr 1
            return
        }
        // 5/3: even then odd (T.800 F.3.8.2.1).
        val last = at + n - 1
        var i = at + odd
        if (i == at) { x[at] -= (2 * x[at + 1] + 2) shr 2; i += 2 }
        while (i < last) { x[i] -= (x[i - 1] + x[i + 1] + 2) shr 2; i += 2 }
        if (i == last) x[last] -= (2 * x[last - 1] + 2) shr 2
        i = at + 1 - odd
        if (i == at) { x[at] += (2 * x[at + 1]) shr 1; i += 2 }
        while (i < last) { x[i] += (x[i - 1] + x[i + 1]) shr 1; i += 2 }
        if (i == last) x[last] += (2 * x[last - 1]) shr 1
    }

    /**
     * [lift1d] down every column of the [w] by [h] samples [a]. A lifting step adds the rows above and
     * below into a row, so it runs along the rows, in memory order, and the steps follow each other a row
     * behind, so that one sweep over the image does them all while its rows are in the cache.
     */
    private fun liftColumns(a: IntArray, w: Int, h: Int, odd: Int) {
        if (h == 1) {
            if (odd != 0) for (x in 0 until w) a[x] = a[x] shr 1
            return
        }
        for (y in 1..h + 1) {
            val low = y - 1
            if (low < h && low and 1 == odd) {
                val r = low * w
                val up = (if (low == 0) 1 else low - 1) * w
                val down = (if (low == h - 1) h - 2 else low + 1) * w
                for (x in 0 until w) a[r + x] -= (a[up + x] + a[down + x] + 2) shr 2
            }
            val high = y - 2
            if (high >= 0 && high and 1 != odd) {
                val r = high * w
                val up = (if (high == 0) 1 else high - 1) * w
                val down = (if (high == h - 1) h - 2 else high + 1) * w
                for (x in 0 until w) a[r + x] += (a[up + x] + a[down + x]) shr 1
            }
        }
    }

    /** [lift1d] for the 9/7 filter, on fixed-point values (T.800 F.3.8.2.2). */
    internal fun liftFixed(x: LongArray, at: Int, n: Int, odd: Int) {
        if (n <= 0) return
        if (n == 1) {
            // T.800 F.3.6 defines the singleton rule before selecting either
            // filter: an odd high-pass sample halves, including fixed-point 9/7.
            if (odd != 0) x[at] = x[at] shr 1
            return
        }
        for (i in 0 until n) {
            val k = if (i and 1 == odd) K_FIX else INV_K_FIX
            x[at + i] = (x[at + i] * k) shr FIX_SHIFT
        }
        val last = at + n - 1
        for (s in STEPS_FIX.indices) {
            val k = STEPS_FIX[s]
            var i = at + (odd xor (s and 1))
            if (i == at) { x[at] += (2 * x[at + 1] * k) shr FIX_SHIFT; i += 2 }
            while (i < last) { x[i] += ((x[i - 1] + x[i + 1]) * k) shr FIX_SHIFT; i += 2 }
            if (i == last) x[last] += (2 * x[last - 1] * k) shr FIX_SHIFT
        }
    }

    /** [liftFixed] down every column, as [liftColumns] does it; false when a sample leaves [MAX_FIXED]. */
    private fun liftFixedColumns(a: LongArray, w: Int, h: Int, odd: Int): Boolean {
        // Negative once a sample lies outside.
        var range = 0L
        if (h == 1) {
            for (x in 0 until w) {
                if (odd != 0) a[x] = a[x] shr 1
                range = range or (a[x] + MAX_FIXED) or (MAX_FIXED - a[x])
            }
            return range >= 0
        }
        for (y in 0 until h + STEPS_FIX.size) {
            if (y < h) {
                val k = if (y and 1 == odd) K_FIX else INV_K_FIX
                for (i in y * w until (y + 1) * w) a[i] = (a[i] * k) shr FIX_SHIFT
            }
            for (s in STEPS_FIX.indices) {
                val row = y - 1 - s
                if (row < 0 || row >= h || row and 1 != odd xor (s and 1)) continue
                val k = STEPS_FIX[s]
                val r = row * w
                val up = (if (row == 0) 1 else row - 1) * w
                val down = (if (row == h - 1) h - 2 else row + 1) * w
                for (x in 0 until w) a[r + x] += ((a[up + x] + a[down + x]) * k) shr FIX_SHIFT
            }
            val done = y - STEPS_FIX.size
            if (done >= 0) for (i in done * w until (done + 1) * w) range = range or (a[i] + MAX_FIXED) or (MAX_FIXED - a[i])
        }
        return range >= 0
    }

    // The lifting parameters of the 9/7 filter (T.800 Table F.4), which the forward transform of the encoder shares.
    internal const val ALPHA_97 = -1.586134342059924
    internal const val BETA_97 = -0.052980118572961
    internal const val GAMMA_97 = 0.882911075530934
    internal const val DELTA_97 = 0.443506852043971
    internal const val K_97 = 1.230174104914001

    private const val FIX_SHIFT = 16
    private val K_FIX = (K_97 * (1 shl FIX_SHIFT)).toLong()
    private val INV_K_FIX = ((1.0 / K_97) * (1 shl FIX_SHIFT)).toLong()

    /** The factors of the four lifting steps in their order, the first and third on the low-pass samples. */
    private val STEPS_FIX = doubleArrayOf(DELTA_97, GAMMA_97, BETA_97, ALPHA_97).let { f -> LongArray(4) { (-f[it] * (1 shl FIX_SHIFT)).toLong() } }

    // ---- inverse MCT + assembly ---------------------------------------------------

    /**
     * The inverse multiple-component transform of the first three tile-components into [rounded],
     * when they share a geometry: the RCT on integers (G.2), or the ICT on the 9/7 fixed-point
     * samples (G.3), rounded once after it.
     */
    private fun applyInverseMct(samples: List<TileSamples>, reversible: Boolean, rounded: Array<IntArray?>) {
        val (a, b, c) = samples
        if (a.w != b.w || a.w != c.w || a.h != b.h || a.h != c.h) return
        val n = a.w * a.h
        if (reversible) { // RCT (G.2)
            val y = a.rounded(); val u = b.rounded(); val v = c.rounded()
            val r = IntArray(n); val g = IntArray(n); val bl = IntArray(n)
            for (i in 0 until n) {
                val gv = y[i] - ((u[i] + v[i]) shr 2)
                r[i] = v[i] + gv
                g[i] = gv
                bl[i] = u[i] + gv
            }
            rounded[0] = r; rounded[1] = g; rounded[2] = bl
            return
        }
        // ICT (G.3), with its factors in 1/65536ths: each output carries FRACT + 16 fractional
        // bits until the one rounding. Samples are first clipped to MAX_SAMPLE, far outside any
        // display range, so the products stay inside a Long.
        val y = a.fixedPoint(); val u = b.fixedPoint(); val v = c.fixedPoint()
        val half = 1L shl (FRACT + 15)
        val r = IntArray(n); val g = IntArray(n); val bl = IntArray(n)
        for (i in 0 until n) {
            val yv = y[i].coerceIn(-MAX_SAMPLE, MAX_SAMPLE) shl 16
            val uv = u[i].coerceIn(-MAX_SAMPLE, MAX_SAMPLE)
            val vv = v[i].coerceIn(-MAX_SAMPLE, MAX_SAMPLE)
            r[i] = ((yv + ICT_RV * vv + half) shr (FRACT + 16)).toInt()
            g[i] = ((yv - ICT_GU * uv - ICT_GV * vv + half) shr (FRACT + 16)).toInt()
            bl[i] = ((yv + ICT_BU * uv + half) shr (FRACT + 16)).toInt()
        }
        rounded[0] = r; rounded[1] = g; rounded[2] = bl
    }

    // T.800 G.3's ICT factors, in 1/65536ths.
    private val ICT_RV = (1.402 * 65536).roundToLong()
    private val ICT_GU = (0.34413 * 65536).roundToLong()
    private val ICT_GV = (0.71414 * 65536).roundToLong()
    private val ICT_BU = (1.772 * 65536).roundToLong()

    /**
     * The color stage's output: 8-bit samples, gray or RGB, and an 8-bit opacity plane or null;
     * with a wide assembly, the same samples at 16 bits as well.
     */
    private class Assembled(
        val width: Int, val height: Int, val channels: Int,
        val color8: ByteArray, val alpha8: ByteArray?,
        val color16: ShortArray?, val alpha16: ShortArray?,
    ) {
        fun result() = Result(width, height, if (channels == 3) "DeviceRGB" else "DeviceGray", color8, alpha8)

        fun wide(): KiteBitmap16 {
            val color = color16!!
            val alpha = alpha16
            if (alpha == null) return KiteBitmap16(width, height, channels, color)
            val n = channels + 1
            val out = ShortArray(width * height * n)
            for (i in 0 until width * height) {
                for (k in 0 until channels) out[i * n + k] = color[i * channels + k]
                out[i * n + channels] = alpha[i]
            }
            return KiteBitmap16(width, height, n, out)
        }
    }

    /**
     * The components through the JP2 header's palette, channel definitions and colour space
     * (Annex I.5.3), as [Jp2Color.plan] lays them out, converted to gray or RGB, with an opacity
     * channel as the alpha plane: in 8-bit samples, and with [wide] in 16-bit ones too.
     *
     * A 16-bit sample keeps every bit of a component up to 16 bits deep, replicated into the low
     * bits as PNG widens a sample, so its high byte is the 8-bit sample. A component of fewer than
     * 8 bits has fewer levels than 8 bits hold, so its 16-bit sample is the 8-bit one repeated. A
     * value the color stage computes, a CMYK conversion or a premultiplied color divided by its
     * opacity, is computed at 16 bits and kept in the high byte of its 8-bit result, so that
     * `KiteBitmap16.toBitmap` always gives what the 8-bit decode gives.
     */
    private fun assemble(rec: Reconstruction, wide: Boolean): Assembled = assemble(PlaneGrid(rec), rec.jp2.boxes, wide)

    /**
     * The components of a decode on the image grid, before any colour stage: [sample] of component
     * `c` at image position (x, y), [precision] its bit depth.
     */
    private interface Grid {
        val components: Int
        val width: Int
        val height: Int
        fun precision(c: Int): Int
        fun sample(c: Int, x: Int, y: Int): Int

        /** The samples of component [c] row by row, when it has one for each image position, else null. */
        fun plane(c: Int): IntArray? = null
    }

    /**
     * The reconstructed planes. Sample k of a component lies at k times its subsampling on the reference
     * grid (B.2), and a sample covers the positions up to the next one, so an image that starts between
     * two chroma samples takes its first columns from the one before. That one lies outside the image and
     * is not in the file, so sampling clamps to the plane and repeats its edge (#258).
     */
    private class PlaneGrid(private val rec: Reconstruction) : Grid {
        override val components: Int get() = rec.s.comps
        override val width: Int get() = rec.width
        override val height: Int get() = rec.height
        override fun precision(c: Int): Int = rec.s.prec[c]
        override fun sample(c: Int, x: Int, y: Int): Int {
            return rec.planes[c][rows[c][y] * rec.planeW[c] + columns[c][x]]
        }

        override fun plane(c: Int): IntArray? = rec.planes[c].takeIf {
            rec.s.dx[c] == 1 && rec.s.dy[c] == 1 && rec.planeW[c] == width && rec.planeH[c] == height
        }

        private val columns = Array(components) { c -> nearest(rec.s.xosiz, width, rec.s.dx[c], rec.planeX0[c], rec.planeW[c]) }
        private val rows = Array(components) { c -> nearest(rec.s.yosiz, height, rec.s.dy[c], rec.planeY0[c], rec.planeH[c]) }

        /** The plane's column or row, of [size] from [first] on, for each of [n] image positions from [origin] on. */
        private fun nearest(origin: Int, n: Int, step: Int, first: Int, size: Int): IntArray {
            val start = ceilShift(origin, rec.drop)
            return IntArray(n) { ((start + it) / step - first).coerceIn(0, size - 1) }
        }
    }

    /** The 8 bits of a [prec]-bit sample, as the colour stage narrows one. */
    private fun to8(v: Int, prec: Int): Int = when {
        prec == 8 -> v
        prec > 8 -> v shr (prec - 8)
        else -> v * 255 / ((1 shl prec) - 1)
    }.coerceIn(0, 255)

    private fun assemble(grid: Grid, boxes: Jp2Color.Boxes, wide: Boolean): Assembled {
        val imgW = grid.width
        val imgH = grid.height
        val plan = Jp2Color.plan(boxes, grid.components)
        val palette = boxes.palette

        fun value(ch: Jp2Color.Channel, x: Int, y: Int): Int {
            val v = grid.sample(ch.component, x, y)
            if (ch.column < 0) return v
            // Indices past the palette clamp to it, as OpenJPEG's opj_jp2_apply_pclr clamps them.
            return palette!!.values[ch.column][v.coerceIn(0, palette.entries - 1)]
        }
        fun precision(ch: Jp2Color.Channel): Int = if (ch.column < 0) grid.precision(ch.component) else palette!!.depth[ch.column]
        fun to16(v: Int, prec: Int): Int = when {
            prec >= 16 -> v.coerceIn(0, 0xFFFF)
            prec >= 8 -> v.coerceIn(0, (1 shl prec) - 1).let { (it shl (16 - prec)) or (it shr (2 * prec - 16)) }
            else -> to8(v, prec) * 257
        }
        fun within(v16: Long, v8: Int): Short = v16.coerceIn((v8 shl 8).toLong(), ((v8 shl 8) or 0xFF).toLong()).toInt().toShort()

        val colors = plan.colors
        val precs = IntArray(colors.size) { precision(colors[it]) }
        val n = if (plan.space == Jp2Color.Space.GRAY) 1 else 3
        val out = ByteArray(imgW * imgH * n)
        val out16 = if (wide) ShortArray(imgW * imgH * n) else null
        val samples = IntArray(colors.size)
        val rgb = IntArray(3)
        val lab = if (plan.space == Jp2Color.Space.LAB) Jp2Lab(boxes.colors.first { it.enumerated == 14 }.lab, precs) else null

        /** The channel's samples row by row where nothing has to be looked up for each, else null. */
        fun direct(ch: Jp2Color.Channel): IntArray? = if (ch.column < 0) grid.plane(ch.component) else null
        val planes = if (plan.space == Jp2Color.Space.GRAY || plan.space == Jp2Color.Space.RGB) List(n) { direct(colors[it]) } else emptyList()
        val plain = planes.isNotEmpty() && planes.all { it != null }
        if (plain) for (k in 0 until n) {
            val plane = planes[k]!!
            val prec = precs[k]
            for (i in 0 until imgW * imgH) out[i * n + k] = to8(plane[i], prec).toByte()
            if (out16 != null) for (i in 0 until imgW * imgH) out16[i * n + k] = to16(plane[i], prec).toShort()
        }
        if (!plain) for (y in 0 until imgH) for (x in 0 until imgW) {
            for (k in colors.indices) samples[k] = value(colors[k], x, y)
            val o = (y * imgW + x) * n
            when (plan.space) {
                Jp2Color.Space.GRAY -> {
                    out[o] = to8(samples[0], precs[0]).toByte()
                    out16?.set(o, to16(samples[0], precs[0]).toShort())
                }
                Jp2Color.Space.RGB -> for (k in 0 until 3) {
                    out[o + k] = to8(samples[k], precs[k]).toByte()
                    out16?.set(o + k, to16(samples[k], precs[k]).toShort())
                }
                Jp2Color.Space.SYCC, Jp2Color.Space.ESYCC -> {
                    if (plan.space == Jp2Color.Space.SYCC) syccToRgb(samples[0], samples[1], samples[2], precs[0], rgb)
                    else esyccToRgb(samples[0], samples[1], samples[2], precs[0], rgb)
                    for (k in 0 until 3) {
                        out[o + k] = to8(rgb[k], precs[0]).toByte()
                        out16?.set(o + k, to16(rgb[k], precs[0]).toShort())
                    }
                }
                Jp2Color.Space.CMYK -> {
                    // OpenJPEG's color_cmyk_to_rgb: each ink's share left uncovered, times the black's,
                    // truncated to 8 bits.
                    val kMax = (1L shl precs[3]) - 1
                    val k = kMax - samples[3]
                    for (c in 0 until 3) {
                        val max = (1L shl precs[c]) - 1
                        val v8 = (255L * (max - samples[c]) * k / (max * kMax)).toInt().coerceIn(0, 255)
                        out[o + c] = v8.toByte()
                        out16?.set(o + c, within(65535L * (max - samples[c]) * k / (max * kMax), v8))
                    }
                }
                Jp2Color.Space.CMY -> for (k in 0 until 3) {
                    val v = ((1 shl precs[k]) - 1) - samples[k]
                    out[o + k] = to8(v, precs[k]).toByte()
                    out16?.set(o + k, to16(v, precs[k]).toShort())
                }
                Jp2Color.Space.LAB -> {
                    val linear = lab!!.linearSrgb(samples)
                    for (k in 0 until 3) {
                        val e = Jp2Lab.encode(linear[k])
                        val v8 = (e * 255.0 + 0.5).toInt()
                        out[o + k] = v8.toByte()
                        out16?.set(o + k, within((e * 65535.0 + 0.5).toLong(), v8))
                    }
                }
            }
        }
        val alphaChannel = plan.alpha
        var alpha16: ShortArray? = null
        val alpha = if (alphaChannel != null) {
            val p = precision(alphaChannel)
            if (wide) alpha16 = ShortArray(imgW * imgH)
            ByteArray(imgW * imgH).also { ab ->
                for (y in 0 until imgH) for (x in 0 until imgW) {
                    val v = value(alphaChannel, x, y)
                    ab[y * imgW + x] = to8(v, p).toByte()
                    alpha16?.set(y * imgW + x, to16(v, p).toShort())
                }
            }
        } else null
        if (alpha != null && plan.premultiplied) {
            // Premultiplied opacity (cdef type 2): the result holds straight alpha, so divide it out.
            for (i in 0 until imgW * imgH) {
                val a = alpha[i].toInt() and 0xFF
                val a16 = alpha16?.let { it[i].toLong() and 0xFFFF }
                for (k in 0 until n) {
                    val c = out[i * n + k].toInt() and 0xFF
                    val v8 = if (a == 0) 0 else minOf(255, (c * 255 + a / 2) / a)
                    out[i * n + k] = v8.toByte()
                    if (out16 != null && a16 != null) {
                        val c16 = out16[i * n + k].toLong() and 0xFFFF
                        out16[i * n + k] = within(if (a16 == 0L) 0L else minOf(65535L, (c16 * 65535 + a16 / 2) / a16), v8)
                    }
                }
            }
        }
        return Assembled(imgW, imgH, n, out, alpha, out16, alpha16)
    }

    // T.800-family YCC conversions with OpenJPEG's color.c factors. e-sYCC works in fixed point: each
    // product in 1/2^20ths, truncated toward zero where OpenJPEG casts to int.
    private fun fix(v: Double): Long = kotlin.math.round(v * (1 shl 20)).toLong()

    /**
     * sYCC (enumerated 18) to RGB, as OpenJPEG's sycc_to_rgb: chroma centred on 2^(prec - 1), each
     * product formed in double precision as C promotes `0.344 * (float)cb`, and truncated toward
     * zero. Fixed point at 2^20 rounds the factors enough to land a 12-bit product on the other
     * side of an integer (#107); a double holds every product of a 16-bit sample exactly as C does.
     */
    private fun syccToRgb(y: Int, cb: Int, cr: Int, prec: Int, out: IntArray) {
        val offset = 1 shl (prec - 1)
        val max = (1 shl prec) - 1
        val u = (cb - offset).toDouble()
        val v = (cr - offset).toDouble()
        out[0] = (y + (1.402 * v).toInt()).coerceIn(0, max)
        out[1] = (y - (0.344 * u + 0.714 * v).toInt()).coerceIn(0, max)
        out[2] = (y + (1.772 * u).toInt()).coerceIn(0, max)
    }

    private val ESYCC = longArrayOf(
        fix(0.0000368), fix(1.40199), fix(1.0003), fix(0.344125), fix(0.7141128), fix(0.999823), fix(1.77204), fix(0.000008),
    )

    /** e-sYCC (enumerated 24) to RGB, as OpenJPEG's color_esycc_to_rgb: rounded half up, then clipped. */
    private fun esyccToRgb(y: Int, cb: Int, cr: Int, prec: Int, out: IntArray) {
        val offset = 1 shl (prec - 1)
        val max = (1 shl prec) - 1
        val yy = y.toLong() shl 20
        val u = (cb - offset).toLong()
        val v = (cr - offset).toLong()
        val half = 1L shl 19
        fun round(x: Long): Int = (if (x >= 0) x shr 20 else -((-x) shr 20)).toInt()
        out[0] = round(yy - ESYCC[0] * u + ESYCC[1] * v + half).coerceIn(0, max)
        out[1] = round(ESYCC[2] * y - ESYCC[3] * u - ESYCC[4] * v + half).coerceIn(0, max)
        out[2] = round(ESYCC[5] * y + ESYCC[6] * u - ESYCC[7] * v + half).coerceIn(0, max)
    }
}
