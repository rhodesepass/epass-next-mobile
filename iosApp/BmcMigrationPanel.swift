import SwiftUI
import CryptoKit
import EPassShared

struct BmcMigrationPanel: View {
    let bundle: UpdateBundle?
    let board: UpdateBoard?
    let blocked: Bool
    @Binding var running: Bool
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @AppStorage("repository") private var source = PackageRepository.defaultURL
    @State private var prompt: Approval?
    @State private var inFlight = false
    @State private var progress = 0.0
    @State private var message = ""
    @State private var failure = false

    private struct Approval {
        let owner: String
        let board: UpdateBoard?
        let bundle: UpdateBundle?
        var resume: Bool { bundle == nil }
    }

    private var candidate: Approval? {
        guard let owner = link.peerID else { return nil }
        if BmcMigration.pending(owner: owner) { return Approval(owner: owner, board: nil, bundle: nil) }
        guard let board, let bundle, board.id == owner, bundle.needsMigration(board, source: source) else { return nil }
        return Approval(owner: owner, board: board, bundle: bundle)
    }

    var body: some View {
        if candidate != nil || inFlight || !message.isEmpty {
            Panel {
                SectionHeading("BMC 分区升级")
                if let candidate, !inFlight {
                    if candidate.resume {
                        Text("原通行证 \(candidate.owner) 有未完成的分区升级。将先核对设备布局、固件版本和上次提交记录。")
                    } else {
                        Text("安装 \(candidate.bundle?.version ?? "") 需要先升级 BMC 分区。将核验官方过渡固件，按需重启并自动重连原通行证。")
                    }
                    Text("改写分区表时断电可能导致无法启动。请接好外部电源，等待擦身记录同步完成，保持手机和通行证开机。")
                        .foregroundStyle(theme.danger)
                    Button(candidate.resume ? "继续系统更新" : "升级 BMC 分区并安装系统更新") { prompt = candidate }
                        .buttonStyle(ActionStyle())
                        .disabled(blocked || running || link.busy || link.operationActive)
                }
                if inFlight {
                    if progress > 0 { ProgressView(value: progress) }
                    else { ProgressView() }
                }
                if !message.isEmpty { Text(message).foregroundStyle(failure ? theme.danger : theme.muted) }
            }
            .onChange(of: link.peerID) { _ in if !inFlight { prompt = nil; message = "" } }
            .alert(prompt?.resume == true ? "继续系统更新？" : "升级 BMC 分区并安装系统更新？",
                   isPresented: Binding(get: { prompt != nil }, set: { if !$0 { prompt = nil } }), presenting: prompt) { choice in
                Button("取消", role: .cancel) {}
                Button(choice.resume ? "确认继续" : "确认升级 BMC 分区", role: .destructive) { start(choice) }
            } message: { choice in
                Text("通行证 \(choice.owner) 将重启多次。若上次请求结果未知，只有在原设备仍使用旧分区、已启动且没有待执行计划时才会重试。改写期间断电可能导致无法启动，恢复刷机会清空数据。请勿锁屏或退出管理器。")
            }
        }
    }

    private func start(_ approval: Approval) {
        guard link.peerID == approval.owner, !blocked, !running, !inFlight else { return }
        inFlight = true
        running = true
        failure = false
        message = "正在核对上次更新…"
        progress = 0
        Task {
            let wasDisabled = UIApplication.shared.isIdleTimerDisabled
            UIApplication.shared.isIdleTimerDisabled = true
            defer {
                UIApplication.shared.isIdleTimerDisabled = wasDisabled
                running = false
                inFlight = false
            }
            let run = BmcRun(link: link, store: BmcStore(owner: approval.owner)) { text, value in
                if inFlight { message = text; progress = value }
            }
            do {
                if let bundle = approval.bundle, let board = approval.board {
                    guard bundle.needsMigration(board, source: source) else { throw BmcMigration.source }
                    try await run.prepare(bundle, board: board)
                }
                try await run.perform(resume: approval.resume)
                message = "系统更新完成，已核对 BMC 和系统版本。请刷新设备信息。"
            } catch {
                failure = true
                message = error.localizedDescription
            }
        }
    }
}

