package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.UltraHdr
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer

/**
 * Where the video of a Motion Photo sits in its file (#131): [videoOffset] bytes from the start,
 * [videoLength] bytes long. [format] says how the file named it.
 */
public class MotionPhotoInfo(
    public val videoOffset: Int,
    public val videoLength: Int,
    public val format: Format,
) {
    /** How a file names its video. */
    public enum class Format {
        /**
         * Google's Motion Photo format: `Camera:MotionPhoto` and a `Container:Directory` item of semantic
         * `MotionPhoto` in a JPEG, or the top-level `mpvd` box of a HEIC or AVIF file (#155).
         */
        GOOGLE_MOTION_PHOTO,

        /** The older Google format: `GCamera:MicroVideo` and `GCamera:MicroVideoOffset`. */
        GOOGLE_MICRO_VIDEO,

        /** A Samsung trailer: a `MotionPhoto_Data` entry after the end of the JPEG, indexed by `SEFH` and `SEFT`. */
        SAMSUNG,
    }

    override fun toString(): String = "MotionPhotoInfo($format, video at $videoOffset, $videoLength bytes)"
}

/** Finds and removes the video of a Motion Photo (#131). */
internal object MotionPhoto {

    private val SAMSUNG_MARKER = "MotionPhoto_Data".encodeToByteArray()
    private val FTYP = "ftyp".encodeToByteArray()

    // The namespaces of Motion Photo 1.0 (developer.android.com/media/platform/motion-photo-format).
    private const val CAMERA_NS = "http://ns.google.com/photos/1.0/camera/"
    private const val CONTAINER_NS = "http://ns.google.com/photos/1.0/container/"
    private const val ITEM_NS = "http://ns.google.com/photos/1.0/container/item/"

    /**
     * A namespace's prefixes in [xmp], each with its rank: those its `xmlns` declarations bind, then the
     * [usual] ones. A packet can be megabytes of hostile text, so everything here reads it in one pass,
     * whatever the number of prefixes (#212).
     */
    private fun prefixes(xmp: String, uri: String, usual: List<String>): Map<String, Int> {
        val ranks = LinkedHashMap<String, Int>()
        var at = xmp.indexOf(XMLNS)
        while (at >= 0) {
            val start = at + XMLNS.length
            val end = nameEnd(xmp, start)
            val value = quoted(xmp, end)
            if (end > start && value >= 0 && xmp.startsWith(uri, value) && xmp.getOrNull(value + uri.length) == '"') {
                ranks.getOrPut(xmp.substring(start, end)) { ranks.size }
            }
            at = xmp.indexOf(XMLNS, start)
        }
        for (name in usual) ranks.getOrPut(name) { ranks.size }
        return ranks
    }

    private const val XMLNS = "xmlns:"

    private fun camera(xmp: String) = prefixes(xmp, CAMERA_NS, listOf("Camera", "GCamera"))

