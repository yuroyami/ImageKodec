package io.github.yuroyami.imagekodec.codec

import io.github.yuroyami.imagekodec.ColorProfile
import io.github.yuroyami.imagekodec.internal.UnpackBudget
import io.github.yuroyami.imagekodec.internal.flate.Zlib

/**
 * Reads what each format declares about its color space for [ColorProfile]. A damaged
 * chunk or segment is ignored rather than failing the probe, as libpng ignores a bad
 * ancillary chunk and libjpeg an incomplete profile: color information never decides
 * whether an image decodes.
 */
internal object ColorChunks {

    /** PNG's color chunks, gathered as the probe walks past them. */
    class Png {
        var icc: ByteArray? = null
        var iccName: String? = null
        var srgbIntent: Int? = null
        var gamma: Int? = null
        var chromaticities: IntArray? = null
        var cicp: IntArray? = null
        var contentLight: IntArray? = null
        var masteringDisplay: IntArray? = null
        private val budget = UnpackBudget()

        /** Takes [body] of chunk [type] if it is a color chunk other than `iCCP`; the first of each kind counts. */
        fun take(type: String, body: ByteArray) {
            when (type) {
                "sRGB" -> if (srgbIntent == null && body.size == 1 && body[0].toInt() in 0..3) srgbIntent = body[0].toInt()
                "gAMA" -> if (gamma == null && body.size == 4) gamma = u32be(body, 0).toInt().takeIf { it > 0 }
                "cHRM" -> if (chromaticities == null && body.size == 32) {
                    chromaticities = IntArray(8) { u32be(body, it * 4).toInt() }.takeIf { v -> v.all { it >= 0 } }
                }
                "cICP" -> if (cicp == null && body.size == 4) cicp = IntArray(4) { body[it].toInt() and 0xFF }
                "cLLi" -> if (contentLight == null && body.size == 8) contentLight = lightLevels(body, 0, 2)
                "mDCv" -> if (masteringDisplay == null && body.size == 24) masteringDisplay = masteringDisplay(body, 0)
            }
        }

        /** Takes the `iCCP` chunk whose body lies between [from] and [until] in [data], unless one before it counts. */
        fun takeIccp(data: ByteArray, from: Int, until: Int) {
            if (icc != null) return
            var nul = from
            while (nul < until && data[nul].toInt() != 0) nul++
            if (nul - from !in 1..79 || nul + 2 > until || data[nul + 1].toInt() != 0) return
            val stream = nul + 2
            val profile = budget.unpack { room ->
                // A profile opens with its length, so its buffer grows to that and no further and needs no copy
                // to trim it (#269). A stream that holds more than its profile says is refused there.
                val head = Zlib.decompress(data, maximumSize = 4, checkAdler = false, stopAtMaximum = true, from = stream, until = until)
                val declared = if (head.size == 4) u32be(head, 0) else 0L
                Zlib.decompress(data, maximumSize = declared.coerceIn(1, room), checkAdler = false, from = stream, until = until)
            } ?: return
            // libpng refuses a profile whose header disagrees with its length, and so do browsers.
            if (profile.size < 132 || u32be(profile, 0) != profile.size.toLong()) return
            icc = profile
            iccName = CharArray(nul - from) { (data[from + it].toInt() and 0xFF).toChar() }.concatToString()
        }

        fun profile(): ColorProfile? =
            if (icc == null && srgbIntent == null && gamma == null && chromaticities == null && cicp == null &&
                contentLight == null && masteringDisplay == null
            ) {
                null
            } else {
                // Not the form with braces alone, where these names are the builder's own.
                ColorProfile.Builder().also {
                    it.icc = icc
                    it.iccName = iccName
                    it.srgbIntent = srgbIntent
                    it.gamma = gamma
                    it.chromaticities = chromaticities
                    it.cicp = cicp
                    it.contentLight = contentLight
                    it.masteringDisplay = masteringDisplay
                }.build().also { it.png = true }
            }
    }

