import Foundation
import CryptoKit
import Combine

@MainActor final class PassNetwork: ObservableObject {
    let transfer = TransferNetworkPrompt()
    @Published var client: PassHTTP?
    // Metadata and settings go over BLE even if the phone was previously on Wi-Fi.
    // Only an explicitly verified, scoped transfer may switch the file channel.
    fileprivate var fileSession: PassHTTP?
    @Published var ssid = ""
    @Published var password = ""
    @Published var release: String?
    var removeJoinedConfiguration: (() -> Void)?
    func clear() {
        removeJoinedConfiguration?()
        removeJoinedConfiguration = nil
        client?.invalidate()
        client = nil
        fileSession = nil
        release = nil
        ssid = ""
        password = ""
    }
}

struct DeviceEntry: Identifiable, Equatable {
    let name: String
    let size: Int
    let mode: Int
    let modified: Int
    var isDirectory: Bool { mode & 0xf000 == 0x4000 }
    var regular: Bool { mode & 0xf000 == 0x8000 }
    var id: String { name }

    init(_ path: String, stat: Data) throws {
        guard stat.count == 20, stat.leValue(0, 8) >= 0 else { throw PassIssue("文件状态格式无效") }
        name = path.split(separator: "/").last.map(String.init) ?? "/"
        size = stat.leValue(0, 8)
        modified = stat.leValue(8, 8)
        mode = stat.leValue(16, 4)
    }

    static func validate(_ path: String) throws {
        guard path.hasPrefix("/"), path.utf8.count <= 1916 else { throw PassIssue("需要完整设备路径，最长 1916 字节") }
        if path == "/" { return }
        for name in path.dropFirst().split(separator: "/", omittingEmptySubsequences: false) {
            guard (1...255).contains(name.utf8.count), !name.allSatisfy(\.isWhitespace), !name.hasSuffix("."),
                  !name.hasSuffix(" "), !name.unicodeScalars.contains(where: { "\\:*?\"<>|".unicodeScalars.contains($0) }),
                  name.rangeOfCharacter(from: .controlCharacters) == nil else {
                throw PassIssue("文件名无效。请检查特殊字符、末尾空格或句点，每级最多 255 字节。")
            }
        }
    }
}

/// Only an error in a correctly matched reply is a definite rejection.
private struct EFSReject: LocalizedError {
    let code: Int
    var errorDescription: String? {
        let reason = [13: "设备拒绝访问此文件", 17: "已有同名文件", 28: "磁盘空间不足",
                      38: "请升级固件以支持受保护上传", 39: "文件夹非空",
                      95: "设备不支持此操作，请更新固件", 116: "目录或文件已改变，请刷新",
                      117: "请在通行证上核对文件系统状态"]
        return reason[code] ?? "设备文件服务错误 \(code)"
    }
}

struct EFSFrame {
    let request: Data
    let limit: Int

    init(_ op: Int, _ path: String, offset: Int, count: Int, body: Data, limit: Int = 1948) throws {
        let name = Data(path.utf8)
        guard path.hasPrefix("/"), !path.utf8.contains(0), name.count <= 1916,
              body.count <= limit - 32 - name.count, offset >= 0,
              (0...(limit - 32)).contains(count), offset <= Int.max - count else {
            throw PassIssue("文件路径或数据长度无效")
        }
        var packet = Data("EFS1".utf8)
        packet.appendLE(1, 2)
        packet.appendLE(op, 2)
        packet.appendLE(Int.random(in: 1...0x7fff_ffff), 4)
        packet.appendLE(0, 4)
        packet.appendLE(offset, 8)
        packet.appendLE(count, 4)
        packet.appendLE(name.count, 4)
        packet.append(name)
        packet.append(body)
        request = packet
        self.limit = limit
    }

