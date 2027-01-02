import Foundation
import Darwin

enum BmcMigration {
    static let reconnect = PassIssue("无法确认上次分区升级结果，请重新连接原通行证并核对。")
    static let unavailable = PassIssue("没有适用于这台通行证的官方过渡固件，请检查软件源或联系维护者。")
    static let recovery = PassIssue("分区升级无法继续。请在电脑网页端「工具 → 首次刷机」恢复，此操作会清空数据。")
    static let power = PassIssue("请将通行证接入外部电源后再继续。")
    static let sync = PassIssue("请让通行证保持开机，等待擦身记录同步完成。")
    static let busy = PassIssue("设备仍有待处理的更新，请先核对提交状态。")
    static let wait = PassIssue("请等待通行证正常启动后再核对系统版本。")
    static let source = PassIssue("只有官方软件源的新版整包可以升级 BMC 分区。")
    static let retry = PassIssue("仍是旧分区，未发现待执行的升级。请点「继续系统更新」重新确认。")

    static func pending(owner: String) -> Bool {
        guard owner.packageMatches("[0-9a-f]{12}") else { return true }
        return BmcStore(owner: owner).active
    }

    private static func fields(_ text: String) throws -> [String: String] {
        let result = try updateFields(text.trimmingCharacters(in: .whitespacesAndNewlines))
        guard !result.isEmpty, result.allSatisfy({ !$0.key.isEmpty && !$0.value.isEmpty }) else { throw reconnect }
        return result
    }

    static func ready(_ reply: String) throws -> Bool {
        let result = try fields(reply)
        return result["armed"] == "1" && result["state"] == "1" && result["mainsys"] == "1"
    }

    static func conditions(ota: String, street: String, charger: String) throws {
        let state = try fields(ota)
        let keys: Set<String> = ["pending", "requested", "stage", "state", "session", "ack", "consumed",
                                 "durable", "error", "bmc_staged", "bmc_committed"]
        let modern = keys.union(["repair", "finished"])
        guard [keys, modern, modern.union(["guard_error"])].contains(Set(state.keys)),
              state.values.allSatisfy({ UInt32($0) != nil }),
              ["pending", "requested", "error", "bmc_staged", "bmc_committed", "repair", "guard_error"]
                .allSatisfy({ state[$0, default: "0"] == "0" }) else { throw busy }
        let pass = try objectJSON(Data(street.utf8))
        guard packageInteger(pass["unread"]) == 0 else { throw sync }
        let charge = try fields(charger)
        guard charge["pg"] == "1", ["sdp", "cdp", "dcp", "unk", "none"].contains(charge["vbus"] ?? "") else {
            throw power
        }
    }

    static func refusal(_ answer: String) -> PassIssue? {
        switch answer {
        case "power_required": return power
        case "sync_required": return sync
        case "busy": return PassIssue("设备正在执行其他操作，请稍后再试。")
        case "logo_invalid": return PassIssue("原开机 Logo 无法迁移。请在「设备 → 开机 Logo」恢复默认图案或写入新图，再到「设备 → 系统更新 → 继续系统更新」重试。")
        case "unsupported": return recovery
        default: return nil
        }
    }
}

struct BmcBridge {
    static let url = URL(string: "https://epmanifest.iccmc.cc/eprv/migrations/v2.json")!
    let allowed: Set<String>
    let asset: PackageAsset
    let version: String

    init(_ data: Data) throws {
        let doc = try objectJSON(data)
        let format = "[a-zA-Z0-9._+-]{1,31}"
        guard packageInteger(doc["schema"]) == 1, packageInteger(doc["from"]) == 1, packageInteger(doc["to"]) == 2,
              doc["platform"] as? String == "srgncity", let list = doc["versions"] as? [String],
              !list.isEmpty, Set(list).count == list.count, list.allSatisfy({ $0.packageMatches(format) }),
              let row = doc["bridge"] as? [String: Any], let path = row["path"] as? String,
              path.packageMatches("[a-zA-Z0-9_-][a-zA-Z0-9._-]*[.]bin"),
              let version = row["version"] as? String, version.packageMatches(format) else { throw BmcMigration.unavailable }
        self.version = version
        allowed = Set(list)
        asset = try PackageAsset(row, source: Self.url, suffix: ".bin", limit: 0x180000)
        guard asset.bytes >= 296 else { throw BmcMigration.unavailable }
    }

