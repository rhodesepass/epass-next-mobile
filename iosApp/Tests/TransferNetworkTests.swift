import XCTest
@testable import EPassNext

@MainActor
private final class TransferPeer: DeviceNetworkPeer {
    var connected = true
    var connectionGeneration = 1
    var identity: [String: Any]? = ["capabilities": ["wifi_ap_owned": true, "wifi_share": true]]
    let network = PassNetwork()
    var status = ""
    let token = String(repeating: "a", count: 32)
    var info: [String: Any] = ["state": "ready", "mode": "sta", "local": true, "ssid": "现有局域网"]
    var commands: [String] = []
    var canVerify = true
    var onBorrow: (() -> Void)?

    init() { info["token"] = token }

    func command(_ text: String) async throws -> String {
        commands.append(text)
        if text == "wifi-use " + token {
            onBorrow?()
            return String(decoding: try JSONSerialization.data(withJSONObject: info), as: UTF8.self)
        }
        // Simulate a hotspot startup failure without associating to a real network.
        if text.hasPrefix("wifi-ap") { return #"{"state":"error","error":1}"# }
        return ""
    }

    func wifiInfo(_ command: String) async throws -> [String: Any] {
        commands.append(command)
        return info
    }

    func verifyNetwork(_ info: [String: Any]) async throws -> PassHTTP {
        guard canVerify else { throw URLError(.notConnectedToInternet) }
        return try PassHTTP(address: "http://192.168.4.1", token: token)
    }

    func endNetwork() async throws {
        try Task.checkCancellation()
        if let release = network.release { _ = try await command(release) }
        network.clear()
    }
}

final class TransferNetworkTests: XCTestCase {
    @MainActor func testThresholdAndNestedOperationsUseOneLoan() async throws {
        let peer = TransferPeer()
        try await peer.withFileNetwork(for: 65536) { XCTAssertNil(peer.network.client) }
        XCTAssertTrue(peer.commands.isEmpty)
        try await peer.withFileNetwork(for: 65537) {
            let primary = try XCTUnwrap(peer.network.client)
            try await peer.withFileNetwork(for: 100_000) {
                XCTAssertTrue(peer.network.client === primary)
            }
        }
        XCTAssertEqual(peer.commands, ["wifi-status", "wifi-use " + peer.token, "wifi-return"])
        XCTAssertNil(peer.network.client)
        XCTAssertNil(peer.network.transfer.stage)
    }

    @MainActor func testLocalAPBorrowsAndManualSessionRemainsOpen() async throws {
        let peer = TransferPeer()
        var ap = peer.info
        ap["mode"] = "ap"
        let sharing = ["wifi_share": true, "wifi_ap_owned": true]
        XCTAssertEqual(try CastHotspot.fileAccess(ap, capabilities: sharing, release: nil), .borrow(peer.token))
        XCTAssertEqual(try CastHotspot.fileAccess(ap, capabilities: sharing, release: "wifi-return"), .current)
        ap["token"] = "invalid"
        XCTAssertThrowsError(try CastHotspot.fileAccess(ap, capabilities: sharing, release: nil))
        peer.network.release = "wifi-return"
        try await peer.withFileNetwork(for: 65537) { XCTAssertNotNil(peer.network.client) }
        XCTAssertNotNil(peer.network.client)
        XCTAssertEqual(peer.commands, ["wifi-status"])
    }

    @MainActor func testFailureNeverReplaysJobOrLeaksLoan() async throws {
        let peer = TransferPeer()
        var attempts = 0
        do {
            try await peer.withFileNetwork(for: 65537) {
                attempts += 1
                throw URLError(.timedOut)
            }
            XCTFail("Job failure must propagate")
        } catch let error as URLError { XCTAssertEqual(error.code, .timedOut) }
        XCTAssertEqual(attempts, 1)
        XCTAssertEqual(peer.commands, ["wifi-status", "wifi-use " + peer.token, "wifi-return"])
        XCTAssertNil(peer.network.release)
    }

    @MainActor func testNewHotspotIsStoppedOnFailure() async throws {
        let peer = TransferPeer()
        peer.info = ["state": "off"]
        do {
            try await peer.withFileNetwork(for: 65537) { XCTFail("Not connected") }
            XCTFail("Expected startup failure")
        } catch is PassIssue {}
        XCTAssertEqual(peer.commands, ["wifi-status", "wifi-ap-owned", "wifi-stop-owned"])
        XCTAssertNil(peer.network.release)
    }

    @MainActor func testCancellationWhileBorrowIsInFlightStillReturnsIt() async throws {
        let peer = TransferPeer()
        peer.onBorrow = { [weak peer] in peer?.network.transfer.cancel() }
        do {
            try await peer.withFileNetwork(for: 65537) { XCTFail("Cancelled") }
            XCTFail("Expected cancellation")
        } catch is CancellationError {}
        XCTAssertEqual(peer.commands, ["wifi-status", "wifi-use " + peer.token, "wifi-return"])
        XCTAssertNil(peer.network.transfer.stage)
    }

    @MainActor func testSwitchRequiresConsentAndRechecksDeviceNetwork() async throws {
        for allow in [false, true] {
            let peer = TransferPeer()
            peer.canVerify = false
            let task = Task { @MainActor in
                try await peer.withFileNetwork(for: 65537) { XCTFail("Must not start") }
            }
            defer { task.cancel() }
            let deadline = ContinuousClock.now.advanced(by: .seconds(3))
            while ContinuousClock.now < deadline {
                if case .confirmSwitch = peer.network.transfer.stage { break }
                try await Task.sleep(for: .milliseconds(10))
            }
            guard case .confirmSwitch = peer.network.transfer.stage else { return XCTFail("Missing confirmation") }
            XCTAssertEqual(peer.commands, ["wifi-status", "wifi-use " + peer.token])
            if allow {
                peer.info["ssid"] = "已切换"
                peer.network.transfer.allowSwitch()
            } else { task.cancel() }
            do { try await task.value; XCTFail("Cannot take over") }
            catch is CancellationError { XCTAssertFalse(allow) }
            catch is PassIssue { XCTAssertTrue(allow) }
            XCTAssertEqual(peer.commands.last, "wifi-return")
            XCTAssertFalse(peer.commands.contains(where: { $0.hasPrefix("wifi-ap") }))
            XCTAssertNil(peer.network.transfer.stage)
        }
    }

    @MainActor func testNoCleanupCommandIsSentToAnotherDevice() async throws {
        let peer = TransferPeer()
        peer.onBorrow = { [weak peer] in peer?.connectionGeneration += 1 }
        do {
            try await peer.withFileNetwork(for: 65537) { XCTFail("Peer changed") }
            XCTFail("Expected disconnect")
        } catch is PassIssue {}
        XCTAssertEqual(peer.commands, ["wifi-status", "wifi-use " + peer.token])
    }
}
