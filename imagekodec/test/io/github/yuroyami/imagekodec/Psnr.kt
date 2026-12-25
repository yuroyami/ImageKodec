package io.github.yuroyami.imagekodec

import kotlin.math.log10

/** The PSNR in dB of [actual] against [expected] over the red, green and blue of every pixel, and the alpha where [withAlpha]. 99 when they are equal. */
internal fun psnr(expected: KiteBitmap, actual: KiteBitmap, withAlpha: Boolean = false): Double {
    var error = 0.0
    val shifts = if (withAlpha) intArrayOf(0, 8, 16, 24) else intArrayOf(0, 8, 16)
    for (i in expected.argb.indices) for (shift in shifts) {
        val d = ((expected.argb[i] ushr shift) and 0xFF) - ((actual.argb[i] ushr shift) and 0xFF)
        error += d * d
    }
    return if (error == 0.0) 99.0 else 10 * log10(255.0 * 255.0 * expected.argb.size * shifts.size / error)
}
