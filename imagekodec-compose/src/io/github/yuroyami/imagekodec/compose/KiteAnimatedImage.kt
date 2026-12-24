package io.github.yuroyami.imagekodec.compose

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.ContentScale
import io.github.yuroyami.imagekodec.KiteAnimation
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay

/**
 * Play an already-decoded [KiteAnimation]: the one frame loop shared by
 * [KiteImage]'s byte-array overload and imagekodec-coil's `KiteAsyncImage`.
 * Public because callers running their own decode pipeline deserve playback
 * too, exactly like the [KiteImage] overload that takes a `KiteBitmap`.
 *
 * The frame to show is derived from **elapsed frame-clock time** against the
 * animation's cumulative delays (not chained `delay()` calls), so scheduling
 * latency never accumulates: playback can't drift slow over long loops, and a
 * janky UI skips frames like every browser does instead of slowing the GIF
 * down. Between frames the player sleeps and wakes shortly before the next one
 * is due, so a frame that stays up for 100 ms does not ask for every display
 * frame of a 120 Hz screen. Honors per-frame delays, the NETSCAPE loop count
 * (0 = forever), and holds the last frame once a finite loop completes.
 *
 * The player asks for the upload of each frame to the GPU while the frame before it is up.
 *
 * Frames convert to [ImageBitmap] on `Dispatchers.Default`, in order and ahead of
 * playback, once each per call, so the thread that draws never pays for the copy.
 * Several players of one animation share their conversions through the overload that
 * takes a [KiteAnimationBitmaps]. Only a first frame of at most 65,536 pixels converts at once, where
 * that costs less than drawing nothing would; a larger one leaves the slot empty, at
 * the frame's size, until it is ready, and the clock starts when it shows. Should a
 * frame come due before its conversion ends, the newest converted frame stays up, as
 * a browser does when decoding falls behind. Static (single-frame) animations just
 * draw. [animate] pins the first frame when false (thumbnails, previews), and then
 * only that frame converts.
 */
@Composable
public fun KiteAnimatedImage(
    animation: KiteAnimation,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Fit,
    alpha: Float = DefaultAlpha,
    colorFilter: ColorFilter? = null,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
    animate: Boolean = true,
) {
    FramePlayer(
        frames = remember(animation) { KiteAnimationBitmaps(animation) },
        contentDescription = contentDescription,
        modifier = modifier,
        alignment = alignment,
        contentScale = contentScale,
        alpha = alpha,
        colorFilter = colorFilter,
        filterQuality = filterQuality,
        animate = animate,
    )
}

/**
 * Play the frames of [bitmaps], as the overload that takes a [KiteAnimation] does. Players
 * that share one [KiteAnimationBitmaps] convert each frame once between them, and bitmaps
 * that were ready from the start never convert.
 */
@Composable
public fun KiteAnimatedImage(
    bitmaps: KiteAnimationBitmaps,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.Center,
    contentScale: ContentScale = ContentScale.Fit,
    alpha: Float = DefaultAlpha,
    colorFilter: ColorFilter? = null,
    filterQuality: FilterQuality = DrawScope.DefaultFilterQuality,
    animate: Boolean = true,
) {
    FramePlayer(bitmaps, contentDescription, modifier, alignment, contentScale, alpha, colorFilter, filterQuality, animate)
}

