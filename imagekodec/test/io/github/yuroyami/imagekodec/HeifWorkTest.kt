package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import io.github.yuroyami.imagekodec.HeifParts.irot
import io.github.yuroyami.imagekodec.HeifParts.ispe
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Small HEIF files that name their items many times. The times here are generous: before the fix the same call took many
 * times as long, and grew with the square of the count.
 */
class HeifWorkTest {

    private val black = listOf(0, 0, 0, 65535)

    /** 64 by 64 pixels, each another colour, with 4:2:0 chroma. */
    private val tile = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(64, 64, IntArray(4096) { i -> 0xFF000000.toInt() or (i % 64 * 4 shl 16) or (i / 64 * 4 shl 8) or (i * 37 and 0xFF) }), 80))

    private fun file(build: HeifBuilder.() -> Unit) = HeifBuilder().apply(build).build()

    @Test
    fun longReferenceListsAreReadOnce() {
        val count = 65535
        val f = file {
            add(1, "iovl", HeifParts.overlay(16, 16, black, *Array(count) { 15 to 15 }), listOf(ispe(16, 16)))
            add(2, tile)
            add(3, tile, HeifParts.alphaType)
            references += Triple("dimg", 1L, LongArray(count) { 2 })
            repeat(4) { references += Triple("auxl", 3L, LongArray(count) { if (it == count - 1) 2 else 9 }) }
        }
        val probed = measureTime { assertTrue(ImageKodec.probe(f).isDecodable) }
        assertTrue(probed < 5.seconds, "probe took $probed")
    }

    /** References of another kind stand between an item and those it asks for, as `cdsc` does for a description. */
    @Test
    fun manyReferencesOfAnotherKindDoNotSlowEachLookup() {
        val count = 20000
        val drawn = HeifParts.overlay(16, 16, black, *Array(count) { 15 to 15 })
        for ((type, data, input) in listOf(Triple("iovl", drawn, 2L), Triple("iovl", drawn, 3L), Triple("grid", HeifParts.grid(1, 1, 64, 64), 2L))) {
            val f = file {
                add(1, type, data, listOf(ispe(if (type == "iovl") 16 else 64, if (type == "iovl") 16 else 64)))
                add(2, "iden", ByteArray(0), listOf(irot(1)), hidden = true)
                add(3, tile)
                references += Triple("dimg", 1L, LongArray(count) { input })
                references += Triple("dimg", 2L, longArrayOf(3))
                repeat(count) { references += Triple("cdsc", 4L, longArrayOf(5)) }
            }
            val took = measureTime {
                assertTrue(ImageKodec.probe(f).isDecodable)
                // The grid of one tile names 20,000.
                if (type == "iovl") ImageKodec.decode(f) else assertFailsWith<ImageDecodeException> { ImageKodec.decode(f) }
            }
            assertTrue(took < 20.seconds, "$type of item $input took $took")
        }
    }
}
