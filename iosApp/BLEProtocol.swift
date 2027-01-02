import CryptoKit
import Foundation
import Security

struct BLEFailure: LocalizedError {
    let message: String
    var errorDescription: String? { message }

    init(_ message: String) { self.message = message }
}

private func validDeviceID(_ text: String) -> Bool {
    text.utf8.count == 12 && text.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
}

/// Only keep tickets in memory between the QR scan and authentication.
struct BLEPairCode {
    let id: String
    let ticket: Data

    init(_ text: String) throws {
        let invalid = BLEFailure("请扫描通行证上的蓝牙配对二维码")
        let prefix = "https://epnext.iccmc.cc/pair#"
        guard text.hasPrefix(prefix), text.utf8.count <= 8192 else { throw invalid }
        var fields: [String: String] = [:]
        for item in text.dropFirst(prefix.count).split(separator: "&", omittingEmptySubsequences: false) {
            let pair = item.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard pair.count == 2,
                  pair[0].wholeMatch(of: #/[a-zA-Z0-9._~-]+/#) != nil,
                  fields[String(pair[0])] == nil,
                  pair[1].wholeMatch(of: #/(?:[a-zA-Z0-9._~-]|%[a-fA-F0-9]{2})*/#) != nil,
                  let value = pair[1].removingPercentEncoding else { throw invalid }
            fields[String(pair[0])] = value
        }
        guard fields["v"] == "1", fields["mode"] == "ble",
              fields["url"] == nil, fields["ssid"] == nil, fields["psk"] == nil,
              let id = fields["id"]?.lowercased(), validDeviceID(id),
              let raw = fields["ticket"], raw.wholeMatch(of: #/[A-Za-z0-9_-]{22}/#) != nil
        else { throw invalid }
        let encoded = raw.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/") + "=="
        guard let decoded = Data(base64Encoded: encoded), decoded.count == 16,
              decoded.base64EncodedString() == encoded else { throw invalid }
        self.id = id
        ticket = decoded
    }
}

struct BLEHello {
    let id: String
    let address: Data
    let name: String
    let defaultName: String
    let pairable: Bool
    let rescue: Bool

    init(_ data: Data) throws {
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              (json["v"] ?? json["ver"]) as? Int == 1,
              let id = (json["id"] as? String)?.lowercased(), validDeviceID(id)
        else { throw BLEFailure("设备 HELLO 响应无效") }
        self.id = id
        let bytes = Array(id.utf8)
        address = Data(stride(from: 0, to: 12, by: 2).compactMap {
            UInt8(String(decoding: bytes[$0...($0 + 1)], as: UTF8.self), radix: 16)
        })
        let base = json["default_name"] as? String ?? ""
        defaultName = base.isEmpty ? "EPASS-" + id.suffix(4).uppercased() : base
        let alias = (json["name"] ?? json["alias"]) as? String ?? ""
        name = alias.isEmpty ? defaultName : alias
        pairable = json["pairable"] as? Bool == true
        rescue = json["rescue"] as? Bool == true
    }
}

/// One Keychain item per verified device. Only read public metadata during discovery.
struct BLEBond: Codable {
    let deviceID: String
    let bondID: Data
    let key: Data

    private static let service = "cc.iccmc.epassnext.manager.bluetooth.v1"

    private static func query(_ id: String? = nil) -> [CFString: Any] {
        var query: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: service]
        if let id { query[kSecAttrAccount] = id }
        return query
    }

    static func peripherals() -> [UUID: String] {
        var request = query()
        request[kSecMatchLimit] = kSecMatchLimitAll
        request[kSecReturnAttributes] = true
        var items: CFTypeRef?
        guard SecItemCopyMatching(request as CFDictionary, &items) == errSecSuccess,
              let rows = items as? [[CFString: Any]] else { return [:] }
        var result: [UUID: String] = [:]
        for row in rows {
            if let id = row[kSecAttrAccount] as? String, let label = row[kSecAttrLabel] as? String,
               let uuid = UUID(uuidString: label) { result[uuid] = id }
        }
        return result
    }

    static func read(_ id: String) throws -> BLEBond? {
        var request = query(id)
        request[kSecReturnData] = true
        var item: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let bytes = item as? Data,
              let record = try? JSONDecoder().decode(BLEBond.self, from: bytes),
              record.deviceID == id, record.bondID.count == 8, record.key.count == 32
        else { throw BLEFailure("无法读取蓝牙绑定，请解锁手机后重试或重新扫码配对") }
        return record
    }

    func save(peripheral: UUID) throws {
        let key = Self.query(deviceID)
        let attributes: [CFString: Any] = [kSecValueData: try JSONEncoder().encode(self),
                                          kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
                                          kSecAttrLabel: peripheral.uuidString]
        var status = SecItemUpdate(key as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(key.merging(attributes) { _, new in new } as CFDictionary, nil)
        }
        guard status == errSecSuccess else {
            throw BLEFailure("手机未能保存蓝牙绑定，通行证可能已配对。请解锁手机并检查存储空间后重新配对")
        }
    }

    static func delete(_ id: String) throws {
        let status = SecItemDelete(query(id) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw BLEFailure("未能清除蓝牙绑定，请解锁手机后重试")
        }
    }
}

extension Data {
    static func bleLE<T: FixedWidthInteger>(_ value: T) -> Data {
        Swift.withUnsafeBytes(of: value.littleEndian) { Data($0) }
    }

    func bleRead<T: FixedWidthInteger>(_ type: T.Type, at offset: Int = 0) -> T {
        withUnsafeBytes { T(littleEndian: $0.loadUnaligned(fromByteOffset: offset, as: T.self)) }
    }

    fileprivate func matches(_ other: Data) -> Bool {
        guard count == other.count, !isEmpty else { return false }
        return withUnsafeBytes { (lhs: UnsafeRawBufferPointer) in
            other.withUnsafeBytes { (rhs: UnsafeRawBufferPointer) in
                timingsafe_bcmp(lhs.baseAddress!, rhs.baseAddress!, lhs.count) == 0
            }
        }
    }
}

/// v1 has independent counters per characteristic and direction. No cleartext fallback.
final class BLECipher {
    private let outgoing: SymmetricKey
    private let incoming: SymmetricKey
    private let salt: Data
    private var sent = [UInt8: UInt32]()
    private var received = [UInt8: UInt32]()
    private var cachedControl: (packet: Data, value: Data)?

    init(keys: Data, salt: Data) {
        outgoing = SymmetricKey(data: keys.prefix(16))
        incoming = SymmetricKey(data: keys.dropFirst(16).prefix(16))
        self.salt = salt
    }

    func seal(_ bytes: Data, channel: UInt8) throws -> Data {
        let sequence = (sent[channel] ?? 0) + 1
        guard sequence < .max else { throw BLEFailure("蓝牙会话序号耗尽，请重新连接") }
        let counter = Data.bleLE(sequence)
        let nonce = try AES.GCM.Nonce(data: Data([0, channel, 0, 0]) + salt + counter)
        let box = try AES.GCM.seal(bytes, using: outgoing, nonce: nonce,
                                   authenticating: Data([0, channel]) + counter)
        sent[channel] = sequence
        return counter + box.ciphertext + box.tag
    }

    func open(_ packet: Data, channel: UInt8) throws -> Data {
        guard packet.count >= 20 else { throw BLEFailure("蓝牙报文过短") }
        let sequence = packet.bleRead(UInt32.self)
        // The control characteristic can still be returning its previous BUSY response.
        if channel == 4, let cachedControl, packet == cachedControl.packet { return cachedControl.value }
        guard sequence > (received[channel] ?? 0), sequence < .max else {
            throw BLEFailure("蓝牙报文序号无效")
        }
        let counter = packet.prefix(4)
        let nonce = try AES.GCM.Nonce(data: Data([1, channel, 0, 0]) + salt + counter)
        let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: packet.dropFirst(4).dropLast(16),
                                         tag: packet.suffix(16))
        let plain = try AES.GCM.open(box, using: incoming, authenticating: Data([1, channel]) + counter)
        received[channel] = sequence
        if channel == 4 { cachedControl = (packet, plain) }
        return plain
    }
}

struct BLEAuthError: LocalizedError {
    let code: UInt8

