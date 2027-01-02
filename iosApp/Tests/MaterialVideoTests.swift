import AVFoundation
import XCTest
@testable import EPassNext

final class MaterialVideoTests: XCTestCase {
    func testAutomaticExportPreservesHighFrameRate() async throws {
        try await roundTrip(codec: .system, fps: 60, count: 8)
    }

    func testCompatibleExportAcrossKeyframe() async throws {
        try await roundTrip(codec: .compatible, fps: 6, count: 15)
    }

    func testEmptyClipIsRejected() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        defer { try? FileManager.default.removeItem(at: url) }
        let encoder = try MaterialVideoEncoder(target: url, fps: 30)
        do {
            try await encoder.finish()
            XCTFail("An empty clip must not produce an MP4")
        } catch is MaterialError {}
    }

    func testTrimmedDraftExportsOnlyEnabledSegments() async throws {
        let root = try MaterialStore.staging()
        defer { try? FileManager.default.removeItem(at: root) }
        let store = MaterialStore(library: root.appendingPathComponent("library", isDirectory: true))
        let source = root.appendingPathComponent("source.mp4")
        let encoder = try MaterialVideoEncoder(target: source, fps: 12)
        for index in 0..<12 { try await encoder.append(frame(index, fps: 12)) }
        try await encoder.finish()

        let clip = try await MaterialClip.load(source)
        var draft = MaterialDraft()
        draft.select(clip, name: "循环片段", forIntro: false)
        draft.loop.start = 0.25
        draft.loop.end = 0.75
        draft.loop.zoom = 2
        draft.loop.y = 0.75
        draft.select(clip, name: "入场片段", forIntro: true)
        draft.intro.end = 0.75
        draft.repeatEffect.type = .swipe
        draft.repeatEffect.milliseconds = 450

        // Disable intro on the same draft so the second export has a retained
        // clip and transition that it must leave out of the package.
        for enabled in [true, false] {
            draft.introEnabled = enabled
            let item = try await draft.create(in: store) { _, _ in }
            let folder = try await store.directory(item.uuid)
            let data = try Data(contentsOf: folder.appendingPathComponent("epconfig.json"))
            typealias Object = [String: Any]
            let config = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? Object)
            XCTAssertEqual(config["uuid"] as? String, item.uuid)
            XCTAssertEqual(config["name"] as? String, "循环片段")
            XCTAssertEqual((config["loop"] as? Object)?["file"] as? String, "loop.mp4")
            try await verifyVideo(folder.appendingPathComponent("loop.mp4"), fps: 12, count: 6)
            let introURL = folder.appendingPathComponent("intro.mp4")
            if enabled {
                let intro = try XCTUnwrap(config["intro"] as? Object)
                XCTAssertEqual(intro["enabled"] as? Bool, true)
                XCTAssertEqual(intro["file"] as? String, "intro.mp4")
                XCTAssertEqual(intro["duration"] as? Int, 750_000)
                let transition = try XCTUnwrap(config["transition_loop"] as? Object)
                XCTAssertEqual(transition["type"] as? String, "swipe")
                XCTAssertEqual((transition["options"] as? Object)?["duration"] as? Int, 450_000)
                try await verifyVideo(introURL, fps: 12, count: 9)
            } else {
                XCTAssertNil(config["intro"])
                XCTAssertNil(config["transition_loop"])
                XCTAssertFalse(FileManager.default.fileExists(atPath: introURL.path))
            }
        }
    }

    private func roundTrip(codec: CastCodec, fps: Int32, count: Int) async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        defer { try? FileManager.default.removeItem(at: url) }
        let encoder = try MaterialVideoEncoder(target: url, fps: fps, codec: codec)
        for index in 0..<count {
            try await encoder.append(frame(index, fps: fps))
        }
        try await encoder.finish()
        if codec == .compatible { XCTAssertTrue(encoder.fallback) }
        try await verifyVideo(url, fps: fps, count: count, codec: codec)
    }

    private func verifyVideo(_ url: URL, fps: Int32, count: Int, codec: CastCodec = .system) async throws {
        let asset = AVURLAsset(url: url)
        let tracks = try await asset.load(.tracks)
        XCTAssertEqual(tracks.count, 1)
        let track = try XCTUnwrap(tracks.first)
        XCTAssertEqual(track.mediaType, .video)
        let size = try await track.load(.naturalSize)
        XCTAssertEqual(size, CGSize(width: 720, height: 1280))
        let rate = try await track.load(.nominalFrameRate)
        XCTAssertEqual(rate, Float(fps), accuracy: 0.01)
        let duration = try await asset.load(.duration)
        XCTAssertEqual(duration.seconds, Double(count) / Double(fps), accuracy: 0.002)

        // Read the exact bytes the pass will see, including the MP4's hvcC.
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
        reader.add(output)
        XCTAssertTrue(reader.startReading())
        var wire = CastWire()
        var frames = 0
        while let sample = output.copyNextSampleBuffer() {
            guard sample.numSamples > 0 else { continue }
            let format = try XCTUnwrap(sample.formatDescription)
            XCTAssertEqual(CMFormatDescriptionGetMediaSubType(format), kCMVideoCodecType_HEVC)
            _ = try wire.frame(sample)
            XCTAssertEqual(sample.presentationTimeStamp.seconds, Double(frames) / Double(fps), accuracy: 0.002)
            if codec == .compatible {
                let flags = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[String: Any]]
                let nonSync = flags?.first?[kCMSampleAttachmentKey_NotSync as String] as? Bool ?? false
                XCTAssertEqual(nonSync, frames % (Int(fps) * 2) != 0)
            }
            frames += 1
        }
        XCTAssertEqual(reader.status, .completed)
        XCTAssertEqual(frames, count)
        let cover = try await AVAssetImageGenerator(asset: asset).image(at: .zero).image
        XCTAssertEqual(cover.width, 720)
        XCTAssertEqual(cover.height, 1280)
    }

    private func frame(_ index: Int, fps: Int32) throws -> CMSampleBuffer {
        var buffer: CVPixelBuffer?
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]] as CFDictionary
        XCTAssertEqual(CVPixelBufferCreate(nil, 720, 1280, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                           attrs, &buffer), kCVReturnSuccess)
        let image = try XCTUnwrap(buffer)
        CVPixelBufferLockBaseAddress(image, [])
        defer { CVPixelBufferUnlockBaseAddress(image, []) }
        for plane in 0...1 {
            let bytes = try XCTUnwrap(CVPixelBufferGetBaseAddressOfPlane(image, plane))
            let stride = CVPixelBufferGetBytesPerRowOfPlane(image, plane)
            for row in 0..<CVPixelBufferGetHeightOfPlane(image, plane) {
                let value = plane == 0 ? 16 + ((row + index * 4) / 80 % 10) * 20 : 128
                memset(bytes.advanced(by: row * stride), Int32(value), 720)
            }
        }
        var format: CMVideoFormatDescription?
        XCTAssertEqual(CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: image,
                                                                     formatDescriptionOut: &format), noErr)
        var timing = CMSampleTimingInfo(duration: CMTime(value: 1, timescale: fps),
                                        presentationTimeStamp: CMTime(value: Int64(index), timescale: fps),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        let description = try XCTUnwrap(format)
        XCTAssertEqual(CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: image,
            formatDescription: description, sampleTiming: &timing, sampleBufferOut: &sample), noErr)
        return try XCTUnwrap(sample)
    }
}
