# Swift and Java

## From Java

The functions of `ImageKodec` are static, and each default value has a short form:

```java
KiteBitmap bitmap = ImageKodec.decode(data);
byte[] jpeg = ImageKodec.encodeJpeg(bitmap, 85);
JpegEncodeOptions.Builder options = new JpegEncodeOptions.Builder();
options.setQuality(80);
options.setProgressive(true);
byte[] progressive = ImageKodec.encodeJpeg(bitmap, options.build());
```

`ImageDecodeException` is a checked exception, so the compiler asks for a `catch` or a `throws` around a decode.

## From Swift

`ImageKodec` is the object `ImageKodec.shared`. Swift sees no Kotlin default value, so a call names every
argument, except where a short form exists, such as `decode(data:)`, `decodeScaled(data:maxWidth:maxHeight:)`
and `encodePng(bitmap:)`. A Kotlin exception arrives as an `NSError`:

```swift
let bitmap = try ImageKodec.shared.decode(data: bytes)
let options = try JpegEncodeOptions { $0.quality = 80 }
let jpeg = try ImageKodec.shared.encodeJpeg(
    bitmap: bitmap, options: options, metadata: ImageMetadata(), cancellationCheck: nil)
```

## Stop a call from Swift

Do not throw from a `cancellationCheck` in Swift: its closure cannot carry an error. Pass a
`CancellationSignal` instead. The call asks it before the work starts and then every few rows or blocks:

```swift
import ImageKodec
import os

final class Cancellation: CancellationSignal {
    private let flag = OSAllocatedUnfairLock(initialState: false)
    func cancel() { flag.withLock { $0 = true } }
    func isCancelled() -> Bool { flag.withLock { $0 } }
}

let cancellation = Cancellation()
do {
    let png = try ImageKodec.shared.encodePng(bitmap: bitmap, cancellationSignal: cancellation)
} catch let error as NSError where error.kotlinException is ImageCancelledException {
    // Another thread called cancellation.cancel().
}
```

The flag needs a lock, because one thread sets it while another one works. `OSAllocatedUnfairLock` needs
iOS 16 or macOS 13; use an `NSLock` before them.
