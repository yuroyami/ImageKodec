package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.checksum.Adler32
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.Decoder
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.imagekodec.internal.flate.DeflateData
import io.github.yuroyami.imagekodec.internal.flate.Zlib

/** Bytes of a file, in place. */
internal class Slice(val bytes: ByteArray, val offset: Int, val length: Int) {
    fun toByteArray(): ByteArray = if (offset == 0 && length == bytes.size) bytes else bytes.copyOfRange(offset, offset + length)
}

/**
 * A strip or tile of a TIFF, unpacked by [codec] as it is read, or copied when there is none (#333).
 * A codec that checks its data may give up to [limit] bytes, and with [readPast] any number.
 *
 * A codec can fail before it gives the last rows, also for a fault behind them, such as a stray byte. So after any
 * fault, [whole] unpacks the block in one go and decides whether it is one.
 */
internal class TiffStrip(
    private val codec: Decoder?,
    private val input: Slice,
    private val limit: Long,
    private val readPast: Boolean,
    private val cancel: (() -> Unit)?,
    private val whole: () -> ByteArray,
) {
    private var source: ByteSource? = null
    private var unpacked: ByteArray? = null

    /** The checksum of what a zlib stream gave. */
    private val sum = Adler32()
    private var got = 0L

    /** Fills the first [count] bytes of [into] with the next ones. */
    fun read(into: ByteArray, count: Int) {
        val from = got.toInt()
        val full = try {
            unpacked == null && fill(into, count) == count
        } catch (_: ArchiveException) {
            false
        }
        if (full) return
        val rows = unpacked ?: whole().also { unpacked = it }
        rows.copyInto(into, 0, from, from + count)
        got = from.toLong() + count
    }

    /** Whether [readable] met a fault. */
    var failed = false
        private set

    /** Fills [into] up to the end of the data or a fault in it, and returns how many bytes that is. */
    fun readable(into: ByteArray): Int {
        try {
            fill(into, into.size)
        } catch (_: ArchiveException) {
            failed = true
        }
        return got.toInt()
    }

    private fun fill(into: ByteArray, count: Int): Int {
        var at = 0
        while (at < count) {
            cancel?.invoke()
            val n = next(into, at, minOf(count - at, TiffDecoder.BAND_BYTES))
            if (n < 0) break
            at += n
        }
        return at
    }

    private fun open(): ByteSource {
        fun plain(): ByteSource {
            val data = ByteSource.of(input.bytes, input.offset, input.length)
            // Blocks without output are read a piece at a time too.
            return ByteSource { into, offset, count ->
                cancel?.invoke()
                data.read(into, offset, count)
            }
        }
        val limits = TiffDecoder.unpackLimits(Long.MAX_VALUE)
        return when (codec) {
            null -> plain()
            FlateCodecs.ZLIB -> Zlib.source(limits, ::plain)
            else -> codec.source(plain(), limits)
        }
    }

    /** The next bytes of the data, as [ByteSource.read] gives them. */
    private fun next(into: ByteArray, at: Int, count: Int): Int {
        val from = source ?: open().also { source = it }
        val n = from.read(into, at, count)
        if (n > 0) {
            got += n
            if (codec === FlateCodecs.ZLIB) sum.update(into, at, n)
        }
        return n
    }

    /**
     * Checks the data once the rows are full. zstd and xz do so when they are read to their end. As libtiff does, a zlib
     * stream that holds far more than the rows is left behind them.
     */
    fun finish() {
        if (codec == null || unpacked != null) return
        val good = try {
            if (codec === FlateCodecs.ZLIB) checksumFits() else endFits()
        } catch (_: ArchiveException) {
            false
        }
        if (!good) whole()
    }

    /** Whether the data ends well, at most [limit] bytes long. */
    private fun endFits(): Boolean {
        val rest = ByteArray(TiffDecoder.BAND_BYTES)
        while (true) {
            cancel?.invoke()
            if (next(rest, 0, rest.size) < 0) return true
            if (got > limit) return readPast
        }
    }

    /**
     * Whether a zlib stream that ends with the rows, or soon after, has the right Adler-32 behind it (RFC 1950 2.3).
     * Damage can add a few bytes to the rows.
     */
    private fun checksumFits(): Boolean {
        val data = source as DeflateData
        val rest = ByteArray(TiffDecoder.BAND_BYTES)
        val most = got + rest.size
        while (next(rest, 0, rest.size) >= 0) if (got >= most) return true
        val at = data.end
        // The two bytes before the data are the header.
        if (at > input.length - 6) return false
        var stored = 0L
        for (i in 2..5) stored = stored * 256 + (input.bytes[input.offset + at.toInt() + i].toInt() and 0xFF)
        return stored == sum.value()
    }
}
