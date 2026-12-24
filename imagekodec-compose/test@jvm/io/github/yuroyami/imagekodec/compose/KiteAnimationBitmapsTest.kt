package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Players that share one [KiteAnimationBitmaps] convert each frame once (#192). */
class KiteAnimationBitmapsTest {

    // Larger than INLINE_CONVERSION_PIXELS, so no frame converts in the constructor.
    private val animation = KiteAnimation(300, 300, List(4) { t ->
        KiteFrame(KiteBitmap(300, 300, IntArray(300 * 300) { t }), 50, 5)
    }, loopCount = 0)

    @Test
    fun twoPlayersConvertEachFrameOnce() {
        val conversions = AtomicInteger()
        // A slow conversion leaves the other player time to start the same frame, if nothing stops it.
        val bitmaps = KiteAnimationBitmaps(animation, convert = { bitmap ->
            conversions.incrementAndGet()
            Thread.sleep(50)
            bitmap.toImageBitmap()
        })
        runBlocking(Dispatchers.Default) {
            repeat(2) { launch { bitmaps.fill(animation.frames.size) } }
        }
        assertEquals(animation.frames.size, bitmaps.ready)
        assertEquals(animation.frames.size, conversions.get())
    }

    @Test
    fun theLastPlayerToLeaveKeepsOnlyTheFirstFrame() {
        val bitmaps = KiteAnimationBitmaps(animation, convert = KiteBitmap::toImageBitmap)
        bitmaps.attach()
        bitmaps.attach()
        runBlocking { bitmaps.fill(animation.frames.size) }

        bitmaps.detach()
        assertEquals(animation.frames.size, bitmaps.ready, "a player still shows the animation")

        bitmaps.detach()
        assertEquals(1, bitmaps.ready)
        val first: ImageBitmap? = bitmaps[0]
        assertNotNull(first)
        for (i in 1 until animation.frames.size) assertNull(bitmaps[i], "frame $i stayed")

        // A player that comes back converts the rest again.
        bitmaps.attach()
        runBlocking { bitmaps.fill(animation.frames.size) }
        assertEquals(animation.frames.size, bitmaps.ready)
        assertEquals(first, bitmaps[0])
    }

    /** Whether the object of [reference] goes away in a collection. */
    private fun released(reference: WeakReference<*>): Boolean {
        repeat(50) {
            System.gc()
            if (reference.get() == null) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun single(side: Int) = KiteAnimation(side, side, listOf(KiteFrame(KiteBitmap(side, side, IntArray(side * side) { it }), 0, 0)), 1)

    @Test
    fun theOnlyFrameLetsItsPixelsGoOnceItHasConverted() {
        // A small frame converts in the constructor, a large one later.
        for (side in listOf(8, 300)) {
            var animation: KiteAnimation? = single(side)
            val pixels = WeakReference(animation!!.frames[0].bitmap)
            val bitmaps = KiteAnimationBitmaps(animation)
            animation = null
            runBlocking { bitmaps.fill(1) }
            assertTrue(released(pixels), "the pixels of a $side by $side still stayed beside its bitmap")
            assertEquals(side to side, bitmaps.width to bitmaps.height)
            assertEquals(side, bitmaps[0]?.width)
        }
    }

    private fun ready(count: Int, side: Int = 4): List<ImageBitmap> = List(count) { ImageBitmap(side, side) }

    @Test
    fun framesThatAreReadyStayWhenTheLastPlayerLeaves() {
        val frames = ready(3).toMutableList()
        val delays = mutableListOf(10, 20, 30)
        val given = frames.toList()
        val bitmaps = KiteAnimationBitmaps(frames, delays, loopCount = 2)
        // It keeps its own lists.
        frames.clear()
        delays.clear()
        assertEquals(3, bitmaps.ready)
        assertEquals(listOf(10, 20, 30), bitmaps.delaysMillis)
        assertEquals(2L, bitmaps.loopCount)
        assertEquals(4 to 4, bitmaps.width to bitmaps.height)
        bitmaps.attach()
        bitmaps.detach()
        assertEquals(3, bitmaps.ready)
        for (i in 0 until 3) assertEquals(given[i], bitmaps[i])
        runBlocking { bitmaps.fill(3) }
    }

    @Test
    fun framesThatDoNotFitTogetherAreRefused() {
        fun refused(frames: List<ImageBitmap>, delays: List<Int>, loopCount: Long = 0) {
            assertFailsWith<IllegalArgumentException> { KiteAnimationBitmaps(frames, delays, loopCount) }
        }
        refused(emptyList(), emptyList())
        refused(emptyList(), listOf(10))
        refused(ready(1) + ready(1, side = 5), listOf(10, 10))
        refused(ready(2), listOf(10))
        refused(ready(1), listOf(10, 10))
        refused(ready(2), listOf(10, -1))
        refused(ready(2), listOf(10, 10), loopCount = -1)
    }
}
