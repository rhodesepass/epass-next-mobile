import SwiftUI
import UniformTypeIdentifiers

struct AppsPage: View {
    var body: some View {
        NavigationStack {
            PackageBrowser(system: false)
                .toolbar(.hidden, for: .navigationBar)
        }
    }
}

struct SystemPackagesPage: View {
    var body: some View {
        PackageBrowser(system: true)
            .navigationTitle("系统组件").navigationBarTitleDisplayMode(.inline)
    }
}

struct PackageSourceSheet: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @AppStorage("repository") private var source = PackageRepository.defaultURL
    @State private var draft = ""
    @State private var error = ""
    @State private var checking = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("软件源").font(theme.heading(22))
                    Spacer()
                    Button("取消") { dismiss() }.frame(minHeight: 48)
                }
                SectionHeading("HTTPS 清单地址")
                TextField(PackageRepository.defaultURL, text: $draft, axis: .vertical)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .font(theme.number).lineLimit(2...6).padding(12).background(theme.inset)
                Text("应用与系统更新共用此地址。只使用你信任的软件源。")
                    .font(theme.body(13)).foregroundStyle(theme.muted)
                Button("恢复默认") { draft = PackageRepository.defaultURL; error = "" }.frame(minHeight: 48)
                if !error.isEmpty { Text(error).foregroundStyle(theme.danger) }
                Button(checking ? "正在验证…" : "验证并保存") {
                    let url = draft.trimmingCharacters(in: .whitespacesAndNewlines)
                    checking = true
                    error = ""
                    Task {
                        defer { checking = false }
                        do {
                            _ = try await PackageRepository.fetch(url)
                            source = url
                            dismiss()
                        } catch { self.error = error.localizedDescription }
                    }
                }.buttonStyle(ActionStyle())
            }.padding(20).disabled(checking)
        }
        .onAppear { draft = source }
        .interactiveDismissDisabled(checking)
        .background(theme.page.ignoresSafeArea()).foregroundStyle(theme.ink).font(theme.body()).tint(theme.accent)
    }
}

private struct EppkFile: FileDocument {
    static let type = UTType(importedAs: "cc.iccmc.epassnext.eppk", conformingTo: .data)
    static var readableContentTypes: [UTType] { [type] }
    let data: Data
    init(_ data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        guard let bytes = configuration.file.regularFileContents else { throw PassIssue("无法读取软件包。") }
        data = bytes
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}

private func openPackage(url: URL?, item: PackageItem?, release: PackageRelease?,
                         system: Bool, progress: @escaping @MainActor (Int) -> Void) async throws -> PackageAction {
    let data: Data
    if let url {
        guard url.isFileURL, url.pathExtension.lowercased() == "eppk" else { throw PassIssue("请选择 .eppk 软件包。") }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard values.isRegularFile == true, let size = values.fileSize, (1...(256 << 20)).contains(size) else {
            throw PassIssue("软件包为空或超过 256 MiB。")
        }
        // Run all checks and any subsequent upload against a private immutable copy.
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        guard let snapshot = try handle.read(upToCount: size + 1), snapshot.count == size else {
            throw PassIssue("读取时软件包发生变化。")
        }
        data = snapshot
    } else if let release { data = try await release.artifact.download(progress: progress) }
    else { throw PassIssue("找不到软件包。") }
    var info = try Eppk.parse(data)
    if let item, let release {
        guard item.scope == (system ? "system" : "app") else { throw PassIssue("软件包类型不符。") }
        try item.verify(info, release: release)
        if info.uuid == nil { info.name = release.name }
    }
    return PackageAction(system: system, info: info, data: data)
}

private struct PackageBrowser: View {
    let system: Bool
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @Environment(\.showPicker) private var showPicker
    @Environment(\.nextTheme) private var theme
    @Environment(\.activeTab) private var activeTab
    @AppStorage("repository") private var source = PackageRepository.defaultURL
    @ObservedObject private var jobs = PackageJobStore.shared
    @State private var journalError = ""
    @State private var missing: PackageJob?
    @State private var clearing: PackageJob?
    @State private var online = false
    @State private var reading = false
    @State private var importing = false
    @State private var exporting = false
    @State private var editingSource = false
    @State private var repository: PackageRepository?
    @State private var listing: PackageCatalog?
    @State private var catalogAttempted = false
    @State private var operation: PackageAction?
    @State private var pinnedOwner: String?
    @State private var selectedCard: PackageMount?
    @State private var currentOverride: String?
    @State private var loading = false
    @State private var busy = false
    @State private var progress: Double?
    @State private var notice = ""
    @State private var failure = ""
    @State private var confirming: PackageTarget?
    @State private var icons = [String: Data]()
    @State private var retry = 0

