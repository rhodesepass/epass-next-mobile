import Foundation
import ImageIO
import UniformTypeIdentifiers

/// EFS operation 13 names the JPEG after the SHA-256 of the *original*.
struct DisplayCacheKey: Hashable {
    let digest: String
    fileprivate let filename: String

    init?(owner: String, digest: String) {
        guard !owner.isEmpty, digest.utf8.count == 64,
              digest.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else { return nil }
        self.digest = digest
        filename = Data(owner.utf8).passDigest + "-" + digest
    }

    init?(owner: String, artifact: String) {
        let prefix = "/run/epass-operators/dispimg-v1-"
        guard artifact.hasPrefix(prefix), artifact.hasSuffix(".jpg") else { return nil }
        self.init(owner: owner, digest: String(artifact.dropFirst(prefix.count).dropLast(4)))
    }
}

/// The device owns the list. Cache only content-addressed bytes, never a name → image lookup.
actor DisplayCache {
    static let shared = DisplayCache()
    private let root: URL
    private let files = FileManager.default
    private let decoded = NSCache<NSString, CGImage>()

    private enum Kind: String {
        case original, thumbnail
        var budget: Int { self == .original ? 24 << 20 : 8 << 20 }
        var maximumCount: Int { self == .original ? 128 : 1024 }
    }

    init(root: URL = URL.cachesDirectory.appendingPathComponent("dispimg-v1")) {
        self.root = root
        decoded.countLimit = 48
        decoded.totalCostLimit = 8 << 20
    }

    private func url(_ kind: Kind, _ key: DisplayCacheKey) -> URL {
        root.appendingPathComponent(kind.rawValue).appendingPathComponent(key.filename)
    }

    func original(_ key: DisplayCacheKey, size: Int) -> Data? {
        guard (1...16 << 20).contains(size) else { return nil }
        let file = url(.original, key)
        guard let length = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize else { return nil }
        guard length == size, let data = try? Data(contentsOf: file), data.count == size, data.passDigest == key.digest else {
            try? files.removeItem(at: file)
            return nil
        }
        touch(file)
        return data
    }

    /// A digest mismatch is fatal. Disk cache failures never invalidate a successful transfer.
    func storeOriginal(_ data: Data, for key: DisplayCacheKey) throws {
        guard (1...16 << 20).contains(data.count), data.passDigest == key.digest else {
            throw PassIssue("设备上的图片已改变，请刷新重试。")
        }
        write(data, .original, key)
    }

    func thumbnail(_ key: DisplayCacheKey) -> CGImage? {
        if let image = decoded.object(forKey: key.filename as NSString) { return image }
        let file = url(.thumbnail, key)
        guard let length = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize else { return nil }
        guard (65...65536 + 64).contains(length), let record = try? Data(contentsOf: file),
              let image = readThumbnail(record, key: key) else {
            try? files.removeItem(at: file)
            return nil
        }
        touch(file)
        return image
    }

    private func readThumbnail(_ record: Data, key: DisplayCacheKey) -> CGImage? {
        // The original's digest cannot verify its JPEG derivative. Bind the checksum to both.
        let jpeg = record.dropFirst(64)
        guard record.prefix(64).elementsEqual((Data(key.filename.utf8) + jpeg).passDigest.utf8) else { return nil }
        return decodeThumbnail(jpeg, key: key)
    }

    @discardableResult
    func storeThumbnail(_ jpeg: Data, for key: DisplayCacheKey) -> Bool {
        guard decodeThumbnail(jpeg, key: key) != nil else { return false }
        let checksum = (Data(key.filename.utf8) + jpeg).passDigest
        write(Data(checksum.utf8) + jpeg, .thumbnail, key)
        return true
    }

    private func decodeThumbnail(_ jpeg: Data, key: DisplayCacheKey) -> CGImage? {
        guard jpeg.count <= 65536, jpeg.starts(with: [0xff, 0xd8]),
              let source = CGImageSourceCreateWithData(jpeg as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int, (1...240).contains(width),
              let height = properties[kCGImagePropertyPixelHeight] as? Int, (1...240).contains(height),
              let image = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary),
              CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete else { return nil }
        decoded.setObject(image, forKey: key.filename as NSString, cost: image.bytesPerRow * image.height)
        return image
    }

    /// Newly uploaded photos and formats without a device thumbnail can use a small local derivative.
    func makeThumbnail(_ data: Data, for key: DisplayCacheKey) {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let small = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: 240
              ] as CFDictionary) else { return }
        let bytes = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(bytes, UTType.jpeg.identifier as CFString, 1, nil) else { return }
        CGImageDestinationAddImage(dest, small, [kCGImageDestinationLossyCompressionQuality: 0.85] as CFDictionary)
        if CGImageDestinationFinalize(dest) { storeThumbnail(bytes as Data, for: key) }
    }

    func remove(_ key: DisplayCacheKey) {
        decoded.removeObject(forKey: key.filename as NSString)
        try? files.removeItem(at: url(.thumbnail, key))
        try? files.removeItem(at: url(.original, key))
    }

    private func touch(_ file: URL) {
        try? files.setAttributes([.modificationDate: Date()], ofItemAtPath: file.path)
    }

    private func write(_ data: Data, _ kind: Kind, _ key: DisplayCacheKey) {
        let file = url(kind, key)
        let folder = file.deletingLastPathComponent()
        do {
            try files.createDirectory(at: folder, withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            let fields: Set<URLResourceKey> = [.fileSizeKey, .contentModificationDateKey]
            let entries = try files.contentsOfDirectory(at: folder, includingPropertiesForKeys: Array(fields))
            var older = [(file: URL, date: Date, size: Int)]()
            var total = data.count
            for entry in entries where entry.lastPathComponent != key.filename {
                guard let values = try? entry.resourceValues(forKeys: fields), let size = values.fileSize else { continue }
                older.append((entry, values.contentModificationDate ?? .distantPast, size))
                total += size
            }
            var count = older.count + 1
            guard total > kind.budget || count > kind.maximumCount else { return }
            for old in older.sorted(by: { $0.date < $1.date }) {
                if total <= kind.budget && count <= kind.maximumCount { break }
                if (try? files.removeItem(at: old.file)) != nil {
                    total -= old.size
                    count -= 1
                }
            }
        } catch {
            // Cache pressure or an unavailable Caches directory must not block the viewer.
        }
    }
}
