package io.github.yuroyami.imagekodec.internal.flate

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.codec.deflate.FlateCodecs
import io.github.yuroyami.archivekodec.codec.deflate.InflateException
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/**
 * What the DEFLATE data in [input] holds, inflated by the zlib of the platform, or null where there is none that is
 * faster than the Kotlin code. [trailer] is how many bytes follow the data. A read throws an [ArchiveFormatException]
 * for data it does not take. An answer of more than [maximum] bytes need not come whole.
 */
internal expect fun systemInflate(input: ByteSource, trailer: Int, maximum: Long): DeflateData?

/** What some DEFLATE data holds. */
internal interface DeflateData : ByteSource {
    /** How many bytes the data takes, once a read has given -1. It is [Long.MAX_VALUE] when nothing follows it. */
    val end: Long
}

/** The zlib of a platform at work on one DEFLATE stream. */
internal interface SystemInflater {
    /** Gives it the first [length] bytes of [bytes], once it has used up the ones before. */
    fun input(bytes: ByteArray, length: Int)

    /** Writes up to [length] bytes and returns how many, 0 when it needs input, or -1 past the end of the stream. */
    fun inflate(into: ByteArray, offset: Int, length: Int): Int

    /** How many of the bytes given to it are not used. */
    val left: Int

    fun close()
}

/** The output of [inflater] for the data in [input]. */
internal class SystemInflateSource(private val inflater: SystemInflater, private val input: ByteSource) : DeflateData {
    private val buffer = ByteArray(32 * 1024)
    private var ended = false

    override var end = 0L
        private set

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (!ended) {
            val n = inflater.inflate(into, offset, length)
            if (n > 0) return n
            if (n < 0) {
                end -= inflater.left
                close()
                break
            }
            val more = input.read(buffer, 0, buffer.size)
            if (more < 0) throw ArchiveFormatException("deflate: truncated data", 0)
            end += more
            inflater.input(buffer, more)
        }
        return -1
    }

    override fun close() {
        if (!ended) inflater.close()
        ended = true
    }
}

/**
 * DEFLATE data inflated as it is read, by the platform where it can (#343). [open] gives the data from its start.
 * What the platform refuses is left to the Kotlin decoder, from the byte it stopped at, so the bytes and the errors are
 * the same everywhere.
 */
internal class InflateSource(private val limits: ArchiveLimits, trailer: Int, private val open: () -> ByteSource) : DeflateData {
    private var source: DeflateData? = systemInflate(open(), trailer, limits.maxUncompressedBytes)
    private val kotlin by lazy(LazyThreadSafetyMode.NONE) { FlateCodecs.DEFLATE.source(open(), limits) }
    private var given = 0L

    override var end = 0L
        private set

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        source?.let { system ->
            try {
                val n = system.read(into, offset, length)
                if (n < 0) {
                    end = system.end
                    return n
                }
                if (given + n <= limits.maxUncompressedBytes) {
                    given += n
                    return n
                }
            } catch (_: ArchiveException) {
            }
            system.close()
            source = null
            val again = ByteArray(minOf(given, 64L * 1024).toInt())
            while (given > 0) {
                val n = kotlin.read(again, 0, minOf(given, again.size.toLong()).toInt())
                if (n < 0) throw ArchiveFormatException("deflate: truncated data", 0)
                given -= n
            }
        }
        return try {
            kotlin.read(into, offset, length).also { if (it < 0) end = Long.MAX_VALUE }
        } catch (e: ArchiveFormatException) {
            // The only fault of this kind is bytes behind the data, which are the trailer as a rule.
            if (e is InflateException) throw e
            end = e.offset ?: Long.MAX_VALUE
            -1
        }
    }
}
