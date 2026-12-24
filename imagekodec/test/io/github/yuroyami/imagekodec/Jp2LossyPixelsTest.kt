package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The exact pixels of lossy JPEG 2000 decodes. The 9/7 synthesis is fixed-point integer arithmetic, so
 * every target gives the same ones, and a faster loop has to as well. The hashes are those of the decoder
 * before its loops were rewritten (#266).
 */
class Jp2LossyPixelsTest {

    private fun picture(w: Int, h: Int): KiteBitmap {
        var seed = 1
        return KiteBitmap(w, h, IntArray(w * h) { i ->
            seed = seed * 1103515245 + 12345
            val x = i % w
            val y = i / w
            val n = (seed ushr 16) and 15
            val blue = (if ((x / 8 + y / 8) and 1 == 0) 40 else 200) + n
            (0xFF shl 24) or (((x * 4 + n) and 255) shl 16) or (((y * 5 + n * 2) and 255) shl 8) or blue
        })
    }

    private fun fnv(h: Int, v: Int): Int = (h xor v) * 0x01000193

    @Test
    fun theyStayTheSame() {
        for ((size, tile, want) in listOf(
            Triple(61 to 47, 0 to 0, 1265817533),
            Triple(64 to 64, 0 to 0, 891516735),
            // Tiles of odd size start at odd samples, so high-pass ones come first.
            Triple(75 to 58, 33 to 17, -1632926075),
            Triple(1 to 40, 0 to 0, 41425647),
            Triple(40 to 1, 0 to 0, -65689809),
            Triple(2 to 3, 0 to 0, 1971282959),
        )) {
            var hash = FNV_START
            for (styled in listOf(false, true)) {
                val file = ImageKodec.encodeJp2(
                    picture(size.first, size.second),
                    Jp2EncodeOptions(
                        quality = 70, tileWidth = tile.first, tileHeight = tile.second, levels = 3,
                        codeBlockWidth = 16, codeBlockHeight = 16, bypass = styled, resetContexts = styled,
                        verticalCausal = styled, segmentationSymbols = styled,
                    ),
                )
                for (reduction in 1..2) {
                    hash = fnv(hash, ImageKodec.decodeReduced(file, reduction).argb.fold(FNV_START, ::fnv))
                }
            }
            assertEquals(want, hash, "${size.first}x${size.second}")
        }
    }

    private companion object {
        const val FNV_START = -2128831035
    }
}
