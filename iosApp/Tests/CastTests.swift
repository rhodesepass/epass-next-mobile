import VideoToolbox
import Foundation
import XCTest
@testable import EPassNext

final class CastTests: XCTestCase {
    private let token = String(repeating: "a", count: 32)
    private let sharing = ["wifi_ap_owned": true, "wifi_share": true]
    private var hotspot: [String: Any] {
        ["state": "ready", "mode": "ap", "local": true, "ssid": "测试热点",
         "ap_password": "testpass", "ip": "192.168.4.1", "url": "http://192.168.4.1:8080", "token": token]
    }

    func testExistingManagedAndLegacyHotspotsAreLeftRunning() throws {
        var ap = hotspot
        ap["local"] = false
        ap["managed_epoch"] = "000000ac"
        let managed = try CastHotspot.plan(ap, capabilities: sharing, release: "wifi-stop-owned")
        let legacy = try CastHotspot.plan(ap, capabilities: [:], release: "wifi-stop")
        for plan in [managed, legacy] {
            XCTAssertEqual(plan, .reuse)
            XCTAssertNil(plan.command)
            XCTAssertNil(plan.release)
            XCTAssertFalse(plan.requiresConfirmation)
        }
    }

    func testReadyAPIsClaimedWithoutDisruptingAssociation() throws {
        var ap = hotspot
        ap["local"] = false
        for epoch in ["00000000", "00000123"] {
            ap["managed_epoch"] = epoch
            let plan = try CastHotspot.plan(ap, capabilities: sharing, release: nil)
            XCTAssertEqual(plan, .claim)
            XCTAssertEqual(plan.command, "wifi-ap-owned")
            XCTAssertNil(plan.release)
            XCTAssertFalse(plan.requiresConfirmation)
        }
        ap["managed_epoch"] = "00000000"
        XCTAssertEqual(try CastHotspot.plan(ap, capabilities: sharing, release: "wifi-stop-owned"), .claim)
        ap["managed_epoch"] = "00000123"
        XCTAssertEqual(try CastHotspot.plan(ap, capabilities: sharing, release: "wifi-return"), .claim)
    }

    func testBorrowedLocalNetworkAlwaysRequiresTakeoverConsent() throws {
        for mode in ["ap", "sta"] {
            var info = hotspot
            info["mode"] = mode
            let plan = try CastHotspot.plan(info, capabilities: sharing, release: "wifi-return")
            XCTAssertEqual(plan, .take(token))
            XCTAssertTrue(plan.requiresConfirmation)
            XCTAssertThrowsError(try CastHotspot.plan(info, capabilities: ["wifi_ap_owned": true], release: nil))
        }
    }

    func testOnlyMatchingClientCanBeReused() throws {
        let current = try CastHotspot(hotspot).client
        XCTAssertTrue(try CastHotspot(hotspot, previous: current).client === current)
        var changed = hotspot
        changed["token"] = String(repeating: "b", count: 32)
        XCTAssertFalse(try CastHotspot(changed, previous: current).client === current)
        changed = hotspot
        changed["url"] = "http://192.168.4.1:8081"
        XCTAssertFalse(try CastHotspot(changed, previous: current).client === current)
    }

    func testSwitchApprovalIsLimitedToTheOriginalNetwork() throws {
        try CastHotspot.checkUnchanged(hotspot, hotspot)
        for key in ["token", "mode", "state", "ssid", "local", "managed_epoch"] {
            var changed = hotspot
            changed[key] = "changed"
            XCTAssertThrowsError(try CastHotspot.checkUnchanged(hotspot, changed))
        }
    }