    var errorDescription: String? {
        switch code {
        case 1: return "设备未开启配对窗口"
        case 2: return "通行证尚未进入齿轮救援"
        case 3: return "身份认证失败"
        case 4: return "设备不认识本机绑定"
        case 5: return "设备端已拒绝配对"
        case 6: return "等待设备确认超时"
        case 7: return "认证失败次数过多，请稍后再试"
        case 8: return "配对报文或 MTU 无效"
        default: return "未知认证错误（\(code)）"
        }
    }

    static func check(_ data: Data) throws {
        if data.count >= 2, data.first == 0x7f { throw BLEAuthError(code: data[1]) }
    }
}

/// Protocol layout matches BleSecurity.kt. Each handshake creates a fresh P-256 key.
@MainActor
struct BLEHandshake {
    let hello: BLEHello
    let exchange: (Data) async throws -> Data

    private static func nonce() -> Data {
        SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
    }

    private static func derive(privateKey: P256.KeyAgreement.PrivateKey, peer: Data, extra: Data,
                               salt: Data, info: Data, length: Int) throws -> Data {
        let pub = try P256.KeyAgreement.PublicKey(x963Representation: peer)
        let secret = try privateKey.sharedSecretFromKeyAgreement(with: pub)
        let material = secret.withUnsafeBytes { SymmetricKey(data: Data($0) + extra) }
        return HKDF<SHA256>.deriveKey(inputKeyMaterial: material, salt: salt, info: info,
                                      outputByteCount: length).withUnsafeBytes { Data($0) }
    }

