import ReplayKit
import SwiftUI

/// Keep the native ReplayKit control visible. Only a deliberate user tap
/// followed by iOS confirmation can start whole-screen sharing.
private struct BroadcastPicker: UIViewRepresentable {
    func makeUIView(context: Context) -> RPSystemBroadcastPickerView {
        let picker = RPSystemBroadcastPickerView(frame: CGRect(x: 0, y: 0, width: 64, height: 64))
        picker.preferredExtension = CastHandoff.extensionID
        picker.showsMicrophoneButton = false
        picker.overrideUserInterfaceStyle = .light
        return picker
    }
    func updateUIView(_ view: RPSystemBroadcastPickerView, context: Context) {}
}

struct CastPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @ObservedObject private var cast = CastSession.shared
    @State private var entered = false
    @State private var choosingDevice = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if !link.connected && !cast.active {
                    Panel {
                        Label("连接通行证", systemImage: "airplayvideo").font(theme.heading(18))
                        Text("选择通行证后，管理器会自动连接无线副屏。")
                            .font(theme.body(14)).foregroundStyle(theme.muted)
                        Button("选择蓝牙设备") { choosingDevice = true }.buttonStyle(ActionStyle())
                            .accessibilityIdentifier("cast-connect")
                    }
                } else {
                    Panel {
                        Label(link.deviceAlias.isEmpty ? "通行证" : link.deviceAlias, systemImage: "airplayvideo")
                            .font(theme.heading(18))
                        theme.rule.frame(height: 1)
                        if cast.active {
                            controls
                        } else {
                            Button("开始投屏") { cast.start(link: link) }
                                .buttonStyle(ActionStyle())
                                .disabled(link.busy || link.operationActive)
                        }
                    }
                }
                if !cast.active && !cast.summary.isEmpty {
                    Text(cast.summary).font(theme.body(14)).foregroundStyle(theme.muted)
                        .textSelection(.enabled)
                }
            }.padding(20)
        }
        .onAppear {
            // The dashboard tile is the entry action. Returning from Settings,
            // the picker or an orientation change must not restart a session.
            guard !entered else { return }
            entered = true
            guard !cast.active else { return }
            if link.connected { cast.start(link: link) }
            else { choosingDevice = true }
        }
        .sheet(isPresented: $choosingDevice, onDismiss: {
            if link.connected { cast.start(link: link) }
        }) {
            ScannerSheet(initialCode: nil)
        }
    }

    @ViewBuilder private var controls: some View {
        if cast.stopping {
            progress
        } else if cast.awaitingSwitch {
            Text("切换到通行证热点？").font(theme.heading(18))
            Text("这会暂时中断通行证当前的网络连接。").foregroundStyle(theme.muted)
            Button("切换并继续") { cast.allowSwitch() }.buttonStyle(ActionStyle())
        } else if let hotspot = cast.manualHotspot {
            HotspotJoinInstructions(hotspot: hotspot, notice: cast.joinNotice)
        } else if cast.waitingForPicker {
            VStack(spacing: 12) {
                Text("共享整个屏幕").font(theme.heading(20))
                Text("其他应用和通知也会显示在通行证上。")
                    .font(theme.body(14)).foregroundStyle(theme.muted)
                BroadcastPicker()
                    .frame(width: 64, height: 64)
                    .offset(x: -5, y: -5)
                    .background(Color.white, in: Circle())
                    .overlay(Circle().strokeBorder(theme.action, lineWidth: 3).allowsHitTesting(false))
                    .accessibilityLabel("开始整屏投屏")
                    .padding(.vertical, 8)
                Text("点上方按钮，再选「开始直播」").font(theme.body(15))
            }
            .frame(maxWidth: .infinity)
            .multilineTextAlignment(.center)
            .padding(.vertical, 12)
            theme.rule.frame(height: 1)
            Button("仅共享本应用") { cast.chooseApplication() }
                .frame(maxWidth: .infinity, minHeight: 44)
                .accessibilityHint("切换到其他应用时会停止共享")
        } else if cast.frames > 0 {
            Label(cast.status, systemImage: "checkmark.circle.fill")
                .font(theme.heading()).foregroundStyle(theme.accent)
        } else {
            progress
        }
        if !cast.stopping {
            if cast.sharing {
                Button("停止投屏") { cast.stop() }.buttonStyle(ActionStyle())
            } else {
                Button("取消") { cast.stop() }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .foregroundStyle(theme.muted)
            }
        }
    }

    private var progress: some View {
        HStack(spacing: 12) {
            ProgressView()
            Text(cast.status).font(theme.body())
        }.padding(.vertical, 8)
    }
}

