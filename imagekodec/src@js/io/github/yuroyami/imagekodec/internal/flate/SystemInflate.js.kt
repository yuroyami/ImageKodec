package io.github.yuroyami.imagekodec.internal.flate

import io.github.yuroyami.archivekodec.accel.node.NodeCodecs
import io.github.yuroyami.archivekodec.codec.ByteSource
import io.github.yuroyami.archivekodec.security.ArchiveLimits

/** Node.js inflates whole arrays only, so a picture past this many bytes stays with the Kotlin code. */
private const val WHOLE_BYTES = 64L shl 20

internal actual fun systemInflate(input: ByteSource, trailer: Int, maximum: Long): DeflateData? {
    if (!NodeCodecs.isAvailable || maximum > WHOLE_BYTES) return null
    return NodeInflateSource(input, trailer, maximum)
}

/** The output of Node's zlib for the data in [input], without the [trailer], which it would take for a second stream. */
private class NodeInflateSource(private val input: ByteSource, private val trailer: Int, private val maximum: Long) : DeflateData {
    override var end = 0L
        private set

    private val output by lazy(LazyThreadSafetyMode.NONE) {
        val data = ByteArrayBuilder(64 * 1024)
        val piece = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(piece, 0, piece.size)
            if (n < 0) break
            data.append(piece, 0, n)
        }
        val deflate = data.toByteArray().let { it.copyOf(maxOf(0, it.size - trailer)) }
        end = deflate.size.toLong()
        val limits = ArchiveLimits {
            maxUncompressedBytes = maximum
            maxCompressionRatio = Int.MAX_VALUE
        }
        ByteSource.of(NodeCodecs.DEFLATE.decompress(deflate, limits))
    }

    override fun read(into: ByteArray, offset: Int, length: Int): Int = output.read(into, offset, length)
}
