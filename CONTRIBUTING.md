# Contributing to ImageKodec

## Building

The build uses the Kotlin Toolchain: the `./kotlin` script at the repository root.
It downloads the toolchain, the JDKs, Kotlin/Native and Node on its first run.
`project.yaml` lists the modules, and each module has a `module.yaml`.

```sh
./kotlin test -p jvm -m imagekodec
```

That command is the quickest check while you work. Before you open a pull
request, run the JVM tests of every module and the public API check:

```sh
./kotlin test -p jvm
./kotlin check abi
```

`./kotlin build` builds every module for every platform. On Linux and Windows, give
it a `-p` list without the Apple platforms. Android needs the Android SDK in
`ANDROID_HOME`.

The build uses JDK 25; the JVM variants of the library modules target Java 11 and restrict
JDK API use to that release. CI also runs their suites on Java 11. The toolchain
runs tests on JDK 17 or later only, so `tools/java11_tests.py` runs the compiled
tests with JUnit on the JDK you name:

```sh
./kotlin build -p jvm
tools/java11_tests.py --java /path/to/jdk-11/bin/java
```

`./kotlin test -p android` runs the common suite as Android host tests.

### JS, Wasm and native tests

The toolchain does not run the JS and wasmWasi tests, and its wasmJs runner stops a
test after 30 seconds, which the fuzz suite passes. Link the test program with
`./kotlin task` and run it with Node instead. CI does the same.

```sh
./kotlin task :imagekodec:linkWasmWasiTestDebug
node --input-type=module --eval \
  'const t = await import((await import("node:url")).pathToFileURL(process.argv[1])); t.startUnitTests();' \
  "$PWD/build/artifacts/CompiledWebArtifact/imagekodecwasmWasiTestdebug/kotlin-output/imagekodec_test.mjs"
```

- wasmJs: link `:imagekodec:linkWasmJsTestDebug`, and run
  `imagekodecwasmJsTestdebug/kotlin-output/imagekodec_test.mjs` in the same way.
- JS: link `:imagekodec:linkJsTest`. Then run mocha in
  `build/artifacts/CompiledWebArtifact/imagekodecjsTestrelease/kotlin-output`:
  `mocha imagekodec_test.mjs --timeout 600s`.
- Native: `./kotlin test -p linuxX64` runs the suite. On a Mac, use `-p macosArm64`
  and `-p iosSimulatorArm64`. Add `-v release` to test the optimized build, which
  runs the fuzz suite about eight times faster.
- Compose and Coil on the web: Skiko loads in a browser only. Link
  `:imagekodec-compose:linkWasmJsTestDebug` and unpack `skiko-wasm-js-<version>-skiko-runtime.jar`
  from Maven Central. `tools/browser_tests.mjs` then runs the program in headless Chrome.
- Android native: Termux's image holds Android's linker and C library, so
  `docker run --entrypoint` runs the linked program in it without a device. `platforms.yml` has the command.

`.github/workflows/platforms.yml` runs the targets that need a Mac or that image once a week. Its
`workflow_dispatch` runs them on demand. No job runs `iosArm64`, `tvosArm64`, `watchosArm64`
or `watchosDeviceArm64`, which need a device.

### How CI runs the same suites faster

The fuzz suite (`FuzzTest`) is most of the test time on every target, and one process
runs it on one core. CI compiles each test program once and then runs it as several
processes at once. Each process takes its own share of the mutants, and the shares
together run every mutant once. You can do the same on a native target:

```sh
./kotlin task :imagekodec:linkMacosArm64TestRelease
tools/run-shards.sh 4 build/tasks/_imagekodec_linkMacosArm64TestRelease/imagekodec_test.kexe
```

- The `Release` link task links the native test program optimized. The link takes
  about a minute longer and the fuzz suite runs about eight times faster.
