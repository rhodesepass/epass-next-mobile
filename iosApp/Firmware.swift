import Foundation
import CryptoKit
import ZIPFoundation
import EPassShared

private typealias Record = [String: Any]

struct UpdateBoard: Equatable {
    let id, platform, version: String
    let slot: String?
    let layout, capacity: Int
    let bridge: Bool

    init(_ info: [String: Any]) throws {
        let invalid = PassIssue("无法确认 BMC 分区，请重新连接通行证")
        guard let id = info["device_id"] as? String, id.wholeMatch(of: #/[0-9a-f]{12}/#) != nil,
              let platform = info["platform"] as? String, !platform.isEmpty,
              let version = info["bmc_version"] as? String, !version.isEmpty else { throw invalid }
        self.id = id
        self.platform = platform
        self.version = version
        slot = info["bmc_slot"] as? String
        if ["bmc_layout", "bmc_slot_size", "bmc_slot", "bmc_migration"].allSatisfy({ info[$0] == nil }) {
            layout = 0; capacity = 0x180000; bridge = false
        } else {
            guard let layout = packageInteger(info["bmc_layout"]), [1, 2].contains(layout),
                  let size = packageInteger(info["bmc_slot_size"]), size == (layout == 2 ? 0x1e0000 : 0x180000),
                  let migration = packageInteger(info["bmc_migration"] ?? 0), [0, 1].contains(migration),
                  slot == "ota_0" || slot == "ota_1" else { throw invalid }
            self.layout = layout
            capacity = size
            bridge = migration == 1
        }
    }

    func check(_ http: PassHTTP) async throws {
        let info = try await objectJSON(http.request("GET", "bmc/firmware"))
        guard info["version"] as? String == version, info["project"] as? String == "epass_bmc",
              let active = info["running_partition"] as? String, ["ota_0","ota_1"].contains(active),
              active == info["boot_partition"] as? String, (slot == nil || slot == active),
              info["committed"] as? Bool == false,
              (info["bmc_slot_size"] == nil && layout != 2 || packageInteger(info["bmc_slot_size"]) == capacity),
              (info["bmc_layout"] == nil || packageInteger(info["bmc_layout"]) == layout),
              (info["bmc_migration"] == nil || packageInteger(info["bmc_migration"]) == (bridge ? 1 : 0))
        else { throw PassIssue("Wi-Fi 设备、分区或待启动状态不匹配") }
    }
}

struct UpdateBundle {
    let update: AppleUpdate
    let platform, arch, root, version: String
    let components: [String]
    let bmcLayout: Int?
    let bmcVersion: String?
    let targets: [String]
    let migrationSource: (release: PackageRelease, bytes: Data)?

    func needsMigration(_ board: UpdateBoard, source: String) -> Bool {
        source == PackageRepository.defaultURL && board.platform == "srgncity" &&
            platform == board.platform && (board.bridge || board.layout < 2) &&
            bmcLayout == 2 && migrationSource != nil
    }

