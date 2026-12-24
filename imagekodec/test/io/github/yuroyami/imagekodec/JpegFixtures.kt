package io.github.yuroyami.imagekodec

/** One JPEG marker segment: FF, the marker, a 16-bit length that counts itself, then the body. */
internal fun jpegSegment(marker: Int, body: ByteArray): ByteArray =
    byteArrayOf(0xFF.toByte(), marker.toByte(), ((body.size + 2) ushr 8).toByte(), (body.size + 2).toByte()) + body

/**
 * A baseline JPEG, [width] by [height], of three YCbCr components with a scan each. [factors] holds
 * their sampling as the frame header stores it, and [qualities] each one's quality. All three use
 * quantization slot 0, written again before each scan whose quality differs from the last (#275, #276).
 */
internal fun nonInterleavedJpeg(width: Int, height: Int, factors: List<Int>, qualities: List<Int> = List(3) { 80 }): ByteArray {
    val hMax = factors.maxOf { it shr 4 }
    val vMax = factors.maxOf { it and 15 }
    // A gray JPEG of the component's own size codes the blocks its scan holds, in the same order.
    val planes = List(3) { c ->
        val w = (width * (factors[c] shr 4) + hMax - 1) / hMax
        val h = (height * (factors[c] and 15) + vMax - 1) / vMax
        val plane = KiteBitmap(w, h, IntArray(w * h) { i ->
            val x = i % w * width / w
            val y = i / w * height / h
            gray((x * (2 + c) + y * (3 - c) + (if ((x / 11 + y / 7 + c) % 3 == 0) 50 else 0) + (x * 7 + y * 13) % 9) and 0xFF)
        })
        ImageKodec.encodeJpeg(plane, JpegEncodeOptions(quality = qualities[c], grayscale = JpegGrayscale.Always))
    }
    fun segments(jpeg: ByteArray, marker: Int): ByteArray {
        var out = ByteArray(0)
        var at = 2
        while (true) {
            val end = at + 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
            if (jpeg[at + 1] == marker.toByte()) out += jpeg.copyOfRange(at, end)
            // The scan's data follows its header, and only EOI follows that.
            if (jpeg[at + 1] == 0xDA.toByte()) return if (marker == 0xDA) jpeg.copyOfRange(end, jpeg.size - 2) else out
            at = end
        }
    }
    val frame = byteArrayOf(8, (height ushr 8).toByte(), height.toByte(), (width ushr 8).toByte(), width.toByte(), 3) +
        factors.flatMapIndexed { c, f -> listOf((c + 1).toByte(), f.toByte(), 0) }.toByteArray()
    var out = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + jpegSegment(0xC0, frame) + segments(planes[0], 0xC4)
    for (c in 0..2) {
        if (c == 0 || qualities[c] != qualities[c - 1]) out += segments(planes[c], 0xDB)
        out += jpegSegment(0xDA, byteArrayOf(1, (c + 1).toByte(), 0, 0, 63, 0)) + segments(planes[c], 0xDA)
    }
    return out + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
}

/**
 * [jpeg] with an APP1 XMP segment holding [xmp] right after its SOI, as a camera writes it. An encoder
 * leaves out the fields that name a video, since it writes none (#212).
 */
internal fun withXmp(jpeg: ByteArray, xmp: String): ByteArray {
    val body = "http://ns.adobe.com/xap/1.0/\u0000".encodeToByteArray() + xmp.encodeToByteArray()
    val length = body.size + 2
    return jpeg.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length ushr 8).toByte(), length.toByte()) + body +
        jpeg.copyOfRange(2, jpeg.size)
}

/** Bytes that stand for an MP4 video of [n] bytes: an ftyp box, then filler. */
internal fun motionVideo(n: Int) = ByteArray(n) { (it * 31).toByte() }.also {
    byteArrayOf(0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70).copyInto(it)
}

/** The XMP of a Motion Photo 1.0 whose video, and gain map if any, take these many bytes. */
internal fun motionPhotoXmp(videoLength: Int, gainMapLength: Int? = null): String =
    """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">""" +
        """<rdf:Description xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" xmlns:Container="http://ns.google.com/photos/1.0/container/" """ +
        """xmlns:Item="http://ns.google.com/photos/1.0/container/item/" GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" """ +
        """GCamera:MotionPhotoPresentationTimestampUs="500000"><Container:Directory><rdf:Seq>""" +
        """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0" Item:Padding="0"/></rdf:li>""" +
        (gainMapLength?.let { """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="image/jpeg" Item:Semantic="GainMap" Item:Length="$it"/></rdf:li>""" } ?: "") +
        """<rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength" Item:Padding="0"/></rdf:li>""" +
        """</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"""