    func testOwnedAndBorrowedHotspotsUseScopedRelease() throws {
        let own = try CastHotspot.plan(["state": "off"], capabilities: sharing, release: nil)
        XCTAssertEqual(own, .own)
        XCTAssertFalse(own.requiresConfirmation)
        XCTAssertEqual(own.command, "wifi-ap-owned")
        XCTAssertEqual(own.release, "wifi-stop-owned")
        let station = try CastHotspot.plan(["state": "ready", "mode": "sta"], capabilities: sharing, release: nil)
        XCTAssertEqual(station, .replace)
        XCTAssertTrue(station.requiresConfirmation)
        let borrowed = try CastHotspot.plan(hotspot, capabilities: sharing, release: nil)
        XCTAssertEqual(borrowed, .take(token))
        XCTAssertEqual(borrowed.command, "wifi-ap-take " + token)
        XCTAssertEqual(borrowed.release, "wifi-stop-owned")
    }

    func testLegacyPlanOnlyStopsAnExistingRemoteConnection() throws {
        let off = try CastHotspot.plan(["state": "off"], capabilities: [:], release: nil)
        let station = try CastHotspot.plan(["state": "ready", "mode": "sta"], capabilities: [:], release: nil)
        XCTAssertEqual(off, .legacy(stopFirst: false))
        XCTAssertFalse(off.requiresConfirmation)
        XCTAssertEqual(station, .legacy(stopFirst: true))
        XCTAssertTrue(station.requiresConfirmation)
        XCTAssertEqual(station.command, "wifi-ap")
        XCTAssertEqual(station.release, "wifi-stop")
        let localStation: [String: Any] = ["state": "ready", "mode": "sta", "local": true]
        XCTAssertThrowsError(try CastHotspot.plan(localStation, capabilities: [:], release: nil))
    }

    func testTakeRequiresReadyNetworkAndCanonicalToken() {
        XCTAssertThrowsError(try CastHotspot.plan([:], capabilities: sharing, release: nil))
        for change in [["state": "starting"], ["token": ""], ["token": token.uppercased()], ["token": token + "0"]] {
            var info = hotspot
            for (key, value) in change { info[key] = value }
            XCTAssertThrowsError(try CastHotspot.plan(info, capabilities: sharing, release: nil))
        }
    }

    func testHotspotValidatesSSIDAndPasswordInUTF8Bytes() throws {
        var info = hotspot
        let fullSSID = String(repeating: "界", count: 10) + "AB"
        info["ssid"] = fullSSID
        info["ap_password"] = String(repeating: "x", count: 63)
        let parsed = try CastHotspot(info)
        XCTAssertEqual(parsed.ssid, fullSSID)
        XCTAssertEqual(parsed.password.utf8.count, 63)
        XCTAssertEqual(parsed.client.origin.absoluteString, "http://192.168.4.1:8080")
        for (key, value) in [("ssid", ""), ("ssid", fullSSID + "C"), ("ssid", "device\0"),
                             ("ap_password", "1234567"), ("ap_password", "test\0pass"),
                             ("ap_password", String(repeating: "x", count: 64))] {
            info = hotspot
            info[key] = value
            XCTAssertThrowsError(try CastHotspot(info))
        }
    }

    func testHotspotRequiresMatchingPrivateAddressAndCompleteSession() {
        let changes = [
            ["state": "pending"], ["mode": "sta"], ["token": "short"], ["ip": "192.168.4.2"],
            ["url": "http://192.168.4.1/path"], ["ip": "203.0.113.1", "url": "http://203.0.113.1"]
        ]
        for change in changes {
            var info = hotspot
            for (key, value) in change { info[key] = value }
            XCTAssertThrowsError(try CastHotspot(info))
        }
    }

