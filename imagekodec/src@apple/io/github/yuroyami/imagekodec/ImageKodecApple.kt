package io.github.yuroyami.imagekodec

/**
 * Stops a decode or an encode from Swift and Objective-C, whose closures cannot throw a Kotlin exception (#238). The
 * functions here that take one ask it where the others run their `cancellationCheck`: before they start, and then every
 * few rows or blocks. When it answers true, the call ends with an [ImageCancelledException], which Swift catches as an
 * `NSError`.
 *
 * ```swift
 * final class Cancellation: CancellationSignal {
 *     private let flag = OSAllocatedUnfairLock(initialState: false)
 *     func cancel() { flag.withLock { $0 = true } }
 *     func isCancelled() -> Bool { flag.withLock { $0 } }
 * }
 * ```
 *
 * The call asks from the thread that it works on, or from those of a [TileRunner], so an answer that another
 * thread changes needs a lock or an atomic. In Kotlin, throw from the `cancellationCheck` instead.
 */
public fun interface CancellationSignal {
    /** Whether the work should stop. It is asked often, so it has to be quick. */
    public fun isCancelled(): Boolean
}

/** Thrown out of a call whose [CancellationSignal] said to stop. It is no [ImageDecodeException]: the file may be fine. */
public class ImageCancelledException internal constructor() : Exception("cancelled by its CancellationSignal")

private fun CancellationSignal.asCheck(): () -> Unit = { if (isCancelled()) throw ImageCancelledException() }

// Swift sees no default values, so the calls with the common arguments are functions of their own.

/**
 * [data] decoded as it is stored: no orientation applied, no colour converted.
 *
 * @throws ImageDecodeException as the form with every argument does
 */
@Throws(ImageDecodeException::class)
public fun ImageKodec.decode(data: ByteArray): KiteBitmap = decode(data, cancellationCheck = null)

/**
 * [data] scaled to fit [maxWidth] by [maxHeight], with no orientation applied and no colour converted.
 *
 * @throws ImageDecodeException as the form with every argument does
 * @throws IllegalArgumentException if a side of the box is less than 1
 */
@Throws(ImageDecodeException::class, IllegalArgumentException::class)
public fun ImageKodec.decodeScaled(data: ByteArray, maxWidth: Int, maxHeight: Int): KiteBitmap =
    decodeScaled(data, maxWidth, maxHeight, cancellationCheck = null)

// The calls of 0.5.0 that have a cancellationCheck since. Without these, Swift code would have to pass nil to them.

/** [ImageKodec.convertToSrgb] without a check. */
public fun ImageKodec.convertToSrgb(bitmap: KiteBitmap, profile: ColorProfile, intent: RenderingIntent): KiteBitmap =
    convertToSrgb(bitmap = bitmap, profile = profile, intent = intent, cancellationCheck = null)

/** [ImageKodec.convertToSrgb] without a check. */
public fun ImageKodec.convertToSrgb(
    bitmap: KiteBitmap16,
    profile: ColorProfile,
    intent: RenderingIntent,
): KiteBitmap16 =
    convertToSrgb(bitmap = bitmap, profile = profile, intent = intent, cancellationCheck = null)

/** [ImageKodec.convertCmykToSrgb] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.convertCmykToSrgb(
    width: Int,
    height: Int,
    ink: ByteArray,
    profile: ColorProfile,
    intent: RenderingIntent,
): KiteBitmap? =
    convertCmykToSrgb(
        width = width,
        height = height,
        ink = ink,
        profile = profile,
        intent = intent,
        cancellationCheck = null,
    )

/** [ImageKodec.convertCmykToSrgb] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.convertCmykToSrgb(
    width: Int,
    height: Int,
    ink: ShortArray,
    profile: ColorProfile,
    intent: RenderingIntent,
): KiteBitmap16? =
    convertCmykToSrgb(
        width = width,
        height = height,
        ink = ink,
        profile = profile,
        intent = intent,
        cancellationCheck = null,
    )

/** [ImageKodec.encodePng] without a check. */
public fun ImageKodec.encodePng(bitmap: KiteBitmap): ByteArray =
    encodePng(bitmap = bitmap, cancellationCheck = null)

