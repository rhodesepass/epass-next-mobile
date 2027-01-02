import Combine
import CoreBluetooth
import Foundation
import UIKit

@MainActor
final class DeviceLink: NSObject, ObservableObject {
    @Published var devices: [NearbyScanner.Device] = []
    @Published var scanning = false
    @Published var busy = false
    @Published var updatingFirmware = false
    @Published var operationActive = false
    @Published var scanNotice: String?
    @Published private(set) var connectionGeneration = 0
    @Published var status = ""
    @Published private(set) var identity: [String: Any]?
    @Published private(set) var deviceAlias = ""
    @Published private(set) var battery = ""
    @Published private(set) var automaticClock = ""
    @Published private(set) var pairingPrompt: String?
    @Published var network = PassNetwork()

    var connected: Bool { identity != nil }
    var message: String { scanNotice ?? status }

    // Discovery and connection must share one central manager; retain scanned peripherals.
    var central: CBCentralManager?
    var peripherals: [UUID: CBPeripheral] = [:]
    var knownDevices: [UUID: String] = [:]
    var scanTimer: Task<Void, Never>?
    var pendingCode: BLEPairCode?
    private(set) var transport: BLETransport?
    private var hello: BLEHello?

    func connect(_ device: NearbyScanner.Device) {
        guard device.selectable else { return }
        connectTo(device, code: nil)
    }

    func connectTo(_ target: NearbyScanner.Device, code: BLEPairCode?) {
        guard !busy, !operationActive else { return }
        stop()
        guard let central, central.state == .poweredOn, let peripheral = peripherals[target.id] else {
            status = "蓝牙不可用，请重新扫描"
            return
        }
        if connected && transport?.peripheral === peripheral && code == nil {
            connectionGeneration += 1
            return
        }
        guard peripheral.state == .disconnected else {
            status = "蓝牙设备正忙，请稍后重新选择"
            return
        }
        guard network.release == nil else {
            status = "请先结束当前设备的管理网络或断开连接，再切换设备"
            return
        }
        transport?.close()
        let link = prepareConnection(central, peripheral)
        status = "正在建立加密蓝牙会话…"
        Task {
            do { try await establish(link, expected: code?.id ?? target.knownID, ticket: code?.ticket) }
            catch { if transport === link { link.close(error.localizedDescription) } }
        }
    }

    /// After an OTA reboot, only the original Keychain bond can restore the session.
    /// A missing or rejected bond must never initiate a fresh pairing during an update.
    func reconnectMigration(_ owner: String) async throws {
        let id = owner.lowercased()
        guard !operationActive, !busy, !connected || hello?.id == id else { throw BLEFailure("设备已切换或正忙") }
        guard let central, central.state == .poweredOn, try BLEBond.read(id) != nil,
              let uuid = BLEBond.peripherals().first(where: { $0.value == id })?.key,
              let peripheral = central.retrievePeripherals(withIdentifiers: [uuid]).first else {
            throw BLEFailure("未找到原通行证的绑定，请手动重连后继续")
        }
        try Task.checkCancellation()
        stop()
        operationActive = true
        defer { busy = false; operationActive = false }
        transport?.close()
        busy = true
        status = "正在等待原通行证重启…"
        try await Task.sleep(for: .milliseconds(3500))
        for attempt in 1...4 {
            try Task.checkCancellation()
            guard central.state == .poweredOn else { break }
            if attempt > 1 { try await Task.sleep(for: .milliseconds(1500)) }
            guard peripheral.state == .disconnected else { continue }
            status = "正在重新连接原通行证（\(attempt)/4）…"
            let link = prepareConnection(central, peripheral)
            let timeout = Task { @MainActor in
                do { try await Task.sleep(for: .seconds(18)) } catch { return }
                if self.transport === link, !self.connected { link.close("等待通行证重启超时") }
            }
            defer { timeout.cancel() }
            do {
                try await withTaskCancellationHandler {
                    try await establish(link, expected: id, ticket: nil, resumeOnly: true)
                } onCancel: {
                    Task { @MainActor in
                        if self.transport === link, !self.connected { link.close("已取消自动重连") }
                    }
                }
                guard transport === link, connected, hello?.id == id else { throw BLEFailure("连接已断开") }
                return
            } catch {
                if transport === link { link.close(error.localizedDescription) }
                try Task.checkCancellation()
                if error is BLEIdentityFailure || error is BLEAuthError { throw error }
            }
        }
        status = "自动重连未成功，请手动连接原通行证后继续更新"
        throw BLEFailure(status)
    }

    private func prepareConnection(_ central: CBCentralManager, _ peripheral: CBPeripheral) -> BLETransport {
        let link = BLETransport(central: central, peripheral: peripheral) { [weak self] session, message in
            guard let self, self.transport === session else { return }
            self.transport = nil
            self.network.transfer.cancel()
            self.network.clear()
            self.identity = nil
            self.hello = nil
            self.deviceAlias = ""
            self.battery = ""
            self.automaticClock = ""
            self.pairingPrompt = nil
            self.busy = false
            self.status = message
        }
        transport = link
        busy = true
        return link
    }

    private func establish(_ link: BLETransport, expected: String?, ticket: Data?, resumeOnly: Bool = false) async throws {
        let model = UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone"
        let hello = try await link.open(expected: expected, ticket: ticket,
                                        clientName: model, resumeOnly: resumeOnly) { text in
            self.pairingPrompt = text
        }
        guard transport === link else { return }
        pairingPrompt = nil
        status = "正在读取设备信息…"
        let raw = try await link.command("device-info")
        guard let info = try JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
              (info["device_id"] as? String)?.lowercased() == hello.id else {
            throw BLEIdentityFailure.changed
        }
        let power = try await link.command("power-status")
        guard transport === link else { return }
        self.hello = hello
        deviceAlias = hello.name
        battery = Self.describePower(power)
        do {
            let notice = try await setTime(link, force: false)
            if transport === link { automaticClock = notice }
        } catch {
            if transport === link { automaticClock = "自动校时失败：\(error.localizedDescription)" }
        }
        guard transport === link else { return }
        identity = info
        devices = []
        peripherals = [:]
        busy = false
        status = ""
        connectionGeneration += 1
    }

