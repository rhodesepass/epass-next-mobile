import Foundation
import zlib

enum StreetFailure: String, LocalizedError {
    case details = "请检查昵称和签名的长度，并移除控制字符。"
    case corrupt = "名片校验失败，请重新读取。"
    case status = "通行证返回的状态无效，请刷新。"
    case verify = "名片回读不一致，请刷新后核对。"
    case disconnected = "连接已更改，请重新打开擦身通信。"
    var errorDescription: String? { rawValue }
}

private extension Data {
    init(hex: String, count: Int) throws {
        guard hex.utf8.count == 2 * count, hex.allSatisfy(\.isHexDigit) else { throw StreetFailure.corrupt }
        self.init(capacity: count)
        var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2)
            guard let byte = UInt8(hex[i..<j], radix: 16) else { throw StreetFailure.corrupt }
            append(byte)
            i = j
        }
    }

    var hex: String { map { String(format: "%02x", $0) }.joined() }

    var cardCRC: UInt16 {
        var crc: UInt16 = 0xffff
        for byte in self {
            crc ^= UInt16(byte) << 8
            for _ in 0..<8 { crc = (crc << 1) ^ (crc & 0x8000 != 0 ? 0x1021 : 0) }
        }
        return crc
    }

    // Raw DEFLATE (no zlib header). One extra byte detects oversized decoded frames.
    func cardDeflate(encode: Bool) throws -> Data {
        var stream = z_stream()
        let status = encode
            ? deflateInit2_(&stream, Z_BEST_COMPRESSION, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY,
                            ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
            : inflateInit2_(&stream, -15, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard status == Z_OK else { throw StreetFailure.corrupt }
        defer {
            if encode { deflateEnd(&stream) } else { inflateEnd(&stream) }
        }
        var output = Data(count: 469)
        let result = withUnsafeBytes { src in
            output.withUnsafeMutableBytes { dst in
                stream.next_in = UnsafeMutablePointer(mutating: src.bindMemory(to: UInt8.self).baseAddress)
                stream.avail_in = uInt(src.count)
                stream.next_out = dst.bindMemory(to: UInt8.self).baseAddress
                stream.avail_out = uInt(dst.count)
                return encode ? deflate(&stream, Z_FINISH) : inflate(&stream, Z_FINISH)
            }
        }
        guard result == Z_STREAM_END, stream.avail_in == 0, stream.total_out <= 468 else {
            throw StreetFailure.corrupt
        }
        return output.prefix(Int(stream.total_out))
    }
}

struct StreetCard: Equatable, Identifiable {
    var id = newID()
    var name = ""
    var bio = ""
    var icon = BadgePixels()

    static func newID() -> String { String(format: "%016llx", UInt64.random(in: 1...UInt64.max)) }
    var bioLimit: Int { icon.bytes.count == 2 ? 240 : 153 }
    var valid: Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        name.utf8.count <= 48 && bio.utf8.count <= bioLimit &&
        !(name + bio).unicodeScalars.contains { $0.properties.generalCategory == .control }
    }

    func encode() throws -> Data {
        let peer = try Data(hex: id, count: 8)
        guard valid, peer.contains(where: { $0 != 0 }) else { throw StreetFailure.details }
        var raw = Data([icon.bytes.count == 2 ? 0 : 1, UInt8(name.utf8.count), UInt8(bio.utf8.count)])
        raw.append(contentsOf: name.utf8)
        raw.append(contentsOf: bio.utf8)
        raw.append(icon.bytes)
        let compressed = try? raw.cardDeflate(encode: true)
        let useCompressed = (compressed?.count ?? raw.count) < raw.count
        var frame = Data([2, useCompressed ? 2 : 0])
        frame.append(peer)
        frame.append(useCompressed ? (compressed ?? raw) : raw)
        let crc = frame.cardCRC
        frame.append(UInt8(truncatingIfNeeded: crc))
        frame.append(UInt8(crc >> 8))
        return frame
    }

    static func decode(_ frame: Data) throws -> StreetCard {
        guard (14...480).contains(frame.count), frame[0] == 2, frame[1] <= 3,
              frame.dropLast(2).cardCRC == UInt16(frame[frame.count - 2]) | UInt16(frame[frame.count - 1]) << 8,
              frame[2..<10].contains(where: { $0 != 0 }) else { throw StreetFailure.corrupt }
        var body = frame.subdata(in: 10..<(frame.count - 2))
        if frame[1] & 2 != 0 { body = try body.cardDeflate(encode: false) }
        guard body.count >= 5, body[0] <= 1 else { throw StreetFailure.corrupt }
        let nameEnd = 3 + Int(body[1]), bioEnd = nameEnd + Int(body[2])
        guard body.count == bioEnd + (body[0] == 0 ? 2 : 264),
              let name = String(data: body[3..<nameEnd], encoding: .utf8),
              let bio = String(data: body[nameEnd..<bioEnd], encoding: .utf8),
              let icon = BadgePixels(bytes: body[bioEnd...]) else { throw StreetFailure.corrupt }
        let card = StreetCard(id: frame[2..<10].hex, name: name, bio: bio, icon: icon)
        guard card.valid else { throw StreetFailure.corrupt }
        return card
    }
}

