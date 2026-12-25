package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.imagekodec.GifEncodeOptions
import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.flate.ByteArrayBuilder

/**
 * GIF89a encoder: colour quantisation, optional error-diffusion dithering, and a
 * the variable-width LZW compressor of ArchiveKodec (`Lzw`). Writes stills and animations through the
 * same path, because in GIF a still simply is an animation of one frame.
 *
 * **Palette.** GIF allows 256 colours per table, so the encoder counts the
 * distinct colours across every frame first. If they fit, the palette is those
 * exact colours and the encode is lossless. If not, a median-cut quantiser
 * splits the colour cloud along its longest axis until it has the budget, and
 * each entry becomes the pixel-weighted mean of its box: the classic Heckbert
 * algorithm, which stays cheap and, unlike a fixed web palette, spends its
 * entries where the image actually has colour.
 *
 * **Transparency.** GIF alpha is one bit. Pixels at or under 50% alpha take a
 * reserved transparent index; everything else is treated as opaque. That single
 * index costs one palette slot and is only reserved when a frame needs it, or in an
 * animation, for the pixels that do not change.
 *
 * **Dithering.** Floyd-Steinberg error diffusion, on by default, and skipped
 * automatically when the palette is exact (there is no error to diffuse). It
 * runs in integer arithmetic so every target produces byte-identical output.
 *
 * **Animation.** One global colour table shared by all frames, a NETSCAPE2.0
 * loop block, and per-frame delays. Frames arrive as full composited canvases, and
 * each one after the first is written as the rectangle that differs from the one
 * before, its unchanged pixels transparent, over a canvas that stays (#290). A GIF
 * cannot draw a clear pixel over an opaque one, so where the next frame needs that,
 * the rectangle grows to take those pixels in and is disposed to the background.
 */
internal object GifEncoder {

    private const val MAX_SIDE = 65535                // width and height are 16-bit fields
    private const val TRANSPARENT_CUTOFF = 128       // alpha < this becomes the transparent index

