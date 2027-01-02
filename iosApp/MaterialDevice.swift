import Foundation

@MainActor
struct MaterialDevice {
    typealias Row = [String: Any]
    let link: DeviceLink
    let report: (String, Double) -> Void
    private let root = "/run/epass-operators/"

    private func object(_ data: Data) throws -> Row {
        guard let value = try JSONSerialization.jsonObject(with: data) as? Row else {
            throw MaterialError("素材服务回复无效")
        }
        return value
    }

    @discardableResult
    private func request(_ action: String, _ fields: [String: String] = [:]) async throws -> Row {
        var input = fields
        input["action"] = action
        let bytes = try JSONSerialization.data(withJSONObject: input)
        let response = try await link.efs(15, "/", count: bytes.count, body: bytes)
        return try object(response.data)
    }

    private func job(_ name: String, _ fields: [String: String]) async throws -> Row {
        let job = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let command = fields.merging(["job": job]) { _, new in new }
        guard try await request(name, command)["job"] as? String == job else {
            throw MaterialError("设备未确认素材任务，请刷新目录核对。")
        }
        var lastKeep = Date()
        for _ in 0..<1200 {
            try Task.checkCancellation()
            if let batch = fields["batch"], Date().timeIntervalSince(lastKeep) > 3 {
                try await request("keep", ["batch": batch])
                lastKeep = Date()
            }
            let state = try await request("poll", ["job": job])
            guard let pending = state["pending"] as? Bool else { throw MaterialError("素材任务回复无效") }
            if !pending {
                guard let error = state["error"] as? Int, error == 0,
                      let result = state["result"] as? Row else {
                    throw MaterialError("设备素材任务失败，错误码 \(state["error"] as? Int ?? -1)。请刷新核对。")
                }
                return result
            }
            try await Task.sleep(nanoseconds: 180_000_000)
        }
        throw MaterialError("尚未收到设备结果，请刷新目录核对。")
    }

    private func manifest(_ path: String, prefix: String, limit: Int) async throws -> [Row] {
        let start = root + prefix + "-"
        let hash = String(path.dropFirst(start.count).dropLast(5))
        guard path.hasPrefix(start), path.hasSuffix(".json"), hash.count == 64, hash.allSatisfy(\.isHexDigit) else {
            throw MaterialError("设备素材清单路径无效")
        }
        let data = try await link.readFile(path, limit: limit)
        guard data.materialSHA256 == hash,
              let rows = try object(data)[prefix == "catalog" ? "items" : "files"] as? [Row] else {
            throw MaterialError("设备素材清单校验失败")
        }
        return rows
    }

    func catalog() async throws -> [MaterialItem] {
        let response = try await link.efs(12)
        let rows = try await manifest(String(decoding: response.data, as: UTF8.self), prefix: "catalog", limit: 4 << 20)
        var seen = Set<String>()
        return try rows.map { row in
            guard let disk = row["storage"] as? String, ["nand", "sd"].contains(disk),
                  let dir = row["dirName"] as? String, MaterialPath.name(dir),
                  let uuid = row["uuid"] as? String, MaterialPath.name(uuid), seen.insert(disk + "/" + dir).inserted else {
                throw MaterialError("设备素材目录无效")
            }
            let version = row["iconVersion"] as? String ?? ""
            var item = MaterialItem(uuid: uuid, name: row["name"] as? String ?? dir,
                                    detail: row["description"] as? String ?? "", screen: row["screen"] as? String ?? "",
                                    bytes: row["bytes"] as? Int ?? -1, disk: disk, directory: dir)
            if version.count == 64 && version.allSatisfy(\.isHexDigit) {
                item.hash = version
                item.poster = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
                    .appendingPathComponent("material-thumb-\(version).jpg")
            }
            return item
        }
    }

    func thumbnail(_ item: MaterialItem) async throws {
        guard let target = item.poster, !FileManager.default.fileExists(atPath: target.path) else { return }
        let response = try await link.efs(13, item.devicePath)
        let path = root + "thumb-v1-\(item.hash).jpg"
        guard String(decoding: response.data, as: UTF8.self) == path else { throw MaterialError("设备封面已更新") }
        let image = try await link.readFile(path, limit: 65536)
        guard image.starts(with: [0xff, 0xd8]) else { throw MaterialError("设备封面无效") }
        try image.write(to: target, options: .atomic)
    }

    func delete(_ item: MaterialItem) async throws {
        guard try await catalog().contains(where: { $0.id == item.id && $0.uuid == item.uuid }) else {
            throw MaterialError("设备素材已变化，已停止删除，请刷新重试。")
        }
        try await request("delete", ["storage": item.disk, "dirName": item.directory])
    }

