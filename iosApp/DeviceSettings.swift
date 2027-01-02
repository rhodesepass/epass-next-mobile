import SwiftUI

private struct BoardClock {
    let date: Date?
    let zone: TimeZone
    let automatic: Bool
    init(_ value: String) throws {
        let words = value.split(whereSeparator: \.isWhitespace)
        let f = words.compactMap { Int($0) }
        guard words.count == 5, f.count == 5, (0...1).contains(f[0]), (0...1).contains(f[1]),
              (-720...840).contains(f[2]), let zone = TimeZone(secondsFromGMT: f[2] * 60),
              f[0] == 1 ? ((1...0xffffffff).contains(f[3]) && (1577786400..<4102488000).contains(f[4]))
                        : f[3] == 0 && f[4] == 0 else { throw PassIssue("设备时间格式错误") }
        self.zone = zone
        automatic = f[1] == 1
        date = f[0] == 1 ? Date(timeIntervalSince1970: TimeInterval(f[4])) : nil
    }
}

struct DeviceSettingsPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @StateObject private var job = DeviceJob()
    @State private var fields: [Int]?
    @State private var clock: BoardClock?
    @State private var brightness: Double = 5
    @State private var date = Date()
    @State private var editingTime = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if !link.connected {
                    DevicePrompt(message: "连接通行证后，可调整亮度、主题、干员播放和系统时间。")
                }
                JobStatus(job: job)
                if let fields, link.connected {
                    SectionHeading("显示与外观")
                    Panel {
                        Text("屏幕亮度   \(Int(brightness)) / 9")
                        Slider(value: $brightness, in: 1...9, step: 1) { editing in
                            if !editing { change(0, Int(brightness)) }
                        }
                        choice("主题", 1, ["Sable Ops", "孤星 Lone Trail"])
                        choice("启动选项", 7, ["仅显示 Logo", "标准信息", "滚动日志"])
                        NavigationLink("开机 Logo", value: DeviceTool.logo)
                    }
                    SectionHeading("干员播放")
                    Panel {
                        toggle("跳过入场动画", 2)
                        toggle("不显示信息层", 3)
                        choice("切换模式", 4, ["顺序播放", "随机播放", "手动切换"])
                        if fields[4] != 2 {
                            choice("自动切换间隔", 5, ["1 分钟", "3 分钟", "5 分钟", "10 分钟", "30 分钟"])
                        }
                    }
                }
                if link.connected && (fields != nil || clock != nil) {
                    SectionHeading("系统设置")
                    Panel {
                        if fields != nil { toggle("低电量自动关机", 6) }
                        if let clock {
                            if let current = clock.date {
                                Text(current, format: Date.FormatStyle(date: .numeric, time: .standard, timeZone: clock.zone))
                                Text(clock.zone.identifier).font(theme.number)
                            } else { Text("设备时间未设置") }
                            Toggle("连接时自动校时", isOn: Binding(get: { clock.automatic }, set: { value in
                                setClock { _ = try await link.command("time-policy \(value ? 1 : 0)") }
                            }))
                            Button("同步手机时间") {
                                setClock { _ = try await link.syncClock(force: true) }
                            }
                            DisclosureGroup("设置日期和时间", isExpanded: $editingTime) {
                                DatePicker("设备时间", selection: $date)
                                    .labelsHidden().environment(\.timeZone, clock.zone)
                                Button("写入时间") {
                                    let epoch = Int(date.timeIntervalSince1970)
                                    setClock {
                                        guard (1577786400..<4102488000).contains(epoch),
                                              try await link.command("date \(epoch) \(clock.zone.secondsFromGMT()/60)") == "applied"
                                        else { throw PassIssue("设备未确认校时") }
                                    }
                                }
                            }
                        }
                    }
                }
                SectionHeading("连接与维护")
                Panel {
                    NavigationLink("无线网络") { NetworkPage() }
                    NavigationLink("系统更新", value: DeviceTool.update)
                    NavigationLink("调试工具", value: DeviceTool.debug)
                }
            }.padding(20).disabled(job.busy)
        }
        .toolbar { if link.connected { Button("刷新", action: refresh).disabled(job.busy) } }
        .onChange(of: link.peerID) { _ in
            if !link.connected { fields = nil; clock = nil; editingTime = false }
        }
        .loadDevicePage(whenIdle: job, action: refresh)
    }

    private func choice(_ title: String, _ id: Int, _ items: [String]) -> some View {
        let value = fields?[id] ?? 255
        return HStack {
            Text(title)
            Spacer()
            Menu(items.indices.contains(value) ? items[value] : "未知") {
                ForEach(items.indices, id: \.self) { i in
                    Button(items[i]) { change(id, i) }
                }
            }
        }.frame(minHeight: 44)
    }

    private func toggle(_ title: String, _ id: Int) -> some View {
        Toggle(title, isOn: Binding(get: { fields?[id] == 1 }, set: { change(id, $0 ? 1 : 0) }))
            .frame(minHeight: 44)
    }

    private func readMenu(_ patch: Data = Data()) async throws {
        let values = try await link.efs(19, count: patch.count, body: patch).data.map(Int.init)
        let valid = [1...9, 0...1, 0...1, 0...1, 0...2, 0...4, 0...1, 0...2]
        guard values.count == valid.count, values.indices.allSatisfy({ valid[$0].contains(values[$0]) || ($0 == 7 && values[7] == 255) }),
              patch.isEmpty || values[Int(patch[0])] == Int(patch[1]) else { throw PassIssue("设置未确认，请刷新核对") }
        fields = values
        brightness = Double(values[0])
    }

    private func readClock() async throws {
        let status = try await BoardClock(link.command("time-status"))
        clock = status
        date = status.date ?? Date()
    }

    private func refresh() {
        fields = nil
        clock = nil
        guard link.connected else { return }
        job.perform {
            try await link.exclusive {
                var failures = [String]()
                do { try await readMenu() } catch { failures.append("菜单设置：" + error.localizedDescription) }
                do { try await readClock() } catch { failures.append("时间：" + error.localizedDescription) }
                if !failures.isEmpty { throw PassIssue(failures.joined(separator: "\n")) }
            }
        }
    }

    private func change(_ id: Int, _ value: Int) {
        guard fields?[id] != value else { return }
        job.perform {
            try await link.exclusive {
                do { try await readMenu(Data([UInt8(id), UInt8(value)])) }
                catch { fields = nil; throw PassIssue("设置写入未确认，请刷新核对。\(error.localizedDescription)") }
                if id == 7 { job.message = "启动选项已保存，关机再开机生效。" }
            }
        }
    }

    private func setClock(_ action: @escaping @MainActor () async throws -> Void) {
        job.perform {
            try await link.exclusive {
                clock = nil
                try await action()
                try await readClock()
            }
        }
    }
}