/** [ImageKodec.encodePng] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodePng(animation: KiteAnimation): ByteArray =
    encodePng(animation = animation, cancellationCheck = null)

/** [ImageKodec.encodeTiff] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeTiff(bitmap: KiteBitmap): ByteArray =
    encodeTiff(bitmap = bitmap, cancellationCheck = null)

/** [ImageKodec.encodeTiff] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeTiff(pages: List<KiteBitmap>): ByteArray =
    encodeTiff(pages = pages, cancellationCheck = null)

/** [ImageKodec.encodeTiff16] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeTiff16(bitmap: KiteBitmap16): ByteArray =
    encodeTiff16(bitmap = bitmap, cancellationCheck = null)

/** [ImageKodec.encodeTiff16] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeTiff16(pages: List<KiteBitmap16>): ByteArray =
    encodeTiff16(pages = pages, cancellationCheck = null)

/** [ImageKodec.encodeWebp] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeWebp(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeWebp(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeJpeg] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJpeg(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeJpeg] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJpeg(bitmap: KiteBitmap, quality: Int, metadata: ImageMetadata): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, metadata = metadata, cancellationCheck = null)

/** [ImageKodec.encodeJpeg] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJpeg(bitmap: KiteBitmap, quality: Int, encoder: JpegEncoderKind): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, encoder = encoder, cancellationCheck = null)

/** [ImageKodec.encodeJpeg] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    quality: Int,
    metadata: ImageMetadata,
    encoder: JpegEncoderKind,
): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, metadata = metadata, encoder = encoder, cancellationCheck = null)

/** [ImageKodec.repackJpeg] without a check. */
public fun ImageKodec.repackJpeg(bytes: ByteArray, progressive: Boolean): ByteArray =
    repackJpeg(bytes = bytes, progressive = progressive, cancellationCheck = null)

