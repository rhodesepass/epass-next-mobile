import SwiftUI

struct HotspotJoinInstructions: View {
    let hotspot: CastHotspot
    let notice: String
    @Environment(\.nextTheme) private var theme
    @Environment(\.scenePhase) private var phase
    @State private var reveal = false
    @State private var copied = false

    var body: some View {
        Text("加入通行证热点").font(theme.heading(18))
        if !notice.isEmpty { Text(notice).foregroundStyle(theme.danger) }
        Label(hotspot.ssid, systemImage: "wifi")
            .font(theme.heading(19)).foregroundStyle(theme.accent).textSelection(.enabled)
        Text("在控制中心或「设置 → Wi-Fi」加入这个热点，返回后自动继续。")
            .font(theme.body(14)).foregroundStyle(theme.muted)
        if reveal { Text(hotspot.password).font(theme.number).privacySensitive() }
        HStack {
            Button(copied ? "已复制密码" : "复制密码") {
                UIPasteboard.general.setItems([["public.utf8-plain-text": hotspot.password]],
                    options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(120)])
                copied = true
            }.buttonStyle(ActionStyle())
            Button(reveal ? "隐藏密码" : "显示密码") { reveal.toggle() }
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .onChange(of: phase) { if $0 != .active { reveal = false } }
    }
}

/// One prompt per Bluetooth link. The cancel button only affects network
/// preparation and cannot interrupt an already submitted device job.
@MainActor
final class TransferNetworkPrompt: ObservableObject {
    enum Stage {
        case connecting(String)
        case confirmSwitch
        case join(CastHotspot, String)
    }

    @Published private(set) var stage: Stage?
    private var attempt: Task<PassHTTP, Error>?

    func connect(_ route: DeviceNetworkRoute) async throws -> PassHTTP {
        try await prepare {
            try await route.connect(forTransfer: true, progress: { message in
                self.stage = .connecting(message)
            }, manual: { hotspot, notice in
                if let hotspot { self.stage = .join(hotspot, notice) }
                else { self.stage = nil }
            }, confirmSwitch: {
                try await self.confirmSwitch()
            })
        }
    }

    func prepare(_ connect: @escaping @MainActor () async throws -> PassHTTP) async throws -> PassHTTP {
        try Task.checkCancellation()
        guard attempt == nil else { throw PassIssue("正在连接通行证，请稍候。") }
        let task = Task { @MainActor in
            try Task.checkCancellation()
            let client = try await connect()
            try Task.checkCancellation()
            return client
        }
        attempt = task
        defer { attempt = nil; stage = nil }
        return try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
    }

    func confirmSwitch() async throws {
        stage = .confirmSwitch
        let deadline = ContinuousClock.now.advanced(by: .seconds(120))
        while case .confirmSwitch = stage {
            guard ContinuousClock.now < deadline else { throw PassIssue("等待确认超时，已保留原网络。") }
            try await Task.sleep(for: .milliseconds(100))
        }
        try Task.checkCancellation()
    }

    func allowSwitch() {
        guard case .confirmSwitch = stage else { return }
        stage = .connecting("正在开启通行证热点…")
    }

    func cancel() { attempt?.cancel() }
}

extension View {
    func transferNetworkOverlay() -> some View { modifier(TransferNetworkModifier()) }
}

private struct TransferNetworkModifier: ViewModifier {
    @EnvironmentObject private var network: PassNetwork

    func body(content: Content) -> some View {
        content.overlay { TransferNetworkOverlay(prompt: network.transfer) }
    }
}

private struct TransferNetworkOverlay: View {
    @ObservedObject var prompt: TransferNetworkPrompt
    @Environment(\.nextTheme) private var theme
    @State private var showProgress = false

    var body: some View {
        if let stage = prompt.stage {
            ZStack {
                if showProgress || needsInput(stage) {
                    Color.black.opacity(0.36).ignoresSafeArea()
                    ViewThatFits(in: .vertical) {
                        card(stage)
                        ScrollView { card(stage) }
                    }
                    .padding(20)
                    .accessibilityElement(children: .contain)
                    .accessibilityAddTraits(.isModal)
                    .accessibilityAction(.escape) { prompt.cancel() }
                }
            }
            .task {
                do { try await Task.sleep(for: .milliseconds(500)) } catch { return }
                showProgress = true
            }
            .onDisappear { showProgress = false }
        }
    }

    private func needsInput(_ stage: TransferNetworkPrompt.Stage) -> Bool {
        if case .connecting = stage { return false }
        return true
    }

    private func card(_ stage: TransferNetworkPrompt.Stage) -> some View {
        Panel {
            switch stage {
            case .connecting(let message):
                HStack(spacing: 12) {
                    ProgressView()
                    Text(message)
                }
            case .confirmSwitch:
                Text("切换到通行证热点？").font(theme.heading(18))
                Text("这会中断通行证当前的网络连接。").foregroundStyle(theme.muted)
                Button("切换并继续") { prompt.allowSwitch() }.buttonStyle(ActionStyle())
            case .join(let hotspot, let notice):
                HotspotJoinInstructions(hotspot: hotspot, notice: notice)
            }
            Button("取消") { prompt.cancel() }
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .frame(maxWidth: 430)
        .foregroundStyle(theme.ink)
        .font(theme.body())
        .tint(theme.accent)
    }
}
