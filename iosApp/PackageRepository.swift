import Foundation

func packageOrder(_ a: String, _ b: String) -> Int {
    // Compare numeric segments as decimal strings, including revisions too large for UInt64.
    func parts(_ value: String) -> [Substring] {
        value.split(separator: ".").map { $0.drop(while: { $0 == "0" }) }
    }
    func compare(_ a: Substring, _ b: Substring) -> Int {
        if a.count != b.count { return a.count < b.count ? -1 : 1 }
        return a == b ? 0 : (a < b ? -1 : 1)
    }
    let x = a.components(separatedBy: "-r"), y = b.components(separatedBy: "-r")
    let left = parts(x[0]), right = parts(y[0])
    for (a, b) in zip(left, right) where a != b { return compare(a, b) }
    if left.count != right.count { return left.count < right.count ? -1 : 1 }
    let l = x.count > 1 ? x[1] : "0", r = y.count > 1 ? y[1] : "0"
    return compare(l.drop(while: { $0 == "0" }), r.drop(while: { $0 == "0" }))
}

private let invalidSource = PassIssue("请输入 HTTPS 清单地址，例如 https://example.org/manifest.json")
private let badManifest = PassIssue("软件源清单格式无效或兼容条件不完整。")

private func fetchPackageData(_ url: URL, limit: Int, progress: @escaping @MainActor (Int) -> Void) async throws -> Data {
    var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 25)
    request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
    let session = URLSession(configuration: .ephemeral, delegate: DirectSession(), delegateQueue: nil)
    defer { session.invalidateAndCancel() }
    let (bytes, response) = try await session.bytes(for: request)
    guard let http = response as? HTTPURLResponse, http.statusCode == 200, response.url == url else {
        throw PassIssue("软件源返回 HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)")
    }
    guard response.expectedContentLength <= Int64(limit) else { throw PassIssue("下载超过大小限制。") }
    var data = Data(), last = -1
    for try await byte in bytes {
        guard data.count < limit else { throw PassIssue("下载超过大小限制。") }
        data.append(byte)
        if data.count % 16384 == 0 {
            try Task.checkCancellation()
            let percent = data.count * 100 / limit
            if percent != last { await progress(percent); last = percent }
        }
    }
    try Task.checkCancellation()
    return data
}

struct PackageAsset {
    let url: URL
    let bytes: Int
    let hash: String

    init(_ record: Any?, source: URL, suffix: String, limit: Int) throws {
        guard let entry = record as? [String: Any],
              let path = entry["path"] as? String, path.packageMatches("[a-zA-Z0-9_+-][a-zA-Z0-9_.+/-]*"),
              path.hasSuffix(suffix), !path.components(separatedBy: "/").contains(where: { ["", ".", ".."].contains($0) }),
              let url = URL(string: path, relativeTo: source)?.absoluteURL,
              let length = packageInteger(entry["bytes"]), (1...limit).contains(length),
              let hash = entry["sha256"] as? String, hash.packageMatches("[a-f0-9]{64}") else { throw badManifest }
        self.url = url
        self.bytes = length
        self.hash = hash
    }

    func download(progress: @escaping @MainActor (Int) -> Void = { _ in }) async throws -> Data {
        let data = try await fetchPackageData(url, limit: bytes, progress: progress)
        guard data.count == bytes, data.passDigest == hash else { throw PassIssue("仓库文件不完整或 SHA-256 不匹配。") }
        await progress(100)
        return data
    }
}

struct PackageRelease: Identifiable {
    let raw: [String: Any]
    let name, description, version: String
    let compatibility: PackageCompatibility
    let artifact: PackageAsset
    let icon: PackageAsset?
    var id: String { artifact.hash }

