import SwiftUI
import EPassShared
import UniformTypeIdentifiers

struct UpdatesPage: View {
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @Environment(\.nextTheme) private var theme
    @AppStorage("repository") private var source = PackageRepository.defaultURL
    @StateObject private var job = DeviceJob()
    @State private var options = [PackageRelease]()
    @State private var catalog: PackageCatalog?
    @State private var bundle: UpdateBundle?
    @State private var board: UpdateBoard?
    @State private var progress = 0.0
    @State private var history = false
    @State private var importing = false
    @State private var editingSource = false
    @State private var confirm = false
    @State private var reboot = false
    @State private var rescueTarget: RecoveryTarget?
    @State private var rescue: RecoveryImage?
    @State private var chooseTarget = RecoveryTarget.bmc
    @State private var preferWifi = true
    @State private var receiptError = false
    @Environment(\.activeTab) private var tab
    @State private var visible = false
    @State private var reloadPending = false
    private var canRefresh: Bool {
        visible && tab == .device && !blocked && !link.operationActive && !link.busy
    }
    private var committing: Bool { link.updatingFirmware }
    private var blocked: Bool { job.busy || committing }
    private var waiting: Bool { pending != nil || receiptError }
    private var migrationPending: Bool { link.peerID.map { BmcMigration.pending(owner: $0) } ?? false }
    @State private var pending: BootReceipt?
    @State private var currentStatus = ""