    func decode(_ reply: Data) throws -> (data: Data, next: Int) {
        guard (32...limit).contains(reply.count), reply.prefix(12) == request.prefix(12),
              reply.leValue(28, 4) == 0 else { throw PassIssue("EFS1 回执与请求不匹配") }
        let error = reply.leValue(12, 4)
        if error == 2 { throw CocoaError(.fileReadNoSuchFile) }
        if error != 0 { throw EFSReject(code: error) }
        let op = request.leValue(6, 2), offset = request.leValue(16, 8), count = request.leValue(24, 4)
        let amount = reply.leValue(24, 4), next = reply.leValue(16, 8)
        let data = Data(reply.dropFirst(32))
        let valid: Bool
        switch op {
        case 1, 4, 9, 12, 13: valid = amount == data.count
        case 2: valid = amount == data.count && amount <= count && next == offset + amount
        case 3: valid = amount == count && data.isEmpty && next == offset + amount
        case 14, 15, 17, 19, 20: valid = amount == data.count && next == 0
        default: valid = data.isEmpty && amount == 0
        }
        guard valid else { throw PassIssue("设备文件服务回执不完整") }
        return (data, next)
    }

    // Requests begin with a length table. Replies instead prefix every frame individually.
    static func batch(_ frames: [EFSFrame], reading: Bool, client: PassHTTP) async throws -> Data {
        let limit = frames.reduce(0) { $0 + (reading ? $1.limit + 2 : 34) }
        let reply = try await client.request("POST", "files/batch", encodeBatch(frames), limit: limit)
        return try decodeBatch(frames, reply: reply, reading: reading)
    }

    static func encodeBatch(_ frames: [EFSFrame]) -> Data {
        var body = Data()
        body.appendLE(frames.count, 2)
        for frame in frames { body.appendLE(frame.request.count, 2) }
        for frame in frames { body.append(frame.request) }
        return body
    }

    static func decodeBatch(_ frames: [EFSFrame], reply: Data, reading: Bool) throws -> Data {
        var cursor = 0, bytes = Data()
        for frame in frames {
            guard cursor + 2 <= reply.count else { throw PassIssue("批量文件回执缺失") }
            let n = reply.leValue(cursor, 2)
            cursor += 2
            guard (32...frame.limit).contains(n), n <= reply.count - cursor else {
                throw PassIssue("批量文件回执截断")
            }
            let chunk = try frame.decode(reply.dropFirst(cursor).prefix(n))
            if reading {
                guard chunk.data.count == frame.request.leValue(24, 4) else { throw PassIssue("文件长度发生变化") }
                bytes.append(chunk.data)
            }
            cursor += n
        }
        guard cursor == reply.count else { throw PassIssue("批量文件回执含有多余数据") }
        return bytes
    }
}

/// A VFAT short name can resolve through stat even though readdir only
/// returned the long name. Two long names in the same family are fine.
private struct FileSpelling {
    let key: String
    let family: String?
    let long: Bool

    init(_ name: String) {
        func alias(_ part: String) -> String {
            var text = ""
            for unit in part.utf16 where unit != 32 && unit != 46 {
                text.append(unit >= 127 || [91, 93, 59, 44, 43, 61].contains(unit) ? "_" : Character(UnicodeScalar(unit)!))
            }
            return text
        }
        key = name.uppercased()
        var base = key, ext = ""
        if let dot = key.lastIndex(of: "."), key[..<dot].contains(where: { $0 != "." && $0 != " " }) {
            base = String(key[..<dot])
            ext = String(key[key.index(after: dot)...])
        }
        let stem = alias(base), suffix = alias(ext)
        long = base.utf16.count > 8 || ext.utf16.count > 3 || base != stem || ext != suffix
        if long {
            family = String(stem.prefix(6)) + "." + suffix.prefix(3)
        } else if (3...8).contains(base.count), base.dropLast().last == "~",
                  let digit = base.last, ("1"..."9").contains(digit) {
            family = String(base.dropLast(2)) + "." + ext
        } else { family = nil }
    }

    func conflicts(_ other: FileSpelling) -> Bool {
        key == other.key || (long != other.long && family != nil && family == other.family)
    }
}

