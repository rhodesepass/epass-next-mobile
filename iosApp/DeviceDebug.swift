import SwiftUI

struct DebugPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @StateObject private var job = DeviceJob()
    @State private var command = ""
    @State private var confirming = false
    @State private var details = ""
    private let controls = ["app-poweroff": "关机", "reset": "重启", "boot": "正常启动"]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if !link.connected { DevicePrompt() }
                JobStatus(job: job)
                SectionHeading("设备控制")
                Panel {
                    HStack {
                        ForEach(["app-poweroff", "reset", "boot"], id: \.self) { key in
                            Button(controls[key]!) { command = key; confirming = true }
                                .frame(maxWidth: .infinity, minHeight: 48)
                        }
                    }
                    if !link.battery.isEmpty { Text(link.battery).foregroundStyle(theme.data) }
                    HStack {
                        Button("更新状态") { run { _ = try await link.command("power-status") } }
                        Spacer()
                        Button("强制校时") { run { job.message = try await link.syncClock(force: true) } }
                    }
                }.disabled(!link.connected || job.busy)
                SectionHeading("诊断与连接")
                Panel {
                    NavigationLink("实时日志") { TerminalPage(mode: .monitor).navigationTitle("实时日志") }
                    NavigationLink("诊断采集") { TerminalPage(mode: .capture).navigationTitle("诊断采集") }
                    NavigationLink("网络配置") { NetworkPage() }
                    Button("设备信息") {
                        run {
                            let data = try await link.efs(9).data
                            details = String(decoding: data, as: UTF8.self)
                        }
                    }.disabled(!link.connected || job.busy)
                }
                if !details.isEmpty { Text(details).font(theme.number).textSelection(.enabled) }
            }.padding(20)
        }
        .alert("确认\(controls[command] ?? "")？", isPresented: $confirming) {
            Button("取消", role: .cancel) {}
            Button("确认", role: .destructive) { run { job.message = try await link.command(command) } }
        } message: {
            Text(command == "app-poweroff" ? "蓝牙将断开，需按电源键重新开机。" : "将改变通行证当前的运行状态，请先保存工作。")
        }
        .onChange(of: link.peerID) { _ in details = ""; confirming = false }
    }

    private func run(_ body: @escaping @MainActor () async throws -> Void) {
        job.perform { try await link.exclusive(body) }
    }
}

private struct BootCounters {
    let uart, lost, log: Int

    init(_ response: String) throws {
        var fields = [String: Int]()
        for item in response.split(whereSeparator: \.isWhitespace) {
            let kv = item.split(separator: "=", maxSplits: 1)
            if kv.count == 2 { fields[String(kv[0])] = Int(kv[1]) }
        }
        guard let uart = fields["uart"], let lost = fields["lost"], let log = fields["log"],
              uart >= 0, lost >= 0, log >= 0 else { throw PassIssue("BMC 未返回有效的启动计数") }
        self.uart = uart
        self.lost = lost
        self.log = log
    }

    func check(_ end: BootCounters, uartReceived: Int, logReceived: Int, history: Bool) throws {
        guard end.uart >= uart, end.lost >= lost, end.log >= log else { throw PassIssue("BMC 计数归零，采集不完整") }
        let missing = end.lost - lost
        if missing > 0 && (uart == 0 || history || end.uart - uart > uartReceived) {
            throw PassIssue("UART 缓冲区覆盖 \(missing) 字节，采集不完整")
        }
        if end.uart - uart > uartReceived || end.log - log > logReceived {
            throw PassIssue("尾数据未全部送达，UART \(uartReceived)/\(end.uart - uart) B，BMC \(logReceived)/\(end.log - log) B")
        }
    }
}

/// Keep UI refreshes off the individual notification path. Preserve partial
/// UTF-8 lines from each channel until the remainder arrives.
private final class TerminalBuffer {
    var uart = Data(), log = Data()
    var uartBytes = 0, logBytes = 0, startUart = 0, startLog = 0
    var baseline: BootCounters?
    var url: URL?
    private var output: FileHandle?
    private var lines = [Data(), Data()]
    private var lastSync = ProcessInfo.processInfo.systemUptime

    static func directory() throws -> URL {
        try FileManager.default.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    }