    /** [count] big-endian 32-bit light levels from [at], capped at Int.MAX_VALUE, which no display reaches. */
    fun lightLevels(d: ByteArray, at: Int, count: Int): IntArray =
        IntArray(count) { u32be(d, at + 4 * it).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

    /**
     * A mastering display as PNG's `mDCv` and the ISOBMFF `mdcv` box both lay it out: red,
     * green, blue and white x and y in 16 bits each, then two 32-bit luminances.
     */
    fun masteringDisplay(d: ByteArray, at: Int): IntArray {
        val out = IntArray(10)
        for (i in 0 until 8) out[i] = ((d[at + 2 * i].toInt() and 0xFF) shl 8) or (d[at + 2 * i + 1].toInt() and 0xFF)
        lightLevels(d, at + 16, 2).copyInto(out, 8)
        return out
    }

    /**
     * The ICC profile a JPEG carries in `APP2` `ICC_PROFILE` segments before its scan,
     * joined in sequence order. As libjpeg's `jpeg_read_icc_profile`, a set with a
     * missing, repeated or inconsistent segment yields nothing.
     */
    fun jpegIcc(data: ByteArray): ByteArray? {
        var at = 2
        var starts: IntArray? = null
        var ends = IntArray(0)
        while (at + 4 <= data.size) {
            if ((data[at].toInt() and 0xFF) != 0xFF) { at++; continue }   // a stray byte, as the decoder passes over
            val marker = data[at + 1].toInt() and 0xFF
            if (marker == 0xFF) { at++; continue }
            if (marker == 0xD8 || marker <= 0x01 || marker in 0xD0..0xD7) { at += 2; continue }
            if (marker == 0xDA || marker == 0xD9) break
            val length = ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
            if (length < 2 || at + 2 + length > data.size) break
            if (marker == 0xE2 && length >= 16 && isIccSignature(data, at + 4)) {
                val sequence = data[at + 16].toInt() and 0xFF
                val count = data[at + 17].toInt() and 0xFF
                if (count == 0 || sequence == 0 || sequence > count) return null
                val set = starts ?: IntArray(count).also { starts = it; ends = IntArray(count) }
                if (set.size != count || set[sequence - 1] != 0) return null
                set[sequence - 1] = at + 18
                ends[sequence - 1] = at + 2 + length
            }
            at += 2 + length
        }
        val set = starts ?: return null
        if (set.any { it == 0 }) return null
        // One array of the whole size: joining part by part copies the profile once per segment (#298).
        val profile = ByteArray(set.indices.sumOf { ends[it] - set[it] })
        var to = 0
        for (i in set.indices) {
            data.copyInto(profile, to, set[i], ends[i])
            to += ends[i] - set[i]
        }
        return profile
    }

    private fun isIccSignature(d: ByteArray, at: Int): Boolean {
        val signature = "ICC_PROFILE"
        for (i in signature.indices) if (d[at + i].toInt() != signature[i].code) return false
        return d[at + signature.length].toInt() == 0
    }

    /** A BMP V5 header's embedded profile (`PROFILE_EMBEDDED`), at an offset from the header's start. */
    fun bmpIcc(data: ByteArray): ByteArray? {
        if (data.size < 14 + 124 || u32le(data, 14) != 124L) return null
        if (u32le(data, 14 + 56) != 0x4D424544L) return null   // 'MBED'
        val offset = 14 + u32le(data, 14 + 112)
        val size = u32le(data, 14 + 116)
        if (size <= 0 || offset > data.size || size > data.size - offset) return null
        return data.copyOfRange(offset.toInt(), (offset + size).toInt())
    }

    /** True for a GIF application extension named `ICCRGBG1` with authentication code `012`. */
    fun isGifIcc(name: String): Boolean = name == "ICCRGBG1012"

    fun profile(icc: ByteArray?): ColorProfile? = icc?.takeIf { it.isNotEmpty() }?.let { ColorProfile { this.icc = it } }

    /**
     * The data colour space of [icc] as its header names it (ICC.1 7.2.6), "RGB " or "GRAY" say, or
     * null without a whole header. It fixes how many channels the samples beside the profile have.
     */
    fun profileSpace(icc: ByteArray?): String? =
        if (icc == null || icc.size < 128) null else icc.copyOfRange(16, 20).decodeToString()

    private fun u32be(d: ByteArray, at: Int): Long =
        ((d[at].toLong() and 0xFF) shl 24) or ((d[at + 1].toLong() and 0xFF) shl 16) or
            ((d[at + 2].toLong() and 0xFF) shl 8) or (d[at + 3].toLong() and 0xFF)

    private fun u32le(d: ByteArray, at: Int): Long =
        (d[at].toLong() and 0xFF) or ((d[at + 1].toLong() and 0xFF) shl 8) or
            ((d[at + 2].toLong() and 0xFF) shl 16) or ((d[at + 3].toLong() and 0xFF) shl 24)
}
