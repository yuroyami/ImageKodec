package io.github.yuroyami.imagekodec.internal.flate

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.deflate.DeflateOptions
import io.github.yuroyami.archivekodec.codec.deflate.InflateBlockListener
import io.github.yuroyami.archivekodec.codec.deflate.InflateOptions
import io.github.yuroyami.archivekodec.security.ArchiveLimits
import io.github.yuroyami.archivekodec.wrapper.Zlib as ArchiveZlib

/**
 * zlib (RFC 1950) streams for PNG `IDAT`, `iCCP`, `zTXt` and TIFF Deflate strips, through ArchiveKodec.
 *
 * Bytes after the stream are ignored. The Adler-32 trailer is checked unless the caller opts out.
 */
internal object Zlib {

    /** Compress [data] into a zlib stream. */
    fun compress(data: ByteArray): ByteArray = ArchiveZlib.compress(data)

    /** [compress] at the level and strategy of [options]. */
    fun compress(data: ByteArray, options: DeflateOptions): ByteArray = ArchiveZlib.compress(data, options)

    /**
     * What the zlib stream that [open] gives holds, inflated as it is read. The Adler-32 after it is not looked at. A
     * source that checks it would fail before it gives the last 32 KiB.
     */
    fun source(limits: ArchiveLimits, open: () -> ByteSource): DeflateData = InflateSource(limits, trailer = 4) { open().also(::skipHeader) }

    private fun skipHeader(input: ByteSource) {
        val header = ByteArray(2)
        var at = 0
        while (at < 2) {
            val n = input.read(header, at, 2 - at)
            if (n < 0) throw ArchiveFormatException("zlib: truncated header", at.toLong())
            at += n
        }
        val cmf = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        // RFC 1950 2.2: the method is DEFLATE, the window at most 32 KiB, and the check bits make a multiple of 31.
        if (cmf and 15 != 8 || cmf ushr 4 > 7 || (cmf * 256 + flags) % 31 != 0) throw ArchiveFormatException("zlib: invalid header", 0)
        if (flags and 0x20 != 0) throw ArchiveFormatException("zlib: the stream needs a preset dictionary", 0)
    }

    /**
     * Decompress the zlib stream between [from] and [until] in [input]. With [checkAdler], the Adler-32 after the last block must match the
     * output, as RFC 1950 2.3 requires (#160). PNG passes false: its chunks carry a CRC-32 each, and
     * the `png` crate, a reader in wide use, also skips the Adler-32 by default.
     *
     * [maximumSize] is the decompression-bomb guard. The inflater stops as soon as the output would
     * pass it, before it allocates that memory. PNG and TIFF pass the exact size that the headers
     * give, which also preallocates the output. A caller whose [maximumSize] is only a ceiling passes
     * a [sizeHint] of its own, or 0 to let the buffer grow.
     *
     * With [stopAtMaximum], output past [maximumSize] is no error: the inflater stops there and gives
     * the first [maximumSize] bytes, without a look at the rest of the stream or its Adler-32.
     *
     * [cancel] runs after each DEFLATE block, so an image decode can stop inside its inflate.
     *
     * @throws io.github.yuroyami.archivekodec.base.ArchiveException for a malformed or truncated stream,
     *   a wrong or missing Adler-32 when [checkAdler] is set, or output past [maximumSize] without
     *   [stopAtMaximum].
     */
    fun decompress(
        input: ByteArray,
        maximumSize: Long,
        sizeHint: Int = if (maximumSize <= Int.MAX_VALUE) maximumSize.toInt() else 0,
        cancel: (() -> Unit)? = null,
        checkAdler: Boolean = true,
        stopAtMaximum: Boolean = false,
        from: Int = 0,
        until: Int = input.size,
    ): ByteArray {
        require(maximumSize > 0) { "maximumSize must be > 0" }
        val options = InflateOptions {
            limits = ArchiveLimits { maxUncompressedBytes = maximumSize }
            this.sizeHint = sizeHint.toLong()
            verifyChecksum = checkAdler
            allowTrailingData = true
            if (stopAtMaximum) stopAfterBytes = maximumSize
            if (cancel != null) onBlock = InflateBlockListener { _, _ -> cancel() }
        }
        return ArchiveZlib.decompress(input, from, until - from, options).output
    }
}