    private var compatible: [PackageRelease] {
        options.filter { catalog?.mismatch($0.compatibility) == nil }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                JobStatus(job: job)
                if job.busy && progress > 0 { ProgressView(value: progress) }
                if !link.connected && !committing { DevicePrompt(message: "连接通行证后核对平台、分区及系统版本。") }
                if let info = link.identity {
                    Panel {
                        SectionHeading("当前系统")
                        Text(info["model"] as? String ?? "ePass Next").font(theme.heading(18))
                        Text("BMC · \(info["bmc_version"] as? String ?? "—")").font(theme.number)
                        if let catalog {
                            Text("\(catalog.platform) · \(catalog.arch) · ABI \(catalog.abi)")
                            if let root = catalog.firmware["rootfs"] as? String {
                                Text("RootFS · " + root.prefix(12)).font(theme.number)
                            }
                        }
                        NavigationLink(network.client == nil ? "无线网络" : "Wi-Fi 已验证") { NetworkPage() }
                        Button("核对设备状态", action: status)
                        if !currentStatus.isEmpty { Text(currentStatus).font(theme.number).textSelection(.enabled) }
                        if pending != nil {
                            Button("核对并启动新固件") { reboot = true }.buttonStyle(ActionStyle())
                        }
                    }.disabled(blocked)
                }
                BmcMigrationPanel(bundle: bundle, board: board, blocked: job.busy || waiting,
                                  running: $link.updatingFirmware)
                Panel {
                    SectionHeading("系统固件")
                    if let latest = compatible.first {
                        HStack {
                            Text(latest.version).font(theme.heading(18))
                            Spacer()
                            Text(size(latest)).font(theme.body(13))
                        }
                        if let catalog, catalog.firmware["rootfs"] as? String == latest.raw["rootfs"] as? String {
                            Text("当前系统与最新发布包的 RootFS 相同。").foregroundStyle(theme.muted)
                        }
                        Button("下载并检查更新包") { prepare(release: latest) }.buttonStyle(ActionStyle())
                        DisclosureGroup("历史版本", isExpanded: $history) {
                            ForEach(compatible) { item in
                                Button("\(item.version) · \(size(item))") { prepare(release: item) }
                                    .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
                            }
                        }
                    } else {
                        Button("检查更新", action: refresh).buttonStyle(ActionStyle())
                    }
                    Button("打开本地系统 ZIP") { rescueTarget = nil; importing = true }.frame(minHeight: 44)
                    Button("软件源") { editingSource = true }.frame(minHeight: 44)
                }.disabled(blocked)
                if let bundle {
                    Panel {
                        SectionHeading("已校验的更新包")
                        Text("\(bundle.version) · \(bundle.platform) · \(bundle.arch)").font(theme.heading())
                        Text(bundle.targets.joined(separator: " · ")).font(theme.number)
                        if let version = bundle.bmcVersion { Text("BMC · " + version) }
                        DisclosureGroup("内置组件（\(bundle.components.count)）") {
                            ForEach(bundle.components.indices, id: \.self) { i in
                                Text(bundle.components[i]).frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 5)
                            }
                        }
                        if let board {
                            if !bundle.needsMigration(board, source: source) {
                                installControls(board)
                            }
                        } else { Text("请连接设备后重新选择更新包，核对兼容性。") }
                    }.disabled(blocked)
                }
                if link.connected && !migrationPending {
                    rescuePanel.disabled(blocked || waiting)
                }
                Panel {
                    SectionHeading("系统组件")
                    NavigationLink("管理预装组件与系统包") { SystemPackagesPage() }
                }.disabled(blocked)
            }.padding(20)
        }
        .navigationBarBackButtonHidden(committing)
        .toolbar { Button("刷新", action: refresh).disabled(blocked) }
        .sheet(isPresented: $editingSource) { PackageSourceSheet() }
        .fileImporter(isPresented: $importing, allowedContentTypes: rescueTarget == nil ? [.zip] : [.data]) { value in
            do {
                let file = try value.get()
                if let rescueTarget { prepareRecovery(rescueTarget, file: file) }
                else { prepare(file: file) }
            } catch CocoaError.userCancelled { return }
            catch { job.failure = true; job.message = error.localizedDescription }
        }
        .onChange(of: source) { _ in options = []; bundle = nil; board = nil; refresh() }
        .onChange(of: canRefresh) { ready in
            if ready && reloadPending { refresh() }
        }
        .onChange(of: link.peerID) { _ in
            confirm = false; reboot = false
            guard !committing else { reloadPending = true; return }
            rescue = nil; bundle = nil; catalog = nil; board = nil; currentStatus = ""
            refresh()
        }
        .onAppear { visible = true; if options.isEmpty || reloadPending { refresh() } }
        .onDisappear { visible = false }
        .alert("确认安装系统更新？", isPresented: $confirm) {
            Button("取消", role: .cancel) {}
            Button("安装", role: .destructive, action: install)
        } message: {
            Text("将向 \(board?.id ?? "") 写入 \(rescue?.target.title ?? bundle?.version ?? "")，可能覆盖或降级现有系统。请保持外部供电，不要锁屏或退出管理器。")
        }
        .alert("启动已提交的固件？", isPresented: $reboot) {
            Button("取消", role: .cancel) {}
            Button("确认重启", role: .destructive, action: boot)
        }
    }

    private var rescuePanel: some View {
        Panel {
            DisclosureGroup("单镜像救援") {
                VStack(alignment: .leading, spacing: 12) {
                    Text("仅在需要单独修复分区时使用。单镜像无法通过整包清单验证平台和来源，请先核对文件摘要。")
                        .font(theme.body(14)).foregroundStyle(theme.danger)
                    Picker("升级目标", selection: $chooseTarget) {
                        ForEach(RecoveryTarget.allCases) { Text($0.title).tag($0) }
                    }.onChange(of: chooseTarget) { _ in rescue = nil }
                    Button("选择镜像文件") { rescueTarget = chooseTarget; importing = true }
                        .frame(minHeight: 44)
                    if let rescue, let board, rescue.target == chooseTarget {
                        Text(rescue.filename).font(theme.heading())
                        Text("SHA-256\n" + rescue.hash).font(theme.number).textSelection(.enabled)
                        installControls(board)
                    }
                }
                .padding(.top, 10)
            }
        }
    }

    @ViewBuilder private func installControls(_ info: UpdateBoard) -> some View {
        if network.client != nil { Toggle("使用已验证的 Wi-Fi", isOn: $preferWifi) }
        Text(preferWifi && network.client != nil ? "通过 Wi-Fi 传输，请保持供电和连接。" : "通过蓝牙传输，耗时较长。建议先连接并验证 Wi-Fi。")
            .font(theme.body(14))
        Button(rescue == nil ? "安装系统更新" : "写入单镜像") { confirm = true }.buttonStyle(ActionStyle())
            .disabled(waiting || !link.connected || info.id != link.peerID || migrationPending)
    }

    private func prepareRecovery(_ target: RecoveryTarget, file: URL) {
        guard let owner = link.peerID else { return }
        job.perform {
            rescue = nil; board = nil; bundle = nil; progress = 0
            job.message = "正在校验镜像文件…"
            let image = try await Task.detached(priority: .userInitiated) { try RecoveryImage(target, file: file) }.value
            guard owner == link.peerID, !BmcMigration.pending(owner: owner) else { throw PassIssue("设备或分区状态已改变") }
            let info = try UpdateBoard(link.identity ?? [:])
            guard !info.bridge, image.layout == nil || image.layout == max(1, info.layout) else {
                throw PassIssue("分区不兼容，请选择官方系统整包")
            }
            board = info; rescue = image
            job.message = "镜像格式检查通过，请核对目标和摘要"
        }
    }

    private func size(_ item: PackageRelease) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(item.artifact.bytes), countStyle: .file)
    }

    private func status() {
        guard let owner = link.peerID else { return }
        job.perform {
            try await link.exclusive {
                currentStatus = try await link.command("ota-status")
                if let receipt = try BootReceipt.load(for: owner) {
                    if try receipt.cleared(currentStatus) {
                        try BootReceipt.clear(for: owner)
                        pending = nil
                        job.message = "通行证已重启，请刷新版本信息"
                    } else if try receipt.confirmed(currentStatus) {
                        pending = receipt
                        job.message = "已确认上次固件提交"
                    } else { throw PassIssue("上次提交状态未确认，请重连核对，勿重复写入") }
                }
            }
        }
    }

    private func refresh() {
        guard canRefresh else { reloadPending = true; return }
        reloadPending = false
        pending = nil; receiptError = false; catalog = nil; options = []
        let selected = source
        job.perform {
            guard visible && tab == .device else { reloadPending = true; return }
            progress = 0
            var errors = [String]()
            if let id = link.peerID {
                do { pending = try BootReceipt.load(for: id) }
                catch { receiptError = true; errors.append("无法读取上次提交回执，请检查本机存储。") }
                do { catalog = try await link.exclusive { try await PackageDevice(link: link, owner: id).catalog() } }
                catch { errors.append(error.localizedDescription) }
            }
            do {
                let available = try await PackageRepository.fetch(selected).firmware
                guard selected == source else { return }
                options = available
                if compatible.isEmpty { errors.append("未找到兼容的系统版本") }
            } catch { errors.append(error.localizedDescription) }
            if !errors.isEmpty { throw PassIssue(errors.joined(separator: "\n")) }
        }
    }

    private func prepare(release: PackageRelease? = nil, file: URL? = nil) {
        let owner = link.peerID
        let selected = source
        job.perform {
            rescue = nil; bundle = nil; board = nil; progress = 0
            let data: Data
            if let release {
                job.message = "正在下载 \(release.version)"
                data = try await release.artifact.download { progress = Double($0) / 100 }
            } else if let file {
                data = try await Task.detached(priority: .userInitiated) {
                    try readFirmwareFile(file, limit: 256 << 20)
                }.value
            } else { return }
            job.message = "核对固件镜像与组件清单…"
            let package = try await Task.detached(priority: .userInitiated) {
                try UpdateBundle(bytes: data, release: release)
            }.value
            guard owner == link.peerID, selected == source else { throw PassIssue("设备已切换，请重新选择") }
            bundle = package
            if let owner {
                try await link.exclusive {
                    let current = try await PackageDevice(link: link, owner: owner).catalog()
                    catalog = current
                    let info = try UpdateBoard(link.identity ?? [:])
                    guard current.platform == package.platform, current.arch == package.arch,
                          current.platform == info.platform else { throw PassIssue("目标平台或架构不匹配") }
                    guard (!info.bridge && (package.bmcLayout == nil || package.bmcLayout == max(1, info.layout)))
                            || package.needsMigration(info, source: source) else {
                        throw PassIssue("BMC 分区不兼容，不能直接写入此更新包。")
                    }
                    board = info
                }
            }
            job.message = "更新包已通过完整性校验"
        }
    }

    private func install() {
        guard let board, let update = rescue?.update ?? bundle?.update, link.peerID == board.id,
              !blocked, !board.bridge, !waiting, !migrationPending else { return }
        let layout = rescue?.layout ?? bundle?.bmcLayout
        guard layout == nil || layout == max(1, board.layout) else { return }
        let wifi = preferWifi ? network.client : nil
        job.perform {
            link.updatingFirmware = true
            let old = UIApplication.shared.isIdleTimerDisabled
            UIApplication.shared.isIdleTimerDisabled = true
            defer {
                link.updatingFirmware = false
                UIApplication.shared.isIdleTimerDisabled = old
                do { pending = try BootReceipt.load(for: board.id) }
                catch { receiptError = true; job.message = "请检查本机存储并核对设备提交状态"; job.failure = true }
            }
            try await link.exclusive {
                let actual = try await UpdateBoard(objectJSON(Data(link.command("device-info").utf8)))
                guard actual == board, !migrationPending, try BootReceipt.load(for: board.id) == nil else { throw PassIssue("设备或固件状态已改变") }
                var window = 1
                if let http = wifi {
                    try await http.verify()
                    if layout != nil { try await board.check(http) }
                    window = try await objectJSON(http.request("GET", "capabilities"))["ota_fast_batch"] as? Int ?? 1
                }
                let channel = UpdateChannel(link, board: board, hasBMC: layout != nil, window: window, useWifi: wifi != nil) { message, fraction in
                    if committing { job.message = message; progress = fraction }
                } checkpoint: { receipt in
                    try receipt.save(for: board.id)
                }
                do { try await update.run(channel: channel) }
                catch { throw PassIssue("更新中断，请先核对设备状态。\(error.localizedDescription)") }
                job.message = "设备已提交固件，请核对并启动新固件。"
            }
        }
    }

    private func boot() {
        guard let owner = link.peerID, let receipt = pending, !migrationPending else { return }
        job.perform {
            try await link.exclusive {
                let response = try await link.command("ota-status")
                guard try BootReceipt.load(for: owner) == receipt, try receipt.confirmed(response) else { throw PassIssue("未能确认本次提交，请核对设备状态") }
                _ = try await link.command(receipt.bmc ? "ota-reboot" : "boot")
                try BootReceipt.clear(for: owner)
                pending = nil
                bundle = nil; rescue = nil
                job.message = "已请求重启，请在通行证启动后重连并核对版本。"
            }
        }
    }
}
