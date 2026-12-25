package io.github.yuroyami.imagekodec.heic

import io.github.yuroyami.imagekodec.ExperimentalHeifCodecApi
import io.github.yuroyami.imagekodec.HeifBuilder
import io.github.yuroyami.imagekodec.HeifEncodeParameters
import io.github.yuroyami.imagekodec.HeifPlanes

/** A HEIC grid whose tiles all name the same data, which codes several pictures (#274). */
@OptIn(ExperimentalHeifCodecApi::class)
internal object HeicManyPictures {
    private fun be32(v: Int) = ByteArray(4) { (v ushr (24 - 8 * it)).toByte() }
    private fun box(type: String, payload: ByteArray) = be32(8 + payload.size) + type.encodeToByteArray() + payload
    private fun ispe(side: Int) = box("ispe", ByteArray(4) + be32(side) + be32(side)) to false

    /** Two by two tiles of 512 by 512, each of [pictures] flat pictures. */
    fun grid(pictures: Int): ByteArray {
        val gray = HeifPlanes(512, 512, 8, 8, 0, 0, arrayOf(ShortArray(512 * 512) { 100 }), intArrayOf(512), true)
        val coded = HevcHeifEncoder.encode(gray, HeifEncodeParameters(60, false, 1), null)
        val data = ByteArray(coded.data.size * pictures) { coded.data[it % coded.data.size] }
        return HeifBuilder(major = "heic", brands = listOf("heic", "mif1")).apply {
            shared = true
            add(1, "grid", byteArrayOf(0, 0, 1, 1, 4, 0, 4, 0), listOf(ispe(1024)))
            references += Triple("dimg", 1L, longArrayOf(2, 3, 4, 5))
            for (id in 2..5) add(id, "hvc1", data, listOf(ispe(512), box("hvcC", coded.configuration) to true), hidden = true)
        }.build()
    }
}