    private var catalog: PackageCatalog? { listing?.owner == link.peerID ? listing : nil }
    private var visible: Bool { activeTab == (system ? .device : .apps) }
    private var blocked: Bool { link.busy || link.operationActive || reading || busy }
    private var scope: String { system ? "system" : "app" }
    private var job: PackageJob? { link.peerID.flatMap { jobs.pending[$0] } }

    var body: some View {
        VStack(spacing: 0) {
            header
            if operation == nil { tabs }
            ScrollViewReader { scroll in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 14) {
                        Color.clear.frame(height: 0).id("top")
                        feedback
                        if let job, !busy { previous(job) }
                        if let operation {
                            review(operation)
                        } else if online { releases }
                        else { installed }
                    }
                    .padding(.horizontal, 20).padding(.bottom, 28)
                }
                .onChange(of: operation?.id) { _ in scroll.scrollTo("top", anchor: .top) }
                .onChange(of: online) { _ in scroll.scrollTo("top", anchor: .top) }
                .onChange(of: busy) { if $0 { scroll.scrollTo("top", anchor: .top) } }
            }
        }
        .font(theme.body()).foregroundStyle(theme.ink).background(theme.page.ignoresSafeArea()).tint(theme.accent)
        .navigationBarBackButtonHidden(system && busy)
        .sheet(isPresented: $editingSource) { PackageSourceSheet() }
        .fileImporter(isPresented: $importing, allowedContentTypes: [EppkFile.type, .data]) { result in
            do { open(url: try result.get()) } catch { failure = error.localizedDescription }
        }
        .fileExporter(isPresented: $exporting, document: operation?.data.map(EppkFile.init),
                      contentType: EppkFile.type, defaultFilename: operation?.info.map { $0.package + "-" + $0.version }) { result in
            if case .failure(let error) = result { failure = error.localizedDescription }
        }
        .receiveDocument(for: system ? .device : .apps) { url in
            if !system { open(url: url) }
        }
        .onAppear { readJournal(); loadIfReady() }
        .onChange(of: visible) { _ in loadIfReady() }
        .onChange(of: blocked) { _ in loadIfReady() }
        .onChange(of: link.peerID) { _ in
            listing = nil
            icons.removeAll()
            catalogAttempted = false
            confirming = nil
            missing = nil
            clearing = nil
            readJournal()
            loadIfReady()
        }
        .task(id: "\(source)-\(online && visible)-\(retry)") {
            guard visible && online else { return }
            if operation == nil { failure = "" }
            loading = true
            repository = nil
            do {
                let result = try await PackageRepository.fetch(source)
                try Task.checkCancellation()
                repository = result
            } catch { if !Task.isCancelled { failure = error.localizedDescription } }
            if !Task.isCancelled { loading = false }
        }
        .alert(confirmTitle, isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
               presenting: confirming) { target in
            Button("取消", role: .cancel) {}
            Button(actionLabel(target), role: target.downgrade || operation?.removal != nil ? .destructive : nil) {
                if let operation, target.actionID == operation.id { run(action: operation, target: target) }
            }
        } message: { target in
            Text(confirmationMessage(target))
        }
        .alert("清除本机任务记录？", isPresented: Binding(get: { clearing != nil }, set: { if !$0 { clearing = nil } }),
               presenting: clearing) { previous in
            Button("取消", role: .cancel) {}
            Button("已核对，清除记录", role: .destructive) {
                guard !blocked, previous == missing, job == previous, previous.owner == catalog?.owner else { return }
                do {
                    try jobs.finish(previous)
                    missing = nil
                    notice = "已清除本机记录。"
                } catch { failure = error.localizedDescription }
            }
        } message: { previous in
            Text("通行证 \(previous.owner) 找不到上次任务，无法确定操作是否已执行。请先核对安装列表。清除本机记录不会取消、重试或撤销设备上的操作。")
        }
    }

    private var header: some View {
        HStack {
            Text(operation == nil ? (system ? "软件包管理" : "应用管理") : "软件包安装程序")
                .font(theme.heading(system ? 20 : 26)).accessibilityAddTraits(.isHeader)
            Spacer()
            if operation == nil {
                Menu {
                    Button("读取已安装\(system ? "组件" : "应用")") { refresh() }.disabled(!link.connected)
                    Button("选择 .eppk \(system ? "系统" : "应用")包") { importing = true }
                    Button("软件源") { editingSource = true }
                } label: {
                    Image(systemName: "ellipsis").frame(width: 48, height: 48)
                }.disabled(blocked).accessibilityLabel("更多操作")
            } else {
                Button("关闭") { close() }.frame(minWidth: 48, minHeight: 48).disabled(busy)
            }
        }.padding(.horizontal, 20).padding(.top, 8)
    }

    private var tabs: some View {
        HStack(spacing: 0) {
            ForEach([false, true], id: \.self) { tab in
                let selected = tab == online
                Button {
                    online = tab
                    if !busy { failure = ""; notice = "" }
                } label: {
                    Text(tab ? "在线" : (system ? "系统包" : "应用包"))
                        .font(theme.body().weight(selected ? .bold : .regular))
                        .foregroundStyle(selected ? theme.accent : theme.muted)
                        .frame(maxWidth: .infinity, minHeight: 48)
                        .contentShape(Rectangle())
                        .overlay(alignment: .bottom) {
                            (selected ? theme.action : theme.rule).frame(height: selected ? 3 : 1)
                        }
                }
                .buttonStyle(.plain).disabled(busy).accessibilityAddTraits(selected ? .isSelected : [])
            }
        }.padding(.horizontal, 20)
    }

    @ViewBuilder private var feedback: some View {
        if !journalError.isEmpty {
            Text(journalError).foregroundStyle(theme.danger)
            Button("重新读取任务记录") { readJournal() }.disabled(blocked)
        }
        if !notice.isEmpty { Text(notice).foregroundStyle(theme.accent) }
        if reading || busy || (online && loading && operation == nil) {
            if let progress { ProgressView(value: progress) }
            else { ProgressView().frame(maxWidth: .infinity) }
        }
        if !failure.isEmpty { Text(failure).foregroundStyle(theme.danger) }
        if link.connected && catalog == nil && !blocked {
            Button("重新读取设备") { refresh() }.frame(minHeight: 48)
        }
    }

    private func previous(_ pending: PackageJob) -> some View {
        Panel {
            SectionHeading("上次任务")
            Text("\(pending.owner) · \(pending.removing ? "移除" : "安装")\(pending.system ? "系统组件" : "应用")")
            if missing == pending {
                Text("设备找不到上次任务，结果未知。请核对已安装列表后再清除本机记录。").foregroundStyle(theme.danger)
                if system == pending.system {
                    Button("清除本机任务记录") { clearing = pending }
                        .disabled(blocked || catalog == nil || online || operation != nil)
                } else {
                    Text(pending.system ? "请到「系统更新 → 管理预装组件与系统包」重新查询。" : "请到「应用」重新查询。")
                }
            }
            if network.client == nil { connectWifi }
            Button("查询上次任务") { run(resume: pending) }.buttonStyle(ActionStyle()).disabled(blocked)
        }
    }

    private var connectWifi: some View {
        Label("操作时会自动连接通行证 Wi-Fi。", systemImage: "wifi")
            .font(theme.body(14)).foregroundStyle(theme.muted)
    }

    @ViewBuilder private var installed: some View {
        if !link.connected {
            Panel {
                SectionHeading("设备连接")
                Text("请通过蓝牙连接通行证。").foregroundStyle(theme.muted)
                Button("选择蓝牙设备") { showPicker() }.buttonStyle(ActionStyle())
            }
        }
        Button { importing = true } label: {
            Label("选择 .eppk \(system ? "系统" : "应用")包", systemImage: "doc.badge.plus").frame(minHeight: 48)
        }.disabled(blocked)
        if let catalog {
            let rows = catalog.rows.filter { $0.scope == scope }
            if system {
                Panel {
                    SectionHeading("设备详情")
                    Text("\(catalog.platform) · \(catalog.arch) · ABI \(catalog.abi)").font(theme.number)
                    ForEach(["bmc_version", "linux", "srgnboot_version", "rootfs"], id: \.self) { key in
                        if let value = catalog.firmware[key] as? String {
                            Text("\(key)  \(value)").font(theme.body(13)).foregroundStyle(theme.muted)
                        }
                    }
                }
            }
            SectionHeading((system ? "已安装组件" : "已安装应用") + " · \(rows.count)")
            if rows.isEmpty { Text(system ? "暂无系统包" : "尚未安装应用").foregroundStyle(theme.muted) }
            ForEach(rows.indices, id: \.self) { index in
                let row = rows[index]
                theme.rule.frame(height: 1)
                HStack(spacing: 12) {
                    PackageIconView(bytes: icons[row.key])
                    VStack(alignment: .leading, spacing: 5) {
                        Text(row.name).font(theme.heading())
                        Text(row.version).font(theme.number)
                        if !row.description.isEmpty { Text(row.description).font(theme.body(13)).foregroundStyle(theme.muted) }
                        Text("\(row.storage) · \(row.state)").font(theme.body(13)).foregroundStyle(theme.data)
                    }
                    Spacer(minLength: 0)
                    if ["nand", "sd"].contains(row.source) {
                        Button("移除", role: .destructive) {
                            select(PackageAction(removing: row))
                            selectedCard = row.source == "sd" ? catalog.card : nil
                        }.frame(minWidth: 48, minHeight: 48)
                        .disabled(blocked || job != nil || !journalError.isEmpty || (row.source == "sd" && catalog.card == nil))
                    }
                }
            }
        }
    }

    @ViewBuilder private var releases: some View {
        HStack {
            Text(repository?.channel ?? "软件源").font(theme.heading())
            Spacer()
            Button("软件源") { editingSource = true }.frame(minHeight: 48)
            Button { retry += 1 } label: { Image(systemName: "arrow.clockwise").frame(width: 48, height: 48) }
                .accessibilityLabel("刷新软件源")
        }.disabled(loading || busy)
        if let repository {
            let items = repository.packages.filter { $0.scope == scope }
            if items.isEmpty { Text("此软件源暂无\(system ? "系统组件" : "应用")。") }
            ForEach(items) { item in
                PackageReleaseRow(item: item, catalog: catalog) { release in
                    open(item: item, release: release)
                }
                .id("\(source)/\(item.id)/\(catalog?.owner ?? "")")
                .disabled(busy)
            }
        }
    }

    @ViewBuilder private func review(_ action: PackageAction) -> some View {
        Panel {
            HStack(spacing: 12) {
                PackageIconView(bytes: action.info?.icon ?? action.removal.flatMap { icons[$0.key] }, embedded: true)
                VStack(alignment: .leading, spacing: 4) {
                    Text(action.title).font(theme.heading(20))
                    Text("版本 \(action.version)").font(theme.number)
                }
            }
            if let item = action.info {
                Text(item.description).foregroundStyle(theme.muted)
                Text(item.package).font(theme.number)
                Text(item.compatibility.label).font(theme.body(13)).foregroundStyle(theme.muted)
                if let data = action.data {
                    Button { exporting = true } label: {
                        Label("导出软件包 · \(ByteCountFormatter.string(fromByteCount: Int64(data.count), countStyle: .file))",
                              systemImage: "square.and.arrow.up")
                    }.frame(minHeight: 48).disabled(busy)
                }
            } else if let row = action.removal {
                Text("\(row.storage) · \(row.state)")
            }
        }
        if !busy && job == nil && journalError.isEmpty {
            if !link.connected {
                Button("选择蓝牙设备") { showPicker() }.buttonStyle(ActionStyle())
            } else if let catalog {
                if pinnedOwner != nil && pinnedOwner != catalog.owner {
                    Text("设备已改变，请回到列表重新选择。").foregroundStyle(theme.danger)
                } else {
                    if !system && action.info?.sd == true && catalog.card != nil {
                        Picker("安装位置", selection: Binding(get: { selectedCard != nil }, set: {
                            selectedCard = $0 ? catalog.card : nil
                            currentOverride = nil
                        })) {
                            Text("系统盘").tag(false)
                            Text("SD 卡").tag(true)
                        }.pickerStyle(.segmented)
                    }
                    let result = Result { try action.target(catalog, card: selectedCard, override: currentOverride) }
                    switch result {
                    case .success(let target):
                        if network.client == nil { connectWifi }
                        Text(confirmationMessage(target)).font(theme.body(14))
                            .foregroundStyle(target.downgrade || action.removal != nil ? theme.danger : theme.muted)
                        Button(actionLabel(target)) { confirming = target }
                            .buttonStyle(ActionStyle()).disabled(blocked)
                    case .failure(let error): Text(error.localizedDescription).foregroundStyle(theme.danger)
                    }
                }
            }
        }
    }

    private var confirmTitle: String {
        guard let target = confirming else { return "确认操作" }
        return "\(actionLabel(target))「\(operation?.title ?? "")」？"
    }

    private func actionLabel(_ target: PackageTarget) -> String {
        if operation?.removal != nil { return "移除" }
        if target.downgrade { return "确认降级" }
        guard let current = target.current else { return "安装" }
        return current == operation?.version ? "重新安装" : "更新"
    }

    private func confirmationMessage(_ target: PackageTarget) -> String {
        let location = target.card == nil ? "系统盘" : "SD 卡"
        let prefix = "通行证 \(target.owner) · \(location)\n"
        if operation?.removal != nil {
            return prefix + (system ? "移除此更新并恢复内置版本。" : "从通行证移除此应用。")
        }
        let change = (target.current.map { $0 + " → " } ?? "") + (operation?.version ?? "")
        return prefix + change + (target.downgrade ? "\n旧版可能无法读取新版保存的数据。" : "") +
            (system ? "\n更新时连接可能短暂中断。" : "")
    }

    private func readJournal() {
        journalError = ""
        guard let owner = link.peerID else { return }
        do { try jobs.load(owner) }
        catch { journalError = "无法读取上次软件包任务，请检查本机存储。\(error.localizedDescription)" }
    }

    private func loadIfReady() {
        if visible && !catalogAttempted && link.connected && !blocked { refresh() }
    }

    private func refresh() {
        guard !blocked, let owner = link.peerID else { return }
        catalogAttempted = true
        reading = true
        failure = ""
        listing = nil
        icons = [:]
        Task {
            defer { reading = false }
            do {
                let device = PackageDevice(link: link, owner: owner)
                let snapshot = try await link.exclusive { try await device.catalog() }
                listing = snapshot
                reading = false
                for row in snapshot.rows where row.scope == scope {
                    guard visible, link.peerID == owner, !online, !blocked, operation == nil else { break }
                    if let data = await device.icon(row) { icons[row.key] = data }
                }
            } catch { failure = error.localizedDescription }
        }
    }

    private func open(url: URL? = nil, item: PackageItem? = nil, release: PackageRelease? = nil) {
        guard !busy else { return }
        confirming = nil
        busy = true
        notice = "正在打开软件包…"
        failure = ""
        Task {
            defer { busy = false; progress = nil; notice = "" }
            do {
                let action = try await openPackage(url: url, item: item, release: release, system: system) { percent in
                    progress = Double(percent) / 100
                    notice = "正在下载… \(percent)%"
                }
                select(action)
            } catch { failure = error.localizedDescription }
        }
    }

    private func select(_ action: PackageAction) {
        operation = action
        pinnedOwner = link.peerID
        selectedCard = nil
        currentOverride = nil
        failure = ""
        notice = ""
    }

    private func close() {
        operation = nil
        selectedCard = nil
        currentOverride = nil
        confirming = nil
        failure = ""
        notice = ""
    }

    private func run(action: PackageAction? = nil, target: PackageTarget? = nil, resume: PackageJob? = nil) {
        guard !blocked, let owner = link.peerID, owner == (target?.owner ?? resume?.owner) else { return }
        missing = nil
        busy = true
        failure = ""
        notice = "正在核对设备…"
        Task {
            defer { busy = false; progress = nil }
            do {
                let message = try await link.exclusive {
                    // Package jobs always require a verified Wi-Fi session, including small files.
                    try await link.withManagementNetwork { _ in
                        let device = PackageDevice(link: link, owner: owner)
                        let submitted: PackageJob
                        if let resume { submitted = resume }
                        else {
                            guard let catalog, let target, let action, operation?.id == action.id,
                                  try action.target(catalog, card: selectedCard, override: currentOverride) == target else {
                                throw PassIssue("请刷新后重新选择。")
                            }
                            let expected = try action.target(catalog, card: target.card)
                            submitted = try await device.submit(action, target: target, expected: expected) { text, percent in
                                notice = text
                                progress = percent
                            }
                        }
                        return try await device.poll(submitted)
                    }
                }
                listing = nil
                catalogAttempted = false
                operation = nil
                notice = message
            } catch let lost as PackageJobMissing {
                notice = ""
                guard lost.job == job, link.peerID == owner else { return }
                missing = lost.job
                operation = nil
                online = false
                listing = nil
                catalogAttempted = false
            } catch let warning as PackageDowngrade {
                notice = ""
                if let info = action?.info, info.package == warning.package, info.version == warning.version,
                   packageOrder(info.version, warning.current) < 0, owner == link.peerID {
                    currentOverride = warning.current
                    pinnedOwner = owner
                    failure = "设备要求确认降级，请核对版本。"
                } else { failure = "设备版本已改变，请刷新后重试。"; listing = nil }
            } catch {
                notice = ""
                failure = error.localizedDescription
                if target?.card != nil || job != nil || resume != nil { listing = nil }
            }
        }
    }
}