    private static func tag(_ key: Data, _ label: String, _ bytes: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data(label.utf8) + bytes,
                                             using: SymmetricKey(data: key))).prefix(16)
    }

    func resume(_ bond: BLEBond) async throws -> BLECipher {
        let key = P256.KeyAgreement.PrivateKey()
        let client = key.publicKey.x963Representation
        let nc = Self.nonce()
        let ack = try await exchange(Data([0x10, 1]) + bond.bondID + nc + client)
        try BLEAuthError.check(ack)
        guard ack.count == 103, ack.starts(with: [0x11, 0]) else { throw BLEFailure("恢复绑定回复无效") }
        let salt = ack.subdata(in: 2..<6)
        let ns = ack.subdata(in: 6..<22)
        let server = ack.subdata(in: 22..<87)
        let info = Data("epass-ble-resume-v1".utf8) + hello.address + bond.bondID + client + server + salt
        let keys = try Self.derive(privateKey: key, peer: server, extra: bond.key, salt: nc + ns,
                                   info: info, length: 64)
        let confirm = keys.suffix(32)
        guard Self.tag(confirm, "S2C", nc + ns).matches(ack.suffix(16)) else { throw BLEAuthError(code: 3) }
        let result = try await exchange(Data([0x12]) + Self.tag(confirm, "C2S", nc + ns))
        try BLEAuthError.check(result)
        guard result == Data([0x13, 0]) else { throw BLEFailure("设备未确认恢复绑定") }
        return BLECipher(keys: keys, salt: salt)
    }

    func pair(ticket: Data?, previous: Data?, clientName: String,
              nextStatus: () async throws -> Data, prompt: (String) -> Void) async throws -> (BLECipher, BLEBond) {
        let mode: UInt8
        if ticket != nil { mode = 1 }
        else if hello.rescue { mode = 3 }
        else if hello.pairable { mode = 2 }
        else { throw BLEFailure("请在通行证上选择「设置 → 连接与设备 → 蓝牙与设备 → 配对新设备」") }

        let key = P256.KeyAgreement.PrivateKey()
        let client = key.publicKey.x963Representation
        let name = Data(clientName.utf8)
        guard (1...24).contains(name.count) else { throw BLEFailure("手机名称长度无效") }
        let commit = try await exchange(Data([0x20, 1, mode]) + client + Data([UInt8(name.count)]) + name)
        try BLEAuthError.check(commit)
        guard commit.count == 99, commit.starts(with: [0x21, mode]) else { throw BLEFailure("配对承诺格式错误") }
        let server = commit.subdata(in: 2..<67)
        let nc = Self.nonce()
        let reveal = try await exchange(Data([0x22]) + nc)
        try BLEAuthError.check(reveal)
        guard reveal.count == 17, reveal.first == 0x23 else { throw BLEFailure("配对校验信息无效") }
        let ns = reveal.suffix(16)
        let digest = SHA256.hash(data: Data("epass-ble-commit-v1".utf8) + server + client + ns)
        guard Data(digest).matches(commit.suffix(32)) else { throw BLEFailure("配对承诺校验失败") }

        let info = Data("epass-ble-pair-v1".utf8) + Data([mode]) + hello.address + client + server
        let keys = try Self.derive(privateKey: key, peer: server, extra: ticket ?? Data(),
                                   salt: nc + ns, info: info, length: 100)
        if mode == 2 {
            let value = Data("epass-ble-nc-v1".utf8) + hello.address + client + server + nc + ns
            let number = SHA256.hash(data: value).prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
            let code = String(format: "%06u", number % 1_000_000)
            prompt("请核对设备屏幕上的 6 位配对码：\(code.prefix(3)) \(code.suffix(3))\n一致后，用通行证侧键选择「确认配对」")
        } else if mode == 3 {
            prompt("通行证已进入齿轮救援，请在 15 秒内短按一次设备电源键确认配对。")
        }
        let confirmation = keys.subdata(in: 64..<96)
        let clientTag = Self.tag(confirmation, "PAIR-C2S", nc + ns)
        let deadline = ContinuousClock.now.advanced(by: .seconds(35))
        var status = try await exchange(Data([0x24]) + (previous ?? Data(count: 8)) + clientTag)
        while status == Data([0x25, 1]) {
            guard ContinuousClock.now < deadline else { throw BLEAuthError(code: 6) }
            status = try await nextStatus()
        }
        try BLEAuthError.check(status)
        guard status.count == 26, status.starts(with: [0x25, 0]) else { throw BLEFailure("配对结果无效") }
        let bondID = status.subdata(in: 2..<10)
        guard Self.tag(confirmation, "PAIR-S2C", bondID + nc + ns).matches(status.suffix(16)) else {
            throw BLEFailure("设备配对标签校验失败")
        }
        let bond = BLEBond(deviceID: hello.id, bondID: bondID, key: keys.prefix(32))
        return (BLECipher(keys: keys.subdata(in: 32..<64), salt: keys.suffix(4)), bond)
    }
}