extension DeviceLink {
    var peerID: String? { identity?["device_id"] as? String }

    func exclusive<T>(_ action: @MainActor () async throws -> T) async throws -> T {
        guard connected, let peer = peerID else { throw PassIssue("请先连接蓝牙设备") }
        guard !operationActive, !busy else { throw PassIssue("请等待当前设备操作完成") }
        let generation = connectionGeneration
        operationActive = true
        defer { operationActive = false }
        let result = try await action()
        guard connected, peerID == peer, connectionGeneration == generation else { throw PassIssue("设备连接已改变，请重新核对") }
        return result
    }
}

extension DeviceNetworkPeer {
    func withFileNetwork<T>(for bytes: Int, _ action: @MainActor () async throws -> T) async throws -> T {
        try Task.checkCancellation()
        guard bytes > 65536 else { return try await action() }
        return try await withManagementNetwork { _ in try await action() }
    }

    /// Only network preparation may fall back to another connection. Never
    /// replay an upload or device job, including when the final release fails.
    func withManagementNetwork<T>(_ action: @MainActor (PassHTTP) async throws -> T) async throws -> T {
        try Task.checkCancellation()
        guard connected else { throw PassIssue("设备已断开") }
        if let current = network.fileSession { return try await action(current) }
        let generation = connectionGeneration
        let route = DeviceNetworkRoute(self)
        func close() async {
            do { try await route.close() }
            catch {
                if connected && connectionGeneration == generation {
                    status = "请在「无线网络」中手动结束管理连接"
                }
            }
        }
        do {
            let client = try await network.transfer.connect(route)
            try Task.checkCancellation()
            guard connected, generation == connectionGeneration, client === network.client else {
                throw PassIssue("设备网络已改变，请重新连接")
            }
            network.fileSession = client
            let result = try await action(client)
            network.fileSession = nil
            await close()
            return result
        } catch {
            network.fileSession = nil
            await close()
            throw error
        }
    }
}

extension DeviceLink {
    func efs(_ op: Int, _ path: String = "/", offset: Int = 0, count: Int = 0,
             body: Data = Data()) async throws -> (data: Data, next: Int) {
        try Task.checkCancellation()
        guard connected, let peer = peerID else { throw PassIssue("设备已断开") }
        let generation = connectionGeneration, client = network.fileSession
        if (op == 15 || op == 17) && client == nil { throw PassIssue("此操作需要 Wi-Fi，请先验证管理网络") }
        let frame = try EFSFrame(op, path, offset: offset, count: count, body: body)
        let reply: Data
        if let client {
            reply = try await client.request("POST", "files", frame.request, limit: 1948)
        } else {
            reply = try await readFiles(frame.request)
        }
        guard connected, peerID == peer, generation == connectionGeneration, client === network.fileSession else {
            throw PassIssue("设备连接已改变，请重新核对")
        }
        return try frame.decode(reply)
    }

    /// The callback receives the completed byte offset and at most one batch of read data.
    private func transfer(_ path: String, length: Int, writing source: Data? = nil,
                          each: (Int, Data) async throws -> Void) async throws {
        guard connected, let peer = peerID, length >= 0, source == nil || source?.count == length else {
            throw PassIssue("设备已断开或文件大小无效")
        }
        let generation = connectionGeneration, client = network.fileSession
        let size = client?.fileFrame ?? 1948, count = client?.fileBatch ?? 1
        let reading = source == nil
        let block = size - 32 - (reading ? 0 : path.utf8.count)
        let window = reading ? min(count, 4094 / (34 + path.utf8.count)) : count
        guard block > 0, window > 0, path.utf8.count <= 1916 else { throw PassIssue("文件路径过长") }
        func check() throws {
            try Task.checkCancellation()
            guard connected, peerID == peer, generation == connectionGeneration, client === network.fileSession else {
                throw PassIssue("设备连接已改变，传输中止")
            }
        }
        var offset = 0
        while offset < length {
            try check()
            var frames = [EFSFrame](), end = offset
            while end < length && frames.count < window {
                let n = min(block, length - end)
                let payload = source.map { $0[($0.startIndex + end)..<($0.startIndex + end + n)] } ?? Data()
                frames.append(try EFSFrame(reading ? 2 : 3, path, offset: end, count: n, body: payload, limit: size))
                end += n
            }
            let bytes: Data
            if let client, count > 1 {
                bytes = try await EFSFrame.batch(frames, reading: reading, client: client)
                offset = end
            } else {
                let frame = frames[0]
                let response: Data
                if let client {
                    response = try await client.request("POST", "files", frame.request, limit: size)
                } else {
                    response = try await readFiles(frame.request)
                }
                let result = try frame.decode(response)
                guard result.next > offset else { throw PassIssue("文件在读取期间变短") }
                bytes = result.data
                offset = result.next
            }
            try check()
            try await each(offset, bytes)
        }
        try check()
    }

