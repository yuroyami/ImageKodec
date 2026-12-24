package io.github.yuroyami.imagekodec.coil

import coil3.Extras
import coil3.getExtra
import coil3.request.ImageRequest
import coil3.request.Options

/**
 * Ask for the decoded pixels of an animation: [KiteImageDecoder] then returns a
 * [KiteAnimationImage.Decoded], which has the `KiteAnimation`, instead of a
 * [KiteAnimationImage.Display], whose frames are only ready to draw. Such a result holds
 * about twice as much memory while it plays. A still image is not affected.
 *
 * It is part of the memory cache key, so the two results never answer for each other.
 * The default, false, leaves the key as it was.
 */
public fun ImageRequest.Builder.decodedAnimation(decoded: Boolean = true): ImageRequest.Builder {
    extras.decodedAnimation(decoded)
    return memoryCacheKeyExtra(DECODED_CACHE_KEY, if (decoded) "true" else null)
}

/**
 * Ask for the decoded pixels of an animation on the extras of [Options] or of a request,
 * for a [coil3.decode.Decoder.Factory] that wraps [KiteImageDecoder].
 *
 * It leaves the memory cache key alone. To build a request, use
 * [ImageRequest.Builder.decodedAnimation], which also adds the option to the key.
 */
public fun Extras.Builder.decodedAnimation(decoded: Boolean = true): Extras.Builder = set(decodedAnimationKey, decoded)

/** Whether this request asks for the decoded pixels of an animation; false by default. */
public val ImageRequest.decodedAnimation: Boolean
    get() = getExtra(decodedAnimationKey)

/** Whether the decoder returns the decoded pixels of an animation; false by default. */
public val Options.decodedAnimation: Boolean
    get() = getExtra(decodedAnimationKey)

private val decodedAnimationKey = Extras.Key(default = false)

private const val DECODED_CACHE_KEY = "imagekodec#decoded"
