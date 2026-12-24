package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.JpxDecoder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** SIZ fields are addressed relative to its marker, in network byte order. */
internal fun jp2WithGeometry(vararg fields: Pair<Int, Long>): ByteArray {
    val bytes = hex(JP2)
    val siz = (0 until bytes.size - 1).first {
        bytes[it] == 0xff.toByte() && bytes[it + 1] == 0x51.toByte()
    }
    for ((offset, value) in fields) repeat(4) { i ->
        bytes[siz + offset + i] = (value ushr (24 - i * 8)).toByte()
    }
    return bytes
}

internal fun invalidJp2Geometries(): List<ByteArray> = listOf(
    jp2WithGeometry(30 to 0x007fffffL, 34 to 0xf8000000L),
    jp2WithGeometry(30 to 1L),
    jp2WithGeometry(34 to 1L),
    jp2WithGeometry(22 to 0L),
    jp2WithGeometry(26 to 0L),
    jp2WithGeometry(6 to 34L, 14 to 2L, 22 to 2L),
    jp2WithGeometry(10 to 26L, 18 to 2L, 26 to 2L),
    jp2WithGeometry(6 to 65536L, 10 to 1L, 22 to 1L, 26 to 1L),
)

class Jp2GeometryTest {
    @Test
    fun malformedTileGeometryIsRefusedBeforeProcessing() {
        val duration = measureTime {
            for (bytes in invalidJp2Geometries()) {
                val error = assertFailsWith<ImageDecodeException> { ImageKodec.decode(bytes) }
                assertTrue("tile" in error.message.orEmpty(), error.message.orEmpty())
                assertFailsWith<ImageDecodeException> { ImageKodec.decodeReduced(bytes, 2) }
                assertFailsWith<ImageDecodeException> { ImageKodec.probe(bytes) }
                assertNull(JpxDecoder.decode(bytes))
            }
        }
        assertTrue(duration < 1.seconds, "invalid grids took $duration")
    }

    @Test
    fun tileIndexMustBelongToTheGrid() {
        val bytes = hex(JP2)
        val sot = (0 until bytes.size - 1).first {
            bytes[it] == 0xff.toByte() && bytes[it + 1] == 0x90.toByte()
        }
        bytes[sot + 5] = 1 // one-tile grid, tile index 1
        val error = assertFailsWith<ImageDecodeException> { ImageKodec.decode(bytes) }
        assertTrue("tile index" in error.message.orEmpty(), error.message.orEmpty())
        assertNull(JpxDecoder.decode(bytes))
    }

    /** The offset of [codestream]'s SIZ marker, from which the fields of [withFields] are counted. */
    private fun siz(codestream: ByteArray): Int = (0 until codestream.size - 1).first {
        codestream[it] == 0xff.toByte() && codestream[it + 1] == 0x51.toByte()
    }

    private fun withFields(data: ByteArray, vararg fields: Pair<Int, Long>): ByteArray = data.copyOf().also { out ->
        val at = siz(data)
        for ((offset, value) in fields) for (i in 0..3) out[at + offset + i] = (value ushr (24 - 8 * i)).toByte()
    }

    /** A small image near the end of the 31-bit reference grid, in a tile of 2^31 by 2^31. */
    internal fun farOutSeed(): ByteArray {
        val origin = (1L shl 31) - (1L shl 16)
        val cs = ImageKodec.encodeJp2(
            KiteBitmap(13, 9, IntArray(117) { 0xFF000000.toInt() or it * 0x020202 }),
            Jp2EncodeOptions(lossless = true, codestreamOnly = true, levels = 1),
        )
        return withFields(
            cs, 6 to origin + 13, 10 to origin + 9, 14 to origin, 18 to origin,
            22 to (1L shl 31), 26 to (1L shl 31), 30 to origin, 34 to origin,
        )
    }

    /** Table A.9 gives XTsiz and YTsiz 32 bits, and a file may ask for one tile however large (#256). */
    @Test
    fun aTileOf32BitsCoversTheImage() {
        val bitmap = KiteBitmap(16, 16, IntArray(256) { 0xFF000000.toInt() or (it * 0x010203) })
        val jp2 = ImageKodec.encodeJp2(bitmap, Jp2EncodeOptions(lossless = true, levels = 2))
        val half = ImageKodec.decodeReduced(jp2, 2)
        for (w in listOf(16L, 0x7FFFFFFFL, 0x80000000L, 0xFFFFFFFFL)) for (h in listOf(16L, 0x7FFFFFFFL, 0x80000000L, 0xFFFFFFFFL)) {
            val data = withFields(jp2, 22 to w, 26 to h)
            assertTrue(ImageKodec.probe(data).isDecodable, "tile $w by $h")
            assertContentEquals(bitmap.argb, ImageKodec.decode(data).argb, "tile $w by $h")
            assertContentEquals(half.argb, ImageKodec.decodeReduced(data, 2).argb, "tile $w by $h, reduced")
        }
    }

    /**
     * An image moved on the reference grid by a multiple of its largest precinct at the coarsest
     * level keeps its bands, precincts and code-blocks, so it decodes the same. The last one ends
     * at 2^31 - 1, where the end of its precinct is past an Int.
     */
    @Test
    fun anImageFarOutOnTheReferenceGridDecodesTheSame() {
        for (levels in listOf(0, 1)) for (tall in listOf(false, true)) {
            val step = 1L shl (15 + levels)
            val long = (step - 1).toInt()
            val short = 1 + levels
            val bitmap = KiteBitmap(if (tall) short else long, if (tall) long else short, IntArray(long * short) { 0xFF000000.toInt() or ((it * 7 xor (it shr 5)) and 255) * 0x010101 })
            val cs = ImageKodec.encodeJp2(bitmap, Jp2EncodeOptions(lossless = true, codestreamOnly = true, levels = levels))
            // The COD follows the 43 bytes of the SIZ of one component.
            assertEquals(levels, cs[siz(cs) + 52].toInt())
            for (origin in listOf(step, (1L shl 31) - step)) {
                val (size, offset, tileOffset) = if (tall) Triple(10, 18, 34) else Triple(6, 14, 30)
                val data = withFields(cs, size to origin + long, offset to origin, tileOffset to origin)
                assertTrue(ImageKodec.probe(data).isDecodable, "origin $origin")
                assertContentEquals(bitmap.argb, ImageKodec.decode(data).argb, "origin $origin, tall $tall")
            }
        }
    }

    /** Coordinates past 2^31 - 1 are refused, by the probe as by the decoder, and never read as a black picture (#256). */
    @Test
    fun anImageAreaPast31BitsIsRefused() {
        val cs = ImageKodec.encodeJp2(KiteBitmap(16, 16, IntArray(256) { -1 }), Jp2EncodeOptions(lossless = true, codestreamOnly = true))
        for (origin in listOf(0x7FFFFFF0L, 0x80000000L, 0xFFFFFFEFL)) for (vertical in listOf(false, true)) {
            val (size, offset, tileOffset) = if (vertical) Triple(10, 18, 34) else Triple(6, 14, 30)
            val data = withFields(cs, size to origin + 16, offset to origin, tileOffset to origin)
            val info = ImageKodec.probe(data)
            assertFalse(info.isDecodable, "origin $origin")
            val error = assertFailsWith<UnsupportedImageException> { ImageKodec.decode(data) }
            assertTrue(info.unsupportedReason.orEmpty() in error.message.orEmpty(), "${error.message} differs from ${info.unsupportedReason}")
        }
    }
}
