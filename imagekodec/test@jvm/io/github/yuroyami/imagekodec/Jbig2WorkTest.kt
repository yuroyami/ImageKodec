package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.Jbig2Decoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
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
}
