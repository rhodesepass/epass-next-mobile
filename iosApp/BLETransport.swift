import CoreBluetooth
import Foundation

enum BLEIdentityFailure: LocalizedError {
    case changed, missingBond
    var errorDescription: String? {
        switch self {
        case .changed: return "设备标识与所选通行证不符"
        case .missingBond: return "通行证绑定已失效，请手动重新配对"
        }
    }
}

/// A single peripheral session. All CoreBluetooth delegates and state run on the main queue.
/// ATT callbacks do not include request IDs, so each complete exchange is serialized.
@MainActor
final class BLETransport: NSObject, @preconcurrency CBPeripheralDelegate {
    static let service = uuid(1)
    private static func uuid(_ channel: UInt8) -> CBUUID {
        CBUUID(string: String(format: "6E4000%02X-B5A3-F393-E0A9-E50E24DCCA9E", channel))
    }

    private enum Event: Equatable {
        case connect, service, characteristics, write(UInt8), read(UInt8), notify(UInt8), authNotification
    }

    private let central: CBCentralManager
    let peripheral: CBPeripheral
    private let onClose: (BLETransport, String) -> Void
    private var closed = false
    private var waiting: (event: Event, reply: CheckedContinuation<Data, Error>)?
    private var timeout: Task<Void, Never>?
    private var queue: [CheckedContinuation<Void, Never>] = []
    private var occupied = false
    private var characteristics: [UInt8: CBCharacteristic] = [:]
    private var authInbox: [Data] = []
    private var cipher: BLECipher?
    private var stream: ((Bool, Data) -> Void)?
    private var streamingLog = false
    private var maxPlain = 0

    init(central: CBCentralManager, peripheral: CBPeripheral, onClose: @escaping (BLETransport, String) -> Void) {
        self.central = central
        self.peripheral = peripheral
        self.onClose = onClose
    }

    func close(_ reason: String = "蓝牙连接已关闭") {
        guard !closed else { return }
        closed = true
        cipher = nil
        stream = nil
        peripheral.delegate = nil
        timeout?.cancel()
        waiting?.reply.resume(throwing: BLEFailure(reason))
        waiting = nil
        if peripheral.state != .disconnected { central.cancelPeripheralConnection(peripheral) }
        onClose(self, reason)
    }

    private func serialized<T>(cleanup: Bool = false, _ body: () async throws -> T) async throws -> T {
        if occupied { await withCheckedContinuation { queue.append($0) } }
        occupied = true
        defer {
            if queue.isEmpty { occupied = false }
            else { queue.removeFirst().resume() }
        }
        guard !closed else { throw BLEFailure("蓝牙已断开") }
        if !cleanup { try Task.checkCancellation() }
        // Drain every request we actually issue, even if the SwiftUI view has gone away.
        return try await body()
    }

    @discardableResult
    private func perform(_ event: Event, milliseconds: Int = 13_000, initiate: () -> Void) async throws -> Data {
        guard !closed else { throw BLEFailure("蓝牙已断开") }
        guard waiting == nil else { throw BLEFailure("蓝牙请求尚未完成") }
        return try await withCheckedThrowingContinuation { continuation in
            waiting = (event, continuation)
            timeout = Task { [weak self] in
                do { try await Task.sleep(for: .milliseconds(milliseconds)) } catch { return }
                guard let self, !Task.isCancelled else { return }
                if event == .authNotification { self.finish(event) }
                else { self.close("蓝牙请求超时，请重新连接") }
            }
            initiate()
        }
    }

    private func finish(_ event: Event, _ data: Data = Data(), _ error: Error? = nil) {
        guard !closed, let pending = waiting, pending.event == event else { return }
        timeout?.cancel()
        timeout = nil
        waiting = nil
        if let error { pending.reply.resume(throwing: error) }
        else { pending.reply.resume(returning: data) }
    }