/** An Ultra HDR photo as [ImageKodec.encodeJpeg] writes it: the MPF segment first, then the gain map after the image. */
internal fun ultraHdrJpeg(): ByteArray {
    val gray = KiteBitmap(8, 8, IntArray(64) { 0xFF808080.toInt() })
    val gainMap = ImageKodec.encodeJpeg(gray, 90, ImageMetadata(xmp = """<x hdrgm:Version="1.0" hdrgm:GainMapMax="2"/>"""))
    val main = KiteBitmap(16, 16, IntArray(256) { 0xFF000000.toInt() or (it * 40503 and 0xFFFFFF) })
    return ImageKodec.encodeJpeg(main, 90, ImageMetadata(gainMap = GainMap(gainMap)))
}

/** A Samsung trailer with [video] in it: the marker, the video, an `SEFH` index and the `SEFT` footer with its size. */
internal fun samsungTrailer(video: ByteArray): ByteArray = "MotionPhoto_Data".encodeToByteArray() + video +
    "SEFH".encodeToByteArray() + ByteArray(20) + byteArrayOf(24, 0, 0, 0) + "SEFT".encodeToByteArray()

/** [jpeg] without its segments of type [marker] before the first scan: 0xC4 gives a Motion JPEG frame (#210). */
internal fun withoutSegments(jpeg: ByteArray, marker: Int): ByteArray {
    var out = jpeg.copyOf(2)
    var at = 2
    while (jpeg[at + 1] != 0xDA.toByte()) {
        val end = at + 2 + (((jpeg[at + 2].toInt() and 0xFF) shl 8) or (jpeg[at + 3].toInt() and 0xFF))
        if (jpeg[at + 1] != marker.toByte()) out += jpeg.copyOfRange(at, end)
        at = end
    }
    return out + jpeg.copyOfRange(at, jpeg.size)
}

/**
 * A baseline gray JPEG, [side] by [side], built by hand: one quantization table, one DC and one AC
 * Huffman table that each hold a single one-bit code, and [scans] copies of a scan with no data.
 * A comment segment of [padding] bytes lets a file with few scans pass the input-size budget too.
 * With [frameMarker] 0xC9 the frame is arithmetic coded, and the Huffman tables go unused.
 */
internal fun emptyScanJpeg(side: Int, scans: Int, padding: Int = 0, frameMarker: Int = 0xC0): ByteArray {
    val quantization = jpegSegment(0xDB, byteArrayOf(0) + ByteArray(64) { 1 })
    val frame = jpegSegment(
        frameMarker,
        byteArrayOf(8, (side ushr 8).toByte(), side.toByte(), (side ushr 8).toByte(), side.toByte(), 1, 1, 0x11, 0),
    )
    val tables = jpegSegment(0xC4, byteArrayOf(0x00, 1) + ByteArray(15) + byteArrayOf(0)) +   // DC 0: category 0
        jpegSegment(0xC4, byteArrayOf(0x10, 1) + ByteArray(15) + byteArrayOf(0))               // AC 0: end of block
    val scan = jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 0, 63, 0))
    val out = ArrayList<Byte>()
    fun add(b: ByteArray) = b.forEach { out.add(it) }
    add(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    if (padding > 0) add(jpegSegment(0xFE, ByteArray(padding)))
    add(quantization); add(frame); add(tables)
    repeat(scans) { add(scan) }
    add(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

/**
 * A gray 64 by 8 baseline JPEG: eight blocks in four restart intervals of two. The DC table has two
 * one-bit codes, "0" for category 0 and "1" for category 6, and the AC table only end of block.
 *  - a full interval: block A is "1" + 111111 + "0" (DC +63, then end of block) and block B is "0" + "0"
 *  - the second interval is short: block A only, and block B is not in the file
 * With [lost] the third interval is missing with the marker that starts it (#208).
 */
internal fun restartIntervalJpeg(lost: Boolean = false): ByteArray {
    val full = byteArrayOf(0xFE.toByte(), 0x3F)
    val short = byteArrayOf(0xFE.toByte())
    fun rst(n: Int) = byteArrayOf(0xFF.toByte(), (0xD0 + n).toByte())
    val entropy = full + rst(0) + short + (if (lost) ByteArray(0) else rst(1) + full) + rst(2) + full
    return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
        jpegSegment(0xDB, byteArrayOf(0) + ByteArray(64) { 1 }) +
        jpegSegment(0xC0, byteArrayOf(8, 0, 8, 0, 64, 1, 1, 0x11, 0)) +
        jpegSegment(0xC4, byteArrayOf(0x00, 2) + ByteArray(15) + byteArrayOf(0, 6)) +
        jpegSegment(0xC4, byteArrayOf(0x10, 1) + ByteArray(15) + byteArrayOf(0)) +
        jpegSegment(0xDD, byteArrayOf(0, 2)) +
        jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 0, 63, 0)) +
        entropy + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
}