struct CastBanner: View {
    let onCastPage: Bool
    @Environment(\.scenePhase) private var phase
    @Environment(\.nextTheme) private var theme
    @EnvironmentObject private var link: DeviceLink
    @ObservedObject private var cast = CastSession.shared

    var body: some View {
        VStack(spacing: 0) {
            if cast.active && !onCastPage {
                HStack(spacing: 12) {
                    Image(systemName: "airplayvideo")
                    Text(cast.status).font(theme.body(14))
                    Spacer()
                    Button("停止") { cast.stop() }.disabled(cast.stopping)
                        .font(theme.heading()).frame(minWidth: 48, minHeight: 44)
                }
                .padding(.horizontal, 16)
                .foregroundStyle(theme.actionText)
                .tint(theme.actionText)
                .background(theme.action)
            }
        }
        .onChange(of: onCastPage) { if !$0 { cast.leavePage() } }
        .onChange(of: phase) { cast.phaseChanged($0) }
        .onChange(of: link.connected) { if !$0 { cast.stop(disconnected: true) } }
    }
}

@MainActor
private final class CastSession: NSObject, ObservableObject, RPScreenRecorderDelegate {
    static let shared = CastSession()
    @Published private(set) var active = false
    @Published private(set) var broadcast = false
    @Published private(set) var waitingForPicker = false
    @Published private(set) var manualHotspot: CastHotspot?
    @Published private(set) var joinNotice = ""
    private var permission: CastHandoff.Lease?
    @Published private(set) var awaitingSwitch = false
    private var switchReply: CheckedContinuation<Void, Error>?
    private var applicationRequested = false
    var sharing: Bool { broadcast ? permission != nil && !waitingForPicker : stream != nil }
    private var stopDeadline: ContinuousClock.Instant?
    private var stopSummary = ""

    override init() {
        super.init()
        CastHandoff.revoke()
    }

    @Published private(set) var stopping = false
    @Published private(set) var status = ""
    @Published private(set) var summary = ""
    @Published private(set) var frames = 0
    private var stream: CastStream?
    private var owner: Task<Void, Never>?
    private var recording = false
    private var awaitingAuthorization = false

    func start(link: DeviceLink) {
        guard !active, !awaitingAuthorization, link.connected else { return }
        broadcast = true
        applicationRequested = false
        stopDeadline = nil
        active = true
        stopping = false
        frames = 0
        summary = ""
        stopSummary = ""
        status = "正在连接通行证…"
        owner = Task {
            defer {
                stopCapture()
                stream = nil
                owner = nil
                active = false
                stopping = false
            }
            do {
                try await link.exclusive {
                    let route = DeviceNetworkRoute(link)
                    do {
                        let client = try await route.connect(progress: { status = $0 }, manual: { hotspot, notice in
                            manualHotspot = hotspot
                            joinNotice = notice
                        }, confirmSwitch: { try await self.askBeforeSwitching() })
                        try await run(link: link, client: client)
                    } catch is CancellationError { summary = stopSummary.isEmpty ? "已取消投屏。" : stopSummary }
                    catch { summary = stopSummary.isEmpty ? error.localizedDescription : stopSummary }
                    manualHotspot = nil
                    do { try await route.close() }
                    catch { summary += "\n未能确认关闭投屏热点，请在「无线网络」中结束管理连接。" }
                }
            } catch is CancellationError { summary = "已取消投屏。" }
            catch { if summary.isEmpty { summary = error.localizedDescription } }
        }
    }

