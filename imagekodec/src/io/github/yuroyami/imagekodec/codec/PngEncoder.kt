package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.archivekodec.checksum.Crc32
import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.PngEncodeOptions
import io.github.yuroyami.imagekodec.internal.flate.ByteArrayBuilder
import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.math.abs

/**
 * PNG and APNG encoder (lodepng as the structural reference, libpng's filter heuristic).
 *
 * Output shape of the calls without options: 8-bit truecolor; color type 6 (RGBA)
 * when any pixel carries alpha, color type 2 (RGB) otherwise. Per row, all five
 * filters are tried and the one with the minimal sum of absolute differences wins
 * (the classic libpng "MSAD" heuristic) before the stream goes through ArchiveKodec's
 * zlib deflate. That output is pinned byte for byte; [PngWriter] writes every other
 * colour type, depth and interlace when a caller passes options (#182).
 *
 * An animation is written as APNG (PNG Third Edition): the first frame is the default
 * image, so a reader without APNG support shows it, and every later frame is the
 * rectangle that changed since the one before it, as apngasm and ffmpeg write one.
 */
internal object PngEncoder {

    private const val DISPOSE_NONE = 0
    const val BLEND_SOURCE = 0
    const val BLEND_OVER = 1

    /** The filter strategy that picks a filter a row, by [filterRows]. */
    const val ADAPTIVE = 5

