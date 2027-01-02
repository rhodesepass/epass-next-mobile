import Foundation
import NetworkExtension
import UIKit

/// A hotspot described by the authenticated Bluetooth peer.
struct CastHotspot {
    let ssid: String
    let password: String
    let client: PassHTTP

    init(_ info: [String: Any], previous: PassHTTP? = nil) throws {
        guard info["state"] as? String == "ready", info["mode"] as? String == "ap",
              let ssid = info["ssid"] as? String, (1...32).contains(ssid.utf8.count), !ssid.contains("\0"),
              let password = info["ap_password"] as? String, (8...63).contains(password.utf8.count),
              !password.contains("\0"), let ip = info["ip"] as? String,
              let url = info["url"] as? String, URL(string: url)?.host == ip,
              let key = info["token"] as? String else {
            throw PassIssue("通行证未返回完整的热点信息，请重新开启热点。")
        }
        self.ssid = ssid
        self.password = password
        if let previous, previous.origin.absoluteString == url, previous.displayKey == key {
            client = previous
        } else {
            client = try PassHTTP(address: url, token: key)
        }
    }

    enum Plan: Equatable {
        case reuse
        case claim
        case own
        case replace
        case take(String)
        case legacy(stopFirst: Bool)

        var requiresConfirmation: Bool {
            switch self {
            case .take, .replace, .legacy(stopFirst: true): return true
            default: return false
            }
        }

        var command: String? {
            switch self {
            case .reuse: return nil
            case .own, .claim, .replace: return "wifi-ap-owned"
            case .take(let key): return "wifi-ap-take " + key
            case .legacy: return "wifi-ap"
            }
        }

        var release: String? {
            switch self {
            case .reuse, .claim: return nil
            case .own, .replace, .take: return "wifi-stop-owned"
            case .legacy: return "wifi-stop"
            }
        }
    }

    static func plan(_ info: [String: Any], capabilities: [String: Any], release: String?) throws -> Plan {
        guard let state = info["state"] as? String, ["off", "ready", "connecting", "error"].contains(state)
        else { throw PassIssue("无法读取通行证网络状态") }
        let readyAP = state == "ready" && info["mode"] as? String == "ap"
        let owned = capabilities["wifi_ap_owned"] as? Bool == true
        // display-start requires an AP owned by this BLE connection. A wifi-use
        // loan (wifi-return), even on a reachable local AP, is not that lease.
        if info["local"] as? Bool == true {
            guard owned, capabilities["wifi_share"] as? Bool == true else {
                throw PassIssue("请先在通行证上关闭当前 Wi-Fi，再重试。")
            }
            guard state == "ready", let key = info["token"] as? String,
                  key.wholeMatch(of: #/[0-9a-f]{32}/#) != nil else {
                throw PassIssue("通行证网络正在切换，请稍后重试。")
            }
            return .take(key)
        }
        if readyAP {
            guard owned else { return .reuse }
            if release == "wifi-stop-owned", let epoch = info["managed_epoch"] as? String,
               epoch != "00000000", epoch.wholeMatch(of: #/[0-9a-f]{8}/#) != nil { return .reuse }
            // Claiming a ready non-local AP preserves its token and association.
            return .claim
        }
        if owned { return state == "off" ? .own : .replace }
        return .legacy(stopFirst: state != "off")
    }

    enum FileAccess: Equatable {
        case borrow(String)
        case current
        case hotspot
    }

    /// File transfers can use a station or a shared AP. Only display-start
    /// requires taking ownership of an otherwise usable local connection.
    static func fileAccess(_ info: [String: Any], capabilities: [String: Any], release: String?) throws -> FileAccess {
        guard info["state"] as? String == "ready" else { return .hotspot }
        if info["local"] as? Bool == true {
            if release == "wifi-return" { return .current }
            guard capabilities["wifi_ap_owned"] as? Bool == true, capabilities["wifi_share"] as? Bool == true,
                  let token = info["token"] as? String, token.wholeMatch(of: #/[0-9a-f]{32}/#) != nil else {
                throw PassIssue("请先在通行证上检查 Wi-Fi 连接，再重试。")
            }
            return .borrow(token)
        }
        return info["mode"] as? String == "sta" ? .current : .hotspot
    }

    static func checkUnchanged(_ prior: [String: Any], _ current: [String: Any]) throws {
        for key in ["token", "state", "mode", "ssid", "managed_epoch"] {
            guard prior[key] as? String == current[key] as? String else {
                throw PassIssue("通行证网络已改变，请重试。")
            }
        }
        guard prior["local"] as? Bool == current["local"] as? Bool else {
            throw PassIssue("通行证网络已改变，请重试。")
        }
    }
}

/// The management radio shares one serialized BLE session with the transfer.
@MainActor
protocol DeviceNetworkPeer: AnyObject {
    var connected: Bool { get }
    var connectionGeneration: Int { get }
    var identity: [String: Any]? { get }
    var network: PassNetwork { get }
    var status: String { get set }
    func command(_ text: String) async throws -> String
    func wifiInfo(_ command: String) async throws -> [String: Any]
    func verifyNetwork(_ info: [String: Any]) async throws -> PassHTTP
    func endNetwork() async throws
}

extension DeviceLink: DeviceNetworkPeer {}

@MainActor
final class DeviceNetworkRoute {
    private let link: DeviceNetworkPeer
    private let generation: Int
    private var release: String?
    private var joinedSSID: String?
    private var client: PassHTTP?

