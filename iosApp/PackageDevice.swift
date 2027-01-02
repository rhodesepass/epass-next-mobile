import Foundation
import Combine

struct PackageInstalled: Identifiable {
    let id, name, package, version, scope, source, uuid: String
    let row: [String: Any]
    var key: String { source + "/" + id }
    var description: String { row["description"] as? String ?? "" }
    var selected: Bool { row["selected"] as? Bool == true }
    var storage: String {
        ["rom": "内置", "sd": "SD 卡", "nand": "系统盘", "debug": "调试覆盖", "manual-sd": "SD 卡 · 手动"][source] ?? "系统盘 · 手动"
    }
    var state: String {
        switch row["state"] as? String {
        case "active": return row["running"] as? Bool == true ? "运行中" : "已选用"
        case "conflict": return "同名冲突"
        case "superseded": return "未选用"
        case "incompatible": return "不兼容"
        default: return "待修复"
        }
    }

    init(_ row: [String: Any]) throws {
        guard let id = row["id"] as? String, let name = row["name"] as? String,
              let scope = row["scope"] as? String, let source = row["source"] as? String else {
            throw PassIssue("设备软件包列表不完整。")
        }
        self.id = id
        self.name = name
        self.scope = scope
        self.source = source
        self.package = row["package"] as? String ?? ""
        self.version = row["version"] as? String ?? ""
        self.uuid = (row["uuid"] as? String)?.lowercased() ?? ""
        self.row = row
    }
}

struct PackageMount: Equatable {
    let mount: Int
    let boot: String
}

struct PackageCatalog {
    let owner: String
    let card: PackageMount?
    let platform, arch: String
    let abi: Int
    let rows: [PackageInstalled]
    let firmware: [String: Any]

    init(_ doc: [String: Any], owner: String, boot: String?, platform: String?) throws {
        guard packageInteger(doc["schema"]) == 3, let firmware = doc["firmware"] as? [String: Any],
              let value = firmware["platform"] as? String, value == platform, value.packageMatches("[a-z][a-z0-9_-]{0,31}"),
              let arch = firmware["arch"] as? String, arch.packageMatches("[a-z0-9][a-z0-9_-]{0,31}"),
              let abi = packageInteger(doc["abi"]), (1...65535).contains(abi),
              let items = doc["items"] as? [[String: Any]] else {
            throw PassIssue("设备清单格式不支持，或设备与系统报告的平台不一致。")
        }
        rows = try items.map(PackageInstalled.init)
        self.owner = owner
        self.platform = value
        self.arch = arch
        self.abi = abi
        self.firmware = firmware
        if let boot, boot.packageMatches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\n"),
           let mount = packageInteger(doc["sdMount"]), mount > 0 {
            card = PackageMount(mount: mount, boot: boot)
        } else { card = nil }
    }

    func mismatch(_ spec: PackageCompatibility) -> String? {
        if !spec.platforms.contains(platform) { return "平台不匹配" }
        if spec.arch != arch { return "处理器架构不匹配" }
        if !spec.abi.isEmpty && !spec.abi.contains(abi) { return "系统 ABI 不匹配" }
        return nil
    }
}

struct PackageAction: Identifiable {
    let id = UUID()
    let system: Bool
    let info: Eppk?
    let data: Data?
    let removal: PackageInstalled?
    var scope: String { system ? "system" : "app" }
    var title: String { removal?.name ?? info?.name ?? "" }
    var version: String { removal?.version ?? info?.version ?? "" }

    init(system: Bool, info: Eppk, data: Data) {
        self.system = system
        self.info = info
        self.data = data
        removal = nil
    }

    init(removing item: PackageInstalled) {
        system = item.scope == "system"
        info = nil
        data = nil
        removal = item
    }

