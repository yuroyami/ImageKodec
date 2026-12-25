package io.github.yuroyami.imagekodec

/**
 * Why no builder's getter can be called (#237). With a getter, `JpegEncodeOptions { quality = quality }`
 * would read the builder's own `quality` rather than that of the class around the braces, and so keep the
 * default without a warning.
 */
internal const val WRITE_ONLY: String = "A builder is write-only."
