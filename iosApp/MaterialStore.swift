import Foundation
import CryptoKit
import ZIPFoundation

struct MaterialError: LocalizedError {
    let errorDescription: String?
    init(_ reason: String) { errorDescription = reason }
}

struct MaterialFile: Identifiable {
    var id: String { path }
    let path: String
    let size: Int
    var hash = ""
}

struct MaterialItem: Identifiable {
    var id: String { disk.isEmpty ? uuid : disk + "/" + directory }
    let uuid: String
    let name: String
    let detail: String
    let screen: String
    let bytes: Int
    var poster: URL?
    var movie: URL?
    var version: Int?
    var files = [MaterialFile]()
    var tags = [String]()
    var search = ""
    var download: URL?
    var hash = ""
    var disk = ""
    var directory = ""
    var devicePath: String { Self.base(disk) + "/" + directory }
    static func base(_ disk: String) -> String { disk == "sd" ? "/sd/assets" : "/assets" }
    var sizeLabel: String {
        bytes < 0 ? "大小未知" : ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
    }
}

enum MaterialPath {
    static func name(_ value: String) -> Bool {
        !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        value.utf8.count <= 255 && !value.hasSuffix(".") && !value.hasSuffix(" ") &&
        value.rangeOfCharacter(from: CharacterSet(charactersIn: "/\\:*?\"<>|").union(.controlCharacters)) == nil
    }

    static func check(_ path: String) throws {
        let parts = path.components(separatedBy: "/")
        guard path.utf8.count <= 1848, parts.count <= 33, parts.allSatisfy(name) else {
            throw MaterialError("素材文件路径无效：\(path)")
        }
    }

    static let fileLimit = 200 * 1024 * 1024
    static let totalLimit = 768 * 1024 * 1024

    // Include implicit parent directories so extraction never merges aliases.
    struct Index {
        private var entries = [String: (String, Bool)]()
        private var total = 0

        mutating func add(_ path: String, size: Int, directory: Bool = false) throws {
            try MaterialPath.check(path)
            guard (0...fileLimit).contains(size), total <= totalLimit - size, entries.count < 8192 else {
                throw MaterialError("素材包超过限制（单个文件 200 MiB，合计 768 MiB，最多 8192 项）")
            }
            total += size
            var part = ""
            for name in path.components(separatedBy: "/") {
                part += (part.isEmpty ? "" : "/") + name
                let folder = directory || part != path
                let key = part.uppercased()
                if let old = entries[key], !(old.0 == part && old.1 && folder) {
                    throw MaterialError("素材文件名冲突：\(part)")
                }
                entries[key] = (part, folder)
            }
        }
    }
}

extension Data {
    var materialSHA256: String { SHA256.hash(data: self).map { String(format: "%02x", $0) }.joined() }
}