/**
 * A progressive gray JPEG, [side] by [side], whose AC scans hold nothing but end-of-band runs:
 * one AC Huffman table with a single one-bit code for EOB14, and each scan nine EOB14 symbols
 * of 32767 blocks each, enough for 262144 blocks. [scans] lists each scan's Ah and Al over the
 * band 1 to 63. Every coefficient stays zero, so the image is flat gray whatever the scans do.
 */
internal fun eobRunJpeg(side: Int, scans: List<Pair<Int, Int>>): ByteArray {
    val quantization = jpegSegment(0xDB, byteArrayOf(0) + ByteArray(64) { 1 })
    val frame = jpegSegment(
        0xC2,
        byteArrayOf(8, (side ushr 8).toByte(), side.toByte(), (side ushr 8).toByte(), side.toByte(), 1, 1, 0x11, 0),
    )
    val table = jpegSegment(0xC4, byteArrayOf(0x10, 1) + ByteArray(15) + byteArrayOf(0xE0.toByte()))
    // Nine times: code 0, then fourteen one bits of run length. Padded with ones, 0xFF stuffed.
    val bits = StringBuilder()
    repeat(9) { bits.append('0').append("1".repeat(14)) }
    while (bits.length % 8 != 0) bits.append('1')
    val data = ArrayList<Byte>()
    for (i in bits.indices step 8) {
        val b = bits.substring(i, i + 8).toInt(2)
        data.add(b.toByte())
        if (b == 0xFF) data.add(0)
    }
    val out = ArrayList<Byte>()
    fun add(b: ByteArray) = b.forEach { out.add(it) }
    add(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    add(quantization); add(frame); add(table)
    for ((ah, al) in scans) {
        add(jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 1, 63, ((ah shl 4) or al).toByte())))
        add(data.toByteArray())
    }
    add(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

/**
 * An arithmetic-coded progressive gray JPEG, [side] by [side], whose scans hold no data: a DC
 * first scan, then one scan over the band 1 to 63 for each Ah and Al pair of [acScans]. A comment
 * segment of [padding] bytes keeps a file with few scans within the input-size budget.
 */
internal fun emptyArithmeticProgressiveJpeg(side: Int, acScans: List<Pair<Int, Int>>, padding: Int = 0): ByteArray {
    val out = ArrayList<Byte>()
    fun add(b: ByteArray) = b.forEach { out.add(it) }
    add(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    if (padding > 0) add(jpegSegment(0xFE, ByteArray(padding)))
    add(jpegSegment(0xDB, byteArrayOf(0) + ByteArray(64) { 1 }))
    add(jpegSegment(0xCA, byteArrayOf(8, (side ushr 8).toByte(), side.toByte(), (side ushr 8).toByte(), side.toByte(), 1, 1, 0x11, 0)))
    add(jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 0, 0, 0)))
    for ((ah, al) in acScans) add(jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 1, 63, ((ah shl 4) or al).toByte())))
    add(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

/**
 * A lossless gray JPEG, [side] by [side], with [scans] copies of a scan with no data, predictor 1:
 * one DC table whose one-bit code is category 0. A comment segment of [padding] bytes keeps a file
 * with few scans within the input-size budget.
 */
internal fun emptyLosslessJpeg(side: Int, scans: Int, padding: Int = 0): ByteArray {
    val out = ArrayList<Byte>()
    fun add(b: ByteArray) = b.forEach { out.add(it) }
    add(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    if (padding > 0) add(jpegSegment(0xFE, ByteArray(padding)))
    add(jpegSegment(0xC3, byteArrayOf(8, (side ushr 8).toByte(), side.toByte(), (side ushr 8).toByte(), side.toByte(), 1, 1, 0x11, 0)))
    add(jpegSegment(0xC4, byteArrayOf(0x00, 1) + ByteArray(15) + byteArrayOf(0)))
    repeat(scans) { add(jpegSegment(0xDA, byteArrayOf(1, 1, 0x00, 1, 0, 0))) }
    add(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}
