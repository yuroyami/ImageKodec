# Compose and Coil

Two optional modules put ImageKodec on screen:

- `imagekodec-compose` gives the `KiteImage` composable, which decodes an image and plays it when
  it is animated.
- `imagekodec-coil` plugs ImageKodec into Coil 3 as a decoder, and gives `KiteAsyncImage`.

Both modules build for seven targets only: Android, `jvm`, `iosArm64`, `iosSimulatorArm64`,
`macosArm64`, `js` and `wasmJs`. Keep them out of any source set that includes another target, or
that source set fails to resolve them. On the web, Compose draws in a browser, so the two modules
are for browser apps.

Both depend on Compose Multiplatform `1.13.0`, so dependency resolution can raise the
Compose version of an app to that release. Android apps that use them need `compileSdk` 37.1 or
newer.

## Show an image in Compose

```kotlin
import io.github.yuroyami.imagekodec.compose.KiteImage

KiteImage(
    data = bytes,
    contentDescription = "avatar",
    modifier = Modifier.size(96.dp),
    animate = true,                    // false decodes and shows only the first frame
    onError = { log(it) },             // malformed input draws nothing
)
```

The decode runs on `Dispatchers.Default` after the first layout, and runs again when `data`
changes. A still decodes at the size it draws at in that layout, as `contentScale` fits it, through
`ImageKodec.decodeDownscaledTo`: a JPEG, JPEG 2000 or JPEG XR reduces inside its inverse transform,
and a HEIC or AVIF grid one row of tiles at a time, so a large photo in a small slot never exists
at full size. A larger box later decodes it again at the new size; a smaller one keeps the pixels
it has. `ContentScale.None` decodes the full size, and so does a PNG, as before.

The decode stops once the composable leaves composition: a still at the decoder's next step, such
as a row of JPEG blocks or a HEIC tile, and an animation at the next frame. A list scrolled past
large images does not keep decoding them. Each frame becomes an `ImageBitmap` on
`Dispatchers.Default` too, as soon as it is decoded, and its decoded pixels go. So the thread that
draws never copies a frame, and an animation holds each frame once. The composable holds its layout
slot and draws nothing until the decode ends.

Every failure of the decode reaches `onError`. One that is not an `ImageDecodeException`, such as an
image that does not fit in memory, arrives as the cause of one. Kotlin/Native cannot catch a failed
allocation, so on Apple targets check the size that `ImageKodec.probe` gives before you show an
untrusted image.

`KiteImage` applies the EXIF orientation, which `ImageKodec.decode` does not do by default. It also
converts the colors to sRGB as a browser does. Pass `colorTarget = ColorTarget.Source` to draw the
samples as stored.

## HEIC

The core reads HEIF files, and decodes AVIF on its own. HEIC holds HEVC pictures, whose decoder is
in the `imagekodec-heic` module. Neither binding depends on it: add it and call
`ImageKodecHeic.install()` once at startup, before the first decode. Without it, `KiteImage`
reports an `UnsupportedImageException` to `onError`, and `KiteImageDecoder.Factory` leaves the file
to the platform decoder of Coil.

Four more declarations are public, for code that runs its own decode:

- an overload of `KiteImage` that takes a `KiteBitmap`
- `KiteAnimatedImage`, which takes a `KiteAnimation` or a `KiteAnimationBitmaps`
- `KiteBitmap.toImageBitmap()`
- `KiteAnimationBitmaps`, the converted frames of one animation, for players that share them. Give it
  bitmaps that are ready, with their delays and the play count, and it holds them as they are. That
  is the form for an app that converts frames as `ImageKodec.decodeAnimationFrames` hands them out.
  Give it a `KiteAnimation`, and it converts each frame once while a player shows it. When the last
  player leaves the composition, it drops every frame but the first.

## Use it with Coil

`imagekodec-coil` decodes the image instead of the platform decoder of Coil. Coil keeps network
fetching, disk and memory caching, and the request lifecycle.

```kotlin
val loader = ImageLoader.Builder(context)
    .components { add(KiteImageDecoder.Factory()) }
    .build()

KiteAsyncImage(
    model = "https://example.com/reaction.gif",
    contentDescription = null,
    imageLoader = loader,
)
```

Pass the loader to `KiteAsyncImage`. Without it, the composable uses the singleton loader of Coil,
which does not have `KiteImageDecoder`.

The module exports `coil-core` and the ImageKodec core, so their types are on your compile
classpath. `imagekodec-compose` and the other Coil artifacts arrive at runtime only, so declare
`imagekodec-compose` yourself when you call `KiteImage` or `KiteAnimatedImage` directly.

