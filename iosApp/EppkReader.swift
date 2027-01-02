import Foundation
import CryptoKit
import zlib

private let corrupt = PassIssue("软件包不完整或已损坏，请重新获取。")
private let invalid = PassIssue("软件包格式无效，请选择 ePass 的 .eppk 文件。")
private let configError = PassIssue("应用配置无效，请检查 appconfig.json。")

extension String {
    func packageMatches(_ pattern: String) -> Bool {
        range(of: "\\A(?:\(pattern))\\z", options: .regularExpression) != nil
    }
    var eppkVersion: Bool { utf8.count <= 64 && packageMatches("[0-9]+(?:[.][0-9]+)*-r[0-9]+") }
    var packageUUID: String? {
        guard let uuid = UUID(uuidString: self), uuid.uuidString.lowercased() == lowercased() else { return nil }
        return lowercased()
    }
}

func packageInteger(_ value: Any?) -> Int? {
    guard let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
          !["d", "f"].contains(String(cString: n.objCType)) else { return nil }
    return Int(n.stringValue)
}

struct PackageCompatibility: Equatable {
    let platforms: Set<String>
    let arch: String
    let abi: Set<Int>

    init(_ platforms: [String], _ arch: String, _ abi: [Int], firmware: Bool = false) throws {
        guard !platforms.isEmpty, platforms.count == Set(platforms).count, abi.count == Set(abi).count,
              platforms.allSatisfy({ $0.packageMatches("[a-z][a-z0-9_-]{0,31}") }),
              arch.packageMatches("[a-z0-9][a-z0-9_-]{0,31}"),
              firmware ? (abi.isEmpty && platforms.count == 1) :
                (!abi.isEmpty && abi.allSatisfy { (1...65535).contains($0) } && abi.max()! - abi.min()! < 256)
        else { throw PassIssue("软件包的平台、架构或 ABI 声明无效。") }
        self.platforms = Set(platforms)
        self.arch = arch
        self.abi = Set(abi)
    }

    func check(_ config: [String: Any]) throws {
        for (key, value) in config {
            switch key {
            case "platforms":
                guard let list = value as? [String], list.count == platforms.count, Set(list) == platforms else { throw configError }
            case "arch":
                guard value as? [String] == [arch] else { throw configError }
            case "abi":
                guard let list = value as? [Any], list.count == abi.count, Set(list.compactMap(packageInteger)) == abi else { throw configError }
            default: throw configError
            }
        }
    }

    var label: String {
        "\(platforms.sorted().joined(separator: " / ")) · \(arch) · ABI \(abi.sorted().map(String.init).joined(separator: ", "))"
    }
}

struct Eppk {
    let id, package, version: String
    let compatibility: PackageCompatibility
    var name, description: String
    var uuid: String?
    var sd = false
    var icon: Data?

    var displayVersion: String { uuid == nil ? version : version.components(separatedBy: "-r")[0] }

    fileprivate mutating func configure(_ raw: Data, files: [PackageEntry]) throws -> String {
        guard String(data: raw, encoding: .utf8) != nil, let config = try? objectJSON(raw) else { throw configError }
        func text(_ key: String) throws -> String {
            guard let value = config[key] else { return "" }
            guard let string = value as? String, !string.contains("\0") else { throw configError }
            return string
        }
        let release = packageInteger(config["app_ver"]).map(String.init) ?? (config["app_ver"] as? String ?? "")
        let type = try text("type")
        guard packageInteger(config["version"]) == 2, release.count <= 31,
              release == version.components(separatedBy: "-r")[0], ["fg", "fg_ext", "bg"].contains(type),
              let identifier = try text("uuid").packageUUID else { throw configError }
        if let value = config["compatibility"] {
            guard let map = value as? [String: Any] else { throw configError }
            try compatibility.check(map)
        }
        if let value = config["extensions"] {
            guard let array = value as? [String], !array.contains("") else { throw configError }
        }
        let exe = config["executable"]
        let path = (exe as? [String: Any])?["file"] as? String ?? exe as? String
        guard let path, !path.contains("/"), files.contains(where: { $0.path == path && $0.executable && $0.size > 0 }) else {
            throw configError
        }
        let image = try text("icon")
        guard image.isEmpty || files.contains(where: { $0.path == image }) else { throw configError }
        let title = try text("name"), summary = try text("description")
        name = title.isEmpty ? id : title
        description = summary.isEmpty ? "(无描述)" : summary
        uuid = identifier
        sd = type != "bg"
        return image
    }