    static func fetch() async throws -> BmcBridge {
        let session = URLSession(configuration: .ephemeral, delegate: DirectSession(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(from: url)
        guard response.url == url, (response as? HTTPURLResponse)?.statusCode == 200 else { throw BmcMigration.unavailable }
        var data = Data()
        for try await byte in bytes {
            guard data.count < (2 << 20) else { throw BmcMigration.unavailable }
            data.append(byte)
        }
        return try BmcBridge(data)
    }

    func accepts(_ board: UpdateBoard) -> Bool {
        board.platform == "srgncity" && (board.bridge ? board.version == version :
            board.layout < 2 && allowed.contains(board.version))
    }
}

struct BmcCheckpoint: Codable {
    enum Phase: String, Codable { case prepared, bridgeCommit, switchSent, finalCommit, unsupported }
    enum Step { case bridge, restart, migrate, checkSwitch, install, verify }

    let owner, arch, sourceVersion, bridgeVersion, finalVersion, releaseVersion: String
    let bridgeHash, targetHash, rootfs: String
    var phase = Phase.prepared
    var receipt: BootReceipt?

    func next(_ board: UpdateBoard) throws -> Step {
        guard board.id == owner, board.platform == "srgncity" else { throw BmcMigration.reconnect }
        if phase == .unsupported { throw BmcMigration.recovery }
        if board.bridge {
            guard board.version == bridgeVersion else { throw BmcMigration.reconnect }
            if board.layout == 2 { return phase == .finalCommit ? .restart : .install }
            guard board.layout == 1 else { throw BmcMigration.reconnect }
            switch phase {
            case .prepared, .bridgeCommit: return .migrate
            case .switchSent: return .checkSwitch
            default: throw BmcMigration.recovery
            }
        }
        if board.layout == 2 {
            guard board.version == finalVersion else { throw BmcMigration.reconnect }
            return .verify
        }
        guard board.version == sourceVersion else { throw BmcMigration.reconnect }
        switch phase {
        case .prepared: return .bridge
        case .bridgeCommit: return .restart
        default: throw BmcMigration.recovery
        }
    }

    func switching(_ board: UpdateBoard, manuallyConfirmed: Bool, idle: Bool) throws -> Self {
        switch try next(board) {
        case .migrate: break
        case .checkSwitch:
            guard idle else { throw BmcMigration.reconnect }
            guard manuallyConfirmed else { throw BmcMigration.retry }
        default: throw BmcMigration.reconnect
        }
        var result = self
        result.phase = .switchSent
        result.receipt = nil
        return result
    }

    func validateBridge(_ data: Data) throws {
        guard (296...0x180000).contains(data.count), data.passDigest == bridgeHash,
              data[288..<296].elementsEqual("EPN-MIG2".utf8),
              data[48..<80].prefix(while: { $0 != 0 }).elementsEqual(bridgeVersion.utf8) else {
            throw BmcMigration.unavailable
        }
    }

    func matchesSystem(_ firmware: [String: Any]) -> Bool {
        firmware["rootfs"] as? String == rootfs && firmware["bmc_version"] as? String == finalVersion
    }
}

/// Keep verified images and a crash-safe checkpoint on this phone until the
/// running application and the device catalog both confirm the final build.
struct BmcStore {
    let owner: String
    private let folder: URL
    private var journal: URL { folder.appendingPathComponent("pending.json") }
    private var firmware: URL { folder.appendingPathComponent("firmware.zip") }
    private var bridge: URL { folder.appendingPathComponent("bridge.bin") }
    var active: Bool { FileManager.default.fileExists(atPath: journal.path) }

    init(owner: String, base: URL = .applicationSupportDirectory) {
        self.owner = owner
        folder = base.appendingPathComponent("BmcMigration/v2/" + owner, isDirectory: true)
    }

    private func persist(_ data: Data, at url: URL) throws {
        let tmp = folder.appendingPathComponent(UUID().uuidString + ".tmp")
        defer { try? FileManager.default.removeItem(at: tmp) }
        try data.write(to: tmp, options: .withoutOverwriting)
        let handle = try FileHandle(forWritingTo: tmp)
        defer { try? handle.close() }
        try handle.synchronize()
        guard rename(tmp.path, url.path) == 0 else { throw PassIssue("无法保存分区升级进度，已停止。") }
    }

    func begin(_ state: BmcCheckpoint, target: Data, transition: Data?) throws {
        guard !active, owner.packageMatches("[0-9a-f]{12}"), state.owner == owner,
              state.phase == .prepared, target.passDigest == state.targetHash else { throw BmcMigration.reconnect }
        if let transition { try state.validateBridge(transition) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues(), location = folder
        values.isExcludedFromBackup = true
        try location.setResourceValues(values)
        do {
            try persist(target, at: firmware)
            if let transition { try persist(transition, at: bridge) }
            try save(state)
        } catch {
            if !active {
                try? FileManager.default.removeItem(at: firmware)
                try? FileManager.default.removeItem(at: bridge)
            }
            throw error
        }
    }

    func save(_ state: BmcCheckpoint) throws {
        guard state.owner == owner else { throw BmcMigration.reconnect }
        try persist(JSONEncoder().encode(state), at: journal)
    }

    func state() throws -> BmcCheckpoint {
        let record = try JSONDecoder().decode(BmcCheckpoint.self, from: Data(contentsOf: journal))
        guard record.owner == owner else { throw BmcMigration.reconnect }
        return record
    }

    func bridgeData(_ state: BmcCheckpoint) throws -> Data {
        let data = try Data(contentsOf: bridge)
        try state.validateBridge(data)
        return data
    }

    func target(_ state: BmcCheckpoint) throws -> Data {
        let data = try Data(contentsOf: firmware, options: .mappedIfSafe)
        guard (1...(256 << 20)).contains(data.count), data.passDigest == state.targetHash else { throw BmcMigration.unavailable }
        return data
    }

    func finish(_ state: BmcCheckpoint, firmware info: [String: Any]) throws {
        guard state.owner == owner, state.matchesSystem(info) else { throw BmcMigration.wait }
        try FileManager.default.removeItem(at: journal)
        try? FileManager.default.removeItem(at: firmware)
        try? FileManager.default.removeItem(at: bridge)
        try? FileManager.default.removeItem(at: folder)
    }
}
