package io.github.yuroyami.imagekodec

import java.lang.management.ManagementFactory

private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

internal actual fun threadCost(): ThreadCost? =
    ThreadCost(threads.getThreadAllocatedBytes(Thread.currentThread().id), threads.currentThreadCpuTime / 1_000_000)