    static func latest() throws -> URL? {
        try FileManager.default.contentsOfDirectory(at: directory(), includingPropertiesForKeys: [.contentModificationDateKey])
            .filter { $0.lastPathComponent.hasPrefix("ePass-diagnostic-") && $0.pathExtension == "txt" }
            .max { a, b in
                func date(_ url: URL) -> Date {
                    (try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                }
                return date(a) < date(b)
            }
    }

    func begin(_ peer: String) throws {
        let file = try Self.directory().appendingPathComponent("ePass-diagnostic-\(Int(Date().timeIntervalSince1970 * 1000)).txt")
        let header = "ePass Next · 启动诊断 · \(peer)\n\(Date().ISO8601Format())\n缺少结束标记时，本次采集不完整。\n"
        try Data(header.utf8).write(to: file, options: [.completeFileProtectionUnlessOpen, .withoutOverwriting])
        output = try FileHandle(forWritingTo: file)
        try output?.seekToEnd()
        url = file
    }

    private func flush(_ source: Int) throws {
        guard !lines[source].isEmpty else { return }
        let prefix = source == 0 ? "[UART] " : "[BMC] "
        var text = prefix + String(decoding: lines[source], as: UTF8.self)
        if !text.hasSuffix("\n") { text += "\n" }
        try output?.write(contentsOf: Data(text.utf8))
        lines[source].removeAll(keepingCapacity: true)
    }

    func receive(_ isBMC: Bool, _ chunk: Data) throws {
        if isBMC { logBytes += chunk.count; log.append(chunk) }
        else { uartBytes += chunk.count; uart.append(chunk) }
        guard output != nil else { return }
        let source = isBMC ? 1 : 0
        for byte in chunk {
            lines[source].append(byte)
            if byte == 10 || lines[source].count >= 16384 { try flush(source) }
        }
        let now = ProcessInfo.processInfo.systemUptime
        if now - lastSync >= 1 {
            try output?.synchronize()
            lastSync = now
        }
    }

    func mark(_ message: String) throws {
        try flush(0)
        try flush(1)
        try output?.write(contentsOf: Data("\n--- \(Date().ISO8601Format()) · \(message) ---\n".utf8))
        try output?.synchronize()
    }

    func finish(_ reason: String) throws {
        defer { try? output?.close(); output = nil }
        try mark("结束 · \(reason) · BMC \(logBytes) B · APP \(uartBytes) B")
    }
}

private struct DirectInput: UIViewRepresentable {
    let onInput: (String) -> Void

    final class Field: UITextField, UITextFieldDelegate {
        var send: ((String) -> Void)?
        override func deleteBackward() {
            if markedTextRange == nil && !hasText { send?("\u{7f}") }
            else { super.deleteBackward() }
        }
        @objc func changed() {
            guard markedTextRange == nil, let value = text, !value.isEmpty else { return }
            text = ""
            send?(value)
        }
        func textFieldShouldReturn(_ textField: UITextField) -> Bool {
            if markedTextRange == nil { send?("\r") }
            return false
        }
    }

    func makeUIView(context: Context) -> Field {
        let field = Field()
        field.placeholder = "逐字输入"
        field.autocapitalizationType = .none
        field.autocorrectionType = .no
        field.smartDashesType = .no
        field.smartQuotesType = .no
        field.spellCheckingType = .no
        field.font = .monospacedSystemFont(ofSize: 15, weight: .regular)
        field.delegate = field
        field.addTarget(field, action: #selector(Field.changed), for: .editingChanged)
        return field
    }

    func updateUIView(_ field: Field, context: Context) { field.send = onInput }
}

struct TerminalPage: View {
    enum Mode { case uart, monitor, capture }
    var mode: Mode = .uart
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.activeTab) private var tab
    @Environment(\.nextTheme) private var theme
    @State private var bmc = Data()
    @State private var uart = Data()
    @State private var buffer = TerminalBuffer()
    @State private var finishing = false
    @State private var visible = false
    @State private var manualStop = false
    @State private var watcher: Task<Void, Never>?
    @State private var counts = ""
    @State private var recording = false
    @State private var armed = false
    @State private var interrupted = false
    @State private var failure = ""
    @State private var confirm = false
    @State private var share: URL?
    @State private var input = ""
    @State private var direct = false
    @State private var ctrl = false
    @State private var session = UUID()

    private var active: Bool { tab == .device && link.connected }

