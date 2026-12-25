package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.codec.GifLooping.subBlocks
import io.github.yuroyami.imagekodec.internal.FrameGuard
import io.github.yuroyami.imagekodec.internal.DecodedFrames
import io.github.yuroyami.imagekodec.internal.FrameHook
import io.github.yuroyami.imagekodec.internal.Salvage
import io.github.yuroyami.imagekodec.internal.keptPixels
import io.github.yuroyami.imagekodec.internal.kept
import io.github.yuroyami.imagekodec.internal.ofCanvas
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.ByteReader

/**
 * GIF87a/89a decoder, ported against `stb_image.h`'s `stbi__gif_load_next` and
 * giflib's `DGifSlurp`, with the GIF89a spec + NETSCAPE2.0 extension note as
 * ground truth. Full container support:
 *
 *  - variable-width LZW, including mid-stream CLEAR codes, the "deferred clear" files
 *    that keep emitting 12-bit codes on a full dictionary, and data of the code size 1 that
 *    the spec rules out
 *  - global and per-frame local color tables
 *  - 4-pass interlacing
 *  - full animation compositing: frame rects offset into the logical screen,
 *    transparency holes, and all three disposal methods (keep / restore-to-
 *    background / restore-to-previous)
 *  - frame delays (normalised like browsers: ≤1 cs → 100 ms) and the NETSCAPE
 *    loop count
 *
 * Compositing starts from a fully transparent canvas and "restore to background"
 * clears to transparent: what every modern renderer does; the spec's literal
 * background-color-index fill hasn't been honoured by anyone in decades.
 * Frames are presented as full composited canvases, so playback is just
 * "draw frame N, wait delay N".
 */
internal object GifDecoder {

    /**
     * Why a frame of [width] by [height] cannot come from a file of [size] bytes, or null. A frame may stick out of
     * the screen, so its size needs a check of its own, which also keeps the product of the sides within an Int.
     */
    internal fun frameRefusal(width: Int, height: Int, size: Int): String? = when {
        width == 0 || height == 0 -> "GIF: empty frame rect"
        !Budget.fits(width, height, size) -> "GIF: frame ${width}x$height cannot come from $size bytes"
        else -> null
    }

    /** The pixels that one frame of [fw] by [fh] takes to decode and draw on a screen of [width] by [height]. */
    internal fun frameWork(width: Int, height: Int, fw: Int, fh: Int): Long = maxOf(width.toLong() * height, fw.toLong() * fh)

