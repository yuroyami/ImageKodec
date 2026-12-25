package io.github.yuroyami.imagekodec.internal

import io.github.yuroyami.imagekodec.ImageDecodeException

/**
 * What `ImageKodec.decodePartial` learns while a decoder works (#201). A decoder that gets one reports a
 * fault in the pixel data here and goes on with what it has, where it throws without one.
 */
internal class Salvage {

    /** The first fault, or null. */
    var fault: ImageDecodeException? = null
        private set

    /** For each row of the picture, whether it is as the undamaged file has it. Null until a decoder that tells sets it. */
    var rows: BooleanArray? = null
        private set

    fun report(e: ImageDecodeException) {
        if (fault == null) fault = e
    }

    fun start(height: Int) {
        rows = BooleanArray(height) { true }
    }

    fun lose(row: Int) {
        rows!![row] = false
    }
}
