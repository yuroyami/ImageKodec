package io.github.yuroyami.imagekodec

/** JPEG XR files with hard tile edges. The encoder writes soft ones (codec subversion 1), and the same bits read as subversion 9. */
internal object JxrHardTiles {
    /** Where the codestream header of [jxr] starts. */
    fun header(jxr: ByteArray): Int {
        val signature = "WMPHOTO".encodeToByteArray()
        return (0..jxr.size - 7).first { at -> signature.indices.all { jxr[at + it] == signature[it] } }
    }

    /** Whether a tile row of [file] starts at the number of a column just past the last one, where jxrlib leaves its row buffer. */
    fun overruns(width: Int, height: Int, tile: Int): Boolean = (width..width + 1).any { it < height && it % (tile / 16) == 0 }

    /** A picture of [width] by [height] macroblocks in tiles of [tile] pixels. */
    fun file(width: Int, height: Int, tile: Int, overlap: Int, chroma: JxrChroma): ByteArray {
        val picture = KiteBitmap(width * 16, height * 16, IntArray(width * height * 256) { (0xFF shl 24) or (it * 1000 and 0xFFFFFF) })
        val jxr = ImageKodec.encodeJxr(picture, JxrEncodeOptions(quality = 80, chroma = chroma, overlap = overlap, tileSize = tile))
        val at = header(jxr) + 8
        jxr[at] = ((jxr[at].toInt() and 0xF0) or 9).toByte()
        return jxr
    }
}