private struct PackageReleaseRow: View {
    @Environment(\.nextTheme) private var theme
    let item: PackageItem
    let catalog: PackageCatalog?
    let open: (PackageRelease) -> Void
    @State private var chosen: String?
    @State private var icon: Data?

    private var release: PackageRelease {
        if let chosen, let choice = item.releases.first(where: { $0.id == chosen }) { return choice }
        return item.releases.first { catalog?.mismatch($0.compatibility) == nil } ?? item.releases[0]
    }

    var body: some View {
        Panel {
            HStack(spacing: 12) {
                PackageIconView(bytes: icon)
                VStack(alignment: .leading, spacing: 4) {
                    Text(release.name).font(theme.heading())
                    Text(release.version).font(theme.number)
                }
                Spacer()
                if item.releases.count > 1 {
                    Menu("历史版本") {
                        ForEach(item.releases) { version in
                            Button("\(version.version) · \(version.compatibility.label)") { chosen = version.id }
                        }
                    }.frame(minHeight: 48)
                }
            }
            if !release.description.isEmpty { Text(release.description).font(theme.body(14)) }
            Text(release.compatibility.label).font(theme.body(13)).foregroundStyle(theme.muted)
            if let installed = catalog?.rows.first(where: { $0.id == item.id && $0.selected }) {
                Text("当前版本 \(installed.version)").foregroundStyle(theme.data)
            }
            if let mismatch = catalog?.mismatch(release.compatibility) { Text(mismatch).foregroundStyle(theme.danger) }
            else {
                let size = ByteCountFormatter.string(fromByteCount: Int64(release.artifact.bytes), countStyle: .file)
                Button("下载软件包 · \(size)") { open(release) }.frame(minHeight: 48)
            }
        }
        .task(id: release.id) {
            icon = nil
            guard let asset = release.icon else { return }
            let data = try? await asset.download()
            if !Task.isCancelled { icon = data }
        }
    }
}

private struct PackageIconView: View {
    let bytes: Data?
    var embedded = false
    var body: some View {
        Group {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fit)
            } else { Image(systemName: "square.grid.3x3.fill").font(.title2) }
        }.frame(width: 48, height: 48).accessibilityHidden(true)
    }

    private var image: UIImage? {
        guard let bytes, let source = CGImageSourceCreateWithData(bytes as CFData, nil),
              let type = CGImageSourceGetType(source) as String?, ["public.jpeg", "public.png"].contains(type),
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = info[kCGImagePropertyPixelWidth] as? Int, let h = info[kCGImagePropertyPixelHeight] as? Int,
              min(w,h) > 0, max(w,h) <= (embedded ? 4096 : 128),
              let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceThumbnailMaxPixelSize: 192, kCGImageSourceCreateThumbnailFromImageAlways: true
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: thumbnail)
    }
}
