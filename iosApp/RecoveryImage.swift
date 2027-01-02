import Foundation
import CryptoKit
import EPassShared

enum RecoveryTarget: String, CaseIterable, Identifiable {
    case bmc, boot, rootfs, opensbi
    var id: String { rawValue }
    var title: String {
        switch self {
        case .bmc: return "BMC（含 srgnboot、触控）"
        case .boot: return "Linux 启动镜像"
        case .rootfs: return "Linux 根文件系统"
        case .opensbi: return "OpenSBI"
        }
    }
    var limit: Int {
        switch self {
        case .bmc: return 0x1e0000
        case .boot: return 10 << 20
        case .rootfs: return 28 << 20
        case .opensbi: return 1 << 20
        }
    }
}

struct RecoveryImage {
    let target: RecoveryTarget
    let filename, hash: String
    let update: AppleUpdate
    let layout: Int?

    init(_ target: RecoveryTarget, file: URL) throws {
        let data = try readFirmwareFile(file, limit: target.limit)
        let digest = Data(SHA256.hash(data: data))
        let transport = AppleUpdate()
        // Validates FIT/UBI/ESP structure before any control command is sent.
        try transport.append(name: target.rawValue, payload: data, digest: digest)
        if target == .bmc {
            let marker = String(decoding: data.dropFirst(288).prefix(8), as: UTF8.self)
            if marker == "EPN-LAY2" { layout = 2 }
            else {
                guard !marker.hasPrefix("EPN-LAY"), !marker.hasPrefix("EPN-MIG"), data.count <= 0x180000 else {
                    throw PassIssue("BMC 分区标识不兼容，请使用官方整包升级")
                }
                layout = 1
            }
        } else { layout = nil }
        self.target = target
        filename = file.lastPathComponent
        hash = digest.passHex
        update = transport
    }
}

func readFirmwareFile(_ file: URL, limit: Int) throws -> Data {
    let scoped = file.startAccessingSecurityScopedResource()
    defer { if scoped { file.stopAccessingSecurityScopedResource() } }
    let attrs = try file.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
    guard attrs.isRegularFile == true, let size = attrs.fileSize, (1...limit).contains(size) else {
        throw PassIssue("镜像为空或超过所选目标的大小上限")
    }
    let handle = try FileHandle(forReadingFrom: file)
    defer { try? handle.close() }
    guard let data = try handle.read(upToCount: size + 1), data.count == size else { throw PassIssue("固件文件读取不完整") }
    return data
}
