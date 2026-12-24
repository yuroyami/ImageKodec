package io.github.yuroyami.imagekodec.coil

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.drawscope.DrawScope
import coil3.asImage
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The painter of a drawable outlives a recomposition, so its animation starts, and starts once (#223). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class RememberPainterAndroidTest {

    private class Spinner : Drawable(), Animatable {
        var starts = 0
        var mutations = 0
        private var running = false

        override fun start() {
            starts++
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running

        override fun mutate(): Drawable {
            mutations++
            return this
        }

        override fun draw(canvas: Canvas) = Unit
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** The composable emits no nodes. */
    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test
    fun an_animated_drawable_starts_once_and_survives_recomposition() {
        val drawable = Spinner()
        val image = drawable.asImage()
        val context = RuntimeEnvironment.getApplication()
        val composition = Composition(NoNodes(), Recomposer(EmptyCoroutineContext))
        try {
            // New content composes at once, so three compositions run here.
            repeat(3) { composition.setContent { rememberPainter(image, context, DrawScope.DefaultFilterQuality) } }
            assertEquals(1, drawable.starts, "starts")
            assertEquals(1, drawable.mutations, "mutations")
        } finally {
            composition.dispose()
        }
        assertEquals(false, drawable.isRunning, "still running after it left the composition")
    }
}
