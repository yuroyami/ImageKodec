package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.avif.AvifContainer
import io.github.yuroyami.imagekodec.codec.avif.AvifItem
import io.github.yuroyami.imagekodec.codec.avif.AvifProperty

/** Boxes, and coded pictures taken out of AVIF files, for the HEIF files that tests build by hand with [HeifBuilder]. */
internal object HeifParts {
    fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    fun be16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
    fun box(type: String, payload: ByteArray) = be32(8 + payload.size) + type.encodeToByteArray() + payload

    fun ispe(w: Int, h: Int) = box("ispe", ByteArray(4) + be32(w) + be32(h)) to false
    fun nclx(p: Int, t: Int, m: Int, full: Boolean) =
        box("colr", "nclx".encodeToByteArray() + be16(p) + be16(t) + be16(m) + byteArrayOf(if (full) 0x80.toByte() else 0)) to false

    /** A turn of [angle] times 90 degrees anticlockwise. */
    fun irot(angle: Int) = box("irot", byteArrayOf(angle.toByte())) to true

    /** A mirror: top for bottom with [axis] 0, left for right with 1. */
    fun imir(axis: Int) = box("imir", byteArrayOf(axis.toByte())) to true

    /** The [w] by [h] pixels whose centre lies [dx] and [dy] from the image's. */
    fun clap(w: Int, h: Int, dx: Int = 0, dy: Int = 0) =
        box("clap", be32(w) + be32(1) + be32(h) + be32(1) + be32(dx) + be32(1) + be32(dy) + be32(1)) to true

    val alphaType = box("auxC", ByteArray(4) + "urn:mpeg:mpegB:cicp:systems:auxiliary:alpha".encodeToByteArray() + byteArrayOf(0)) to true

    /** One coded picture: its data, and its properties `av1C`, `ispe` and `colr`. */
    class Coded(val data: ByteArray, val properties: List<Pair<ByteArray, Boolean>>)

    /** The primary picture of the AVIF file [avif], which must be one coded item. */
    fun coded(avif: ByteArray): Coded = AvifContainer.parse(avif).let { c -> coded(c, c.items.getValue(c.primary!!)) }

    /** The alpha image of the AVIF file [avif]. */
    fun codedAlpha(avif: ByteArray): Coded = AvifContainer.parse(avif).let { c ->
        val plane = coded(c, c.items.values.first { it.property<AvifProperty.AuxType>() != null })
        Coded(plane.data, plane.properties + alphaType)
    }

    private fun coded(c: AvifContainer, item: AvifItem): Coded {
        val properties = ArrayList<Pair<ByteArray, Boolean>>()
        properties += box("av1C", item.property<AvifProperty.Av1Config>()!!.payload) to true
        item.property<AvifProperty.Extent>()?.let { properties += ispe(it.width.toInt(), it.height.toInt()) }
        item.property<AvifProperty.Nclx>()?.let { properties += nclx(it.primaries, it.transfer, it.matrix, it.fullRange) }
        return Coded(c.itemData(item), properties)
    }

    fun HeifBuilder.add(id: Int, coded: Coded, vararg more: Pair<ByteArray, Boolean>) =
        add(id, "av01", coded.data, coded.properties + more, hidden = id != primary)

    /** The data of an `iovl` item: its [fill] as 16-bit red, green, blue and alpha, its size, and the offset of each input. */
    fun overlay(width: Int, height: Int, fill: List<Int>, vararg offsets: Pair<Int, Int>): ByteArray =
        byteArrayOf(0, 0) + fill.fold(ByteArray(0)) { a, v -> a + be16(v) } + be16(width) + be16(height) +
            ByteArray(offsets.size * 4) { i ->
                val v = offsets[i / 4].let { (x, y) -> if (i % 4 < 2) x else y }
                (if (i % 2 == 0) v ushr 8 else v).toByte()
            }

    /** The data of a `grid` item. */
    fun grid(rows: Int, columns: Int, width: Int, height: Int): ByteArray =
        byteArrayOf(0, 0, (rows - 1).toByte(), (columns - 1).toByte()) + be16(width) + be16(height)
}
