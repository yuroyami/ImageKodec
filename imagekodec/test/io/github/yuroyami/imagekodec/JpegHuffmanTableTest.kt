package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The frames of Motion JPEG leave out the example Huffman tables of T.81 K.3, which a decoder has to know (#210). */
class JpegHuffmanTableTest {

    private val source = KiteBitmap(40, 24, IntArray(40 * 24) { i -> argb(0xFF, i % 40 * 6, i / 40 * 10, i * 7 and 0xFF) })

    @Test
    fun missingTablesAreTheExampleOnes() {
        val whole = ImageKodec.encodeJpeg(source, quality = 85)
        val bare = withoutSegments(whole, 0xC4)
        assertTrue(bare.size < whole.size - 400)
        assertContentEquals(ImageKodec.decode(whole).argb, ImageKodec.decode(bare).argb)
        assertContentEquals(ImageKodec.decodeReduced(whole, 2).argb, ImageKodec.decodeReduced(bare, 2).argb)
        assertContentEquals(ImageKodec.decodeJpegComponents(whole).samples, ImageKodec.decodeJpegComponents(bare).samples)
    }

    /** [jpeg] with the table selectors of its first scan's first component set to [selectors]. */
    private fun naming(jpeg: ByteArray, selectors: Int): ByteArray {
        val scan = (0 until jpeg.size).first { jpeg[it] == 0xFF.toByte() && jpeg[it + 1] == 0xDA.toByte() }
        return jpeg.copyOf().also { it[scan + 6] = selectors.toByte() }
    }

    @Test
    fun aSlotWithNoExampleTableIsAFault() {
        val bare = withoutSegments(ImageKodec.encodeJpeg(source, quality = 85), 0xC4)
        for ((selectors, name) in listOf(0x20 to "DC huffman table 2", 0x03 to "AC huffman table 3")) {
            for (decode in listOf<(ByteArray) -> Unit>({ ImageKodec.decode(it) }, { ImageKodec.decodeReduced(it, 2) }, { ImageKodec.decodeJpegComponents(it) })) {
                val e = assertFailsWith<ImageDecodeException> { decode(naming(bare, selectors)) }
                assertTrue(name in e.message.orEmpty(), e.message)
            }
        }
    }

    @Test
    fun aDeepFileHasNoExampleTables() {
        val samples = KiteBitmap16(8, 8, 1, ShortArray(64) { (it * 1000).toShort() })
        for (options in listOf(JpegEncodeOptions(precision = 12), JpegEncodeOptions(precision = 12, lossless = true))) {
            val bare = withoutSegments(ImageKodec.encodeJpeg16(samples, options), 0xC4)
            val e = assertFailsWith<ImageDecodeException> { ImageKodec.decode(bare) }
            assertTrue("DC huffman table 0" in e.message.orEmpty(), e.message)
        }
    }
}
