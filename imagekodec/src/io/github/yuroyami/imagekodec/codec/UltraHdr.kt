package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.GainMap
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.ImageMetadata
import io.github.yuroyami.imagekodec.JpegEncoderKind
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.MotionPhoto
import io.github.yuroyami.imagekodec.Orientation
import io.github.yuroyami.imagekodec.internal.flate.ByteArrayBuilder
import io.github.yuroyami.imagekodec.oriented

/**
 * The gain map of an Ultra HDR JPEG (#130). The main image carries a Multi-Picture Format
 * segment, an `APP2` that starts `MPF\0` and holds a TIFF structure whose MP Entry (tag `B002`)
 * gives the size and offset of each image, counted from the start of that TIFF structure (CIPA
 * DC-007, 5.2.3). The gain map is the image after the main one, with its parameters in an `hdrgm`
 * XMP packet (Android's Ultra HDR image format 1.0) or in an ISO 21496-1 `APP2` segment.
 */
internal object UltraHdr {

    private val MPF = byteArrayOf(0x4D, 0x50, 0x46, 0)
    private val ISO = "urn:iso:std:iso:ts:21496:-1\u0000".encodeToByteArray()
    private val XMP = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray()
    private val EXIF = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)

    /** The MPF segment this writes, from its marker to its end. */
    private const val MPF_SEGMENT = 90

    private class Segment(val marker: Int, val start: Int, val body: Int, val end: Int)

    /** The marker segments of [data] before its first scan. */
    private fun segments(data: ByteArray): List<Segment> = buildList {
        if (data.size < 4 || (data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) return@buildList
        var at = 2
        while (at + 4 <= data.size) {
            if ((data[at].toInt() and 0xFF) != 0xFF) { at++; continue }   // a stray byte, as the decoder passes over
            val marker = data[at + 1].toInt() and 0xFF
            if (marker == 0xFF) { at++; continue }
            if (marker <= 0x01 || marker in 0xD0..0xD7) { at += 2; continue }
            if (marker == 0xDA || marker == 0xD9) break
            val length = u16(data, at + 2)
            if (length < 2 || at + 2 + length > data.size) break
            add(Segment(marker, at, at + 4, at + 2 + length))
            at += 2 + length
        }
    }

    fun find(data: ByteArray): GainMap? {
        val segments = segments(data)
        val mpf = segments.firstOrNull { it.marker == 0xE2 && startsWith(data, it.body, it.end, MPF) } ?: return null
        val iso = segments.firstOrNull { it.marker == 0xE2 && startsWith(data, it.body, it.end, ISO) }
            ?.let { data.copyOfRange(it.body, it.end) }
        val tiff = mpf.body + MPF.size
        var examined = 0L
        for ((offset, size) in entries(data, tiff, mpf.end).drop(1)) {
            val from = tiff + offset
            val to = from + size
            if (offset <= 0 || size <= 4 || to > data.size) continue
            if ((data[from.toInt()].toInt() and 0xFF) != 0xFF || (data[from.toInt() + 1].toInt() and 0xFF) != 0xD8) continue
            // Images of a real file do not overlap. A hostile one can name the same bytes thousands of times.
            examined += size
            if (examined > data.size) break
            val image = data.copyOfRange(from.toInt(), to.toInt())
            if (!isGainMap(image)) continue
            return runCatching { GainMap(image, iso) }.getOrNull()
        }
        return null
    }

    /**
     * [primary], a rewrite of the first image of [original] that ended at [originalEnd], with its
     * MPF segment moved to the new end: the first entry gets the new size, and every later image,
     * which stays after the first, its new offset from the TIFF header (#132). A file with no MPF
     * segment comes back as it is.
     */
    fun shiftMpf(original: ByteArray, originalEnd: Int, primary: ByteArray): ByteArray {
        val before = segments(original).firstOrNull { it.marker == 0xE2 && startsWith(original, it.body, it.end, MPF) } ?: return primary
        val after = segments(primary).firstOrNull { it.marker == 0xE2 && startsWith(primary, it.body, it.end, MPF) } ?: return primary
        val oldTiff = before.body + MPF.size
        val newTiff = after.body + MPF.size
        val entries = entryPositions(primary, newTiff, after.end)
        if (entries.isEmpty()) return primary
        val little = primary[newTiff].toInt() == 0x49
        val out = primary.copyOf()
        fun read(at: Int): Long = if (little) (0..3).fold(0L) { v, i -> v or ((out[at + i].toLong() and 0xFF) shl (8 * i)) }
            else (0..3).fold(0L) { v, i -> (v shl 8) or (out[at + i].toLong() and 0xFF) }
        fun write(at: Int, value: Long) {
            for (i in 0..3) out[at + i] = (value ushr (if (little) 8 * i else 24 - 8 * i)).toByte()
        }
        for ((n, at) in entries.withIndex()) {
            if (n == 0) { write(at + 4, primary.size.toLong()); continue }
            val offset = read(at + 8)
            if (offset == 0L) continue
            val absolute = oldTiff + offset - originalEnd + primary.size
            write(at + 8, absolute - newTiff)
        }
        return out
    }

    /** Where the last image that the MPF segment of [data] lists ends, or 0 when it lists none after the first. */
    fun imagesEnd(data: ByteArray): Int {
        val mpf = segments(data).firstOrNull { it.marker == 0xE2 && startsWith(data, it.body, it.end, MPF) } ?: return 0
        val tiff = mpf.body + MPF.size
        return entries(data, tiff, mpf.end).drop(1).maxOfOrNull { (offset, size) ->
            val from = tiff + offset
            val fits = offset > 0 && size > 4 && from + size <= data.size
            if (fits && u16(data, from.toInt()) == 0xFFD8) (from + size).toInt() else 0
        } ?: 0
    }

    /** Where each 16-byte MP Entry of the TIFF structure at [tiff] starts. */
    private fun entryPositions(data: ByteArray, tiff: Int, end: Int): List<Int> {
        if (tiff + 8 > end) return emptyList()
        val little = data[tiff].toInt() == 0x49 && data[tiff + 1].toInt() == 0x49
        if (!little && !(data[tiff].toInt() == 0x4D && data[tiff + 1].toInt() == 0x4D)) return emptyList()
        fun short(at: Int): Int = if (little) (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8) else u16(data, at)
        fun long(at: Int): Long = if (little) short(at).toLong() or (short(at + 2).toLong() shl 16) else (short(at).toLong() shl 16) or short(at + 2).toLong()
        val ifd = tiff + long(tiff + 4)
        if (ifd + 2 > end) return emptyList()
        val count = short(ifd.toInt())
        for (i in 0 until count) {
            val entry = ifd.toInt() + 2 + i * 12
            if (entry + 12 > end) return emptyList()
            if (short(entry) != 0xB002) continue
            val bytes = long(entry + 4)
            val values = tiff + long(entry + 8)
            if (bytes < 16 || values + bytes > end) return emptyList()
            return List((bytes / 16).toInt()) { values.toInt() + it * 16 }
        }
        return emptyList()
    }

    /** The offset and size of each image the MP Entry of the TIFF structure at [tiff] lists. */
    private fun entries(data: ByteArray, tiff: Int, end: Int): List<Pair<Long, Long>> {
        if (tiff >= end) return emptyList()
        val little = data[tiff].toInt() == 0x49
        fun long(at: Int): Long = if (little) (0..3).fold(0L) { v, k -> v or ((data[at + k].toLong() and 0xFF) shl (8 * k)) }
            else (0..3).fold(0L) { v, k -> (v shl 8) or (data[at + k].toLong() and 0xFF) }
        return entryPositions(data, tiff, end).map { long(it + 8) to long(it + 4) }
    }

    private fun isGainMap(image: ByteArray): Boolean = segments(image).any {
        (it.marker == 0xE2 && startsWith(image, it.body, it.end, ISO)) ||
            (it.marker == 0xE1 && startsWith(image, it.body, it.end, XMP) &&
                image.copyOfRange(it.body, it.end).decodeToString().contains("hdrgm:"))
    }

    /**
     * [bitmap] with [metadata]: the main image, then the gain map unchanged after it when it
     * still covers [bitmap], with an MPF segment that points to it. A gain map of another aspect
     * ratio is left out together with the HDR fields of the XMP packet, so that no reader looks
     * for a gain map that is not there. The fields that promise the video of a Motion Photo go too,
     * and so does an ICC profile that is not one of RGB.
     */
    fun encode(bitmap: KiteBitmap, quality: Int, metadata: ImageMetadata, kind: JpegEncoderKind, cancel: (() -> Unit)?): ByteArray =
        encode(bitmap.width, bitmap.height, MetadataIo.describing(metadata, MetadataIo.RGB), JpegEncoder.headerEnd(kind)) {
            JpegEncoder.encodeWith(bitmap, quality, it, kind, cancel)
        }

    /**
     * The main image of [width] by [height] that [write] makes with the segments it is given
     * placed at [segmentsAt], with [metadata] as [encode] above places it.
     */
    fun encode(width: Int, height: Int, metadata: ImageMetadata, segmentsAt: Int, write: (ByteArray) -> ByteArray): ByteArray {
        val gainMap = metadata.gainMap?.takeIf { covers(it, width, height) }
        val xmp = metadata.xmp?.let { if (gainMap != null) withDirectory(it, gainMap.jpeg.size) else withoutHdr(it) }
            ?.let { MotionPhoto.stillXmp(it) }
        val head = ByteArrayBuilder(256)
        head.append(MetadataIo.jpegSegments(ImageMetadata { exif = metadata.exif; this.xmp = xmp; icc = metadata.icc }))
        if (gainMap == null) return write(head.toByteArray())
        gainMap.primaryIso?.takeIf { it.size + 2 <= 0xFFFF }?.let {
            head.append(byteArrayOf(0xFF.toByte(), 0xE2.toByte(), ((it.size + 2) ushr 8).toByte(), (it.size + 2).toByte()))
            head.append(it)
        }
        head.append(mpf(0, 0, 0))
        val segments = head.toByteArray()
        val primary = write(segments)
        val at = segmentsAt + segments.size - MPF_SEGMENT
        val tiff = at + 4 + MPF.size
        mpf(primary.size, primary.size - tiff, gainMap.jpeg.size).copyInto(primary, at)
        return primary + gainMap.jpeg
    }

    /**
     * A gain map covers a bitmap of the same aspect ratio, to within a pixel of the gain map:
     * a reader scales it to the main image (Ultra HDR 1.0, "Gain map"). A turned or cropped
     * image has another one.
     */
    private fun covers(gainMap: GainMap, width: Int, height: Int): Boolean =
        kotlin.math.abs(gainMap.width.toLong() * height - gainMap.height.toLong() * width) <= width.toLong() + height

    /** The MPF segment of a main image of [primary] bytes and a gain map of [size] bytes at [offset] from its TIFF header. */
    private fun mpf(primary: Int, offset: Int, size: Int): ByteArray {
        val out = ByteArrayBuilder(MPF_SEGMENT)
        fun b(vararg v: Int) { for (x in v) out.append(x.toByte()) }
        fun long(v: Int) = b(v ushr 24, v ushr 16, v ushr 8, v)
        b(0xFF, 0xE2, 0, MPF_SEGMENT - 2)
        out.append(MPF)
        b(0x4D, 0x4D, 0, 0x2A); long(8)
        b(0, 3)
        b(0xB0, 0x00, 0, 7); long(4); b(0x30, 0x31, 0x30, 0x30) // MP Format Version "0100"
        b(0xB0, 0x01, 0, 4); long(1); long(2) // Number of Images
        b(0xB0, 0x02, 0, 7); long(32); long(50) // MP Entry, after this IFD
        long(0)
        long(0x030000); long(primary); long(0); b(0, 0, 0, 0) // Baseline MP Primary Image
        long(0); long(size); long(offset); b(0, 0, 0, 0)
        return out.toByteArray()
    }

    /** [xmp] with [change] of each `Container:Directory` that names a gain map. */
    private fun withDirectories(xmp: String, change: String): String {
        val edits = TextEdits(xmp)
        forEachSpan(xmp, "<Container:Directory>", "</Container:Directory>") { start, end ->
            if (xmp.substring(start, end).contains("GainMap")) edits.replace(start, end, change)
        }
        return edits.result()
    }

    /** [xmp] with a `Container:Directory` that lists the main image and the gain map of [length] bytes, as Ultra HDR 1.0 writes it. */
    internal fun withDirectory(xmp: String, length: Int): String = withDirectories(
        xmp,
        """<Container:Directory><rdf:Seq><rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li>""" +
            """<rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="GainMap" Item:Mime="image/jpeg" Item:Length="$length"/></rdf:li></rdf:Seq></Container:Directory>""",
    )

    /**
     * [xmp] without its `hdrgm` fields and without a `Container:Directory` that names a gain map.
     * The packet of a gain map itself, which gives `hdrgm:GainMapMax`, stays as it is: encoding
     * a gain map writes its parameters.
     */
    internal fun withoutHdr(xmp: String): String {
        if (!xmp.contains("hdrgm") && !xmp.contains("GainMap")) return xmp
        if (xmp.contains("hdrgm:GainMapMax")) return xmp
        return withDirectories(withoutHdrElements(withoutHdrFields(xmp)), "")
    }

    private fun wordEnd(s: String, from: Int): Int {
        var at = from
        while (at < s.length && (s[at] in 'a'..'z' || s[at] in 'A'..'Z' || s[at] in '0'..'9' || s[at] == '_')) at++
        return at
    }

    /** [xmp] without its `hdrgm` attributes and the declaration of that prefix, each with the blanks before it. */
    private fun withoutHdrFields(xmp: String): String {
        val edits = TextEdits(xmp)
        var at = xmp.indexOf(HDRGM)
        while (at >= 0) {
            var next = at + HDRGM.length
            val name = if (xmp.startsWith("xmlns:", at - 6)) at - 6 else at
            var start = name
            while (start > edits.end && xmp[start - 1] in " \t\n\u000B\u000C\r") start--
            val local = if (xmp.getOrNull(next) == ':') wordEnd(xmp, next + 1).takeIf { it > next + 1 } else next
            if (start < name && local != null && xmp.startsWith("=\"", local)) {
                val quote = xmp.indexOf('"', local + 2)
                if (quote < 0) break
                next = quote + 1
                edits.replace(start, next)
            }
            at = xmp.indexOf(HDRGM, next)
        }
        return edits.result()
    }

    /** [xmp] without its `hdrgm` elements. */
    private fun withoutHdrElements(xmp: String): String {
        // Where each name closes, found once: a search from every element would read a packet with none closed again and again.
        val closes = HashMap<String, ArrayDeque<Int>>()
        forEachSpan(xmp, "</$HDRGM:", ">", opens = { xmp.getOrNull(wordEnd(xmp, it)) == '>' }) { start, end ->
            closes.getOrPut(xmp.substring(start + 2 + HDRGM.length + 1, end - 1)) { ArrayDeque() }.addLast(end)
        }
        val open = "<$HDRGM:"
        val edits = TextEdits(xmp)
        var tagEnd = -1
        var at = xmp.indexOf(open)
        while (at >= 0) {
            var next = at + open.length
            val nameEnd = wordEnd(xmp, next)
            if (nameEnd > next) {
                if (tagEnd < nameEnd) tagEnd = xmp.indexOf('>', nameEnd)
                if (tagEnd < 0) break
                val name = xmp.substring(next, nameEnd)
                val end = if (tagEnd > nameEnd && xmp[tagEnd - 1] == '/') tagEnd + 1 else closes[name]?.let { ends ->
                    while (ends.isNotEmpty() && ends.first() - name.length - 4 - HDRGM.length <= tagEnd) ends.removeFirst()
                    ends.firstOrNull()
                }
                if (end != null) {
                    edits.replace(at, end)
                    next = end
                }
            }
            at = xmp.indexOf(open, next)
        }
        return edits.result()
    }

    private const val HDRGM = "hdrgm"

    /**
     * [gainMap] turned by [orientation], as the main image is turned, with its own XMP and ISO
     * 21496-1 segments, or null when it cannot be decoded. A gray gain map stays single-channel.
     */
    fun oriented(gainMap: GainMap, orientation: Orientation): GainMap? = runCatching {
        val bitmap = ImageKodec.decode(gainMap.jpeg).oriented(orientation)
        val gray = bitmap.argb.all { ((it ushr 16) and 0xFF) == (it and 0xFF) && ((it ushr 8) and 0xFF) == (it and 0xFF) }
        val own = ByteArrayBuilder(1024)
        for (s in segments(gainMap.jpeg)) {
            if (s.marker !in 0xE1..0xEF) continue
            if (s.marker == 0xE1 && startsWith(gainMap.jpeg, s.body, s.end, EXIF)) continue
            own.append(gainMap.jpeg.copyOfRange(s.start, s.end))
        }
        GainMap(JpegEncoder.encode(bitmap, 95, own.toByteArray(), gray), gainMap.primaryIso)
    }.getOrNull()

    private fun u16(d: ByteArray, at: Int): Int = ((d[at].toInt() and 0xFF) shl 8) or (d[at + 1].toInt() and 0xFF)

    private fun startsWith(d: ByteArray, from: Int, end: Int, prefix: ByteArray): Boolean {
        if (end - from < prefix.size) return false
        for (i in prefix.indices) if (d[from + i] != prefix[i]) return false
        return true
    }
}