    init(bytes: Data, release: PackageRelease? = nil) throws {
        let invalid = PassIssue("固件包格式、兼容信息或文件摘要错误")
        guard !bytes.isEmpty, bytes.count <= 256 << 20 else { throw invalid }
        let archive = try Archive(data: bytes, accessMode: .read)
        var seen = Set<String>()
        for entry in archive {
            guard seen.insert(entry.path).inserted else { throw PassIssue("ZIP 内有重名文件") }
        }
        func read(_ name: String, _ limit: Int = 1 << 20) throws -> Data {
            guard let entry = archive[name], entry.type == .file, entry.uncompressedSize > 0,
                  entry.uncompressedSize <= limit else { throw PassIssue("发布文件缺失或长度越界：\(name)") }
            var value = Data()
            let crc = try archive.extract(entry, bufferSize: 65536) { chunk in
                guard value.count + chunk.count <= entry.uncompressedSize else { throw invalid }
                value.append(chunk)
            }
            guard value.count == entry.uncompressedSize, crc == entry.checksum else { throw invalid }
            return value
        }
        let manifest = try objectJSON(read("release-manifest.json"))
        let indexData = try read("packages/packages.json")
        let index = try objectJSON(indexData)
        guard manifest["board"] as? String == "epass-next", let packages = manifest["packages"] as? Record,
              packages["sha256"] as? String == indexData.passDigest,
              let root = packages["rootfs_id"] as? String, root.wholeMatch(of: #/[a-f0-9]{64}/#) != nil,
              packageInteger(index["schema"]) == 3, index["platform_package"] is Record,
              let abi = packageInteger(index["abi"]), (1...65535).contains(abi), abi == packageInteger(packages["abi"]),
              let platform = index["platform"] as? String, platform == manifest["platform"] as? String,
              let arch = index["arch"] as? String, let items = index["items"] as? [Record],
              let artifacts = manifest["artifacts"] as? [String: Record] else { throw invalid }
        self.root = root
        self.platform = platform
        self.arch = arch
        version = release?.version ?? String(root.prefix(12))
        components = try items.map { row in
            guard let spec = row["compatibility"] as? Record, let platforms = spec["platforms"] as? [String],
                  let cpus = spec["arch"] as? [String], cpus.count == 1,
                  let abis = spec["abi"] as? [Int], let name = row["name"] as? String,
                  let ver = row["version"] as? String else { throw invalid }
            let target = try PackageCompatibility(platforms, cpus[0], abis)
            guard target.platforms.contains(platform), target.arch == arch, target.abi.contains(abi) else {
                throw PassIssue("组件 \(name) 与固件不兼容")
            }
            return "\(name) · \(ver)"
        }
        let paths = ["boot": "boot.itb", "rootfs": "rootfs.ubi", "opensbi": "opensbi.itb", "bmc": "esp/epass_bmc.bin"]
        let sizes = ["boot": 10 << 20, "rootfs": 28 << 20, "opensbi": 1 << 20, "bmc": 0x1e0000]
        let metadata = manifest["esp_firmware"] as? Record ?? [:]
        var hashes = [String: String]()
        let transport = AppleUpdate()
        var layout: Int?, bmc: String?
        for (path, entry) in artifacts {
            if entry["ota_target"] == nil || entry["ota_target"] is NSNull { continue }
            guard let key = entry["ota_target"] as? String, paths[key] == path, let limit = sizes[key],
                  let size = packageInteger(entry["bytes"]), (1...limit).contains(size) else { throw invalid }
            let image = try read(path, size)
            let digest = Data(SHA256.hash(data: image))
            guard image.count == size, entry["sha256"] as? String == digest.passHex else { throw invalid }
            if key == "bmc" {
                guard image.count >= 288 else { throw invalid }
                let marker = String(decoding: image.dropFirst(288).prefix(8), as: UTF8.self)
                let kind = packageInteger(metadata["bmc_layout"]) ?? 1
                guard [1, 2].contains(kind), (metadata["bmc_layout"] == nil && metadata["bmc_bytes"] == nil)
                        || packageInteger(metadata["bmc_bytes"]) == image.count && packageInteger(metadata["bmc_layout"]) == kind else { throw invalid }
                if kind == 2 {
                    let name = "esp/partition-table.bin"
                    let table = try read(name, 0xc00)
                    guard marker == "EPN-LAY2", let record = artifacts[name],
                          record["ota_target"] == nil || record["ota_target"] is NSNull,
                          table.passDigest == "2f945b340086c49e7ca216687a970f81b59b91bbe722b35c806d7907c73696d9",
                          table.passDigest == record["sha256"] as? String,
                          table.count == packageInteger(record["bytes"]) else { throw invalid }
                } else {
                    guard !marker.hasPrefix("EPN-LAY"), !marker.hasPrefix("EPN-MIG"), size <= 0x180000 else { throw invalid }
                }
                layout = kind
                bmc = String(decoding: image[48..<80].prefix(while: { $0 != 0 }), as: UTF8.self)
            }
            hashes[key] = digest.passHex
            try transport.append(name: key, payload: image, digest: digest)
        }
        let defaults = manifest["default_ota_targets"] as? [String] ?? []
        guard manifest["default_ota_targets"] == nil || manifest["default_ota_targets"] is [String],
              Set(defaults + ["boot","rootfs"]).isSubset(of: hashes.keys),
              metadata["bmc_bytes"] == nil || layout != nil else { throw PassIssue("系统更新包缺少必需的镜像") }
        if let release {
            guard release.artifact.bytes == bytes.count, release.artifact.hash == bytes.passDigest,
                  release.raw["targets"] as? [String: String] == hashes, release.raw["rootfs"] as? String == root,
                  release.compatibility.platforms == [platform], release.compatibility.arch == arch,
                  packageInteger(release.raw["abi"]) == abi,
                  packageInteger(release.raw["bmc_layout"]) == packageInteger(metadata["bmc_layout"]),
                  packageInteger(release.raw["bmc_bytes"]) == packageInteger(metadata["bmc_bytes"])
            else { throw PassIssue("清单和固件内的目标信息不一致") }
        }
        if let release, layout == 2, let bmc, !bmc.isEmpty,
           release.raw["bmc"] as? String == bmc,
           release.artifact.url.deletingLastPathComponent().absoluteString == "https://epmanifest.iccmc.cc/eprv/firmware/" {
            migrationSource = (release, bytes)
        } else { migrationSource = nil }
        targets = hashes.keys.sorted()
        update = transport
        bmcLayout = layout
        bmcVersion = bmc
    }
}

struct BootReceipt: Codable, Equatable {
    let session: Int64
    let sequence, size, stage: Int32
    let bmc: Bool

