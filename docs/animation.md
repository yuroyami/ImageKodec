# Animation

One type, `KiteAnimation`, covers GIF, APNG, animated WebP, animated AVIF, HEIC image sequences and
animated JPEG XL. A HEIC sequence needs the `imagekodec-heic` module; its frames come in
presentation order, which for B pictures differs from the order they decode in.
Every frame is a full composited canvas, with disposal, blending and frame offsets already applied.
Playback is therefore "draw frame N, wait delay N".

```kotlin
val anim = ImageKodec.decodeAnimation(bytes)
anim.frames.size
anim.loopCount        // Long total plays: 0 means forever, 1 means once
anim.durationMillis
for (frame in anim.frames) draw(frame.bitmap, frame.delayMillis)
```

A still image decodes as an animation of one frame.

## Decode less

A thumbnail or a paused image needs only the first frame. With `maxFrames = 1`, nothing past it is
read:

```kotlin
val first = ImageKodec.decodeAnimation(bytes, maxFrames = 1)
```

An animation shown in a small slot needs smaller frames. `decodeAnimationDownscaledTo` scales each
frame while it decodes, so only the scaled frames stay in memory. The result has the same pixels as
`decodeAnimation(bytes).downscaledTo(width, height)`:

```kotlin
val small = ImageKodec.decodeAnimationDownscaledTo(bytes, width = 64, height = 64, applyOrientation = true)
```

From a coroutine, pass a check that stops the decode between frames once the result no longer
matters. The check is not a suspend function, so read the context first:

```kotlin
val context = currentCoroutineContext()
val frames = ImageKodec.decodeAnimation(bytes) { context.ensureActive() }
```

## Play counts

`KiteAnimation.loopCount` and `ImageInfo.loopCount` are a `Long` that counts total plays. GIF
stores a repeat count, which ImageKodec turns into total plays.

When you encode a GIF, one play omits the loop extension. The GIF writer accepts total counts in
0..65536 and refuses a larger count instead of changing it. APNG keeps its full four-byte play
field. That includes counts above the integer limit of the PNG third edition, as a compatibility
extension for writers such as Pillow that already produce them.

An AVIF or HEIC sequence stores how long all its plays last together, in milliseconds as a signed
64-bit number. `encodeAvif` and `encodeHeic` refuse a count whose plays last longer. A reader takes
more than 2,147,483,648 plays as playing forever, as libavif does.

## Frame delays

A delay of 10 ms or less is reported as 100 ms, which matches browsers. So an APNG `fcTL` with
`delay_num = 0` gives a 100 ms frame.

`KiteFrame.delayRawCentiseconds` is the exact figure that a GIF stated. APNG, WebP, AVIF, HEIC and
JPEG XL store no centiseconds, so for them the figure comes from the stated delay. An AVIF or HEIC
frame lasts from its composition time to the next frame's, and the last frame for its own sample
duration.

## GIF background disposal

GIF "restore to background" clears to transparent instead of to the declared background color.
That matches browsers instead of the text of the 1989 specification.
