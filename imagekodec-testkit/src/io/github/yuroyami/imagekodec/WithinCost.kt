package io.github.yuroyami.imagekodec

/** What the calling thread has used since it started: the bytes of every object it made, and its processor time. */
internal class ThreadCost(val allocatedBytes: Long, val cpuMillis: Long)

/** The cost of the calling thread so far, or null where the platform counts none, which is everywhere but the JVM. */
internal expect fun threadCost(): ThreadCost?

/**
 * Runs [block], one decode of a small damaged file whose header declares [pictureBytes] of ARGB output,
 * and fails when it allocates or computes far more than that needs (#274).
 *
 * Neither count changes with what else the machine runs, so the bounds hold on a slow CI runner, where
 * a deadline in wall time has to allow for it. Over the fixed mutants of the core's `FuzzTest` the worst
 * decode allocates 60 MB past four times its output, a JBIG2 halftone, and takes one second, a WebP
 * animation of 200 million pixels.
 */
public fun withinCost(label: String, pictureBytes: Long, maxCpuMillis: Long = 10_000, block: () -> Unit) {
    val before = threadCost()
    block()
    val after = threadCost() ?: return
    val allocated = after.allocatedBytes - before!!.allocatedBytes
    val millis = after.cpuMillis - before.cpuMillis
    val limit = SPARE_BYTES + 4 * pictureBytes
    if (allocated > limit) throw AssertionError("$label allocated $allocated bytes for a picture of $pictureBytes; the limit is $limit")
    if (millis > maxCpuMillis) throw AssertionError("$label took $millis ms of processor time; the limit is $maxCpuMillis")
}

/**
 * The ARGB bytes of a picture for [withinCost]. A damaged header can declare a side of nothing, a negative
 * one, or a product past a Long, and no decoder makes a picture of more than 2^28 pixels.
 */
public fun argbBytes(width: Int, height: Int): Long =
    if (width <= 0 || height <= 0) 0 else 4 * minOf(width.toLong() * height, 1L shl 28)

private const val SPARE_BYTES = 128L shl 20