@MainActor
private struct BmcRun {
    let link: DeviceLink
    let store: BmcStore
    let report: (String, Double) -> Void

    private func board() async throws -> UpdateBoard {
        guard link.peerID == store.owner else { throw BmcMigration.reconnect }
        guard try BootReceipt.load(for: store.owner) == nil else { throw BmcMigration.busy }
        let expected = try UpdateBoard(link.identity ?? [:])
        let actual = try await UpdateBoard(objectJSON(Data(link.command("device-info").utf8)))
        guard actual == expected, actual.id == store.owner, actual.platform == "srgncity" else { throw BmcMigration.reconnect }
        return actual
    }

    private func preflight() async throws {
        try await BmcMigration.conditions(ota: link.command("ota-status"), street: link.command("ble-pass-status"),
                                          charger: link.command("charger-status"))
    }

    func prepare(_ bundle: UpdateBundle, board expected: UpdateBoard) async throws {
        guard !store.active, let (release, bytes) = bundle.migrationSource,
              let finalVersion = bundle.bmcVersion else { throw BmcMigration.source }
        try await link.exclusive {
            guard try await board() == expected else { throw BmcMigration.reconnect }
            let catalog = try await PackageDevice(link: link, owner: store.owner).catalog()
            guard catalog.arch == bundle.arch, catalog.platform == bundle.platform else { throw BmcMigration.reconnect }
            if !expected.bridge { try await preflight() }
            report("正在核验官方过渡清单…", 0)
            let bridge: BmcBridge
            do { bridge = try await BmcBridge.fetch() } catch { throw BmcMigration.unavailable }
            guard bridge.accepts(expected) else { throw BmcMigration.unavailable }
            let record = BmcCheckpoint(owner: store.owner, arch: bundle.arch, sourceVersion: expected.version,
                                       bridgeVersion: bridge.version, finalVersion: finalVersion, releaseVersion: release.version,
                                       bridgeHash: bridge.asset.hash, targetHash: release.artifact.hash, rootfs: bundle.root)
            var transition: Data?
            if !expected.bridge {
                let data = try await bridge.asset.download { value in report("正在下载过渡固件…", Double(value) / 100) }
                try record.validateBridge(data)
                _ = try bridgeUpdate(data)
                transition = data
            }
            guard try await board() == expected else { throw BmcMigration.reconnect }
            report("正在保存已校验的升级包…", 0)
            let files = store, binary = transition
            try await Task.detached { try files.begin(record, target: bytes, transition: binary) }.value
        }
    }

    private func bridgeUpdate(_ bytes: Data) throws -> AppleUpdate {
        let update = AppleUpdate()
        try update.append(name: "bmc", payload: bytes, digest: Data(SHA256.hash(data: bytes)))
        return update
    }

    private func awaitMainSystem() async throws {
        report("正在等待通行证启动…", 0)
        let deadline = ContinuousClock.now.advanced(by: .seconds(45))
        while ContinuousClock.now < deadline {
            if try await BmcMigration.ready(link.command("power-status")) { return }
            try await Task.sleep(for: .milliseconds(750))
        }
        throw BmcMigration.wait
    }

    private func upload(_ checkpoint: BmcCheckpoint, board current: UpdateBoard, bridge: Bool) async throws {
        let files = store
        let update: AppleUpdate
        if bridge {
            report("正在核验过渡固件…", 0)
            update = try bridgeUpdate(files.bridgeData(checkpoint))
        } else {
            report("正在重新核验完整升级包…", 0)
            let bundle = try await Task.detached { try UpdateBundle(bytes: files.target(checkpoint)) }.value
            guard bundle.platform == current.platform, bundle.arch == checkpoint.arch, bundle.root == checkpoint.rootfs,
                  bundle.bmcLayout == 2, bundle.bmcVersion == checkpoint.finalVersion else { throw BmcMigration.reconnect }
            update = bundle.update
        }
        report("正在检查设备 Wi-Fi…", 0)
        try await link.withManagementNetwork { http in
            guard try await board() == current else { throw BmcMigration.reconnect }
            try await current.check(http)
            let window = try await objectJSON(http.request("GET", "capabilities"))["ota_fast_batch"] as? Int ?? 1
            try await preflight()
            let channel = UpdateChannel(link, board: current, hasBMC: true, window: window, notify: report) { receipt in
                var next = checkpoint
                next.phase = bridge ? .bridgeCommit : .finalCommit
                next.receipt = receipt
                try files.save(next)
            }
            report(bridge ? "正在安装过渡固件…" : "正在安装系统更新…", 0)
            try await update.run(channel: channel)
        }
    }

