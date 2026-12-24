package io.github.yuroyami.imagekodec.coil

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import coil3.PlatformContext
import io.github.yuroyami.imagekodec.KiteBitmap
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** One image keeps one painter through every recomposition (#223). */
class RememberPainterTest {

    /** The composable emits no nodes. */
    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test
    fun anImageKeepsItsPainter() {
        val image = KiteBitmap(1, 1, intArrayOf(-1)).toCoilImage(shareable = true)
        val painters = ArrayList<Painter>()
        val composition = Composition(NoNodes(), Recomposer(EmptyCoroutineContext))
        try {
            repeat(3) {
                composition.setContent { painters += rememberPainter(image, PlatformContext.INSTANCE, DrawScope.DefaultFilterQuality) }
            }
        } finally {
            composition.dispose()
        }
        assertEquals(3, painters.size)
        for (painter in painters) assertSame(painters[0], painter)
    }
}
