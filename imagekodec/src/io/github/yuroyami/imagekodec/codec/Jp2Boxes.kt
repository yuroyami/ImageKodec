package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ImageMetadata

/**
 * The JP2 file format of T.800 Annex I around a codestream: the signature box, the file type box,
 * the JP2 header box with the image header, the colour specification and, for alpha, the channel
 * definitions, then the metadata in UUID boxes and the contiguous codestream box.
 *
 * XMP goes in the UUID box that XMP Part 3 (1.1.4) assigns to JPEG 2000, and EXIF, its TIFF
 * structure alone, in the UUID box that exiftool reads as `JpgTiffExif->JP2`; exiftool warns of a
 * non-standard box when the `Exif\0\0` signature of a JPEG APP1 segment comes first. An ICC profile replaces the enumerated colour space when its data colour space matches
 * the image's (I.5.3.3).
 */
internal object Jp2Boxes {

    /** The type of a UUID box, "uuid". */
    private const val UUID = 0x75756964L

    private val XMP_UUID = byteArrayOf(
        0xBE.toByte(), 0x7A, 0xCF.toByte(), 0xCB.toByte(), 0x97.toByte(), 0xA9.toByte(), 0x42, 0xE8.toByte(),
        0x9C.toByte(), 0x71, 0x99.toByte(), 0x94.toByte(), 0x91.toByte(), 0xE3.toByte(), 0xAF.toByte(), 0xAC.toByte(),
    )

    /** "JpgTiffExif->JP2" in ASCII. */
    private val EXIF_UUID = "JpgTiffExif->JP2".encodeToByteArray()