/** [KiteAnimatedImage] over frames that may already hold converted bitmaps. */
@Composable
internal fun FramePlayer(
    frames: KiteAnimationBitmaps,
    contentDescription: String?,
    modifier: Modifier,
    alignment: Alignment,
    contentScale: ContentScale,
    alpha: Float,
    colorFilter: ColorFilter?,
    filterQuality: FilterQuality,
    animate: Boolean,
) {
    val playing = animate && frames.frameCount > 1

    // Convert ahead of playback, away from this thread: every frame when playing,
    // only the one that shows when not.
    // Counts this player, so the last one to leave drops the frames it no longer shows (#192).
    DisposableEffect(frames) {
        frames.attach()
        onDispose { frames.detach() }
    }
    LaunchedEffect(frames, playing) {
        frames.fill(if (playing) frames.frameCount else 1)
    }

    val started by remember(frames) { derivedStateOf { frames.ready > 0 } }
    var frameIndex by remember(frames, playing) { mutableIntStateOf(0) }

    if (playing && started) {
        LaunchedEffect(frames) {
            play(frames) { frameIndex = it }
        }
    }

    val bitmap = if (started) frames[if (playing) frameIndex else 0] else null
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale,
            alpha = alpha,
            colorFilter = colorFilter,
            filterQuality = filterQuality,
        )
    } else {
        Image(
            painter = remember(frames) { BlankPainter(frames.width, frames.height) },
            contentDescription = contentDescription,
            modifier = modifier,
            alignment = alignment,
            contentScale = contentScale,
        )
    }
}

/**
 * Shows the frame due at the time elapsed since the first one showed, or the newest
 * converted frame when the due one is not ready. Between frames it sleeps until shortly
 * before the next one is due, so a frame that stays up keeps no display frames busy (#197).
 */
internal suspend fun play(frames: KiteAnimationBitmaps, show: (Int) -> Unit) {
    val last = frames.frameCount - 1
    // frameEnds[i] = cumulative time at which frame i stops showing.
    // Long: 3300 frames of a GIF's longest delay (655.35 s) already pass Int.MAX_VALUE.
    val frameEnds = LongArray(frames.frameCount)
    var acc = 0L
    for (i in 0..last) {
        acc += frames.delaysMillis[i]
        frameEnds[i] = acc
    }
    val loopMillis = acc
    val sleep: suspend (Long) -> Unit = currentCoroutineContext()[PlaybackDelay]?.sleep ?: { delay(it) }

    var prepared = 0
    val startNanos = withFrameNanos { it }
    while (true) {
        // Time left until the shown frame ends, or 0 to look again at the next display frame.
        var leftMillis = 0L
        val settled = withFrameNanos { now ->
            val elapsedMillis = (now - startNanos) / 1_000_000
            // Every delay zero leaves nothing meaningful to play, and a finite loop that
            // has ended holds its last frame.
            val holding = loopMillis <= 0L ||
                (frames.loopCount != 0L && elapsedMillis / loopMillis >= frames.loopCount)
            val due = if (holding) {
                last
            } else {
                val t = elapsedMillis % loopMillis
                var i = 0
                while (frameEnds[i] <= t) i++
                leftMillis = frameEnds[i] - t
                i
            }
            val shown = minOf(due, frames.ready - 1)
            show(shown)   // same value writes don't recompose
            // On Android this starts the upload on the render thread, so the switch does not wait for it.
            val next = (shown + 1) % frames.frameCount
            if (!holding && next != prepared) frames[next]?.let { it.prepareToDraw(); prepared = next }
            // A frame still converting can become ready at any display frame.
            if (shown != due) leftMillis = 0L
            holding && shown == due
        }
        if (settled) return
        // The frame time is the start of the display frame, a little before this code runs, so
        // waking early by a margin keeps the switch on the first display frame after the end.
        if (leftMillis > WAKE_MARGIN_MILLIS) sleep(leftMillis - WAKE_MARGIN_MILLIS)
    }
}

/** How long before a frame ends the player wakes to watch the display frames for it. */
private const val WAKE_MARGIN_MILLIS = 12L

/**
 * Replaces the sleep of [play] between frames. A seam for tests whose frame clock does not
 * follow real time: they pass one that returns at once, or one that moves their own clock.
 */
internal class PlaybackDelay(val sleep: suspend (Long) -> Unit) : AbstractCoroutineContextElement(PlaybackDelay) {
    companion object Key : CoroutineContext.Key<PlaybackDelay>
}
