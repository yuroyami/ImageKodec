package io.github.yuroyami.imagekodec

/** Writes GIF files with the headers a test asks for, which [ImageKodec.encodeGif] does not give a choice of. */
internal object GifFiles {

    /** Four colours: red, green, blue, white. */
    val PALETTE = intArrayOf(argb(0xFF, 0xFF, 0, 0), argb(0xFF, 0, 0xFF, 0), argb(0xFF, 0, 0, 0xFF), argb(0xFF, 0xFF, 0xFF, 0xFF))

    class Frame(
        val x: Int, val y: Int, val width: Int, val height: Int, val indices: IntArray,
        val disposal: Int = 0, val transparent: Int = -1, val delay: Int = 0,
    )

    /** A file of a [width] by [height] screen and one global table, [palette], whose size is a power of two. */
    fun gif(width: Int, height: Int, frames: List<Frame>, palette: IntArray = PALETTE, codeSize: Int = 2): ByteArray {
        var out = "GIF89a".encodeToByteArray() + le16(width) + le16(height) +
            byteArrayOf((0x80 or (palette.size.countTrailingZeroBits() - 1)).toByte(), 0, 0)
        for (c in palette) out += byteArrayOf((c shr 16).toByte(), (c shr 8).toByte(), c.toByte())
        for (f in frames) {
            if (f.disposal != 0 || f.transparent >= 0 || f.delay != 0) {
                out += byteArrayOf(0x21, 0xF9.toByte(), 4, ((f.disposal shl 2) or if (f.transparent >= 0) 1 else 0).toByte()) +
                    le16(f.delay) + byteArrayOf(maxOf(f.transparent, 0).toByte(), 0)
            }
            out += byteArrayOf(0x2C) + le16(f.x) + le16(f.y) + le16(f.width) + le16(f.height) + byteArrayOf(0)
            out += byteArrayOf(codeSize.toByte()) + subBlocks(lzw(codeSize, f.indices))
        }
        return out + byteArrayOf(0x3B)
    }

    fun le16(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())

    fun subBlocks(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        for (at in data.indices step 255) {
            val n = minOf(255, data.size - at)
            out += n.toByte()
            for (i in 0 until n) out += data[at + i]
        }
        out += 0
        return out.toByteArray()
    }

    /** Greedy LZW with a clear code at the start and whenever the table is full, for any [codeSize] from 1. */
    fun lzw(codeSize: Int, indices: IntArray): ByteArray {
        val clear = 1 shl codeSize
        val out = ArrayList<Byte>()
        var bits = 0
        var held = 0
        var width = codeSize + 1
        fun put(code: Int) {
            bits = bits or (code shl held)
            held += width
            while (held >= 8) { out += bits.toByte(); bits = bits ushr 8; held -= 8 }
        }
        val table = HashMap<List<Int>, Int>()
        // The entries a decoder holds: it adds each one a code later than the writer does.
        var next = clear + 2
        var first = true
        put(clear)
        var at = 0
        while (at < indices.size) {
            var code = indices[at]
            var end = at + 1
            while (end < indices.size) {
                code = table[indices.slice(at..end)] ?: break
                end++
            }
            put(code)
            if (!first) next++
            first = false
            if (next == 1 shl width && width < 12) width++
            if (next == 4095) {
                put(clear)
                table.clear()
                next = clear + 2
                first = true
                width = codeSize + 1
            } else if (end < indices.size) {
                table[indices.slice(at..end)] = next
            }
            at = end
        }
        put(clear + 1)
        if (held > 0) out += bits.toByte()
        return out.toByteArray()
    }
}