actor MaterialStore {
    static let shared = MaterialStore()
    private let manager = FileManager.default
    private let library: URL
    init(library: URL? = nil) {
        self.library = library ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Materials", isDirectory: true)
    }

    static func staging() throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    func list() throws -> [MaterialItem] {
        try manager.createDirectory(at: library, withIntermediateDirectories: true)
        let directories = try manager.contentsOfDirectory(at: library, includingPropertiesForKeys: [.contentModificationDateKey])
        return try directories.sorted {
            (($0.values?.contentModificationDate) ?? .distantPast) > (($1.values?.contentModificationDate) ?? .distantPast)
        }.map { try inspect($0, expected: $0.lastPathComponent) }
    }

    func directory(_ id: String) throws -> URL {
        guard MaterialPath.name(id) else { throw MaterialError("无效的素材标识") }
        return library.appendingPathComponent(id, isDirectory: true)
    }

    func remove(_ item: MaterialItem) throws {
        try manager.removeItem(at: directory(item.uuid))
    }

    func export(_ item: MaterialItem) throws -> URL {
        let base = try directory(item.uuid)
        let source = try inspect(base, expected: item.uuid)
        let temp = try Self.staging()
        let output = temp.appendingPathComponent(item.uuid + ".zip")
        do {
            let archive = try Archive(url: output, accessMode: .create)
            for file in source.files {
                try Task.checkCancellation()
                try archive.addEntry(with: file.path, relativeTo: base)
            }
            return output
        } catch {
            try? manager.removeItem(at: temp)
            throw error
        }
    }

    func importZIP(_ url: URL, expected: String? = nil) throws -> MaterialItem {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        let archive = try Archive(url: url, accessMode: .read)
        let temp = try Self.staging()
        defer { try? manager.removeItem(at: temp) }
        var index = MaterialPath.Index()
        var roots = [URL]()
        for entry in archive {
            try Task.checkCancellation()
            let path = entry.path
            if path.hasPrefix("__MACOSX/") || path == ".DS_Store" || path.hasSuffix("/.DS_Store") { continue }
            guard entry.type == .file || entry.type == .directory,
                  entry.uncompressedSize <= MaterialPath.fileLimit else {
                throw MaterialError("不支持链接或超过 200 MiB 的文件：\(path)")
            }
            let relative = entry.type == .directory && path.hasSuffix("/") ? String(path.dropLast()) : path
            try index.add(relative, size: Int(entry.uncompressedSize), directory: entry.type == .directory)
            if entry.type == .directory { continue }
            let target = temp.appendingPathComponent(path)
            try manager.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data().write(to: target, options: .withoutOverwriting)
            let handle = try FileHandle(forWritingTo: target)
            defer { try? handle.close() }
            var count = 0
            let crc = try archive.extract(entry, bufferSize: 64 * 1024) { data in
                try Task.checkCancellation()
                count += data.count
                guard count <= entry.uncompressedSize else { throw MaterialError("ZIP 解压长度异常：\(path)") }
                try handle.write(contentsOf: data)
            }
            guard count == entry.uncompressedSize, crc == entry.checksum else {
                throw MaterialError("ZIP 文件校验失败：\(path)")
            }
            if target.lastPathComponent == "epconfig.json" && path.components(separatedBy: "/").count <= 2 {
                roots.append(target.deletingLastPathComponent())
            }
        }
        guard roots.count == 1 else { throw MaterialError("ZIP 中未找到唯一的 epconfig.json") }
        return try install(roots[0], expected: expected)
    }

    func install(_ source: URL, expected: String? = nil) throws -> MaterialItem {
        let item = try inspect(source, expected: expected)
        let dest = try directory(item.uuid)
        try manager.createDirectory(at: library, withIntermediateDirectories: true)
        guard !manager.fileExists(atPath: dest.path) else { throw MaterialError("本机已有相同 UUID 的素材，已保留原文件。") }
        try Task.checkCancellation()
        try manager.moveItem(at: source, to: dest)
        return try inspect(dest, expected: item.uuid)
    }

    private func inspect(_ root: URL, expected: String?) throws -> MaterialItem {
        let configURL = root.appendingPathComponent("epconfig.json")
        guard let enumeration = manager.enumerator(at: root, includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey]) else {
            throw MaterialError("无法读取素材目录")
        }
        var files = [MaterialFile]()
        var index = MaterialPath.Index()
        for case let file as URL in enumeration {
            let attrs = try file.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isDirectoryKey, .isSymbolicLinkKey])
            guard attrs.isSymbolicLink != true else { throw MaterialError("素材包不允许包含链接") }
            if attrs.isDirectory == true { continue }
            let path = file.pathComponents.suffix(enumeration.level).joined(separator: "/")
            guard attrs.isRegularFile == true, let size = attrs.fileSize else { throw MaterialError("不能读取 \(path)") }
            try index.add(path, size: size)
            files.append(MaterialFile(path: path, size: size))
        }
        guard let size = files.first(where: { $0.path == "epconfig.json" })?.size, size <= 128 * 1024 else {
            throw MaterialError("缺少 epconfig.json 或文件超过 128 KiB")
        }
        typealias Object = [String: Any]
        guard let config = try JSONSerialization.jsonObject(with: Data(contentsOf: configURL)) as? Object,
              let version = config["version"] as? Int, (0...3).contains(version),
              let uuid = config["uuid"] as? String, MaterialPath.name(uuid), expected == nil || uuid == expected else {
            throw MaterialError("素材版本或 UUID 不符，支持 epconfig v0–v3。")
        }
        func reference(_ raw: Any?, required: Bool = false) throws -> URL? {
            if !required && (raw == nil || raw is NSNull || raw as? String == "") { return nil }
            guard let value = raw as? String else { throw MaterialError("配置文件引用无效") }
            try MaterialPath.check(value)
            guard files.contains(where: { $0.path == value && $0.size > 0 }) else {
                if required { throw MaterialError("素材包缺少有效文件：\(value)") }
                return nil
            }
            return root.appendingPathComponent(value)
        }
        let loop = try reference((config["loop"] as? Object)?["file"], required: true)
        let intro = config["intro"] as? Object
        _ = try reference(intro?["file"], required: intro?["enabled"] as? Bool == true)
        for part in ["transition_in", "transition_loop", "overlay"] {
            guard let section = config[part] as? Object, let options = section["options"] as? Object else { continue }
            for key in ["image", "icon", "logo", "school_logo", "club_logo", "operator_class_icon", "asset"] {
                _ = try reference(options[key], required: key == "asset" && section["type"] as? String == "spine")
            }
            for element in options["elements"] as? [Object] ?? [] { _ = try reference(element["image"]) }
        }
        return MaterialItem(uuid: uuid, name: config["name"] as? String ?? uuid,
                            detail: config["description"] as? String ?? "", screen: config["screen"] as? String ?? "",
                            bytes: files.reduce(0) { $0 + $1.size }, poster: try reference(config["icon"]),
                            movie: loop, version: version, files: files.sorted { $0.path < $1.path })
    }
}

