package io.github.yuroyami.imagekodec.compose

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
}
