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

In an animation you build, each frame has the size of the canvas and a delay of 0 or more. The
constructor throws `IllegalArgumentException` for any other frame, and it copies the list, not the pixels.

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

From a coroutine, pass a check that stops the decode, within a frame too, once the result no longer
matters. The check is not a suspend function, so read the context first:

```kotlin
val context = currentCoroutineContext()
val frames = ImageKodec.decodeAnimation(bytes) { context.ensureActive() }
```

## Take the frames one at a time

`decodeAnimation` keeps every decoded frame until it returns. An app that converts each frame to its own
bitmap type then holds both sets. `decodeAnimationFrames` hands each frame to a callback instead and
keeps none of them:

```kotlin
val bitmaps = ArrayList<PlatformBitmap>()
val timing = ImageKodec.decodeAnimationFrames(bytes) { frame -> bitmaps += convert(frame.bitmap) }
play(bitmaps, timing.delaysMillis, timing.loopCount)
```

Give it a `width` and a `height` to get the frames of `decodeAnimationDownscaledTo`. The frame limits are
the same as for the calls that keep the frames. Play by the delays of the result: a HEIC sequence that
opens with pictures no decoder can show corrects them only at its end. A file that is damaged after some
frames has handed those out before the call throws.

An APNG is the exception. A fault in one of its frames ends the animation there, as the APNG
specification asks: a bad checksum, a rectangle outside the canvas or pixels that do not decompress.
You get the frames before the fault, or the still image when there are none. A file that the end cuts
off still throws, unless `maxFrames` stops before the cut.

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

Every encoder writes `KiteFrame.delayMillis`. A GIF counts in hundredths of a second, so `encodeGif`
rounds the running total and a loop keeps its length to 10 ms. The shortest delay that a player shows
as stated is 20 ms, so a shorter frame gets 20 ms, and an animation of more than 50 frames a second
plays slower as a GIF. A decoded GIF keeps its delays of 0 and 10 ms.

## GIF background disposal

GIF "restore to background" clears to transparent instead of to the declared background color.
That matches browsers instead of the text of the 1989 specification.
