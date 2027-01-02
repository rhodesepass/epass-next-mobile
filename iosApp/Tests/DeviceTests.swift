import CryptoKit
import XCTest
@testable import EPassNext

final class DeviceTests: XCTestCase {
    func testPairingLinkMustBeUnambiguousAndCanonical() throws {
        let qr = "https://epnext.iccmc.cc/pair#v=1&mode=ble&id=020000001234&ticket=AQIDBAUGBwgJCgsMDQ4PEA"
        XCTAssertEqual(try BLEPairCode(qr).ticket, Data(1...16))
        for invalid in [qr + "&id=020000001234", qr + "&url=a", qr + "X", String(qr.dropLast()) + "B",
                        qr + "&unknown=%zz", qr.replacingOccurrences(of: "https:", with: "http:")] {
            XCTAssertThrowsError(try BLEPairCode(invalid))
        }
    }

    @MainActor func testPairingModesAndResumeWithEphemeralPeer() async throws {
        for mode: UInt8 in [1, 2, 3] {
            let peer = TestPeer()
            let hello = try BLEHello(JSONSerialization.data(withJSONObject: [
                "v": 1, "id": "020000001234", "pairable": true, "rescue": mode == 3
            ]))
            let handshake = BLEHandshake(hello: hello, exchange: peer.exchange)
            var prompts = [String]()
            let (initial, bond) = try await handshake.pair(
                ticket: mode == 1 ? peer.ticket : nil, previous: nil, clientName: "iPhone",
                nextStatus: { peer.confirmation }, prompt: { prompts.append($0) })
            XCTAssertEqual(prompts.count, mode == 1 ? 0 : 1)
            XCTAssertEqual(peer.mode, mode)
            XCTAssertEqual(bond.key, peer.master)
            XCTAssertEqual(bond.bondID, peer.bondID)
            try peer.checkFrames(initial)
            let restored = try await handshake.resume(bond)
            try peer.checkFrames(restored)
        }
    }

    @MainActor func testBLEFileFragmentsBusyAndPaging() async throws {
        let frame = try EFSFrame(2, "/assets/示例.txt", offset: 0, count: 168, body: Data()).request
        let id = frame.subdata(in: 8..<12)
        var reply = Data(frame.prefix(32))
        reply[16] = 168
        reply[28] = 0
        reply += Data(0...167)
        var received = Data(), offset = 0, busy = true
        let result = try await BLEFileFrame.exchange(frame, maxPlain: 20, send: { part in
            XCTAssertLessThanOrEqual(part.count, 20)
            XCTAssertEqual(part.prefix(4), id)
            XCTAssertEqual(part.leValue(4, 2), frame.count)
            XCTAssertEqual(part.leValue(6, 2), received.count)
            received.append(part.dropFirst(8))
        }, select: { selection in
            XCTAssertEqual(selection.prefix(4), id)
            offset = selection.leValue(4, 2)
        }, read: {
            if busy { busy = false; return id + Data(count: 5) }
            return id + Data([200, 0, UInt8(offset), 0, 1]) + reply.dropFirst(offset).prefix(11)
        })
        XCTAssertEqual(received, frame)
        XCTAssertEqual(result, reply)
    }

    @MainActor func testBLERejectsOversizeAndCrossDirectoryWriteBeforeSending() async throws {
        let target = Data("/other/file".utf8)
        let invalid = [
            try EFSFrame(3, "/file", offset: 65535, count: 2, body: Data([1, 2])),
            try EFSFrame(20, "/a/.epass-upload-1", offset: 0, count: target.count, body: target)
        ]
        for frame in invalid {
            do {
                _ = try await BLEFileFrame.exchange(frame.request, maxPlain: 105,
                    send: { _ in XCTFail("Invalid request sent") }, select: { _ in XCTFail() }, read: { Data() })
                XCTFail("Expected a rejected request")
            } catch is BLEFailure {}
        }
    }

    func testWiFiBatchTableAndStrictReceiptValidation() throws {
        let first = try EFSFrame(2, "/a", offset: 0, count: 3, body: Data())
        let second = try EFSFrame(2, "/a", offset: 3, count: 1, body: Data())
        let frames = [first, second]
        let request = EFSFrame.encodeBatch(frames)
        XCTAssertEqual(request, Data([2, 0, 34, 0, 34, 0]) + first.request + second.request)
        func part(_ frame: EFSFrame, next: UInt8, bytes: [UInt8]) -> Data {
            var reply = Data(frame.request.prefix(32))
            reply[16] = next
            reply[28] = 0
            return Data([UInt8(32 + bytes.count), 0]) + reply + Data(bytes)
        }
        let a = part(first, next: 3, bytes: [1, 2, 3]), b = part(second, next: 4, bytes: [4])
        XCTAssertEqual(try EFSFrame.decodeBatch(frames, reply: a + b, reading: true), Data([1, 2, 3, 4]))
        for bad in [a, b + a, a + b + b, a + b.dropLast(), a + part(second, next: 3, bytes: [4])] {
            XCTAssertThrowsError(try EFSFrame.decodeBatch(frames, reply: bad, reading: true))
        }
    }
}