`KiteAsyncImage` compares models as the `AsyncImage` of Coil does, so a request that you build in
composition loads once. While it loads, `KiteAsyncImage` draws its `placeholder` painter, or the
placeholder of the request. After a failure it draws its `error` painter, or the error image of the
request. It does not use the `crossfade` of a request.

### Which files the decoder claims

`KiteImageDecoder.Factory` probes the first 64 KiB for supported features.

- For WebP, it walks the complete RIFF and frame chunk headers and skips the payloads, without a
  second copy of the whole file. It accepts VP8L frames and VP8 key frames, and it declines a file
  with any other image chunk, so Coil can choose its platform decoder.
- It claims TIFF and JP2 even when the probe fails. The IFD of a TIFF (the record that describes a
  page) is often further into the file than 64 KiB, and no platform decoder handles either format.
- It claims every GIF, because the decoder reads every GIF feature.
- It claims a JPEG XL or JPEG XR whose header is further into the file than 64 KiB, after large
  metadata for example. No platform decoder handles either format. A JPEG with more than 64 KiB of
  metadata before its frame header goes to the platform decoder.
- For HEIC and AVIF whose `meta` box runs past 64 KiB, it reads the top-level boxes up to the end
  of that box, at most 16 MiB and never into `mdat`, and probes them. It claims the file when a
  codec reads its image: AVIF always, HEIC once `ImageKodecHeic.install()` has run.

The decoder converts every image to sRGB, as the platform decoders of Coil do.
`KiteImageDecoder.Factory(colorTarget = ColorTarget.Source)` keeps the samples as stored.

One factory decodes at most 4 images at the same time, as the Android decoder of Coil does, because
most formats hold the full-size pixels while they decode. The other requests wait.
`KiteImageDecoder.Factory(maxParallelism = ...)` changes the limit.

### Animations and the memory cache

`KiteAnimationImage` holds no playback state of its own, because the frame position lives in the
composable. Coil's memory cache holds an animation when its decoded frames fit under a limit of
64 MiB, and `KiteImageDecoder.Factory(maxCacheableAnimationBytes = ...)` changes that limit. A
larger animation decodes again from the disk cache instead of evicting everything else.

An image that is already in the memory cache draws in the first frame of `KiteAsyncImage`, with no
placeholder frame before it. To find it, `KiteAsyncImage` runs the mappers and keyers of the loader
in composition, on the thread that composes, so keep them fast. A request with a `memoryCacheKey`
skips them.

An animated result is a `KiteAnimationImage.Display`. Its `frames` are bitmaps that are ready to
draw, and each frame exists once: the decoder converts it as soon as it is decoded and lets the
decoded pixels go. Every `KiteAsyncImage` that shows a cached animation draws the same bitmaps, and
the cache counts exactly their bytes. The `AsyncImage` of Coil draws the first frame. A screen that
never plays its animations should ask for `maxFrames(1)`, so that it holds one frame of each.

`ImageRequest.Builder.decodedAnimation()` asks for the decoded pixels instead. The result is then a
`KiteAnimationImage.Decoded` with the `KiteAnimation`, under a memory cache entry of its own. Its
frames exist twice while it plays. A `Decoder.Factory` that wraps `KiteImageDecoder` asks for it with
`Extras.Builder.decodedAnimation()` on the options.

`ImageRequest.Builder.maxFrames(n)` decodes at most `n` frames of an animation, and `maxFrames(1)`
returns its first frame as a still. The count is part of the memory cache key, so a still never
answers a request for the animation. `KiteAsyncImage(animate = false)` asks for one frame this
way, so a grid of paused thumbnails decodes one frame of each. Turning `animate` on requests the
rest while that frame stays up.

A `Decoder.Factory` that wraps `KiteImageDecoder` sets the count for one decode on the options with
`Extras.Builder.maxFrames(n)`. It leaves the memory cache key alone:

```kotlin
val fewer = options.copy(extras = Extras.Builder(options.extras).maxFrames(n).build())
KiteImageDecoder.Factory().create(result, fewer, imageLoader)
```

### Sizing

`KiteAsyncImage` uses its layout constraints as the target size, or the original pixels for
`ContentScale.None`. `Fit` and `Inside` request `Scale.FIT`, and the other content scales request
`Scale.FILL`. A size and a scale set on the request take precedence. The decoder follows the sizing
rules of Coil, including one defined side and `maxBitmapSize`. It box-filters still images and
every animation frame to those dimensions, and it never upscales. An animation goes through
`ImageKodec.decodeAnimationFrames`, so its full-size frames never all exist at once. A still goes through
`ImageKodec.decodeDownscaledTo` at that size, so a JPEG, JPEG 2000, JPEG XR or HEIC or AVIF grid
reduces while it decodes, and a cancelled request stops it at the decoder's next step.
