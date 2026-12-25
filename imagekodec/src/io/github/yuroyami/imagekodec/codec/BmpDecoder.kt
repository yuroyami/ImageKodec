package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.ImageFormat
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.UnsupportedImageException
import io.github.yuroyami.imagekodec.internal.Budget
import io.github.yuroyami.imagekodec.internal.ByteReader
import io.github.yuroyami.imagekodec.internal.Salvage

/**
 * BMP (Windows DIB) decoder. Ported against `stb_image.h`'s `stbi__bmp_load` and
 * the commons-imaging BMP parser, and extended past both to cover the whole
 * uncompressed-and-RLE family:
 *
 *  - headers: BITMAPCOREHEADER (12, OS/2 v1), BITMAPINFOHEADER (40), the V2/V3
 *    mask extensions (52/56), OS/2 v2 (64, and its shortest form of 16) and
 *    BITMAPV4/V5 (108/124)
 *  - depths 1, 2, 4, 8 (palette), 16, 24 and 32 (direct colour)
 *  - compressions: BI_RGB, BI_RLE8, BI_RLE4 (runs, absolute mode, line-end,
 *    delta skips), BI_BITFIELDS and BI_ALPHABITFIELDS with arbitrary channel
 *    masks (any width, any position, scaled to 8 bits by the standard
 *    max-value ratio rather than a bit shift, so 5-bit 31 lands on 255)
 *  - bottom-up (positive height, the norm) and top-down (negative) row order
 *  - rows padded to 4-byte boundaries
 *  - legacy 32-bit BI_RGB with inferred alpha treats an all-zero alpha plane
 *    as opaque; an explicit alpha mask always preserves its samples
 *
 * Pixels an RLE stream never writes (a delta jump, or a row that ends early)
 * stay fully transparent. The format calls them undefined; leaving a hole is
 * what browsers do and it is the only choice that can't invent colour.
 *
 * BI_JPEG and BI_PNG hold a whole JPEG or PNG file as the pixel array, as
 * printer drivers and some Windows clipboard paths write them. [embedded] finds
 * that file and the JPEG or PNG decoder reads it, so the result is the embedded
 * image, whatever size the outer header gives (#17).
 *
 * OS/2 v2 shares only the compressions 0 to 2 with Windows. Its 3 is Huffman 1D and its
 * 4 is RLE24, neither of which decodes here (#287).
 */
internal object BmpDecoder {

    /** Bytes of an RLE stream between two cancellation checks. */
    private const val CHECK_BYTES = 8192

    private const val OS2_HEADER = 64
    private const val SHORT_OS2_HEADER = 16

    private const val BI_RGB = 0
    private const val BI_RLE8 = 1
    private const val BI_RLE4 = 2
    private const val BI_BITFIELDS = 3
    private const val BI_JPEG = 4
    private const val BI_PNG = 5
    private const val BI_ALPHABITFIELDS = 6

    /**
     * The JPEG or PNG file that a BI_JPEG or BI_PNG BMP in [data] holds as its pixel array, or null
     * for a BMP of any other compression. The file runs from bfOffBits to the end of the data, as
     * ImageMagick reads it: biSizeImage is not trusted, since both decoders stop at their own end
     * marker. It must sniff as the format the header declares, so a BI_PNG header cannot smuggle in
     * another format, and a BMP inside a BMP, which could nest until the stack ran out, is refused.
     */
    internal fun embedded(data: ByteArray): ByteArray? {
        val r = ByteReader(data, pos = 10)
        val offset = r.u32le()
        val dibSize = r.u32le()
        // A BITMAPCOREHEADER has no compression field, and an unknown header size is refused by decode.
        // An OS/2 v2 header has other compressions under these numbers.
        if (dibSize !in longArrayOf(40, 52, 56, 108, 124)) return null
        r.pos = 30
        val declared = when (r.u32le().toInt()) {
            BI_JPEG -> ImageFormat.JPEG
            BI_PNG -> ImageFormat.PNG
            else -> return null
        }
        if (offset < 14 + dibSize || offset >= data.size) {
            throw ImageDecodeException("BMP: the BI_${declared.name} pixel array at $offset lies outside the ${data.size} bytes")
        }
        val payload = data.copyOfRange(offset.toInt(), data.size)
        val found = ImageFormat.sniff(payload)
        if (found != declared) {
            throw ImageDecodeException("BMP: the pixel array of a BI_${declared.name} file holds ${found?.name ?: "no known format"}")
        }
        return payload
    }

