import SwiftUI
import UniformTypeIdentifiers
import AVKit

private enum MaterialTab: String, CaseIterable { case local = "本机", device = "通行证", online = "在线" }

private enum MaterialSheet: Identifiable {
    case preview(MaterialItem), share([URL])
    var id: String {
        switch self {
        case .preview(let item): return item.id
        case .share: return "share"
        }
    }
}

struct MaterialsPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.showPicker) private var showPicker
    @Environment(\.activeTab) private var activeTab
    @Environment(\.nextTheme) private var theme
    @State private var tab = MaterialTab.local
    @State private var local = [MaterialItem]()
    @State private var remote = [MaterialItem]()
    @State private var online = [MaterialItem]()
    @State private var filter = ""
    @State private var keyword = ""
    @State private var selecting = false
    @State private var selection = Set<String>()
    @State private var sheet: MaterialSheet?
    @State private var editing = false
    @State private var importing = false
    @State private var deleting = [MaterialItem]()
    @State private var uploading = [MaterialItem]()
    @State private var working: Task<Void, Never>?
    @State private var message = ""
    @State private var error = false
    @State private var progress: Double?
    @State private var coverRevision = 0
    @State private var exported = [URL]()
    @State private var afterDismiss: (() -> Void)?
    @State private var operationID = UUID()
    @State private var catalogPending = false
    @State private var readingCatalog = false

    private var installed: Set<String> { Set(local.map(\.uuid)) }
    private var source: [MaterialItem] { tab == .device ? remote : local }
    private var selected: [MaterialItem] { source.filter { selection.contains($0.id) } }
    private var busy: Bool { working != nil }
    private var readyForCatalog: Bool {
        catalogPending && activeTab == .materials && tab == .device && link.connected
            && !busy && !link.busy && !link.operationActive
    }
    private var filtered: [MaterialItem] {
        let words = keyword.lowercased().split(whereSeparator: \.isWhitespace)
        return online.filter { item in
            (filter.isEmpty || item.tags.contains(filter)) && words.allSatisfy { item.search.contains($0) }
        }
    }

    var body: some View {
        Group {
            if editing {
                MaterialEditor(onBack: { editing = false }) { item in
                    local.removeAll { $0.id == item.id }
                    local.insert(item, at: 0)
                    message = "已保存 \(item.name)"
                    error = false
                    editing = false
                }
            } else {
                materials
            }
        }
        .receiveDocument(for: .materials) { url in
            if busy || sheet != nil || editing { message = "请先完成当前操作，再从「导入」选择 ZIP。"; error = true }
            else { tab = .local; load([url]) }
        }
    }

    private var materials: some View {
        VStack(spacing: 0) {
            header
            if tab == .online { search }
            if !message.isEmpty { status }
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    switch tab {
                    case .online: grid
                    case .device where !link.connected:
                        Panel {
                            SectionHeading("设备连接")
                            Text("连接通行证后，可查看设备上的素材。").foregroundStyle(theme.muted)
                            Button("选择蓝牙设备", action: showPicker).buttonStyle(ActionStyle())
                        }
                    default:
                        if selecting { controls }
                        library
                    }
                }
                .padding(.horizontal, 20).padding(.vertical, 16)
            }
            .scrollDismissesKeyboard(.immediately)
            .id(tab)
        }
        .sheet(item: $sheet, onDismiss: {
            for url in exported { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
            exported = []
            let action = afterDismiss
            afterDismiss = nil
            action?()
        }) { value in
            switch value {
            case .preview(let item): preview(item)
            case .share(let urls): MaterialShare(urls: urls)
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.zip], allowsMultipleSelection: true) { result in
            switch result {
            case .success(let urls): load(urls)
            case .failure(let issue): fail(issue)
            }
        }
        .confirmationDialog("删除所选素材？", isPresented: Binding(get: { !deleting.isEmpty }, set: { if !$0 { deleting = [] } }), titleVisibility: .visible) {
            Button("删除 \(deleting.count) 套素材", role: .destructive) { remove(deleting) }
        } message: {
            Text("将从\(tab.rawValue)永久删除 \(deleting.map(\.name).joined(separator: "、"))。")
        }
        .confirmationDialog("发送到通行证", isPresented: Binding(get: { !uploading.isEmpty }, set: { if !$0 { uploading = [] } }), titleVisibility: .visible) {
            Button("系统盘") { send(uploading, disk: "nand") }
            Button("数据盘（SD 卡）") { send(uploading, disk: "sd") }
        } message: {
            Text("共 \(uploading.count) 套。选择目标盘后会自动连接通行证 Wi-Fi。")
        }
        .task(id: activeTab) {
            guard activeTab == .materials, !busy || readingCatalog else { return }
            let wasOnDevice = tab == .device && link.connected
            await reloadLocal()
            guard !Task.isCancelled, activeTab == .materials, wasOnDevice, tab == .device,
                  link.connected, !busy || working?.isCancelled == true else { return }
            catalogPending = true
        }
        .onChange(of: activeTab) { tab in
            if tab != .materials { stopCatalogRead() }
        }
        .onChange(of: tab) { option in
            if option != .device { stopCatalogRead() }
        }
        .onChange(of: readyForCatalog) { ready in if ready { readCatalog() } }
        .onChange(of: link.peerID) { peer in
            stopCatalogRead()
            remote = []
            if tab == .device {
                endSelection()
                if peer != nil && activeTab == .materials { catalogPending = true }
            }
        }
    }

    private var header: some View {
        VStack(spacing: 8) {
            HStack(spacing: 14) {
                Text("素材管理").font(theme.heading(26)).accessibilityAddTraits(.isHeader)
                Spacer()
                if selecting {
                    Button("完成", action: endSelection)
                } else {
                    if tab == .local {
                        Button("导入") { importing = true }
                        Button("新建") { editing = true }.font(theme.heading())
                    }
                    if tab != .online && !source.isEmpty {
                        Button("管理") { selecting = true }.disabled(catalogPending)
                    }
                    if tab != .local {
                        Button(action: refresh) { Image(systemName: "arrow.clockwise").frame(width: 36, height: 44) }
                            .accessibilityLabel("刷新素材列表").disabled(tab == .device && (!link.connected || catalogPending))
                    }
                }
            }.frame(minHeight: 44)
            HStack(spacing: 0) {
                ForEach(MaterialTab.allCases, id: \.self) { option in
                    Button {
                        guard tab != option else { return }
                        endSelection()
                        tab = option
                        message = ""
                        if tab != .online || online.isEmpty { refresh() }
                    } label: {
                        Text(option.rawValue).font(theme.body().weight(tab == option ? .bold : .regular))
                            .foregroundStyle(tab == option ? theme.accent : theme.muted)
                            .frame(maxWidth: .infinity, minHeight: 48).contentShape(Rectangle())
                            .overlay(alignment: .bottom) { (tab == option ? theme.action : theme.rule).frame(height: tab == option ? 3 : 1) }
                    }.buttonStyle(.plain).accessibilityAddTraits(tab == option ? .isSelected : [])
                }
            }
        }.disabled(busy).padding(.horizontal, 20).padding(.top, 12)
    }

    private var status: some View {
        VStack(spacing: 8) {
            HStack {
                if busy && progress == nil { ProgressView() }
                Text(message).foregroundStyle(error ? theme.danger : theme.muted).textSelection(.enabled)
                Spacer()
                if busy { Button("取消") { working?.cancel() } }
                else { Button("关闭") { message = "" } }
            }
            if let progress { ProgressView(value: progress) }
        }.font(theme.body(14)).padding(.horizontal, 20).padding(.top, 12)
    }

    private var search: some View {
        VStack(spacing: 8) {
            HStack {
                Image(systemName: "magnifyingglass")
                TextField("搜索角色、社团或编号", text: $keyword).autocorrectionDisabled()
                if !keyword.isEmpty { Button("清空") { keyword = "" } }
                else { Text("\(filtered.count) 套").font(theme.number) }
            }
            .padding(12).background(theme.panel).overlay(Rectangle().strokeBorder(theme.rule))
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach([""] + Set(online.flatMap(\.tags)).sorted(), id: \.self) { tag in
                        Button(tag.isEmpty ? "全部" : tag) { filter = filter == tag ? "" : tag }
                            .font(theme.body(14)).padding(.horizontal, 12).frame(height: 36)
                            .foregroundStyle(filter == tag ? theme.accent : theme.muted)
                            .background(filter == tag ? theme.highlight : theme.panel)
                            .overlay(Rectangle().strokeBorder(filter == tag ? theme.accent : theme.rule))
                    }
                }
            }
        }.padding(.horizontal, 20).padding(.top, 12)
    }

    @ViewBuilder private var grid: some View {
        let items = filtered
        let saved = installed
        if items.isEmpty && !busy {
            empty(online.isEmpty ? "未加载在线清单" : "没有匹配的素材", symbol: "magnifyingglass")
            Button(online.isEmpty ? "重新加载" : "清除筛选") {
                if online.isEmpty { refresh() } else { keyword = ""; filter = "" }
            }.buttonStyle(ActionStyle())
        } else {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 142), spacing: 12)], spacing: 14) {
                ForEach(items) { item in
                    Button { sheet = .preview(item) } label: {
                        VStack(alignment: .leading, spacing: 0) {
                            MaterialCover(item: item)
                                .overlay(alignment: .bottomLeading) { badge(item.tags.first ?? "") }
                                .overlay(alignment: .topTrailing) { if saved.contains(item.uuid) { badge("已导入") } }
                            Text(item.name).font(theme.heading()).lineLimit(1).padding(.horizontal, 9).padding(.top, 8)
                            HStack(spacing: 2) {
                                Text(item.tags.dropFirst().first ?? "").foregroundStyle(theme.muted).lineLimit(1)
                                Spacer(minLength: 1)
                                Text(item.sizeLabel).foregroundStyle(theme.accent)
                            }.font(theme.body(12)).padding(9)
                        }.background(theme.panel)
                    }.buttonStyle(.plain).disabled(busy)
                }
            }
        }
    }

    private func badge(_ title: String) -> some View {
        Text(title).font(theme.body(12)).foregroundStyle(.white).padding(5).background(.black.opacity(0.8)).padding(7)
    }

    private var controls: some View {
        VStack(spacing: 10) {
            HStack {
                Text("已选 \(selection.count) / \(source.count)").font(theme.number)
                Spacer()
                Button(selection.count == source.count ? "取消全选" : "全选") {
                    selection = selection.count == source.count ? [] : Set(source.map(\.id))
                }
            }
            HStack {
                if tab == .local {
                    Button("发送到通行证") { prepareUpload(selected) }
                    Spacer()
                    Button("导出") { export(selected) }
                } else { Button("下载到本机") { receive(selected) } }
                Spacer()
                Button("删除", role: .destructive) { deleting = selected }
            }.disabled(selection.isEmpty)
        }.padding(12).background(theme.panel).disabled(busy || catalogPending)
    }

    @ViewBuilder private var library: some View {
        if catalogPending && tab == .device && !busy {
            ProgressView("正在等待设备空闲").frame(maxWidth: .infinity)
        } else if !busy && source.isEmpty {
            empty("暂无\(tab.rawValue)素材", symbol: "folder")
            if tab == .local {
                Button("导入 ZIP 素材包") { importing = true }.buttonStyle(ActionStyle())
                Button("从视频新建素材") { editing = true }.frame(maxWidth: .infinity, minHeight: 48)
            }
        }
        LazyVStack(spacing: 10) {
            ForEach(source) { item in
                HStack(spacing: 12) {
                    if selecting {
                        Image(systemName: selection.contains(item.id) ? "checkmark.square.fill" : "square")
                            .foregroundStyle(theme.accent)
                    }
                    MaterialCover(item: item, square: true).frame(width: 72).id("\(item.id)-\(coverRevision)")
                    VStack(alignment: .leading, spacing: 4) {
                        Text(item.name).font(theme.heading()).lineLimit(2)
                        if !item.detail.isEmpty { Text(item.detail).font(theme.body(13)).lineLimit(1).foregroundStyle(theme.muted) }
                        Text([item.disk.isEmpty ? item.screen : (item.disk == "nand" ? "系统盘" : "数据盘"), item.sizeLabel]
                            .filter { !$0.isEmpty }.joined(separator: " · ")).font(theme.body(13)).foregroundStyle(theme.data)
                    }
                    Spacer(minLength: 0)
                    if !selecting {
                        Menu {
                            Button("文件信息") { sheet = .preview(item) }
                            if tab == .local {
                                Button("发送到通行证") { prepareUpload([item]) }
                                Button("导出 ZIP") { export([item]) }
                            } else {
                                Button("下载到本机") { receive([item]) }
                            }
                            Button("删除", role: .destructive) { deleting = [item] }
                        } label: { Image(systemName: "ellipsis").frame(width: 38, height: 48) }
                        .accessibilityLabel("管理 \(item.name)")
                    }
                }
                .padding(10).background(theme.panel).overlay(Rectangle().strokeBorder(theme.rule))
                .contentShape(Rectangle())
                .onTapGesture {
                    if selecting {
                        if !selection.insert(item.id).inserted { selection.remove(item.id) }
                    } else { sheet = .preview(item) }
                }
                .onLongPressGesture { selecting = true; selection.insert(item.id) }
                .accessibilityAddTraits(.isButton)
            }
        }.disabled(busy || catalogPending)
    }

    private func empty(_ text: String, symbol: String) -> some View {
        VStack(spacing: 12) {
            Image(systemName: symbol).font(.system(size: 36)).foregroundStyle(theme.muted)
            Text(text).font(theme.heading())
        }.frame(maxWidth: .infinity).padding(.vertical, 36)
    }

    private func preview(_ item: MaterialItem) -> some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    MaterialPreview(item: item)
                    Text(item.name).font(theme.heading(22))
                    Text(([item.screen, item.sizeLabel] + item.tags).filter { !$0.isEmpty }.joined(separator: " · "))
                        .foregroundStyle(theme.data).font(theme.body(14))
                    if !item.detail.isEmpty { Text(item.detail) }
                    if item.download != nil || !item.disk.isEmpty {
                        Button(installed.contains(item.uuid) ? "已导入本机" : "导入本机 · \(item.sizeLabel)") {
                            afterDismiss = {
                                if item.download != nil { download(item) } else { receive([item]) }
                            }
                            sheet = nil
                        }.buttonStyle(ActionStyle()).disabled(installed.contains(item.uuid))
                    } else {
                        Button("发送到通行证") {
                            afterDismiss = { prepareUpload([item]) }
                            sheet = nil
                        }.buttonStyle(ActionStyle())
                        Button("导出 ZIP") { afterDismiss = { export([item]) }; sheet = nil }.frame(maxWidth: .infinity, minHeight: 44)
                    }
                    Panel {
                        SectionHeading("文件信息")
                        if let version = item.version { Text("epconfig v\(version)") }
                        Text(item.uuid).font(theme.number).textSelection(.enabled)
                        if !item.disk.isEmpty { Text(item.devicePath).font(theme.number) }
                        ForEach(item.files) { file in
                            HStack {
                                Text(file.path).textSelection(.enabled)
                                Spacer()
                                Text(ByteCountFormatter.string(fromByteCount: Int64(file.size), countStyle: .file))
                                    .foregroundStyle(theme.muted)
                            }.font(theme.body(13))
                        }
                    }
                }.padding(20)
            }
            .background(theme.page.ignoresSafeArea())
            .navigationTitle("素材预览").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("关闭") { sheet = nil } } }
        }
        .foregroundStyle(theme.ink).tint(theme.accent)
    }


    private func endSelection() { selecting = false; selection = [] }
    private func fail(_ issue: Error) {
        error = true
        message = issue is CancellationError ? "已取消" : issue.localizedDescription
    }

    private func reloadLocal() async {
        do { local = try await MaterialStore.shared.list() }
        catch { fail(error) }
    }

    private func run(_ title: String, action: @escaping @MainActor () async throws -> String) {
        guard working == nil else { return }
        error = false
        message = title
        endSelection()
        operationID = UUID()
        working = Task { @MainActor in
            defer { working = nil; progress = nil }
            do { message = try await action() }
            catch { fail(error) }
        }
    }

    private var service: MaterialDevice {
        MaterialDevice(link: link) { title, fraction in
            message = title
            progress = fraction
        }
    }

    private func refresh() {
        switch tab {
        case .local: Task { await reloadLocal() }
        case .online:
            run("正在加载在线清单") {
                online = try await MaterialDownload.catalog()
                return ""
            }
        case .device:
            if link.connected && activeTab == .materials { catalogPending = true }
        }
    }

    private func stopCatalogRead() {
        catalogPending = false
        if readingCatalog { working?.cancel() }
    }

    private func readCatalog() {
        guard readyForCatalog else { return }
        readingCatalog = true
        run("正在读取通行证素材") {
            defer { readingCatalog = false }
            try Task.checkCancellation()
            // Consume this request once, only when the device is ready. Errors require a new request.
            guard catalogPending, !link.busy, !link.operationActive else { return "" }
            catalogPending = false
            try await link.exclusive {
                let items = try await service.catalog()
                try Task.checkCancellation()
                remote = items
                for item in items where item.poster != nil {
                    try Task.checkCancellation()
                    if let poster = item.poster, !FileManager.default.fileExists(atPath: poster.path) {
                        try? await service.thumbnail(item)
                        try Task.checkCancellation()
                        coverRevision += 1
                    }
                }
            }
            return ""
        }
    }

    // Material jobs (EFS 15) require Wi-Fi even for deletion and small files.
    private func withMaterialNetwork(_ action: @MainActor () async throws -> Void) async throws {
        try await link.exclusive {
            try await link.withManagementNetwork { _ in try await action() }
        }
    }

    private func load(_ urls: [URL]) {
        run("正在导入素材") {
            for url in urls {
                message = "正在解压 \(url.lastPathComponent)"
                let item = try await MaterialStore.shared.importZIP(url)
                local.insert(item, at: 0)
            }
            return "已导入 \(urls.count) 套素材"
        }
    }

    private func download(_ item: MaterialItem) {
        run("正在下载 \(item.name)") {
            let operation = operationID
            let task = MaterialDownload { value in
                Task { @MainActor in
                    guard working != nil, operation == operationID else { return }
                    progress = value
                    if value >= 0.95 { message = "正在解压并导入" }
                    else if value >= 0.90 { message = "正在校验 \(item.name)" }
                    else { message = "正在下载 \(item.name) · \(Int(value * 100))%" }
                }
            }
            let result = try await task.download(item)
            local.insert(result, at: 0)
            return "已导入 \(item.name)"
        }
    }

    private func export(_ items: [MaterialItem]) {
        run("正在打包 ZIP") {
            do {
                for item in items { exported.append(try await MaterialStore.shared.export(item)) }
                sheet = .share(exported)
                return ""
            } catch {
                for url in exported { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
                exported = []
                throw error
            }
        }
    }

    private func remove(_ items: [MaterialItem]) {
        run("正在删除所选素材") {
            if tab == .device {
                try await withMaterialNetwork {
                    for item in items {
                        try Task.checkCancellation()
                        try await service.delete(item)
                        remote.removeAll { $0.id == item.id }
                    }
                }
            } else {
                for item in items {
                    try Task.checkCancellation()
                    try await MaterialStore.shared.remove(item)
                    local.removeAll { $0.id == item.id }
                }
            }
            return "已删除 \(items.count) 套素材"
        }
    }

    private func prepareUpload(_ items: [MaterialItem]) {
        guard link.connected else { showPicker(); return }
        uploading = items
    }

    private func send(_ items: [MaterialItem], disk: String) {
        run("正在核对目标盘") {
            try await withMaterialNetwork {
                for item in items {
                    try Task.checkCancellation()
                    try await service.upload(item, disk: disk)
                }
            }
            return "已发送 \(items.count) 套素材"
        }
    }

    private func receive(_ items: [MaterialItem]) {
        run("正在读取设备清单") {
            var count = 0
            let pending = items.filter { !installed.contains($0.uuid) }
            guard !pending.isEmpty else { return "本机已有所选素材" }
            try await withMaterialNetwork {
                for item in pending where !installed.contains(item.uuid) {
                    try Task.checkCancellation()
                    let result = try await service.download(item)
                    local.insert(result, at: 0)
                    count += 1
                }
            }
            return count == 0 ? "本机已有所选素材" : "已下载 \(count) 套素材"
        }
    }
}

