package io.github.yuroyami.imagekodec.heic

import io.github.yuroyami.imagekodec.ExperimentalHeifCodecApi
import io.github.yuroyami.imagekodec.HeifEncodeParameters
import io.github.yuroyami.imagekodec.HeifPictureCheck
import io.github.yuroyami.imagekodec.HeifPlanes
import io.github.yuroyami.imagekodec.ImageTooLargeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The HEVC session reports each picture to the core before it decodes it (#199). */
@OptIn(ExperimentalHeifCodecApi::class)
class HevcPictureCheckTest {

    /** A 4:2:0 picture of [w] by [h] whose luma moves with [t]. */
    private fun planes(w: Int, h: Int, t: Int) = HeifPlanes(
        w, h, 8, 8, 1, 1,
        arrayOf(
            ShortArray(w * h) { i -> ((i % w + t * 4) * 3 and 0xFF).toShort() },
            ShortArray(w / 2 * h / 2) { 128 },
            ShortArray(w / 2 * h / 2) { 128 },
        ),
        intArrayOf(w, w / 2, w / 2), false,
    )

    @Test
    fun eachPictureIsReportedAtItsCodedSizeBeforeItDecodes() {
        val encoder = HevcHeifEncoder.openSequence(HeifEncodeParameters(60, false, 1), 8)!!
        val samples = (0 until 3).flatMap { encoder.encode(planes(64, 32, it), null) } + encoder.finish(null)
        val seen = ArrayList<Pair<Int, Int>>()
        val session = HevcCodec.open(encoder.configuration, HeifPictureCheck { w, h -> seen += w to h })
        val pictures = samples.flatMap { session.decodeInOutputOrder(it.data, null) } + session.flush()
        assertEquals(3, pictures.size)
        assertEquals(List(3) { 64 to 32 }, seen)

        val refusing = HevcCodec.open(encoder.configuration, HeifPictureCheck { w, h -> throw ImageTooLargeException("$w by $h") })
        assertFailsWith<ImageTooLargeException> { refusing.decodeInOutputOrder(samples[0].data, null) }
    }
}
