package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.archivekodec.base.ArchiveException
import io.github.yuroyami.imagekodec.internal.flate.Zlib

/**
 * Unpacks the compressed metadata of one file up to [room] bytes together. A block that gives no metadata does not
 * stop the next from being tried, and 16 MB takes 26 bytes of Brotli, so with a limit for each block the work would
 * grow with their number.
 */
internal class UnpackBudget(private var room: Long = 16L shl 20) {

    /** What [decompress] gives for the room it is told, or null when the data is damaged or passes that room. */
    inline fun unpack(decompress: (room: Long) -> ByteArray): ByteArray? {
        if (room <= 0) return null
        return try {
            decompress(room).also { room -= it.size }
        } catch (_: ArchiveException) {
            // How much of it was unpacked is not known, so it costs half the budget: a good block after it is
            // still read, and all the damaged ones together unpack at most twice the budget.
            room /= 2
            null
        }
    }

    /** What the zlib stream [data] holds, or null when it is damaged or passes what is left. */
    fun unzip(data: ByteArray): ByteArray? = unpack { Zlib.decompress(data, it, sizeHint = 0, checkAdler = false) }
}
