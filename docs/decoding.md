# Reading images

Every entry point takes the whole file as a `ByteArray` and finds the format from its magic
bytes. A file that cannot be decoded throws `ImageDecodeException`. A file that uses a feature
this build lacks throws its subtype, `UnsupportedImageException`. The functions that throw carry
`@Throws`, so Swift and Objective-C see them as throwing functions and the exception arrives as an
`NSError`. [Swift and Java](swift-and-java.md) shows the calls from both languages.

## Read the header first

`probe` parses the header alone. It allocates nothing image-sized, so it stays cheap on a
50-megapixel file. Use it to size a layout, or to refuse an upload by its dimensions before any
memory is spent on it.

```kotlin
val info = ImageKodec.probe(bytes)
info.width; info.height          // as stored
info.displayWidth                // after the EXIF orientation tag
info.frameCount; info.hasAlpha; info.bitDepth
info.isDecodable                 // and info.unsupportedReason when it is false
```

`isDecodable` is a statement about features and size. It is false when the image is larger than the
[size ceilings](limits.md#size-ceilings), or when the file uses something this build
does not implement, such as an AVIF of SMPTE ST 2085 colour or a CMYKDIRECT JPEG XR, and
`unsupportedReason` names it. The Coil decoder uses this flag to decide which files to claim.

`isDecodable` stays true for a file that declares only supported features and is then truncated
or corrupt, so a decode can still fail after a clean probe. One case is different: WebP data that
ends before its first image chunk probes as not decodable, because until that chunk nothing says
which codec the image uses.

A damaged or incomplete JPEG is the other way round: it decodes, as it does in a browser. A file whose
first scan header is whole gives a picture. The blocks that are not in the file are mid-gray in a
baseline file, softer in a progressive one, and in drifting colours in a sequential file with arithmetic
coding. The blocks after a damaged byte may be wrong. A JPEG with restart markers finds its place again at
the next one.

`decodePartial` does the same for a damaged PNG, GIF, BMP, WebP or TIFF file, which `decode` refuses:

```kotlin
val part = ImageKodec.decodePartial(bytes)
show(part.bitmap)                                   // full size, transparent where nothing could be read
part.damage?.let { warn(it.message) }               // null for an undamaged file
part.readableRows                                   // how many rows are whole; isRowReadable(y) tells which
```

The rows of a cut file are its first ones, but the last ones in most BMP files, whose rows go up. An interlaced
PNG or GIF keeps the passes that are there. A lossy WebP loses up to 7 rows above the cut too, since the
missing blocks would change them. The rows of a PNG after a chunk with a wrong checksum are drawn, but not counted as
readable unless the checksum of all the pixel data is right. GIF, BMP, WebP and most kinds of TIFF have no checksum, so
a changed byte there can give wrong pixels without a report. A damaged TIFF loses pixels only in the strips and tiles that hold the
damage. The rows of a TIFF strip or tile whose checksum is wrong are drawn, but not counted as readable. Neither are those of a JPEG
strip that ends early. Of an animation it gives the first frame. It takes no
orientation or colour target: use `part.bitmap.oriented(...)` and `convertToSrgb`.

`probeOrNull` returns null where `probe` would throw.

## Decode a still

```kotlin
val bitmap = ImageKodec.decode(bytes)
val upright = ImageKodec.decode(bytes, applyOrientation = true)   // honor EXIF
val pixel = bitmap[10, 20]                                        // 0xAARRGGBB
```

A `KiteBitmap` holds non-premultiplied ARGB_8888 pixels in a plain `IntArray`. Non-premultiplied
means the red, green and blue channels hold the original color, not the color already multiplied
by the alpha value.

`probe` reports the orientation that a file declares as `info.orientation`: the EXIF tag of a JPEG,
PNG, WebP or TIFF, the rotation and mirror of an AVIF or HEIC, the header of a JPEG XL and the
Transformation tag of a JPEG XR. `decode` applies it only when you pass `applyOrientation = true`.

## What each format decodes

| Format | What decodes |
| --- | --- |
| PNG | color types 0/2/3/4/6, depths 1/2/4/8/16, all five filters, `tRNS` palette alpha and color-key, Adam7 interlace, and Apple's CgBI files that Xcode writes into iOS apps (raw deflate, BGR and premultiplied BGRA at 8 bits) |
| APNG | dispose none/background/previous, blend source/over, frame rects, loop count |
| JPEG | 8- and 12-bit DCT: baseline SOF0, extended sequential SOF1, progressive SOF2, arithmetic coding SOF9 and SOF10 with DAC conditioning, lossless SOF3 and SOF11 at 2 to 16 bits with every predictor and point transform, hierarchical SOF5 to SOF7 and SOF13 to SOF15 over any of them, restart intervals, sampling factors 1..4 (4:2:0, 4:2:2, 4:4:4, 4:1:1), gray, YCbCr, RGB, CMYK and YCCK |
| GIF | 87a and 89a, full LZW, interlace, all four disposal methods, per-frame delays, NETSCAPE and ANIMEXTS loop counts; also a screen without a size and LZW code size 1, which the specification rules out |
| BMP | header versions 12/16/40/52/56/64/108/124, depths 1/2/4/8/16/24/32, BI_RGB, RLE4, RLE8, BITFIELDS with arbitrary masks, top-down and bottom-up, and BI_JPEG and BI_PNG, whose embedded file decodes as itself; the RLE24 and Huffman 1D compressions of OS/2 2.x are not decoded |
| WebP | lossless VP8L and lossy VP8 with its ALPH opacity, still and animated, including frames that mix the two |
| TIFF | TIFF and BigTIFF, strips and tiles, raw/PackBits/LZW/Deflate/Zstandard/LZMA/CCITT G3 (1D/mixed 2D)/G4 with the uncompressed mode/JPEG (Technical Note 2 at 8 and 12 bits, YCbCr in one plane or separate ones, and old-style, in tiles of any layout and in separate planes), photometric 0/1/2/3/5/6 including subsampled YCbCr and CMYK, unsigned integers of 1 to 32 bits, signed integers, IEEE floats of 16, 24, 32 and 64 bits, predictors 2 and 3, both planar configurations (subsampled YCbCr in separate planes only as JPEG), every page |
| JPEG 2000 | JP2 and JPH containers and raw J2K codestream, all of Part 1: every code-block style, progression order changes (POC), packed packet headers (PPM and PPT) and regions of interest (RGN); HTJ2K (ITU-T T.814), the HT block coder's cleanup, SigProp and MagRef passes, alone or beside Part 1 tile-components; the sRGB, gray, sYCC, e-sYCC, CMYK, CMY and CIELab colour spaces |
| AVIF | still images and animated image sequences: every AV1 coding tool, intra and inter, with the loop filter, CDEF, superres, loop restoration and film grain, 8 to 12 bits in 4:0:0, 4:2:0, 4:2:2 and 4:4:4, every matrix but SMPTE ST 2085 (constant luminance and ICtCp as zimg converts them), alpha straight or premultiplied, grids, sample transforms, overlays, clean aperture, rotation and mirror |
| HEIC | with the `imagekodec-heic` module installed: intra, P and B HEVC pictures and image sequences of the Main, Main 10, Main Still Picture, format range extensions and screen content coding extensions profiles, 8 to 16 bits in 4:0:0, 4:2:0, 4:2:2 and 4:4:4, with deblocking, SAO, wavefront rows, tiles and dependent slices, and the HEIF structure of the AVIF row. Without the module, `probe` and `readMetadata` still read the container |
| JPEG XL | the bare codestream and the container, both coding modes: lossy VarDCT with every transform size, and Modular, lossless or lossy. Progressive passes, LF frames, patches, splines, noise, both smoothing filters, upsampling, samples of up to 16 bits and float samples, alpha straight or premultiplied, extra channels, spot colors, CMYK with its black channel and profile, recompressed JPEGs, layers with every blend mode, animations |
| JPEG XR | the container of T.832 Annex A and HD Photo's, lossless and lossy, spatial and frequency order, the three overlap modes, Y only, 4:2:0, 4:2:2 and 4:4:4, soft and hard tiles, planar and interleaved alpha, straight or premultiplied, in the gray, RGB and BGR pixel formats at 8 and 16 bits, 16-bit and 32-bit fixed point, half and float, the packed 5-5-5, 5-6-5 and 10-10-10 formats, 32bppRGBE, a mantissa a channel and a shared exponent, CMYK at 8 and 16 bits with or without alpha, and the N-channel formats of 3 to 8 channels |

Chroma subsampling, in the JPEG, AVIF and HEIC rows, means that the file stores color at a lower
resolution than brightness. ImageKodec upsamples it before it returns the pixels.

### WebP

Lossy WebP decodes to the pixels that libwebp's `dwebp` writes. Its VP8 decoder is a port of
libwebp's, and the chroma is upsampled as dwebp's default output does.

### AVIF

AVIF decodes with an AV1 decoder written from the AV1 specification, whose planes match dav1d's
sample for sample, film grain included. YUV converts to RGB with the matrix and range that the
`colr` box or the AV1 sequence header gives, with chroma upsampled bilinearly as libavif's own
float path does. The result matches libavif to within one level, and mostly exactly.

Rotation and mirroring are reported as `ImageInfo.orientation`, as EXIF orientation is for a
JPEG, and `applyOrientation` applies them. The clean aperture always crops. An image sequence
plays through `decodeAnimation` with the duration its track gives each frame and the loop count
its edit list gives, alpha track included. `decode` shows its first frame.

A tone-mapped image (`tmap`) shows its base image. `decodeGainMap` gives its gain map image and the
ISO 21496-1 metadata of its payload, and `auxiliaryImages` and `decodeAuxiliaryImage` reach the
alpha, depth and other auxiliary images of the primary image, for AVIF and HEIC alike; the
[HEIC page](heic.md#depth-maps-mattes-and-gain-maps) has an example.

### HEIC

HEIC decodes with an HEVC decoder written from ITU-T H.265, in the `imagekodec-heic` module, after
`ImageKodecHeic.install()`. Its planes match the MD5 picture hashes that the encoder stores, and
libde265's decode, sample for sample. The container goes through the same reader as AVIF, so
grids, alpha, the clean aperture, rotation, mirror and colour work as they do there. An item with
no `nclx` box takes its matrix and range from the video usability information of the stream. The
[HEIC page](heic.md) covers installing the module and what it decodes.

### JPEG XL

JPEG XL decodes with a port of the decoder of libjxl 0.11. A lossless file reads exactly as
libjxl's `djxl` reads it. A lossy file gives the 8-bit level nearest to djxl's own sample, and a
16-bit file stays within a few 65535ths of it. djxl dithers its 8-bit output and this decoder does
not, so the two can differ by one level there.

A lossy file is converted from XYB to the colour its header names. When the header gives only an ICC
profile, the picture is written in that profile, as libjxl writes it through a colour engine: through
the profile's B2A0 table, or the inverse of its colorants and curves, and `probe` reports the profile.
A header whose primaries or white point have no code point is described by an ICC profile made from
it, as libjxl makes one; with the PQ or HLG curve that profile holds the curve as a table, and a
conversion with `ColorTarget.Srgb` takes the curve with the header's own primaries and tone-maps it.

A CMYK file, its black in an extra channel, converts through its CMYK profile at the intent the
profile names, as libjxl applies the black through its colour engine. `probe` reports four colour
channels and the profile, and `ColorTarget.Srgb` converts at the intent it gives.

Layers are blended into one image. The orientation is reported as `ImageInfo.orientation`, and
`applyOrientation` applies it. An animation plays through `decodeAnimation` with the duration of
each frame and the loop count of the file, and `decode` shows its first frame. A recompressed JPEG
decodes to its pixels. The data that rebuilds the original JPEG file is passed over.

### JPEG XR

JPEG XR, which XPS documents and Windows photo tools write, decodes with a port of the decoder of
Microsoft's jxrlib. Every sample equals what jxrlib's `JxrDecApp` reads, lossy files included. The
fixed-point, half and float formats hold linear light (scRGB), and they convert to sRGB as jxrlib's
own converter does when it writes 8 bits, at 16 bits for `decode16`; their alpha stays linear.
Premultiplied color is divided by its alpha. The Transformation tag of the file is reported as
`ImageInfo.orientation`, and `applyOrientation` applies it.

CMYK (32bppCMYK, 64bppCMYK, 40bppCMYKAlpha and 80bppCMYKAlpha) decodes its YUVK codestream to
the ink `JxrDecApp -c 17` writes. Without a `colorTarget`, `decode` draws the ink as it draws a CMYK
TIFF, as libtiff's RGBA interface does: `tiff2rgba` of `JxrDecApp`'s TIFF gives the same pixels.
`JxrDecApp`'s own RGB of a CMYK file (`-c 9`) decodes into a buffer of the wrong size and is no
reference. A file that carries a CMYK profile converts its ink through it with
`ColorTarget.Srgb()`, as a CMYK TIFF or JPEG does, within a level of lcms2.

The N-channel formats of 3 to 8 channels, with planar alpha or none, decode to the samples
`JxrDecApp` writes. Their channels name no colour, so the picture follows T.832 Annex C: three
channels are sRGB, and of four or more the first four are CMYK, drawn and converted as above, and
the rest are dropped.

`decodeReduced` decodes the thumbnails of jxrlib, the samples `JxrDecApp -T` writes. At a half it
takes every second sample of the full transform, and at a quarter and an eighth every fourth or
eighth, the DC of a block from the second transform stage alone, so the first stage never runs
and a file in frequency order skips its highpass band. These are samples, not averages, so a
reduction can alias where a full decode averaged would not. A size whose sides jxrlib rounds
otherwise than `decodeReduced` promises, such as an eighth of an image 16 by 1, decodes in full and
averages. jxrlib's own thumbnail of a gray codestream in a BGR format is black, from a channel it
never wrote; `decodeReduced` gives the gray there. A CMYK or N-channel file decodes in full and
averages too.

## Pages of a TIFF

A TIFF can hold any number of pages. `decode` returns the first, `probe(bytes).pageCount` says how
many there are, and `decodePage` and `probePage` reach the others:

```kotlin
val pages = ImageKodec.probe(bytes).pageCount
val third = ImageKodec.decodePage(bytes, page = 2)
```

Pages are separate images with their own size and orientation, not animation frames. So
`frameCount` stays 1 and `decodeAnimation` returns the first page.

## Keep 16-bit samples

`decode` returns 8 bits a channel: the high byte of a deeper sample or, for AVIF and HEIC, the nearest
8-bit level. For a depth map,
a scientific or medical image or a graded photograph, `decode16` keeps the whole sample:

- every bit that a 16-bit PNG or TIFF stores
- every bit of a JPEG 2000 component up to 16 bits deep
- every bit of a 12-bit JPEG, or of a lossless JPEG of 9 to 16 bits, as medical images carry them
- an AVIF or HEIC of more than 8 bits, converted to RGB at 16 bits
- a JPEG XL sample of up to 16 bits (a deeper sample or a float sample is rounded to 16 bits)
- a JPEG XR sample of 16 bits, and a fixed-point, half or float sample converted to sRGB at 16 bits

The samples come in the channels that the file has once a palette is looked up: gray, gray and
alpha, RGB or RGBA.

```kotlin
val wide = ImageKodec.decode16(bytes)
wide.channels                  // 1 for a gray depth map, which stays 2 bytes a pixel
wide[x, y, 0]                  // 0..65535
wide.toBitmap()                // 8 bits a channel: exactly what decode returns
```

Narrower samples replicate up, so an 8-bit value `v` becomes `v * 257` and a 12-bit one
`v shl 4 or (v shr 8)`. Every other format decodes as `decode` does and widens the same way.

## Read a JPEG's stored samples

Some callers know better than the decoder what the samples of a JPEG mean. The CMYK images of a PDF
are the usual case, because the PDF says whether the samples are inverted and whether they hold
YCCK. `decodeJpegComponents` stops before the color conversion and returns every component as the
file stores it:

```kotlin
val c = ImageKodec.decodeJpegComponents(bytes, reduction = 2)
c.componentCount   // 1, 3 or 4
c.adobeTransform   // 0, 1 or 2 from the Adobe marker, -1 without one
c[x, y, 3]         // the K sample of a CMYK pixel, 0..255
```

It runs the same decode and upsampling as `decodeReduced`, at about the same cost. The color
conversion of the decoder, applied to these samples, gives exactly the pixels that `decodeReduced`
returns. `decodeJpxComponents` does the same for a JPEG 2000 image.

## Format sniffing

`ImageFormat.sniff` (and `ImageKodec.detect`) recognize every format of the
[table](#what-each-format-decodes) from the magic bytes alone; an APNG is a `PNG`. A feature inside a format
can still be unsupported. `probe` is the call that reports that, through `isDecodable`.

## JBIG2 and CCITT fax

`Jbig2Decoder` and `CcittFax` are public as well. Neither format carries magic bytes or dimensions
of its own, so both take their parameters explicitly and both return packed 1-bit rows instead of
going through `decode`. A PDF reader is the usual caller. `encodeCcitt`, `CcittFax.encode` and
`encodeJbig2` write the same data ([Writing images](encoding.md#fax-and-jbig2-data-for-pdf-and-tiff)).

`Jbig2Decoder` reads generic, refinement, text and halftone regions, pattern dictionaries, custom
Huffman tables, and symbol dictionaries arithmetic or Huffman coded. A dictionary may
refine its symbols and aggregate several instances into one (T.88 6.5.8.2), and may start from the
coding contexts that an earlier one kept (7.4.2.2). An immediate generic region may leave its length
unknown and end with a row count (7.2.7). A generic region may use the extended template of T.88
Amendment 2. `CcittFax` reads Group 3 and Group 4 data, the uncompressed mode of T.4 4.2.3 included.
From damaged data `CcittFax.decode` gives the rows it can read: Group 4 data those above the damage,
and Group 3 data with EOL codes also the rows after the next one. `CcittFax.decodeStrict` throws instead.
