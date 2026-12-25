package io.github.yuroyami.imagekodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The JVM's [withinCost], which FuzzTest runs every decode under (#274). */
class WithinCostTest {

    private var kept = 0

    @Test
    fun aGigabyteForASmallPictureFails() {
        val e = assertFailsWith<AssertionError> { withinCost("a mutant", 4_000) { repeat(16) { kept += ByteArray(1 shl 26).size } } }
        assertTrue(e.message!!.startsWith("a mutant allocated 1073"), e.message)
        // The same decode of a picture that needs it passes.
        withinCost("a large picture", 1L shl 28) { repeat(16) { kept += ByteArray(1 shl 26).size } }
    }

    @Test
    fun aDecodeThatOnlyComputesFailsAndOneThatWaitsDoesNot() {
        val e = assertFailsWith<AssertionError> {
            withinCost("a mutant", 0, maxCpuMillis = 20) { repeat(500_000_000) { kept = kept * 31 + it } }
        }
        assertTrue("of processor time; the limit is 20" in e.message!!, e.message)
        withinCost("a slow machine", 0, maxCpuMillis = 20) { Thread.sleep(200) }
    }

    @Test
    fun aDamagedSizeNeverOverflowsTheLimit() {
        assertEquals(4L * 12 * 10, argbBytes(12, 10))
        assertEquals(0, argbBytes(-20, 1_000))
        assertEquals(1L shl 30, argbBytes(Int.MAX_VALUE, Int.MAX_VALUE))
        withinCost("a mutant", argbBytes(Int.MAX_VALUE, Int.MAX_VALUE) * Int.MAX_VALUE) {}
    }
}
