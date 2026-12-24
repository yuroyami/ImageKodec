package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.jxl.JxlDecoder
import io.github.yuroyami.imagekodec.codec.jxl.JxlFilters
import io.github.yuroyami.imagekodec.codec.jxl.JxlFrameDecoder
import io.github.yuroyami.imagekodec.codec.jxl.JxlFrameStore
import io.github.yuroyami.imagekodec.codec.jxl.JxlPlane
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** A gray JPEG XL frame has one colour plane, which has to come out as the first of three equal ones would (#303). */
class JxlGrayTest {

    companion object {
        /** Gray with alpha, 40 by 24: `cjxl -d 0 --resampling=2 --ec_resampling=2 --epf=3 --gaborish=1`. */
        val upsampled: ByteArray = hex(
        "ff0a0508581437028812100d000f0070064b2832dd8c8f4e0af1a385d463b060c182050b4a9a128111775c8c8db188aa6df37088921d8690edda69fa6dfed0361149c6c14266bfa1e3e806e43422ee56" +
        "92662d474c52b3fdaaccb14fa41cb02caf6488085835479f47b4770c6c035ff9faf256dacbdbffe79dc830b57aeb2da93f4da4d5c9c39cac28fbb56724e85d0e8a86be6d80fef31c9a025849c5077848" +
        "44f456dd5dbb45a96b1d34b6a076faf8c1f731f045f8149a3332076813c57081c8bf2018201168ea6f8f4969dda23b4a3cfb8d13cc035c6401ddc039df8bb089dff942fffed6dbcfe8812440b57a2f1e" +
        "a9ffd731d5c9c3624c1cbff48b28fde80d06fabef0f6faef393559a93bc51f3a43d4e1b20054db361e164449705d821075934f10f23d20e439a21e6fb25f90fd877044fcff979499b92ac5bd40e34b08" +
        "e70ef1e63c204af9e2e4699721be4f33cfa4f549327c6e9973819803003003fecfe46e72c64d78769f17868a48ce712eb12668f91e8c0b671df1441680bdeacf8d1c91df2fc790ec8089f2c7833dd01e" +
        "7180ce2c00bdfd9b9882fa898d6c8aee9095e3c48181599f6e409f794c",
        )

        /** Gray in XYB with noise, 40 by 24: `cjxl -d 1 --photon_noise_iso=6400 --epf=2`. */
        val noisy: ByteArray = hex(
        "ff0a0508488a1b0110308104c8070008300001061c90c002b59f200000152aa38c1bbc9cebf9f24387c5b48deb0c6db56d610963b3bd30484838223a77c1ea6b42fc19046916c837cd4b3833f227bc63" +
        "28ef1bbc50000000003e34969a3d6a636964b2d3a0d4528e533006002e00e4e81cdce68ca349c0f90120499a67db4eb25655779f839002b980db4a14e792a42489e465e69c3e232a702041bc01bbe0c7" +
        "d94e73e0d458ab8138cb670989ccf072bd9b66e002e5110d4f88c2c5c9f439e743d589b235a39c273080252c55bb9c1b7e5df539735434b27afe09069e0b61f51569441eb2ba29248e919877d75307ce" +
        "0727eb4adee050847f7c06ceab3b58b6dc0b19830c7340f49d948b905645a2803bed065e53f9b626da5acea47c4b84aed917e41e132dbbde58db9c4769fc62f57a6477d7bcb740e8008c072e46ba3617" +
        "b8eade86d59f3f283876f9ca40960570da8433f4fe3d5115d3bc37e55ca91f397ba3cca0449bd8002625e97c5dc2c8e3c42ea5bc829770ff2ec5dfc915d4f85fc7f56aee4d704613d4e40d0c912854b1" +
        "da2adde6b9e4154237c09114f625801f92f206b17cd232af17cbf75ba991d399a2966b8584171fdb55f9e1c6ce11c1304280bd224a160547d083d7e27f59b00cf788a0b0d063aa1399c81bbe23d70c0d" +
        "bdbe74e1a14b3ad7f252da42cbfdf01dc88decadc4a47916e9b8c3e526463000",
        )

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun plane(seed: Int) = JxlPlane(37, 21).also { p -> for (i in p.data.indices) p.data[i] = ((i * 7919 + seed) % 256) / 255f }

    @Test
    fun aModularGrayFrameHasOnePlane() {
        val s = JxlDecoder.open(upsampled)
        val frame = JxlFrameDecoder(s.header, JxlFrameStore(), s.codestream.data, s.codestream.end).decode(s.firstFrame)
        assertEquals(1, frame.color.size)
        assertEquals(40 to 24, frame.color[0].w to frame.color[0].h)
    }

    @Test
    fun grayFilesReadAsDjxlReadsThem() {
        var h = -0x340d631b7bdddcdbL
        for (p in ImageKodec.decode(upsampled).argb) for (k in 0 until 4) h = (h xor ((p ushr (24 - 8 * k)) and 255).toLong()) * 0x100000001b3L
        // djxl's 16-bit samples, rounded. It dithers the 8-bit ones.
        assertEquals(0x177e021a2dee4e47uL.toLong(), h)
        val gray = ImageKodec.decode(noisy)
        for (p in gray.argb) assertEquals((p and 0xFF) * 0x010101, p and 0xFFFFFF)
        assertContentEquals(gray.argb, ImageKodec.decode16(noisy).toBitmap().argb)
    }

    @Test
    fun theFiltersTakeOnePlaneForThreeEqualOnes() {
        val p = plane(3)
        val sigma = JxlPlane(5, 3).also { s -> for (i in s.data.indices) s.data[i] = -0.2f - i * 0.4f }
        val lf = JxlDecoder.frameHeaders(upsampled).single().loopFilter
        assertContentEquals(JxlFilters.gaborish(Array(3) { p }, lf)[0].data, JxlFilters.gaborish(arrayOf(p), lf).single().data)
        assertEquals(3, lf.epfIters)
        assertContentEquals(JxlFilters.epf(Array(3) { p }, lf, sigma)[0].data, JxlFilters.epf(arrayOf(p), lf, sigma).single().data)
    }

    /** Frames of one plane blend over saved frames of one plane. */
    @Test
    fun aGrayAnimationKeepsItsFrames() {
        val frames = List(3) { f ->
            KiteBitmap(40, 30, IntArray(1200) { i ->
                val v = if (i / 40 in 5..9 && i % 40 in 8..20) (i * 5 + f * 60) and 0xFF else i % 40 * 6
                ((if (i % 40 == 9 + f) 0x80 else 0xFF) shl 24) or v * 0x010101
            })
        }
        val animation = KiteAnimation(40, 30, frames.map { KiteFrame(it, 40, 0) }, 0)
        val read = ImageKodec.decodeAnimation(ImageKodec.encodeJxl(animation, JxlEncodeOptions(lossless = true))).frames
        for (i in frames.indices) assertContentEquals(frames[i].argb, read[i].bitmap.argb, "frame $i")
    }
}
