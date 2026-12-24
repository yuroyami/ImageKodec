package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A damaged symbol dictionary has to end. Its export flags are runs over the symbols, and before
 * the runs were bounded a negative or zero run kept the walk in place while the coder, out of data,
 * kept making up more: a damaged PDF page held the decoder past a 10-second watchdog. These are
 * symbol dictionaries of 12 random coded bytes that never finished before the fix. Each decode runs
 * on its own thread, so one that does not end fails the test instead of stalling it.
 */
class Jbig2WorkTest {

    /** Decodes [stream] on a thread of its own and fails when that takes longer than [seconds]. */
    private fun endsWithin(seconds: Long, stream: ByteArray, name: String) {
        val done = CountDownLatch(1)
        val thread = Thread {
            Jbig2Decoder.decode(stream, null, 8, 8)
            done.countDown()
        }
        thread.isDaemon = true
        thread.start()
        assertTrue(done.await(seconds, TimeUnit.SECONDS), "$name did not end within $seconds s")
    }

    @Test
    fun symbolDictionariesThatOnceNeverEndedNowEnd() {
        for ((newSymbols, seed) in listOf(1 to 382, 3 to 29, 3 to 365)) {
            endsWithin(5, randomSymbolDictionary(template = 0, newSymbols = newSymbols, seed = seed), "seed $seed with $newSymbols new symbols")
        }
    }

    /**
     * Every aggregate symbol copied the list of all the symbols before it, and a dictionary may name a
     * large one many times. This file of some 10 KB copied 20,000 lists of a million symbols.
     */
    @Test
    fun aggregatesOverManyKnownSymbolsTakeTimeForThemselvesOnly() {
        val dot = Jbig2Writer.Glyph(1, 1, intArrayOf(1))
        val two = Jbig2Writer.Glyph(2, 1, intArrayOf(1, 1))
        val refs = List(50) { 1 }
        val pair = Jbig2Writer.NewSymbol(2, 1, listOf(Jbig2Writer.Instance(0, 0, 0), Jbig2Writer.Instance(0, 1, 0)))
        val stream = Jbig2Writer.pageInfo(8, 8) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, List(20_000) { dot }) +
            Jbig2Writer.refinementDictionary(2, refs, List(1_000_000) { dot }, List(20_000) { pair }, List(20_000) { two }, huffman = false)
        endsWithin(20, stream, "a dictionary of 20,000 aggregates")
    }

    /**
     * Each text region made the contexts of every ID its dictionaries give, 8 MB for a million symbols, for
     * the one character it shows: 5,000 regions in 330 KB took 11 seconds.
     */
    @Test
    fun aTextRegionTakesNoTimeForTheSymbolsItDoesNotShow() {
        val dot = Jbig2Writer.Glyph(1, 1, intArrayOf(1))
        val region = Jbig2Writer.textRegionSegment(3, List(10) { 1 }, 8, 8, List(1_000_000) { dot }, listOf(Jbig2Writer.Instance(999_999, 5, 5)))
        val start = Jbig2Writer.pageInfo(8, 8) + Jbig2Writer.symbolDictionary(1, emptyList(), 0, List(100_000) { dot })
        val stream = start.copyOf(start.size + 10_000 * region.size)
        for (i in 0 until 10_000) region.copyInto(stream, start.size + i * region.size)
        endsWithin(20, stream, "10,000 text regions over a million symbols")
    }

    /** Three dictionaries of one blank glyph of 10,000 by 10,000 pixels pass the pixels a page may hold; two do not. */
    @Test
    fun theSymbolsOfAPageShareItsPixels() {
        fun bits(value: Int, count: Int) = value.toString(2).padStart(count, '0')
        // Tables B.4, B.2 and B.1, an MMR row of white as one bit, and the export runs 0 and 1.
        val coded = faxBits("11111" + bits(10_000 - 76, 32) + "111110" + bits(10_000 - 75, 32) + "111111" + "110" + bits(1250 - 272, 16)) +
            ByteArray(1250) { -1 } + faxBits("00000" + "00001")
        fun blank(number: Int) = Jbig2Writer.segment(number, 0, emptyList(), byteArrayOf(0, 1) + beBytes(1) + beBytes(1) + coded)
        val two = Jbig2Writer.pageInfo(8, 8) + blank(1) + blank(2)
        assertNotNull(Jbig2Decoder.decodeChecked(two, null, 8, 8))
        assertFailsWith<ImageDecodeException> { Jbig2Decoder.decodeChecked(two + blank(3), null, 8, 8) }
    }
}