    private func writeContents(_ path: String, data: Data, verifyReadback: Bool,
                               progress: (Int, Bool) async throws -> Void) async throws {
        try await transfer(path, length: data.count, writing: data) { end, _ in
            try await progress(end, false)
        }
        if verifyReadback {
            try await transfer(path, length: data.count) { end, chunk in
                let index = data.startIndex + end
                guard chunk == data[(index - chunk.count)..<index] else { throw PassIssue("暂存文件回读校验失败") }
                try await progress(end, true)
            }
        }
    }

    /// The enclosing package/material operation owns cleanup of its staging directory.
    func writeStagedFile(_ path: String, data: Data, verifyReadback: Bool = true,
                         progress: (Int) async throws -> Void = { _ in }) async throws {
        guard network.fileSession != nil else { throw PassIssue("请先验证 Wi-Fi 管理连接") }
        _ = try await efs(11, path)
        try await writeContents(path, data: data, verifyReadback: verifyReadback) { bytes, reading in
            try await progress(reading ? data.count : bytes)
        }
    }

    func statFile(_ path: String) async throws -> DeviceEntry {
        try await DeviceEntry(path, stat: efs(1, path).data)
    }

    /// Older servers reopen directories at a row number. Include the preceding
    /// entry to catch deletions that could otherwise silently skip a child.
    func filePage(_ path: String, cursor: Int, lastName: String?) async throws -> (names: [String], next: Int?) {
        let changed = PassIssue("目录已变化，请刷新")
        func page(_ offset: Int) async throws -> (names: [String], next: Int?) {
            let reply = try await efs(4, path, offset: offset, count: 1916)
            if reply.data.isEmpty { return ([], nil) }
            let generation = reply.next >> 32
            guard reply.next > offset, offset == 0 || generation == offset >> 32,
                  generation == 0 || (reply.next >> 62 == 1 && reply.next & 0xffff_ffff != 0) else {
                throw changed
            }
            var names = [String](), pos = 0
            while pos < reply.data.count {
                guard pos + 2 <= reply.data.count else { throw PassIssue("目录项长度缺失") }
                let n = reply.data.leValue(pos, 2)
                pos += 2
                guard (1...255).contains(n), pos + n <= reply.data.count,
                      let name = String(data: reply.data[pos..<pos+n], encoding: .utf8),
                      !name.utf8.contains(47), !name.utf8.contains(0), name != ".", name != ".." else {
                    throw PassIssue("目录项无效，请刷新")
                }
                names.append(name)
                pos += n
            }
            return (names, reply.next)
        }
        if cursor == 0 || cursor >> 32 != 0 { return try await page(cursor) }
        let overlap = try await page(cursor - 1)
        guard let first = overlap.names.first, let lastName, first.utf8.elementsEqual(lastName.utf8),
              overlap.next == cursor - 1 + overlap.names.count else { throw changed }
        if overlap.names.count == 1 { return try await page(cursor) }
        return (Array(overlap.names.dropFirst()), overlap.next)
    }