private extension URL {
    var values: URLResourceValues? { try? resourceValues(forKeys: [.contentModificationDateKey]) }
}

final class MaterialDownload: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    let update: @Sendable (Double) -> Void

    init(_ update: @escaping @Sendable (Double) -> Void) { self.update = update }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    private var observation: NSKeyValueObservation?
    private var sizeLimit = 0

    func urlSession(_ session: URLSession, didCreateTask task: URLSessionTask) {
        let limit = sizeLimit
        observation = task.progress.observe(\.completedUnitCount, options: [.new]) { [weak self, weak task] progress, _ in
            if progress.completedUnitCount > limit { task?.cancel() }
            else { self?.update(min(0.90, Double(progress.completedUnitCount) / Double(limit) * 0.9)) }
        }
    }

    func fetch(_ url: URL, limit: Int) async throws -> URL {
        sizeLimit = limit
        let session = URLSession(configuration: .ephemeral, delegate: self, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let temp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        var request = URLRequest(url: url)
        request.timeoutInterval = 30
        let (download, response) = try await session.download(for: request)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw MaterialError("素材下载失败，HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)")
        }
        guard let size = try download.resourceValues(forKeys: [.fileSizeKey]).fileSize, size <= limit else {
            throw MaterialError("下载的素材超过大小限制")
        }
        try FileManager.default.moveItem(at: download, to: temp)
        return temp
    }

    static func parse(_ data: Data) throws -> [MaterialItem] {
        typealias Row = [String: Any]
        guard let rows = try JSONSerialization.jsonObject(with: data) as? [Row] else { throw MaterialError("在线清单格式有误") }
        var seen = Set<String>()
        return try rows.map { row in
            guard let uuid = row["uuid"] as? String, UUID(uuidString: uuid)?.uuidString.lowercased() == uuid, seen.insert(uuid).inserted,
                  let name = row["name"] as? String, let tags = row["badges"] as? [String], tags.count >= 2,
                  let version = row["version"] as? Int, (0...3).contains(version),
                  let hash = row["sha256"] as? String, hash.count == 64, hash.allSatisfy(\.isHexDigit),
                  let bytes = row["bytes"] as? Int, (1...MaterialPath.fileLimit).contains(bytes),
                  let file = row["download_url"] as? String, file == "https://epassfile.slstudio.top/assets_next/\(uuid).zip",
                  row["poster"] as? String == "previews/\(uuid).jpg", row["preview"] as? String == "previews/\(uuid).mp4" else {
                throw MaterialError("素材清单校验失败，请刷新或更新管理器。")
            }
            let overlay = row["overlay"] as? Row
            let fields = (overlay?["options"] as? Row ?? [:]).values.compactMap { $0 as? String }
            let detail = row["desc"] as? String ?? ""
            let terms = [name, detail, overlay?["type"] as? String ?? ""] + tags + fields
            let base = "https://epmanifest.iccmc.cc/operators/next/previews/" + uuid
            return MaterialItem(uuid: uuid, name: name, detail: detail, screen: row["screen"] as? String ?? "", bytes: bytes,
                                poster: URL(string: base + ".jpg"), movie: URL(string: base + ".mp4"), version: version,
                                tags: tags, search: terms.joined(separator: " ").lowercased(), download: URL(string: file), hash: hash)
        }
    }

    static func catalog() async throws -> [MaterialItem] {
        let source = URL(string: "https://epmanifest.iccmc.cc/operators/next/manifest.json")!
        let file = try await MaterialDownload { _ in }.fetch(source, limit: 12 * 1024 * 1024)
        defer { try? FileManager.default.removeItem(at: file) }
        return try parse(Data(contentsOf: file))
    }

    func download(_ item: MaterialItem) async throws -> MaterialItem {
        guard let url = item.download else { throw MaterialError("素材下载地址无效") }
        let file = try await fetch(url, limit: item.bytes)
        defer { try? FileManager.default.removeItem(at: file) }
        update(0.9)
        let data = try Data(contentsOf: file, options: [.mappedIfSafe])
        guard data.count == item.bytes, data.materialSHA256 == item.hash else {
            throw MaterialError("素材包长度或 SHA-256 校验失败，请刷新后重试。")
        }
        update(0.95)
        return try await MaterialStore.shared.importZIP(file, expected: item.uuid)
    }
}
