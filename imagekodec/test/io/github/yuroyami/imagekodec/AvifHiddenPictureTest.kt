package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.AvifProperty
import io.github.yuroyami.imagekodec.internal.Budget
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** AVIF items whose data codes pictures beside the one they show, each held to the size of that one (#274). */
class AvifHiddenPictureTest {

    private val plain = AvifMatrixFixtures.m14t18
    private val refusal = "a coded picture of 16384 by 16384 for an item of 12 by 10"

    private fun refused(file: ByteArray): String = assertFailsWith<ImageTooLargeException> { ImageKodec.decode(file) }.message.orEmpty()

    @AfterTest
    fun restoreLimits() {
        Budget.limits = Budget.Limits()
    }

    /** With a work limit of [pixels] probe and decode both take [file], and with one pixel less both refuse it. */
    private fun assertWork(pixels: Long, file: ByteArray, decode: Boolean = true) {
        Budget.limits = Budget.Limits(maxWork = pixels)
        val info = ImageKodec.probe(file)
        assertTrue(info.isDecodable, info.unsupportedReason)
        if (decode) ImageKodec.decode(file)
        Budget.limits = Budget.Limits(maxWork = pixels - 1)
        val reason = "$pixels pixels of work"
        assertTrue(reason in ImageKodec.probe(file).unsupportedReason.orEmpty())
        assertTrue(reason in assertFailsWith<UnsupportedImageException> { ImageKodec.decode(file) }.message.orEmpty())
    }

    @Test
    fun aHiddenPictureMayBeLargerThanTheShownOneByABound() {
        val want = ImageKodec.decode(plain).argb
        assertContentEquals(want, ImageKodec.decode(AvifHiddenPictures.before(1024)).argb)
        val file = AvifHiddenPictures.before(16384)
        assertTrue(refusal in refused(file))
        assertTrue(refusal in assertFailsWith<ImageTooLargeException> { ImageKodec.probe(file) }.message.orEmpty())
    }

    @Test
    fun hiddenPicturesAddUpToTheWorkLimit() {
        assertWork(2L * 1024 * 1024 + 12 * 10, AvifHiddenPictures.before(1024, count = 2))
    }

    /** The tiles of a grid and its alpha image may all name the same bytes, so the limit holds for all of them together. */
    @Test
    fun hiddenPicturesInTheTilesOfAGridAddUp() {
        assertWork(8L * (3 * 256 * 256 + 64 * 64), AvifHiddenPictures.grid(rows = 2, columns = 2, hidden = 3, side = 256, alpha = true))
        val many = AvifHiddenPictures.grid(rows = 10, columns = 20, hidden = 250, side = 1024)
        Budget.limits = Budget.Limits()
        assertFalse(ImageKodec.probe(many).isDecodable)
        assertFailsWith<UnsupportedImageException> { ImageKodec.decode(many) }
    }

    /** A phone's 48 megapixels in tiles of 512 with an alpha image as large take less than a fifth of the limit, 2^29 pixels. */
    @Test
    fun aLargeGridStaysFarUnderTheWorkLimit() {
        val tile = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(512, 512, IntArray(512 * 512) { 0xFF406080.toInt() })))
        val ids = 16 * 12
        val file = HeifBuilder().apply {
            shared = true
            for (id in 1..2) {
                add(id, "grid", HeifParts.grid(12, 16, 8064, 6048), listOf(HeifParts.ispe(8064, 6048)) + if (id == 2) listOf(HeifParts.alphaType) else emptyList(), hidden = id == 2)
                references += Triple("dimg", id.toLong(), LongArray(ids) { (id * 1000 + it).toLong() })
            }
            references += Triple("auxl", 2L, longArrayOf(1))
            for (id in 1..2) repeat(ids) { add(id * 1000 + it, tile) }
        }.build()
        assertTrue(ImageKodec.probe(file).isDecodable)
        val work = 2L * ids * 512 * 512
        assertTrue(work * 5 < 1L shl 29)
        assertWork(work, file, decode = false)
    }

    @Test
    fun aLayerOrAnOperatingPointHasTheSameBound() {
        for (property in listOf(AvifHiddenPictures.lsel, AvifHiddenPictures.a1op)) {
            assertTrue(refusal in refused(AvifHiddenPictures.before(16384, property = property)))
        }
    }

    @Test
    fun theLayersOverTheChosenOneAreNotDecoded() {
        val want = ImageKodec.decode(plain).argb
        assertContentEquals(want, ImageKodec.decode(AvifHiddenPictures.layerAbove(16384, AvifHiddenPictures.lsel)).argb)
        assertTrue(refusal in refused(AvifHiddenPictures.layerAbove(16384, null)))
    }

    @Test
    fun theFirstFrameOfATrackHasTheSameBound() {
        fun track(sample: ByteArray) = HeifBuilder(major = "avis", brands = listOf("avis", "msf1", "miaf")).apply {
            primary = null
            addTrack(1, "av01", 12, 10, AvifHiddenPictures.av1C, listOf(sample))
        }.build()
        assertEquals(12, ImageKodec.decode(track(AvifHiddenPictures.shown)).width)
        assertTrue(refusal in refused(track(AvifHiddenPictures.large(16384) + AvifHiddenPictures.shown)))
    }
}

