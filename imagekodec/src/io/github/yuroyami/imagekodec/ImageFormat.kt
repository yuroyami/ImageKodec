package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.AvifContainer

/**
 * Image container formats ImageKodec can *identify* from magic bytes. Sniffing
 * intentionally recognises more formats than [ImageKodec.decode] currently
 * handles: "that's a WebP we can't decode yet" is a far better error than
 * "unknown format".
 */
public enum class ImageFormat {
    PNG,
    JPEG,
    GIF,
    BMP,
    WEBP,
    TIFF,
    JP2,

    /** AV1 Image File Format: an ISO base media file whose `ftyp` names the `avif` or `avis` brand. */
    AVIF,

    /** JPEG XL: a bare codestream that starts `FF 0A`, or its container, which starts with a `JXL ` box. */
    JXL,

    /**
     * JPEG XR (ITU-T T.832 | ISO/IEC 29199-2), formerly HD Photo and Windows Media Photo, the
     * image format of XPS documents: the TIFF-like container of its Annex A, which starts `II BC`
     * and a version byte of 0 (HD Photo) or 1.
     */
    JXR,

    /**
     * HEIC: a HEIF file (ISO/IEC 23008-12) whose image is not AV1, normally HEVC. Its `ftyp` names a
     * brand of the HEVC family (`heic`, `heix`, `heim`, `heis`, `hevc`, `hevx`, `hevm`, `hevs`), or
     * only `mif1` or `msf1` with a primary item or first track that is not AV1. Decoding the HEVC
     * pictures needs the `imagekodec-heic` module.
     */
    HEIC,
    ;

    public companion object {
        /**
         * Identify the format from the first bytes of [data], or null if no known
         * magic matches. Needs at most 12 bytes, except for an ISO base media file
         * whose AVIF or HEVC brand is listed among its compatible brands rather than as
         * its major brand, which needs its whole `ftyp` box, and a HEIF file that names
         * only `mif1` or `msf1`, which needs its `meta` box; shorter input is never an
         * error, just an unidentified one.
         */
        public fun sniff(data: ByteArray): ImageFormat? {
            fun at(i: Int): Int = if (i < data.size) data[i].toInt() and 0xFF else -1
            var heif: ImageFormat? = null

            return when {
                // \x89 P N G \r \n \x1a \n
                at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 &&
                    at(4) == 0x0D && at(5) == 0x0A && at(6) == 0x1A && at(7) == 0x0A -> PNG

                // SOI marker FF D8; the third byte is always another FF marker lead-in.
                at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> JPEG

                // "GIF87a" / "GIF89a"
                at(0) == 'G'.code && at(1) == 'I'.code && at(2) == 'F'.code &&
                    at(3) == '8'.code && (at(4) == '7'.code || at(4) == '9'.code) &&
                    at(5) == 'a'.code -> GIF

                // "RIFF" .... "WEBP"
                at(0) == 'R'.code && at(1) == 'I'.code && at(2) == 'F'.code && at(3) == 'F'.code &&
                    at(8) == 'W'.code && at(9) == 'E'.code && at(10) == 'B'.code && at(11) == 'P'.code -> WEBP

                // "II*\0" (little-endian) or "MM\0*" (big-endian), with '+' (43) for '*' (42) in a BigTIFF
                at(0) == 'I'.code && at(1) == 'I'.code && (at(2) == 0x2A || at(2) == 0x2B) && at(3) == 0x00 -> TIFF
                at(0) == 'M'.code && at(1) == 'M'.code && at(2) == 0x00 && (at(3) == 0x2A || at(3) == 0x2B) -> TIFF

                // JPEG XR: "II", the identifier BC and a version of 0 or 1 (T.832 A.6).
                at(0) == 'I'.code && at(1) == 'I'.code && at(2) == 0xBC && (at(3) == 0x00 || at(3) == 0x01) -> JXR

                // JPEG 2000: JP2 signature box (length 12, type "jP  ") or a raw
                // J2K codestream's SOC marker FF 4F.
                at(0) == 0x00 && at(1) == 0x00 && at(2) == 0x00 && at(3) == 0x0C &&
                    at(4) == 'j'.code && at(5) == 'P'.code && at(6) == ' '.code && at(7) == ' '.code -> JP2
                at(0) == 0xFF && at(1) == 0x4F -> JP2

                // JPEG XL: a bare codestream's marker FF 0A, or the container's signature box
                // (length 12, type "JXL ", then 0D 0A 87 0A).
                at(0) == 0xFF && at(1) == 0x0A -> JXL
                at(0) == 0x00 && at(1) == 0x00 && at(2) == 0x00 && at(3) == 0x0C &&
                    at(4) == 'J'.code && at(5) == 'X'.code && at(6) == 'L'.code && at(7) == ' '.code &&
                    at(8) == 0x0D && at(9) == 0x0A && at(10) == 0x87 && at(11) == 0x0A -> JXL

                // An 'ftyp' box naming an AVIF or HEVC brand, or a HEIF brand with a decisive primary item.
                at(4) == 'f'.code && at(5) == 't'.code && at(6) == 'y'.code && at(7) == 'p'.code &&
                    AvifContainer.heifFormat(data).also { heif = it } != null -> heif

                // "BM" last; two ASCII letters is the weakest magic of the set.
                at(0) == 'B'.code && at(1) == 'M'.code -> BMP

                else -> null
            }
        }
    }
}
