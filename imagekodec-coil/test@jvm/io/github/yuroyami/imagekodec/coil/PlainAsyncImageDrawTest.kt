package io.github.yuroyami.imagekodec.coil

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import io.github.yuroyami.imagekodec.GifEncodeOptions
import io.github.yuroyami.imagekodec.ImageKodec
import io.github.yuroyami.imagekodec.KiteAnimation
import io.github.yuroyami.imagekodec.KiteBitmap
import io.github.yuroyami.imagekodec.KiteFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** Coil's own `AsyncImage` draws the first frame of an animation where and how it draws a still (#198). */
class PlainAsyncImageDrawTest {

    private val context = PlatformContext.INSTANCE

    /** 16 by 16, a red, a green, a blue and a white quarter, then a black frame. */
    private val gif = run {
        val quarters = KiteBitmap(16, 16, IntArray(256) { i ->
            val right = i % 16 >= 8
            if (i / 16 < 8) (if (right) 0xFF00FF00 else 0xFFFF0000).toInt() else (if (right) 0xFFFFFFFF else 0xFF0000FF).toInt()
        })
        val black = KiteBitmap(16, 16, IntArray(256) { 0xFF000000.toInt() })
        ImageKodec.encodeGif(KiteAnimation(16, 16, listOf(KiteFrame(quarters, 100, 10), KiteFrame(black, 100, 10)), 0), GifEncodeOptions { dither = false })
    }

    private fun drawn(decoded: Boolean, modifier: Modifier): PixelMap {
        val loader = ImageLoader.Builder(context).components { add(KiteImageDecoder.Factory()) }.build()
        val request = ImageRequest.Builder(context).data(gif).decodedAnimation(decoded).build()
        var done = false
        try {
            ImageComposeScene(width = 96, height = 96) {
                Box(Modifier.fillMaxSize()) {
                    AsyncImage(
                        request, null, imageLoader = loader, modifier = modifier,
                        onState = { if (it is AsyncImagePainter.State.Success) done = true },
                    )
                }
            }.use { scene ->
                repeat(2_000) {
                    val picture = scene.render()
                    // One more frame draws what the state change composed.
                    if (done) return scene.render().toComposeImageBitmap().toPixelMap()
                    picture.close()
                    Thread.sleep(5)
                }
            }
        } finally {
            loader.shutdown()
        }
        fail("the image never loaded")
    }

    /** Checks the middle of each quarter of an image of [side] pixels at [x], [y], and that nothing is drawn around it. */
    private fun check(picture: PixelMap, x: Int, y: Int, side: Int, what: String) {
        val near = side / 4
        val far = side * 3 / 4
        val found = listOf(picture[x + near, y + near], picture[x + far, y + near], picture[x + near, y + far], picture[x + far, y + far])
        assertEquals(listOf(Color.Red, Color.Green, Color.Blue, Color.White), found, what)
        for (cy in 0 until 96) for (cx in 0 until 96) {
            if (cx !in x - 1..x + side || cy !in y - 1..y + side) assertEquals(0f, picture[cx, cy].alpha, "$what: drew outside its slot at $cx, $cy")
        }
    }

    /** Both forms of the result, the frames ready to draw and the decoded ones. */
    private fun check(modifier: Modifier, x: Int, y: Int, side: Int, what: String) {
        for (decoded in listOf(false, true)) check(drawn(decoded, modifier), x, y, side, "$what, decoded $decoded")
    }

    @Test
    fun atAnOffset() = check(Modifier.offset(40.dp, 24.dp).size(16.dp), 40, 24, 16, "offset")

    @Test
    fun atAScale() = check(Modifier.offset(8.dp, 16.dp).size(64.dp), 8, 16, 64, "scaled")

    @Test
    fun insideAGraphicsLayer() = check(
        Modifier.offset(8.dp, 16.dp).size(64.dp).graphicsLayer { translationX = 10f; compositingStrategy = CompositingStrategy.Offscreen },
        18, 16, 64, "layer",
    )
}