private struct MaterialShare: UIViewControllerRepresentable {
    let urls: [URL]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: urls, applicationActivities: nil)
    }
    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

private struct MaterialCover: View {
    @Environment(\.nextTheme) private var theme
    let item: MaterialItem
    var square = false
    var body: some View {
        theme.inset.aspectRatio(square ? 1 : 9 / 16, contentMode: .fit)
            .overlay {
                if let url = item.poster {
                    if url.isFileURL, let icon = UIImage(contentsOfFile: url.path) {
                        Image(uiImage: icon).resizable().scaledToFill()
                    } else if !url.isFileURL {
                        AsyncImage(url: url) { phase in
                            if let image = phase.image { image.resizable().scaledToFill() }
                            else if phase.error != nil { Image(systemName: "photo") }
                            else { ProgressView() }
                        }
                    } else { Image(systemName: "photo") }
                } else { Image(systemName: "film") }
            }
            .clipped().accessibilityHidden(true)
    }
}

private struct MaterialPreview: View {
    let item: MaterialItem
    @State private var showMovie = true
    @State private var movieError: String?

    var body: some View {
        VStack {
            if let url = item.movie, showMovie {
                MaterialLoop(url: url, onFailure: { reason in
                    movieError = reason
                    showMovie = false
                }).aspectRatio(9 / 16, contentMode: .fit).background(.black)
            } else {
                MaterialCover(item: item, square: item.poster?.isFileURL ?? true)
            }
            if let movieError { Text(movieError).font(.footnote).foregroundStyle(.secondary) }
            if item.movie != nil {
                Button(showMovie ? "返回封面" : "播放预览") { movieError = nil; showMovie.toggle() }.frame(minHeight: 44)
            }
        }.frame(maxWidth: 250).frame(maxWidth: .infinity)
    }
}