    var body: some View {
        VStack(spacing: 10) {
            if !link.connected { DevicePrompt() }
            if !failure.isEmpty { Text(failure).foregroundStyle(theme.danger).font(theme.body(13)) }
            if mode == .capture {
                Text("先订阅 BMC 和 APP 串口，再重启通行证。采集期间请留在本页。")
                    .font(theme.body(14))
                if recording {
                    Text(finishing ? "正在核对尾数据并保存 TXT…" : (armed ? "正在记录启动过程…" : "正在订阅并核对计数…"))
                    Button("完成采集") { finish() }.buttonStyle(ActionStyle()).disabled(!armed)
                } else {
                    Button("开始采集") { confirm = true }.buttonStyle(ActionStyle()).disabled(!active || link.operationActive || link.busy)
                }
                if !counts.isEmpty { Text(counts).font(theme.number) }
                if let share, !recording { ShareLink(item: share) { Label("分享上次采集的 TXT", systemImage: "square.and.arrow.up") } }
            } else if active {
                HStack {
                    Label(recording ? (armed ? "已订阅" : "处理中…") : (manualStop ? "已停止" : "等待设备空闲…"), systemImage: "antenna.radiowaves.left.and.right")
                        .foregroundStyle(theme.data)
                    Spacer()
                    Button("清空") { bmc.removeAll(); uart.removeAll() }
                    Button(recording ? "停止" : "连接") {
                        manualStop = recording
                        if recording { finish() } else { connectIfReady() }
                    }.disabled(finishing)
                }.frame(minHeight: 44)
            }
            if mode != .uart { log("BMC", bmc) }
            log("APP UART", uart)
            if mode == .uart && recording { keyboard }
        }
        .padding(.horizontal, 16).padding(.bottom, 8)
        .onAppear {
            visible = true
            if mode == .capture { share = try? TerminalBuffer.latest() }
            connectIfReady()
        }
        .onChange(of: active) { new in
            if !new { confirm = false; finish(early: true) } else { connectIfReady() }
        }
        .onChange(of: link.operationActive) { _ in connectIfReady() }
        .onChange(of: link.busy) { _ in connectIfReady() }
        .onDisappear { visible = false; finish(early: true) }
        .alert("重启通行证并采集诊断？", isPresented: $confirm) {
            Button("取消", role: .cancel) {}
            Button("重启并采集", role: .destructive) { start() }
        }
    }

