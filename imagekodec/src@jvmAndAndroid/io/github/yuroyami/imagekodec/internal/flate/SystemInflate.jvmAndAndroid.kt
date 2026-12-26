package io.github.yuroyami.imagekodec.internal.flate

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import java.util.zip.DataFormatException
import java.util.zip.Inflater

internal actual fun systemInflate(input: ByteSource, trailer: Int, maximum: Long): DeflateData? =
    SystemInflateSource(JavaInflater(), input)

/** `java.util.zip.Inflater`, which frees its native memory by itself when a decode stops halfway. */
private class JavaInflater : SystemInflater {
    private val inflater = Inflater(true)

    override fun input(bytes: ByteArray, length: Int) = inflater.setInput(bytes, 0, length)

    override fun inflate(into: ByteArray, offset: Int, length: Int): Int {
        val n = try {
            inflater.inflate(into, offset, length)
        } catch (e: DataFormatException) {
            throw ArchiveFormatException("deflate: ${e.message}", 0)
        }
        return when {
            n > 0 || inflater.needsInput() && !inflater.finished() -> n
            inflater.finished() -> -1
            else -> throw ArchiveFormatException("deflate: no progress", 0)
        }
    }

    override val left: Int get() = inflater.remaining

    override fun close() = inflater.end()
}