    private func matches(_ raw: String, finished: Bool) throws -> Bool {
        let fields = try updateFields(raw)
        let value = finished && bmc ? "1" : "0"
        let expected = ["pending":"0", "requested":"0", "error":"0", "stage":finished ? String(stage) : "0",
                        "state":finished ? "4" : "0", "session":finished ? String(session) : "0",
                        "ack":finished ? String(sequence) : "0", "consumed":finished ? String(size) : "0",
                        "durable":finished ? String(size) : "0",
                        "bmc_staged":value, "bmc_committed":value]
        return fields == expected || (expected.allSatisfy { fields[$0.key] == $0.value }
            && fields["finished"] == (finished ? "1" : "0") && fields["repair"] == "0" && (fields["guard_error"] ?? "0") == "0")
    }

    func confirmed(_ raw: String) throws -> Bool {
        guard (1...0xffff_ffff).contains(session), sequence > 0, size > 0,
              stage == 2 || (bmc && stage == 3) else { return false }
        return try matches(raw, finished: true)
    }

    func cleared(_ raw: String) throws -> Bool { try matches(raw, finished: false) }

    private static func file(_ owner: String) throws -> URL {
        guard owner.wholeMatch(of: #/[0-9a-f]{12}/#) != nil else { throw PassIssue("设备编号无效") }
        let root = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                               appropriateFor: nil, create: true)
        return root.appendingPathComponent("pendingBoot-" + owner + ".json")
    }