    static func parse(_ data: Data) throws -> Self {
        guard (1...(256 << 20)).contains(data.count) else { throw PassIssue("软件包为空或超过 256 MiB。") }
        return try data.withUnsafeBytes { (buffer: UnsafeRawBufferPointer) -> Self in
            let reader = try PackageStream(buffer)
            guard try reader.read(8) == Data("ADB.pckg".utf8) else { throw invalid }
            let size = try reader.word()
            guard (12...(2 << 20)).contains(size) else { throw invalid }
            let bytes = try reader.read(size - 4)
            try reader.padding(size)
            guard bytes[0] == 0 else { throw invalid }
            let root = try AdbObject(bytes, bytes.leValue(4, 4))
            let header = try root.object(1)
            try header.verifyID()
            guard root[3] == 0, root[4] == 0, (16...18).allSatisfy({ header[$0] == 0 }) else { throw invalid }
            let abi = try header.object(15).abis()
            let pkg = try header.text(1), version = try header.text(2, 64)
            guard version.eppkVersion else { throw invalid }
            let (base, files) = try root.object(2).entries(package: pkg)
            let id = String(base.split(separator: "/")[1])
            guard header[21] != 0 else { throw PassIssue("软件包未声明支持的平台。") }
            let tags = try header.object(21)
            let prefix = "epass-platform-"
            let platforms = try tags.indices.map { i -> String in
                let tag = try tags.text(i)
                guard tag.hasPrefix(prefix) else { throw invalid }
                return String(tag.dropFirst(prefix.count))
            }
            let support = try PackageCompatibility(platforms, header.text(5), abi)
            var item = try Eppk(id: id, package: pkg, version: version, compatibility: support,
                                name: id, description: header.text(4, 256 << 10))
            let app = base.hasPrefix("app/")
            var iconPath = ""
            try reader.verify(files, app: app, iconPath: &iconPath, item: &item)
            guard !app || item.uuid != nil else { throw configError }
            // The icon may precede appconfig.json. Re-read without holding all files in memory.
            if !iconPath.isEmpty, item.icon == nil, files.contains(where: { $0.path == iconPath && (1...(2 << 20)).contains($0.size) }) {
                let second = try PackageStream(buffer)
                _ = try second.read(8 + size)
                try second.padding(size)
                try second.verify(files, app: app, iconPath: &iconPath, item: &item)
            }
            return item
        }
    }
}

private struct PackageEntry {
    let path: String
    let dir, index, size: Int
    let executable: Bool
    let hash: Data
}

/// An apk-tools v3 ADB value stores a type nibble and a 28-bit offset.
private struct AdbObject {
    let bytes: Data
    let start, size: Int
    var indices: Range<Int> { 1..<(size + 1) }

    init(_ bytes: Data, _ value: Int) throws {
        let start = value & 0xfffffff
        guard (13...14).contains(value >> 28), start >= 8, start % 4 == 0, start + 4 <= bytes.count else { throw invalid }
        let count = bytes.leValue(start, 4)
        guard (1...16385).contains(count), count <= (bytes.count - start) / 4 else { throw invalid }
        self.start = start
        self.size = count - 1
        self.bytes = bytes
    }
    subscript(i: Int) -> Int { indices.contains(i) ? bytes.leValue(start + i * 4, 4) : 0 }
    func object(_ i: Int) throws -> Self { try Self(bytes, self[i]) }

    func number(_ i: Int) throws -> Int {
        let value = self[i], pos = value & 0xfffffff
        if value == 0 || value >> 28 == 1 { return pos }
        guard (2...3).contains(value >> 28) else { throw invalid }
        let width = value >> 28 == 2 ? 4 : 8
        guard pos + width <= bytes.count else { throw invalid }
        let result = bytes.leValue(pos, width)
        guard (0...Int(Int32.max)).contains(result) else { throw invalid }
        return result
    }