/** [ImageKodec.ssimulacra2] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.ssimulacra2(reference: KiteBitmap, distorted: KiteBitmap): Double =
    ssimulacra2(reference = reference, distorted = distorted, cancellationCheck = null)

/** [ImageKodec.encodePng] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodePng(bitmap: KiteBitmap, metadata: ImageMetadata): ByteArray =
    encodePng(bitmap = bitmap, metadata = metadata, cancellationCheck = null)

/** [ImageKodec.encodeHeic] without a check. */
@Throws(IllegalArgumentException::class, UnsupportedImageException::class)
public fun ImageKodec.encodeHeic(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeHeic(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeAvif] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeAvif(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeAvif(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeJxr] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJxr(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeJxr(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.motionPhoto] without a check. */
public fun ImageKodec.motionPhoto(data: ByteArray): MotionPhotoInfo? =
    motionPhoto(data = data, cancellationCheck = null)

/** [ImageKodec.removeMotion] without a check. */
@Throws(ImageDecodeException::class)
public fun ImageKodec.removeMotion(data: ByteArray): ByteArray =
    removeMotion(data = data, cancellationCheck = null)

/** [ImageKodec.encodeBmp] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeBmp(bitmap: KiteBitmap): ByteArray =
    encodeBmp(bitmap = bitmap, cancellationCheck = null)

/** [ImageKodec.encodeBmp] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeBmp(bitmap: KiteBitmap, options: BmpEncodeOptions): ByteArray =
    encodeBmp(bitmap = bitmap, options = options, cancellationCheck = null)

/** [ImageKodec.encodeBmp] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeBmp(bitmap: KiteBitmap, options: BmpEncodeOptions, metadata: ImageMetadata): ByteArray =
    encodeBmp(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = null)

/** [ImageKodec.encodeJp2] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJp2(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeJp2(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeJxl] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeJxl(bitmap: KiteBitmap, quality: Int): ByteArray =
    encodeJxl(bitmap = bitmap, quality = quality, cancellationCheck = null)

/** [ImageKodec.encodeCcitt] without a check. */
@Throws(IllegalArgumentException::class)
public fun ImageKodec.encodeCcitt(bitmap: KiteBitmap): ByteArray =
    encodeCcitt(bitmap = bitmap, cancellationCheck = null)

/** [ImageKodec.encodeJbig2] without a check. */
public fun ImageKodec.encodeJbig2(bitmap: KiteBitmap): ByteArray =
    encodeJbig2(bitmap = bitmap, cancellationCheck = null)

// Every call that has a cancellationCheck, with a signal in its place.

/** [ImageKodec.decode] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, ImageCancelledException::class)
public fun ImageKodec.decode(
    data: ByteArray,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decode(
        data = data,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodePartial] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, ImageCancelledException::class)
public fun ImageKodec.decodePartial(data: ByteArray, cancellationSignal: CancellationSignal): PartialImage =
    decodePartial(data = data, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.decodeThumbnail] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeThumbnail(
    data: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap? =
    decodeThumbnail(
        data = data,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeAuxiliaryImage] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeAuxiliaryImage(
    data: ByteArray,
    index: Int,
    cancellationSignal: CancellationSignal,
): KiteBitmap16 =
    decodeAuxiliaryImage(data = data, index = index, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.decodeGainMap] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, ImageCancelledException::class)
public fun ImageKodec.decodeGainMap(data: ByteArray, cancellationSignal: CancellationSignal): HeifGainMap? =
    decodeGainMap(data = data, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.decodePage] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodePage(
    data: ByteArray,
    page: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decodePage(
        data = data,
        page = page,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decode16] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decode16(
    data: ByteArray,
    page: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap16 =
    decode16(
        data = data,
        page = page,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeReduced] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeReduced(
    data: ByteArray,
    reduction: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decodeReduced(
        data = data,
        reduction = reduction,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeScaled] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeScaled(
    data: ByteArray,
    maxWidth: Int,
    maxHeight: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decodeScaled(
        data = data,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeDownscaledTo] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeDownscaledTo(
    data: ByteArray,
    width: Int,
    height: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decodeDownscaledTo(
        data = data,
        width = width,
        height = height,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeRegion] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeRegion(
    data: ByteArray,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    applyOrientation: Boolean,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    decodeRegion(
        data = data,
        x = x,
        y = y,
        width = width,
        height = height,
        applyOrientation = applyOrientation,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeJpegComponents] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeJpegComponents(
    data: ByteArray,
    reduction: Int,
    cancellationSignal: CancellationSignal,
): JpegComponents =
    decodeJpegComponents(data = data, reduction = reduction, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.decodeJpxComponents] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeJpxComponents(
    data: ByteArray,
    reduction: Int,
    cancellationSignal: CancellationSignal,
): JpxComponents =
    decodeJpxComponents(data = data, reduction = reduction, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.convertToSrgb] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.convertToSrgb(
    bitmap: KiteBitmap,
    profile: ColorProfile,
    intent: RenderingIntent,
    cancellationSignal: CancellationSignal,
): KiteBitmap =
    convertToSrgb(bitmap = bitmap, profile = profile, intent = intent, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.convertToSrgb] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.convertToSrgb(
    bitmap: KiteBitmap16,
    profile: ColorProfile,
    intent: RenderingIntent,
    cancellationSignal: CancellationSignal,
): KiteBitmap16 =
    convertToSrgb(bitmap = bitmap, profile = profile, intent = intent, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.convertCmykToSrgb] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.convertCmykToSrgb(
    width: Int,
    height: Int,
    ink: ByteArray,
    profile: ColorProfile,
    intent: RenderingIntent,
    cancellationSignal: CancellationSignal,
): KiteBitmap? =
    convertCmykToSrgb(
        width = width,
        height = height,
        ink = ink,
        profile = profile,
        intent = intent,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.convertCmykToSrgb] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.convertCmykToSrgb(
    width: Int,
    height: Int,
    ink: ShortArray,
    profile: ColorProfile,
    intent: RenderingIntent,
    cancellationSignal: CancellationSignal,
): KiteBitmap16? =
    convertCmykToSrgb(
        width = width,
        height = height,
        ink = ink,
        profile = profile,
        intent = intent,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodePng] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.encodePng(bitmap: KiteBitmap, cancellationSignal: CancellationSignal): ByteArray =
    encodePng(bitmap = bitmap, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodePng] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodePng(animation: KiteAnimation, cancellationSignal: CancellationSignal): ByteArray =
    encodePng(animation = animation, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodePng] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodePng(
    bitmap: KiteBitmap,
    options: PngEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodePng(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodePng16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodePng16(
    bitmap: KiteBitmap16,
    options: PngEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodePng16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodePng] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodePng(
    animation: KiteAnimation,
    options: PngEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodePng(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeTiff] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff(bitmap: KiteBitmap, cancellationSignal: CancellationSignal): ByteArray =
    encodeTiff(bitmap = bitmap, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeTiff] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff(pages: List<KiteBitmap>, cancellationSignal: CancellationSignal): ByteArray =
    encodeTiff(pages = pages, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeTiff16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff16(bitmap: KiteBitmap16, cancellationSignal: CancellationSignal): ByteArray =
    encodeTiff16(bitmap = bitmap, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeTiff16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff16(pages: List<KiteBitmap16>, cancellationSignal: CancellationSignal): ByteArray =
    encodeTiff16(pages = pages, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeTiff] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff(
    bitmap: KiteBitmap,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiff(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeTiff] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff(
    pages: List<KiteBitmap>,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiff(pages = pages, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeTiff16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff16(
    bitmap: KiteBitmap16,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiff16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeTiff16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiff16(
    pages: List<KiteBitmap16>,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiff16(
        pages = pages,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeTiffCmyk] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiffCmyk(
    width: Int,
    height: Int,
    ink: ByteArray,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiffCmyk(
        width = width,
        height = height,
        ink = ink,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeTiffCmyk] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeTiffCmyk(
    width: Int,
    height: Int,
    ink: ShortArray,
    options: TiffEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeTiffCmyk(
        width = width,
        height = height,
        ink = ink,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeWebpLossless] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeWebpLossless(
    bitmap: KiteBitmap,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeWebpLossless(bitmap = bitmap, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeWebp] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeWebp(
    bitmap: KiteBitmap,
    quality: Int,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeWebp(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeWebp] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeWebp(
    bitmap: KiteBitmap,
    options: WebpEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeWebp(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeWebp] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeWebp(
    animation: KiteAnimation,
    options: WebpEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeWebp(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJpeg] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    quality: Int,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJpeg] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    quality: Int,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg(
        bitmap = bitmap,
        quality = quality,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJpeg] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    quality: Int,
    encoder: JpegEncoderKind,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg(bitmap = bitmap, quality = quality, encoder = encoder, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJpeg] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    quality: Int,
    metadata: ImageMetadata,
    encoder: JpegEncoderKind,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg(
        bitmap = bitmap,
        quality = quality,
        metadata = metadata,
        encoder = encoder,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJpeg] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg(
    bitmap: KiteBitmap,
    options: JpegEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJpeg16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJpeg16(
    bitmap: KiteBitmap16,
    options: JpegEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJpeg16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.repackJpeg] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.repackJpeg(
    bytes: ByteArray,
    progressive: Boolean,
    cancellationSignal: CancellationSignal,
): ByteArray =
    repackJpeg(bytes = bytes, progressive = progressive, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.ssimulacra2] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.ssimulacra2(
    reference: KiteBitmap,
    distorted: KiteBitmap,
    cancellationSignal: CancellationSignal,
): Double =
    ssimulacra2(reference = reference, distorted = distorted, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodePng] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodePng(
    bitmap: KiteBitmap,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodePng(bitmap = bitmap, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeHeic] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, UnsupportedImageException::class, ImageCancelledException::class)
public fun ImageKodec.encodeHeic(
    bitmap: KiteBitmap,
    quality: Int,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeHeic(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeHeic] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, UnsupportedImageException::class, ImageCancelledException::class)
public fun ImageKodec.encodeHeic(
    bitmap: KiteBitmap,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeHeic(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeHeic16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, UnsupportedImageException::class, ImageCancelledException::class)
public fun ImageKodec.encodeHeic16(
    bitmap: KiteBitmap16,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeHeic16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeAvif] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeAvif(
    bitmap: KiteBitmap,
    quality: Int,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeAvif(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeAvif] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeAvif(
    bitmap: KiteBitmap,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeAvif(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeAvif] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeAvif(
    animation: KiteAnimation,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeAvif(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeHeic] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, UnsupportedImageException::class, ImageCancelledException::class)
public fun ImageKodec.encodeHeic(
    animation: KiteAnimation,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeHeic(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeAvif16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeAvif16(
    bitmap: KiteBitmap16,
    options: HeifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeAvif16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJxr] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxr(bitmap: KiteBitmap, quality: Int, cancellationSignal: CancellationSignal): ByteArray =
    encodeJxr(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJxr] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxr(
    bitmap: KiteBitmap,
    options: JxrEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxr(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJxr16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxr16(
    bitmap: KiteBitmap16,
    options: JxrEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxr16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJxrCmyk] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxrCmyk(
    width: Int,
    height: Int,
    ink: ByteArray,
    options: JxrEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxrCmyk(
        width = width,
        height = height,
        ink = ink,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJxrCmyk] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxrCmyk(
    width: Int,
    height: Int,
    ink: ShortArray,
    options: JxrEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxrCmyk(
        width = width,
        height = height,
        ink = ink,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.motionPhoto] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.motionPhoto(data: ByteArray, cancellationSignal: CancellationSignal): MotionPhotoInfo? =
    motionPhoto(data = data, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.removeMotion] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, ImageCancelledException::class)
public fun ImageKodec.removeMotion(data: ByteArray, cancellationSignal: CancellationSignal): ByteArray =
    removeMotion(data = data, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeBmp] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeBmp(
    bitmap: KiteBitmap,
    options: BmpEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeBmp(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeGif] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeGif(
    bitmap: KiteBitmap,
    options: GifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeGif(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeGif] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeGif(
    animation: KiteAnimation,
    options: GifEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeGif(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJp2] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJp2(bitmap: KiteBitmap, quality: Int, cancellationSignal: CancellationSignal): ByteArray =
    encodeJp2(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJp2] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJp2(
    bitmap: KiteBitmap,
    options: Jp2EncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJp2(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJp2_16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJp2_16(
    bitmap: KiteBitmap16,
    options: Jp2EncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJp2_16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJxl] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxl(bitmap: KiteBitmap, quality: Int, cancellationSignal: CancellationSignal): ByteArray =
    encodeJxl(bitmap = bitmap, quality = quality, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJxl] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxl(
    bitmap: KiteBitmap,
    options: JxlEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxl(bitmap = bitmap, options = options, metadata = metadata, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJxl16] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxl16(
    bitmap: KiteBitmap16,
    options: JxlEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxl16(
        bitmap = bitmap,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeJxl] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeJxl(
    animation: KiteAnimation,
    options: JxlEncodeOptions,
    metadata: ImageMetadata,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJxl(
        animation = animation,
        options = options,
        metadata = metadata,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.encodeCcitt] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeCcitt(bitmap: KiteBitmap, cancellationSignal: CancellationSignal): ByteArray =
    encodeCcitt(bitmap = bitmap, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeCcitt] that [cancellationSignal] can stop. */
@Throws(IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.encodeCcitt(
    bitmap: KiteBitmap,
    options: CcittEncodeOptions,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeCcitt(bitmap = bitmap, options = options, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJbig2] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.encodeJbig2(bitmap: KiteBitmap, cancellationSignal: CancellationSignal): ByteArray =
    encodeJbig2(bitmap = bitmap, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.encodeJbig2] that [cancellationSignal] can stop. */
@Throws(ImageCancelledException::class)
public fun ImageKodec.encodeJbig2(
    bitmap: KiteBitmap,
    options: Jbig2EncodeOptions,
    cancellationSignal: CancellationSignal,
): ByteArray =
    encodeJbig2(bitmap = bitmap, options = options, cancellationCheck = cancellationSignal.asCheck())

/** [ImageKodec.decodeAnimation] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeAnimation(
    data: ByteArray,
    applyOrientation: Boolean,
    maxFrames: Int,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteAnimation =
    decodeAnimation(
        data = data,
        applyOrientation = applyOrientation,
        maxFrames = maxFrames,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeAnimationDownscaledTo] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeAnimationDownscaledTo(
    data: ByteArray,
    width: Int,
    height: Int,
    applyOrientation: Boolean,
    maxFrames: Int,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
): KiteAnimation =
    decodeAnimationDownscaledTo(
        data = data,
        width = width,
        height = height,
        applyOrientation = applyOrientation,
        maxFrames = maxFrames,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
    )

/** [ImageKodec.decodeAnimationFrames] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeAnimationFrames(
    data: ByteArray,
    applyOrientation: Boolean,
    maxFrames: Int,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
    onFrame: (KiteFrame) -> Unit,
): KiteAnimationTiming =
    decodeAnimationFrames(
        data = data,
        applyOrientation = applyOrientation,
        maxFrames = maxFrames,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
        onFrame = onFrame,
    )

/** [ImageKodec.decodeAnimationFrames] that [cancellationSignal] can stop. */
@Throws(ImageDecodeException::class, IllegalArgumentException::class, ImageCancelledException::class)
public fun ImageKodec.decodeAnimationFrames(
    data: ByteArray,
    width: Int,
    height: Int,
    applyOrientation: Boolean,
    maxFrames: Int,
    colorTarget: ColorTarget,
    cancellationSignal: CancellationSignal,
    onFrame: (KiteFrame) -> Unit,
): KiteAnimationTiming =
    decodeAnimationFrames(
        data = data,
        width = width,
        height = height,
        applyOrientation = applyOrientation,
        maxFrames = maxFrames,
        colorTarget = colorTarget,
        cancellationCheck = cancellationSignal.asCheck(),
        onFrame = onFrame,
    )
