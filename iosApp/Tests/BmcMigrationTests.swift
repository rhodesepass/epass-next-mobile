import Foundation
import XCTest
@testable import EPassNext

/// Offline migration simulation. No BLE manager, transport, or HTTP requests.
final class BmcMigrationTests: XCTestCase {
    private let owner = "112233445566"

    private func board(_ version: String, layout: Int, bridge: Bool = false) throws -> UpdateBoard {
        var info: [String: Any] = ["device_id": owner, "bmc_version": version, "platform": "srgncity"]
        if layout > 0 {
            info["bmc_layout"] = layout
            info["bmc_slot_size"] = layout == 2 ? 0x1e0000 : 0x180000
            info["bmc_migration"] = bridge ? 1 : 0
            info["bmc_slot"] = "ota_0"
        }
        return try UpdateBoard(info)
    }

    private func rejects(_ attempt: () throws -> Any, line: UInt = #line) {
        XCTAssertThrowsError(try attempt(), line: line)
    }

    func testBridgeSourceAndBoardMatching() throws {
        let unreported = try board("old", layout: 0)
        let old = try board("old", layout: 1)
        let transition = try board("bridge", layout: 1, bridge: true)
        let changed = try board("bridge", layout: 2, bridge: true)
        let normal = try board("final", layout: 2)
        rejects { try board("old", layout: 3) }
        rejects { try UpdateBoard(["device_id": owner, "bmc_version": "old", "platform": "srgncity", "bmc_layout": 1]) }

        var image = Data(count: 512)
        image.replaceSubrange(288..<296, with: "EPN-MIG2".utf8)
        image.replaceSubrange(48..<54, with: "bridge".utf8)
        func manifest(_ path: String, count: Int = 512) throws -> BmcBridge {
            let doc: [String: Any] = ["schema": 1, "platform": "srgncity", "from": 1, "to": 2, "versions": ["old"],
                                      "bridge": ["path": path, "version": "bridge", "bytes": count, "sha256": image.passDigest]]
            return try BmcBridge(JSONSerialization.data(withJSONObject: doc))
        }
        let bridge = try manifest("bridge.bin")
        XCTAssertEqual(bridge.asset.url.absoluteString, "https://epmanifest.iccmc.cc/eprv/migrations/bridge.bin")
        XCTAssertTrue(bridge.accepts(unreported) && bridge.accepts(old) && bridge.accepts(transition) && bridge.accepts(changed))
        XCTAssertFalse(bridge.accepts(normal))
        XCTAssertFalse(bridge.accepts(try board("unknown", layout: 1)))
        XCTAssertFalse(bridge.accepts(try board("older-bridge", layout: 1, bridge: true)))
        for path in ["../bridge.bin", "a/b.bin", "https://example.org/b.bin", "b.bin?q.bin", "x%20a.bin"] {
            rejects { try manifest(path) }
        }
        rejects { try manifest("bridge.bin", count: 0x180001) }
    }

