import XCTest
import ImageIO
import UniformTypeIdentifiers
@testable import EPassNext

final class DisplayTests: XCTestCase {
    private let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)

    override func tearDown() {
        try? FileManager.default.removeItem(at: root)
        super.tearDown()
    }

    /// Tiny synthetic images exercise ImageIO's frame decoding without files from a device.
    private func fixture(_ type: UTType, delays: [Double] = [0.1], width: Int = 8) throws -> Data {
        let data = NSMutableData()
        let destination = try XCTUnwrap(CGImageDestinationCreateWithData(data, type.identifier as CFString, delays.count, nil))
        let context = try XCTUnwrap(CGContext(data: nil, width: width, height: 6, bitsPerComponent: 8,
                                               bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                               bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        for (index, delay) in delays.enumerated() {
            context.setFillColor(gray: index.isMultiple(of: 2) ? 0 : 1, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: width, height: 6))
            let properties = [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFDelayTime: delay]]
            CGImageDestinationAddImage(destination, try XCTUnwrap(context.makeImage()), properties as CFDictionary)
        }
        XCTAssertTrue(CGImageDestinationFinalize(destination))
        return data as Data
    }

    func testStrictArtifactAndDeviceScope() throws {
        let digest = Data([1, 2, 3]).passDigest
        let path = "/run/epass-operators/dispimg-v1-\(digest).jpg"
        let key = try XCTUnwrap(DisplayCacheKey(owner: "A", artifact: path))
        XCTAssertEqual(key, DisplayCacheKey(owner: "A", digest: digest))
        XCTAssertNotEqual(key, DisplayCacheKey(owner: "B", digest: digest))
        XCTAssertNil(DisplayCacheKey(owner: "", digest: digest))
        XCTAssertNil(DisplayCacheKey(owner: "A", artifact: path + "/other.jpg"))
        XCTAssertNil(DisplayCacheKey(owner: "A", artifact: path.replacingOccurrences(of: digest, with: digest.uppercased())))
        XCTAssertNil(DisplayCacheKey(owner: "A", artifact: path.replacingOccurrences(of: digest, with: String(digest.dropFirst()))))
    }

    func testCachePersistsOriginalGIFAndPreviewOnlyByOwnerAndDigest() async throws {
        let data = try fixture(.gif, delays: [0.1, 0.25])
        let key = try XCTUnwrap(DisplayCacheKey(owner: "A", digest: data.passDigest))
        let cache = DisplayCache(root: root)
        try await cache.storeOriginal(data, for: key)
        await cache.makeThumbnail(data, for: key)
        let reopened = DisplayCache(root: root)
        let full = await reopened.original(key, size: data.count)
        let thumb = await reopened.thumbnail(key)
        XCTAssertEqual(full, data)
        XCTAssertNotNil(thumb)
        let changed = Data(repeating: 0, count: data.count)
        let replacement = try XCTUnwrap(DisplayCacheKey(owner: "A", digest: changed.passDigest))
        let other = try XCTUnwrap(DisplayCacheKey(owner: "B", digest: data.passDigest))
        for wrong in [replacement, other] {
            let full = await reopened.original(wrong, size: data.count)
            let thumb = await reopened.thumbnail(wrong)
            XCTAssertNil(full)
            XCTAssertNil(thumb)
        }
        do {
            try await reopened.storeOriginal(changed, for: key)
            XCTFail("a same-size replacement must not overwrite a known digest")
        } catch is PassIssue {}
        await reopened.remove(key)
        let removed = await reopened.original(key, size: data.count)
        let removedThumb = await reopened.thumbnail(key)
        XCTAssertNil(removed)
        XCTAssertNil(removedThumb)
    }

    func testDamagedCacheEntriesAreMisses() async throws {
        let jpeg = try fixture(.jpeg)
        let key = try XCTUnwrap(DisplayCacheKey(owner: "A", digest: jpeg.passDigest))
        let cache = DisplayCache(root: root)
        try await cache.storeOriginal(jpeg, for: key)
        let stored = await cache.storeThumbnail(jpeg, for: key)
        XCTAssertTrue(stored)
        let invalid = await cache.storeThumbnail(try fixture(.jpeg, width: 241), for: key)
        XCTAssertFalse(invalid)
        for folder in ["original", "thumbnail"] {
            let urls = try FileManager.default.contentsOfDirectory(at: root.appendingPathComponent(folder), includingPropertiesForKeys: nil)
            let url = try XCTUnwrap(urls.first)
            var bytes = try Data(contentsOf: url)
            bytes[0] ^= 1
            try bytes.write(to: url)
        }
        let reopened = DisplayCache(root: root)
        let full = await reopened.original(key, size: jpeg.count)
        let thumbnail = await reopened.thumbnail(key)
        XCTAssertNil(full)
        XCTAssertNil(thumbnail)
    }

    func testGIFFrameOrderAndDelays() async throws {
        let decoder = try DisplayDecoder(fixture(.gif, delays: [0.08, 0.25]))
        XCTAssertEqual(decoder.frameCount, 2)
        let first = try await decoder.frame(at: 0)
        let second = try await decoder.frame(at: 1)
        XCTAssertEqual(first.delay, .milliseconds(80))
        XCTAssertEqual(second.delay, .milliseconds(250))
        XCTAssertEqual(first.image.width, 8)
        XCTAssertEqual(second.image.height, 6)
        let black = try XCTUnwrap(first.image.dataProvider?.data as Data?)
        let white = try XCTUnwrap(second.image.dataProvider?.data as Data?)
        XCTAssertNotEqual(black, white)
    }

    func testStaticFormatsHaveNoPlayback() async throws {
        for format in [UTType.png, .jpeg, .gif] {
            let decoder = try DisplayDecoder(fixture(format))
            XCTAssertEqual(decoder.frameCount, 1)
            let frame = try await decoder.frame(at: 0)
            XCTAssertEqual(frame.image.width, 8)
        }
        XCTAssertThrowsError(try DisplayDecoder(Data()))
    }
}
