<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="ImageKodec, image codecs in pure Kotlin for Kotlin Multiplatform. PNG, JPEG, GIF, BMP, TIFF, WebP, JPEG 2000, AVIF, JPEG XL and JPEG XR. Targets: Android, iOS, macOS, JVM, Linux, Windows, JS and Wasm. The Gradle line is implementation(&quot;io.github.yuroyami:imagekodec:0.7.0&quot;).">
  </picture>
</p>

Image codecs written in Kotlin for Kotlin Multiplatform: decode and encode PNG, JPEG, GIF,
BMP, TIFF, WebP, JPEG 2000, AVIF, JPEG XL and JPEG XR, with the same code on every target,
and HEIC with the separate `imagekodec-heic` module.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the
direction and review of its author.</sub>

[![Maven Central](https://img.shields.io/maven-central/v/io.github.yuroyami/imagekodec)](https://central.sonatype.com/artifact/io.github.yuroyami/imagekodec)
[![CI](https://img.shields.io/github/actions/workflow/status/yuroyami/ImageKodec/ci.yml?branch=main&label=CI)](https://github.com/yuroyami/ImageKodec/actions/workflows/ci.yml)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

**[Documentation](https://yuroyami.github.io/ImageKodec/)**: guides with examples, plus the
generated API reference.

Compose Multiplatform draws an image on every target, but getting the pixels still goes through
the platform: `BitmapFactory` on Android, CoreGraphics on iOS, Skia on desktop and the browser on
web. Common code that needs real pixels (a thumbnail hash, a server-side resize, the images inside
a PDF) therefore has to call per-platform code.

ImageKodec decodes in common Kotlin instead. Every format comes back as non-premultiplied
ARGB_8888 in a plain `IntArray`, which means the red, green and blue channels hold the original
color instead of a color already multiplied by the alpha value. Palettes, grayscale, BGR ordering
and chroma subsampling (color stored at a lower resolution than brightness) are resolved before
you see a pixel.

The core artifact is Kotlin code and bundles no native library. To unpack DEFLATE data faster, it calls the zlib
that the JVM, Android, Apple systems and Node.js already have. Its one dependency is [ArchiveKodec](https://github.com/yuroyami/ArchiveKodec),
which supplies DEFLATE, zlib, LZW, PackBits, Zstandard, LZMA and Brotli. HEIC and the bindings
for Compose and Coil come as three optional modules.

## Install

```kotlin
commonMain.dependencies {
    implementation("io.github.yuroyami:imagekodec:0.7.0")
}
```

A project on the Kotlin Toolchain lists the same coordinates in its `module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:imagekodec:0.7.0
```

The library comes as a Kotlin Archive (KAR), which needs Gradle with Kotlin 2.5.0 or later, or the Kotlin
Toolchain 0.15.0 or later. A plain JVM project can depend on `imagekodec-jvm` with any version.

Three optional modules have the same version:

```kotlin
implementation("io.github.yuroyami:imagekodec-heic:0.7.0")      // HEIC, on every target of the core
implementation("io.github.yuroyami:imagekodec-compose:0.7.0")   // the KiteImage composable
implementation("io.github.yuroyami:imagekodec-coil:0.7.0")      // the Coil 3 decoder
```

HEIC also needs one call at startup, `ImageKodecHeic.install()`. HEVC is covered by patents, so read
[HEIC](docs/heic.md) before you ship that module.

> [!IMPORTANT]
> The Compose and Coil modules build for seven targets only: Android, `jvm`, `iosArm64`,
> `iosSimulatorArm64`, `macosArm64`, `js` and `wasmJs`. A project that also targets `iosX64`,
> Linux, Windows, tvOS, watchOS, androidNative or wasmWasi resolves the core and then fails to
> resolve them. Keep them out of any source set that includes those targets.

Those two modules depend on Compose Multiplatform `1.13.0`, so dependency resolution
can raise the Compose version of your app to that release. On Android they need `compileSdk` 37.1
or newer.

Versions before 0.3.0 use other coordinates and another Kotlin package: 0.2.0 is
`io.github.yuroyami:kiteimagecodec` with the package `io.github.yuroyami.kiteimagecodec`, and
0.1.0 is `io.github.yuroyami:kiteimage`.

## Usage

### Read the header first

`probe` reads the header and allocates no pixel buffer, so it stays cheap on a 50-megapixel file.
Use it to size a layout, or to refuse an upload by its dimensions before it costs any memory.

```kotlin
import io.github.yuroyami.imagekodec.ImageKodec

val info = ImageKodec.probe(bytes)
println("${info.width}x${info.height}, ${info.frameCount} frame(s)")
if (!info.isDecodable) println(info.unsupportedReason)
```

### Decode an image

```kotlin
val bitmap = ImageKodec.decode(bytes)                              // format found from the magic bytes
val upright = ImageKodec.decode(bytes, applyOrientation = true)   // apply the EXIF orientation
val pixel = bitmap[10, 20]                                         // 0xAARRGGBB
```

Malformed input throws `ImageDecodeException`, and a feature that this build lacks throws its
subtype `UnsupportedImageException`. A damaged or cut JPEG whose first scan header is whole gives the
picture that it holds instead, as in a browser. `decodePartial` gives the readable part of a damaged PNG, GIF,
BMP or WebP file. From Swift, both arrive as an `NSError`. `decode16` keeps
every bit of a sample deeper than 8 bits, and `decodePage` reads the other pages of a TIFF. See
[Reading images](docs/decoding.md).

### Play an animation

GIF, APNG, animated WebP, animated AVIF, HEIC image sequences and animated JPEG XL all come back as one type. Every frame
is already composited, so playback is "draw frame N, wait delay N".

```kotlin
val anim = ImageKodec.decodeAnimation(bytes)
for (frame in anim.frames) draw(frame.bitmap, frame.delayMillis)
```

See [Animation](docs/animation.md) for play counts, frame delays and decoding only the first frame.

### Show colors as a browser does

A decode returns the samples as the file stores them, so a Display P3 photo draws dull on an sRGB
screen. Ask for sRGB and the decode converts through the embedded ICC profile of the file, as
lcms2 would, with HDR tone-mapped to SDR:

```kotlin
val bitmap = ImageKodec.decode(bytes, colorTarget = ColorTarget.Srgb())
```

The Compose and Coil bindings convert to sRGB by default. See [Color management](docs/color.md).

### Make a thumbnail

`decodeScaled` decodes a JPEG, JPEG 2000 or JPEG XR at a reduced size inside the decoder, so the full-size
image never exists. A 6000 by 4000 JPEG decoded for a 200 by 200 box takes about a fifth of the time
of a full decode and allocates 2.6 MiB instead of 126 MiB. A PNG or a TIFF is scaled a few rows at a time as it decodes,
which saves the memory of the full-size image too.

```kotlin
val thumbnail = ImageKodec.decodeScaled(bytes, maxWidth = 256, maxHeight = 256)
```

To show one part of a large image, `decodeRegion` decodes a rectangle of it.

[Resizing and orientation](docs/resizing.md) covers exact sizes, regions, crops and rotations.

### Write a file

```kotlin
val png: ByteArray = ImageKodec.encodePng(bitmap)
val jpeg: ByteArray = ImageKodec.encodeJpeg(bitmap, quality = 85)
```

Every format of the table below has an encoder. See [Writing images](docs/encoding.md).

### Show an image in Compose

```kotlin
KiteImage(
    data = bytes,
    contentDescription = "avatar",
    modifier = Modifier.size(96.dp),
)
```

`KiteImage` from `imagekodec-compose` decodes off the main thread, plays an animation, applies the
EXIF orientation and converts to sRGB. `imagekodec-coil` gives Coil 3 a `KiteImageDecoder`, so Coil
keeps its fetching and caching while ImageKodec decodes. See [Compose and Coil](docs/compose-and-coil.md).

## Formats

| Format | Decodes | Encodes |
| --- | --- | --- |
| PNG and APNG | every color type and depth, interlace, animation, Apple's CgBI | every color type and depth, palette, interlace, and APNG |
| JPEG | baseline, progressive, arithmetic, lossless and hierarchical, at 8 or 12 bits and lossless up to 16 | baseline, progressive and arithmetic at 8 or 12 bits, lossless at 2 to 16 bits |
| GIF | still and animated | still and animated |
| BMP | every header version and depth, RLE, embedded JPEG and PNG | 1, 4 and 8-bit palettes with RLE, 16, 24, and 32-bit with alpha |
| TIFF | TIFF and BigTIFF, strips and tiles, the common compressions, every page, integer samples of 1 to 32 bits and floats | none, PackBits, LZW, Deflate, CCITT G3 and G4, JPEG; strips or tiles; bi-level, gray, palette, RGB and CMYK; 8 or 16 bits, many pages |
| WebP | lossy and lossless, still and animated | lossy and lossless, still and animated |
| JPEG 2000 | all of Part 1 and HTJ2K, JP2, JPH and raw codestream | Part 1 and HTJ2K, lossy and lossless, 1 to 16 bits, JP2, JPH or raw codestream |
| AVIF | stills and image sequences, 8 to 12 bits | stills and grids, and image sequences of inter frames, 8 to 12 bits, alpha, lossless |
| JPEG XL | both coding modes, layers, animation and CMYK | lossy VarDCT and lossless Modular, 8 or 16 bits, alpha, animation |
| JPEG XR | HD Photo and JPEG XR, 8 and 16 bits, fixed point, half, float, RGBE, CMYK and N channels, alpha | lossy and lossless, 8 and 16 bits, alpha, CMYK, tiles |
| HEIC | stills, grids, alpha, depth and gain maps, and image sequences, 8 to 16 bits, with the `imagekodec-heic` module | stills and grids, and image sequences of P and B pictures, 8 to 12 bits, alpha, lossless, with the `imagekodec-heic` module |

`readMetadata` reads the EXIF block, XMP packet and ICC profile of every format above that carries
them, and each encoder writes those its format has a place for: GIF keeps XMP and ICC, BMP only ICC.
See [Keeping a photo's metadata](docs/encoding.md#keeping-a-photos-metadata).

`Jbig2Decoder` and `CcittFax` decode JBIG2 and CCITT fax data as a PDF embeds it, and `encodeJbig2`
(generic regions) and `encodeCcitt` (Group 3 and Group 4) write it. Neither format carries a header
of its own, so both take their parameters explicitly. HEIC decodes and encodes only
with the separate `imagekodec-heic` module. [HEIC](docs/heic.md) explains how to install it, and what
to check about the patents on HEVC. [Reading images](docs/decoding.md#what-each-format-decodes) lists
every feature of each format.

## Platforms

The core builds for 21 targets:

| Family | Targets |
| --- | --- |
| Android, JVM | Android (minSdk 21), `jvm` (Java 11 or newer) |
| Apple | `iosArm64`, `iosSimulatorArm64`, `iosX64`, `macosArm64`, `tvosArm64`, `tvosSimulatorArm64`, `watchosArm64`, `watchosDeviceArm64`, `watchosSimulatorArm64` |
| Other native | `linuxX64`, `linuxArm64`, `mingwX64`, `androidNativeArm32`, `androidNativeArm64`, `androidNativeX64`, `androidNativeX86` |
| Web | `js`, `wasmJs`, `wasmWasi` |

CI runs the core and HEIC tests on every target but four, which are built and not tested, because they need
a device: `iosArm64`, `tvosArm64`, `watchosArm64` and `watchosDeviceArm64`.

`macosX64` is not built, because Kotlin deprecates Intel macOS. The Compose and
Coil modules build for the seven targets that the [Install](#install) section names. Compose draws
in a browser on the web, so those two modules are for browser apps. Of the seven, `iosArm64` is
built and not tested.

## Limits

- Every entry point takes the complete file as a `ByteArray`. There is no streaming decode.
- `decode` returns 8 bits a channel. Use `decode16` for deeper samples.
- A decode refuses an image of more than 2^28 pixels (about 1 GiB of ARGB).

[Limits](docs/limits.md) has the full list, format by format.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build, the tests and the reference implementation
that checks each codec. The rule that matters most is that a decoder never trusts its input.
Report a security problem as [SECURITY.md](SECURITY.md) describes. Open work is in
[GitHub Issues](https://github.com/yuroyami/ImageKodec/issues), and the change history is in
[CHANGELOG.md](CHANGELOG.md).

## License

Apache-2.0. ImageKodec combines specification implementations with ports of permissively licensed
code, including [stb_image](https://github.com/nothings/stb) (public domain or MIT),
[Apache Commons Imaging](https://github.com/apache/commons-imaging) (Apache-2.0), libwebp and
libjxl (BSD-3-Clause). The DEFLATE, LZW, PackBits, Zstandard, LZMA and Brotli code comes from [ArchiveKodec](https://github.com/yuroyami/ArchiveKodec),
the archive library of the same family. [reference/REFERENCES.md](reference/REFERENCES.md) and
[NOTICE](NOTICE) give the attribution for each codec.

Part of the Kite family: [KiteCore](https://github.com/yuroyami/KiteCore),
[KitePDF](https://github.com/yuroyami/KitePDF),
[KiteQR](https://github.com/yuroyami/KiteQR).