    func testBroadcastReportDecodesBeforeAndAfterDiagnosticFieldsWereAdded() throws {
        let old = Data(#"{"phase":"streaming","frames":12,"bitrate":1000000,"uptime":1.5}"#.utf8)
        let prior = try JSONDecoder().decode(CastHandoff.Report.self, from: old)
        XCTAssertEqual(prior.phase, .streaming)
        XCTAssertEqual(prior.frames, 12)
        XCTAssertNil(prior.stage)
        XCTAssertNil(prior.failure)

        let report = CastHandoff.Report(phase: .failed, frames: 2, bitrate: 400_000, uptime: 7.5,
                                        stage: "正在发送画面", failure: "无线网络已断开")
        let bytes = try JSONEncoder().encode(report)
        let restored = try JSONDecoder().decode(CastHandoff.Report.self, from: bytes)
        XCTAssertEqual(restored.phase, .failed)
        XCTAssertEqual(restored.frames, 2)
        XCTAssertEqual(restored.bitrate, 400_000)
        XCTAssertEqual(restored.uptime, 7.5)
        XCTAssertEqual(restored.stage, report.stage)
        XCTAssertEqual(restored.failure, report.failure)
    }

    func testDisplayUpgradeRequiresStatus101AndMatchingProtocol() throws {
        func reply(_ status: String, _ version: String) -> Data {
            Data("HTTP/1.1 \(status)\r\nuPgRaDe: EPASS-DISPLAY/\(version)\r\n\r\n".utf8)
        }
        try CastWire.verify(reply("101 Switching Protocols", "1"))
        XCTAssertThrowsError(try CastWire.verify(reply("101", "2")))
        XCTAssertThrowsError(try CastWire.verify(reply("101", "1").dropLast()))
        XCTAssertThrowsError(try CastWire.verify(reply("101", String(repeating: "1", count: 4096))))
        for status in ["200", "401", "403", "409"] {
            XCTAssertThrowsError(try CastWire.verify(reply(status, "1"))) {
                XCTAssertTrue($0.localizedDescription.contains(status))
            }
        }
    }

    // Same VPS, SPS, PPS and IDR bytes as Android ProtocolTest.wireFramingAndRepeatedParameterSets.
    private var parameterSets: [Data] {
        [Data([64, 1, 1]), Data([66, 1, 1]) + Data(1...12), Data([68, 1, 1])]
    }

    func testConfigurationAndPacketsMatchAndroidWireBytes() throws {
        var hvcc = Data([1]) + Data(1...12)
        hvcc += Data([0xf0, 0, 0xfc, 0xfd, 0xf8, 0xf8, 0, 0, 15, 3])
        hvcc += Data([0xa0, 0, 1, 0, 3]) + parameterSets[0]
        hvcc += Data([0xa1, 0, 1, 0, 15]) + parameterSets[1]
        hvcc += Data([0xa2, 0, 1, 0, 3]) + parameterSets[2]
        XCTAssertEqual(try CastWire.configuration(parameterSets), hvcc)
        let config = Data("CFG1".utf8) + Data([59, 0, 0, 0]) + hvcc
        let video = Data("HEV1".utf8) + Data([7, 0, 0, 0, 0, 0, 0, 3, 38, 1, 128])
        for width in [1, 2, 4] {
            var wire = CastWire(checkReceiver: false)
            let idr = Data(count: width - 1) + Data([3, 38, 1, 128])
            XCTAssertEqual(try wire.frame(idr, lengthWidth: width, sets: parameterSets), config + video)
            XCTAssertEqual(try wire.frame(idr, lengthWidth: width, sets: parameterSets), video)
        }
        XCTAssertEqual(CastWire.packet("PING"), Data("PING".utf8) + Data(count: 4))
        XCTAssertEqual(CastWire.packet("END1"), Data("END1".utf8) + Data(count: 4))
        XCTAssertEqual(CastWire.packet("HEV1", Data(count: 258)).prefix(8), Data("HEV1".utf8) + Data([2, 1, 0, 0]))
    }

    func testInlineSetsAreExtractedAndChangedConfigurationIsRejected() throws {
        var wire = CastWire(checkReceiver: false)
        var bytes = Data()
        for nal in parameterSets { bytes.append(UInt8(nal.count)); bytes.append(nal) }
        let idr = Data([3, 38, 1, 128])
        bytes += idr
        let first = try wire.frame(bytes, lengthWidth: 1, sets: [Data(), Data(), Data()])
        XCTAssertEqual(first.prefix(4), Data("CFG1".utf8))
        XCTAssertEqual(first.suffix(15), CastWire.packet("HEV1", Data([0, 0, 0]) + idr))
        var changed = parameterSets
        changed[2].append(0)
        XCTAssertThrowsError(try wire.frame(idr, lengthWidth: 1, sets: changed))
        XCTAssertEqual(try wire.frame(idr, lengthWidth: 1, sets: parameterSets), first.suffix(15))
    }

    func testReceiverRejectsScalingListsBeforeSendingConfig() throws {
        // Parameter sets from the same synthetic image, with and without
        // low-latency encoding. The latter has an extra temporal sublayer.
        let old = Data([0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0xb0, 0x00, 0x00,
            0x03, 0x00, 0x00, 0x03, 0x00, 0x5d, 0xa0, 0x05, 0xa2, 0x00, 0x50, 0x16,
            0x20, 0x5e, 0xe4, 0x59, 0x14, 0xbf, 0xf2, 0xe7, 0xf1, 0x3f, 0xa2])
        let lowLatency = Data([0x42, 0x01, 0x03, 0x01, 0x60, 0x00, 0x00, 0x03, 0x00, 0xb0, 0x00, 0x00,
            0x03, 0x00, 0x00, 0x03, 0x00, 0x5d, 0x00, 0x00, 0xa0, 0x05, 0xa2, 0x00,
            0x50, 0x16, 0x20, 0xbb, 0x91, 0x49, 0x2e, 0xa6, 0xa0, 0x40, 0x40, 0x40,
            0x7f, 0x08, 0x04, 0x10])
        XCTAssertThrowsError(try CastSPS.validate(old)) {
            XCTAssertTrue($0.localizedDescription.contains("缩放列表"))
        }
        try CastSPS.validate(lowLatency)
        XCTAssertThrowsError(try CastSPS.validate(lowLatency.prefix(20)))
        var wire = CastWire()
        var sets = parameterSets
        sets[1] = old
        let idr = Data([3, 38, 1, 128])
        XCTAssertThrowsError(try wire.frame(idr, lengthWidth: 1, sets: sets))
        sets[1] = lowLatency
        XCTAssertEqual(try wire.frame(idr, lengthWidth: 1, sets: sets).prefix(4), Data("CFG1".utf8))
        XCTAssertEqual(try wire.frame(idr, lengthWidth: 1, sets: []).prefix(4), Data("HEV1".utf8))
    }

    func testBadFramesDoNotConsumeFirstConfiguration() throws {
        var wire = CastWire(checkReceiver: false)
        let idr = Data([3, 38, 1, 128])
        for invalid in [Data(), Data([0, 1, 1]), Data([4, 38, 1]), Data([2, 78, 1]), idr + idr] {
            XCTAssertThrowsError(try wire.frame(invalid, lengthWidth: 1, sets: parameterSets))
        }
        XCTAssertThrowsError(try wire.frame(idr, lengthWidth: 3, sets: parameterSets))
        XCTAssertThrowsError(try wire.frame(idr, lengthWidth: 1, sets: [Data(), Data(), Data()]))
        let oversized = Data([0, 15, 255, 253, 38, 1]) + Data(count: (1 << 20) - 5)
        XCTAssertThrowsError(try wire.frame(oversized, lengthWidth: 4, sets: parameterSets))
        let result = try wire.frame(idr, lengthWidth: 1, sets: parameterSets)
        XCTAssertEqual(result.prefix(4), Data("CFG1".utf8))
    }
}

#if !targetEnvironment(simulator)
extension CastTests {
    // Exercise the device's real HEVC encoder without starting a ReplayKit
    // session or accessing any part of the user's display.
    func testHardwareScreenFrames() throws {
        try exercise(codec: .system)
    }

