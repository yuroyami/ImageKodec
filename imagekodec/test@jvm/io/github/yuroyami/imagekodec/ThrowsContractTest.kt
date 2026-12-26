package io.github.yuroyami.imagekodec

import io.github.yuroyami.imagekodec.codec.CcittFax
import io.github.yuroyami.imagekodec.codec.CcittOptions
import io.github.yuroyami.imagekodec.codec.JpxDecoder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Kotlin/Native turns an exception into an NSError only for a function marked `@Throws`. A caller in
 * Swift or Objective-C cannot catch anything else, and the runtime ends the process instead. On the
 * JVM the annotation becomes a `throws` clause, so it can be checked here by reflection: the entry
 * points that the kdoc says throw must declare the exception the kdoc names.
 */
@OptIn(ExperimentalHeifCodecApi::class)
class ThrowsContractTest {

    private val bytes = ByteArray::class.java
    private val int = Int::class.javaPrimitiveType!!
    private val boolean = Boolean::class.javaPrimitiveType!!
    private val target = ColorTarget::class.java
    private val check = Function0::class.java

    private fun declares(owner: Class<*>, name: String, expected: Class<out Throwable>, vararg params: Class<*>) {
        val declared = owner.getMethod(name, *params).exceptionTypes.toList()
        assertTrue(expected in declared, "${owner.simpleName}.$name should declare ${expected.simpleName}, declares $declared")
    }

    @Test
    fun theDecodeEntryPointsDeclareImageDecodeException() {
        val ex = ImageDecodeException::class.java
        declares(ImageKodec::class.java, "probe", ex, bytes)
        declares(ImageKodec::class.java, "decode", ex, bytes, boolean, target, check)
        declares(ImageKodec::class.java, "probePage", ex, bytes, int)
        declares(ImageKodec::class.java, "decodePage", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decode16", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeReduced", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeScaled", ex, bytes, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeDownscaledTo", ex, bytes, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeRegion", ex, bytes, int, int, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeJpegComponents", ex, bytes, int, check)
        declares(ImageKodec::class.java, "decodeAnimation", ex, bytes, boolean, int, target, Function0::class.java)
        declares(ImageKodec::class.java, "decodeAnimationDownscaledTo", ex, bytes, int, int, boolean, int, target, Function0::class.java)
        declares(ImageKodec::class.java, "decodeAnimationFrames", ex, bytes, boolean, int, target, check, Function1::class.java)
        declares(ImageKodec::class.java, "decodeAnimationFrames", ex, bytes, int, int, boolean, int, target, check, Function1::class.java)
        declares(CcittFax::class.java, "decode", ex, bytes, int, CcittOptions::class.java)
        assertTrue(ex in GainMap::class.java.getConstructor(bytes, bytes).exceptionTypes, "GainMap constructor should declare ImageDecodeException")
        assertFailsWith<ImageDecodeException> { GainMap(ByteArray(10)) }
    }

