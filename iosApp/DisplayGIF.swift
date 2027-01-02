import Foundation
import ImageIO
import UniformTypeIdentifiers

/// Decode on demand. The viewer retains the poster, current frame and one upcoming frame.
actor DisplayDecoder {
    struct Frame {
        let index: Int
        let image: CGImage
        let delay: Duration
    }

    private let source: CGImageSource
    nonisolated let frameCount: Int

    init(_ data: Data) throws {
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithData(data as CFData, options),
              CGImageSourceGetCount(source) > 0 else { throw PassIssue("无法读取这张图片。") }
        self.source = source
        let gif = CGImageSourceGetType(source) as String? == UTType.gif.identifier
        frameCount = gif ? CGImageSourceGetCount(source) : 1
        if frameCount > 1 {
            // ImageIO may need a full GIF canvas for frame disposal, even for downsampled output.
            // Global ImageIO properties don't reliably include dimensions. Read the GIF logical screen descriptor.
            guard data.count >= 10 else { throw PassIssue("GIF 文件不完整。") }
            let width = data.leValue(6, 2), height = data.leValue(8, 2)
            guard width > 0, height > 0, width * height <= 16_777_216 else {
                throw PassIssue("GIF 画布过大，无法预览。")
            }
        }
    }

    func frame(at index: Int) throws -> Frame {
        try Task.checkCancellation()
        guard (0..<frameCount).contains(index) else { throw PassIssue("GIF 帧序号无效。") }
        return try autoreleasepool {
            guard let image = CGImageSourceCreateThumbnailAtIndex(source, index, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: frameCount > 1 ? 2048 : 4096,
                kCGImageSourceShouldCacheImmediately: true
            ] as CFDictionary) else { throw PassIssue("无法读取这张图片。") }
            defer { CGImageSourceRemoveCacheAtIndex(source, index) }
            var seconds = 0.1
            if frameCount > 1,
               let info = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any],
               let gif = info[kCGImagePropertyGIFDictionary] as? [CFString: Any],
               let delay = (gif[kCGImagePropertyGIFUnclampedDelayTime] ?? gif[kCGImagePropertyGIFDelayTime]) as? Double,
               delay.isFinite, delay >= 0.02 {
                seconds = delay
            }
            return Frame(index: index, image: image, delay: .seconds(seconds))
        }
    }
}