    func blob(_ i: Int, limit: Int) throws -> Range<Int> {
        let value = self[i], pos = value & 0xfffffff, type = value >> 28
        guard pos >= 8, (8...10).contains(type) else { throw invalid }
        let width = 1 << (type - 8)
        guard pos + width <= bytes.count else { throw invalid }
        let n = bytes.leValue(pos, width), begin = pos + width
        guard n <= limit, begin + n <= bytes.count else { throw invalid }
        return begin..<(begin + n)
    }

    func text(_ i: Int, _ limit: Int = 256) throws -> String {
        if self[i] == 0 { return "" }
        guard let s = String(data: bytes[try blob(i, limit: limit)], encoding: .utf8), !s.contains("\0") else { throw invalid }
        return s
    }

    func verifyID() throws {
        let range = try blob(3, limit: 20)
        guard range.count == 20 else { throw invalid }
        var emptyID = bytes
        emptyID.resetBytes(in: range)
        guard SHA256.hash(data: emptyID).prefix(20).elementsEqual(bytes[range]) else { throw corrupt }
    }

    func abis() throws -> [Int] {
        guard (1...256).contains(size) else { throw invalid }
        var low: Int?, high: Int?
        var excluded = Set<Int>()
        for i in indices {
            let dep = try object(i)
            let raw = try dep.text(2)
            guard try dep.text(1) == "epass-abi", let value = Int(raw), String(value) == raw,
                  (1...65535).contains(value) else { throw invalid }
            switch try dep.number(3) {
            case 0, 1: guard size == 1 else { throw invalid }; return [value]
            case 5: guard low == nil else { throw invalid }; low = value
            case 3: guard high == nil else { throw invalid }; high = value
            case 17: guard excluded.insert(value).inserted else { throw invalid }
            default: throw invalid
            }
        }
        guard let low, let high, low < high, high - low < 256,
              excluded.allSatisfy({ low < $0 && $0 < high }) else { throw invalid }
        return (low...high).filter { !excluded.contains($0) }
    }

    func entries(package: String) throws -> (String, [PackageEntry]) {
        func valid(_ value: String) -> Bool {
            value.packageMatches("[A-Za-z0-9_.+@ -]+") && !value.hasSuffix(".") && !value.hasSuffix(" ") &&
            !value.lowercased().packageMatches("(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:[.].*)?")
        }
        var files = [PackageEntry](), seen = Set<String>(), directories = Set<String>()
        var base = "", total = 0
        for i in indices {
            let dir = try object(i)
            let path = try dir.text(1)
            guard seen.insert(path.lowercased()).inserted else { throw invalid }
            if !path.contains("/") {
                guard ["", "app", "components"].contains(path), dir[3] == 0 else { throw invalid }
                directories.insert(path)
                continue
            }
            let parts = path.components(separatedBy: "/")
            if base.isEmpty {
                let id = parts[1]
                guard ["app", "components"].contains(parts[0]), parts.count == 2, id != "platform",
                      id.packageMatches("[a-z][a-z0-9_-]{0,33}"), package == "epass-" + id.replacingOccurrences(of: "_", with: "-")
                else { throw invalid }
                base = path
            }
            guard (path == base || path.hasPrefix(base + "/")), path.count <= base.count + 193,
                  parts.dropFirst(2).allSatisfy(valid), directories.contains(parts.dropLast().joined(separator: "/").lowercased())
            else { throw invalid }
            directories.insert(path.lowercased())
            if dir[3] == 0 { continue }
            let children = try dir.object(3)
            guard files.count + children.size <= 16384 else { throw invalid }
            for j in children.indices {
                let file = try children.object(j), name = try file.text(1)
                let full = path + "/" + name
                guard file[6] == 0, valid(name), full.count <= base.count + 193, seen.insert(full.lowercased()).inserted else { throw invalid }
                let size = try file.number(3)
                total += size
                guard total <= 256 << 20 else { throw PassIssue("软件包展开后过大。") }
                let hash = bytes.subdata(in: try file.blob(5, limit: 32))
                guard hash.count == 32 else { throw invalid }
                let executable = try file.object(2).number(1) & 0x49 != 0
                files.append(PackageEntry(path: String(full.dropFirst(base.count + 1)), dir: i, index: j, size: size,
                                          executable: executable, hash: hash))
            }
        }
        guard !files.isEmpty, seen.allSatisfy({ $0.contains("/") || $0.isEmpty || base.hasPrefix($0 + "/") }) else { throw invalid }
        return (base, files)
    }
}

