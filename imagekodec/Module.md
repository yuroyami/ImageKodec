# Module imagekodec

Image decoding and encoding in common Kotlin, with no platform image APIs underneath.

It decodes and encodes PNG and APNG, JPEG, GIF, BMP, TIFF, WebP, JPEG 2000, AVIF, JPEG XL and JPEG XR,
and HEIC once the `imagekodec-heic` module is installed. The
[table of formats](https://github.com/yuroyami/ImageKodec#formats) says what of each. Every format comes
back as non-premultiplied ARGB_8888 in a plain `IntArray`, and `probe` reads a header without
allocating a pixel buffer. The module depends on `kotlin-stdlib` and ArchiveKodec alone.