    private func askBeforeSwitching() async throws {
        try Task.checkCancellation()
        try await withCheckedThrowingContinuation { continuation in
            switchReply = continuation
            awaitingSwitch = true
        }
        try Task.checkCancellation()
    }

    func allowSwitch() {
        guard let reply = switchReply else { return }
        switchReply = nil
        awaitingSwitch = false
        reply.resume()
    }

    func leavePage() {
        guard active, !sharing else { return }
        // The system countdown can complete between two foreground polls.
        if let permission, let report = CastHandoff.report(permission), report.phase != .waiting { return }
        stop()
    }

    func chooseApplication() {
        guard active, waitingForPicker, !stopping, permission != nil else { return }
        applicationRequested = true
        waitingForPicker = false
        status = "正在准备应用投屏…"
    }

    private func run(link: DeviceLink, client: PassHTTP) async throws {
        try Task.checkCancellation()
        status = "正在启动无线副屏…"
        var ready = try await link.command("display-start") == "ready"
        for _ in 0..<24 where !ready {
            try await Task.sleep(for: .milliseconds(250))
            ready = try await link.command("display-status") == "ready"
        }
        guard ready else { throw PassIssue("请让通行证回到主界面后重新投屏。") }
        try Task.checkCancellation()
        guard link.network.client === client else { throw PassIssue("无线网络已改变，请重新验证") }
        if let result = try await waitForBroadcast(client, link: link) {
            summary = result
            return
        }
        try Task.checkCancellation()
        broadcast = false
        guard RPScreenRecorder.shared().isAvailable else {
            throw PassIssue("当前无法共享应用画面，请先关闭录屏或系统屏幕镜像。")
        }
        let pipe = try CastStream(origin: client.origin)
        stream = pipe
        summary = await withCheckedContinuation { done in
            pipe.start(request: client.displayUpgradeRequest(), ready: {
                Task { @MainActor in self.beginCapture(pipe) }
            }, update: { count, _ in
                Task { @MainActor in
                    guard self.stream === pipe, !self.stopping else { return }
                    self.frames = count
                    self.status = "正在共享应用画面"
                }
            }, completion: { text in done.resume(returning: text) })
        }
    }

    // nil is the explicit app-only choice. Revoke the whole-screen ticket
    // before starting in-app capture so only one mode can use the stream.
    private func waitForBroadcast(_ client: PassHTTP, link: DeviceLink) async throws -> String? {
        let lease = try CastHandoff.prepare(client)
        permission = lease
        waitingForPicker = true
        defer {
            CastHandoff.revoke(lease)
            permission = nil
            waitingForPicker = false
        }
        while true {
            try Task.checkCancellation()
            let report = try CastHandoff.readReport(lease)
            if report.phase == .failed { throw PassIssue(report.failure ?? "系统广播已中断。") }
            guard link.connected, link.network.client === client else { throw PassIssue("设备或无线网络已断开。") }
            waitingForPicker = report.phase == .waiting
            frames = report.frames
            if let stopDeadline, report.phase != .finished {
                guard ContinuousClock.now < stopDeadline else {
                    return "整屏投屏已停止，等待通行证显示回执超时。"
                }
                status = "正在等待通行证确认显示帧数…"
                try await Task.sleep(for: .milliseconds(200))
                continue
            }
            let age = ProcessInfo.processInfo.systemUptime - report.uptime
            switch report.phase {
            case .waiting:
                if applicationRequested { return nil }
                guard lease.secondsLeft > 0 else { return "等待超时，点「开始投屏」即可重试。" }
                status = "等待开始投屏"
            case .verifying:
                status = "正在连接副屏…"
                guard age < 20 else { throw PassIssue("系统广播超时，最后进度为「\(report.stage ?? status)」。") }
            case .streaming, .paused:
                status = report.phase == .paused ? "投屏已暂停" : (frames > 0 ? "正在共享整个屏幕" : "正在启动投屏…")
                guard age < 12 else { throw PassIssue("系统广播中断，最后进度为「\(report.stage ?? status)」，已发送 \(frames) 帧。") }
            case .finished:
                if let result = report.summary { return result }
                if frames == 0 { return "系统广播已结束，未送出画面。最后进度为「\(report.stage ?? status)」。" }
                return "整屏投屏已结束，手机发送 \(frames) 帧。"
            case .failed: throw PassIssue(report.failure ?? "系统广播已中断。")
            }
            try await Task.sleep(for: .milliseconds(600))
        }
    }