    init(_ link: DeviceNetworkPeer) {
        self.link = link
        generation = link.connectionGeneration
    }

    private var sameDevice: Bool { link.connected && link.connectionGeneration == generation }

    private func check() throws {
        try Task.checkCancellation()
        guard sameDevice else { throw PassIssue("蓝牙连接已改变，请重新连接。") }
    }

    private func waitForForeground() async throws {
        try check()
        let deadline = ContinuousClock.now.advanced(by: .seconds(120))
        while UIApplication.shared.applicationState != .active {
            guard ContinuousClock.now < deadline else { throw PassIssue("等待返回管理器超时，请重试。") }
            try await Task.sleep(for: .milliseconds(200))
            try check()
        }
    }

    func connect(forTransfer: Bool = false, progress: (String) -> Void, manual: (CastHotspot?, String) -> Void,
                 confirmSwitch: () async throws -> Void) async throws -> PassHTTP {
        try check()
        let network = link.network
        progress("正在连接通行证…")
        let capabilities = link.identity?["capabilities"] as? [String: Any] ?? [:]
        if forTransfer, let existing = network.client {
            do {
                try await existing.verify(timeout: 3)
                try check()
                guard network.client === existing else { throw PassIssue("管理连接已改变，请重试。") }
                return existing
            } catch {
                try check()
                guard network.client === existing else { throw error }
                existing.invalidate()
                network.client = nil
            }
        }
        var current = try await link.wifiInfo("wifi-status")
        try check()
        if forTransfer {
            let access = try CastHotspot.fileAccess(current, capabilities: capabilities, release: network.release)
            if case .borrow(let token) = access {
                // Drain the in-flight BLE reply even on cancellation, then return the loan in close().
                let reply = try await Task { @MainActor in try await self.link.command("wifi-use " + token) }.value
                guard sameDevice else { throw PassIssue("蓝牙连接已改变，请重新连接。") }
                release = "wifi-return"
                network.release = release
                try check()
                let held = try objectJSON(Data(reply.utf8))
                // Acquiring a loan may change the management epoch. Bind the
                // loan to the original local session, then use its live details.
                guard held["local"] as? Bool == true, held["token"] as? String == token,
                      held["state"] as? String == "ready", held["mode"] as? String == current["mode"] as? String else {
                    throw PassIssue("通行证网络已改变，请重试。")
                }
                current = held
            }
            if access != .hotspot {
                if current["mode"] as? String == "ap" {
                    return try await connectHotspot(current, progress: progress, manual: manual)
                }
                do {
                    let verified = try await link.verifyNetwork(current)
                    try check()
                    client = verified
                    network.client = verified
                    network.ssid = current["ssid"] as? String ?? ""
                    network.password = ""
                    return verified
                } catch {
                    try check()
                    // Only a failed connection probe can fall back to asking about
                    // switching networks. The caller has not started the file job yet.
                }
            }
        }
        let plan = try CastHotspot.plan(current, capabilities: capabilities, release: network.release)
        try check()
        if plan.requiresConfirmation {
            try await confirmSwitch()
            try check()
            // In particular, legacy wifi-stop has no token to guard a changed network.
            let latest = try await link.wifiInfo("wifi-status")
            try check()
            try CastHotspot.checkUnchanged(current, latest)
        }
        if let command = plan.command {
            if case .legacy(stopFirst: true) = plan {
                _ = try await link.command("wifi-stop")
                if sameDevice { network.clear() }
                try check()
            }
            // Let the radio finish the request even if the user taps Stop in the meantime.
            let reply = try await Task { @MainActor in try await self.link.command(command) }.value
            release = plan.release
            guard sameDevice else { throw PassIssue("蓝牙连接已改变，请重新连接。") }
            if plan == .claim {
                // Leave the original AP running, with manual release available in NetworkPage.
                network.release = "wifi-stop-owned"
            } else {
                // wifi-ap-take atomically replaces the matching local loan, including
                // its wifi-return obligation. Keep that loan intact until it succeeds.
                network.clear()
                network.release = release
            }
            try check()
            current = (try? objectJSON(Data(reply.utf8))) ?? [:]
            let deadline = ContinuousClock.now.advanced(by: .seconds(40))
            while current["state"] as? String != "ready" {
                if current["state"] as? String == "error" || (current["error"] as? Int ?? 0) != 0 {
                    throw PassIssue("通行证无法开启热点，请在设备上检查无线网络。")
                }
                guard ContinuousClock.now < deadline else { throw PassIssue("等待通行证热点启动超时。") }
                try await Task.sleep(for: .milliseconds(350))
                try check()
                current = try await link.wifiInfo("wifi-status")
            }
        }
        try check()
        if capabilities["wifi_ap_owned"] as? Bool == true,
           current["local"] as? Bool == true || current["managed_epoch"] as? String == "00000000" {
            throw PassIssue("通行证热点未交给本机管理，请重试。")
        }
        return try await connectHotspot(current, progress: progress, manual: manual)
    }

