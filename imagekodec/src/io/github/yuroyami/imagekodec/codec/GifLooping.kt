package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ImageDecodeException
import io.github.yuroyami.imagekodec.internal.ByteReader

internal object GifLooping {
    /**
     * Reads an application extension: the play count of a looping one, and the data of
     * an ICC profile one, which goes to [icc] when it is given. A caller that has its
     * profile gives none, so that a later one is not collected.
     */
    fun readApplication(r: ByteReader, icc: ((ByteArray) -> Unit)? = null): Long? {
        val size = r.u8()
        val name = r.bytes(size).decodeToString()
        val looping = size == 11 && (name == "NETSCAPE2.0" || name == "ANIMEXTS1.0")
        if (icc != null && ColorChunks.isGifIcc(name)) {
            icc(r.subBlocks())
            return null
        }
        var plays: Long? = null
        while (true) {
            val n = r.u8()
            if (n == 0) return plays
            if (looping && n == 3) {
                val id = r.u8()
                val repeats = r.u16le()
                if (id == 1) {
                    // Skia's repetition contract excludes the initial play.
                    plays = if (repeats == 0) 0L else repeats.toLong() + 1
                }
            } else {
                r.skip(n)
            }
        }
    }

    /** The data of the sub-blocks at this place, up to the empty one, measured first so that it is copied once. */
    fun ByteReader.subBlocks(cutShort: ((ImageDecodeException) -> Unit)? = null): ByteArray {
        val start = pos
        var size = 0
        try {
            while (true) {
                val n = u8()
                if (n == 0) break
                if (cutShort != null) size += minOf(n, remaining)
                skip(n)
                if (cutShort == null) size += n
            }
        } catch (e: ImageDecodeException) {
            if (cutShort == null) throw e
            cutShort(e)
            pos += remaining
        }
        val end = pos
        pos = start
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            val n = minOf(u8(), size - at)
            copyInto(out, at, n)
            at += n
        }
        pos = end
        return out
    }
}