/// Reads bounded blocks, never extracting the package onto the user's filesystem.
/// Instances are scoped to the source Data.withUnsafeBytes closure.
private final class PackageStream {
    let source: UnsafeRawBufferPointer
    private var cursor = 0
    private var stream = z_stream()
    private var compressed = false
    private var ended = false

    init(_ source: UnsafeRawBufferPointer) throws {
        self.source = source
        switch String(decoding: source.prefix(4), as: UTF8.self) {
        case "ADB.": return
        case "ADBd": cursor = 4
        case "ADBc":
            guard source.count >= 6, source[4] < 2 else { throw PassIssue("此软件包使用了不支持的压缩格式。") }
            cursor = 6
            if source[4] == 0 { return }
        default: throw invalid
        }
        stream.next_in = UnsafeMutablePointer(mutating: source.bindMemory(to: UInt8.self).baseAddress?.advanced(by: cursor))
        stream.avail_in = uInt(source.count - cursor)
        guard inflateInit2_(&stream, -15, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else { throw corrupt }
        compressed = true
    }
    deinit { if compressed { inflateEnd(&stream) } }

    func read(_ n: Int) throws -> Data {
        if n == 0 { return Data() }
        guard compressed else {
            guard cursor + n <= source.count else { throw corrupt }
            defer { cursor += n }
            return Data(source[cursor..<(cursor + n)])
        }
        guard !ended else { throw corrupt }
        var output = Data(count: n)
        let result = output.withUnsafeMutableBytes { dst in
            stream.next_out = dst.bindMemory(to: UInt8.self).baseAddress
            stream.avail_out = uInt(n)
            return inflate(&stream, Z_NO_FLUSH)
        }
        guard (result == Z_STREAM_END || result == Z_OK), stream.avail_out == 0 else { throw corrupt }
        ended = result == Z_STREAM_END
        return output
    }

    func word() throws -> Int { try read(4).leValue(0, 4) }
    func padding(_ size: Int) throws {
        guard try read((-size) & 7).allSatisfy({ $0 == 0 }) else { throw corrupt }
    }

    func verify(_ files: [PackageEntry], app: Bool, iconPath: inout String, item: inout Eppk) throws {
        var first = true
        for file in files {
            if file.size > 0 {
                var block = try word()
                if first {
                    first = false
                    var signatures = 0
                    while block >> 30 == 1 {
                        let size = block & 0x3fffffff
                        signatures += 1
                        guard signatures <= 16, (4...2052).contains(size) else { throw corrupt }
                        _ = try read(size - 4)
                        try padding(size)
                        block = try word()
                    }
                }
                guard block >> 30 == 2, block & 0x3fffffff == file.size + 12,
                      try word() == file.dir, try word() == file.index else { throw corrupt }
            }
            let config = app && file.path == "appconfig.json"
            if config && !(1...(1 << 20)).contains(file.size) { throw configError }
            let capture = config || (file.path == iconPath && (1...(2 << 20)).contains(file.size))
            var content = Data(), hash = SHA256(), remaining = file.size
            while remaining > 0 {
                try Task.checkCancellation()
                let chunk = try read(min(remaining, 65536))
                hash.update(data: chunk)
                if capture { content.append(chunk) }
                remaining -= chunk.count
            }
            guard hash.finalize().elementsEqual(file.hash) else { throw corrupt }
            if file.size > 0 { try padding(file.size + 12) }
            if config { iconPath = try item.configure(content, files: files) }
            if file.path == iconPath && capture { item.icon = content }
        }
        if compressed {
            if !ended {
                var byte: UInt8 = 0
                let result = withUnsafeMutablePointer(to: &byte) { pointer in
                    stream.next_out = pointer
                    stream.avail_out = 1
                    return inflate(&stream, Z_FINISH)
                }
                guard result == Z_STREAM_END, stream.avail_out == 1 else { throw corrupt }
            }
            guard stream.avail_in == 0 else { throw corrupt }
        } else if cursor != source.count { throw corrupt }
    }
}