    private func connectHotspot(_ current: [String: Any], progress: (String) -> Void,
                                manual: (CastHotspot?, String) -> Void) async throws -> PassHTTP {
        let network = link.network
        let hotspot = try CastHotspot(current, previous: network.client)
        client = hotspot.client
        defer { manual(nil, "") }
        // A previously joined device hotspot may be re-associated by iOS automatically.
        var verified = await probe(hotspot)
        try await waitForForeground()
        var instruction = ""
        if !verified, Self.systemJoinAvailable {
            progress("请确认加入热点…")
            do {
                try await join(hotspot)
                try check()
                progress("正在连接通行证…")
                let deadline = ContinuousClock.now.advanced(by: .seconds(8))
                while ContinuousClock.now < deadline {
                    if await probe(hotspot) { verified = true; break }
                    try check()
                    try await Task.sleep(for: .milliseconds(500))
                }
            } catch is CancellationError { throw CancellationError() }
            catch { instruction = "系统未能加入热点，请手动连接。" }
        }

        if !verified {
            try check()
            progress("等待加入热点…")
            manual(hotspot, instruction)
            let deadline = ContinuousClock.now.advanced(by: .seconds(120))
            while true {
                try check()
                guard ContinuousClock.now < deadline else {
                    throw PassIssue("等待加入热点超时。请确认 Wi-Fi 和本地网络权限后重试。")
                }
                // Control Center changes the app to inactive without backgrounding it.
                // Probe as soon as either Control Center or Settings is dismissed.
                if UIApplication.shared.applicationState != .active {
                    try await Task.sleep(for: .milliseconds(200))
                    continue
                }
                if await probe(hotspot) { break }
                try await Task.sleep(for: .milliseconds(500))
            }
        }
        // Wi-Fi may have come up while Settings or Control Center still covers
        // the app. Only start the transfer or the display countdown on return.
        try await waitForForeground()
        if network.client !== hotspot.client { network.client?.invalidate() }
        network.client = hotspot.client
        network.ssid = hotspot.ssid
        network.password = ""
        return hotspot.client
    }

    private func probe(_ hotspot: CastHotspot) async -> Bool {
        do { try await hotspot.client.verify(timeout: 2); return true }
        catch { return false }
    }

    static var systemJoinAvailable: Bool {
        Bundle.main.object(forInfoDictionaryKey: "EPassHotspot") as? String == "YES"
    }

    private func join(_ hotspot: CastHotspot) async throws {
        let manager = NEHotspotConfigurationManager.shared
        let configured: [String] = await withCheckedContinuation { continuation in
            manager.getConfiguredSSIDs { continuation.resume(returning: $0) }
        }
        try check()
        let config = NEHotspotConfiguration(ssid: hotspot.ssid, passphrase: hotspot.password, isWEP: false)
        // joinOnce disconnects after 15 seconds in the background. A broadcast can
        // outlive foreground usage. Remove our new configuration at the end.
        config.joinOnce = false
        config.lifeTimeInDays = 1
        do {
            try await manager.apply(config)
            if !configured.contains(hotspot.ssid) { joinedSSID = hotspot.ssid }
        } catch let error as NSError where error.domain == NEHotspotConfigurationErrorDomain {
            switch error.code {
            case NEHotspotConfigurationError.alreadyAssociated.rawValue: break
            case NEHotspotConfigurationError.userDenied.rawValue: throw CancellationError()
            default: throw error
            }
        }
    }

    /// Cleanup runs outside the cancelled owner task. Never send a stop to a new BLE session.
    func close() async throws {
        let network = link.network
        if sameDevice, let client, network.client === client, release == nil {
            // Keep an existing management session connected until the user ends it.
            if let ssid = joinedSSID {
                network.removeJoinedConfiguration = {
                    NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid)
                }
                joinedSSID = nil
            }
            return
        }
        if let ssid = joinedSSID {
            NEHotspotConfigurationManager.shared.removeConfiguration(forSSID: ssid)
            joinedSSID = nil
        }
        guard sameDevice else { return }
        client?.invalidate()
        guard let release else { return }
        self.release = nil
        network.client = nil
        network.release = release
        try await Task { @MainActor in
            guard self.sameDevice else { return }
            try await self.link.endNetwork()
        }.value
    }
}