    /**
     * Decodes at most [maxFrames] frames and reads nothing past the last of them.
     *
     * [cancellationCheck], when given, runs every few thousand LZW codes and after each
     * frame is composited, and may throw (e.g. `CoroutineContext.ensureActive`) to abandon a
     * decode whose result no longer matters, such as a fast-scrolled-away Coil request.
     *
     * With [salvage], which goes with a [maxFrames] of 1, a fault in the data of the frame goes there,
     * and the frame has the rows that can be read.
     */
    fun decode(
        data: ByteArray,
        maxFrames: Int,
        cancellationCheck: (() -> Unit)? = null,
        frameHook: FrameHook? = null,
        salvage: Salvage? = null,
    ): DecodedFrames {
        val r = ByteReader(data)

        // --- header + logical screen descriptor --------------------------------
        val magic = r.bytes(6).decodeToString()
        if (magic != "GIF87a" && magic != "GIF89a") {
            throw ImageDecodeException("not a GIF: bad magic \"$magic\"")
        }
        var width = r.u16le()
        var height = r.u16le()
        val packed = r.u8()
        r.skip(2)   // background color index + pixel aspect ratio: compositing ignores both
        val globalTable: IntArray? = if (packed and 0x80 != 0) {
            readColorTable(r, sizeBits = (packed and 0x07) + 1)
        } else null

        if (width == 0 || height == 0) {
            firstFrame(ByteReader(data, r.pos))?.let { (right, bottom) ->
                if (width == 0) width = right
                if (height == 0) height = bottom
            }
        }
        if (width == 0 || height == 0) throw ImageDecodeException("GIF: zero dimension ${width}x$height")
        Budget.refusal("GIF", width, height, data.size)?.let { throw ImageDecodeException(it) }

        // --- block loop ---------------------------------------------------------
        val canvas = IntArray(width * height)        // starts fully transparent
        val guard = FrameGuard.inputRelative("GIF", data.size, 8, frameHook.keptPixels(width, height))
        val frames = ArrayList<KiteFrame>()
        var loopCount = 1L                           // no NETSCAPE extension = play once

        // Pending graphic-control state; applies to the next image only.
        var disposal = 0
        var delayCs = 0
        var transparentIndex = -1

        while (true) {
            // A missing trailer is recoverable only at a block boundary after
            // a complete frame. Reads inside blocks retain their bounds checks.
            if (r.remaining == 0 && frames.isNotEmpty()) break
            when (val block = r.u8()) {
                0x2C -> {   // image descriptor
                    val fx = r.u16le()
                    val fy = r.u16le()
                    val fw = r.u16le()
                    val fh = r.u16le()
                    val fPacked = r.u8()
                    frameRefusal(fw, fh, data.size)?.let { throw ImageDecodeException(it) }

                    val localTable: IntArray? = if (fPacked and 0x80 != 0) {
                        readColorTable(r, sizeBits = (fPacked and 0x07) + 1)
                    } else null
                    val table = localTable ?: globalTable
                        ?: throw ImageDecodeException("GIF: frame has no local color table and no global one exists")
                    val interlaced = fPacked and 0x40 != 0

                    // Every frame keeps one canvas, and its work is the canvas or its own rectangle, which
                    // may stick out of the screen: count both before the LZW decode and the disposal copy.
                    guard.keep(frames.size + 1, width, height)
                    guard.add(frameWork(width, height, fw, fh))

                    val minCodeSize = r.u8()
                    val compressed = r.subBlocks(salvage?.let { s -> { e -> s.report(e) } })
                    var indices = lzwDecode(compressed, minCodeSize, fw * fh, cancellationCheck, salvage)
                    val stored = indices.size / fw
                    if (stored < fh) indices = indices.copyOf(fw * fh)
                    if (interlaced) indices = deinterlace(indices, fw, fh)
                    // The rows of the frame that the data reaches.
                    val there = if (stored < fh) BooleanArray(fh).also { rowsInOrder(fh, interlaced) { y, at -> it[y] = at < stored } } else null
                    salvage?.start(height)

                    // Disposal 3 needs the pre-draw canvas back afterwards.
                    val before = if (disposal == 3) canvas.copyOf() else null

                    // Draw the frame rect onto the canvas; transparent indices leave
                    // the underlying canvas pixel alone. Out-of-screen parts of the
                    // rect (malformed but real) are clipped.
                    for (row in 0 until fh) {
                        val y = fy + row
                        if (y >= height) break
                        if (there != null && !there[row]) {
                            salvage!!.lose(y)
                            continue
                        }
                        var src = row * fw
                        var dst = y * width + fx
                        for (col in 0 until fw) {
                            if (fx + col >= width) break
                            val idx = indices[src].toInt() and 0xFF
                            if (idx != transparentIndex) {
                                if (idx < table.size) {
                                    canvas[dst] = table[idx]
                                } else {
                                    val e = ImageDecodeException("GIF: color index $idx outside ${table.size}-entry table")
                                    if (salvage == null) throw e
                                    salvage.report(e)
                                    salvage.lose(y)
                                }
                            }
                            src++; dst++
                        }
                    }

                    frames.add(
                        frameHook.kept(
                            KiteFrame(
                                bitmap = frameHook.ofCanvas(width, height, canvas),
                                delayMillis = if (delayCs <= 1) 100 else delayCs * 10,
                                delayRawCentiseconds = delayCs,
                            ),
                        ),
                    )
                    if (frames.size == maxFrames) return DecodedFrames(width, height, frames, loopCount)
                    cancellationCheck?.invoke()

                    // Dispose AFTER presenting, preparing the canvas for the next frame.
                    when (disposal) {
                        2 -> {   // restore to background = clear the frame's rect to transparent
                            for (row in 0 until fh) {
                                val y = fy + row
                                if (y >= height) break
                                var dst = y * width + fx
                                for (col in 0 until fw) {
                                    if (fx + col >= width) break
                                    canvas[dst++] = 0
                                }
                            }
                        }
                        3 -> before!!.copyInto(canvas)
                        // 0/1 (and the undefined 4..7): leave the canvas as drawn
                    }

                    // Graphic control applies to exactly one image.
                    disposal = 0; delayCs = 0; transparentIndex = -1
                }

                0x21 -> {   // extension
                    when (r.u8()) {
                        0xF9 -> {   // graphic control
                            if (r.u8() != 4) throw ImageDecodeException("GIF: graphic control block size != 4")
                            val p = r.u8()
                            disposal = (p ushr 2) and 0x07
                            delayCs = r.u16le()
                            val t = r.u8()
                            transparentIndex = if (p and 1 != 0) t else -1
                            if (r.u8() != 0) throw ImageDecodeException("GIF: graphic control not terminated")
                        }
                        0xFF -> {   // application extension
                            GifLooping.readApplication(r)?.let { loopCount = it }
                        }
                        else -> skipSubBlocks(r)   // comment (0xFE), plain text (0x01), unknown
                    }
                }

                0x3B -> break   // trailer

                else -> throw ImageDecodeException("GIF: unexpected block 0x${block.toString(16)} at offset ${r.pos - 1}")
            }
        }

        if (frames.isEmpty()) throw ImageDecodeException("GIF: no image data before trailer")
        return DecodedFrames(width, height, frames, loopCount)
    }

    // -------------------------------------------------------------------------