    private func verify(_ checkpoint: BmcCheckpoint) async throws {
        try await awaitMainSystem()
        report("正在核对系统版本…", 0)
        let device = PackageDevice(link: link, owner: store.owner)
        for _ in 0..<30 {
            guard link.peerID == store.owner else { throw BmcMigration.reconnect }
            if let catalog = try? await device.catalog(), catalog.arch == checkpoint.arch,
               checkpoint.matchesSystem(catalog.firmware) {
                let current = try await board()
                guard try checkpoint.next(current) == .verify else { throw BmcMigration.reconnect }
                try store.finish(checkpoint, firmware: catalog.firmware)
                return
            }
            try await Task.sleep(for: .seconds(1))
        }
        throw BmcMigration.wait
    }

    func perform(resume: Bool) async throws {
        var repeatedReboot = false
        for attempt in 0..<6 {
            var restarting = false
            do {
                try await link.exclusive {
                    let current = try await board()
                    let checkpoint = try store.state()
                    let step = try checkpoint.next(current)
                    switch step {
                    case .bridge, .install, .restart:
                        if step == .restart {
                            guard !repeatedReboot else { throw BmcMigration.reconnect }
                            repeatedReboot = true
                        } else {
                            try await upload(checkpoint, board: current, bridge: step == .bridge)
                        }
                        let committed = try store.state()
                        guard let receipt = committed.receipt, receipt.bmc, receipt.session > 0,
                              receipt.session <= 0xffff_ffff, receipt.sequence > 0, receipt.size > 0,
                              receipt.stage == (committed.phase == .bridgeCommit ? 3 : 2),
                              try await board() == current,
                              try await receipt.confirmed(link.command("ota-status")) else { throw BmcMigration.reconnect }
                        report("固件已提交，正在请求重启…", 0)
                        restarting = true
                        _ = try await link.command("ota-reboot")
                    case .migrate, .checkSwitch:
                        try await awaitMainSystem()
                        let files = store
                        try await Task.detached { _ = try files.target(checkpoint) }.value
                        try await preflight()
                        guard try await board() == current else { throw BmcMigration.reconnect }
                        var idle = false
                        if step == .checkSwitch {
                            guard try await BmcMigration.ready(link.command("power-status")) else { throw BmcMigration.reconnect }
                            idle = try await link.command("layout-status") == "idle"
                        }
                        var sent = try checkpoint.switching(current, manuallyConfirmed: resume && attempt == 0, idle: idle)
                        try Task.checkCancellation()
                        // Never repeat an ambiguous switch after reconnect without a fresh, explicit confirmation.
                        try store.save(sent)
                        report("正在升级 BMC 分区，请勿断电…", 0)
                        restarting = true
                        let answer = try await link.command("layout-migrate \(store.owner)")
                        if let refusal = BmcMigration.refusal(answer) {
                            restarting = false
                            sent.phase = answer == "unsupported" ? .unsupported : .prepared
                            try store.save(sent)
                            throw refusal
                        }
                    case .verify: try await verify(checkpoint)
                    }
                }
            } catch {
                if !restarting || Task.isCancelled { throw error }
            }
            if !restarting { return }
            report("正在重新连接原通行证…", 0)
            try await link.reconnectMigration(store.owner)
        }
        throw BmcMigration.reconnect
    }
}