    func fileNames(_ path: String) async throws -> [String] {
        var names = [String](), seen = Set<String>(), cursor = 0
        while true {
            let page = try await filePage(path, cursor: cursor, lastName: names.last)
            for name in page.names {
                guard names.count < 65536, seen.insert(name).inserted else { throw PassIssue("目录项过多或重复，请刷新") }
                names.append(name)
            }
            guard let next = page.next else { return names }
            cursor = next
        }
    }

    func listFiles(_ path: String) async throws -> [DeviceEntry] {
        var entries = [DeviceEntry]()
        for name in try await fileNames(path) {
            entries.append(try await statFile((path == "/" ? "" : path) + "/" + name))
        }
        return entries
    }

    func readFile(_ path: String, limit: Int) async throws -> Data {
        let start = try await statFile(path)
        guard start.regular, start.size <= limit else { throw PassIssue("请选择大小在限制内的普通文件") }
        var bytes = Data()
        try await transfer(path, length: start.size) { _, chunk in bytes.append(chunk) }
        guard try await statFile(path) == start else { throw PassIssue("文件已变化，请重新读取") }
        return bytes
    }

    func mkdir(_ path: String) async throws {
        try DeviceEntry.validate(path)
        _ = try await efs(5, path)
    }

    func deleteFile(_ path: String) async throws {
        try DeviceEntry.validate(path)
        guard path != "/" else { throw PassIssue("不能删除根目录") }
        _ = try await efs(6, path)
    }

    /// Resolve every path component using directory entries, not a partially
    /// loaded UI page, preserving exact UTF-8 spelling on case-sensitive mounts.
    func checkTarget(_ path: String, folder: Bool = false) async throws -> DeviceEntry? {
        try DeviceEntry.validate(path)
        let parts = path.split(separator: "/").map(String.init)
        guard let leaf = parts.last else { throw PassIssue("请选择目标名称") }
        var parent = "/"
        for part in parts.dropLast() {
            guard try await fileNames(parent).contains(where: { part.utf8.elementsEqual($0.utf8) }) else {
                throw PassIssue("找不到目录「\(part)」，请使用列表中的完整名称")
            }
            parent = (parent == "/" ? "" : parent) + "/" + part
            guard try await statFile(parent).isDirectory else { throw PassIssue("「\(parent)」不是目录") }
        }
        let siblings = try await fileNames(parent)
        let exact = siblings.contains { leaf.utf8.elementsEqual($0.utf8) }
        if !exact {
            let spelling = FileSpelling(leaf)
            if let other = siblings.first(where: { spelling.conflicts(FileSpelling($0)) }) {
                throw PassIssue("「\(leaf)」与「\(other)」大小写或短文件名冲突，请换个名称")
            }
        }
        let entry: DeviceEntry
        do { entry = try await statFile(path) }
        catch CocoaError.fileReadNoSuchFile {
            guard !exact else { throw PassIssue("目录内容已变化，请刷新后重试") }
            return nil
        }
        guard exact else { throw PassIssue("「\(leaf)」指向已有条目的别名，请使用列表中的完整名称") }
        guard !folder else { throw PassIssue("已存在同名文件或文件夹，请换个名称") }
        guard entry.regular else { throw PassIssue("目标是目录、链接或特殊文件，无法覆盖") }
        return entry
    }

    func downloadFile(_ path: String, entry: DeviceEntry, to url: URL,
                      progress: (Double) -> Void) async throws {
        guard entry.regular, entry.size <= 0xffff_ffff else { throw PassIssue("只能下载小于 4 GiB 的普通文件") }
        try await withFileNetwork(for: entry.size) {
            guard try await statFile(path) == entry else { throw PassIssue("文件已变化，请刷新") }
            // The caller owns a fresh temporary directory. Keep only one batch in RAM.
            try Data().write(to: url, options: .withoutOverwriting)
            let file = try FileHandle(forWritingTo: url)
            defer { try? file.close() }
            try await transfer(path, length: entry.size) { end, bytes in
                try file.write(contentsOf: bytes)
                progress(Double(end) / Double(entry.size))
            }
            try file.synchronize()
            guard try file.offset() == UInt64(entry.size), try await statFile(path) == entry else {
                throw PassIssue("文件已变化，请重新下载")
            }
            progress(1)
        }
    }

