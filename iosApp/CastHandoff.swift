import Foundation
import Security

/// The app can arm one short-lived broadcast. Only the system-launched upload
/// extension consumes the ticket. Progress and cancellation have independent
/// non-secret records bound to the same random ID.
enum CastHandoff {
    static let extensionID = "cc.iccmc.epassnext.manager.broadcast"
    private static let service = "cc.iccmc.epassnext.manager.cast.v1"
    private static let expired = PassIssue("请返回 ePass Next，点「手机投屏」再试。")
    private static let unavailable = PassIssue("无法建立系统广播会话，请解锁手机或改用应用内投屏。")

    struct Lease: Codable {
        let id: UUID
        let created: Date
        let uptime: TimeInterval

        init() {
            id = UUID()
            created = Date()
            uptime = ProcessInfo.processInfo.systemUptime
        }

        var secondsLeft: Int {
            let wall = Date().timeIntervalSince(created)
            let elapsed = ProcessInfo.processInfo.systemUptime - uptime
            guard wall >= 0, elapsed >= 0, wall < 45, elapsed < 45 else { return 0 }
            return Int(ceil(45 - max(wall, elapsed)))
        }
    }

    private struct Ticket: Codable {
        let lease: Lease
        let origin: String
        let token: String
    }

    enum Phase: String, Codable { case waiting, verifying, streaming, paused, finished, failed }

    struct Report: Codable {
        let phase: Phase
        var frames = 0
        var bitrate = 0
        var uptime = ProcessInfo.processInfo.systemUptime
        // Persist the most recent stage before starting expensive work. ReplayKit
        // can terminate the extension without a broadcastFinished callback.
        var stage: String?
        var failure: String?
        var summary: String?
    }

    private enum Record: String { case ticket, report, stop }

    private static func check(_ status: OSStatus) throws {
        switch status {
        case errSecSuccess: return
        case errSecItemNotFound: throw expired
        case errSecInteractionNotAllowed:
            throw PassIssue("系统广播无法读取授权，请解锁手机后重新准备。")
        case errSecMissingEntitlement:
            throw PassIssue("系统广播与主应用无法共享授权，请检查广播扩展的签名配置。")
        default:
            throw PassIssue("系统广播无法访问共享钥匙串（\(status)），请解锁手机后重新准备。")
        }
    }

    private static func query(_ record: Record, _ lease: Lease? = nil) throws -> [CFString: Any] {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "CastAccessGroup") as? String,
              group.wholeMatch(of: #/[A-Za-z0-9]+\.cc\.iccmc\.epassnext\.manager\.cast/#) != nil else {
            throw unavailable
        }
        var fields: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrAccessGroup: group,
            kSecAttrService: service + "." + record.rawValue,
            kSecAttrSynchronizable: false
        ]
        if let lease { fields[kSecAttrAccount] = lease.id.uuidString }
        return fields
    }

    private static func add<T: Encodable>(_ value: T, to record: Record, lease: Lease) throws {
        var fields = try query(record, lease)
        fields[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        fields[kSecValueData] = try JSONEncoder().encode(value)
        try check(SecItemAdd(fields as CFDictionary, nil))
    }

    private static func remove(_ record: Record, _ lease: Lease?) -> OSStatus {
        guard let fields = try? query(record, lease) else { return errSecParam }
        return SecItemDelete(fields as CFDictionary)
    }

    /// Called on a fresh app launch or before preparing a new system broadcast.
    static func revoke(_ lease: Lease? = nil) {
        _ = remove(.stop, lease)
        _ = remove(.report, lease)
        _ = remove(.ticket, lease)
    }

    static func prepare(_ client: PassHTTP) throws -> Lease {
        revoke()
        let lease = Lease()
        let ticket = Ticket(lease: lease, origin: client.origin.absoluteString, token: client.displayKey)
        do {
            try add(false, to: .stop, lease: lease)
            try add(Report(phase: .waiting), to: .report, lease: lease)
            try add(ticket, to: .ticket, lease: lease)
        } catch {
            revoke(lease)
            throw error
        }
        return lease
    }

    static func consume() throws -> (Lease, PassHTTP) {
        var fields = try query(.ticket)
        fields[kSecReturnData] = true
        fields[kSecMatchLimit] = kSecMatchLimitOne
        var value: CFTypeRef?
        try check(SecItemCopyMatching(fields as CFDictionary, &value))
        guard let bytes = value as? Data, let ticket = try? JSONDecoder().decode(Ticket.self, from: bytes) else {
            throw expired
        }
        let lease = ticket.lease
        // Only the successful deletion of this precise ticket permits its use.
        try check(remove(.ticket, lease))
        guard try readReport(lease).phase == .waiting else { throw expired }
        do {
            guard lease.secondsLeft > 0, try !stopRequested(lease) else { throw expired }
            let client = try PassHTTP(address: ticket.origin, token: ticket.token)
            try publish(Report(phase: .verifying, stage: "正在验证通行证 Wi-Fi"), lease)
            return (lease, client)
        } catch {
            try? publish(Report(phase: .failed, stage: "准备系统广播", failure: error.localizedDescription), lease)
            throw error
        }
    }

    static func report(_ lease: Lease) -> Report? {
        try? readReport(lease)
    }

    private static func read<T: Decodable>(_ record: Record, _ lease: Lease) throws -> T {
        var fields = try query(record, lease)
        fields[kSecReturnData] = true
        var value: CFTypeRef?
        try check(SecItemCopyMatching(fields as CFDictionary, &value))
        guard let bytes = value as? Data, let result = try? JSONDecoder().decode(T.self, from: bytes) else {
            throw PassIssue("无法读取系统广播状态，请重新准备投屏。")
        }
        return result
    }

    private static func update<T: Encodable>(_ value: T, in record: Record, _ lease: Lease) throws {
        let fields = try query(record, lease)
        let patch = [kSecValueData: try JSONEncoder().encode(value)]
        // An update cannot resurrect a revoked session.
        try check(SecItemUpdate(fields as CFDictionary, patch as CFDictionary))
    }

    static func readReport(_ lease: Lease) throws -> Report {
        try read(.report, lease)
    }

    static func publish(_ report: Report, _ lease: Lease) throws {
        try update(report, in: .report, lease)
    }

    // Let the extension flush END1 before the owner tears down Wi-Fi. Only
    // the app writes this flag, so a concurrent progress update cannot undo it.
    static func requestStop(_ lease: Lease) throws {
        try update(true, in: .stop, lease)
    }

    static func stopRequested(_ lease: Lease) throws -> Bool {
        try read(.stop, lease)
    }
}