    func testMigrationRequiresPowerSyncAndIdleOTA() throws {
        let legacy = "pending=0 requested=0 stage=0 state=0 session=0 ack=0 consumed=0 durable=0 error=0 bmc_staged=0 bmc_committed=0"
        let modern = legacy + " repair=0 finished=0 guard_error=0"
        func conditions(_ ota: String, _ pass: String = #"{"unread":0}"#, _ charger: String = "pg=1 vbus=sdp") throws {
            try BmcMigration.conditions(ota: ota, street: pass, charger: charger)
        }
        try conditions(legacy)
        try conditions(modern)
        for field in ["pending", "requested", "error", "bmc_staged", "bmc_committed", "repair", "guard_error"] {
            rejects { try conditions(modern.replacingOccurrences(of: field + "=0", with: field + "=1")) }
        }
        rejects { try conditions(legacy + " pending=0") }
        rejects { try conditions("pending=0") }
        for pass in ["{}", #"{"unread":1}"#, #"{"unread":"0"}"#, #"{"unread":false}"#] {
            rejects { try conditions(modern, pass) }
        }
        for charger in ["pg=0 vbus=sdp", "pg=1", "pg=1 vbus=otg"] {
            rejects { try conditions(modern, #"{"unread":0}"#, charger) }
        }
        let ready = try BmcMigration.ready("armed=1 state=1 mainsys=1")
        XCTAssertTrue(ready)
        XCTAssertFalse(try BmcMigration.ready("armed=0 state=1 mainsys=1"))
        for reply in ["power_required", "sync_required", "busy", "logo_invalid", "unsupported"] {
            XCTAssertNotNil(BmcMigration.refusal(reply))
        }
        XCTAssertNil(BmcMigration.refusal("restarting"))
    }

    func testStaleOwnerAndDamagedImagesCannotAdvance() throws {
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: base) }
        let store = BmcStore(owner: owner, base: base)
        let target = Data("verified".utf8)
        var image = Data(count: 512)
        image.replaceSubrange(48..<54, with: "bridge".utf8)
        func record() -> BmcCheckpoint {
            BmcCheckpoint(owner: owner, arch: "riscv64", sourceVersion: "old", bridgeVersion: "bridge",
                          finalVersion: "final", releaseVersion: "1.0", bridgeHash: image.passDigest,
                          targetHash: target.passDigest, rootfs: target.passDigest)
        }
        rejects { try store.begin(record(), target: target, transition: image) }
        XCTAssertFalse(store.active)
        image.replaceSubrange(288..<296, with: "EPN-MIG2".utf8)
        var state = record()
        let other = try UpdateBoard(["device_id": "000000000000", "bmc_version": "old", "platform": "srgncity"])
        rejects { try state.next(other) }
        rejects { try state.next(board("wrong", layout: 1)) }
        rejects { try state.next(board("wrong", layout: 1, bridge: true)) }
        rejects { try state.next(board("wrong", layout: 2)) }
        try store.begin(state, target: target, transition: image)
        rejects { try store.begin(state, target: target, transition: image) }
        let directory = base.appendingPathComponent("BmcMigration/v2/" + owner)
        for path in ["firmware.zip", "bridge.bin"] {
            try Data("damaged".utf8).write(to: directory.appendingPathComponent(path))
        }
        rejects { try store.bridgeData(state) }
        rejects { try store.target(state) }
        state.phase = .unsupported
        try store.save(state)
        rejects { try store.state().next(board("bridge", layout: 1, bridge: true)) }
        XCTAssertTrue(store.active)
    }

    func testJournalSwitchAndVersionRecovery() throws {
        let unreported = try board("old", layout: 0)
        let old = try board("old", layout: 1)
        let transition = try board("bridge", layout: 1, bridge: true)
        let changed = try board("bridge", layout: 2, bridge: true)
        let normal = try board("final", layout: 2)
        let target = Data("example-zip".utf8)
        var image = Data(count: 512)
        image.replaceSubrange(288..<296, with: "EPN-MIG2".utf8)
        image.replaceSubrange(48..<54, with: "bridge".utf8)
        let base = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: base) }
        let store = BmcStore(owner: owner, base: base)
        var state = BmcCheckpoint(owner: owner, arch: "riscv64", sourceVersion: "old", bridgeVersion: "bridge",
                                  finalVersion: "final", releaseVersion: "1.0", bridgeHash: image.passDigest,
                                  targetHash: target.passDigest, rootfs: target.passDigest)
        rejects { try state.validateBridge(target) }
        rejects { try store.begin(state, target: Data([1]), transition: image) }
        try store.begin(state, target: target, transition: image)
        XCTAssertTrue(store.active)
        let roundTrip = try store.target(state)
        XCTAssertTrue(roundTrip == target)
        let first = try store.state().next(unreported)
        XCTAssertTrue(first == .bridge)
        state.phase = .bridgeCommit
        state.receipt = BootReceipt(session: 2, sequence: 8, size: 512, stage: 3, bmc: true)
        try store.save(state)
        let reboot = try store.state().next(old)
        XCTAssertTrue(reboot == .restart)
        let migrate = try store.state().next(transition)
        XCTAssertTrue(migrate == .migrate)
        state = try state.switching(transition, manuallyConfirmed: false, idle: false)
        try store.save(state)
        // A lost switch acknowledgement is never permission for a blind retry.
        let reloaded = try BmcStore(owner: owner, base: base).state()
        XCTAssertTrue(reloaded.phase == .switchSent && reloaded.receipt == nil)
        rejects { try reloaded.switching(transition, manuallyConfirmed: false, idle: true) }
        rejects { try reloaded.switching(transition, manuallyConfirmed: true, idle: false) }
        _ = try reloaded.switching(transition, manuallyConfirmed: true, idle: true)
        rejects { try reloaded.switching(changed, manuallyConfirmed: true, idle: true) }
        let install = try reloaded.next(changed)
        XCTAssertTrue(install == .install)
        state.phase = .finalCommit
        try store.save(state)
        let final = try store.state().next(normal)
        XCTAssertTrue(final == .verify)
        rejects { try store.finish(state, firmware: ["rootfs": "other", "bmc_version": "final"]) }
        XCTAssertTrue(store.active)
        try store.finish(state, firmware: ["rootfs": target.passDigest, "bmc_version": "final"])
        XCTAssertTrue(!store.active)
    }
}