    /** Every public declaration of the published modules whose KDoc has a `@throws` also has the annotation for it (#233). */
    @Test
    fun everyDocumentedExceptionIsDeclared() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "project.yaml").exists() }
        val sources = listOf("imagekodec", "imagekodec-heic", "imagekodec-compose", "imagekodec-coil")
            .flatMap { module -> File(root, module).listFiles { f -> f.name.startsWith("src") }!!.toList() }
            .flatMap { it.walk().filter { f -> f.extension == "kt" } }
        val kdoc = Regex("/\\*\\*(.*?)\\*/", RegexOption.DOT_MATCHES_ALL)
        val tag = Regex("@throws\\s+\\[?(\\w+)")
        // The annotations stand before a function, and between the name and the constructor of a class.
        // An argument may be a string that holds brackets, as the ReplaceWith of a deprecated function does.
        val annotations = "((?:\\s*@\\w+(?:\\((?:\"[^\"]*\"|[^()\"]|\\((?:\"[^\"]*\"|[^()\"])*\\))*\\))?)*)"
        val declaration = Regex("$annotations\\s*((?:[a-z]+\\s+)*?)(?:class\\s+\\w+$annotations|fun\\s|constructor\\b)")
        var checked = 0
        for (file in sources) {
            val text = file.readText()
            for (doc in kdoc.findAll(text)) {
                val named = tag.findAll(doc.groupValues[1]).map { it.groupValues[1] }.toSet()
                if (named.isEmpty()) continue
                val where = "${file.name}:${text.substring(0, doc.range.last).count { it == '\n' } + 1}"
                val found = declaration.matchAt(text, doc.range.last + 1) ?: error("$where: no declaration after a KDoc with @throws")
                if ("public" !in found.groupValues[2]) continue
                val declared = Regex("(\\w+)::class").findAll(found.groupValues[1] + found.groupValues[3]).map { it.groupValues[1] }.toSet()
                // An annotation covers the subclasses of what it names.
                val missing = named.filter { it !in declared && !(it in DECODE_SUBTYPES && "ImageDecodeException" in declared) }
                assertEquals(emptyList(), missing, "$where documents an exception that @Throws leaves out")
                checked++
            }
        }
        assertTrue(checked > 60, "only $checked declarations were read")
    }

    /**
     * Every options class is built one way (#237): a private constructor that takes the builder, a builder that has every
     * property of the class at the default of the class, and `@Throws` on each constructor that can refuse a value.
     */
    @Test
    fun everyOptionsClassHasABuilder() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "project.yaml").exists() }
        val declaration = Regex("^public class (\\w+EncodeOptions|ImageMetadata|ColorProfile)\\b", RegexOption.MULTILINE)
        val names = File(root, "imagekodec/src").walk().filter { it.extension == "kt" }
            .flatMap { declaration.findAll(it.readText()).map { m -> m.groupValues[1] } }.toList()
        assertTrue(names.size >= 13, "only $names were found")
        for (name in names) {
            val type = Class.forName("io.github.yuroyami.imagekodec.$name")
            val builder = Class.forName("io.github.yuroyami.imagekodec.$name\$Builder")
            fun getter(owner: Class<*>, property: String) = owner.getMethod("get" + property.replaceFirstChar { it.uppercase() })
            val internal = setOf("png", "cicpPrimaries") // ColorProfile's own notes, which no caller sets
            val properties = type.declaredFields.map { it.name }.filter { it !in internal }
            assertEquals(properties.sorted(), builder.declaredFields.map { it.name.removePrefix("_") }.sorted(), "$name.Builder")
            // A builder that can be read takes its own value where a caller means one of the same name.
            for (property in properties) {
                val read = builder.methods.filter { it.name == "get" + property.replaceFirstChar { c -> c.uppercase() } }
                assertTrue(read.size == 1 && read[0].isSynthetic, "$name.Builder.$property needs a getter that is hidden as WRITE_ONLY says")
            }
            val made = type.getConstructor().newInstance()
            val empty = builder.getConstructor().newInstance()
            for (property in properties) {
                assertEquals(getter(type, property).invoke(made), getter(builder, property).invoke(empty), "the default of $name.$property")
            }
            assertTrue(type.declaredConstructors.none { it.parameterTypes.contentEquals(arrayOf(builder)) && java.lang.reflect.Modifier.isPublic(it.modifiers) }, name)
            if (!name.endsWith("Options")) continue
            val refuse = type.constructors.filter { it.parameterCount > 0 && !it.isSynthetic }
            assertTrue(refuse.any { it.parameterTypes.contentEquals(arrayOf(Function1::class.java)) }, "$name has no constructor with a lambda")
            for (executable in refuse + builder.getMethod("build")) {
                assertTrue(IllegalArgumentException::class.java in executable.exceptionTypes, "$executable should declare IllegalArgumentException")
            }
        }
    }

    private companion object {
        val DECODE_SUBTYPES = setOf("UnsupportedImageException", "ImageTooLargeException")
    }

    @Test
    fun theEntryPointsThatRefuseAnArgumentDeclareIllegalArgumentException() {
        val ex = IllegalArgumentException::class.java
        declares(ImageKodec::class.java, "probePage", ex, bytes, int)
        declares(ImageKodec::class.java, "decodePage", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decode16", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeReduced", ex, bytes, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeScaled", ex, bytes, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeDownscaledTo", ex, bytes, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeRegion", ex, bytes, int, int, int, int, boolean, target, check)
        declares(ImageKodec::class.java, "decodeJpegComponents", ex, bytes, int, check)
        declares(ImageKodec::class.java, "decodeAnimation", ex, bytes, boolean, int, target, Function0::class.java)
        declares(ImageKodec::class.java, "decodeAnimationDownscaledTo", ex, bytes, int, int, boolean, int, target, Function0::class.java)
        declares(ImageKodec::class.java, "decodeAnimationFrames", ex, bytes, boolean, int, target, check, Function1::class.java)
        declares(ImageKodec::class.java, "decodeAnimationFrames", ex, bytes, int, int, boolean, int, target, check, Function1::class.java)
        declares(KiteBitmap16::class.java, "get", ex, int, int, int)
        declares(ImageKodec::class.java, "registerHeifCodec", ex, HeifCodec::class.java)
        declares(ImageKodec::class.java, "encodeTiff", ex, KiteBitmap::class.java)
        declares(ImageKodec::class.java, "encodeTiff16", ex, KiteBitmap16::class.java)
        declares(ImageKodec::class.java, "encodePng", ex, KiteBitmap::class.java, ImageMetadata::class.java)
        declares(ImageKodec::class.java, "encodeGif", ex, KiteBitmap::class.java, boolean)
        declares(ImageKodec::class.java, "encodeGif", ex, KiteAnimation::class.java, boolean)
        declares(ImageKodec::class.java, "encodePng", ex, KiteAnimation::class.java)
        declares(ImageKodec::class.java, "encodeTiff", ex, List::class.java)
        declares(ImageKodec::class.java, "encodeTiff16", ex, List::class.java)
        declares(ImageKodec::class.java, "encodeWebp", ex, KiteBitmap::class.java)
        declares(ImageKodec::class.java, "encodeWebp", ex, KiteBitmap::class.java, int)
        declares(ImageKodec::class.java, "encodeWebp", ex, KiteBitmap::class.java, WebpEncodeOptions::class.java, ImageMetadata::class.java, check)
        declares(ImageKodec::class.java, "encodeWebp", ex, KiteAnimation::class.java, WebpEncodeOptions::class.java, ImageMetadata::class.java, check)
        val webpOptions = WebpEncodeOptions::class.java.getConstructor(boolean, int, int, boolean, int, WebpAlphaFilter::class.java, int)
        assertTrue(ex in webpOptions.exceptionTypes, "WebpEncodeOptions constructor should declare IllegalArgumentException")
        declares(ImageKodec::class.java, "encodeJpeg", ex, KiteBitmap::class.java, int)
        declares(ImageKodec::class.java, "encodeCcitt", ex, KiteBitmap::class.java)
        declares(ImageKodec::class.java, "encodeCcitt", ex, KiteBitmap::class.java, CcittEncodeOptions::class.java, check)
        declares(CcittFax::class.java, "encode", ex, bytes, int, CcittOptions::class.java)
        val ccittOptions = CcittEncodeOptions::class.java.getConstructor(int, boolean, boolean, boolean, boolean)
        assertTrue(ex in ccittOptions.exceptionTypes, "CcittEncodeOptions constructor should declare IllegalArgumentException")
        val jbig2Options = Jbig2EncodeOptions::class.java.getConstructor(int, boolean, boolean, boolean)
        assertTrue(ex in jbig2Options.exceptionTypes, "Jbig2EncodeOptions constructor should declare IllegalArgumentException")
        declares(JpxDecoder::class.java, "decode", ex, bytes, int, check)
        declares(KiteBitmap::class.java, "get", ex, int, int)
        declares(JpegComponents::class.java, "get", ex, int, int, int)
        val scaling = Class.forName("io.github.yuroyami.imagekodec.ScalingKt")
        val transforms = Class.forName("io.github.yuroyami.imagekodec.TransformsKt")
        for (receiver in listOf(KiteBitmap::class.java, KiteAnimation::class.java)) {
            declares(scaling, "scaled", ex, receiver, int, int)
            declares(scaling, "downscaledTo", ex, receiver, int, int)
            declares(transforms, "cropped", ex, receiver, int, int, int, int)
        }
        // encodeHeic refuses an argument and throws UnsupportedImageException without the HEVC module (#174).
        val options = HeifEncodeOptions::class.java
        val metadata = ImageMetadata::class.java
        for (unsupported in listOf(ex, UnsupportedImageException::class.java)) {
            declares(ImageKodec::class.java, "encodeHeic", unsupported, KiteBitmap::class.java, int)
            declares(ImageKodec::class.java, "encodeHeic", unsupported, KiteBitmap::class.java, options, metadata, check)
            declares(ImageKodec::class.java, "encodeHeic16", unsupported, KiteBitmap16::class.java, options, metadata, check)
            // An animation too, which needs a sequence encoder of the module (#177).
            declares(ImageKodec::class.java, "encodeHeic", unsupported, KiteAnimation::class.java, options, metadata, check)
        }
        // encodeAvif of an animation refuses an argument (#177).
        declares(ImageKodec::class.java, "encodeAvif", ex, KiteAnimation::class.java, options, metadata, check)
        val optionsConstructor = options.constructors.maxBy { it.parameterCount }
        assertTrue(ex in optionsConstructor.exceptionTypes, "HeifEncodeOptions constructor should declare IllegalArgumentException")
        val wideConstructor = KiteBitmap16::class.java.getConstructor(int, int, int, ShortArray::class.java)
        assertTrue(ex in wideConstructor.exceptionTypes, "KiteBitmap16 constructor should declare IllegalArgumentException")
        val bitmapConstructor = KiteBitmap::class.java.getConstructor(int, int, IntArray::class.java)
        assertTrue(ex in bitmapConstructor.exceptionTypes, "KiteBitmap constructor should declare IllegalArgumentException")
        val componentsConstructor = JpegComponents::class.java.getConstructor(int, int, int, bytes, int)
        assertTrue(ex in componentsConstructor.exceptionTypes, "JpegComponents constructor should declare IllegalArgumentException")
        val animationConstructor = KiteAnimation::class.java.getConstructor(int, int, List::class.java, java.lang.Long.TYPE)
        assertTrue(ex in animationConstructor.exceptionTypes, "KiteAnimation constructor should declare IllegalArgumentException")
    }
}
