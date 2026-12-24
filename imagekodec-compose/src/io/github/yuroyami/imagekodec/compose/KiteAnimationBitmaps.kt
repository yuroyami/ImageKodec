package io.github.yuroyami.imagekodec.compose

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The [ImageBitmap]s of an animation's frames, converted in frame order away from the
 * composition thread. Players of one animation share one instance, so each frame
 * converts once while any of them shows it (#192). Pass it to the [KiteAnimatedImage]
 * overload that takes it.
 *
 * When the last player leaves the composition, the bitmaps of frames 1 and on are
 * dropped and the first frame stays. A player that comes back shows the first frame at
 * once and converts the rest again. So a cached animation holds one converted frame
 * while nothing shows it. A single frame never converts again, so it does not keep the
 * decoded pixels once its bitmap is there.
 *
 * A conversion allocates and copies four bytes a pixel, about 40 ms for a 12-megapixel
 * frame, which is more than two 60 Hz frames have. So composition only converts a first
 * frame small enough to cost well under a millisecond, where drawing nothing for a frame
 * would be the worse choice, the trade Firefox makes when it decodes a small image at
 * once and a large one off the main thread. The rest convert on [Dispatchers.Default],
 * and the first [ready] frames are the ones that can draw.
 */
@Stable
public class KiteAnimationBitmaps internal constructor(
    animation: KiteAnimation,
    first: ImageBitmap? = null,
    // A seam for tests, which record the thread each conversion runs on.
    private val convert: (KiteBitmap) -> ImageBitmap = KiteBitmap::toPreparedImageBitmap,
) {
    /** The bitmaps of [animation], made as its players need them. */
    public constructor(animation: KiteAnimation) : this(animation, null, KiteBitmap::toPreparedImageBitmap)

    internal val width: Int = animation.frames[0].bitmap.width
    internal val height: Int = animation.frames[0].bitmap.height
    internal val delaysMillis: List<Int> = animation.frames.map { it.delayMillis }
    internal val loopCount: Long = animation.loopCount
    internal val frameCount: Int get() = delaysMillis.size

    // The pixels the bitmaps convert from. Null once nothing converts again: the first bitmap is
    // never dropped, so a single frame lets its pixels go when it has converted (#219).
    private var source: KiteAnimation? = animation
    private val bitmaps = arrayOfNulls<ImageBitmap>(animation.frames.size)
    private val lock = Mutex()
    private var players = 0
    // Moves on each drop, so a conversion that started before it does not write after it.
    private var generation = 0

    /** How many frames, from the first on, have their bitmap. */
    internal var ready: Int by mutableIntStateOf(0)
        private set

    init {
        val head = first ?: animation.frames[0].bitmap.takeIf { it.convertsInline }?.let(convert)
        if (head != null) put(0, head)
    }

    private fun put(index: Int, bitmap: ImageBitmap) {
        // The array is written before the count, so a reader that sees the count sees the bitmap.
        bitmaps[index] = bitmap
        ready = index + 1
        if (frameCount == 1) source = null
    }

    /** The bitmap of frame [index], once it is among the [ready] ones. */
    internal operator fun get(index: Int): ImageBitmap? = bitmaps[index]

    /** Converts frames in order on [Dispatchers.Default] until the first [count] are ready. */
    internal suspend fun fill(count: Int) {
        while (ready < count) {
            // One conversion at a time, so two players never convert the same frame.
            lock.withLock {
                val index = ready
                if (index >= count) return
                val frame = checkNotNull(source).frames[index].bitmap
                val started = generation
                val bitmap = withContext(Dispatchers.Default) { convert(frame) }
                if (started != generation) return@withLock
                put(index, bitmap)
            }
        }
    }

    /** A player starts to show these frames. Called on the composition thread. */
    internal fun attach() {
        players++
    }

    /** A player stops showing these frames; the last one drops every frame but the first. */
    internal fun detach() {
        players--
        if (players > 0 || ready <= 1) return
        generation++
        for (i in 1 until bitmaps.size) bitmaps[i] = null
        ready = 1
    }
}

/** At most this many pixels convert in composition: a 256 by 256 frame takes about 0.3 ms. */
internal const val INLINE_CONVERSION_PIXELS: Long = 1L shl 16

internal val KiteBitmap.convertsInline: Boolean
    get() = width.toLong() * height <= INLINE_CONVERSION_PIXELS

/**
 * [toImageBitmap], then a hint to start the upload to the GPU: on Android it begins on
 * the render thread at once, as Coil does for its bitmaps, so the first draw does not wait.
 */
internal fun KiteBitmap.toPreparedImageBitmap(): ImageBitmap = toImageBitmap().also { it.prepareToDraw() }

/**
 * Draws nothing at a frame's size, so an image whose bitmap is still converting lays
 * out exactly as it will once the bitmap is there.
 */
internal class BlankPainter(width: Int, height: Int) : Painter() {
    override val intrinsicSize: Size = Size(width.toFloat(), height.toFloat())

    override fun DrawScope.onDraw() = Unit
}