    /**
     * The right and bottom edge of the first frame after [r], or null when there is none. Some old
     * writers leave a side of the screen at 0, and Pillow gives it this edge (#291).
     */
    private fun firstFrame(r: ByteReader): Pair<Int, Int>? {
        while (true) {
            when (r.u8()) {
                0x2C -> {
                    val x = r.u16le()
                    val y = r.u16le()
                    return x + r.u16le() to y + r.u16le()
                }
                0x21 -> { r.skip(1); skipSubBlocks(r) }
                else -> return null
            }
        }
    }

    private fun readColorTable(r: ByteReader, sizeBits: Int): IntArray {
        val entries = 1 shl sizeBits
        val raw = r.bytes(entries * 3)
        return IntArray(entries) { i ->
            (0xFF shl 24) or
                ((raw[i * 3].toInt() and 0xFF) shl 16) or
                ((raw[i * 3 + 1].toInt() and 0xFF) shl 8) or
                (raw[i * 3 + 2].toInt() and 0xFF)
        }
    }

    private fun skipSubBlocks(r: ByteReader) {
        while (true) {
            val len = r.u8()
            if (len == 0) break
            r.skip(len)
        }
    }

    /**
     * GIF's LZW (GIF89a appendix F). Decodes exactly [expected] indices. Surplus compressed data is
     * ignored (real encoders pad), and a shortfall is a decode error. With
     * [salvage] the error goes there, and the indices before it come back. It is not ArchiveKodec's
     * `Lzw`, which decodes a frame in one call that nothing can stop (#227).
     *
     * A code stands for a phrase and the index after it, which are next to each other in the
     * output, so the table holds places in the output and no strings.
     *
     * The specification asks for a code size of 2 even for two colours, but some writers count the bits
     * of the table and write 1 (#291). The same rules read it: 2 clears, 3 ends and codes start at 2
     * bits. The first pixel fills the 2 bits, so the code after it has 3, as ffmpeg reads it.
     * ImageMagick 6 reads that one at 2 bits and fails on such a file.
     */
    internal fun lzwDecode(input: ByteArray, minCodeSize: Int, expected: Int, cancel: (() -> Unit)?, salvage: Salvage? = null): ByteArray {
        if (minCodeSize < 1 || minCodeSize > 8) {
            throw ImageDecodeException("GIF: LZW minimum code size $minCodeSize out of range")
        }
        val clear = 1 shl minCodeSize
        val out = ByteArray(expected)
        fun upTo(size: Int, message: String): ByteArray {
            val e = ImageDecodeException(message)
            if (salvage == null) throw e
            salvage.report(e)
            return out.copyOf(size)
        }
        val start = IntArray(MAX_CODES)
        val length = IntArray(MAX_CODES)
        var next = clear + 2
        var width = minCodeSize + 1
        var lastStart = 0
        var lastLength = 0                       // 0 after a clear, when no phrase came before
        var at = 0
        var pos = 0
        var buffer = 0
        var bits = 0
        var untilCheck = 0
        while (at < expected) {
            if (untilCheck-- == 0) {
                cancel?.invoke()
                untilCheck = CHECK_CODES
            }
            while (bits < width) {
                if (pos == input.size) return upTo(at, "GIF: LZW data ends after $at of $expected pixels")
                buffer = buffer or ((input[pos++].toInt() and 0xFF) shl bits)
                bits += 8
            }
            val code = buffer and ((1 shl width) - 1)
            buffer = buffer ushr width
            bits -= width
            if (code == clear) {
                next = clear + 2
                width = minCodeSize + 1
                lastLength = 0
                continue
            }
            if (code == clear + 1) return upTo(at, "GIF: LZW data ends after $at of $expected pixels")
            // Added before the code is looked up, since the code may be this very entry.
            if (lastLength > 0 && next < MAX_CODES) {
                start[next] = lastStart
                length[next++] = lastLength + 1
            }
            if (code >= next) return upTo(at, "GIF: LZW code $code is not defined yet")
            lastStart = at
            if (code < clear) {
                out[at++] = code.toByte()
            } else {
                // Byte by byte, since an entry can reach into the indices it is about to write.
                var from = start[code]
                val end = minOf(at + length[code], expected)
                while (at < end) out[at++] = out[from++]
            }
            lastLength = at - lastStart
            if (next == 1 shl width && width < 12) width++
        }
        return out
    }

    private const val MAX_CODES = 4096

    /** LZW codes between two cancellation checks. */
    private const val CHECK_CODES = 4096

    /** Undo the 4-pass interlace: storage order → natural row order. */
    private fun deinterlace(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(src.size)
        rowsInOrder(h, interlaced = true) { y, at -> src.copyInto(out, y * w, at * w, (at + 1) * w) }
        return out
    }

    /** Runs [visit] with each of [h] rows and its place in the stored data. */
    private inline fun rowsInOrder(h: Int, interlaced: Boolean, visit: (y: Int, at: Int) -> Unit) {
        var at = 0
        for ((start, step) in if (interlaced) listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2) else listOf(0 to 1)) {
            for (y in start until h step step) visit(y, at++)
        }
    }
}