extension DeviceLink {
    func wifiInfo(_ command: String = "wifi-status") async throws -> [String: Any] {
        try await objectJSON(Data(self.command(command).utf8))
    }

    func waitForNetwork() async throws -> [String: Any] {
        for _ in 0..<100 {
            let info = try await wifiInfo()
            if let state = info["state"] as? String {
                if state == "ready" { return info }
                if ["off", "error"].contains(state) { throw PassIssue("通行证无法启动无线网络") }
            }
            try await Task.sleep(nanoseconds: 600_000_000)
        }
        throw PassIssue("等待网络就绪超时")
    }

    func verifyNetwork(_ info: [String: Any]) async throws -> PassHTTP {
        guard let endpoint = info["url"] as? String, let token = info["token"] as? String,
              let ip = info["ip"] as? String, URL(string: endpoint)?.host == ip else {
            throw PassIssue("设备网络信息无效")
        }
        let http = try PassHTTP(address: endpoint, token: token)
        try await http.verify()
        return http
    }

    func endNetwork() async throws {
        if let command = network.release { _ = try await self.command(command) }
        network.clear()
    }
}

struct NetworkPage: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.scenePhase) private var phase
    @State private var joinedFromBackground = false
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @StateObject private var job = DeviceJob()
    @State private var ssid = ""
    @State private var password = ""
    @State private var confirmForget = false
    @State private var confirmSave = false
    @State private var confirmSwitch = false
    @State private var showPassword = false
    private let profile = "/root/.epass/wifi.conf"

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                JobStatus(job: job)
                if link.connected {
                    SectionHeading("管理连接")
                    Panel {
                        if !network.ssid.isEmpty {
                            LabeledContent("网络", value: network.ssid)
                            if !network.password.isEmpty && network.client == nil {
                                Text("请在 iPhone 的 Wi-Fi 设置中加入此热点，然后返回验证。")
                                Button(showPassword ? "隐藏热点密码" : "显示热点密码") { showPassword.toggle() }
                                if showPassword { Text(network.password).privacySensitive().textSelection(.enabled) }
                            }
                        }
                        if let client = network.client {
                            Label(client.origin.absoluteString, systemImage: "wifi").textSelection(.enabled)
                        } else {
                            Button("验证当前网络", action: verify).buttonStyle(ActionStyle())
                            if network.release == nil {
                                Button("开启通行证热点") { confirmSwitch = true }
                            }
                        }
                        if network.client != nil || network.release != nil {
                            Button("结束管理连接") {
                                job.perform { try await link.exclusive { try await link.endNetwork() } }
                            }
                        }
                    }
                    SectionHeading("通行证配网")
                    Panel {
                        TextField("2.4 GHz Wi-Fi 名称", text: $ssid)
                        SecureField("密码，开放网络留空", text: $password)
                        Button("验证并保存网络") { confirmSave = true }
                            .buttonStyle(ActionStyle()).disabled(ssid.isEmpty)
                        Button("忘记已保存的网络", role: .destructive) { confirmForget = true }
                    }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .disabled(network.release != nil || network.client != nil)
                } else { DevicePrompt() }
            }.padding(20).disabled(job.busy)
        }
        .navigationTitle("无线网络")
        .background(theme.page.ignoresSafeArea())
        .onChange(of: phase) { state in
            if state == .background {
                joinedFromBackground = network.release != nil && network.client == nil && !network.ssid.isEmpty
                showPassword = false
            } else if state == .active && joinedFromBackground {
                joinedFromBackground = false
                if link.connected && !job.busy && !link.operationActive && network.client == nil { verify() }
            }
        }
        .onChange(of: link.peerID) { _ in
            password = ""; ssid = ""; showPassword = false
            confirmSave = false; confirmSwitch = false; confirmForget = false
            joinedFromBackground = false
        }
        .alert("忘记通行证已保存的 Wi-Fi？", isPresented: $confirmForget) {
            Button("忘记", role: .destructive) {
                job.perform {
                    try await link.exclusive { try await link.deleteFile(profile) }
                    job.message = "已忘记网络"
                }
            }
            Button("取消", role: .cancel) {}
        }
        .alert("验证后替换已保存的网络？", isPresented: $confirmSave) {
            Button("验证并保存", action: save)
            Button("取消", role: .cancel) {}
        } message: { Text("请让 iPhone 先加入同一局域网。") }
        .alert("切换到管理热点？", isPresented: $confirmSwitch) {
            Button("开启", action: hotspot)
            Button("取消", role: .cancel) {}
        } message: { Text("通行证当前的网络连接可能中断。") }
    }

    private func verify() {
        job.perform {
            try await link.exclusive {
                var info = try await link.wifiInfo()
                guard info["state"] as? String == "ready" else { throw PassIssue("通行证尚未联网") }
                let peer = link.peerID
                let caps = link.identity?["capabilities"] as? [String: Any]
                let borrow = info["local"] as? Bool == true && network.release == nil &&
                    caps?["wifi_ap_owned"] as? Bool == true && caps?["wifi_share"] as? Bool == true
                let client: PassHTTP
                do {
                    if borrow {
                        guard let key = info["token"] as? String, key.wholeMatch(of: #/[0-9a-f]{32}/#) != nil else {
                            throw PassIssue("管理令牌无效")
                        }
                        network.release = "wifi-return"
                        info = try await link.wifiInfo("wifi-use " + key)
                        guard info["local"] as? Bool == true, info["token"] as? String == key else {
                            throw PassIssue("设备网络已改变，请重试")
                        }
                    }
                    client = try await link.verifyNetwork(info)
                } catch {
                    if borrow && network.release != nil && link.peerID == peer { try? await link.endNetwork() }
                    throw error
                }
                guard link.peerID == peer else { throw PassIssue("设备已断开") }
                network.client = client
                network.ssid = info["ssid"] as? String ?? ""
                network.password = ""
                job.message = "已验证 Wi-Fi 管理连接"
            }
        }
    }

    private func hotspot() {
        job.perform {
            try await link.exclusive {
                let current = try await link.wifiInfo()
                let owned = (link.identity?["capabilities"] as? [String: Any])?["wifi_ap_owned"] as? Bool == true
                let cmd: String
                if current["local"] as? Bool == true {
                    guard owned, (link.identity?["capabilities"] as? [String: Any])?["wifi_share"] as? Bool == true else {
                        throw PassIssue("通行证已有本地网络，请验证当前网络，或先在通行证上结束 Wi-Fi")
                    }
                    guard let key = current["token"] as? String, key.wholeMatch(of: #/[0-9a-f]{32}/#) != nil else {
                        throw PassIssue("管理令牌无效")
                    }
                    cmd = "wifi-ap-take " + key
                } else { cmd = owned ? "wifi-ap-owned" : "wifi-ap" }
                _ = try await link.command(cmd)
                network.release = owned ? "wifi-stop-owned" : "wifi-stop"
                do {
                    let info = try await link.waitForNetwork()
                    guard info["mode"] as? String == "ap", let name = info["ssid"] as? String, !name.isEmpty,
                          let password = info["ap_password"] as? String, !password.isEmpty else {
                        throw PassIssue("热点状态异常")
                    }
                    network.ssid = name
                    network.password = password
                } catch {
                    try? await link.endNetwork()
                    throw error
                }
            }
        }
    }

    private func save() {
        job.perform {
            try await link.exclusive {
                guard (1...32).contains(ssid.utf8.count), password.isEmpty || (8...63).contains(password.utf8.count),
                      !ssid.contains("\0"), !password.contains("\0") else { throw PassIssue("网络名称或密码长度不正确") }
                let value = Data(ssid.utf8).passHex + " " + (password.isEmpty ? "-" : Data(password.utf8).passHex)
                guard try await link.wifiInfo()["local"] as? Bool != true else { throw PassIssue("请先结束当前管理网络") }
                _ = try await link.command("wifi-sta " + value)
                do {
                    let info = try await link.waitForNetwork()
                    guard info["mode"] as? String == "sta", info["ssid"] as? String == ssid else {
                        throw PassIssue("设备已切换到其他网络")
                    }
                    _ = try await link.verifyNetwork(info)
                } catch {
                    _ = try? await link.command("wifi-stop")
                    throw error
                }
                _ = try await link.command("wifi-stop")
                let original: DeviceEntry?
                do { original = try await link.statFile(profile) }
                catch CocoaError.fileReadNoSuchFile { original = nil }
                try await link.writeFile(profile, data: Data("net-sta \(value)".utf8), replacing: original)
                password = ""
                job.message = "网络已验证并保存"
            }
        }
    }
}
