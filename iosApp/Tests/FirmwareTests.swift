import CryptoKit
import EPassShared
import XCTest
@testable import EPassNext

final class FirmwareTests: XCTestCase {
    private let receipt = BootReceipt(session: 101, sequence: 3, size: 8192, stage: 2, bmc: true)

    func testBootRequiresOriginalCommitAndNoRepair() throws {
        let old = "pending=0 requested=0 error=0 stage=2 state=4 session=101 ack=3 consumed=8192 durable=8192 bmc_staged=1 bmc_committed=1"
        XCTAssertTrue(try receipt.confirmed(old))
        XCTAssertTrue(try receipt.confirmed(old + " finished=1 repair=0"))
        XCTAssertFalse(try receipt.confirmed(old + " finished=1"))
        XCTAssertFalse(try receipt.confirmed(old + " finished=1 repair=0 guard_error=2"))
        XCTAssertFalse(try receipt.confirmed(old.replacingOccurrences(of: "session=101", with: "session=102")))
        XCTAssertFalse(try receipt.cleared(old))
        XCTAssertThrowsError(try receipt.confirmed(old + " requested=0"))
        let empty = "pending=0 requested=0 error=0 stage=0 state=0 session=0 ack=0 consumed=0 durable=0 bmc_staged=0 bmc_committed=0"
        XCTAssertTrue(try receipt.cleared(empty + " finished=0 repair=0"))
        XCTAssertFalse(try receipt.cleared(empty + " finished=0 repair=1"))
        XCTAssertFalse(try receipt.confirmed(empty))
    }

    func testInvalidImageIsRejectedBeforeAnyDeviceCalls() {
        XCTAssertThrowsError(try AppleUpdate().append(name: "bmc", payload: Data(repeating: 0, count: 288),
                                                       digest: Data(repeating: 0, count: 32)))
    }

    private func image() throws -> AppleUpdate {
        // UBI magic and a single aligned block. Never send this fixture to real hardware.
        var bytes = Data("UBI#".utf8)
        bytes.append(Data(repeating: 0, count: 131072 - bytes.count))
        let update = AppleUpdate()
        try update.append(name: "rootfs", payload: bytes, digest: Data(SHA256.hash(data: bytes)))
        return update
    }

    @MainActor func testKotlinTransferOverBLEAndWiFi() async throws {
        for wifi in [false, true] {
            let channel = FirmwarePeer(wifi: wifi)
            try await image().run(channel: channel)
            XCTAssertEqual(channel.events, ["ota", "checkpoint", "ota-finish"])
            XCTAssertEqual(channel.received, 131072)
            XCTAssertEqual(channel.retry, wifi)
        }
    }

    @MainActor func testCheckpointFailurePreventsCommit() async throws {
        let channel = FirmwarePeer(wifi: true)
        channel.denyCheckpoint = true
        do {
            try await image().run(channel: channel)
            XCTFail("Failed checkpoint must stop the update")
        } catch {
            XCTAssertEqual(channel.events, ["ota", "checkpoint"])
        }
    }
}

private final class FirmwarePeer: NSObject, AppleUpdateChannel {
    let slotSize: Int32 = 0x180000
    let window: Int32 = 12
    let wifi: Bool
    var events = [String]()
    var received = 0
    var retry = false
    var denyCheckpoint = false
    private var id = 0, sequence = 0, state = 0
    private var finished = false

    init(wifi: Bool) { self.wifi = wifi }

    func control(value: String) async throws -> String {
        events.append(value)
        return ""
    }

    func status() async throws -> Data {
        var reply = Data()
        for n in [0x31555042, id, sequence, received, received, state, 0, 2] {
            reply.appendLE(n, 4)
        }
        return reply
    }

    func staged() async throws -> KotlinBoolean { KotlinBoolean(bool: false) }

    func transmit(bytes: Data) async throws -> Data? {
        XCTAssertEqual(bytes.count % 2052, 0)
        for start in stride(from: 0, to: bytes.count, by: 2052) {
            let op = bytes.leValue(start + 4, 4)
            if id == 0 { id = bytes.leValue(start + 8, 4) }
            sequence += 1
            XCTAssertEqual(bytes.leValue(start + 8, 4), id)
            XCTAssertEqual(bytes.leValue(start + 12, 4), sequence)
            XCTAssertEqual(bytes.leValue(start + 16, 4), received)
            if op == 11 { received += bytes.leValue(start + 20, 4) }
            state = op == 12 ? 4 : 1
            // Only two frames reached persistent storage before the reply was lost.
            if wifi && !retry && op == 11 && sequence == 3 {
                retry = true
                return nil
            }
        }
        return wifi ? try await status() : nil
    }

    func beforeCommit() throws {
        events.append("checkpoint")
        XCTAssertTrue(finished)
        if denyCheckpoint { throw PassIssue("Simulated disk failure") }
    }

    func report(stage: String, received: Int32, durable: Int32, total: Int32,
                session: Int64, sequence: Int32, bootStage: Int32) throws {
        if total > 0 && durable == total && state == 4 {
            XCTAssertEqual(Int(session), id)
            XCTAssertEqual(Int(sequence), self.sequence)
            finished = true
        }
    }
}