    func cancelPairing() {
        guard !operationActive else { return }
        stop()
        if busy, !connected { transport?.close("已取消蓝牙连接") }
    }

    func refreshPower() {
        guard !operationActive, !busy, let transport, connected else { return }
        busy = true
        Task {
            defer { if self.transport === transport { busy = false } }
            do { _ = try await command("power-status") }
            catch { if self.transport === transport { status = error.localizedDescription } }
        }
    }

    func disconnect(notice: String = "") {
        guard !operationActive, !busy, let transport else { return }
        stop()
        guard let release = network.release else { transport.close(notice); return }
        operationActive = true
        Task {
            defer { operationActive = false }
            var message = notice
            do { _ = try await transport.command(release) }
            catch { message += " 设备未确认结束管理网络" }
            if self.transport === transport { transport.close(message) }
        }
    }

    func forget() {
        guard let hello, connected, !busy, !operationActive else { return }
        do {
            try BLEBond.delete(hello.id)
            disconnect(notice: "已清除本机保存的绑定，下次连接需重新配对")
        } catch { status = error.localizedDescription }
    }

    func rename(_ name: String) {
        guard let transport, let hello, connected, !busy, !operationActive else { return }
        let alias = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard alias.utf8.count <= 32, alias.rangeOfCharacter(from: .controlCharacters) == nil else {
            status = "蓝牙别名不能含控制字符或超过 32 字节 UTF-8"
            return
        }
        busy = true
        Task {
            defer { if self.transport === transport { busy = false } }
            do {
                _ = try await transport.command(alias.isEmpty ? "ble-name-set" : "ble-name-set " + alias)
                guard self.transport === transport else { return }
                deviceAlias = alias.isEmpty ? hello.defaultName : alias
                status = alias.isEmpty ? "已恢复默认蓝牙名称" : "蓝牙别名已更新"
            } catch {
                if self.transport === transport { status = error.localizedDescription }
            }
        }
    }

    private func session() throws -> BLETransport {
        guard connected, let transport else { throw BLEFailure("请先连接蓝牙设备") }
        return transport
    }

    func command(_ text: String) async throws -> String {
        let link = try session()
        let result = try await link.command(text)
        guard transport === link else { throw BLEFailure("蓝牙设备已改变") }
        if text == "power-status" { battery = Self.describePower(result) }
        return result
    }

    private static func describePower(_ raw: String) -> String {
        var fields: [String: String] = [:]
        for pair in raw.split(separator: " ") {
            let parts = pair.split(separator: "=", maxSplits: 1)
            if parts.count == 2 { fields[String(parts[0])] = String(parts[1]) }
        }
        var summary: [String] = []
        if fields["bat_valid"] == "1" {
            if let soc = Int(fields["bat_soc"] ?? ""), (0...100).contains(soc) { summary.append("电量 \(soc)%") }
            if let mv = fields["bat_mv"] { summary.append("\(mv) mV") }
        }
        if let power = fields["mainsys"] { summary.append(power == "1" ? "主电源已开" : "主电源已关") }
        return summary.isEmpty ? raw : summary.joined(separator: " · ")
    }

    @discardableResult
    func syncClock(force: Bool) async throws -> String {
        let link = try session()
        let result = try await setTime(link, force: force)
        guard transport === link else { throw BLEFailure("设备已切换") }
        automaticClock = result
        return result
    }

    private func setTime(_ link: BLETransport, force: Bool) async throws -> String {
        let now = Date()
        let seconds = Int(now.timeIntervalSince1970)
        let zone = TimeZone.current.secondsFromGMT(for: now) / 60
        guard (1577786400..<4102488000).contains(seconds), (-720...840).contains(zone) else {
            throw BLEFailure("手机时间或时区超出设备范围")
        }
        let command = force ? "date" : "time"
        let reply = try await link.command("\(command) \(seconds) \(zone)")
        if !force && reply == "disabled" { return "设备已关闭自动校时，本次跳过" }
        guard reply == "applied" else { throw BLEFailure("设备未确认校时") }
        let raw = try await link.command("time-status")
        let clock = raw.split(whereSeparator: \.isWhitespace).map { Int($0) }
        guard clock.count == 5, clock[0] == 1, clock[1] == 0 || clock[1] == 1, clock[2] == zone,
              let revision = clock[3], (1...4294967295).contains(revision),
              let epoch = clock[4], epoch >= seconds - 1, epoch <= Int(Date().timeIntervalSince1970) + 2
        else { throw BLEFailure("设备时间与请求不符，请刷新核对") }
        return force ? "已同步手机时间" : "已按设备设置自动校时"
    }

    func readFiles(_ request: Data) async throws -> Data { try await session().readFiles(request) }
    func otaStatus() async throws -> Data { try await session().otaStatus() }
    func sendOtaFrame(_ frame: Data) async throws { try await session().sendOtaFrame(frame) }
    func writeUart(_ bytes: Data) async throws { try await session().writeUart(bytes) }

    func subscribe(log: Bool, receive: @escaping (Bool, Data) -> Void) async throws {
        try await session().subscribe(log: log, receive: receive)
    }

    func unsubscribe() async { await transport?.unsubscribe() }
}
