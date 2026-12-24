package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.internal.FrameGuard
import io.github.yuroyami.imagekodec.internal.FrameHook
import io.github.yuroyami.imagekodec.internal.keptPixels
import io.github.yuroyami.imagekodec.internal.kept
import io.github.yuroyami.imagekodec.internal.ofCanvas
import io.github.yuroyami.archivekodec.ArchiveException
import io.github.yuroyami.archivekodec.codec.lzw.Lzw
import io.github.yuroyami.archivekodec.codec.lzw.LzwOptions
import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.ByteReader

/**
 * GIF87a/89a decoder, ported against `stb_image.h`'s `stbi__gif_load_next` and
 * giflib's `DGifSlurp`, with the GIF89a spec + NETSCAPE2.0 extension note as
 * ground truth. Full container support:
 *
 *  - variable-width LZW through ArchiveKodec's `Lzw`, including mid-stream CLEAR
 *    codes and the "deferred clear" files that keep emitting 12-bit codes on a
 *    full dictionary, and data of the code size 1 that the spec rules out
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

    private const val MAX_DIMENSION = 1 shl 16       // GIF fields are u16 anyway
    private const val MAX_TOTAL_PIXELS = 1L shl 28   // largest canvas; frames are counted against the input size

    /**
     * Decodes at most [maxFrames] frames and reads nothing past the last of them.
     *
     * [cancellationCheck], when given, runs after each frame is composited and
     * may throw (e.g. `CoroutineContext.ensureActive`) to abandon a decode whose
     * result no longer matters: a fast-scrolled-away Coil request stops burning
     * CPU after at most one more frame instead of finishing the whole file.
     */
    fun decode(
        data: ByteArray,
        maxFrames: Int,
        cancellationCheck: (() -> Unit)? = null,
        frameHook: FrameHook? = null,
    ): KiteAnimation {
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
        if (width.toLong() * height > MAX_TOTAL_PIXELS) {
            throw ImageDecodeException("GIF: ${width}x$height exceeds safety limits")
        }
        if (!Budget.fits(width, height, data.size)) {
            throw ImageDecodeException("GIF: ${width}x$height cannot come from ${data.size} bytes")
        }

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
                    if (fw == 0 || fh == 0) throw ImageDecodeException("GIF: empty frame rect")
                // A frame may stick out of the screen, so its size is a field of its own to
                // check. The Long comparison inside `fits` keeps `fw * fh` from wrapping below.
                if (!Budget.fits(fw, fh, data.size)) {
                    throw ImageDecodeException("GIF: frame ${fw}x$fh cannot come from ${data.size} bytes")
                }

                    val localTable: IntArray? = if (fPacked and 0x80 != 0) {
                        readColorTable(r, sizeBits = (fPacked and 0x07) + 1)
                    } else null
                    val table = localTable ?: globalTable
                        ?: throw ImageDecodeException("GIF: frame has no local color table and no global one exists")
                    val interlaced = fPacked and 0x40 != 0

                    // Every frame composites onto the whole canvas and keeps one frame, so count both
                    // before the LZW decode and the disposal copy.
                    guard.keep(frames.size + 1, width, height)
                    guard.add(width.toLong() * height)

                    val minCodeSize = r.u8()
                    val compressed = readSubBlocks(r)
                    var indices = lzwDecode(compressed, minCodeSize, fw * fh)
                    if (interlaced) indices = deinterlace(indices, fw, fh)

                    // Disposal 3 needs the pre-draw canvas back afterwards.
                    val before = if (disposal == 3) canvas.copyOf() else null

                    // Draw the frame rect onto the canvas; transparent indices leave
                    // the underlying canvas pixel alone. Out-of-screen parts of the
                    // rect (malformed but real) are clipped.
                    for (row in 0 until fh) {
                        val y = fy + row
                        if (y >= height) break
                        var src = row * fw
                        var dst = y * width + fx
                        for (col in 0 until fw) {
                            if (fx + col >= width) break
                            val idx = indices[src].toInt() and 0xFF
                            if (idx != transparentIndex) {
                                if (idx >= table.size) {
                                    throw ImageDecodeException("GIF: color index $idx outside ${table.size}-entry table")
                                }
                                canvas[dst] = table[idx]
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
                    if (frames.size == maxFrames) return KiteAnimation(width, height, frames, loopCount)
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
        return KiteAnimation(width, height, frames, loopCount)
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

    private fun readSubBlocks(r: ByteReader): ByteArray {
        val parts = ArrayList<ByteArray>()
        var total = 0
        while (true) {
            val len = r.u8()
            if (len == 0) break
            val part = r.bytes(len)
            parts.add(part)
            total += len
        }
        val out = ByteArray(total)
        var at = 0
        for (p in parts) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }

    private fun skipSubBlocks(r: ByteReader) {
        while (true) {
            val len = r.u8()
            if (len == 0) break
            r.skip(len)
        }
    }

    /**
     * GIF's LZW, decoded by ArchiveKodec. Decodes exactly [expected] indices. Surplus compressed
     * data is ignored (real encoders pad), and a shortfall is a decode error.
     */
    private fun lzwDecode(input: ByteArray, minCodeSize: Int, expected: Int): ByteArray {
        if (minCodeSize == 1) return lzwDecodeOneBit(input, expected)
        if (minCodeSize < 2 || minCodeSize > 8) {
            throw ImageDecodeException("GIF: LZW minimum code size $minCodeSize out of range")
        }
        val options = LzwOptions.gif(minCodeSize).copy { expectedSize = expected.toLong() }
        return try {
            Lzw.decode(input, options).output
        } catch (e: ArchiveException) {
            throw ImageDecodeException("GIF: ${e.message}", e)
        }
    }

    /**
     * LZW data of code size 1. The specification asks for 2 even for two colours, and ArchiveKodec
     * reads no less, but some writers count the bits of the table (#291). The rules are the same: 2
     * clears, 3 ends, and codes start at 2 bits. The first pixel fills the 2 bits, so the code after
     * it has 3, as ffmpeg reads it. ImageMagick 6 reads that one at 2 bits and fails on such a file.
     *
     * An entry is a phrase and the pixel after it, which stand next to each other in the output, so
     * the table holds places in the output and no strings.
     */
    private fun lzwDecodeOneBit(input: ByteArray, expected: Int): ByteArray {
        val out = ByteArray(expected)
        val start = IntArray(4096)
        val length = IntArray(4096)
        var next = 4
        var width = 2
        var lastStart = 0
        var lastLength = 0                          // 0 after a clear, when no phrase came before
        var at = 0
        var pos = 0
        var held = 0
        var bits = 0
        while (at < expected) {
            while (held < width) {
                if (pos == input.size) throw ImageDecodeException("GIF: LZW data ends after $at of $expected pixels")
                bits = bits or ((input[pos++].toInt() and 0xFF) shl held)
                held += 8
            }
            val code = bits and ((1 shl width) - 1)
            bits = bits ushr width
            held -= width
            when (code) {
                2 -> {
                    next = 4
                    width = 2
                    lastLength = 0
                    continue
                }
                3 -> throw ImageDecodeException("GIF: LZW data ends after $at of $expected pixels")
            }
            // Added before the code is read, as the code may name this entry.
            if (lastLength > 0 && next < 4096) {
                start[next] = lastStart
                length[next++] = lastLength + 1
            }
            if (code >= next) throw ImageDecodeException("GIF: LZW code $code is not defined yet")
            val from = at
            if (code < 2) {
                out[at++] = code.toByte()
            } else {
                // Byte by byte, since an entry can reach into the pixels it is about to write.
                for (i in 0 until minOf(length[code], expected - at)) out[at++] = out[start[code] + i]
            }
            lastStart = from
            lastLength = at - from
            if (next == 1 shl width && width < 12) width++
        }
        return out
    }

    /** Undo the 4-pass interlace: storage order → natural row order. */
    private fun deinterlace(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(src.size)
        var srcRow = 0
        for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
            var y = start
            while (y < h) {
                src.copyInto(out, y * w, srcRow * w, (srcRow + 1) * w)
                srcRow++
                y += step
            }
        }
        return out
    }
}