    fun encode(bitmap: KiteBitmap, options: GifEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray =
        write(listOf(bitmap), intArrayOf(0), loopCount = 1, animated = false, options, metadata, cancel)

    fun encode(animation: KiteAnimation, options: GifEncodeOptions, metadata: ImageMetadata, cancel: (() -> Unit)?): ByteArray {
        val frames = animation.frames.map { it.bitmap }
        val delays = delaysCs(animation.frames)
        return write(frames, delays, animation.loopCount, animated = frames.size > 1, options, metadata, cancel)
    }

    /**
     * The delay each frame states. The total is rounded, not each delay, so that a loop keeps its
     * length. A player shows 0 and 1 for 100 ms, so 2 is the least. What a shorter frame overruns by
     * is taken back from later ones, but none loses a whole centisecond to it: a pause that follows a
     * thousand short frames has to stay a pause.
     */
    private fun delaysCs(frames: List<KiteFrame>): IntArray {
        // The milliseconds still to state: less than 0 after a frame that was too short.
        var owed = 0L
        return IntArray(frames.size) { i ->
            val millis = frames[i].delayMillis
            val raw = frames[i].delayRawCentiseconds
            when {
                // What a GIF states for "as fast as possible" goes back as it was.
                millis == 100 && raw in 0..1 -> raw
                // A still that came through decodeAnimation has no delay to keep.
                millis == 0 && frames.size == 1 -> 0
                else -> {
                    owed += millis
                    val delay = maxOf(2L, millis / 10L, (owed + 5) / 10)
                    owed -= delay * 10
                    if (delay > 0xFFFF) owed = 0
                    minOf(delay, 0xFFFF).toInt()
                }
            }
        }
    }

    // --- container --------------------------------------------------------------

    private fun write(
        frames: List<KiteBitmap>,
        delaysCs: IntArray,
        loopCount: Long,
        animated: Boolean,
        options: GifEncodeOptions,
        metadata: ImageMetadata,
        cancel: (() -> Unit)?,
    ): ByteArray {
        require(loopCount in 0L..65_536L) { "GIF total play count must be in 0..65536" }
        val width = frames[0].width
        val height = frames[0].height
        require(width <= MAX_SIDE && height <= MAX_SIDE) {
            "GIF stores each side in 16 bits, so ${width}x$height is larger than $MAX_SIDE"
        }

        val quant = quantise(frames, cancel)
        val out = ByteArrayBuilder(width * height / 2 + 1024)

        // --- header + logical screen descriptor ---------------------------------
        out.append("GIF89a".encodeToByteArray())
        out.u16(width)
        out.u16(height)
        // Global colour table present, 8-bit colour resolution, table size exponent.
        out.append((0x80 or (7 shl 4) or (quant.tableBits - 1)).toByte())
        out.append(0)                                    // background colour index
        out.append(0)                                    // pixel aspect ratio: none

        val tableSize = 1 shl quant.tableBits
        for (i in 0 until tableSize) {
            val c = if (i < quant.palette.size) quant.palette[i] else 0
            out.append(((c ushr 16) and 0xFF).toByte())
            out.append(((c ushr 8) and 0xFF).toByte())
            out.append((c and 0xFF).toByte())
        }

        // --- NETSCAPE2.0 looping ------------------------------------------------
        if (loopCount != 1L) {
            out.append(0x21.toByte()); out.append(0xFF.toByte()); out.append(11)
            out.append("NETSCAPE2.0".encodeToByteArray())
            out.append(3); out.append(1)
            out.u16(if (loopCount == 0L) 0 else (loopCount - 1).toInt())
            out.append(0)
        }

        // --- metadata (#186) ----------------------------------------------------
        // The ICC profile in sub-blocks after its identifier (ICC.1:2022, B.6).
        MetadataIo.describing(metadata, MetadataIo.RGB).icc?.let { profile ->
            out.append(0x21.toByte()); out.append(0xFF.toByte()); out.append(11)
            out.append(MetadataIo.GIF_ICC.encodeToByteArray())
            writeSubBlocks(out, profile)
        }
        // The XMP packet raw, then a trailer of 1, 255 down to 0 and the block end, so that a reader
        // of sub-blocks steps through the packet and lands on the end (XMP Part 3, 1.1.2).
        metadata.xmp?.let { packet ->
            out.append(0x21.toByte()); out.append(0xFF.toByte()); out.append(11)
            out.append(MetadataIo.GIF_XMP.encodeToByteArray())
            out.append(packet.encodeToByteArray())
            out.append(1)
            for (v in 255 downTo 0) out.append(v)
            out.append(0)
        }

        // --- frames -------------------------------------------------------------
        val minCodeSize = maxOf(2, quant.tableBits)
        val canvas = Box(0, 0, width, height)
        // What a player shows before the frame, clear pixels as 0. A still draws over nothing.
        val shown = if (animated) IntArray(width * height) else null
        for ((index, frame) in frames.withIndex()) {
            val argb = frame.argb
            var box = if (shown == null || index == 0) canvas else boxOf(width, height) { flat(argb[it]) != shown[it] } ?: Box(0, 0, 1, 1)
            // After the last frame comes the first again, and not every player empties its canvas for it.
            val following = if (animated && quant.hasClear) frames[(index + 1) % frames.size].argb else null
            val cleared = following?.let { boxOf(width, height) { i -> flat(argb[i]) != 0 && flat(it[i]) == 0 } }
            if (cleared != null) box = box.with(cleared)

            var indices = map(frame, shown, box, quant, options.dither, cancel)
            var data = Lzw.encode(indices, LzwOptions.gif(minCodeSize))
            // A reader may refuse a file that is small for its pixels, as a guard against bombs, and
            // GifDecoder does. A frame of the whole canvas, as good as empty, always pays for itself.
            if (width.toLong() * height * (index + 1) > maxOf(Budget.MIN_PIXELS, (out.size.toLong() + data.size) * Budget.EXPANSION)) {
                box = canvas
                indices = map(frame, shown, box, quant, options.dither, cancel)
                data = Lzw.encode(indices, LzwOptions.gif(minCodeSize))
            }

            // Graphic control extension: disposal, delay, transparent index. The index is declared only
            // where it matters, so that an opaque animation does not declare transparency. ffmpeg
            // clears a disposed frame to the background colour without it, and Pillow shows the clear
            // pixels of every frame as black when the first one does not declare it.
            val disposal = if (cleared != null) 2 else if (animated) 1 else 0
            val transparent = quant.transparentIndex >= 0 &&
                (cleared != null || (index == 0 && quant.hasClear) || quant.transparentIndex.toByte() in indices)
            val packed = (disposal shl 2) or (if (transparent) 1 else 0)
            out.append(0x21.toByte()); out.append(0xF9.toByte()); out.append(4)
            out.append(packed.toByte())
            out.u16(delaysCs[index])
            out.append((if (transparent) quant.transparentIndex else 0).toByte())
            out.append(0)

            // Image descriptor: no local table, not interlaced.
            out.append(0x2C.toByte())
            out.u16(box.x); out.u16(box.y)
            out.u16(box.width); out.u16(box.height)
            out.append(0)

            out.append(minCodeSize.toByte())
            writeSubBlocks(out, data)

            if (shown == null) continue
            for (y in box.y until box.y + box.height) for (i in y * width + box.x until y * width + box.x + box.width) {
                shown[i] = if (cleared != null) 0 else flat(argb[i])
            }
        }

        out.append(0x3B.toByte())                        // trailer
        return out.toByteArray()
    }

    /** A rectangle of the canvas. */
    private class Box(val x: Int, val y: Int, val width: Int, val height: Int) {
        /** The smallest box around this one and [other]. */
        fun with(other: Box): Box {
            val left = minOf(x, other.x)
            val top = minOf(y, other.y)
            return Box(left, top, maxOf(x + width, other.x + other.width) - left, maxOf(y + height, other.y + other.height) - top)
        }
    }

    /** The smallest box around the pixels of a [width] by [height] canvas that [hit] holds for, or null for none. */
    private inline fun boxOf(width: Int, height: Int, hit: (Int) -> Boolean): Box? {
        var top = -1
        var bottom = -1
        var left = width
        var right = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!hit(y * width + x)) continue
                if (top < 0) top = y
                bottom = y
                if (x < left) left = x
                if (x > right) right = x
            }
        }
        return if (top < 0) null else Box(left, top, right - left + 1, bottom - top + 1)
    }

    /** What a GIF can show of [p]: an opaque colour, or 0. */
    private fun flat(p: Int): Int = if ((p ushr 24) < TRANSPARENT_CUTOFF) 0 else p or (0xFF shl 24)

    private fun ByteArrayBuilder.u16(v: Int) {
        append((v and 0xFF).toByte())
        append(((v ushr 8) and 0xFF).toByte())
    }

    private fun ByteArrayBuilder.append(v: Int) = append((v and 0xFF).toByte())

    /** Split [data] into the format's ≤255-byte sub-blocks, terminated by an empty one. */
    private fun writeSubBlocks(out: ByteArrayBuilder, data: ByteArray) {
        var at = 0
        while (at < data.size) {
            val n = minOf(255, data.size - at)
            out.append(n.toByte())
            out.append(data, at, n)
            at += n
        }
        out.append(0)
    }

    // --- quantisation -----------------------------------------------------------

    private class Quantised(
        val palette: IntArray,          // 0xRRGGBB entries
        val transparentIndex: Int,      // -1 when there is none
        val hasClear: Boolean,          // true when a frame has a clear pixel
        val tableBits: Int,             // log2 of the padded table size, 1..8
        val exact: Boolean,             // true when no colour was approximated
    ) {
        val nearest = NearestEntry(palette)
    }

    private fun quantise(frames: List<KiteBitmap>, cancel: (() -> Unit)?): Quantised {
        var needsTransparent = false
        val histogram = ColourCounts()
        for (frame in frames) {
            for (y in 0 until frame.height) {
                if (y and 15 == 0) cancel?.invoke()
                for (i in y * frame.width until (y + 1) * frame.width) {
                    val p = frame.argb[i]
                    if ((p ushr 24) < TRANSPARENT_CUTOFF) needsTransparent = true else histogram.add(p and 0x00FFFFFF)
                }
            }
        }
        // An all-transparent image still needs one colour so the table is legal.
        if (histogram.size == 0) histogram.add(0)

        // An animation has an index for the pixels that do not change, unless its colours fill the
        // table: it is better exact than small, and writes those pixels again.
        val reserve = needsTransparent || (frames.size > 1 && histogram.size != 256)
        val budget = if (reserve) 255 else 256
        val exact = histogram.size <= budget
        histogram.pack()

        val palette: IntArray = if (exact) {
            // Sorted so the same input always produces the same file.
            histogram.colours.copyOf(histogram.size).apply { sort() }
        } else {
            medianCut(histogram.colours, histogram.counts, histogram.size, budget, cancel)
        }

        val transparentIndex = if (reserve) palette.size else -1
        val used = palette.size + if (reserve) 1 else 0
        // Never smaller than four entries: the LZW minimum code size is 2, and a
        // table of 2 with 4 root codes trips decoders that assume they match.
        var bits = 2
        while ((1 shl bits) < used) bits++
        if (bits > 8) bits = 8

        return Quantised(palette, transparentIndex, needsTransparent, bits, exact)
    }

    /**
     * How many pixels have each colour, in an open-addressing table of two arrays: a photo has a
     * colour of its own for most pixels, and a map would box every one of them (#289).
     */
    private class ColourCounts {
        var colours = IntArray(1 shl 10)
            private set
        var counts = IntArray(1 shl 10)             // 0 marks a free slot
            private set
        var size = 0
            private set

        fun add(rgb: Int) {
            val slot = slotOf(rgb)
            if (counts[slot] > 0) {
                if (counts[slot] < Int.MAX_VALUE) counts[slot]++
                return
            }
            colours[slot] = rgb
            counts[slot] = 1
            size++
            if (size > colours.size / 4 * 3) grow()
        }

        private fun slotOf(rgb: Int): Int {
            // Fibonacci hashing: the top bits of the product depend on every bit of the colour.
            var slot = (rgb * -0x61C88647) ushr (32 - colours.size.countTrailingZeroBits())
            while (counts[slot] != 0 && colours[slot] != rgb) slot = (slot + 1) and (colours.size - 1)
            return slot
        }

        private fun grow() {
            val oldColours = colours
            val oldCounts = counts
            colours = IntArray(oldColours.size * 2)
            counts = IntArray(oldColours.size * 2)
            for (i in oldColours.indices) {
                if (oldCounts[i] == 0) continue
                val slot = slotOf(oldColours[i])
                colours[slot] = oldColours[i]
                counts[slot] = oldCounts[i]
            }
        }

        /** Moves the [size] entries to the front of both arrays. Nothing can be added after that. */
        fun pack() {
            var to = 0
            for (i in counts.indices) {
                if (counts[i] == 0) continue
                colours[to] = colours[i]
                counts[to] = counts[i]
                to++
            }
        }
    }

    /**
     * Heckbert median cut of the first [size] of [colors], which are distinct and [counts] pixels
     * each; it reorders both arrays. Boxes hold a slice of the list; the box with the longest channel
     * range is split at the median of that channel until the budget is met or no box can be split
     * further. Each surviving box contributes its pixel-count-weighted mean colour.
     */
    private fun medianCut(colors: IntArray, counts: IntArray, size: Int, budget: Int, cancel: (() -> Unit)?): IntArray {
        class Box(var from: Int, var to: Int) {          // [from, to)
            var rMin = 0; var rMax = 0
            var gMin = 0; var gMax = 0
            var bMin = 0; var bMax = 0
            var pixels = 0L

            fun measure() {
                rMin = 255; rMax = 0; gMin = 255; gMax = 0; bMin = 255; bMax = 0
                pixels = 0
                for (i in from until to) {
                    val c = colors[i]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    if (r < rMin) rMin = r; if (r > rMax) rMax = r
                    if (g < gMin) gMin = g; if (g > gMax) gMax = g
                    if (b < bMin) bMin = b; if (b > bMax) bMax = b
                    pixels += counts[i]
                }
            }

            /** Longest axis: 0 = red, 1 = green, 2 = blue. */
            fun axis(): Int {
                val dr = rMax - rMin
                val dg = gMax - gMin
                val db = bMax - bMin
                return if (dr >= dg && dr >= db) 0 else if (dg >= db) 1 else 2
            }

            fun span(): Int = maxOf(rMax - rMin, gMax - gMin, bMax - bMin)
        }

        val boxes = ArrayList<Box>(budget)
        boxes.add(Box(0, size).also { it.measure() })

        while (boxes.size < budget) {
            cancel?.invoke()
            // Split the box that is both splittable and widest; ties go to the one
            // holding more pixels, which keeps the choice deterministic.
            var best: Box? = null
            for (b in boxes) {
                if (b.to - b.from < 2 || b.span() == 0) continue
                if (best == null || b.span() > best.span() ||
                    (b.span() == best.span() && b.pixels > best.pixels)
                ) {
                    best = b
                }
            }
            val box = best ?: break

            val cut = split(colors, counts, box.from, box.to, box.axis(), box.pixels)
            val right = Box(cut, box.to)
            box.to = cut
            box.measure()
            right.measure()
            boxes.add(right)
        }

        return IntArray(boxes.size) { i ->
            val b = boxes[i]
            var r = 0L; var g = 0L; var bl = 0L; var n = 0L
            for (j in b.from until b.to) {
                val c = colors[j]
                val w = counts[j].toLong()
                r += ((c ushr 16) and 0xFF) * w
                g += ((c ushr 8) and 0xFF) * w
                bl += (c and 0xFF) * w
                n += w
            }
            if (n == 0L) 0 else {
                (((r + n / 2) / n).toInt() shl 16) or
                    (((g + n / 2) / n).toInt() shl 8) or
                    ((bl + n / 2) / n).toInt()
            }
        }
    }

    /**
     * Parts a slice of [colors] at the pixel median of channel [axis] and gives the start of the upper
     * part: the median by pixels, not by distinct colours, so a big flat area keeps its own box.
     * Colours of equal channel value part by the rest of the colour, so the parts do not depend on the
     * order of the slice. The median is found a byte at a time from counts of 256 values, which costs
     * three passes where a sort takes the logarithm of the slice.
     */
    private fun split(colors: IntArray, counts: IntArray, from: Int, to: Int, axis: Int, pixels: Long): Int {
        val weights = LongArray(256)
        var median = 0                              // its leading bytes, one more after each pass
        var below = 0L                              // the pixels of every key under it
        for (shift in 16 downTo 0 step 8) {
            weights.fill(0)
            for (i in from until to) {
                val k = key(colors[i], axis)
                if (k ushr (shift + 8) == median) weights[(k ushr shift) and 0xFF] += counts[i].toLong()
            }
            var v = 0
            while ((below + weights[v]) * 2 < pixels) below += weights[v++]
            median = (median shl 8) or v
        }

        var low = from
        var high = to - 1
        while (low <= high) {
            if (key(colors[low], axis) <= median) low++ else swap(colors, counts, low, high--)
        }
        if (low < to) return low
        // The median is the last colour. The upper part cannot be empty, so it gets that one alone.
        for (i in from until to) if (key(colors[i], axis) == median) swap(colors, counts, i, to - 1)
        return to - 1
    }

    private fun swap(colors: IntArray, counts: IntArray, i: Int, j: Int) {
        val color = colors[i]; colors[i] = colors[j]; colors[j] = color
        val count = counts[i]; counts[i] = counts[j]; counts[j] = count
    }

    /** [color] with its channel [axis] moved to the top byte, the other two behind it in their order. */
    private fun key(color: Int, axis: Int): Int = when (axis) {
        0 -> color
        1 -> ((color and 0xFF00) shl 8) or ((color ushr 8) and 0xFF00) or (color and 0xFF)
        else -> ((color and 0xFF) shl 16) or (color ushr 8)
    }

    // --- pixel → index mapping ---------------------------------------------------

    /**
     * The indices of [box] of [frame]. A pixel that is clear, or that [shown] has already, gets the
     * transparent index. Dithering passes such a pixel by: it keeps the error it was drawn with.
     */
    private fun map(
        frame: KiteBitmap, shown: IntArray?, box: Box, quant: Quantised, dither: Boolean, cancel: (() -> Unit)?,
    ): ByteArray {
        val w = box.width
        val h = box.height
        val out = ByteArray(w * h)
        val argb = frame.argb
        val transparent = quant.transparentIndex
        fun isHole(i: Int): Boolean {
            val p = flat(argb[i])
            return transparent >= 0 && (p == 0 || (shown != null && p == shown[i]))
        }

        val nearest = quant.nearest
        // An exact table has no error to spread, and each colour finds itself in it.
        if (!dither || quant.exact) {
            for (y in 0 until h) {
                if (y and 15 == 0) cancel?.invoke()
                for (x in 0 until w) {
                    val i = (box.y + y) * frame.width + box.x + x
                    val p = argb[i]
                    out[y * w + x] = if (isHole(i)) transparent.toByte() else nearest.of((p ushr 16) and 0xFF, (p ushr 8) and 0xFF, p and 0xFF).toByte()
                }
            }
            return out
        }

        // Floyd-Steinberg: 7/16 right, 3/16 below-left, 5/16 below, 1/16 below-right.
        var curr = IntArray(w * 3)
        var next = IntArray(w * 3)
        for (y in 0 until h) {
            if (y and 15 == 0) cancel?.invoke()
            next.fill(0)
            for (x in 0 until w) {
                val i = (box.y + y) * frame.width + box.x + x
                val p = argb[i]
                if (isHole(i)) {
                    out[y * w + x] = transparent.toByte()
                    continue
                }
                val r = clamp8(((p ushr 16) and 0xFF) + (curr[x * 3] shr 4))
                val g = clamp8(((p ushr 8) and 0xFF) + (curr[x * 3 + 1] shr 4))
                val b = clamp8((p and 0xFF) + (curr[x * 3 + 2] shr 4))

                val idx = nearest.of(r, g, b)
                out[y * w + x] = idx.toByte()
                val c = quant.palette[idx]
                // Errors stay in 1/16 units so the whole diffusion is integer maths.
                val er = (r - ((c ushr 16) and 0xFF)) shl 4
                val eg = (g - ((c ushr 8) and 0xFF)) shl 4
                val eb = (b - (c and 0xFF)) shl 4

                if (x + 1 < w) {
                    curr[(x + 1) * 3] += er * 7 / 16
                    curr[(x + 1) * 3 + 1] += eg * 7 / 16
                    curr[(x + 1) * 3 + 2] += eb * 7 / 16
                }
                if (x > 0) {
                    next[(x - 1) * 3] += er * 3 / 16
                    next[(x - 1) * 3 + 1] += eg * 3 / 16
                    next[(x - 1) * 3 + 2] += eb * 3 / 16
                }
                next[x * 3] += er * 5 / 16
                next[x * 3 + 1] += eg * 5 / 16
                next[x * 3 + 2] += eb * 5 / 16
                if (x + 1 < w) {
                    next[(x + 1) * 3] += er / 16
                    next[(x + 1) * 3 + 1] += eg / 16
                    next[(x + 1) * 3 + 2] += eb / 16
                }
            }
            val swap = curr; curr = next; next = swap
        }
        return out
    }

    private fun clamp8(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

    /**
     * The palette entry nearest to a colour, the lowest index of equals, so a colour of the palette
     * maps to itself. A scan of 256 entries for each pixel is too slow, so the colours lie in a grid
     * of 32 cells a channel, and a cell lists the entries that can be nearest to a colour inside it:
     * those no farther from the nearest corner of the cell than some entry is from its farthest. That
     * is a handful of them, found when a pixel first lands in the cell. One entry for a whole cell is
     * not enough: a screenshot or a gradient has dozens of its colours in one (#288).
     */
    private class NearestEntry(private val palette: IntArray) {
        private val cells = IntArray(1 shl 15)      // where the list of a cell starts in lists, 0 while it has none
        private var lists = IntArray(4096)          // each list: how many entries, then the entries in order
        private var used = 1
        private val closest = IntArray(palette.size)

        fun of(r: Int, g: Int, b: Int): Int {
            val key = ((r and 0xF8) shl 7) or ((g and 0xF8) shl 2) or (b ushr 3)
            var at = cells[key]
            if (at == 0) {
                at = list(r and 0xF8, g and 0xF8, b and 0xF8)
                cells[key] = at
            }
            val end = at + lists[at]
            var best = 0
            var bestDistance = Int.MAX_VALUE
            while (at < end) {
                val i = lists[++at]
                val c = palette[i]
                val dr = r - ((c ushr 16) and 0xFF)
                val dg = g - ((c ushr 8) and 0xFF)
                val db = b - (c and 0xFF)
                val d = dr * dr + dg * dg + db * db
                if (d < bestDistance) {
                    bestDistance = d
                    best = i
                }
            }
            return best
        }

        /** Lists the entries for the cell whose lowest colour is [r], [g], [b], and gives the start of the list. */
        private fun list(r: Int, g: Int, b: Int): Int {
            var reach = Int.MAX_VALUE
            for (i in palette.indices) {
                val c = palette[i]
                val dr = ((c ushr 16) and 0xFF) - r
                val dg = ((c ushr 8) and 0xFF) - g
                val db = (c and 0xFF) - b
                closest[i] = near(dr) + near(dg) + near(db)
                reach = minOf(reach, far(dr) + far(dg) + far(db))
            }
            if (used + palette.size >= lists.size) lists = lists.copyOf(lists.size * 2)
            val start = used++
            for (i in palette.indices) if (closest[i] <= reach) lists[used++] = i
            lists[start] = used - start - 1
            return start
        }

        /** The square of the least distance from [d] to 0..7, the side of a cell. */
        private fun near(d: Int): Int = if (d < 0) d * d else if (d > 7) (d - 7) * (d - 7) else 0

        /** The square of the greatest distance from [d] to 0..7. */
        private fun far(d: Int): Int = if (d < 4) (7 - d) * (7 - d) else d * d
    }
}