    func target(_ catalog: PackageCatalog, card: PackageMount?, override: String? = nil) throws -> PackageTarget {
        let storage = card == nil ? "nand" : "sd"
        if let card, catalog.card != card { throw PassIssue("设备已重启或 SD 卡已改变，请刷新后重新选择。") }
        if let removal {
            guard removal.source == storage, removal.id.packageMatches("[a-z][a-z0-9_-]{0,33}"),
                  catalog.rows.filter({ $0.id == removal.id && $0.source == storage }).count == 1,
                  catalog.rows.contains(where: { $0.key == removal.key && $0.scope == scope && $0.package == removal.package &&
                      $0.uuid == removal.uuid && $0.version == removal.version })
            else { throw PassIssue("软件包已变化，请刷新后重新选择。") }
            return PackageTarget(actionID: id, owner: catalog.owner, card: card, current: removal.version, downgrade: false)
        }
        guard let info else { throw PassIssue("找不到软件包。") }
        if let mismatch = catalog.mismatch(info.compatibility) { throw PassIssue("软件包与设备的\(mismatch)。") }
        let builtin = catalog.rows.first { $0.source == "rom" && $0.id == info.id }
        if system {
            guard builtin != nil, card == nil else { throw PassIssue("此包不属于当前设备的系统组件。") }
        } else {
            guard info.uuid != nil, builtin == nil else { throw PassIssue("请在「系统更新」中安装系统包。") }
            if card != nil && !info.sd { throw PassIssue("此软件包不能安装到 SD 卡。") }
        }
        for row in catalog.rows where row.source == storage || row.source == "rom" {
            let sameID = row.id == info.id
            let sameUUID = info.uuid != nil && row.uuid == info.uuid
            if sameID || sameUUID || row.package == info.package {
                guard sameID, row.package == info.package, row.uuid == (info.uuid ?? ""), row.scope == scope else {
                    throw PassIssue("应用标识与设备上已有的软件包冲突。")
                }
            }
        }
        let prior = catalog.rows.first { $0.source == storage && $0.package == info.package }
        let active = (builtin != nil && prior?.selected != true) ? builtin : prior
        let current = override ?? active?.version
        if let current, !current.eppkVersion { throw PassIssue("已安装版本未知，无法判断是否降级。") }
        return PackageTarget(actionID: id, owner: catalog.owner, card: card, current: current,
                             downgrade: current.map { packageOrder(info.version, $0) < 0 } ?? false)
    }
}

struct PackageTarget: Equatable {
    let actionID: UUID
    let owner: String
    let card: PackageMount?
    let current: String?
    let downgrade: Bool
}

struct PackageDowngrade: Error {
    let package, version, current: String
}

struct PackageJob: Codable, Equatable {
    let id, owner: String
    let system, removing: Bool
    let storage: String

    enum Result { case waiting, completed, rejected, missing }

    func result(_ reply: [String: Any]) throws -> Result {
        let invalid = PassIssue("任务回执与请求不符，请重新核对。")
        guard let code = packageInteger(reply["error"] ?? 0), code >= 0,
              reply["job"] == nil || reply["job"] as? String == id else { throw invalid }
        if let pending = reply["pending"] {
            guard let flag = pending as? NSNumber, CFGetTypeID(flag) == CFBooleanGetTypeID() else { throw invalid }
            if flag.boolValue {
                guard reply["job"] as? String == id, code == 0 else { throw invalid }
                return .waiting
            }
        }
        if let raw = reply["request"] {
            guard let request = raw as? [String: Any],
                  request["job"] == nil || request["job"] as? String == id,
                  request["action"] as? String == (removing ? "remove" : "install"),
                  request["scope"] == nil || request["scope"] as? String == (system ? "system" : "app"),
                  request["storage"] == nil || request["storage"] as? String == storage else { throw invalid }
        }
        // ENOENT can mean the worker has already pruned the job. It is not proof
        // that installation failed, even when old firmware omits the job ID.
        if code == 2 { return .missing }
        guard reply["job"] as? String == id else { throw invalid }
        if code != 0 {
            guard reply["pending"] != nil || [16, 19, 28, 74, 93, 95, 114, 116].contains(code) else { throw invalid }
            return .rejected
        }
        guard reply["pending"] != nil, reply["request"] != nil else { throw invalid }
        return .completed
    }
}

