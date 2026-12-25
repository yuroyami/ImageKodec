package io.github.yuroyami.imagekodec

/**
 * The 16-bit sample that `decode16` gives for [value], a sample of [bits] bits in a JPEG 2000 file: its bits
 * repeated from 8 bits on, and through the 8-bit level that `decode` gives it below that.
 */
internal fun wideSample(value: Int, bits: Int): Short = when {
    bits == 16 -> value
    bits >= 8 -> (value shl (16 - bits)) or (value shr (2 * bits - 16))
    else -> (value * 255 / ((1 shl bits) - 1)) * 257
}.toShort()
