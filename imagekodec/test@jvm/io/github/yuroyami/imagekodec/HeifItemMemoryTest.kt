package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.HeifParts.add
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** The coded data of an item is read where it lies, so reading a header does not copy a large file several times (#245). */
class HeifItemMemoryTest {

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    /** An item of 16 by 16 pixels and over 16 MB: the coded picture, then a padding OBU (type 15 of AV1's 6.2.2). */
    private fun padded(extents: Int): ByteArray {
        val coded = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(16, 16, IntArray(256) { 0xFF000000.toInt() or it * 0x010203 })))
        val size = 16 * 1024 * 1024
        val length = byteArrayOf((size and 0x7F or 0x80).toByte(), (size ushr 7 and 0x7F or 0x80).toByte(), (size ushr 14 and 0x7F or 0x80).toByte(), (size ushr 21).toByte())
        val data = coded.data + byteArrayOf(0x7A) + length + ByteArray(size)
        return HeifBuilder().apply { add(1, "av01", data, coded.properties + HeifParts.irot(1), extents = extents) }.build()
    }

    @Test
    fun anItemInOneRunIsReadWithoutACopy() {
        val file = padded(1)
        val calls = listOf<Pair<String, () -> Unit>>(
            "probe" to { ImageKodec.probe(file) },
            "decode" to { ImageKodec.decode(file) },
            "decode with orientation" to { ImageKodec.decode(file, applyOrientation = true) },
            "decode16" to { ImageKodec.decode16(file) },
            "decodeReduced" to { ImageKodec.decodeReduced(file, 2) },
            "decodeScaled" to { ImageKodec.decodeScaled(file, 8, 8) },
        )
        calls.forEach { it.second() } // warm up
        val got = calls.map { (name, call) -> name to allocated(call) }
        val report = "an item of 16 MB, bytes allocated: " + got.joinToString { "${it.first} ${it.second}" }
        println(report)
        assertTrue(got.all { it.second < 1024 * 1024 }, report)
        assertContentEquals(ImageKodec.decode(padded(2)).argb, ImageKodec.decode(file).argb)
    }

    /** An overlay needs its 16-bit canvas beside what the plain picture needs, and no copy of an input in RGB (#328). */
    @Test
    fun anOverlayAllocatesItsCanvasAndNoCopyOfItsInputs() {
        val side = 1024
        val coded = HeifParts.coded(ImageKodec.encodeAvif(KiteBitmap(side, side, IntArray(side * side) { 0xFF000000.toInt() or (it / side / 4) * 0x010101 })))
        val plain = HeifBuilder().apply { add(1, coded) }.build()
        val overlay = HeifBuilder().apply {
            add(1, "iovl", HeifParts.overlay(side, side, listOf(0, 0, 0, 65535), 0 to 0), listOf(HeifParts.ispe(side, side)))
            add(2, coded)
            references += Triple("dimg", 1L, longArrayOf(2))
        }.build()
        assertContentEquals(ImageKodec.decode(plain).argb, ImageKodec.decode(overlay).argb) // and warm up
        val a = allocated { ImageKodec.decode(plain) }
        val b = allocated { ImageKodec.decode(overlay) }
        val report = "$side by $side: the picture $a bytes, its overlay $b"
        println(report)
        assertTrue(b - a < 9L * side * side, report)
    }
}
