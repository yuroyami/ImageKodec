import Foundation
import ImageKodec

var caught = 0
func expectsError(_ name: String, _ body: () throws -> Void) {
    do {
        try body()
        fatalError("\(name) accepted an invalid argument")
    } catch let error as NSError {
        caught += 1
        print("\(name): caught NSError \(error.domain)")
    }
}

expectsError("bitmap constructor") {
    _ = try KiteBitmap(width: 0, height: 1, argb: KotlinIntArray(size: 0))
}
expectsError("animation constructor") {
    _ = try KiteAnimation(width: 1, height: 1, frames: [], loopCount: 1)
}
let bitmap = try KiteBitmap(width: 1, height: 1, argb: KotlinIntArray(size: 1))
let frame = KiteFrame(bitmap: bitmap, delayMillis: 100, delayRawCentiseconds: 10)
let animation = try KiteAnimation(width: 1, height: 1, frames: [frame], loopCount: 1)
expectsError("negative animation play count") {
    _ = try KiteAnimation(width: 1, height: 1, frames: [frame], loopCount: -1)
}
expectsError("animation frame of another size") {
    _ = try KiteAnimation(width: 2, height: 1, frames: [frame], loopCount: 1)
}
let largeCount = try KiteAnimation(width: 1, height: 1, frames: [frame], loopCount: 4294967295)
precondition(largeCount.loopCount == 4294967295)
let wideBitmap = try KiteBitmap(width: 3, height: 2, argb: KotlinIntArray(size: 6))
let exactBitmap = try wideBitmap.downscaledTo(targetWidth: 2, targetHeight: 1)
precondition(exactBitmap.width == 2 && exactBitmap.height == 1)
let wideFrame = KiteFrame(bitmap: wideBitmap, delayMillis: 250, delayRawCentiseconds: 25)
let wideAnimation = try KiteAnimation(width: 3, height: 2, frames: [wideFrame], loopCount: 4294967295)
let exactAnimation = try wideAnimation.downscaledTo(targetWidth: 2, targetHeight: 1)
precondition(exactAnimation.width == 2 && exactAnimation.height == 1)
precondition(exactAnimation.loopCount == 4294967295)
expectsError("bitmap indexing") { _ = try bitmap.get(x: 1, y: 0) }
expectsError("bitmap crop") { _ = try bitmap.cropped(x: 0, y: 0, width: 2, height: 1) }
expectsError("animation crop") { _ = try animation.cropped(x: 0, y: 0, width: 2, height: 1) }
expectsError("bitmap scale") { _ = try bitmap.scaled(maxWidth: 0, maxHeight: 1) }
expectsError("animation scale") { _ = try animation.scaled(maxWidth: 0, maxHeight: 1) }
expectsError("bitmap exact downscale") { _ = try bitmap.downscaledTo(targetWidth: 2, targetHeight: 1) }
expectsError("animation exact downscale") { _ = try animation.downscaledTo(targetWidth: 0, targetHeight: 1) }
expectsError("gain map constructor") { _ = try GainMap(jpeg: KotlinByteArray(size: 10), primaryIso: nil) }
let jpegOptions = try JpegEncodeOptions { $0.quality = 80 }
precondition(jpegOptions.quality == 80)
expectsError("options builder") { _ = try JpegEncodeOptions { $0.quality = 101 } }
precondition(caught == 13)
print("All thirteen argument failures were recovered in Swift; the large play count is exact")

// The short calls, and a signal in place of a closure, which cannot throw a Kotlin exception (#238).
final class CancelAfter: CancellationSignal {
    private let polls: Int
    private(set) var asked = 0
    init(polls: Int) { self.polls = polls }
    func isCancelled() -> Bool {
        asked += 1
        return asked > polls
    }
}

let kodec = ImageKodec.shared
let photo = try KiteBitmap(width: 256, height: 1024, argb: KotlinIntArray(size: 256 * 1024) { KotlinInt(int: Int32($0.intValue * 1000) | -16777216) })
let png = kodec.encodePng(bitmap: photo)
let short = try kodec.decode(data: png)
precondition(short.width == 256 && short.height == 1024)
let (decodedPixel, sourcePixel) = (try short.get(x: 5, y: 700), try photo.get(x: 5, y: 700))
precondition(decodedPixel == sourcePixel)
let scaled = try kodec.decodeScaled(data: png, maxWidth: 64, maxHeight: 64)
precondition(scaled.width == 16 && scaled.height == 64)
let jpeg = try kodec.encodeJpeg(bitmap: photo, options: jpegOptions, metadata: ImageMetadata(), cancellationSignal: CancelAfter(polls: .max))

func expectsCancel(_ name: String, _ body: (CancelAfter) throws -> Void) {
    // The first question comes before any work, so the second one proves that running work stops.
    let signal = CancelAfter(polls: 1)
    do {
        try body(signal)
        fatalError("\(name) ran to its end")
    } catch let error as NSError {
        precondition(error.kotlinException is ImageCancelledException, "\(name): \(error)")
        precondition(signal.asked == 2, "\(name) asked \(signal.asked) times")
        print("\(name): cancelled, \(error.localizedDescription)")
    }
}

expectsCancel("PNG decode") {
    _ = try kodec.decode(data: png, applyOrientation: false, colorTarget: ColorTarget.Source.shared, cancellationSignal: $0)
}
expectsCancel("JPEG decode") {
    _ = try kodec.decode(data: jpeg, applyOrientation: true, colorTarget: ColorTarget.Source.shared, cancellationSignal: $0)
}
expectsCancel("PNG region") {
    _ = try kodec.decodeRegion(
        data: png, x: 1, y: 900, width: 64, height: 64, applyOrientation: false, colorTarget: ColorTarget.Source.shared, cancellationSignal: $0)
}
expectsCancel("JPEG encode") { _ = try kodec.encodeJpeg(bitmap: photo, quality: 80, cancellationSignal: $0) }
expectsCancel("AVIF encode") { _ = try kodec.encodeAvif(bitmap: photo, quality: 50, cancellationSignal: $0) }
print("Five running calls were cancelled from Swift")