struct MaterialLoop: UIViewControllerRepresentable {
    let url: URL
    var start: Double = 0
    var end: Double?
    var gravity: AVLayerVideoGravity = .resizeAspect
    var onFailure: ((String) -> Void)?

    final class Coordinator {
        let player = AVQueuePlayer()
        var loop: AVPlayerLooper?
        var loading: Task<Void, Never>?
        var source: URL?
        var start: Double = 0
        var end: Double?
    }

    func makeCoordinator() -> Coordinator { Coordinator() }
    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let view = AVPlayerViewController()
        view.player = context.coordinator.player
        view.showsPlaybackControls = false
        view.allowsPictureInPicturePlayback = false
        return view
    }
    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
        let state = context.coordinator
        controller.videoGravity = gravity
        guard state.source != url || state.start != start || state.end != end else { return }
        state.source = url
        state.start = start
        state.end = end
        state.loading?.cancel()
        state.loop?.disableLooping()
        state.player.removeAllItems()
        state.player.isMuted = true
        state.loading = Task { @MainActor [weak state] in
            do {
                let asset = AVURLAsset(url: url)
                let duration = try await asset.load(.duration)
                guard !Task.isCancelled, let state else { return }
                guard duration.seconds.isFinite, duration.seconds > start else { throw MaterialError("视频时长无效") }
                let range = CMTimeRange(start: CMTime(seconds: start, preferredTimescale: 60_000),
                    end: CMTime(seconds: min(end ?? duration.seconds, duration.seconds), preferredTimescale: 60_000))
                state.loop = AVPlayerLooper(player: state.player, templateItem: AVPlayerItem(asset: asset), timeRange: range)
                state.player.play()
            } catch {
                if !Task.isCancelled { onFailure?("无法预览：\(error.localizedDescription)") }
            }
        }
    }
    static func dismantleUIViewController(_ controller: AVPlayerViewController, coordinator: Coordinator) {
        coordinator.loading?.cancel()
        coordinator.player.pause()
        coordinator.loop?.disableLooping()
        coordinator.player.removeAllItems()
        controller.player = nil
    }
}
