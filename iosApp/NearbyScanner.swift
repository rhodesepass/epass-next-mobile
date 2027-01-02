import CoreBluetooth
import Foundation

enum NearbyScanner {
    struct Device: Identifiable {
        let id: UUID
        let name: String
        let detail: String
        let selectable: Bool
        let pairable: Bool
        let connectable: Bool
        let tail: String?
        let knownID: String?
        let signal: Int

        init(id: UUID, advertisement: [String: Any], rssi: Int, known: String?) {
            self.id = id
            let localName = (advertisement[CBAdvertisementDataLocalNameKey] as? String)?
                .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            connectable = advertisement[CBAdvertisementDataIsConnectable] as? Bool != false
            var flags: UInt8 = 0
            // CoreBluetooth includes the little-endian company ID before the v1 payload.
            if let data = advertisement[CBAdvertisementDataManufacturerDataKey] as? Data,
               data.count >= 6, data.starts(with: [0xa5, 0xe9, 1]) {
                flags = data[3]
                tail = String(format: "%02x%02x", data[4], data[5])
            } else { tail = nil }
            let fallback = tail.map { "EPASS-" + $0.uppercased() } ?? "ePass"
            name = localName.isEmpty ? fallback : localName
            knownID = known.flatMap { [tail] id in
                if let tail, !id.hasSuffix(tail) { return nil }
                return id
            }
            pairable = flags & 1 != 0
            let rescue = flags & 2 != 0
            selectable = connectable && (knownID != nil || pairable || rescue)
            var tags = [String]()
            if knownID != nil { tags.append("已绑定") }
            if rescue { tags.append("救援") }
            if pairable && connectable { tags.append("可配对") }
            if !connectable { tags.append("不可连接") }
            if tags.isEmpty { tags.append("未开启配对") }
            signal = rssi == 127 ? .min : rssi
            if rssi != 127 { tags.append("\(rssi) dBm") }
            detail = tags.joined(separator: " · ")
        }
    }
}

extension DeviceLink: @preconcurrency CBCentralManagerDelegate {
    func start() { beginScan(code: nil) }

    func pair(code: String) {
        guard !busy, !operationActive else { return }
        do { beginScan(code: try BLEPairCode(code)) }
        catch {
            stop()
            scanNotice = error.localizedDescription
        }
    }

    private func beginScan(code: BLEPairCode?) {
        guard !busy, !operationActive else { return }
        stop()
        devices = []
        peripherals = [:]
        #if targetEnvironment(simulator)
        scanNotice = "模拟器不支持蓝牙扫描，请使用 iPhone。"
        #else
        knownDevices = BLEBond.peripherals()
        pendingCode = code
        scanning = true
        busy = code != nil
        scanNotice = "正在准备蓝牙…"
        if let central {
            centralManagerDidUpdateState(central)
        } else {
            central = CBCentralManager(delegate: self, queue: .main,
                                       options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
        #endif
    }

    func stop() {
        scanTimer?.cancel()
        scanTimer = nil
        if central?.isScanning == true { central?.stopScan() }
        if pendingCode != nil { busy = false }
        scanNotice = nil
        pendingCode = nil
        scanning = false
    }

    private func finishScan() {
        let code = pendingCode
        stop()
        if let code {
            let candidates = devices.filter { $0.connectable && $0.tail == String(code.id.suffix(4)) }
            guard let target = candidates.first(where: \.pairable) ?? candidates.first else {
                scanNotice = "未在附近发现设备 \(code.id)，请确认设备处于配对界面"
                return
            }
            connectTo(target, code: code)
        } else if devices.isEmpty {
            scanNotice = "未发现通行证，请靠近设备后重新扫描。"
        } else {
            scanNotice = devices.contains(where: \.selectable) ? "请选择要管理的设备" : "暂无可连接的设备"
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state != .poweredOn { transport?.close("蓝牙已断开") }
        guard scanning else { return }
        let problem: String
        switch central.state {
        case .unknown, .resetting: return
        case .poweredOn:
            guard !central.isScanning else { return }
            scanNotice = "正在扫描附近的通行证…"
            central.scanForPeripherals(withServices: [BLETransport.service])
            scanTimer?.cancel()
            scanTimer = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(5)) } catch { return }
                self?.finishScan()
            }
            return
        case .poweredOff: problem = "请先开启手机蓝牙，再重新扫描。"
        case .unauthorized: problem = "请在「设置 → 隐私与安全性 → 蓝牙」中允许 ePass Next 使用蓝牙。"
        case .unsupported: problem = "此设备不支持低功耗蓝牙。"
        @unknown default: problem = "蓝牙暂不可用，请稍后重新扫描。"
        }
        stop()
        scanNotice = problem
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard scanning else { return }
        let id = peripheral.identifier
        let target = NearbyScanner.Device(id: id, advertisement: advertisementData, rssi: RSSI.intValue,
                                          known: knownDevices[id])
        peripherals[id] = peripheral
        devices = (devices.filter { $0.id != id } + [target]).sorted { $0.signal > $1.signal }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        if transport?.peripheral === peripheral { transport?.connected() }
        else { central.cancelPeripheralConnection(peripheral) }
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if transport?.peripheral === peripheral { transport?.close(error?.localizedDescription ?? "蓝牙连接失败") }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if transport?.peripheral === peripheral { transport?.close(error?.localizedDescription ?? "蓝牙已断开") }
    }
}