    func connected() { finish(.connect) }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        finish(.service, Data(), error)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard service.uuid == Self.service else { return }
        for characteristic in service.characteristics ?? [] {
            if let channel = (UInt8(2)...10).first(where: { Self.uuid($0) == characteristic.uuid }) {
                characteristics[channel] = characteristic
            }
        }
        finish(.characteristics, Data(), error)
    }

    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        if invalidatedServices.contains(where: { $0.uuid == Self.service }) {
            close("设备的蓝牙服务已变更，请重新连接")
        }
    }

    private func channel(_ characteristic: CBCharacteristic) -> UInt8? {
        characteristics.first(where: { $0.value === characteristic })?.key
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        if let id = channel(characteristic) { finish(.write(id), Data(), error) }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic,
                    error: Error?) {
        if let id = channel(characteristic) { finish(.notify(id), Data(), error) }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let id = channel(characteristic) else { return }
        let bytes = characteristic.value ?? Data()
        switch id {
        case 10 where waiting?.event != .read(10):
            if let error { close(error.localizedDescription); return }
            if waiting?.event == .authNotification { finish(.authNotification, bytes) }
            else if authInbox.count < 16 { authInbox.append(bytes) }
            else { close("设备认证消息过多，请重新连接") }
        case 3, 5:
            guard let cipher else { return }
            do {
                if let error { throw error }
                let plain = try cipher.open(bytes, channel: id)
                stream?(id == 5, plain)
            } catch {
                close("蓝牙诊断数据验证失败，请重新连接")
            }
        default:
            finish(.read(id), bytes, error)
        }
    }

    private func required(_ id: UInt8) throws -> CBCharacteristic {
        guard let item = characteristics[id] else { throw BLEFailure("设备未提供所需蓝牙特征（\(id)）") }
        return item
    }

    private func setNotifications(_ id: UInt8, _ enabled: Bool) async throws {
        let item = try required(id)
        guard item.isNotifying != enabled else { return }
        try await perform(.notify(id)) { peripheral.setNotifyValue(enabled, for: item) }
        guard item.isNotifying == enabled else { throw BLEFailure("蓝牙通知未按预期切换") }
    }

    private func rawWrite(_ bytes: Data, to id: UInt8) async throws {
        let item = try required(id)
        try await perform(.write(id)) { peripheral.writeValue(bytes, for: item, type: .withResponse) }
    }

    private func rawRead(_ id: UInt8) async throws -> Data {
        let item = try required(id)
        return try await perform(.read(id)) { peripheral.readValue(for: item) }
    }

    private func authResult(_ milliseconds: Int) async throws -> Data {
        if !authInbox.isEmpty { return authInbox.removeFirst() }
        let received = try await perform(.authNotification, milliseconds: milliseconds) {}
        if !received.isEmpty { return received }
        // Reads and notifications share a delegate callback. Pause notifications before polling.
        try await setNotifications(10, false)
        let reply = authInbox.isEmpty ? try await rawRead(10) : authInbox.removeFirst()
        try await setNotifications(10, true)
        return reply
    }

    private func exchange(_ packet: Data) async throws -> Data {
        authInbox.removeAll()
        try await rawWrite(packet, to: 10)
        return try await authResult(12_000)
    }

    func open(expected: String?, ticket: Data?, clientName: String, resumeOnly: Bool = false,
              prompt: @escaping (String) -> Void) async throws -> BLEHello {
        peripheral.delegate = self
        try await perform(.connect) { central.connect(peripheral, options: nil) }
        try await perform(.service) { peripheral.discoverServices([Self.service]) }
        guard let service = peripheral.services?.first(where: { $0.uuid == Self.service }) else {
            throw BLEFailure("设备没有 Next BMC 服务")
        }
        try await perform(.characteristics) { peripheral.discoverCharacteristics(nil, for: service) }
        _ = try required(4)
        _ = try required(10)
        // The maximum for .withResponse can include long writes, unsupported by the BMC.
        maxPlain = min(224, peripheral.maximumWriteValueLength(for: .withoutResponse) - 20)
        guard maxPlain >= 105 else { throw BLEFailure("蓝牙 MTU 小于 128，无法进行加密配对") }
        try await setNotifications(10, true)
        let data = try await exchange(Data([1, 1]))
        try BLEAuthError.check(data)
        let hello = try BLEHello(data)
        guard expected == nil || expected == hello.id else { throw BLEIdentityFailure.changed }
        let auth = BLEHandshake(hello: hello, exchange: exchange)
        var previous: BLEBond?
        do { previous = try BLEBond.read(hello.id) }
        catch {
            // Only a ticket already tied to the full HELLO id may replace an unreadable item.
            if ticket == nil || expected != hello.id { throw error }
        }
        if resumeOnly {
            guard let previous, expected == hello.id, ticket == nil else { throw BLEIdentityFailure.missingBond }
            cipher = try await auth.resume(previous)
        } else if ticket == nil, let previous {
            do {
                cipher = try await auth.resume(previous)
            } catch let authError as BLEAuthError where authError.code == 4 {
                // Keep local credentials until a new authenticated pairing succeeds.
                if !hello.pairable && !hello.rescue {
                    throw BLEFailure("通行证没有此绑定，请在设备端开启配对后重试")
                }
            }
        }
        if cipher == nil {
            guard !resumeOnly else { throw BLEIdentityFailure.missingBond }
            let (session, bond) = try await auth.pair(ticket: ticket, previous: ticket == nil ? nil : previous?.bondID,
                                                      clientName: clientName, nextStatus: { try await self.authResult(1500) },
                                                      prompt: prompt)
            guard !closed else { throw BLEFailure("配对已取消") }
            try bond.save(peripheral: peripheral.identifier)
            cipher = session
        } else if let previous, BLEBond.peripherals()[peripheral.identifier] != hello.id {
            try previous.save(peripheral: peripheral.identifier)
        }
        try await setNotifications(10, false)
        return hello
    }

    private func write(_ data: Data, to id: UInt8) async throws {
        guard data.count <= maxPlain else { throw BLEFailure("蓝牙 MTU 无法容纳该请求") }
        guard let cipher else { throw BLEFailure("蓝牙未认证") }
        try await rawWrite(cipher.seal(data, channel: id), to: id)
    }

    private func read(_ id: UInt8) async throws -> Data {
        let data = try await rawRead(id)
        guard let cipher else { throw BLEFailure("蓝牙未认证") }
        do { return try cipher.open(data, channel: id) }
        catch {
            close("蓝牙回复认证失败，请重新连接")
            throw BLEFailure("蓝牙回复认证失败，请重新连接")
        }
    }

    func command(_ text: String) async throws -> String {
        try await serialized {
            try await write(Data(text.utf8), to: 4)
            let end = ContinuousClock.now.advanced(by: .seconds(15))
            while ContinuousClock.now < end {
                let reply = String(decoding: try await read(4), as: UTF8.self)
                if reply.hasPrefix("BUSY ") {
                    try await Task.sleep(for: .milliseconds(80))
                    continue
                }
                guard reply.hasPrefix("OK ") else {
                    throw BLEFailure(text.hasPrefix("wifi-") ? "设备拒绝 Wi-Fi 命令" : String(reply.prefix(200)))
                }
                return reply.dropFirst(3).trimmingCharacters(in: .whitespacesAndNewlines)
            }
            close("蓝牙命令超时，请重新连接")
            throw BLEFailure("蓝牙命令超时，请重新连接")
        }
    }

    func readFiles(_ request: Data) async throws -> Data {
        try await serialized {
            _ = try required(8)
            _ = try required(9)
            return try await BLEFileFrame.exchange(request, maxPlain: maxPlain,
                send: { try await self.write($0, to: 8) },
                select: { try await self.write($0, to: 9) },
                read: { try await self.read(9) })
        }
    }

    func otaStatus() async throws -> Data {
        try await serialized { try await read(7) }
    }

    func sendOtaFrame(_ frame: Data) async throws {
        guard frame.count == 2052 else { throw BLEFailure("OTA 帧长度无效") }
        try await serialized {
            let limit = maxPlain - 4
            for offset in stride(from: 0, to: frame.count, by: limit) {
                try await write(Data.bleLE(UInt32(offset)) + frame.dropFirst(offset).prefix(limit), to: 6)
            }
        }
    }

    func subscribe(log: Bool, receive: @escaping (Bool, Data) -> Void) async throws {
        try await serialized {
            guard stream == nil else { throw BLEFailure("诊断或终端已在使用蓝牙通知通道") }
            stream = receive
            streamingLog = log
            do {
                if log { try await setNotifications(5, true) }
                try await setNotifications(3, true)
            } catch {
                await endStream()
                throw error
            }
        }
    }

    private func endStream() async {
        guard stream != nil else { return }
        defer { stream = nil }
        do {
            try await setNotifications(3, false)
            if streamingLog { try await setNotifications(5, false) }
        } catch {
            close("无法关闭蓝牙通知，请重新连接")
        }
    }

    func unsubscribe() async {
        try? await serialized(cleanup: true) { await endStream() }
    }

    func writeUart(_ bytes: Data) async throws {
        try await serialized {
            guard stream != nil, !streamingLog else { throw BLEFailure("请先打开 APP UART 终端") }
            for offset in stride(from: 0, to: bytes.count, by: maxPlain) {
                try await write(Data(bytes.dropFirst(offset).prefix(maxPlain)), to: 2)
            }
        }
    }
}