struct PackageJobMissing: Error {
    let job: PackageJob
}

@MainActor final class PackageJobStore: ObservableObject {
    static let shared = PackageJobStore()
    private let directory: URL
    private let defaults: UserDefaults
    private let legacyKey = "epass.pendingPackageJob"
    @Published private(set) var pending = [String: PackageJob]()

    init(base: URL = .applicationSupportDirectory, defaults: UserDefaults = .standard) {
        directory = base.appendingPathComponent("PackageJobs", isDirectory: true)
        self.defaults = defaults
    }

    private func file(_ owner: String) throws -> URL {
        guard owner.packageMatches("[0-9a-f]{12}") else { throw PassIssue("设备编号无效。") }
        return directory.appendingPathComponent(owner + ".json")
    }

    private func write(_ job: PackageJob) throws {
        let url = try file(job.owner)
        guard job.id.packageMatches("[0-9a-f]{32}"), ["nand", "sd"].contains(job.storage) else {
            throw PassIssue("软件包任务记录格式无效。")
        }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues(), folder = directory
        values.isExcludedFromBackup = true
        try folder.setResourceValues(values)
        try JSONEncoder().encode(job).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    @discardableResult func load(_ owner: String) throws -> PackageJob? {
        let url = try file(owner)
        var stored: PackageJob?
        do {
            let record = try JSONDecoder().decode(PackageJob.self, from: Data(contentsOf: url))
            guard record.owner == owner, record.id.packageMatches("[0-9a-f]{32}"),
                  ["nand", "sd"].contains(record.storage) else { throw PassIssue("软件包任务记录与设备不符。") }
            stored = record
        } catch CocoaError.fileReadNoSuchFile {}
        // Only migrate the original device's entry. A crash between the two
        // writes leaves an identical duplicate, never a command to replay.
        if let bytes = defaults.data(forKey: legacyKey), try objectJSON(bytes)["owner"] as? String == owner {
            let legacy = try JSONDecoder().decode(PackageJob.self, from: bytes)
            if let stored, stored != legacy { throw PassIssue("上次任务记录冲突，请先核对设备。") }
            if stored == nil { try write(legacy); stored = legacy }
            defaults.removeObject(forKey: legacyKey)
        }
        if pending[owner] != stored { pending[owner] = stored }
        return stored
    }

    func begin(_ job: PackageJob) throws {
        guard try load(job.owner) == nil else { throw PassIssue("请先查询上次任务。") }
        try write(job)
        pending[job.owner] = job
    }

    func finish(_ job: PackageJob) throws {
        guard try load(job.owner) == job else { throw PassIssue("任务已改变，请重新核对。") }
        try FileManager.default.removeItem(at: file(job.owner))
        pending[job.owner] = nil
    }
}

@MainActor
struct PackageDevice {
    let link: DeviceLink
    let owner: String
    let wifi: PassHTTP?
    private let path = "/run/epass-packages/catalog.json"

    init(link: DeviceLink, owner: String) {
        self.link = link
        self.owner = owner
        wifi = link.network.client
    }

    private func check(_ needsWifi: Bool = true) throws {
        guard owner == link.peerID else { throw PassIssue("设备已改变，请重新连接原通行证。") }
        if needsWifi && (wifi == nil || link.network.client !== wifi) { throw PassIssue("请先建立通行证的 Wi-Fi 管理连接。") }
    }

    func catalog(refresh: Bool = false) async throws -> PackageCatalog {
        try check(refresh)
        // procfs reports a zero length, so read the boot UUID with an explicit range.
        let boot = try? await link.efs(2, "/proc/sys/kernel/random/boot_id", count: 37).data
        if refresh {
            let reply = try await send(["action": "catalog"])
            guard reply["path"] as? String == path else { throw PassIssue("设备返回的目录位置无效。") }
        }
        let data = try await link.readFile(path, limit: 1 << 20)
        try check(refresh)
        return try PackageCatalog(objectJSON(data), owner: owner, boot: boot.flatMap { String(data: $0, encoding: .utf8) },
                                  platform: link.identity?["platform"] as? String)
    }