    func testCompatibleScreenFrames() throws {
        try exercise(codec: .compatible)
    }

    private func exercise(codec: CastCodec) throws {
        var video = CastVideoEncoder(codec: codec)
        var packets = Data()
        defer {
            let fixture = XCTAttachment(data: packets, uniformTypeIdentifier: "public.data")
            fixture.name = (video.fallback ? "x265" : "videotoolbox") + ".bin"
            fixture.lifetime = .keepAlways
            add(fixture)
        }
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]] as CFDictionary
        for index in 0..<75 {
            var buffer: CVPixelBuffer?
            XCTAssertEqual(CVPixelBufferCreate(nil, 1170, 2532, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                               attrs, &buffer), kCVReturnSuccess)
            let pixel = try XCTUnwrap(buffer)
            CVPixelBufferLockBaseAddress(pixel, [])
            for plane in 0..<2 {
                let bytes = CVPixelBufferGetBytesPerRowOfPlane(pixel, plane)
                let base = CVPixelBufferGetBaseAddressOfPlane(pixel, plane)!
                for y in 0..<CVPixelBufferGetHeightOfPlane(pixel, plane) {
                    memset(base.advanced(by: y * bytes), plane == 0 ? Int32((y + index * 80) / 10 % 256) : 128, bytes)
                }
            }
            CVPixelBufferUnlockBaseAddress(pixel, [])
            var format: CMVideoFormatDescription?
            XCTAssertEqual(CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: pixel,
                                                                        formatDescriptionOut: &format), noErr)
            let pts = CMTime(value: Int64(index), timescale: 15)
            var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: pts, decodeTimeStamp: .invalid)
            var sample: CMSampleBuffer?
            let description = try XCTUnwrap(format)
            XCTAssertEqual(CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: pixel,
                formatDescription: description, sampleTiming: &timing, sampleBufferOut: &sample), noErr)
            let frame = try CastFirstFrame(XCTUnwrap(sample), orientation: 1)
            let encoded = try XCTUnwrap(video.encode(frame, pts: pts))
            packets.append(encoded)
            var offset = 0
            if index == 0 {
                XCTAssertEqual(encoded.prefix(4), Data("CFG1".utf8))
                offset = 8 + encoded.leValue(4, 4)
            }
            XCTAssertEqual(encoded.dropFirst(offset).prefix(4), Data("HEV1".utf8))
            XCTAssertEqual(encoded.count, offset + 8 + encoded.leValue(offset + 4, 4))
        }
    }
}
#endif