    func phaseChanged(_ phase: ScenePhase) {
        // The broadcast picker temporarily deactivates this scene. Keep the
        // ticket valid until the documented deadline or an explicit cancellation.
        if !broadcast, phase == .background, stream != nil { stop() }
    }

    private func beginCapture(_ pipe: CastStream) {
        guard stream === pipe, !stopping else { return }
        guard UIApplication.shared.applicationState == .active else {
            pipe.stop(reason: "应用不在前台，已取消投屏。")
            return
        }
        let recorder = RPScreenRecorder.shared()
        recorder.isMicrophoneEnabled = false
        recorder.isCameraEnabled = false
        recorder.delegate = self
        awaitingAuthorization = true
        status = "正在请求屏幕共享授权…"
        recorder.startCapture(handler: { [weak pipe] sample, type, error in
            if let error { pipe?.stop(reason: error.localizedDescription); return }
            guard type == .video else { return }
            let rotation = CMGetAttachment(sample, key: RPVideoSampleOrientationKey as CFString,
                                           attachmentModeOut: nil) as? NSNumber
            pipe?.capture(sample, orientation: rotation?.int32Value ?? 1)
        }, completionHandler: { error in
            Task { @MainActor in
                self.awaitingAuthorization = false
                if let error {
                    pipe.stop(reason: error.localizedDescription)
                    return
                }
                self.recording = true
                guard self.stream === pipe, !self.stopping else { self.stopCapture(); return }
                self.status = "等待首帧…"
                pipe.recordingStarted()
            }
        })
    }

    private func stopCapture() {
        guard recording else { return }
        recording = false
        let recorder = RPScreenRecorder.shared()
        recorder.delegate = nil
        recorder.stopCapture(handler: nil)
    }

    func stop(disconnected: Bool = false) {
        guard active, !stopping else { return }
        stopping = true
        if let reply = switchReply {
            switchReply = nil
            awaitingSwitch = false
            reply.resume(throwing: CancellationError())
        }
        if let permission, let report = CastHandoff.report(permission), report.phase != .waiting {
            if !disconnected {
                if report.phase == .failed || report.phase == .finished { return }
                do {
                    try CastHandoff.requestStop(permission)
                    stopDeadline = ContinuousClock.now.advanced(by: .seconds(12))
                    status = "正在等待通行证确认显示帧数…"
                    return
                } catch {
                    stopSummary = "无法请求显示回执，已撤销广播授权。"
                }
            } else if let failure = report.failure { stopSummary = failure }
            else if report.frames == 0 {
                stopSummary = "整屏投屏已停止，未送出画面。最后进度为「\(report.stage ?? status)」。"
            } else { stopSummary = "整屏投屏已停止，手机发送 \(report.frames) 帧。" }
        }
        if disconnected {
            stopSummary = "蓝牙已断开，请检查通行证热点。" + stopSummary
        }
        status = "正在结束投屏…"
        stopCapture()
        if let permission { CastHandoff.revoke(permission) }
        if let stream { stream.stop(reason: disconnected ? stopSummary : nil) }
        else { owner?.cancel() }
    }

    nonisolated func screenRecorder(_ screenRecorder: RPScreenRecorder,
                                    didStopRecordingWith previewViewController: RPPreviewViewController?,
                                    error: Error?) {
        Task { @MainActor in
            self.recording = false
            self.stream?.stop(reason: error?.localizedDescription)
        }
    }
}
