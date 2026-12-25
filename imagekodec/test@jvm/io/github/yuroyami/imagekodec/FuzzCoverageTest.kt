package io.github.yuroyami.imagekodec

import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `SECURITY.md` promises that the fuzz suite drives every function that takes a file's bytes (#232). */
class FuzzCoverageTest {

    @Test
    fun theFuzzSuiteCallsEveryFunctionThatTakesFileBytes() {
        // Compiled Kotlin keeps no call list that reflection reads, so the calls come from the source.
        val path = "test/io/github/yuroyami/imagekodec/FuzzTest.kt"
        val source = listOf(File(path), File("imagekodec/$path")).first { it.isFile }.readText()
        val called = listOf("exerciseEveryPath", "exerciseSmallPaths").flatMap { name ->
            val body = source.substringAfter("private fun $name(").substringBefore("\n    }\n")
            Regex("""ImageKodec\.(\w+)\(""").findAll(body).map { it.groupValues[1] }.toList()
        }.toSet()

        val bytes = ByteArray::class.java
        val takesBytes = ImageKodec::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.parameterTypes.firstOrNull() == bytes }
            .map { it.name }
            // An internal function is public to the JVM, under a name with its module in it.
            .filterNot { '$' in it }
            .toSet()
        assertTrue("decode" in takesBytes && "repackJpeg" in takesBytes, "$takesBytes")
        assertEquals(emptySet(), takesBytes - called, "FuzzTest does not call these")
    }
}
