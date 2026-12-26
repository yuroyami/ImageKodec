package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.internal.flate.Zlib
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

/** What ends the image data of a PNG: its rows decode with a wrong Adler-32, without one and with bytes behind it (#331). */
class PngTrailerTest {

    private fun png(side: Int, idat: List<ByteArray>): ByteArray =
        idat.fold(PNG_SIGNATURE + pngHeader(side, side, 8, 2)) { file, part -> file + pngChunk("IDAT", part) } + pngChunk("IEND", ByteArray(0))

    @Test
    fun theTrailerIsNotNeeded() {
        // Below one band, below one step of the inflater, and past both.
        for (side in listOf(5, 90, 160, 400)) {
            val random = Random(side)
            val rows = ByteArray(side * (1 + side * 3)) { if (it % (1 + side * 3) == 0) 0 else (random.nextInt(9) + it / 50).toByte() }
            val pixels = IntArray(side * side) { i ->
                val at = i / side * (1 + side * 3) + 1 + i % side * 3
                argb(255, rows[at].toInt() and 255, rows[at + 1].toInt() and 255, rows[at + 2].toInt() and 255)
            }
            val data = Zlib.compress(rows)
            val files = mapOf(
                "whole" to listOf(data),
                "a wrong Adler-32" to listOf(data.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }),
                "no Adler-32" to listOf(data.copyOf(data.size - 4)),
                "half an Adler-32" to listOf(data.copyOf(data.size - 2)),
                "bytes behind it" to listOf(data + ByteArray(70_000) { 7 }),
                "chunks of a byte, some empty" to listOf(ByteArray(0), data.copyOf(1), ByteArray(0), data.copyOfRange(1, 2), data.copyOfRange(2, data.size), ByteArray(0)),
            )
            for ((name, idat) in files) {
                val file = png(side, idat)
                assertContentEquals(pixels, ImageKodec.decode(file).argb, "$name, side $side")
                assertContentEquals(pixels, ImageKodec.decode16(file).toBitmap().argb, "$name, side $side, 16 bits")
                assertContentEquals(pixels, ImageKodec.decodePartial(file).bitmap.argb, "$name, side $side, partial")
            }
            for ((name, bad) in mapOf(
                "cut rows" to data.copyOf(data.size * 9 / 10), "no data" to ByteArray(0), "half a header" to data.copyOf(1),
                "a wrong header" to data.copyOf().also { it[1] = (it[1] + 1).toByte() },
                "too many rows" to Zlib.compress(rows + 0), "too few rows" to Zlib.compress(rows.copyOf(rows.size - 1)),
            )) assertFailsWith<ImageDecodeException>("$name, side $side") { ImageKodec.decode(png(side, listOf(bad))) }
        }
    }
}
