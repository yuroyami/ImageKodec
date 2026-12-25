package io.github.yuroyami.imagekodec

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a caller learns from one function of [ImageKodec] holds for the others (#235), and Java calls them as statics (#238). */
class FacadeContractTest {

    /** The functions as Java sees them, without the synthetic forms that hold default values. */
    private val functions: List<Method> = ImageKodec::class.java.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic }

    private val current = functions.filter { !it.isAnnotationPresent(Deprecated::class.java) }

    private val bitmap = KiteBitmap(16, 16, IntArray(256) { (0xFF shl 24) or (it * 1000) })

    @Test
    fun theSixteenBitEncodersHaveTheNameOfTheirFormat() {
        val names = current.map { it.name }.filter { it.startsWith("encode") }.toSet()
        val wide = current.filter { it.parameterTypes.firstOrNull() == KiteBitmap16::class.java && it.name.startsWith("encode") }.map { it.name }.toSet()
        assertEquals(setOf("encodePng16", "encodeTiff16", "encodeJpeg16", "encodeJxl16", "encodeJxr16", "encodeAvif16", "encodeHeic16", "encodeJp2_16"), wide)
        for (name in wide) assertTrue(name.removeSuffix("16").removeSuffix("_") in names, name)
    }

    @Test
    fun everyOptionsClassPrintsItsValues() {
        val types = current.flatMap { it.parameterTypes.toList() }.filter { it.simpleName.endsWith("EncodeOptions") }.toSet()
        assertTrue(types.size >= 11, "$types")
        for (type in types) {
            val text = type.getConstructor().newInstance().toString()
            assertTrue(text.startsWith("${type.simpleName}(") && '=' in text, text)
        }
    }

    @Test
    fun everyQualityRunsFrom0To100() {
        val encoders = current.filter { it.parameterTypes.contentEquals(arrayOf(KiteBitmap::class.java, Int::class.javaPrimitiveType)) }
        assertEquals(setOf("encodeWebp", "encodeJpeg", "encodeHeic", "encodeAvif", "encodeJxr", "encodeJxl", "encodeJp2"), encoders.map { it.name }.toSet())
        // encodeHeic needs the HEIC module, whose tests cover it.
        for (encode in encoders.filter { it.name != "encodeHeic" }) {
            for (quality in listOf(0, 100)) assertTrue((encode.invoke(null, bitmap, quality) as ByteArray).isNotEmpty(), "${encode.name} at $quality")
            for (quality in listOf(-1, 101)) {
                val e = assertFailsWith<InvocationTargetException>("${encode.name} at $quality") { encode.invoke(null, bitmap, quality) }
                assertTrue(e.cause is IllegalArgumentException, "${encode.name} at $quality: ${e.cause}")
            }
        }
        for (kind in JpegEncoderKind.entries) {
            assertContentEquals(ImageKodec.encodeJpeg(bitmap, 1, kind), ImageKodec.encodeJpeg(bitmap, 0, kind), "$kind")
        }
    }

    /** The reads of a header are quick, and every other call can run for longer than a frame. */
    @Test
    fun everyLongCallTakesACancellationCheck() {
        val quick = setOf(
            "detect", "probe", "probePage", "probeOrNull", "auxiliaryImages", "readMetadata", "framesThatFit",
            "registerHeifCodec", "registerHeifEncoder", "setTileRunner",
        )
        for ((call, forms) in current.filter { it.name !in quick }.groupBy { it.name to it.parameterTypes.firstOrNull() }) {
            assertTrue(forms.any { Function0::class.java in it.parameterTypes }, "$call has no form with a cancellationCheck")
        }
    }

    @Test
    fun javaCallsStaticsAndLeavesOutTheDefaults() {
        for (function in functions) assertTrue(Modifier.isStatic(function.modifiers), "$function")
        val bytes = ByteArray::class.java
        val int = Int::class.javaPrimitiveType!!
        for (short in listOf(
            listOf("decode", bytes), listOf("decodeScaled", bytes, int, int), listOf("decode16", bytes), listOf("decodeAnimation", bytes),
            listOf("encodePng", KiteBitmap::class.java), listOf("encodeJpeg", KiteBitmap::class.java), listOf("encodeGif", KiteAnimation::class.java),
            listOf("encodeJpeg", KiteBitmap::class.java, JpegEncodeOptions::class.java),
        )) {
            ImageKodec::class.java.getMethod(short[0] as String, *short.drop(1).map { it as Class<*> }.toTypedArray())
        }
    }

    /** The names of 0.5.0 stay for one release and write the same files. */
    @Test
    @Suppress("DEPRECATION")
    fun theOldNamesWriteTheSameFiles() {
        val animation = KiteAnimation(16, 16, listOf(KiteFrame(bitmap, 100, 10)), 0)
        val plain = GifEncodeOptions { dither = false }
        val metadata = ImageMetadata { xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"/>" }
        assertContentEquals(ImageKodec.encodeGif(bitmap, plain), ImageKodec.encodeGif(bitmap, dither = false))
        assertContentEquals(ImageKodec.encodeGif(animation, plain), ImageKodec.encodeGif(animation, dither = false))
        assertContentEquals(ImageKodec.encodeGif(bitmap, plain, metadata), ImageKodec.encodeGif(bitmap, metadata, dither = false))
        assertContentEquals(ImageKodec.encodeGif(animation, plain, metadata), ImageKodec.encodeGif(animation, metadata, dither = false))
        val wide = KiteBitmap16(16, 16, 3, ShortArray(768) { (it * 80).toShort() })
        assertContentEquals(ImageKodec.encodeJp2_16(wide), ImageKodec.encodeJp2Wide(wide))
    }
}