    func uploadFile(_ path: String, url: URL) async throws {
        try await uploadFile(path, url: url, confirm: { _ in throw PassIssue("同名文件已存在") }, progress: { _ in })
    }

    func uploadFile(_ path: String, url: URL, confirm: @MainActor (DeviceEntry) async throws -> Bool,
                    progress: (Double) -> Void) async throws {
        try DeviceEntry.validate(path)
        let snapshot = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: snapshot) }
        // A document provider can modify its file while the user is confirming
        // replacement. Freeze it first, then map only our own immutable snapshot.
        let copy = Task.detached(priority: .userInitiated) {
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            let attrs = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard attrs.isRegularFile == true, let size = attrs.fileSize, (0...0xffff_ffff).contains(size) else {
                throw PassIssue("请选择小于 4 GiB 的普通文件")
            }
            let input = try FileHandle(forReadingFrom: url)
            defer { try? input.close() }
            try Data().write(to: snapshot, options: .withoutOverwriting)
            let output = try FileHandle(forWritingTo: snapshot)
            defer { try? output.close() }
            while let block = try input.read(upToCount: 256 * 1024), !block.isEmpty {
                try Task.checkCancellation()
                try output.write(contentsOf: block)
                guard try output.offset() <= UInt64(size) else { throw PassIssue("源文件大小已变化") }
            }
            guard try output.offset() == UInt64(size) else { throw PassIssue("源文件大小已变化") }
            return size == 0 ? Data() : try Data(contentsOf: snapshot, options: .alwaysMapped)
        }
        let data = try await withTaskCancellationHandler { try await copy.value } onCancel: { copy.cancel() }
        try await guardedUpload(path, data: data, progress: progress) { previous in
            if let previous, try await !confirm(previous) { throw CancellationError() }
        }
    }

    func writeFile(_ path: String, data: Data, replacing expected: DeviceEntry? = nil,
                   progress: (Double) -> Void = { _ in }) async throws {
        try await guardedUpload(path, data: data, progress: progress) { previous in
            guard previous == expected else { throw PassIssue("已有同名文件或目标已变化，请刷新后重新确认") }
        }
    }

    private func fileDigest(_ path: String, entry: DeviceEntry) async throws -> SHA256.Digest {
        guard entry.regular, try await statFile(path) == entry else { throw PassIssue("目标文件已变化，请刷新") }
        var digest = SHA256()
        try await transfer(path, length: entry.size) { _, bytes in digest.update(data: bytes) }
        guard try await statFile(path) == entry else { throw PassIssue("目标文件已变化，请刷新") }
        return digest.finalize()
    }

    /// EFS1 op 20 binds the target (or its absence) and parent before the first
    /// listing. A failed create never gives us ownership of the temporary name.
    private func guardedUpload(_ path: String, data: Data, progress: (Double) -> Void,
                               authorize: @MainActor (DeviceEntry?) async throws -> Void) async throws {
        try DeviceEntry.validate(path)
        guard path != "/", let slash = path.lastIndex(of: "/"),
              path[path.index(after: slash)...].wholeMatch(of: #/\.epass-upload-[0-9a-f]{1,16}/#) == nil,
              data.count <= 0xffff_ffff, let peer = peerID else { throw PassIssue("目标文件名或大小无效") }
        let prefix = String(path[...slash]) + ".epass-upload-"
        let temporary = prefix + String(UInt64.random(in: 1...UInt64.max), radix: 16)
        let destination = Data(path.utf8)
        guard prefix.utf8.count + 16 + destination.count <= 1916 else { throw PassIssue("上传路径过长") }
        let generation = connectionGeneration
        func current() -> Bool { connected && connectionGeneration == generation && peerID == peer }
        try Task.checkCancellation()
        let snapshot = try await Task { @MainActor in
            guard current() else { throw PassIssue("设备已断开") }
            return try await self.efs(20, temporary, count: destination.count, body: destination).data
        }.value
        var owned = true
        func discard() async {
            guard owned else { return }
            owned = false
            await Task { @MainActor in
                if current() { _ = try? await self.efs(22, temporary) }
            }.value
        }
        // Renew while waiting for Wi-Fi and while the user confirms replacement.
        // BLE serializes these small requests even when the file channel changes.
        let renewal = Task { @MainActor in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(45)) } catch { return }
                try await Task { @MainActor in
                    guard current() else { throw PassIssue("设备已断开") }
                    let frame = try EFSFrame(1, temporary, offset: 0, count: 0, body: Data())
                    let response = try await self.readFiles(frame.request)
                    guard current(), try DeviceEntry(temporary, stat: frame.decode(response).data).regular else {
                        throw PassIssue("上传暂存已失效，请重新上传")
                    }
                }.value
            }
        }
        let changed = PassIssue("上传目标已变化，请刷新后重新确认")
        do {
            let original = snapshot.isEmpty ? nil : try DeviceEntry(path, stat: snapshot)
            guard original?.regular != false, (original?.size ?? 0) <= 0xffff_ffff else {
                throw PassIssue("只能替换小于 4 GiB 的普通文件")
            }
            try await withFileNetwork(for: max(data.count, original?.size ?? 0)) {
                do {
                    guard try await checkTarget(path) == original else { throw changed }
                    let oldDigest: SHA256.Digest?
                    if let original { oldDigest = try await fileDigest(path, entry: original) }
                    else { oldDigest = nil }
                    try await authorize(original)
                    try Task.checkCancellation()
                    var identical = false
                    if original?.size == data.count {
                        let hash = Task.detached { SHA256.hash(data: data) }
                        identical = await hash.value == oldDigest
                    }
                    if !identical {
                        try await writeContents(temporary, data: data, verifyReadback: true) { end, reading in
                            progress((reading ? 0.5 : 0) + 0.5 * Double(end) / Double(data.count))
                        }
                    }
                    guard try await checkTarget(path) == original else { throw changed }
                    if let original, try await fileDigest(path, entry: original) != oldDigest { throw changed }
                    renewal.cancel()
                    try await renewal.value
                    try Task.checkCancellation()
                    guard current() else { throw PassIssue("设备已断开") }
                    if identical { await discard() }
                    else {
                        // A lost receipt must never trigger removal of an unrelated visible name.
                        owned = false
                        do {
                            try await Task { @MainActor in
                                guard current() else { throw PassIssue("设备已断开") }
                                _ = try await self.efs(21, temporary)
                            }.value
                        } catch let error as EFSReject {
                            owned = true
                            if error.code == 117 {
                                let suffix = temporary.dropFirst(prefix.count)
                                throw PassIssue("目标再次冲突，原文件已保留在挂载点 .epass-upload/save-\(suffix)")
                            }
                            throw error
                        } catch CocoaError.fileReadNoSuchFile {
                            throw changed
                        } catch {
                            // If no stage remains and the full destination matches, commit succeeded.
                            let confirmed = try? await Task { @MainActor in
                                guard current() else { return false }
                                do { _ = try await self.statFile(temporary); return false }
                                catch CocoaError.fileReadNoSuchFile {}
                                let entry = try await self.statFile(path)
                                guard entry.size == data.count else { return false }
                                let hash = Task.detached { SHA256.hash(data: data) }
                                let digest = try await self.fileDigest(path, entry: entry)
                                return await hash.value == digest
                            }.value
                            guard confirmed == true else { throw PassIssue("上传结果待确认，请核对目标文件后再重试") }
                        }
                    }
                    progress(1)
                } catch {
                    renewal.cancel()
                    _ = await renewal.result
                    await discard()
                    throw error
                }
            }
        } catch {
            renewal.cancel()
            _ = await renewal.result
            await discard()
            throw error
        }
    }
}