    static func parse(_ value: Any?, source: URL, firmware: Bool) throws -> [PackageRelease] {
        guard let rows = value as? [[String: Any]] else { throw badManifest }
        var result = [PackageRelease]()
        var versions = [String: [PackageCompatibility]]()
        for row in rows {
            guard let version = row["version"] as? String, version.utf8.count <= 64,
                  firmware ? version.packageMatches("[0-9]+(?:[.][0-9]+)*") : version.eppkVersion,
                  row["screens"] == nil, firmware || row["abi"] == nil,
                  let spec = row["compatibility"] as? [String: Any],
                  Set(spec.keys) == (firmware ? ["platforms", "arch"] : ["platforms", "arch", "abi"]),
                  let platforms = spec["platforms"] as? [String], let arch = spec["arch"] as? [String], arch.count == 1
            else { throw badManifest }
            let values = spec["abi"] as? [Any] ?? []
            let abi = values.compactMap(packageInteger)
            guard abi.count == values.count else { throw badManifest }
            let support = try PackageCompatibility(platforms, arch[0], abi, firmware: firmware)
            for prior in versions[version] ?? [] where prior.arch == support.arch && !prior.platforms.isDisjoint(with: support.platforms) {
                if firmware || !prior.abi.isDisjoint(with: support.abi) { throw PassIssue("同版本的兼容范围重叠。") }
            }
            versions[version, default: []].append(support)
            let asset = try PackageAsset(row["artifact"], source: source, suffix: firmware ? ".zip" : ".eppk",
                                         limit: firmware ? 256 << 20 : 32 << 20)
            let icon = try row["icon"].map { try PackageAsset($0, source: source, suffix: ".png", limit: 65536) }
            if firmware {
                guard let abi = packageInteger(row["abi"]), (1...65535).contains(abi),
                      let root = row["rootfs"] as? String, root.packageMatches("[a-f0-9]{64}"),
                      let targets = row["targets"] as? [String: String], !targets.isEmpty,
                      targets.allSatisfy({ ["boot", "rootfs", "opensbi", "bmc"].contains($0.key) && $0.value.packageMatches("[a-f0-9]{64}") })
                else { throw badManifest }
                if row["bmc_bytes"] != nil || row["bmc_layout"] != nil {
                    let layout = packageInteger(row["bmc_layout"])
                    guard targets["bmc"] != nil, let size = packageInteger(row["bmc_bytes"]),
                          (layout == 1 && (288...0x180000).contains(size)) || (layout == 2 && (296...0x1e0000).contains(size))
                    else { throw PassIssue("固件的 BMC 分区信息无效。") }
                }
            }
            guard let name = firmware ? "系统固件" : row["name"] as? String else { throw badManifest }
            result.append(PackageRelease(raw: row, name: name, description: row["description"] as? String ?? "",
                                         version: version, compatibility: support, artifact: asset, icon: icon))
        }
        return result.sorted { packageOrder($0.version, $1.version) > 0 }
    }
}

struct PackageItem: Identifiable {
    let id, package, scope: String
    let uuid: String?
    let releases: [PackageRelease]

    func verify(_ info: Eppk, release: PackageRelease) throws {
        guard info.id == id, info.package == package, info.uuid == uuid, info.version == release.version,
              info.compatibility == release.compatibility else { throw PassIssue("软件包与软件源清单不一致。") }
    }
}

struct PackageRepository {
    static let defaultURL = "https://epmanifest.iccmc.cc/eprv/manifest.json"
    let channel: String
    let packages: [PackageItem]
    let firmware: [PackageRelease]

    static func fetch(_ source: String) async throws -> Self {
        guard let url = URL(string: source.trimmingCharacters(in: .whitespacesAndNewlines)) else { throw invalidSource }
        try checkURL(url)
        return try await Self(source: url, data: fetchPackageData(url, limit: 2 << 20, progress: { _ in }))
    }

    private static func checkURL(_ url: URL) throws {
        guard url.scheme?.lowercased() == "https", let host = url.host, !host.isEmpty,
              url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
              url.path.hasSuffix(".json") else { throw invalidSource }
    }

    init(source: URL, data: Data) throws {
        try Self.checkURL(source)
        guard data.count <= 2 << 20, String(data: data, encoding: .utf8) != nil else { throw badManifest }
        let doc = try objectJSON(data)
        guard packageInteger(doc["schema"]) == 3, let channel = doc["channel"] as? String,
              ["board", "platform", "arch", "screen"].allSatisfy({ doc[$0] == nil }),
              let rows = doc["packages"] as? [[String: Any]] else { throw badManifest }
        self.channel = channel
        var ids = Set<String>(), names = Set<String>()
        packages = try rows.map { row in
            guard let id = row["id"] as? String, id.packageMatches("[a-z][a-z0-9_-]{0,33}"),
                  let pkg = row["package"] as? String, pkg == "epass-" + id.replacingOccurrences(of: "_", with: "-"),
                  ids.insert(id).inserted, names.insert(pkg).inserted,
                  let scope = row["scope"] as? String, ["app", "system"].contains(scope),
                  let kind = row["kind"] as? String, kind == "app" || (kind == "component" && scope == "system")
            else { throw badManifest }
            let uuid = (row["uuid"] as? String)?.packageUUID
            let releases = try PackageRelease.parse(row["releases"], source: source, firmware: false)
            guard !releases.isEmpty, kind != "app" || uuid != nil else { throw badManifest }
            return PackageItem(id: id, package: pkg, scope: scope, uuid: kind == "app" ? uuid : nil, releases: releases)
        }
        firmware = try PackageRelease.parse(doc["firmware"], source: source, firmware: true)
    }
}