    private val EXIF_SIGNATURE = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)

    fun file(
        width: Int, height: Int, components: Int, precision: Int, gray: Boolean, alpha: Boolean,
        metadata: ImageMetadata, codestream: ByteArray, brand: String = "jp2 ",
    ): ByteArray {
        val out = Jp2ByteBuffer(codestream.size + 256)
        header(out, width, height, components, precision, gray, alpha, metadata, brand)
        out.u32(8L + codestream.size)
        out.add(type("jp2c"))
        out.add(codestream)
        return out.toByteArray()
    }

    /** The bytes [file] adds to a codestream. */
    fun overhead(components: Int, alpha: Boolean, metadata: ImageMetadata): Int {
        val out = Jp2ByteBuffer(256)
        header(out, 1, 1, components, 8, components <= 2, alpha, metadata, "jp2 ")
        return out.size + 8
    }

    private fun header(
        out: Jp2ByteBuffer, width: Int, height: Int, components: Int, precision: Int, gray: Boolean, alpha: Boolean,
        metadata: ImageMetadata, brand: String,
    ) {
        out.u32(12); out.add(type("jP  ")); out.u32(0x0D0A870AL)
        // The file type box names the brand and lists it as the one compatible: `jph ` for an HTJ2K
        // codestream (T.814), which a Part 1 reader cannot decode.
        out.u32(20); out.add(type("ftyp")); out.add(type(brand)); out.u32(0); out.add(type(brand))

        val jp2h = Jp2ByteBuffer(128)
        // ihdr (I.5.3.1): compression type 7, the colour space known, no intellectual property box.
        jp2h.u32(22); jp2h.add(type("ihdr"))
        jp2h.u32(height.toLong()); jp2h.u32(width.toLong())
        jp2h.u16(components); jp2h.add(precision - 1); jp2h.add(7); jp2h.add(0); jp2h.add(0)
        val icc = metadata.icc?.takeIf { profileFits(it, gray) }
        if (icc != null) {
            jp2h.u32(11L + icc.size); jp2h.add(type("colr")); jp2h.add(if (brand == JPH && !restricted(icc)) 3 else 2); jp2h.add(0); jp2h.add(0); jp2h.add(icc)
        } else {
            jp2h.u32(15); jp2h.add(type("colr")); jp2h.add(1); jp2h.add(0); jp2h.add(0); jp2h.u32(if (gray) 17L else 16L)
        }
        if (alpha) {
            // cdef (I.5.3.6): each colour channel its own colour, the last one opacity for the whole image.
            jp2h.u32(10L + 6 * components); jp2h.add(type("cdef")); jp2h.u16(components)
            for (c in 0 until components) {
                jp2h.u16(c)
                if (c == components - 1) { jp2h.u16(1); jp2h.u16(0) } else { jp2h.u16(0); jp2h.u16(c + 1) }
            }
        }
        out.u32(8L + jp2h.size); out.add(type("jp2h")); out.add(jp2h.toByteArray())

        metadata.exif?.let { exif ->
            out.u32(8L + 16 + exif.size); out.add(type("uuid")); out.add(EXIF_UUID); out.add(exif)
        }
        metadata.xmp?.let { xmp ->
            val bytes = xmp.encodeToByteArray()
            out.u32(8L + 16 + bytes.size); out.add(type("uuid")); out.add(XMP_UUID); out.add(bytes)
        }
    }

    /** Whether [icc]'s data colour space (ICC.1 7.2.6) is that of a gray or an RGB image. */
    private fun profileFits(icc: ByteArray, gray: Boolean): Boolean =
        ColorChunks.profileSpace(icc) == if (gray) "GRAY" else "RGB "

    /**
     * Whether [icc] is of the restricted kind that colour method 2 stands for (T.800, Table I.9): an
     * input or display profile of one curve, or of a matrix and three curves, onto XYZ. One with lookup
     * tables, for which a reader prefers those, is not. Method 3 holds any profile. It belongs to
     * JPH (T.814, D.4.1), and a JP2 reader ignores a box of it, so a JP2 file says method 2 of every
     * profile, as OpenJPEG does: readers that hand the profile to a colour engine then use it (#316).
     */
    private fun restricted(icc: ByteArray): Boolean {
        if (icc.size < 132) return false
        val deviceClass = icc.decodeToString(12, 16)
        if (deviceClass != "scnr" && deviceClass != "mntr" || icc.decodeToString(20, 24) != "XYZ ") return false
        val count = Jp2Color.u32(icc, 128)
        if (count > (icc.size - 132) / 12) return false
        val tags = (0 until count.toInt()).mapTo(HashSet()) { icc.decodeToString(132 + 12 * it, 136 + 12 * it) }
        val model = if (ColorChunks.profileSpace(icc) == "GRAY") GRAY_MODEL else MATRIX_MODEL
        return tags.containsAll(model) && tags.none { it.startsWith("A2B") || it.startsWith("B2A") || it.startsWith("D2B") || it.startsWith("B2D") }
    }

    private val GRAY_MODEL = setOf("kTRC")
    private val MATRIX_MODEL = setOf("rXYZ", "gXYZ", "bXYZ", "rTRC", "gTRC", "bTRC")

    /** The brand of a file with an HTJ2K codestream (T.814, Annex D). */
    const val JPH = "jph "

    private fun type(name: String): ByteArray = name.encodeToByteArray()

    /** The XMP packet of a JP2 file's XMP UUID box, the EXIF block of its EXIF UUID box and its ICC profile, for `ImageKodec.readMetadata`. */
    fun read(data: ByteArray): ImageMetadata {
        var exif: ByteArray? = null
        var xmp: String? = null
        // ExifTool writes the UUID boxes after the codestream, whose box may give its length in 64 bits (#186, #259).
        Jp2Color.forEachBox(data, 0, data.size) { type, start, end, whole ->
            if (type == UUID && whole && end - start >= 16) {
                val id = data.copyOfRange(start, start + 16)
                val body = data.copyOfRange(start + 16, end)
                if (xmp == null && id.contentEquals(XMP_UUID)) xmp = body.decodeToString()
                if (exif == null && id.contentEquals(EXIF_UUID)) {
                    val signed = body.size >= 6 && body.copyOfRange(0, 6).contentEquals(EXIF_SIGNATURE)
                    exif = if (signed) body.copyOfRange(6, body.size) else body
                }
            }
        }
        val icc = try {
            Jp2Color.parse(data)?.colors?.firstOrNull { it.icc != null }?.icc
        } catch (_: Exception) {
            null
        }
        return ImageMetadata { this.exif = exif; this.xmp = xmp; this.icc = icc }
    }
}