    val SIGNATURE: ByteArray get() = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun encode(bitmap: KiteBitmap, metadata: ImageMetadata?, cancel: (() -> Unit)?): ByteArray {
        // PNG allows a gray profile on the gray colour types alone (Third Edition, 11.3.2.3), so a gray
        // picture keeps its colours only as one of them (#283).
        if (MetadataIo.hasProfile(metadata, MetadataIo.GRAY) && bitmap.argb.all { (it and 0xFF) * 0x010101 == it and 0xFFFFFF }) {
            return PngWriter.encode(bitmap, PngEncodeOptions(), metadata!!, cancel)
        }
        val alpha = bitmap.hasTransparency()
        val out = ByteArrayBuilder(bitmap.width * bitmap.height + 128)
        header(out, bitmap.width, bitmap.height, alpha)
        // iCCP comes before the image data, and so does eXIf (PNG, Third Edition, 5.6, #129).
        if (metadata != null) for ((type, body) in MetadataIo.pngChunks(MetadataIo.describing(metadata, MetadataIo.RGB))) appendChunk(out, type, body)
        appendChunk(out, "IDAT", compressed(bitmap.argb, bitmap.width, 0, 0, bitmap.width, bitmap.height, alpha, null, cancel))
        appendChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /**
     * [animation] as an APNG whose frames read back as its composited frames, with their
     * delays and its loop count. A single frame is written as a plain PNG.
     *
     * Each frame after the first is the bounding box of what changed, left in place for the
     * next (dispose none). It replaces the canvas there (blend source), or, when every changed
     * pixel is opaque, is drawn over it with the unchanged pixels made transparent (blend
     * over), which compresses better where a few pixels change in a wide box; the smaller
     * of the two is kept.
     */
    fun encode(animation: KiteAnimation, cancel: (() -> Unit)?): ByteArray {
        val frames = animation.frames
        val width = animation.width
        val height = animation.height
        require(animation.loopCount in 0L..0xFFFFFFFFL) { "an APNG play count is a 32-bit value, not ${animation.loopCount}" }
        if (frames.size == 1) return encode(frames[0].bitmap, null, cancel)
        val alpha = frames.any { it.bitmap.hasTransparency() }
        val out = ByteArrayBuilder(width * height * 2 + 128)
        header(out, width, height, alpha)
        val actl = ByteArray(8)
        writeBe32(actl, 0, frames.size)
        writeBe32(actl, 4, animation.loopCount.toInt())
        appendChunk(out, "acTL", actl)
        var sequence = 0
        for ((index, frame) in frames.withIndex()) {
            val pixels = frame.bitmap.argb
            if (index == 0) {
                appendChunk(out, "fcTL", frameControl(sequence++, width, height, 0, 0, frame.delayMillis, BLEND_SOURCE))
                appendChunk(out, "IDAT", compressed(pixels, width, 0, 0, width, height, alpha, null, cancel))
                continue
            }
            val previous = frames[index - 1].bitmap.argb
            val box = changedBox(previous, pixels, width, height)
            val (x, y, w, h) = box
            var data = compressed(pixels, width, x, y, w, h, alpha, null, cancel)
            var blend = BLEND_SOURCE
            if (alpha && overIsExact(previous, pixels, width, box)) {
                val over = compressed(pixels, width, x, y, w, h, alpha, previous, cancel)
                if (over.size < data.size) {
                    data = over
                    blend = BLEND_OVER
                }
            }
            appendChunk(out, "fcTL", frameControl(sequence++, w, h, x, y, frame.delayMillis, blend))
            val fdat = ByteArray(4 + data.size)
            writeBe32(fdat, 0, sequence++)
            data.copyInto(fdat, 4)
            appendChunk(out, "fdAT", fdat)
        }
        appendChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun header(out: ByteArrayBuilder, w: Int, h: Int, alpha: Boolean) {
        out.append(SIGNATURE)
        val ihdr = ByteArray(13)
        writeBe32(ihdr, 0, w)
        writeBe32(ihdr, 4, h)
        ihdr[8] = 8
        ihdr[9] = (if (alpha) 6 else 2).toByte()
        appendChunk(out, "IHDR", ihdr)
    }

    /** The smallest box holding every pixel that differs, or one pixel when none does, as a frame cannot be empty. */
    internal fun changedBox(previous: IntArray, pixels: IntArray, width: Int, height: Int): IntArray {
        var top = -1
        var bottom = -1
        var left = width
        var right = -1
        for (y in 0 until height) {
            val row = y * width
            var first = -1
            var last = -1
            for (x in 0 until width) {
                if (pixels[row + x] != previous[row + x]) {
                    if (first < 0) first = x
                    last = x
                }
            }
            if (first < 0) continue
            if (top < 0) top = y
            bottom = y
            if (first < left) left = first
            if (last > right) right = last
        }
        if (top < 0) return intArrayOf(0, 0, 1, 1)
        return intArrayOf(left, top, right - left + 1, bottom - top + 1)
    }

    /** Whether drawing the box over the previous frame, unchanged pixels transparent, gives the frame exactly. */
    internal fun overIsExact(previous: IntArray, pixels: IntArray, width: Int, box: IntArray): Boolean {
        val (x0, y0, w, h) = box
        for (y in y0 until y0 + h) for (x in x0 until x0 + w) {
            val i = y * width + x
            if (pixels[i] != previous[i] && (pixels[i] ushr 24) != 0xFF) return false
        }
        return true
    }

    /**
     * fcTL: the frame's size, offset, delay to the millisecond where it fits, and how it is drawn.
     * Throws IllegalArgumentException for a delay that rounds past the 65,535 seconds its fields hold.
     */
    internal fun frameControl(sequence: Int, w: Int, h: Int, x: Int, y: Int, delayMillis: Int, blend: Int): ByteArray {
        val d = ByteArray(26)
        writeBe32(d, 0, sequence)
        writeBe32(d, 4, w)
        writeBe32(d, 8, h)
        writeBe32(d, 12, x)
        writeBe32(d, 16, y)
        val millis = delayMillis
        require(millis < 65_535_500) { "an APNG frame lasts at most 65535 seconds, not $millis ms" }
        val (num, den) = when {
            millis <= 0xFFFF -> millis to 1000
            (millis + 5) / 10 <= 0xFFFF -> (millis + 5) / 10 to 100
            else -> (millis + 500) / 1000 to 1
        }
        d[20] = (num ushr 8).toByte()
        d[21] = num.toByte()
        d[22] = (den ushr 8).toByte()
        d[23] = den.toByte()
        d[24] = DISPOSE_NONE.toByte()
        d[25] = blend.toByte()
        return d
    }

    /**
     * The zlib stream of the [w] by [h] box at ([x0], [y0]) of [argb], its rows [stride] apart,
     * filtered row by row. With [unchangedFrom], a pixel equal to that image's is written
     * transparent.
     */
    private fun compressed(
        argb: IntArray, stride: Int, x0: Int, y0: Int, w: Int, h: Int, alpha: Boolean, unchangedFrom: IntArray?, cancel: (() -> Unit)?,
    ): ByteArray {
        val bpp = if (alpha) 4 else 3
        val rowBytes = w * bpp
        val raw = ByteArray(h * rowBytes)
        var o = 0
        for (y in y0 until y0 + h) {
            if (y and 15 == 0) cancel?.invoke()
            for (x in x0 until x0 + w) {
                val i = y * stride + x
                val p = if (unchangedFrom != null && unchangedFrom[i] == argb[i]) 0 else argb[i]
                raw[o++] = ((p ushr 16) and 0xFF).toByte()
                raw[o++] = ((p ushr 8) and 0xFF).toByte()
                raw[o++] = (p and 0xFF).toByte()
                if (alpha) raw[o++] = ((p ushr 24) and 0xFF).toByte()
            }
        }

        val filtered = ByteArray(h * (1 + rowBytes))
        filterRows(raw, 0, h, rowBytes, bpp, ADAPTIVE, filtered, 0, cancel)
        cancel?.invoke()
        return Zlib.compress(filtered)
    }

    /**
     * The [rows] rows of [rowBytes] bytes at [rawAt] of [raw], each with its filter type byte
     * before it, into [out] at [outAt] (PNG, Third Edition, 9.2). [unit] is the bytes a pixel, or
     * 1 below 8 bits. A [strategy] of 0 to 4 puts that filter on every row; [ADAPTIVE] tries all
     * five on each row and keeps the one of least sum of absolute differences, the heuristic of
     * PNG, Third Edition, 12.8, ties going to the lower type.
     */
    internal fun filterRows(
        raw: ByteArray, rawAt: Int, rows: Int, rowBytes: Int, unit: Int, strategy: Int,
        out: ByteArray, outAt: Int, cancel: (() -> Unit)?,
    ) {
        val candidate = ByteArray(rowBytes)
        val best = ByteArray(rowBytes)
        for (y in 0 until rows) {
            cancel?.invoke()
            val rowOfs = rawAt + y * rowBytes
            val prevOfs = rowOfs - rowBytes
            val dst = outAt + y * (1 + rowBytes)
            if (strategy != ADAPTIVE) {
                filterRow(strategy, raw, rowOfs, prevOfs, y > 0, rowBytes, unit, out, dst + 1)
                out[dst] = strategy.toByte()
                continue
            }
            var bestFilter = 0
            var bestScore = Long.MAX_VALUE
            for (filter in 0..4) {
                val score = filterRow(filter, raw, rowOfs, prevOfs, y > 0, rowBytes, unit, candidate, 0)
                if (score < bestScore) {
                    bestScore = score
                    bestFilter = filter
                    candidate.copyInto(best)
                }
            }
            out[dst] = bestFilter.toByte()
            best.copyInto(out, dst + 1)
        }
    }

    /** One row through [filter] into [out] at [at], returning its sum of absolute differences, bytes read as signed. */
    private fun filterRow(
        filter: Int, raw: ByteArray, rowOfs: Int, prevOfs: Int, hasPrev: Boolean, rowBytes: Int, unit: Int,
        out: ByteArray, at: Int,
    ): Long {
        var score = 0L
        for (i in 0 until rowBytes) {
            val x = raw[rowOfs + i].toInt() and 0xFF
            val a = if (i >= unit) raw[rowOfs + i - unit].toInt() and 0xFF else 0
            val b = if (hasPrev) raw[prevOfs + i].toInt() and 0xFF else 0
            val c = if (hasPrev && i >= unit) raw[prevOfs + i - unit].toInt() and 0xFF else 0
            val v = when (filter) {
                0 -> x
                1 -> (x - a) and 0xFF
                2 -> (x - b) and 0xFF
                3 -> (x - ((a + b) ushr 1)) and 0xFF
                else -> {
                    val p = a + b - c
                    val pa = abs(p - a); val pb = abs(p - b); val pc = abs(p - c)
                    val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    (x - pred) and 0xFF
                }
            }
            out[at + i] = v.toByte()
            score += if (v < 128) v.toLong() else (256 - v).toLong()
        }
        return score
    }

    internal fun writeBe32(d: ByteArray, at: Int, v: Int) {
        d[at] = (v ushr 24).toByte()
        d[at + 1] = (v ushr 16).toByte()
        d[at + 2] = (v ushr 8).toByte()
        d[at + 3] = v.toByte()
    }

    internal fun appendChunk(out: ByteArrayBuilder, type: String, data: ByteArray) {
        val len = ByteArray(4)
        writeBe32(len, 0, data.size)
        out.append(len)
        val typeBytes = ByteArray(4) { type[it].code.toByte() }
        out.append(typeBytes)
        out.append(data)
        val crc = Crc32()
        crc.update(typeBytes)
        crc.update(data)
        val crcBytes = ByteArray(4)
        writeBe32(crcBytes, 0, crc.value().toInt())
        out.append(crcBytes)
    }
}
