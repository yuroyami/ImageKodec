package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertFailsWith

/** A damaged Zstandard strip ends in the decode error of the library. */
class TiffDamagedZstdTest {
    private fun ArrayList<Byte>.le(value: Int, bytes: Int) = repeat(bytes) { add((value ushr (8 * it)).toByte()) }

    /** A gray 16x16 TIFF whose only strip is a Zstandard frame with the Huffman tree description [tree]. */
    private fun tiff(tree: ByteArray): ByteArray {
        val literals = tree.size + 8
        val strip = ArrayList<Byte>()
        strip.le(0xFD2FB528.toInt(), 4)
        strip.le(0xFF20, 2) // a single segment of 255 bytes
        strip.le(((3 + literals + 1) shl 3) or 5, 3) // the last block, compressed
        strip.le(2 or (16 shl 4) or (literals shl 14), 3)
        strip.addAll(tree.asList())
        repeat(8) { strip.add(1) }
        strip.add(0)
        val entries = listOf(256 to 16, 257 to 16, 258 to 8, 259 to 50000, 262 to 1, 273 to 122, 277 to 1, 278 to 16, 279 to strip.size)
        val out = ArrayList<Byte>()
        out.le(0x4949, 2)
        out.le(42, 2)
        out.le(8, 4)
        out.le(entries.size, 2)
        for ((tag, value) in entries) { out.le(tag, 2); out.le(4, 2); out.le(1, 4); out.le(value, 4) }
        out.le(0, 4)
        return (out + strip).toByteArray()
    }

    @Test
    fun aHuffmanTreeWithTooManyWeightsIsADecodeError() {
        for (last in intArrayOf(0xB6, 0xB7)) {
            val file = tiff(byteArrayOf(0x07, 0x20, 0x7E, 0x98.toByte(), 0xFD.toByte(), 0x71, 0x32, last.toByte()))
            assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
            assertFailsWith<ImageDecodeException> { ImageKodec.decode16(file) }
        }
    }
}