- `tools/run-shards.sh 4 <command>` runs the command four times at once and sets
  `IMAGEKODEC_FUZZ_SHARD` to `0/4`, `1/4`, `2/4` and `3/4`. Without that variable a
  run takes every mutant, so `./kotlin test` still runs the whole suite.
- `tools/run-shards.sh 2-3/8 <command>` runs shards 2 and 3 of 8 here, for a suite that
  several machines split.

Every run fuzzes the same mutants, so a failure replays exactly. Two variables change
them. `IMAGEKODEC_FUZZ_SEED` (decimal or `0x` hexadecimal) gives other mutants, and every
failure message names the seed that replays it. `IMAGEKODEC_FUZZ_ROUNDS` multiplies the
mutant counts. The weekly `Fuzz` workflow runs the JVM suite with a seed from the date and
four rounds. A mutant that fails there becomes a fixed regression case.

```sh
IMAGEKODEC_FUZZ_SEED=20261107 IMAGEKODEC_FUZZ_ROUNDS=4 ./kotlin test -p jvm -m imagekodec --include-classes='*FuzzTest*'
```

### Apple frameworks

The toolchain compiles the libraries to klibs and links no Apple framework.
`tools/apple_frameworks.py` links them from those klibs with the toolchain's own
Kotlin/Native compiler. It writes each framework to
`<module>/build/bin/<platform>/<debug|release>Framework/`.

```sh
./kotlin build -p iosSimulatorArm64
tools/apple_frameworks.py --build-type debug --no-xcframework \
  --platforms iosSimulatorArm64 --frameworks ImageKodec
```

`tools/ThrowsContract.swift` checks the exported API from a Swift caller:
checked API operations, including exact downscaling, must return recoverable
`NSError`s.
Link the debug `ImageKodec` framework for `iosSimulatorArm64` as shown above,
compile the source against that framework with the simulator SDK, and run it in a
booted simulator.
This complements the JVM reflection test, which checks declarations alone.

### The sample gallery

`./kotlin run -m sample` opens a desktop gallery. It plays animated GIF, APNG and
animated WebP, shows JPEG, JP2 and TIFF stills, and runs the GIF, JPEG, PNG and BMP
encoders at startup. The caption of every tile comes from `probe`.

## The one rule that matters

**A decoder must never trust its input.** An attacker controls every field in
every header. Malformed input has exactly one legal outcome: an
`ImageDecodeException` that names the problem. The one exception is a JPEG whose first
scan header is whole: damage after it gives the picture that can still be read, as in libjpeg.

These four are bugs, not edge cases:

- an index fault
- a negative array size
- an unbounded loop
- an allocation sized from an unchecked field

`FuzzTest` exists to find them. If you add a decoder, or a new branch in an
existing one, add it to that harness's corpus.

## Prove correctness against a reference, do not assert it

Every codec's tests compare its output against an independent implementation:

| Codec | Reference used as the oracle |
|---|---|
| PNG, BMP, GIF, JPEG encode | ImageIO reads our output back. PNG with options: `pngcheck` passes every file, and ImageIO, Pillow and ImageMagick read every colour type, depth and interlace to the samples written |
| JPEG encode with `JpegEncoderKind.Jpegli` | pyjpegli 0.3.2 (`pyjpegli.encode`, a build of google/jpegli), on photo-like scenes: the same segments and quantization tables, the size within 1 percent and the SSIMULACRA 2 score within 0.5, with libjpeg-turbo's `djpeg` opening every file. Three of its files are carried to every platform, byte for byte |
| JPEG decode | `stb_image`, bit-identical, through committed vectors that `tools/stb_dump.c` produced. Its header gives the commands, including the one-line correction of stb's 4:2:2 right-edge weight |
| JPEG 2000 | OpenJPEG (`opj_compress` and `opj_decompress`) |
| WebP lossless | libwebp (`cwebp` and `dwebp`), bit-identical |
| TIFF | libtiff (`tiffcp`, `tiff2rgba`) and ImageMagick (`magick`, or `convert` on ImageMagick 6) |
| JPEG reduced decode | libjpeg-turbo (`djpeg -scale`) |
| JPEG lossless decode | The T.81 reference software (`t81jpeg`, below) writes every precision from 2 to 16 bits, Huffman and arithmetic, and ffmpeg's `ljpeg` encoder writes subsampled YCbCr: each must decode to its source. ffmpeg's decoder reads the files with a point transform, and the files a small Annex H writer in the tests makes |
| JPEG hierarchical decode | `t81jpeg` writes pyramids of every kind, which must match its own decode within the bounds `JpegHierarchicalOracleTest` explains, and lossless pyramids written to the letter of T.81 Annex J by the tests must decode to their source |
| JPEG 12-bit decode | libjpeg-turbo 3.1 (`cjpeg3 -precision 12` and `djpeg3 -dct int`, below): equal samples where no color conversion or upsampling stands between, within 2 levels where they do |
| Color conversion to sRGB | lcms2 through `tools/icc_lcms.c`, which builds profiles of every kind (matrix/TRC, gray, and `lut8`, `lut16` and `lutAToB` tables for RGB and CMYK) and converts 8- and 16-bit samples to its built-in sRGB in floating point: within one level at 8 bits, in every intent, and the real profiles of `icc-profiles-free` too. CMYK JPEGs convert from ImageMagick's reading of their ink, within two levels for the two decoders' rounding. PNG's `gAMA`, `cHRM` and SDR `cICP` match lcms2 converting through an unsaved profile of the same primaries and curve; PQ and HLG match zimg (`zscale`) for their light and BT.2100 and BT.2390, restated in `PngColorChunksTest`, for the tone mapping |
| JPEG arithmetic decode | libjpeg-turbo's `jpegtran -arithmetic`, and `tools/arith_jpeg.c` for the DAC conditioning, re-encode a `cjpeg` file's coefficients: the arithmetic file must decode to exactly the pixels of the Huffman one |
| JBIG2 | jbig2enc (`jbig2`) writes the streams: generic regions must decode to the source page, symbol mode must match jbig2dec. `Jbig2Writer` in the tests writes the paths no encoder reaches, and each page must be the one that PDFium (through pypdfium2), poppler's `pdfimages` and jbig2dec draw, where they read it |
| WebP lossless encode | `dwebp` reads our output back pixel for pixel, and it must be smaller than our PNG |
| TIFF encode | libtiff (`tiffinfo`, `tiff2rgba`) and ImageMagick read our output back, every page, at 8 and 16 bits |
| GIF animation encode | Pillow and ffmpeg composite our frames back to the pixels and delays written |
| APNG encode | Pillow (`python3` with `PIL`) and ffmpeg's APNG decoder read our output back, frames, delays and loop count |
| AV1 | dav1d through ffmpeg, sample for sample, on stills and sequences from libaom, SVT-AV1 and rav1e |
| AVIF | libavif's float conversion through `tools/avif_rgb.c`, and libheif's `heif-convert` for crops, rotations and mirrors |
| HEVC | x265 through ffmpeg writes intra pictures of every chroma format at 8 to 12 bits, with and without the loop filters, tiles, wavefront rows and several slices: every plane must equal the MD5 of its decoded picture hash SEI, and a set of them libde265's `dec265`, sample for sample. The H.265.1 conformance streams (`tools/heic_data.py`) match their hash SEI, their YUV file's MD5, or `dec265` |
| HEIC | Files built in the tests around x265 items (4:0:0 to 4:4:4, 8 and 10 bits, grids, crops by size and `clap`, alpha, `irot`, `imir`, `iovl`): each coded item, extracted to Annex B, must equal `dec265` and ffmpeg sample for sample, and on 4:0:0 and 4:4:4 the RGB, turned, must be within one level of libheif's `heif-convert` (alpha on the file without its `irot`, since libheif 1.17.6 does not turn alpha), which upsamples chroma by nearest neighbour and so is not compared on 4:2:0 or 4:2:2. Every coded item of the real photos of `tools/heic_data.py` must equal `dec265`. Image sequences that ffmpeg writes from x265 into an MP4, with B pictures and with uneven durations, must give ffmpeg's decode frame by frame, in its order, after the same conversion to RGB |
| JPEG XL | libjxl (`cjxl` writes the files and `djxl` reads them), with libjpeg-turbo's `cjpeg` for the JPEGs that cjxl recompresses. The bounds are for libjxl 0.11 or newer; an older one gets the plain cases with looser bounds |
| JPEG XR | jxrlib (`JxrEncApp` writes the files and `JxrDecApp` reads them, from Debian's libjxr-tools): every sample equal, lossy files included |

The suites that need a binary `assumeTrue`-skip when it is missing, and a
skipped test reports as a pass. If you touch those codecs, install the tools and
check the skip count, not only whether the run passed:

```sh
brew install pngcheck webp libtiff imagemagick openjpeg jpeg-turbo jbig2enc jbig2dec poppler ffmpeg libavif libheif libde265 x265 exiftool pillow little-cms2 jpeg-xl     # macOS
sudo apt-get install pngcheck webp libtiff-tools imagemagick libopenjp2-tools libjpeg-turbo-progs jbig2 jbig2dec poppler-utils ffmpeg libavif-bin libavif-dev libheif-examples libheif-plugin-x265 libheif-plugin-libde265 libde265-examples x265 hm hm-highbitdepth libimage-exiftool-perl python3-pil libjpeg-turbo8-dev liblcms2-dev icc-profiles-free libjxl-tools libjxr-tools   # Debian/Ubuntu
```

The HEIC suites also need their test data, which is fetched and checked, never committed:

```sh
tools/heic_data.py
```

`hm` is HM, the HEVC reference software, packaged from Debian 13 and Ubuntu 26.04. On an older
system, build HM 18.0 from source and install `TAppEncoder` and `TAppDecoder` as `TAppEncoderStatic`
and `TAppDecoderStatic`.

The Jpegli encoder suite needs pyjpegli for the `python3` on `PATH`, at the version CI installs:

```sh
pip install --require-hashes -r tools/pyjpegli-requirements.txt
```

The JBIG2 reader suite needs PDFium the same way:

```sh
pip install --require-hashes -r tools/pypdfium2-requirements.txt
```

The lossless and hierarchical JPEG suites also need `t81jpeg`, the `jpeg` tool of the T.81 reference software, built
at release 1.70 with the repository's patch (later commits cannot write lossless files):

```sh
git clone https://github.com/thorfdbg/libjpeg.git t81 && cd t81 && git checkout c719010
git apply ../ImageKodec/tools/t81-libjpeg.patch && ./configure && make
sudo install -m 755 jpeg /usr/local/bin/t81jpeg
```

The 12-bit JPEG suite needs libjpeg-turbo 3.1, which distributions do not package yet,
installed as `cjpeg3` and `djpeg3`:

```sh
git clone --depth 1 --branch 3.1.0 https://github.com/libjpeg-turbo/libjpeg-turbo.git ljt3
cmake -S ljt3 -B ljt3/build -DENABLE_SHARED=0 -DWITH_SIMD=0 && make -C ljt3/build cjpeg-static djpeg-static
sudo install -m 755 ljt3/build/cjpeg-static /usr/local/bin/cjpeg3
sudo install -m 755 ljt3/build/djpeg-static /usr/local/bin/djpeg3
```

CI sets `IMAGEKODEC_REQUIRE_ORACLES=1`, which makes a missing tool, profile or data
file fail the test instead of skipping it. Set it yourself to check that every oracle
suite ran. A new test takes its check from `Tools` in the test kit (`hasAll`, `ffmpegHas`,
`pythonHas`, `profile`, `heicData`, `build`, or `assume` for anything else), because these
read the variable.

After the JVM tests, CI runs `tools/check_skips.py`. It fails when a test skipped itself
that `tools/expected_skips.txt` does not name, so add a new benchmark that is off by
default to that file.

New format work needs a vector in the module's `test/` folder, so that every target
runs it. It also needs an oracle test in `test@jvm/` wherever a reference tool exists.

## Style

Match the file you are editing. Beyond that:

- **Comments explain why, never what.** The code already says what it does. Write
  a comment only to record what the code cannot say: a specification quirk, a
  compatibility rule, or the reason the obvious approach is wrong.
- **Name your source.** A constant or a formula often comes from a specification
  or another implementation. Name that source, so the next reader can check it.
- **Prefer deriving over transcribing.** Nobody can mistype a generated table.
  Someone can mistype a copied table, and the tests may still pass.
- **The core module depends on `kotlin-stdlib` and ArchiveKodec, and nothing else.** Anything that
  needs Compose, Coil or a platform API belongs in one of the binding modules.
- Use integer arithmetic in codecs, so the output is identical on every target.

## Public API

Explicit API mode is strict (`explicitApi: strict` in
`library.module-template.yaml`), so every public declaration needs an explicit visibility
and return type. Changing the public API changes the committed dumps:

```sh
./kotlin do updateAbi
./kotlin build
./kotlin do updateKlibAbi
```

Commit the resulting `api/` diff with your change. `./kotlin check abi` compares
the JVM API with `api/jvm/<module>.api`. `./kotlin check klibAbi` compares the
native and web API with `api/<module>.klib.api`, and it reads the klibs of the last
`./kotlin build`, so build every platform first. Each check fails when the two
disagree, so an accidental signature change never reaches a release. Nothing
checks the Android API, which only the Compose and Coil modules extend.

New public API must be able to grow without breaking a compiled caller (#237):

- A type that a caller fills in, such as an options class, has a private constructor, a `Builder` with a `var`
  for each value, and a constructor that takes a lambda on it. A new option is a new `val` and a new `var`.
  The getter of the `var` is `@Deprecated(level = DeprecationLevel.HIDDEN)`: if it could be read,
  `quality = quality` inside the braces would set the builder's value to itself.
- A type that a caller only reads has an internal constructor.
- A public type is no data class, whose `copy` and `componentN` fix the order of its fields.
- A function that gets a parameter keeps its old signature as `@Deprecated(level = DeprecationLevel.HIDDEN)`.
- A public function of `ImageKodec` has `@JvmStatic`, and `@JvmOverloads` when it has default values, so that
  Java calls it as `ImageKodec.decode(data)`. `FacadeContractTest` checks both (#238).
- A long call takes a `cancellationCheck` as its last parameter, or right before a trailing callback. It gets a
  twin in `src@apple/.../ImageKodecApple.kt` that takes a `CancellationSignal` in its place, because a Swift
  closure cannot throw a Kotlin exception (#238).

## Releasing

`.github/workflows/publish.yml` publishes the four libraries to Maven Central when a GitHub release is published. The
release tag must name the version in `library.module-template.yaml`, for example `v0.6.0`, and CI must have passed on
the commit. Started by hand, the workflow is a dry run: it does every step except the upload.

The libraries go out as Kotlin Archives (KAR): one file holds the JS, Wasm and native code of a library. The Kotlin
Toolchain cannot write that format, so the plugin [kar-publish](https://github.com/yuroyami/kar-publish) does it.
`build-plugins/kar-publish` is a copy of its release v0.1.0. Do not edit the copy. `scripts/central-zip.sh` packs and
signs each library and merges the four zips into one, and `scripts/check-central-zip.py` checks that no file and no
platform is missing.

## Licensing

ImageKodec is Apache-2.0 and uses permissively licensed references only. If you
work from a new reference, add it to
[reference/REFERENCES.md](reference/REFERENCES.md) with its license, and check
that the license permits the use. GPL and LGPL sources are not usable here.