    @discardableResult private func send(_ payload: [String: Any], job: PackageJob? = nil) async throws -> [String: Any] {
        try check()
        let raw = try JSONSerialization.data(withJSONObject: payload)
        let reply = try await objectJSON(link.efs(17, count: raw.count, body: raw).data)
        try check()
        if let id = payload["job"] as? String, reply["job"] != nil && reply["job"] as? String != id {
            throw PassIssue("设备返回的任务编号不符。")
        }
        guard let code = packageInteger(reply["error"] ?? 0) else { throw PassIssue("设备返回的错误码无效。") }
        let polling = payload["action"] as? String == "poll"
        if let job, polling || code != 0 {
            switch try job.result(reply) {
            case .missing:
                guard polling else { throw PassIssue("未确认任务提交，请查询上次任务。") }
                throw PackageJobMissing(job: job)
            case .waiting: break
            case .completed, .rejected: try PackageJobStore.shared.finish(job)
            }
        }
        if code == 0 { return reply }
        if code == 114, reply["downgrade"] as? Bool == true,
           let pkg = reply["package"] as? String, let version = reply["version"] as? String,
           let current = reply["currentVersion"] as? String, current.eppkVersion {
            throw PackageDowngrade(package: pkg, version: version, current: current)
        }
        let messages = [16: "应用正在运行，请退出后重试。", 19: "SD 卡已移除，请重新选择。",
                        116: "设备版本或 SD 卡已改变，请刷新后重试。", 28: "可用空间不足，请为安装与解包留出空间。",
                        74: "文件校验失败，请重新选择安装包。", 93: "软件包与设备的平台、架构或系统接口不兼容。",
                        95: "设备不支持此安装范围或存储位置。"]
        throw PassIssue(messages[code] ?? "\(reply["message"] as? String ?? "操作失败")（\(code)）")
    }

    func submit(_ action: PackageAction, target: PackageTarget, expected: PackageTarget,
                progress: (String, Double?) -> Void) async throws -> PackageJob {
        try check()
        guard target.actionID == action.id, target.owner == owner, target.card == expected.card,
              try PackageJobStore.shared.load(owner) == nil else { throw PassIssue("请先核对此设备及上次任务。") }
        let fresh = try await catalog(refresh: true)
        guard try action.target(fresh, card: expected.card) == expected else { throw PassIssue("设备版本已改变，请刷新后重新选择。") }
        let job = PackageJob(id: UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased(),
                             owner: owner, system: action.system, removing: action.removal != nil,
                             storage: target.card == nil ? "nand" : "sd")
        var request: [String: Any] = ["job": job.id, "storage": job.storage, "scope": action.scope]
        if let card = target.card { request["mount"] = card.mount; request["boot"] = card.boot }
        var prep = request
        prep["action"] = "prepare"
        if let data = action.data { prep["bytes"] = data.count }
        let ready = try await send(prep)
        do {
            let dir = "/overlay/persist/packages/jobs/" + job.id
            if let card = target.card {
                let record = try await objectJSON(link.readFile(dir + "/request.json", limit: 65536))
                guard record["job"] as? String == job.id, record["action"] as? String == "prepare",
                      record["scope"] as? String == action.scope, record["storage"] as? String == "sd",
                      packageInteger(record["mount"]) == card.mount, record["boot"] as? String == card.boot else {
                    throw PassIssue("无法核对安装任务的 SD 卡，请刷新后重新选择。")
                }
            }
            if let removal = action.removal {
                request["action"] = "remove"
                request["id"] = removal.id
            } else if let info = action.info, let data = action.data {
                let path = (target.card == nil ? dir : "/sd/.epass/packages/.jobs/" + job.id) + "/image.eppk"
                guard ready["stage"] as? String == path else { throw PassIssue("设备返回的安装暂存位置不正确。") }
                try await stage(path, data: data, progress: progress)
                request["action"] = "install"
                request["targetPackage"] = info.package
                request["targetVersion"] = info.version
                if target.downgrade, let current = target.current {
                    request["allowDowngrade"] = true
                    request["fromVersion"] = current
                }
            } else { throw PassIssue("找不到软件包。") }
            try Task.checkCancellation()
            try check()
            // Persist before submission. A lost reply can conceal a running installer.
            try PackageJobStore.shared.begin(job)
        } catch {
            request["action"] = "discard"
            _ = await Task { try? await send(request) }.value
            throw error
        }
        progress(job.removing ? "正在移除…" : "正在安装…", nil)
        try await send(request, job: job)
        return job
    }

