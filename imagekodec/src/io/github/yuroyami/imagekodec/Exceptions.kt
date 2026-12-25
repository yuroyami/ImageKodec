package io.github.yuroyami.imagekodec

/**
 * Thrown when input claims to be an image but can't be decoded: truncated data,
 * corrupt structures, failed checksums, dimension overflow, or no recognisable
 * format at all.
 */
public open class ImageDecodeException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The input is a well-formed image in a format, or a format feature, ImageKodec
 * doesn't decode: an AVIF of SMPTE ST 2085 colour, a JPEG XR of N channels. The message
 * always names the specific feature, and `ImageKodec.probe` reports the same
 * thing up front through [ImageInfo.unsupportedReason], so a caller can route
 * the file elsewhere instead of catching this.
 *
 * Subtype of [ImageDecodeException] so callers who don't care about the
 * distinction catch one type.
 */
public class UnsupportedImageException(
    message: String,
    cause: Throwable? = null,
) : ImageDecodeException(message, cause)

/**
 * The input is refused because decoding it would pass a size limit of ImageKodec, not because it is
 * damaged. Today an animation throws it when its kept frames would pass the memory limit, or when its
 * frames would take more decode work than the input size allows. A still decode of a JPEG XL file throws it
 * when the frames before the first shown one take too much work. `docs/limits.md` lists the limits.
 *
 * A caller can retry with a smaller `maxFrames`, which [ImageKodec.framesThatFit] gives, or with a
 * scaled decode such as [ImageKodec.decodeAnimationDownscaledTo].
 *
 * Subtype of [ImageDecodeException] so callers who don't care about the
 * distinction catch one type.
 */
public class ImageTooLargeException(
    message: String,
    cause: Throwable? = null,
) : ImageDecodeException(message, cause)