    private fun isName(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '.' || c == '-'

    private fun nameEnd(s: String, from: Int): Int {
        var at = from
        while (at < s.length && isName(s[at])) at++
        return at
    }

    private fun skipBlanks(s: String, from: Int): Int {
        var at = from
        while (at < s.length && s[at] in " \t\r\n") at++
        return at
    }

    /** Where the value of the attribute whose name ends at [from] starts, after its quote, or -1. */
    private fun quoted(s: String, from: Int): Int {
        val equals = skipBlanks(s, from)
        if (s.getOrNull(equals) != '=') return -1
        val quote = skipBlanks(s, equals + 1)
        return if (s.getOrNull(quote) == '"') quote + 1 else -1
    }

    /**
     * The XMP property `[prefix]:[local]` at [start]..[end], as an attribute or, with [element], as an
     * element of plain text, and its value at [valueStart]..[valueEnd].
     */
    private class Property(
        val prefix: String, val local: String, val element: Boolean,
        val start: Int, val end: Int, val valueStart: Int, val valueEnd: Int,
    )

    /** Hands [action] each property of [xmp] under one of [prefixes], in order. */
    private inline fun forEachProperty(xmp: String, prefixes: Map<String, Int>, action: (Property) -> Unit) {
        var colon = xmp.indexOf(':')
        while (colon >= 0) {
            var start = colon
            while (start > 0 && isName(xmp[start - 1])) start--
            val end = nameEnd(xmp, colon + 1)
            val prefix = xmp.substring(start, colon)
            if (prefix in prefixes) property(xmp, prefix, start, colon, end)?.let(action)
            colon = xmp.indexOf(':', end)
        }
    }

    private fun property(xmp: String, prefix: String, start: Int, colon: Int, end: Int): Property? {
        val local = xmp.substring(colon + 1, end)
        if (start > 0 && xmp[start - 1] == '<') {
            if (xmp.getOrNull(end) != '>') return null
            val stop = xmp.indexOf('<', end)
            val close = "</$prefix:$local>"
            if (stop < 0 || !xmp.startsWith(close, stop)) return null
            return Property(prefix, local, true, start - 1, stop + close.length, end + 1, stop)
        }
        val value = quoted(xmp, end)
        val stop = if (value < 0) -1 else xmp.indexOf('"', value)
        return if (stop < 0) null else Property(prefix, local, false, start, stop + 1, value, stop)
    }

    /** The value of the first property [local] in [xmp], of the prefix that ranks first in [prefixes], or null. */
    private fun flag(xmp: String, prefixes: Map<String, Int>, local: String): String? {
        var best: Property? = null
        forEachProperty(xmp, prefixes) { p ->
            if (p.local == local && best.let { it == null || prefixes.getValue(p.prefix) < prefixes.getValue(it.prefix) }) best = p
        }
        return best?.let { xmp.substring(it.valueStart, it.valueEnd).trim() }
    }

    fun find(data: ByteArray): MotionPhotoInfo? {
        if (AvifContainer.heifFormat(data) != null) return findHeif(data)
        if (data.size < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) return null
        val end = jpegEnd(data) ?: return null
        val xmp = ImageKodec.readMetadata(data).xmp
        if (xmp != null) {
            val camera = camera(xmp)
            if (flag(xmp, camera, "MotionPhoto") == "1") {
                val length = videoItemLength(xmp)
                if (length != null && isVideo(data, data.size - length.toLong(), end)) {
                    return MotionPhotoInfo(data.size - length, length, MotionPhotoInfo.Format.GOOGLE_MOTION_PHOTO)
                }
            }
            if (flag(xmp, camera, "MicroVideo") == "1") {
                val offset = flag(xmp, camera, "MicroVideoOffset")?.toIntOrNull()
                if (offset != null && isVideo(data, data.size - offset.toLong(), end)) {
                    return MotionPhotoInfo(data.size - offset, offset, MotionPhotoInfo.Format.GOOGLE_MICRO_VIDEO)
                }
            }
        }
        // A Samsung file: the video follows the marker, in a trailer after the photo.
        val photoEnd = maxOf(end, UltraHdr.imagesEnd(data))
        val marker = indexOf(data, SAMSUNG_MARKER, photoEnd)
        if (marker < 0) return null
        val start = marker + SAMSUNG_MARKER.size
        val trailer = samsungIndexStart(data, photoEnd)
        val stop = if (trailer in start..data.size) trailer else data.size
        if (stop <= start) return null
        return MotionPhotoInfo(start, stop - start, MotionPhotoInfo.Format.SAMSUNG)
    }

    /**
     * Whether an ISO media file starts at [at], after the [end] of the photo: an `ftyp` box, which Motion
     * Photo 1.0 puts first. An editor that saves the photo with its XMP leaves the promise of a video
     * that is gone, and the bytes there are the photo's own (#212).
     */
    private fun isVideo(data: ByteArray, at: Long, end: Int): Boolean =
        at >= end && at + 8 <= data.size && FTYP.indices.all { data[at.toInt() + 4 + it] == FTYP[it] }

    /**
     * The video of a HEIF Motion Photo: the payload of its top-level `mpvd` box, when its XMP says
     * `MotionPhoto` 1. A box of size 0, which Motion Photo 1.0 forbids there, names no video.
     */
    private fun findHeif(data: ByteArray): MotionPhotoInfo? {
        val box = mpvd(data) ?: return null
        val xmp = ImageKodec.readMetadata(data).xmp ?: return null
        if (flag(xmp, camera(xmp), "MotionPhoto") != "1") return null
        return MotionPhotoInfo(box[1], box[2] - box[1], MotionPhotoInfo.Format.GOOGLE_MOTION_PHOTO)
    }

    /** The start, payload start and end of the top-level `mpvd` box of [data], or null. */
    private fun mpvd(data: ByteArray): IntArray? {
        var at = 0
        while (at + 8 <= data.size) {
            var size = 0L
            for (i in 0 until 4) size = (size shl 8) or (data[at + i].toLong() and 0xFF)
            val type = CharArray(4) { (data[at + 4 + it].toInt() and 0xFF).toChar() }.concatToString()
            var header = 8
            if (size == 1L) {
                if (at + 16 > data.size) return null
                size = 0
                for (i in 0 until 8) size = (size shl 8) or (data[at + 8 + i].toLong() and 0xFF)
                header = 16
            }
            if (size == 0L || size < header || size > data.size - at) return null
            if (type == "mpvd") return intArrayOf(at, at + header, (at + size).toInt())
            at += size.toInt()
        }
        return null
    }

    fun remove(data: ByteArray): ByteArray {
        val info = find(data) ?: return data.copyOf()
        if (AvifContainer.heifFormat(data) != null) {
            val box = mpvd(data)!!
            // The XMP stays as it is, which Motion Photo 1.0 allows when no video follows, so no item moves.
            if (box[2] != data.size) {
                throw ImageDecodeException("Motion Photo: boxes follow the 'mpvd' box, so removing it would move their data")
            }
            return data.copyOfRange(0, box[0])
        }
        return when (info.format) {
            // The images of the MPF segment, a gain map for one, belong to the photo and not to the trailer (#278).
            MotionPhotoInfo.Format.SAMSUNG -> data.copyOfRange(0, maxOf(jpegEnd(data) ?: info.videoOffset, UltraHdr.imagesEnd(data)))
            else -> {
                val end = jpegEnd(data)!!
                val image = rewriteXmp(data.copyOfRange(0, end)) { xmp -> stillXmp(xmp) }
                // The images after the first move with its new end, and so do their offsets in the MPF segment (#279).
                UltraHdr.shiftMpf(data, end, image) + data.copyOfRange(end, info.videoOffset)
            }
        }
    }

    /** The `Item:Length` of the directory item whose semantic is `MotionPhoto`. */
    private fun videoItemLength(xmp: String): Int? {
        val item = prefixes(xmp, ITEM_NS, listOf("Item"))
        return directoryItems(xmp).firstOrNull { flag(it, item, "Semantic") == "MotionPhoto" }
            ?.let { flag(it, item, "Length")?.toIntOrNull() }
    }

    /** Hands [action] the start and end of each `rdf:li` element of [xmp], in order. */
    private inline fun forEachListItem(xmp: String, action: (start: Int, end: Int) -> Unit) {
        var at = xmp.indexOf(ITEM_OPEN)
        while (at >= 0) {
            var next = at + ITEM_OPEN.length
            if (nameEnd(xmp, next) == next) {
                val close = xmp.indexOf(ITEM_CLOSE, next)
                if (close < 0) return
                next = close + ITEM_CLOSE.length
                action(at, next)
            }
            at = xmp.indexOf(ITEM_OPEN, next)
        }
    }

    private const val ITEM_OPEN = "<rdf:li"
    private const val ITEM_CLOSE = "</rdf:li>"

    /** The `rdf:li` items of the `Container:Directory`, each as its text. */
    private fun directoryItems(xmp: String): List<String> {
        val directory = directory(xmp) ?: return emptyList()
        return buildList { forEachListItem(directory) { start, end -> add(directory.substring(start, end)) } }
    }

    /** What the `Container:Directory` element of [xmp] holds, or null: that of the prefix that ranks first. */
    private fun directory(xmp: String): String? {
        val prefixes = prefixes(xmp, CONTAINER_NS, listOf("Container"))
        val opened = HashMap<String, Int>()
        var best = Int.MAX_VALUE
        var from = 0
        var to = 0
        var at = xmp.indexOf(DIRECTORY_END)
        while (at >= 0) {
            var start = at
            while (start > 0 && isName(xmp[start - 1])) start--
            val prefix = xmp.substring(start, at)
            val rank = prefixes[prefix]
            val after = at + DIRECTORY_END.length
            if (rank != null && start > 0 && xmp[start - 1] == '<') {
                opened.getOrPut(prefix) { after }
            } else if (rank != null && rank < best && start > 1 && xmp[start - 1] == '/' && xmp[start - 2] == '<') {
                opened[prefix]?.let { best = rank; from = it; to = start - 2 }
            }
            at = xmp.indexOf(DIRECTORY_END, after)
        }
        return if (best == Int.MAX_VALUE) null else xmp.substring(from, to)
    }

    private const val DIRECTORY_END = ":Directory>"

    private val VIDEO_FIELDS =
        setOf("MotionPhotoPresentationTimestampUs", "MicroVideo", "MicroVideoVersion", "MicroVideoOffset", "MicroVideoPresentationTimestampUs")

    /**
     * [xmp] for the still photo: `Camera:MotionPhoto` 0, the directory item of the video and the
     * MicroVideo fields gone, and the timestamp of the still frame gone. A gain map item stays. An
     * encoder writes the packet of another file through this too, since it writes no video (#212).
     */
    fun stillXmp(xmp: String): String {
        if ("MotionPhoto" !in xmp && "MicroVideo" !in xmp) return xmp
        val fields = StringBuilder(xmp.length)
        var copied = 0
        forEachProperty(xmp, camera(xmp)) { p ->
            // An attribute goes with the blank before it.
            val start = if (p.element) p.start else p.start - 1
            if (p.local == "MotionPhoto" && p.valueStart >= copied && xmp.substring(p.valueStart, p.valueEnd).trim() == "1") {
                fields.append(xmp, copied, p.valueStart).append('0')
                copied = p.valueEnd
            } else if (p.local in VIDEO_FIELDS && start >= copied && (p.element || skipBlanks(xmp, start) > start)) {
                fields.append(xmp, copied, start)
                copied = p.end
            }
        }
        val still = fields.append(xmp, copied, xmp.length).toString()

        val item = prefixes(xmp, ITEM_NS, listOf("Item"))
        val out = StringBuilder(still.length)
        copied = 0
        forEachListItem(still) { start, end ->
            if (flag(still.substring(start, end), item, "Semantic") == "MotionPhoto") {
                out.append(still, copied, start)
                copied = end
            }
        }
        return out.append(still, copied, still.length).toString()
    }

    /** [jpeg] with its XMP packet replaced by [change] of it; the bytes before and after stay. */
    private fun rewriteXmp(jpeg: ByteArray, change: (String) -> String): ByteArray {
        val signature = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()
        var at = 2
        while (at + 4 <= jpeg.size) {
            if ((jpeg[at].toInt() and 0xFF) != 0xFF) { at++; continue }   // a stray byte, as the decoder passes over
            val marker = jpeg[at + 1].toInt() and 0xFF
            if (marker == 0xFF) { at++; continue }
            if (marker <= 0x01 || marker in 0xD0..0xD8) { at += 2; continue }
            if (marker == 0xDA || marker == 0xD9) break
            val length = ((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF)
            if (length < 2 || at + 2 + length > jpeg.size) break
            if (marker == 0xE1 && length - 2 >= signature.size && (0 until signature.size).all { jpeg[at + 4 + it] == signature[it] }) {
                val old = jpeg.copyOfRange(at + 4 + signature.size, at + 2 + length).decodeToString()
                val packet = change(old).encodeToByteArray()
                val newLength = 2 + signature.size + packet.size
                if (newLength > 0xFFFF) return jpeg
                val head = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (newLength ushr 8).toByte(), newLength.toByte())
                return jpeg.copyOfRange(0, at) + head + signature + packet + jpeg.copyOfRange(at + 2 + length, jpeg.size)
            }
            at += 2 + length
        }
        return jpeg
    }

    /** The offset just after the EOI marker of the JPEG at the start of [data], or null. */
    private fun jpegEnd(data: ByteArray): Int? {
        var at = 2
        while (at + 2 <= data.size) {
            if ((data[at].toInt() and 0xFF) != 0xFF) { at++; continue }   // a stray byte, as the decoder passes over
            val marker = data[at + 1].toInt() and 0xFF
            if (marker == 0xFF) { at++; continue }
            if (marker == 0xD9) return at + 2
            if (marker <= 0x01 || marker in 0xD0..0xD8) { at += 2; continue }
            if (at + 4 > data.size) return null
            val length = ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
            if (length < 2 || at + 2 + length > data.size) return null
            at += 2 + length
            if (marker == 0xDA) {
                // The entropy-coded data runs to the next marker that is not a stuffed 0 or a restart.
                while (at + 1 < data.size) {
                    if ((data[at].toInt() and 0xFF) == 0xFF) {
                        val next = data[at + 1].toInt() and 0xFF
                        if (next != 0 && next !in 0xD0..0xD7) break
                    }
                    at++
                }
            }
        }
        return null
    }

    /** Where a Samsung trailer's `SEFH` index starts, from the `SEFT` footer at the end, or -1. */
    private fun samsungIndexStart(data: ByteArray, jpegEnd: Int): Int {
        if (data.size < 8 || CharArray(4) { (data[data.size - 4 + it].toInt() and 0xFF).toChar() }.concatToString() != "SEFT") return -1
        val size = (data[data.size - 8].toInt() and 0xFF) or ((data[data.size - 7].toInt() and 0xFF) shl 8) or
            ((data[data.size - 6].toInt() and 0xFF) shl 16) or ((data[data.size - 5].toInt() and 0xFF) shl 24)
        val start = data.size - 8 - size
        return if (start >= jpegEnd) start else -1
    }

    private fun indexOf(data: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