/// In-memory v1 peer. No central manager, Keychain, network or persistent bond.
private final class TestPeer {
    let ticket = Data(1...16), bondID = Data(91...98)
    let address = Data([2, 0, 0, 0, 18, 52]), ns = Data(20...35)
    var key = P256.KeyAgreement.PrivateKey()
    var server: Data { key.publicKey.x963Representation }
    var client = Data(), nc = Data(), master = Data(), confirmation = Data()
    var mode: UInt8 = 0
    var session = Data(), salt = Data()

    func derive(_ extra: Data, info: Data, count: Int) throws -> Data {
        let remote = try P256.KeyAgreement.PublicKey(x963Representation: client)
        let secret = try key.sharedSecretFromKeyAgreement(with: remote)
        let input = secret.withUnsafeBytes { SymmetricKey(data: Data($0) + extra) }
        return HKDF<SHA256>.deriveKey(inputKeyMaterial: input, salt: nc + ns, info: info,
                                      outputByteCount: count).withUnsafeBytes { Data($0) }
    }

    func tag(_ label: String, _ id: Data = Data()) -> Data {
        let bytes = Data(label.utf8) + id + nc + ns
        let key = SymmetricKey(data: session.suffix(32))
        return Data(HMAC<SHA256>.authenticationCode(for: bytes, using: key)).prefix(16)
    }

    func exchange(_ request: Data) async throws -> Data {
        switch (request.first, request.count) {
        case (0x20, 75):
            mode = request[2]
            client = request.subdata(in: 3..<68)
            let digest = SHA256.hash(data: Data("epass-ble-commit-v1".utf8) + server + client + ns)
            return Data([0x21, mode]) + server + Data(digest)
        case (0x22, 17):
            nc = Data(request.suffix(16))
            return Data([0x23]) + ns
        case (0x24, 25):
            let info = Data("epass-ble-pair-v1".utf8) + Data([mode]) + address + client + server
            let keys = try derive(mode == 1 ? ticket : Data(), info: info, count: 100)
            master = keys.prefix(32)
            session = keys.subdata(in: 32..<96)
            salt = Data(keys.suffix(4))
            XCTAssertEqual(request.suffix(16), tag("PAIR-C2S"))
            confirmation = Data([0x25, 0]) + bondID + tag("PAIR-S2C", bondID)
            return mode == 1 ? confirmation : Data([0x25, 1])
        case (0x10, 91):
            XCTAssertEqual(request.subdata(in: 2..<10), bondID)
            key = P256.KeyAgreement.PrivateKey()
            client = Data(request.suffix(65))
            nc = request.subdata(in: 10..<26)
            salt = Data([1, 2, 3, 4])
            let info = Data("epass-ble-resume-v1".utf8) + address + bondID + client + server + salt
            session = try derive(master, info: info, count: 64)
            return Data([0x11, 0]) + salt + ns + server + tag("S2C")
        case (0x12, 17):
            XCTAssertEqual(request.suffix(16), tag("C2S"))
            return Data([0x13, 0])
        default: throw BLEFailure("Unexpected handshake frame")
        }
    }

    func checkFrames(_ cipher: BLECipher) throws {
        let request = Data("power-status".utf8)
        let frame = try cipher.seal(request, channel: 4)
        let counter = Data([1, 0, 0, 0])
        let combined = Data([0, 4, 0, 0]) + salt + counter + frame.dropFirst(4)
        let box = try AES.GCM.SealedBox(combined: combined)
        XCTAssertEqual(try AES.GCM.open(box, using: SymmetricKey(data: session.prefix(16)),
                                        authenticating: Data([0, 4]) + counter), request)
        let value = Data("OK ready".utf8)
        for channel: UInt8 in [3, 4, 5, 9] {
            let nonce = try AES.GCM.Nonce(data: Data([1, channel, 0, 0]) + salt + counter)
            let key = SymmetricKey(data: session.subdata(in: 16..<32))
            let sealed = try AES.GCM.seal(value, using: key, nonce: nonce, authenticating: Data([1, channel]) + counter)
            let packet = counter + sealed.ciphertext + sealed.tag
            var damaged = packet
            damaged[5] ^= 1
            XCTAssertThrowsError(try cipher.open(damaged, channel: channel))
            XCTAssertEqual(try cipher.open(packet, channel: channel), value)
            // Only the control characteristic may return a cached receipt.
            if channel == 4 { XCTAssertEqual(try cipher.open(packet, channel: 4), value) }
            else { XCTAssertThrowsError(try cipher.open(packet, channel: channel)) }
        }
    }
}