/** The files of [AvifHiddenPictureTest], made from [AvifMatrixFixtures.m14t18] and AV1 headers without tiles. */
internal object AvifHiddenPictures {
    private val source = AvifContainer.parse(AvifMatrixFixtures.m14t18)
    private val item = source.items.getValue(source.primary!!)

    /** The OBUs of the shown picture, a sequence header first. */
    val shown: ByteArray = source.itemData(item)
    val av1C: ByteArray = box("av1C", item.property<AvifProperty.Av1Config>()!!.payload)
    val lsel: ByteArray = box("lsel", byteArrayOf(0, 0))
    val a1op: ByteArray = box("a1op", byteArrayOf(0))

    /** [count] pictures of [side] by [side] that are never shown, then the shown one. */
    fun before(side: Int, count: Int = 1, property: ByteArray? = null): ByteArray {
        var data = ByteArray(0)
        repeat(count) { data += large(side) }
        return file(data + shown, property)
    }

    /**
     * A grid of tiles of 64 by 64, and with [alpha] such a grid as its alpha image. All tiles name the same data: [hidden]
     * pictures of [side] by [side] and then the tile.
     */
    fun grid(rows: Int, columns: Int, hidden: Int, side: Int, alpha: Boolean = false): ByteArray {
        val tile = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(64, 64, IntArray(4096) { 0xFF406080.toInt() })))
        var data = ByteArray(0)
        repeat(hidden) { data += large(side) }
        val coded = HeifParts.Coded(data + tile.data, tile.properties)
        val count = rows * columns
        return HeifBuilder().apply {
            shared = true
            add(1, "grid", HeifParts.grid(rows, columns, columns * 64, rows * 64), listOf(HeifParts.ispe(columns * 64, rows * 64)))
            references += Triple("dimg", 1L, LongArray(count) { it + 2L })
            repeat(count) { add(it + 2, coded) }
            if (alpha) {
                add(count + 2, "grid", HeifParts.grid(rows, columns, columns * 64, rows * 64), listOf(HeifParts.ispe(columns * 64, rows * 64), HeifParts.alphaType), hidden = true)
                references += Triple("dimg", count + 2L, LongArray(count) { it + count + 3L })
                references += Triple("auxl", count + 2L, longArrayOf(1))
                repeat(count) { add(it + count + 3, coded) }
            }
        }.build()
    }

    /** The shown picture in layer 0, one of [side] by [side] in layer 1, and the shown picture again. */
    fun layerAbove(side: Int, property: ByteArray?): ByteArray = file(shown + large(side, layer = 1) + shown, property)

    /** A temporal delimiter, a sequence header and the header of a frame whose tiles never come. */
    fun large(side: Int, layer: Int = 0): ByteArray = obu(2, ByteArray(0)) + obu(1, sequence(side)) + obu(3, frame(side), layer) + obu(2, ByteArray(0))

    private fun file(data: ByteArray, property: ByteArray?): ByteArray = HeifBuilder().apply {
        val ispe = box("ispe", ByteArray(4) + be32(12) + be32(10))
        add(1, "av01", data, listOfNotNull(ispe to false, av1C to true, property?.let { it to true }))
    }.build()

    private fun be32(v: Int) = ByteArray(4) { (v ushr (24 - 8 * it)).toByte() }
    private fun box(type: String, payload: ByteArray) = be32(8 + payload.size) + type.encodeToByteArray() + payload

    /** An OBU with a size of one byte, and with an extension when it is of a [layer] over 0. */
    private fun obu(type: Int, payload: ByteArray, layer: Int = 0): ByteArray {
        val header = if (layer == 0) byteArrayOf((type shl 3 or 2).toByte()) else byteArrayOf((type shl 3 or 6).toByte(), (layer shl 3).toByte())
        return header + payload.size.toByte() + payload
    }

    /** Bits written most significant first, each value with its width. */
    private fun bits(vararg fields: Pair<Int, Int>): ByteArray {
        val all = fields.flatMap { (width, value) -> List(width) { value ushr (width - 1 - it) and 1 } }
        return ByteArray((all.size + 7) / 8) { b -> (0 until 8).fold(0) { v, i -> v * 2 + (all.getOrNull(b * 8 + i) ?: 0) }.toByte() }
    }

    /** sequence_header_obu( ) of a reduced still picture at level 31, with 128-sample superblocks and no tool on. */
    private fun sequence(side: Int) = bits(3 to 0, 1 to 1, 1 to 1, 5 to 31, 4 to 15, 4 to 15, 16 to side - 1, 16 to side - 1, 1 to 1, 5 to 0, 8 to 0, 1 to 1)

    /** uncompressed_header( ) of it, with uniform tiles, as many as its size asks for, and zeros from there on. */
    private fun frame(side: Int) = bits(3 to 0, 1 to 1, 32 to 0, 32 to 0, 32 to 0, 32 to 0, 32 to 0, 32 to 0)
}
