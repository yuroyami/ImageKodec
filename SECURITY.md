# Security policy

ImageKodec parses bytes it did not write. That is the whole point of the library,
and it is also the whole of its attack surface: every decoder here is fed input
from somewhere else, often over a network, often chosen by someone else.

## Reporting a vulnerability

Report privately through GitHub's
[security advisories](https://github.com/yuroyami/ImageKodec/security/advisories/new)
rather than a public issue. A useful report includes the input file (or a
generator for it), the target it happens on, and what the decoder does with it.

Expect a first response within a week.

## What counts as a vulnerability

A malformed image must fail as an `ImageDecodeException` from the `ImageKodec`
functions, or, for a JPEG whose first scan header is whole, give the picture that the file
still holds. The public `JpxDecoder.decode` and `Jbig2Decoder.decode` overloads return
null instead. Anything else from a decoder entry point is a bug worth reporting:

- an index, cast, arithmetic or null fault escaping the library
- a decode that does not terminate, or that runs for a time unrelated to the
  input size
- memory use disproportionate to the input: the guards described below being
  bypassed
- a read of image data outside the buffer that was handed in

## What does not

- **A refusal.** Rejecting a file ImageKodec cannot decode is the documented
  behavior, not a denial of service.
- **Wrong pixels.** A decode that produces the wrong picture is a correctness
  bug; file it as a normal issue with the input attached.
- **Resource use inside the documented budget.** A legitimate 100-megapixel
  image really does need hundreds of megabytes. Check the input size against
  `ImageKodec.probe` before decoding if that matters to you.

## Guards already in place

[Limits](docs/limits.md) gives the numbers of each, format by format.

- **Dimension and pixel-count ceilings** on every decoder.
- **An input-relative budget**: declared dimensions are also checked against what
  the input size could plausibly produce, so a corrupt header in a small file
  cannot reserve a large buffer. WebP, AVIF, HEIC, JPEG XL, fax-compressed
  TIFF, `CcittFax` and `Jbig2Decoder` take only the pixel ceiling, because a valid file
  of those kinds can need very few bytes for a large image, as a blank scanned
  page does.
- **Two frame checks on animations**: the frames that a decode keeps must fit the
  pixel budget, and the pixels that it decodes, summed over every frame, must
  stay within a work budget of the input size, at most 2^30 pixels. Hidden JPEG XL
  frames, AVIF and HEIC crops, later AVIF and HEIC pictures, and GIF frames larger than
  their screen count toward the work. A still decode of a JPEG XL file counts the hidden
  frames before the one it shows.
- **A work budget for derived HEIF images**: the pixels that an AVIF or HEIC overlay, grid or
  sample transform makes and uses, summed over every use of an input and every picture that
  the data of an item codes, shown or not, must stay within a budget
  of the input size, at most 2^30 pixels, and the pictures it keeps in memory for a later use
  within the pixel budget. Both are counted from the headers, so `probe` refuses the same files.
- **A bound on shared data**: the strips or tiles of a compressed TIFF page, and the coded items and
  samples of an AVIF or HEIC file, may name the same bytes, but not more than 64 MiB and 16 times
  the size of the file in all.
- **Work bounds of single formats**: the splines, patches and samples of a JPEG XL file, and the
  symbols and patterns of a JBIG2 page and the pixels its regions draw, and the samples and precincts
  of a JPEG 2000 file, the tiles and JPEG strips of a TIFF page, and the scans that `repackJpeg` reads.
- **A metadata budget**: the compressed EXIF and XMP boxes of a JPEG XL file give 16 MB together
  at most, and so do the compressed XMP (`iTXt`) and ICC profile (`iCCP`) chunks of a PNG.
- **Exact-size inflate caps** on PNG and TIFF: the expected decompressed size is
  computed from the headers and enforced during inflation, not after.
- **Bounds-checked readers** throughout, so truncation surfaces as a decode error
  with a position rather than as a crash, or, in a JPEG after its first scan header,
  as a picture with blocks missing.
- **A fuzz suite in CI** that mutates valid files thousands of ways per run, drives every
  function of `ImageKodec` that takes the bytes of a file, and fails on any exception type
  other than `ImageDecodeException`. On the JVM it also fails on a decode that allocates more than 128 MB past four times the picture its header
  declares, or takes more than ten seconds of processor time.

## Reducing your own exposure

`ImageKodec.probe(bytes)` reads only the header. Use it to reject images by
dimension, frame count or format before committing to a decode. For a picture that is
shown small, use `ImageKodec.decodeDownscaledTo` or `decodeScaled`, or the Compose and Coil
modules, which do it for you. A JPEG, JPEG 2000 or JPEG XR and an AVIF or HEIC grid then shrink as they
decode, so the full-size pixels never exist. The other formats still decode in full first.
