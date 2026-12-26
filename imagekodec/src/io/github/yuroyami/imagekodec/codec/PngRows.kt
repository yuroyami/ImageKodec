package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.archivekodec.codec.ByteSink
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.imagekodec.internal.flate.ByteArrayBuilder
import io.github.yuroyami.imagekodec.internal.flate.MAX_ARRAY
import kotlin.math.abs

/**
 * The zlib stream of a PNG picture, built row by row: each row is filtered against the one before it and goes
 * straight to the compressor, so no array holds all of them (#335). [cancel] runs for each row and each time the
 * compressor hands on output. It takes its input in pieces of 1 MiB at the most, so it returns often.
 */
internal class PngRows(options: DeflateOptions, private val cancel: (() -> Unit)?) {
    private val out = ByteArrayBuilder(64 * 1024)
    private val session = FlateCodecs.ZLIB.encoder(
        ByteSink { bytes, offset, length ->
            cancel?.invoke()
            require(out.size.toLong() + length < MAX_ARRAY) { "the PNG would pass 2 GB" }
            out.append(bytes, offset, length)
        },
        options,
    )

    /**
     * Adds [rows] rows of [rowBytes] bytes, which [pack] writes, each with its filter type byte before it (PNG, Third
     * Edition, 9.2): a whole picture or one Adam7 pass, whose first row has none above it. [unit] is the bytes a
     * pixel, or 1 below 8 bits. A [strategy] of 0 to 4 puts that filter on every row; [ADAPTIVE] tries all five on
     * each row and keeps the one of least sum of absolute differences, the heuristic of PNG, Third Edition, 12.8,
     * ties going to the lower type.
     */
    fun add(rows: Int, rowBytes: Int, unit: Int, strategy: Int, pack: (row: Int, into: ByteArray) -> Unit) {
        var above = ByteArray(rowBytes)
        var row = ByteArray(rowBytes)
        var best = ByteArray(1 + rowBytes)
        var candidate = if (strategy == ADAPTIVE) ByteArray(1 + rowBytes) else best
        for (y in 0 until rows) {
            cancel?.invoke()
            pack(y, row)
            if (strategy != ADAPTIVE) {
                filter(strategy, row, above, unit, best)
            } else {
                var bestScore = Long.MAX_VALUE
                for (type in 0..4) {
                    val score = filter(type, row, above, unit, candidate)
                    if (score < bestScore) {
                        bestScore = score
                        best = candidate.also { candidate = best }
                    }
                }
            }
            session.write(best, 0, best.size)
            row = above.also { above = row }
        }
    }

    /** The stream, once every row is in. */
    fun finish(): ByteArray {
        session.finish()
        return out.toByteArray()
    }

    /**
     * [row] through filter [type] into [to], behind its type byte, returning its sum of absolute differences, bytes read
     * as signed. [above] is all 0 for the first row, as the specification counts it.
     */
    private fun filter(type: Int, row: ByteArray, above: ByteArray, unit: Int, to: ByteArray): Long {
        to[0] = type.toByte()
        var score = 0L
        for (i in row.indices) {
            val x = row[i].toInt() and 0xFF
            val a = if (i >= unit) row[i - unit].toInt() and 0xFF else 0
            val b = above[i].toInt() and 0xFF
            val v = when (type) {
                0 -> x
                1 -> (x - a) and 0xFF
                2 -> (x - b) and 0xFF
                3 -> (x - ((a + b) ushr 1)) and 0xFF
                else -> {
                    val c = if (i >= unit) above[i - unit].toInt() and 0xFF else 0
                    val p = a + b - c
                    val pa = abs(p - a); val pb = abs(p - b); val pc = abs(p - c)
                    val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    (x - pred) and 0xFF
                }
            }
            to[i + 1] = v.toByte()
            score += if (v < 128) v.toLong() else (256 - v).toLong()
        }
        return score
    }

    companion object {
        /** The filter strategy that picks a filter a row. */
        const val ADAPTIVE = 5
    }
}
