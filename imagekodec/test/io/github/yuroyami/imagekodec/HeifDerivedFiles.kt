package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import io.github.yuroyami.imagekodec.HeifParts.alphaType
import io.github.yuroyami.imagekodec.HeifParts.clap
import io.github.yuroyami.imagekodec.HeifParts.imir
import io.github.yuroyami.imagekodec.HeifParts.irot
import io.github.yuroyami.imagekodec.HeifParts.ispe

/** Small AVIF files whose primary image is derived from others, for `FuzzTest` to mutate (#255). */
internal object HeifDerivedFiles {
    private fun picture(seed: Int, alpha: Boolean = false, width: Int = 8, height: Int = 8): HeifParts.Coded {
        val b = KiteBitmap(width, height, IntArray(width * height) { i -> 0xFF000000.toInt() or if (alpha) (i * 4 and 0xFF) * 0x010101 else i * seed })
        val coded = HeifParts.coded(ImageKodec.encodeAvif(b, HeifEncodeOptions(lossless = true)))
        return if (alpha) HeifParts.Coded(coded.data, coded.properties + alphaType) else coded
    }

    private fun file(build: HeifBuilder.() -> Unit) = HeifBuilder().apply(build).build()

    /** Two inputs on a half clear canvas: one cut and turned, one with alpha. The overlay has an alpha image too. */
    val overlay: ByteArray = file {
        add(1, "iovl", HeifParts.overlay(16, 12, listOf(65535, 0, 9000, 32768), -1 to 2, 6 to 3), listOf(ispe(16, 12), irot(3)))
        add(2, picture(0x030201), clap(6, 4), irot(1), imir(0))
        add(3, picture(0x010304))
        add(4, picture(0, alpha = true))
        add(5, picture(0, alpha = true, 16, 12))
        references += Triple("dimg", 1L, longArrayOf(2, 3))
        references += Triple("auxl", 4L, longArrayOf(3))
        references += Triple("auxl", 5L, longArrayOf(1))
    }

    /** An identity, with alpha, of a cut and turned picture. */
    val identity: ByteArray = file {
        add(1, "iden", ByteArray(0), listOf(imir(1)))
        add(2, picture(0x030201), clap(6, 4), irot(1))
        add(3, picture(0, alpha = true, 4, 6))
        references += Triple("dimg", 1L, longArrayOf(2))
        references += Triple("auxl", 3L, longArrayOf(1))
    }

    /** Half the sum of two turned pictures, as a sample transform. */
    val sampleTransform: ByteArray = file {
        val halfSum = byteArrayOf(0x02, 5, 1, 2, 128.toByte(), 0, 0, 0, 0, 2, 131.toByte())
        add(1, "sato", halfSum, listOf(ispe(8, 8)) + picture(1).properties.filter { it.first.decodeToString(4, 8) == "colr" } +
            (HeifParts.box("pixi", ByteArray(4) + byteArrayOf(3, 8, 8, 8)) to false))
        add(2, picture(0x030201), irot(2))
        add(3, picture(0x010304), irot(2))
        references += Triple("dimg", 1L, longArrayOf(2, 3))
    }

    val all: List<Pair<String, ByteArray>> = listOf("overlay" to overlay, "identity" to identity, "sample-transform" to sampleTransform)
}