    private func log(_ title: String, _ data: Data) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(theme.heading(14))
            ScrollViewReader { reader in
                ScrollView {
                    Text(verbatim: String(decoding: data, as: UTF8.self))
                        .font(theme.number).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Color.clear.frame(height: 1).id("end")
                }
                .onChange(of: data) { _ in reader.scrollTo("end", anchor: .bottom) }
                .padding(8).background(theme.panel)
            }
        }
    }

    private var keyboard: some View {
        VStack(spacing: 4) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 4) {
                    Button(direct ? "逐字输入" : "整行发送") { direct.toggle(); input = "" }
                    Button("Ctrl") { ctrl.toggle() }.foregroundStyle(ctrl ? theme.action : theme.ink)
                    ForEach(["Esc", "Tab", "↑", "↓", "←", "→", "退格", "回车"], id: \.self) { key in
                        Button(key) {
                            let keys = ["Esc": "\u{1b}", "Tab": "\t", "↑": "\u{1b}[A", "↓": "\u{1b}[B",
                                        "←": "\u{1b}[D", "→": "\u{1b}[C", "退格": "\u{7f}", "回车": "\r"]
                            if let text = keys[key] { send(text) }
                        }.frame(minWidth: 40, minHeight: 44)
                    }
                }.buttonStyle(.bordered)
            }
            HStack {
                if direct || ctrl {
                    DirectInput(onInput: send).frame(minHeight: 24).padding(10).background(theme.inset)
                } else {
                    TextField("输入一行命令", text: $input)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .font(theme.number).padding(10).background(theme.inset)
                        .onSubmit { submit() }
                }
                Button("发送", action: submit).frame(minWidth: 48, minHeight: 48)
            }
        }.disabled(!armed)
    }

    private func submit() {
        send(input + "\r")
        input = ""
    }

    private func send(_ text: String) {
        var bytes = Data(text.utf8)
        if ctrl, let first = bytes.first, (64...127).contains(first) {
            bytes[0] = first & 31
            ctrl = false
        }
        let token = session
        Task {
            guard token == session && armed else { return }
            do { try await link.writeUart(bytes) } catch { failure = error.localizedDescription }
        }
    }

    private func connectIfReady() {
        guard visible, active, mode != .capture, !manualStop, !recording,
              !link.operationActive, !link.busy else { return }
        start()
    }

    private func flushDisplay() {
        if !buffer.log.isEmpty {
            bmc = Data((bmc + buffer.log).suffix(8192))
            buffer.log.removeAll(keepingCapacity: true)
        }
        if !buffer.uart.isEmpty {
            uart = Data((uart + buffer.uart).suffix(8192))
            buffer.uart.removeAll(keepingCapacity: true)
        }
        if mode == .capture {
            counts = "BMC \(buffer.logBytes) B   ·   APP \(buffer.uartBytes) B"
        }
    }

    private func start() {
        guard visible, active, !recording, let peer = link.peerID else { return }
        guard !link.operationActive && !link.busy else { failure = "请稍后再试，设备正忙"; return }
        link.operationActive = true
        recording = true
        session = UUID()
        let token = session
        failure = ""
        counts = ""
        bmc.removeAll(); uart.removeAll()
        buffer = TerminalBuffer()
        interrupted = false
        Task {
            guard token == session, !finishing else { return }
            do {
                if mode == .capture { try buffer.begin(peer) }
                try await link.subscribe(log: mode != .uart) { isBMC, chunk in
                    guard token == session else { return }
                    do { try buffer.receive(isBMC, chunk) }
                    catch {
                        failure = error.localizedDescription
                        finish(early: true)
                    }
                }
                guard token == session, !finishing else { return }
                watcher = Task {
                    while !Task.isCancelled, token == session {
                        flushDisplay()
                        do { try await Task.sleep(for: .milliseconds(110)) } catch { return }
                    }
                }
                if mode == .capture {
                    // Let historical UART data drain before taking the baseline.
                    for _ in 0..<10 {
                        let previous = buffer.uartBytes
                        try await Task.sleep(for: .milliseconds(100))
                        guard token == session, !finishing else { return }
                        if previous == buffer.uartBytes { break }
                    }
                    buffer.startUart = buffer.uartBytes
                    buffer.startLog = buffer.logBytes
                    let baseline = try await BootCounters(link.command("status"))
                    guard token == session, !finishing, visible, active else { return }
                    buffer.baseline = baseline
                    try buffer.mark("请求复位 APP · uart=\(baseline.uart) lost=\(baseline.lost) log=\(baseline.log)")
                    _ = try await link.command("reset")
                }
                guard token == session, !finishing else { return }
                armed = true
                if mode != .capture { await monitorLoss(token) }
            } catch {
                if token == session, !finishing {
                    failure = error.localizedDescription
                    manualStop = true
                    finish(early: true)
                }
            }
        }
    }

    private func monitorLoss(_ token: UUID) async {
        try? await Task.sleep(for: .milliseconds(100))
        guard token == session, armed, let first = try? await BootCounters(link.command("status")) else { return }
        var checked = buffer.uartBytes, seen = checked, busy = 0, reported = first.lost
        while token == session && armed {
            try? await Task.sleep(for: .seconds(1))
            guard token == session, armed else { return }
            let received = buffer.uartBytes, added = received - seen
            seen = received
            // Avoid starving the ATT reply while the 500 kbaud UART is saturated.
            if added > 32 * 1024 { busy = 0; continue }
            guard received - checked >= 1024 else { continue }
            if added > 0 { busy += 1; if busy < 4 { continue } }
            busy = 0
            guard let now = try? await BootCounters(link.command("status")), token == session, armed else { continue }
            checked = received
            if now.lost > reported {
                reported = now.lost
                failure = "本次 UART 缓冲区已覆盖 \(reported - first.lost) 字节，输出可能不完整。"
            }
        }
    }

    private func finish(early: Bool = false) {
        guard recording else { return }
        if early { interrupted = true }
        guard !finishing else { return }
        finishing = true
        armed = false
        Task {
            let data = buffer
            var end: BootCounters?
            if mode == .capture, !interrupted, let start = data.baseline {
                do {
                    let status = try await BootCounters(link.command("status"))
                    end = status
                    // A final ATT notification may follow the status reply by a few seconds.
                    for _ in 0..<60 where !interrupted {
                        if data.uartBytes - data.startUart >= status.uart - start.uart &&
                            data.logBytes - data.startLog >= status.log - start.log { break }
                        try await Task.sleep(for: .milliseconds(50))
                    }
                } catch { failure = error.localizedDescription; interrupted = true }
            }
            await link.unsubscribe()
            session = UUID()
            watcher?.cancel()
            watcher = nil
            flushDisplay()
            if mode == .capture {
                if let start = data.baseline, let end {
                    do {
                        try start.check(end, uartReceived: data.uartBytes - data.startUart,
                                        logReceived: data.logBytes - data.startLog, history: data.startUart > 0)
                    } catch { interrupted = true; failure = error.localizedDescription }
                } else { interrupted = true }
                if interrupted && failure.isEmpty { failure = "采集因切页或连接中断而结束，记录可能不完整。" }
                do {
                    try data.finish(interrupted ? "采集中断或不完整 · " + failure : "已完成，尾数据核对通过")
                    if let url = data.url { share = url }
                } catch { failure = "诊断文件保存失败，\(error.localizedDescription)" }
            }
            recording = false
            finishing = false
            link.operationActive = false
        }
    }
}
