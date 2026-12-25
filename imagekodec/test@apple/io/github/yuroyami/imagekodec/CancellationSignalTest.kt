package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The Swift forms of the facade (#238). `tools/ThrowsContract.swift` checks them from Swift. */
class CancellationSignalTest {
    private val picture = KiteBitmap(64, 256, IntArray(64 * 256) { 0xFF000000.toInt() or it * 7919 })

    /** Says no once, for the question before the work, and then yes. */
    private class SecondTime : CancellationSignal {
        var asked = 0
        override fun isCancelled(): Boolean = ++asked > 1
    }

    @Test
    fun aSignalStopsADecodeAndAnEncodeThatRun() {
        val png = ImageKodec.encodePng(picture)
        val decode = SecondTime()
        assertFailsWith<ImageCancelledException> { ImageKodec.decode(png, false, ColorTarget.Source, decode) }
        assertEquals(2, decode.asked)
        val encode = SecondTime()
        assertFailsWith<ImageCancelledException> { ImageKodec.encodeJpeg(picture, 80, encode) }
        assertEquals(2, encode.asked)
    }

    @Test
    fun aSignalThatSaysNoChangesNothing() {
        val never = CancellationSignal { false }
        val png = ImageKodec.encodePng(picture)
        assertContentEquals(png, ImageKodec.encodePng(picture, never))
        assertContentEquals(picture.argb, ImageKodec.decode(png, false, ColorTarget.Source, never).argb)
    }
}