    /** The name of [compression] in a header of [dibSize] bytes that this decoder does not read, or null when it does. */
    internal fun unsupportedCompression(dibSize: Int, compression: Int): String? = when {
        dibSize == OS2_HEADER && compression == 3 -> "OS/2 BMP with Huffman 1D compression"
        dibSize == OS2_HEADER && compression == 4 -> "OS/2 BMP with RLE24 compression"
        dibSize == OS2_HEADER && compression > 4 -> "OS/2 BMP compression $compression"
        compression == BI_RGB || compression == BI_RLE8 || compression == BI_RLE4 ||
            compression == BI_BITFIELDS || compression == BI_ALPHABITFIELDS -> null
        else -> "BMP compression $compression"
    }

    /**
     * The picture in [data]. [cancel] runs every 64 rows. With [salvage], a fault in the pixel array goes
     * there and the rows that can be read come back.
     */
    fun decode(data: ByteArray, cancel: (() -> Unit)? = null, salvage: Salvage? = null): KiteBitmap {
        val r = ByteReader(data)

        // BITMAPFILEHEADER: "BM", file size (unreliable, ignored), 2×u16 reserved,
        // u32 offset from file start to the pixel array.
        if (r.u8() != 'B'.code || r.u8() != 'M'.code) {
            throw ImageDecodeException("not a BMP: missing 'BM' magic")
        }
        embedded(data)?.let { file ->
            return if (ImageFormat.sniff(file) == ImageFormat.JPEG) JpegDecoder.decode(file, cancel = cancel) else PngDecoder.decode(file, cancel, salvage)
        }
        r.skip(8)
        val pixelOffset = r.u32le()

        // DIB header. Its first field is its own size, which selects the version.
        val dibStart = r.pos
        val dibSize = r.u32le().toInt()
        val core = dibSize == 12
        when (dibSize) {
            12, SHORT_OS2_HEADER, 40, 52, 56, OS2_HEADER, 108, 124 -> Unit
            else -> throw ImageDecodeException("BMP: unknown DIB header size $dibSize")
        }

        val width: Int
        val height: Int
        val topDown: Boolean
        val bpp: Int
        var compression = BI_RGB
        var clrUsed = 0

        if (core) {
            // OS/2 v1: 16-bit unsigned dimensions, no compression field at all.
            width = r.u16le()
            height = r.u16le()
            topDown = false
            if (r.u16le() != 1) throw ImageDecodeException("BMP: planes must be 1")
            bpp = r.u16le()
        } else {
            width = r.i32le()
            val rawHeight = r.i32le()
            topDown = rawHeight < 0
            height = if (topDown) -rawHeight else rawHeight
            if (r.u16le() != 1) throw ImageDecodeException("BMP: planes must be 1")
            bpp = r.u16le()
            // OS/2 v2 lets its header stop after any field, and the ones left out are 0.
            if (dibSize != SHORT_OS2_HEADER) {
                compression = r.u32le().toInt()
                r.skip(12)                               // image size, x/y pixels per metre
                clrUsed = r.u32le().toInt()
                r.skip(4)                                // biClrImportant
            }
        }

        if (width <= 0 || height <= 0) throw ImageDecodeException("BMP: bad dimensions ${width}x$height")
        Budget.refusal("BMP", width, height, data.size)?.let { throw ImageDecodeException(it) }
        unsupportedCompression(dibSize, compression)?.let { throw UnsupportedImageException("$it is not supported") }
        if (bpp !in intArrayOf(1, 2, 4, 8, 16, 24, 32)) {
            throw UnsupportedImageException("BMP with $bpp bpp is not supported (1, 2, 4, 8, 16, 24 or 32)")
        }
        if (compression == BI_RLE8 && bpp != 8) throw ImageDecodeException("BMP: BI_RLE8 needs 8 bpp, got $bpp")
        if (compression == BI_RLE4 && bpp != 4) throw ImageDecodeException("BMP: BI_RLE4 needs 4 bpp, got $bpp")
        if ((compression == BI_RLE8 || compression == BI_RLE4) && topDown) {
            throw ImageDecodeException("BMP: RLE rows cannot be top-down")
        }
        if ((compression == BI_BITFIELDS || compression == BI_ALPHABITFIELDS) && bpp != 16 && bpp != 32) {
            throw ImageDecodeException("BMP: BI_BITFIELDS needs 16 or 32 bpp, got $bpp")
        }

        // --- channel masks ------------------------------------------------------
        // Only a BI_BITFIELDS file has any: Microsoft calls the mask fields of a V4 or V5
        // header valid under that compression alone, and BI_RGB has fixed layouts (#285).
        var maskR = 0; var maskG = 0; var maskB = 0; var maskA = 0
        val bitfields = compression == BI_BITFIELDS || compression == BI_ALPHABITFIELDS
        // V2/V3/V4/V5 carry the masks as header fields at offset 40. A plain
        // BITMAPINFOHEADER (and OS/2 v2, whose offset-40 fields are something else
        // entirely) puts them straight after the header instead, before the palette.
        val masksInHeader = dibSize == 52 || dibSize == 56 || dibSize >= 108
        var inlineMaskBytes = 0
        if (bitfields && masksInHeader) {
            r.pos = dibStart + 40
            maskR = r.u32le().toInt(); maskG = r.u32le().toInt(); maskB = r.u32le().toInt()
            if (dibSize != 52) maskA = r.u32le().toInt()
        } else if (bitfields) {
            r.pos = dibStart + dibSize
            maskR = r.u32le().toInt(); maskG = r.u32le().toInt(); maskB = r.u32le().toInt()
            inlineMaskBytes = 12
            if (compression == BI_ALPHABITFIELDS) {
                maskA = r.u32le().toInt()
                inlineMaskBytes = 16
            }
        }
        val inferredAlpha = bpp == 32 && compression == BI_RGB
        if ((maskR or maskG or maskB) == 0) {
            // Defaults for BI_RGB (and for a BI_BITFIELDS file that left them blank).
            when (bpp) {
                16 -> { maskR = 0x7C00; maskG = 0x03E0; maskB = 0x001F }
                32 -> {
                    maskR = 0x00FF0000; maskG = 0x0000FF00; maskB = 0x000000FF
                    if (inferredAlpha) maskA = 0xFF shl 24
                }
            }
        }

        // --- palette ------------------------------------------------------------
        val paletteEntry = if (core) 3 else 4
        val palette: IntArray? = if (bpp <= 8) {
            val maxEntries = 1 shl bpp
            // Palette starts right after the header (plus any inline masks) and runs
            // until the pixel array. A BITMAPCOREHEADER has no biClrUsed field at
            // all, and plenty of writers short-change the table, so the gap before
            // the pixels is the honest upper bound.
            val paletteStart = dibStart + dibSize + inlineMaskBytes
            val room = (pixelOffset.toInt() - paletteStart) / paletteEntry
            val entries = when {
                clrUsed in 1..maxEntries -> clrUsed
                room in 1 until maxEntries -> room
                else -> maxEntries
            }
            r.pos = paletteStart
            if (room <= 0) {
                // No table at all: a grayscale ramp is the only defensible guess,
                // and it is what a 1-bit file without a palette always means.
                IntArray(maxEntries) { i ->
                    val v = if (maxEntries == 1) 0 else i * 255 / (maxEntries - 1)
                    (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            } else {
                IntArray(entries) {
                    // Entries are BGR(X); the X byte is reserved, not alpha.
                    val b = r.u8(); val g = r.u8(); val rr = r.u8()
                    if (paletteEntry == 4) r.u8()
                    (0xFF shl 24) or (rr shl 16) or (g shl 8) or b
                }
            }
        } else null

        // Pixel rows start at pixelOffset regardless of where the palette ended.
        if (pixelOffset > data.size) {
            throw ImageDecodeException("BMP: pixel offset $pixelOffset beyond file size ${data.size}")
        }
        r.pos = pixelOffset.toInt()

        val argb = IntArray(width * height)
        salvage?.start(height)
        return when (compression) {
            BI_RLE8 -> { decodeRle(r, argb, width, height, palette!!, fourBit = false, cancel, salvage); KiteBitmap(width, height, argb) }
            BI_RLE4 -> { decodeRle(r, argb, width, height, palette!!, fourBit = true, cancel, salvage); KiteBitmap(width, height, argb) }
            else -> {
                decodeUncompressed(r, argb, width, height, topDown, bpp, palette, maskR, maskG, maskB, maskA, inferredAlpha, cancel, salvage)
                KiteBitmap(width, height, argb)
            }
        }
    }

    // --- uncompressed / bitfield rows -------------------------------------------

    private fun decodeUncompressed(
        r: ByteReader,
        argb: IntArray,
        width: Int,
        height: Int,
        topDown: Boolean,
        bpp: Int,
        palette: IntArray?,
        maskR: Int, maskG: Int, maskB: Int, maskA: Int,
        inferredAlpha: Boolean,
        cancel: (() -> Unit)?,
        salvage: Salvage?,
    ) {
        // Rows are padded to a 4-byte boundary; the padding is part of the stride.
        val rowBits = width * bpp
        val rowStride = ((rowBits + 31) / 32) * 4
        val rowBytes = (rowBits + 7) / 8
        val padding = rowStride - rowBytes

        val shiftR = lowestSetBit(maskR); val scaleR = channelScale(maskR)
        val shiftG = lowestSetBit(maskG); val scaleG = channelScale(maskG)
        val shiftB = lowestSetBit(maskB); val scaleB = channelScale(maskB)
        val shiftA = lowestSetBit(maskA); val scaleA = channelScale(maskA)
        var alphaSeen = 0
        var there = height

        for (y0 in 0 until height) {
            if (y0 and 63 == 0) cancel?.invoke()
            val y = if (topDown) y0 else height - 1 - y0
            if (salvage != null && r.remaining < rowBytes) {
                salvage.report(ImageDecodeException("BMP: the pixel array ends after $y0 of $height rows"))
                for (lost in y0 until height) salvage.lose(if (topDown) lost else height - 1 - lost)
                there = y0
                break
            }
            var i = y * width
            val row = r.bytes(rowBytes)

            when (bpp) {
                1, 2, 4, 8 -> {
                    val pal = palette!!
                    for (x in 0 until width) {
                        val bitPos = x * bpp
                        val byte = row[bitPos ushr 3].toInt() and 0xFF
                        val idx = (byte ushr (8 - bpp - (bitPos and 7))) and ((1 shl bpp) - 1)
                        if (idx < pal.size) {
                            argb[i] = pal[idx]
                        } else {
                            val e = ImageDecodeException("BMP: palette index $idx out of ${pal.size} entries")
                            if (salvage == null) throw e
                            salvage.report(e)
                            salvage.lose(y)
                        }
                        i++
                    }
                }
                16 -> for (x in 0 until width) {
                    val v = (row[x * 2].toInt() and 0xFF) or ((row[x * 2 + 1].toInt() and 0xFF) shl 8)
                    val a = if (maskA != 0) scale((v and maskA) ushr shiftA, scaleA) else 0xFF
                    alphaSeen = alphaSeen or a
                    argb[i++] = (a shl 24) or
                        (scale((v and maskR) ushr shiftR, scaleR) shl 16) or
                        (scale((v and maskG) ushr shiftG, scaleG) shl 8) or
                        scale((v and maskB) ushr shiftB, scaleB)
                }
                24 -> for (x in 0 until width) {
                    val b = row[x * 3].toInt() and 0xFF
                    val g = row[x * 3 + 1].toInt() and 0xFF
                    val rr = row[x * 3 + 2].toInt() and 0xFF
                    argb[i++] = (0xFF shl 24) or (rr shl 16) or (g shl 8) or b
                }
                32 -> for (x in 0 until width) {
                    val v = (row[x * 4].toInt() and 0xFF) or
                        ((row[x * 4 + 1].toInt() and 0xFF) shl 8) or
                        ((row[x * 4 + 2].toInt() and 0xFF) shl 16) or
                        ((row[x * 4 + 3].toInt() and 0xFF) shl 24)
                    val a = if (maskA != 0) scale((v ushr shiftA) and maskLow(maskA, shiftA), scaleA) else 0xFF
                    alphaSeen = alphaSeen or a
                    argb[i++] = (a shl 24) or
                        (scale((v ushr shiftR) and maskLow(maskR, shiftR), scaleR) shl 16) or
                        (scale((v ushr shiftG) and maskLow(maskG, shiftG), scaleG) shl 8) or
                        scale((v ushr shiftB) and maskLow(maskB, shiftB), scaleB)
                }
            }
            if (salvage != null && r.remaining < padding) {
                salvage.report(ImageDecodeException("BMP: the pixel array ends in the padding of row ${y0 + 1} of $height"))
                r.skip(r.remaining)
            } else if (padding > 0) r.skip(padding)
        }

        // Only the reserved byte of legacy BI_RGB admits this compatibility guess.
        if (inferredAlpha && alphaSeen == 0) {
            // The rows that are not there stay transparent. They could have held an alpha other than 0, so a
            // cut file whose rows so far have none comes out opaque where the whole one is transparent.
            val from = if (topDown) 0 else (height - there) * width
            for (j in from until from + there * width) argb[j] = argb[j] or (0xFF shl 24)
        }
    }

    /** Bit index of a mask's lowest set bit, 0 for an empty mask. */
    private fun lowestSetBit(mask: Int): Int {
        if (mask == 0) return 0
        var n = 0
        var m = mask
        while (m and 1 == 0) { m = m ushr 1; n++ }
        return n
    }

    /** The mask shifted down to bit 0, so a shifted value can be re-masked. */
    private fun maskLow(mask: Int, shift: Int): Int = mask ushr shift

    /** Maximum value a mask's field can hold, i.e. `2^width - 1`. */
    private fun channelScale(mask: Int): Long {
        if (mask == 0) return 0L
        var m = mask ushr lowestSetBit(mask)
        var bits = 0
        while (m != 0) { m = m ushr 1; bits++ }
        return (1L shl bits) - 1
    }

    /**
     * Scale a field value to 0..255 by ratio, not by bit shift: a 5-bit channel's
     * maximum 31 must become 255, and `v shl 3` would stop at 248 (visibly grey
     * whites). This is the same `v * 255 / max` every reference decoder uses.
     */
    private fun scale(value: Int, max: Long): Int =
        if (max <= 0) 0 else if (max == 255L) value else
            (((value.toLong() and 0xFFFFFFFFL) * 255 + max / 2) / max).toInt()

    // --- run-length rows ---------------------------------------------------------

    /**
     * BI_RLE8 / BI_RLE4. Both are a stream of (count, value) pairs with a shared
     * escape vocabulary: end-of-line, end-of-bitmap, a delta jump, and absolute
     * runs of literal indices padded to a 16-bit boundary. Rows fill bottom-up.
     */
    private fun decodeRle(
        r: ByteReader,
        argb: IntArray,
        width: Int,
        height: Int,
        palette: IntArray,
        fourBit: Boolean,
        cancel: (() -> Unit)?,
        salvage: Salvage?,
    ) {
        var x = 0
        var y = height - 1                     // bottom-up
        var nextCheck = r.pos

        // The data ends without an end-of-bitmap code. What it wrote stays, and that is no fault for a plain decode.
        fun cut() {
            if (salvage == null || y < 0 || y == 0 && x >= width) return
            salvage.report(ImageDecodeException("BMP: the run-length data ends before the picture does"))
            for (lost in 0..if (x >= width) y - 1 else y) salvage.lose(lost)
        }

        fun put(index: Int) {
            if (x >= width || y < 0) return    // runs that overshoot are clipped, not fatal
            if (index < palette.size) {
                argb[y * width + x] = palette[index]
            } else {
                val e = ImageDecodeException("BMP: RLE palette index $index out of ${palette.size} entries")
                if (salvage == null) throw e
                salvage.report(e)
                salvage.lose(y)
            }
            x++
        }

        while (true) {
            if (r.remaining < 2) return cut()        // truncated stream: keep what decoded
            // By bytes and not rows, since a stream may go on past the last pixel of a row.
            if (r.pos >= nextCheck) {
                cancel?.invoke()
                nextCheck = r.pos + CHECK_BYTES
            }
            val count = r.u8()
            val value = r.u8()

            if (count > 0) {
                // Encoded run. RLE4 alternates the two nibbles of `value`.
                if (fourBit) {
                    val hi = (value ushr 4) and 0x0F
                    val lo = value and 0x0F
                    for (n in 0 until count) put(if (n and 1 == 0) hi else lo)
                } else {
                    repeat(count) { put(value) }
                }
                continue
            }

            when (value) {
                0 -> { x = 0; y-- }                       // end of line
                1 -> return                               // end of bitmap
                2 -> {                                    // delta: skip right and down
                    if (r.remaining < 2) return cut()
                    x = minOf(x + r.u8(), width)          // a sum of many jumps would pass Int
                    y -= r.u8()
                    if (y < 0) return
                }
                else -> {                                 // absolute mode: `value` literals
                    if (fourBit) {
                        // Two indices per byte, and the run pads to a 16-bit boundary.
                        val bytes = (value + 1) / 2
                        if (r.remaining < bytes) return cut()
                        var n = 0
                        while (n < value) {
                            val byte = r.u8()
                            put((byte ushr 4) and 0x0F)
                            n++
                            if (n < value) {
                                put(byte and 0x0F)
                                n++
                            }
                        }
                        if (bytes and 1 != 0 && r.remaining >= 1) r.skip(1)
                    } else {
                        if (r.remaining < value) return cut()
                        repeat(value) { put(r.u8()) }
                        if (value and 1 != 0 && r.remaining >= 1) r.skip(1)
                    }
                }
            }
        }
    }
}