    func download(_ item: MaterialItem) async throws -> MaterialItem {
        let temp = try MaterialStore.staging()
        defer { try? FileManager.default.removeItem(at: temp) }
        let result = try await job("export", ["storage": item.disk, "dirName": item.directory])
        let raw = try await manifest(result["manifest"] as? String ?? "", prefix: "pack", limit: 2 << 20)
        var index = MaterialPath.Index()
        var files = try raw.map { row -> MaterialFile in
            guard let path = row["path"] as? String, let hash = row["sha256"] as? String, hash.count == 64,
                  let size = row["size"] as? Int else { throw MaterialError("设备素材清单无效") }
            try index.add(path, size: size)
            return MaterialFile(path: path, size: size, hash: hash)
        }
        guard let config = files.firstIndex(where: { $0.path == "epconfig.json" }), files[config].size <= 128 * 1024 else {
            throw MaterialError("设备素材配置无效")
        }
        files.swapAt(0, config)
        var done = 0
        let total = max(1, files.reduce(0) { $0 + $1.size })
        if total > 65536 && link.network.client == nil { throw MaterialError("Wi-Fi 连接已断开，请重新下载。") }
        for file in files {
            try Task.checkCancellation()
            report("正在下载 \(file.path)", Double(done) / Double(total))
            let data = try await link.readFile(item.devicePath + "/" + file.path, limit: max(1, file.size))
            guard data.count == file.size, data.materialSHA256 == file.hash else { throw MaterialError("素材校验失败：\(file.path)") }
            if file.path == "epconfig.json", try object(data)["uuid"] as? String != item.uuid {
                throw MaterialError("设备素材已变化，请刷新重试。")
            }
            let target = temp.appendingPathComponent(file.path)
            try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: target, options: .withoutOverwriting)
            done += data.count
        }
        return try await MaterialStore.shared.install(temp, expected: item.uuid)
    }

    func upload(_ item: MaterialItem, disk: String) async throws {
        guard UUID(uuidString: item.uuid) != nil, ["sd", "nand"].contains(disk) else {
            throw MaterialError("通行证需要带连字符的 36 位 UUID")
        }
        if item.bytes > 65536 && link.network.client == nil { throw MaterialError("Wi-Fi 连接已断开，请重新发送。") }
        if try await catalog().contains(where: { $0.uuid.caseInsensitiveCompare(item.uuid) == .orderedSame }) {
            throw MaterialError("通行证已有相同 UUID 的素材，未覆盖。")
        }
        let capacity = try await link.efs(14)
        guard let space = try object(capacity.data)[disk] as? Row, let available = space["availableBytes"] as? Int,
              let unit = space["blockBytes"] as? Int, (1...16_777_216).contains(unit) else {
            throw MaterialError("未检测到目标盘，请确认已挂载。")
        }
        let required = item.files.reduce(0) { $0 + (($1.size + unit - 1) / unit) * unit }
        guard available >= required else { throw MaterialError("目标盘可用容量不足") }
        let local = try await MaterialStore.shared.directory(item.uuid)
        let batch = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        let fields = ["batch": batch]
        let base = MaterialItem.base(disk) + "/.epass-operators-" + batch
        try await request("begin", fields)
        do {
            var heartbeat = Date()
            var done = 0
            func keep() async throws {
                try Task.checkCancellation()
                if Date().timeIntervalSince(heartbeat) >= 3 {
                    try await request("keep", fields)
                    heartbeat = Date()
                }
            }
            func stage(_ path: String, _ data: Data) async throws {
                if link.network.client != nil {
                    // "commit" verifies the SHA-256 digest of each staged file on device.
                    try await link.writeStagedFile(path, data: data, verifyReadback: false) { offset in
                        try await keep()
                        report("正在发送 \(item.name)", min(0.98, Double(done + offset) / Double(max(1, item.bytes))))
                    }
                    return
                }
                if item.bytes > 65536 { throw MaterialError("Wi-Fi 连接已断开，请重新连接后再发送。") }
                let block = 1916 - path.utf8.count
                guard block > 0 else { throw MaterialError("设备暂存路径过长") }
                _ = try await link.efs(11, path)
                for offset in stride(from: 0, to: data.count, by: block) {
                    try await keep()
                    let bytes = data.subdata(in: offset..<min(offset + block, data.count))
                    let result = try await link.efs(3, path, offset: offset, count: bytes.count, body: bytes)
                    guard result.next == offset + bytes.count else { throw MaterialError("设备写入位置不符") }
                    if offset % (block * 12) == 0 {
                        report("正在发送 \(item.name)", min(0.98, Double(done + offset) / Double(max(1, item.bytes))))
                    }
                }
            }
            let prepared = try await request("prepare", ["batch": batch, "storage": disk, "uuid": item.uuid])
            guard prepared["stage"] as? String == base + "/data", prepared["manifest"] as? String == base + "/manifest.json" else {
                throw MaterialError("设备返回了不匹配的暂存路径")
            }
            var directories = Set<String>()
            var entries = [Row]()
            for file in item.files {
                try await keep()
                var directory = base + "/data"
                for component in file.path.components(separatedBy: "/").dropLast() {
                    directory += "/" + component
                    if directories.insert(directory).inserted { try await link.mkdir(directory) }
                }
                let data = try Data(contentsOf: local.appendingPathComponent(file.path), options: .mappedIfSafe)
                guard data.count == file.size else { throw MaterialError("本机素材已变化") }
                entries.append(["path": file.path, "size": data.count, "sha256": data.materialSHA256])
                try await stage(base + "/data/" + file.path, data)
                done += data.count
            }
            let manifest = try JSONSerialization.data(withJSONObject: ["files": entries])
            guard manifest.count <= 2 << 20 else { throw MaterialError("设备素材清单过大") }
            try await stage(base + "/manifest.json", manifest)
            report("正在校验并提交 \(item.name)", 0.99)
            _ = try await job("commit", fields)
        } catch {
            _ = try? await Task { try await request("end", fields) }.value
            throw error
        }
        try await request("end", fields)
        try await request("rescan", ["storage": "all"])
    }
}
