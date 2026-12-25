package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.be32
import io.github.yuroyami.imagekodec.HeifParts.ispe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Files whose structures hold one another thousands of levels deep: a reader that called itself for each would run out of stack. */
class NestedStructureTest {

    private val picture = KiteBitmap(8, 8, IntArray(64) { 0xFF000000.toInt() or (it * 0x040201) })

    @Test
    fun headerBoxesInsideAJp2HeaderBoxAreNotRead() {
        val icc = ProfileFixtures.rgb(1.8)
        val file = ImageKodec.encodeJp2(picture, Jp2EncodeOptions(lossless = true), ImageMetadata(icc = icc))
        val at = (4 until file.size).first { file.copyOfRange(it, it + 4).decodeToString() == "jp2h" }
        val header = (0..3).fold(0) { v, k -> (v shl 8) or (file[at - 4 + k].toInt() and 0xFF) }
        val nest = ByteArray(8 * DEPTH)
        for (i in 0 until DEPTH) {
            be32(nest.size - 8 * i).copyInto(nest, 8 * i)
            "jp2h".encodeToByteArray().copyInto(nest, 8 * i + 4)
        }
        val deep = file.copyOf(at - 4) + be32(header + nest.size) + file.copyOfRange(at, at - 4 + header) + nest + file.copyOfRange(at - 4 + header, file.size)

        assertEquals(8, ImageKodec.probe(deep).width)
        assertContentEquals(picture.argb, ImageKodec.decode(deep).argb)
        assertContentEquals(icc, ImageKodec.readMetadata(deep).icc)
    }

    @Test
    fun aJpegItemHoldsNoHeifFile() {
        var file = ImageKodec.encodeJpeg(picture, 90)
        repeat(1500) { file = HeifBuilder("mif1", listOf("mif1")).apply { add(1, "jpeg", file, listOf(ispe(8, 8))) }.build() }
        assertFailsWith<ImageDecodeException> { ImageKodec.probe(file) }
        assertFailsWith<ImageDecodeException> { ImageKodec.decode(file) }
        assertNull(ImageKodec.readMetadata(file).icc)
        // One level down is refused as well, for what the item holds and not for its depth.
        val one = HeifBuilder("mif1", listOf("mif1")).apply { add(1, "jpeg", ImageKodec.encodeAvif(picture), listOf(ispe(8, 8))) }.build()
        assertFailsWith<ImageDecodeException> { ImageKodec.probe(one) }
    }

    private companion object {
        const val DEPTH = 20_000
    }
}