    private func stage(_ path: String, data: Data, progress: (String, Double?) -> Void) async throws {
        try check()
        var last = -1
        try await link.writeStagedFile(path, data: data, verifyReadback: true) { end in
            try check()
            let percent = 100 * end / data.count
            if percent == last { return }
            last = percent
            if end == data.count { progress("正在回读校验…", nil) }
            else { progress("正在上传…", Double(percent) / 100) }
        }
    }

    func poll(_ job: PackageJob) async throws -> String {
        guard job.owner == owner, try PackageJobStore.shared.load(owner) == job else {
            throw PassIssue("请重新连接原通行证，查询上次任务。")
        }
        let timeout = ContinuousClock.now.advanced(by: .seconds(90))
        while ContinuousClock.now < timeout {
            try await Task.sleep(for: .milliseconds(350))
            let reply: [String: Any]
            do { reply = try await send(["action": "poll", "job": job.id], job: job) }
            catch CocoaError.fileReadNoSuchFile {
                try check()
                throw PackageJobMissing(job: job)
            }
            if reply["pending"] as? Bool == true { continue }
            let label = job.removing ? "已移除" : (reply["downgrade"] as? Bool == true ? "已降级" : "已安装")
            return (job.system ? "系统组件" : "应用") + label + "。"
        }
        throw PassIssue("设备未返回结果，请重新连接后查询任务。")
    }
}

extension PackageDevice {
    func icon(_ row: PackageInstalled) async -> Data? {
        do {
            try check(false)
            if let hash = row.row["iconVersion"] as? String, !hash.isEmpty {
                guard hash.packageMatches("[a-f0-9]{64}") else { return nil }
                let directory = URL.cachesDirectory.appendingPathComponent("ePass-Icons")
                let file = directory.appendingPathComponent(hash)
                if let bytes = try? Data(contentsOf: file), bytes.passDigest == hash { return bytes }
                let bytes = try await link.exclusive {
                    try await link.readFile("/run/epass-packages/icons/" + hash, limit: 65536)
                }
                guard !bytes.isEmpty, bytes.passDigest == hash else { return nil }
                try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                try? bytes.write(to: file, options: .atomic)
                return bytes
            }
            let roots = ["nand": "/overlay/packages/app", "sd": "/sd/.epass/packages/app", "rom": "/rom/usr/lib/epass/apps",
                         "manual-nand": "/app", "manual-sd": "/sd/app", "debug": "/usr/local/epass-debug/app"]
            guard let root = roots[row.source], row.id.packageMatches("[a-z][a-z0-9_-]{0,33}"),
                  row.row["path"] as? String == root + "/" + row.id, let icon = row.row["icon"] as? String,
                  icon.components(separatedBy: "/").allSatisfy({ $0.packageMatches("[A-Za-z0-9_+@.-]+") && $0 != "." && $0 != ".." })
            else { return nil }
            return try await link.exclusive { try await link.readFile(root + "/" + row.id + "/" + icon, limit: 65536) }
        } catch { return nil }
    }
}