struct StreetEncounter: Identifiable, Decodable {
    var id: String { card.id }
    let card: StreetCard
    let time: Int64
    let count, signal: Int

    enum CodingKeys: String, CodingKey {
        case peer = "peer_id", name, bio, kind = "icon_kind", palette, pixels, preset = "preset_id", ts, count, rssi
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let peer = try Data(hex: c.decode(String.self, forKey: .peer), count: 8)
        guard peer.contains(where: { $0 != 0 }) else { throw StreetFailure.corrupt }
        let kind = c.contains(.kind) ? try c.decode(Int.self, forKey: .kind) : 0
        let icon: BadgePixels
        switch kind {
        case 0:
            icon = BadgePixels(preset: try c.decodeIfPresent(UInt16.self, forKey: .preset) ?? 0)
        case 1:
            let palette = try c.decode([UInt16].self, forKey: .palette)
            guard palette.count == 4 else { throw StreetFailure.corrupt }
            var bytes = Data()
            for rgb in palette { bytes.append(contentsOf: [UInt8(truncatingIfNeeded: rgb), UInt8(rgb >> 8)]) }
            bytes.append(try Data(hex: c.decode(String.self, forKey: .pixels), count: 256))
            guard let badge = BadgePixels(bytes: bytes) else { throw StreetFailure.corrupt }
            icon = badge
        default: throw StreetFailure.corrupt
        }
        let name = try c.decode(String.self, forKey: .name)
        let bio = c.contains(.bio) ? try c.decode(String.self, forKey: .bio) : ""
        card = StreetCard(id: peer.hex, name: name, bio: bio, icon: icon)
        guard card.valid else { throw StreetFailure.corrupt }
        time = (try? c.decode(Int64.self, forKey: .ts)) ?? 0
        count = (try? c.decode(Int.self, forKey: .count)) ?? 1
        signal = (try? c.decode(Int.self, forKey: .rssi)) ?? 0
    }
}

struct StreetInbox {
    var entries: [StreetEncounter] = []
    var failed = 0
    var incompleteTail = false
    var limited = false

    init(_ data: Data = Data()) {
        var all = [StreetEncounter]()
        let decoder = JSONDecoder()
        for row in data.split(whereSeparator: { $0 == 10 || $0 == 13 }) {
            let line = String(decoding: row, as: UTF8.self).trimmingCharacters(in: .whitespaces)
            guard !line.isEmpty else { continue }
            do {
                guard String(data: row, encoding: .utf8) != nil else { throw StreetFailure.corrupt }
                all.append(try decoder.decode(StreetEncounter.self, from: row))
            } catch {
                failed += 1
                incompleteTail = row.endIndex == data.endIndex && !line.hasSuffix("}")
            }
        }
        // Ignore a damaged later record before de-duplicating its older valid counterpart.
        var seen = Set<String>()
        for item in all.sorted(by: { $0.time > $1.time }) where seen.insert(item.id).inserted {
            guard entries.count < 64 else { limited = true; break }
            entries.append(item)
        }
    }
}

struct StreetStatus: Decodable {
    let mode: String
    let configured, enabled, confirmed: Bool
    let peer_id, rf: String
    let unread: Int
}

@MainActor
struct StreetSession {
    let link: DeviceLink
    let deviceID: String

    private func send(_ command: String) async throws -> String {
        try Task.checkCancellation()
        guard link.connected, !deviceID.isEmpty, link.identity?["device_id"] as? String == deviceID else {
            throw StreetFailure.disconnected
        }
        return try await link.command(command)
    }

    func status(_ command: String = "ble-pass-status") async throws -> StreetStatus {
        let reply = try await send(command)
        guard let status = try? JSONDecoder().decode(StreetStatus.self, from: Data(reply.utf8)) else {
            throw StreetFailure.status
        }
        return status
    }

    func readCard() async throws -> Data {
        var frame = Data()
        var total = 0
        repeat {
            let reply = try await send("ble-pass-read \(frame.count)")
            let parts = reply.split(separator: " ", maxSplits: 1)
            guard parts.count == 2, let size = Int(parts[0]), (14...480).contains(size),
                  total == 0 || total == size, let chunk = Data(base64Encoded: String(parts[1])),
                  (1...108).contains(chunk.count), chunk.count + frame.count <= size else { throw StreetFailure.corrupt }
            frame.append(chunk)
            total = size
        } while frame.count < total
        return frame
    }

    func writeCard(_ card: StreetCard) async throws -> StreetStatus {
        struct Ack: Decodable { let staged: Int }
        let frame = try card.encode()
        for start in stride(from: 0, to: frame.count, by: 108) {
            let end = min(start + 108, frame.count)
            let chunk = frame[start..<end].base64EncodedString()
            let reply = try await send("ble-pass-put \(start) b64:\(chunk)")
            guard let ack = try? JSONDecoder().decode(Ack.self, from: Data(reply.utf8)), ack.staged == end else {
                throw StreetFailure.corrupt
            }
        }
        let updated = try await status("ble-pass-commit \(frame.count)")
        guard updated.configured, updated.peer_id.lowercased() == card.id,
              try await readCard() == frame else { throw StreetFailure.verify }
        return updated
    }
}