/// EFS1 request fragmentation, BUSY polling and page selection as in BleReadFrame.kt.
enum BLEFileFrame {
    private static func validPath(_ bytes: Data) -> [Substring]? {
        guard let path = String(data: bytes, encoding: .utf8), path.hasPrefix("/"),
              !path.contains("\\"), !path.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains)
        else { return nil }
        let components = path.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
        guard !components.isEmpty, components.allSatisfy({
            !$0.trimmingCharacters(in: .whitespaces).isEmpty && $0 != "." && $0 != ".."
        }) else { return nil }
        return components
    }

    private static func validate(_ frame: Data) throws {
        let invalid = BLEFailure("蓝牙文件请求无效")
        guard (33...1948).contains(frame.count), frame.starts(with: [69, 70, 83, 49, 1, 0]),
              frame.bleRead(UInt32.self, at: 8) != 0 else { throw invalid }
        let op = frame.bleRead(UInt16.self, at: 6)
        guard [1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 12, 13, 14, 19, 20, 21, 22].contains(op)
        else { throw BLEFailure("此操作不支持使用蓝牙") }
        let length = Int(frame.bleRead(UInt32.self, at: 28))
        guard (1...(frame.count - 32)).contains(length) else { throw invalid }
        let extra = frame.count - 32 - length
        let amount = Int(frame.bleRead(UInt32.self, at: 24))
        let offset = frame.bleRead(UInt64.self, at: 16)
        if op == 3 {
            guard amount == extra, extra > 0, offset <= 65536 - extra else { throw invalid }
        }
        if op == 5 || (20...22).contains(op) {
            guard frame.bleRead(UInt32.self, at: 12) == 0, offset == 0, amount == extra,
                  (op == 20 ? extra > 0 : extra == 0),
                  let path = validPath(frame.subdata(in: 32..<(32 + length))) else { throw invalid }
            if op != 5 {
                guard path.last?.wholeMatch(of: #/[.]epass-upload-[0-9a-f]{1,16}/#) != nil else { throw invalid }
            }
            if op == 20 {
                guard let destination = validPath(frame.suffix(extra)), destination.dropLast() == path.dropLast()
                else { throw BLEFailure("上传暂存文件与目标目录不一致") }
            }
        }
    }

    @MainActor
    static func exchange(_ frame: Data, maxPlain: Int,
                         send: (Data) async throws -> Void, select: (Data) async throws -> Void,
                         read: () async throws -> Data) async throws -> Data {
        let frame = Data(frame)
        try validate(frame)
        let id = frame.subdata(in: 8..<12)
        let limit = maxPlain - 8
        guard limit > 0 else { throw BLEFailure("蓝牙 MTU 无效") }
        for offset in stride(from: 0, to: frame.count, by: limit) {
            let header = id + Data.bleLE(UInt16(frame.count)) + Data.bleLE(UInt16(offset))
            try await send(header + frame.dropFirst(offset).prefix(limit))
        }

        var result = Data()
        var total: Int?
        let deadline = ContinuousClock.now.advanced(by: .seconds(15))
        while true {
            let page = try await read()
            guard page.count >= 9, page.starts(with: id),
                  page.bleRead(UInt16.self, at: 6) == result.count else {
                throw BLEFailure("蓝牙文件回复与请求不匹配")
            }
            if result.isEmpty && page[8] == 0 {
                guard ContinuousClock.now < deadline else { throw BLEFailure("蓝牙文件请求超时") }
                try await Task.sleep(for: .milliseconds(30))
                continue
            }
            guard page[8] == 1 else { throw BLEFailure("设备文件服务未就绪或正在处理其他传输") }
            let size = Int(page.bleRead(UInt16.self, at: 4))
            guard (32...1948).contains(size), total == nil || total == size,
                  page.count > 9, page.count - 9 <= size - result.count else {
                throw BLEFailure("蓝牙文件分页长度无效")
            }
            total = size
            result.append(page.dropFirst(9))
            if result.count == size { break }
            try await select(id + Data.bleLE(UInt16(result.count)))
        }
        guard result.prefix(12) == frame.prefix(12) else { throw BLEFailure("EFS1 会话标识不匹配") }
        return result
    }
}