    func save(for owner: String) throws {
        try JSONEncoder().encode(self).write(to: Self.file(owner), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    static func load(for owner: String) throws -> Self? {
        do { return try JSONDecoder().decode(Self.self, from: Data(contentsOf: file(owner))) }
        catch CocoaError.fileReadNoSuchFile {
            // Early builds kept the same receipt in preferences.
            guard let data = UserDefaults.standard.data(forKey: "pendingBoot." + owner) else { return nil }
            return try JSONDecoder().decode(Self.self, from: data)
        }
    }

    static func clear(for owner: String) throws {
        do { try FileManager.default.removeItem(at: file(owner)) }
        catch CocoaError.fileNoSuchFile {}
        UserDefaults.standard.removeObject(forKey: "pendingBoot." + owner)
    }
}

func updateFields(_ raw: String) throws -> [String:String] {
    var values = [String:String]()
    for entry in raw.split(separator: " ") {
        let parts = entry.split(separator: "=", maxSplits: 1)
        guard parts.count == 2, !entry.hasPrefix("="), !entry.hasSuffix("="), values[String(parts[0])] == nil else {
            throw PassIssue("设备状态回复无效")
        }
        values[String(parts[0])] = String(parts[1])
    }
    return values
}

final class UpdateChannel: NSObject, AppleUpdateChannel {
    let link: DeviceLink
    let http: PassHTTP?
    let slotSize, window: Int32
    let owner: String
    let generation: Int
    var wifi: Bool { http != nil }
    let hasBMC: Bool
    var receipt: BootReceipt?
    let notify: (String, Double) -> Void
    let checkpoint: (BootReceipt) throws -> Void

    @MainActor init(_ link: DeviceLink, board: UpdateBoard, hasBMC: Bool, window: Int, useWifi: Bool = true,
                    notify: @escaping (String, Double) -> Void, checkpoint: @escaping (BootReceipt) throws -> Void) {
        self.link = link
        self.http = useWifi ? link.network.client : nil
        owner = board.id
        generation = link.connectionGeneration
        slotSize = Int32(board.capacity)
        self.window = Int32(min(128, max(1, window)))
        self.hasBMC = hasBMC
        self.notify = notify
        self.checkpoint = checkpoint
    }

    @MainActor private func validate() throws {
        guard link.peerID == owner, link.connectionGeneration == generation, http == nil || link.network.client === http else {
            throw PassIssue("连接已改变，请重新连接并核对设备状态")
        }
    }

    func control(value: String) async throws -> String {
        try await validate()
        guard let http else { return try await link.command(value) }
        let reply = try await http.request("POST", "control", Data(value.utf8))
        let text = String(decoding: reply, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.hasPrefix("OK ") else { throw PassIssue("设备未确认更新指令") }
        return String(text.dropFirst(3))
    }

    func staged() async throws -> KotlinBoolean {
        try await validate()
        if let http {
            let info = try await objectJSON(http.request("GET", "bmc/firmware"))
            guard let result = info["staged"] as? Bool, info["committed"] as? Bool == false else {
                throw PassIssue("无法确认 BMC 暂存状态")
            }
            return KotlinBoolean(bool: result)
        }
        let info = try await updateFields(link.command("ota-status"))
        guard let flag = info["bmc_staged"], ["0", "1"].contains(flag), info["bmc_committed"] == "0" else {
            throw PassIssue("无法确认 BMC 暂存状态")
        }
        return KotlinBoolean(bool: flag == "1")
    }

    func status() async throws -> Data {
        try await validate()
        if let http { return try await http.request("GET", "status") }
        return try await link.otaStatus()
    }

    func transmit(bytes: Data) async throws -> Data? {
        try await validate()
        if let http {
            do { return try await http.request("POST", "channels/ota", bytes) }
            catch let e as URLError where [.timedOut, .networkConnectionLost].contains(e.code) {
                try await Task.sleep(nanoseconds: 250_000_000)
                return nil
            }
        }
        try await link.sendOtaFrame(bytes)
        return nil
    }

    func beforeCommit() throws {
        guard let receipt else { throw PassIssue("缺少完整写入回执") }
        try checkpoint(receipt)
    }

    private var lastUpdate = Date.distantPast
    func report(stage: String, received: Int32, durable: Int32, total: Int32, session: Int64,
                sequence: Int32, bootStage: Int32) throws {
        if total > 0 && durable == total && received == total {
            receipt = BootReceipt(session: session, sequence: sequence, size: total, stage: bootStage, bmc: hasBMC)
        }
        if received > 0, received < total, Date().timeIntervalSince(lastUpdate) < 0.25 { return }
        lastUpdate = Date()
        let detail = total == 0 ? stage : "\(stage) · 已接收 \(received)，已写入 \(durable) / \(total)"
        DispatchQueue.main.async { [notify] in notify(detail, total == 0 ? 0 : Double(received) / Double(total)) }
    }
}