#if !targetEnvironment(simulator)
extension CastTests {
    // A synthetic ticket exercises the signed shared Keychain group. No
    // connection is opened, and the ticket can only be consumed once.
    func testSignedBroadcastHandoff() throws {
        let client = try PassHTTP(address: "http://192.168.4.1:8080", token: token)
        let lease = try CastHandoff.prepare(client)
        defer { CastHandoff.revoke(lease) }
        XCTAssertEqual(try CastHandoff.readReport(lease).phase, .waiting)
        let (received, endpoint) = try CastHandoff.consume()
        XCTAssertEqual(received.id, lease.id)
        XCTAssertEqual(endpoint.origin, client.origin)
        XCTAssertThrowsError(try CastHandoff.consume())
        XCTAssertEqual(try CastHandoff.readReport(lease).phase, .verifying)
        try CastHandoff.publish(.init(phase: .streaming, frames: 1, stage: "已发送"), received)
        XCTAssertEqual(try CastHandoff.readReport(lease).frames, 1)
        XCTAssertFalse(try CastHandoff.stopRequested(received))
        try CastHandoff.requestStop(lease)
        try CastHandoff.requestStop(lease)
        try CastHandoff.publish(.init(phase: .streaming, frames: 2), received)
        XCTAssertTrue(try CastHandoff.stopRequested(received))
        try CastHandoff.publish(.init(phase: .finished, frames: 2, summary: "通行证确认显示 2 帧。"), received)
        XCTAssertEqual(try CastHandoff.readReport(lease).summary, "通行证确认显示 2 帧。")
        CastHandoff.revoke(lease)
        XCTAssertThrowsError(try CastHandoff.requestStop(lease))
        XCTAssertThrowsError(try CastHandoff.publish(.init(phase: .streaming), received))
    }
}
#endif
