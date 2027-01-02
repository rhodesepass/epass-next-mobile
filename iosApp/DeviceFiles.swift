import SwiftUI
import ImageIO
import UniformTypeIdentifiers

struct PassDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    var bytes: Data
    init(_ data: Data) { bytes = data }
    init(configuration: ReadConfiguration) throws { bytes = configuration.file.regularFileContents ?? Data() }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

/// A refresh starts a new listing even if the path and row count are unchanged.
struct FileDirectory {
    struct Page: Equatable {
        let listing: UUID
        let offset: Int
    }

    let path: String
    let generation: Int
    private let id = UUID()
    private var names: [String] = []
    private var cursor: Int? = 0
    private(set) var entries: [DeviceEntry] = []

    init(path: String, generation: Int) {
        self.path = path
        self.generation = generation
    }

    var nextPage: Page? {
        guard !entries.isEmpty, entries.count < names.count || cursor != nil else { return nil }
        return Page(listing: id, offset: entries.count)
    }

    func nearEnd(_ entry: DeviceEntry) -> Bool {
        entries.suffix(5).contains { $0.id == entry.id }
    }

    /// Work on a copy so a failed stat or cancellation leaves the retry cursor intact.
    @MainActor func readingMore(
        page: (String, Int, String?) async throws -> (names: [String], next: Int?),
        stat: (String) async throws -> DeviceEntry
    ) async throws -> Self {
        try Task.checkCancellation()
        try DeviceEntry.validate(path)
        var result = self
        if entries.count == names.count, let cursor {
            let batch = try await page(path, cursor, names.last)
            var seen = Set(names)
            for name in batch.names {
                guard result.names.count < 65536, seen.insert(name).inserted else {
                    throw PassIssue("目录项过多或重复，请刷新")
                }
                result.names.append(name)
            }
            result.cursor = batch.next
        }
        for name in result.names.dropFirst(entries.count).prefix(24) {
            try Task.checkCancellation()
            let entry = try await stat((path == "/" ? "" : path) + "/" + name)
            result.entries.append(entry)
        }
        try Task.checkCancellation()
        return result
    }
}

struct DeviceFilesPage: View {
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @Environment(\.nextTheme) private var theme
    @StateObject private var job = DeviceJob()
    @Environment(\.activeTab) private var tab
    @State private var directory = FileDirectory(path: "/root", generation: -1)
    @State private var pageTask: Task<Void, Never>?
    @State private var pageError: String?
    @State private var draft = ""
    @State private var editing = false
    @State private var creating = false
    @State private var importing = false
    @State private var target = ""
    @State private var upload: URL?
    @State private var overwrite: DeviceEntry?
    @State private var showTarget = false
    @State private var showOverwrite = false
    @State private var confirmation: CheckedContinuation<Bool, Never>?
    @State private var progress = 0.0
    @State private var preview: DeviceEntry?
    @State private var deleting: DeviceEntry?
    @State private var deletingConfirmation = false

    private var path: String { directory.path }
    private func child(_ name: String) -> String { (path == "/" ? "" : path) + "/" + name }

    var body: some View {
        VStack(spacing: 10) {
            if link.connected {
                HStack {
                    Button { load((path as NSString).deletingLastPathComponent) } label: {
                        Image(systemName: "arrow.up.to.line")
                    }.disabled(path == "/").accessibilityLabel("上一级目录")
                    Menu {
                        Button("/") { load("/") }
                        var parts: [String] { path.split(separator: "/").map(String.init) }
                        ForEach(parts.indices, id: \.self) { index in
                            let ancestor = "/" + parts.prefix(index + 1).joined(separator: "/")
                            Button(ancestor) { load(ancestor) }
                        }
                    } label: {
                        Text(path).font(theme.number).lineLimit(2).truncationMode(.middle)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }.accessibilityLabel("目录路径 " + path)
                    Button { draft = path; editing = true } label: { Image(systemName: "pencil") }
                        .accessibilityLabel("编辑路径")
                    Button { load(path) } label: { Image(systemName: "arrow.clockwise") }
                        .accessibilityLabel("刷新")
                }.frame(minHeight: 48).disabled(job.busy)
                HStack {
                    Button("新建文件夹") { draft = ""; creating = true }
                    Spacer()
                    NavigationLink(network.client == nil ? "无线网络" : "Wi-Fi 已连接") { NetworkPage() }
                    Spacer()
                    Button("上传") { importing = true }
                }.frame(minHeight: 44).disabled(job.busy)
                JobStatus(job: job)
                if job.busy && progress > 0 {
                    HStack {
                        ProgressView(value: progress)
                        Text(progress, format: .percent.precision(.fractionLength(0))).font(theme.number)
                    }
                }
                fileList
            } else { DevicePrompt(); Spacer() }
        }
        .padding(.horizontal, 20)
        .toolbar { if job.busy { Button("取消") { job.cancel() } } }
        .onChange(of: link.peerID) { _ in
            guard !link.connected else { return }
            pageTask?.cancel()
            pageError = nil
            job.cancel()
            answer(false)
            directory = FileDirectory(path: "/root", generation: -1)
            preview = nil; upload = nil
            deleting = nil; deletingConfirmation = false; showTarget = false
            editing = false; creating = false; importing = false
        }
        .loadDevicePage(whenIdle: job) {
            directory = FileDirectory(path: "/root", generation: -1)
            pageError = nil
            load("/root")
        }
        .sheet(item: $preview) { entry in
            NavigationStack { FilePreview(entry: entry, path: child(entry.name)) }
                .transferNetworkOverlay()
        }
        .alert("打开目录", isPresented: $editing) {
            TextField("绝对路径", text: $draft).autocorrectionDisabled().textInputAutocapitalization(.never)
            Button("打开") { load(draft) }
            Button("取消", role: .cancel) {}
        }
        .alert("新建文件夹", isPresented: $creating) {
            TextField("文件夹名称", text: $draft).autocorrectionDisabled().textInputAutocapitalization(.never)
            Button("创建") {
                let folder = child(draft)
                perform {
                    guard !draft.utf8.contains(47) else { throw PassIssue("名称不能包含斜杠") }
                    _ = try await link.checkTarget(folder, folder: true)
                    try await link.mkdir(folder)
                    try await refresh(path)
                }
            }
            Button("取消", role: .cancel) {}
        }
        .confirmationDialog("删除「\(deleting?.name ?? "")」？", isPresented: $deletingConfirmation, titleVisibility: .visible) {
            Button("删除", role: .destructive) {
                guard let entry = deleting else { return }
                let file = child(entry.name)
                perform {
                    guard try await link.statFile(file) == entry else { throw PassIssue("文件已变化，请刷新") }
                    try await link.deleteFile(file)
                    try await refresh(path)
                }
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
            do {
                let url = try result.get()
                target = child(url.lastPathComponent)
                upload = url
                showTarget = true
            } catch CocoaError.userCancelled { upload = nil }
            catch { job.message = error.localizedDescription; job.failure = true }
        }
        .alert("上传到通行证", isPresented: $showTarget) {
            TextField("目标文件路径", text: $target).autocorrectionDisabled().textInputAutocapitalization(.never)
            Button("上传") { send() }
            Button("取消", role: .cancel) { upload = nil }
        }
        .alert("覆盖已有文件？", isPresented: $showOverwrite) {
            Button("覆盖", role: .destructive) { answer(true) }
            Button("取消", role: .cancel) { answer(false) }
        } message: {
            Text("\(target)\n原文件大小为 \(ByteCountFormatter.string(fromByteCount: Int64(overwrite?.size ?? 0), countStyle: .file))。")
        }
        .onChange(of: tab) { if $0 != .device { pageTask?.cancel() } }
        .onDisappear { pageTask?.cancel(); job.cancel(); answer(false) }
    }

    private var fileList: some View {
        let trigger = canLoadMore && pageError == nil && !job.failure ? directory.nextPage : nil
        return ScrollView {
            LazyVStack(spacing: 0) {
                if directory.generation == link.connectionGeneration, directory.entries.isEmpty, !job.busy, !job.failure {
                    Text("空文件夹").padding()
                }
                ForEach(directory.entries) { entry in
                    HStack {
                        Button {
                            if entry.isDirectory { load(child(entry.name)) }
                            else { foreground { preview = entry } }
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: entry.isDirectory ? "folder" : "doc")
                                    .frame(width: 24).foregroundStyle(theme.accent)
                                Text(entry.name).multilineTextAlignment(.leading)
                                Spacer()
                                if !entry.isDirectory {
                                    Text(ByteCountFormatter.string(fromByteCount: Int64(entry.size), countStyle: .file))
                                        .font(theme.body(13)).foregroundStyle(theme.muted)
                                }
                            }.frame(minHeight: 52).contentShape(Rectangle())
                        }.buttonStyle(.plain)
                        Button { deleting = entry; deletingConfirmation = true } label: {
                            Image(systemName: "trash").frame(width: 40, height: 48)
                        }.accessibilityLabel("删除\(entry.name)").foregroundStyle(theme.danger)
                    }
                    .disabled(!entry.isDirectory && !entry.regular)
                    .task(id: trigger) {
                        if let trigger, directory.nearEnd(entry) { loadMore(trigger) }
                    }
                    theme.rule.frame(height: 1)
                }
                if let next = directory.nextPage {
                    if pageTask != nil {
                        ProgressView("正在加载更多…").padding()
                    } else if pageError != nil || job.failure {
                        if let pageError { Text(pageError).foregroundStyle(theme.danger) }
                        Button(pageError == nil ? "加载更多" : "重试加载") { loadMore(next, retry: true) }
                            .frame(minHeight: 48).disabled(!canLoadMore)
                    }
                }
            }
        }.id(path).disabled(job.busy)
    }

    /// Let the in-flight BLE request finish before the foreground operation takes ownership.
    private func foreground(_ action: @escaping @MainActor () async throws -> Void) {
        let pending = pageTask
        pending?.cancel()
        let generation = link.connectionGeneration
        progress = 0
        job.perform {
            await pending?.value
            try Task.checkCancellation()
            guard generation == link.connectionGeneration else { throw CancellationError() }
            try await action()
        }
    }

    private func perform(_ action: @escaping @MainActor () async throws -> Void) {
        foreground { try await link.exclusive(action) }
    }

    private func load(_ folder: String) {
        perform { try await refresh(folder) }
    }

    private func refresh(_ folder: String) async throws {
        let first = FileDirectory(path: folder, generation: link.connectionGeneration)
        let result = try await first.readingMore(page: link.filePage, stat: link.statFile)
        try Task.checkCancellation()
        guard first.generation == link.connectionGeneration else { throw CancellationError() }
        directory = result
        pageError = nil
    }

    private var canLoadMore: Bool {
        tab == .device && link.connected && directory.generation == link.connectionGeneration &&
            !link.busy && !link.operationActive && !job.busy && pageTask == nil &&
            preview == nil && !editing && !creating && !deletingConfirmation && !importing && !showTarget
    }

    private func loadMore(_ request: FileDirectory.Page, retry: Bool = false) {
        guard !Task.isCancelled, canLoadMore, request == directory.nextPage,
              retry || (pageError == nil && !job.failure) else { return }
        let snapshot = directory
        pageError = nil
        pageTask = Task { @MainActor in
            defer { pageTask = nil }
            guard !Task.isCancelled, snapshot.generation == link.connectionGeneration else { return }
            do {
                let result = try await link.exclusive {
                    try await snapshot.readingMore(page: link.filePage, stat: link.statFile)
                }
                guard !Task.isCancelled, request == directory.nextPage else { return }
                directory = result
            } catch {
                guard !Task.isCancelled, request == directory.nextPage,
                      snapshot.generation == link.connectionGeneration else { return }
                pageError = error.localizedDescription
            }
        }
    }

    private func answer(_ approved: Bool) {
        let pending = confirmation
        confirmation = nil
        showOverwrite = false
        overwrite = nil
        pending?.resume(returning: approved)
    }

    @MainActor private func confirm(_ entry: DeviceEntry) async throws -> Bool {
        try Task.checkCancellation()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { pending in
                confirmation = pending
                overwrite = entry
                showOverwrite = true
            }
        } onCancel: {
            Task { @MainActor in answer(false) }
        }
    }

    private func send() {
        guard let url = upload else { return }
        let destination = target
        perform {
            defer { upload = nil }
            job.message = "正在准备并核对上传目标…"
            try await link.uploadFile(destination, url: url, confirm: confirm) { fraction in
                progress = fraction
                job.message = fraction < 0.5 ? "正在上传…" : "正在回读校验…"
            }
            job.message = "上传完成，已核对 \(destination)"
            try await refresh(path)
        }
    }
}

/// The picker copies the file into the location the user selected. The source
/// lives only for this sheet, including cancellation and interactive dismissal.
private final class DownloadCopy: Identifiable {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    let file: URL

    init(name: String) throws {
        try DeviceEntry.validate("/" + name)
        guard !name.utf8.contains(47) else { throw PassIssue("文件名无效") }
        file = directory.appendingPathComponent(name)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
    }

    deinit { try? FileManager.default.removeItem(at: directory) }
}

private struct ExportPicker: UIViewControllerRepresentable {
    let copy: DownloadCopy
    let completion: (Bool) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [copy.file], asCopy: true)
        picker.delegate = context.coordinator
        picker.shouldShowFileExtensions = true
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let owner: ExportPicker
        init(_ owner: ExportPicker) { self.owner = owner }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { owner.completion(false) }
        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            owner.completion(!urls.isEmpty)
        }
    }
}

private struct FilePreview: View {
    let entry: DeviceEntry
    let path: String
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.dismiss) private var dismiss
    @Environment(\.nextTheme) private var theme
    @StateObject private var job = DeviceJob()
    @State private var page = Data()
    @State private var thumbnail: UIImage?
    @State private var offset = 0
    @State private var draft = ""
    @State private var mode = 0
    @State private var document: DownloadCopy?
    @State private var progress: Double?
    @State private var jump = false
    private let pageSize = 1536

    var body: some View {
        VStack(spacing: 12) {
            Picker("预览", selection: $mode) {
                Text("文本").tag(0)
                Text("十六进制").tag(1)
                Text("图片").tag(2)
            }.pickerStyle(.segmented).disabled(job.busy)
            JobStatus(job: job)
            if let progress { ProgressView(value: progress) }
            if mode != 2 {
                HStack {
                    Button("上一页") { read(max(0, offset - pageSize)) }.disabled(offset == 0)
                    Spacer()
                    Button("\(offset) / \(entry.size)") { draft = String(offset); jump = true }
                    Spacer()
                    Button("下一页") { read(offset + pageSize) }
                        .disabled(page.isEmpty || entry.size - offset <= pageSize)
                }.disabled(job.busy)
            }
            if mode == 2 {
                if let thumbnail {
                    Image(uiImage: thumbnail).resizable().scaledToFit().frame(maxWidth: .infinity)
                }
                Spacer()
            } else {
                ScrollView([.horizontal, .vertical]) {
                    Text(verbatim: mode == 0 ? text : hex)
                        .font(theme.number).textSelection(.enabled)
                }.id(offset).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }
        }
        .padding(16).background(theme.page).navigationTitle(entry.name).navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("关闭") { job.cancel(); dismiss() } }
            ToolbarItem(placement: .primaryAction) {
                if job.busy { Button("取消") { job.cancel() } }
                else { Button("下载", action: download) }
            }
        }
        .alert("跳转到字节偏移量", isPresented: $jump) {
            TextField("十进制或 0x 十六进制", text: $draft).autocorrectionDisabled().textInputAutocapitalization(.never)
            Button("跳转") {
                let value = draft.lowercased()
                let n = value.hasPrefix("0x") ? Int(value.dropFirst(2), radix: 16) : Int(value)
                if let n, n >= 0, n < entry.size { read(n) }
                else { job.failure = true; job.message = "偏移量无效" }
            }
            Button("取消", role: .cancel) {}
        }
        .sheet(item: $document) { copy in
            ExportPicker(copy: copy) { saved in
                document = nil
                job.message = saved ? "已保存 \(entry.name)" : "已取消保存"
            }
        }
        .onAppear { read(0) }
        .onChange(of: mode) { _ in read(offset) }
        .onDisappear { job.cancel() }
    }

    private var text: String {
        // Include up to three trailing UTF-8 continuation bytes on the first
        // page and skip the same continuation bytes on the following page.
        var start = 0, end = min(pageSize, page.count)
        if offset > 0 {
            while start < min(end, 3), page[start] & 0xc0 == 0x80 { start += 1 }
        }
        while end < page.count, page[end] & 0xc0 == 0x80 { end += 1 }
        return String(decoding: page[start..<end], as: UTF8.self)
    }

    private var hex: String {
        let count = min(pageSize, page.count)
        return stride(from: 0, to: count, by: 16).map { n in
            String(format: "%08llx  ", Int64(n + offset)) +
                page[n..<min(n + 16, count)].map { String(format: "%02x", $0) }.joined(separator: " ")
        }.joined(separator: "\n")
    }

    private func read(_ start: Int) {
        job.perform {
            page = Data()
            thumbnail = nil
            offset = start
            try await link.exclusive {
                guard try await link.statFile(path) == entry else { throw PassIssue("文件已变化，请刷新后重试") }
                if mode == 2 {
                    guard entry.size <= 16 << 20 else { throw PassIssue("图片预览上限为 16 MiB，请下载后查看") }
                    let data = try await link.withFileNetwork(for: entry.size) {
                        try await link.readFile(path, limit: 16 << 20)
                    }
                    let image = await Task.detached(priority: .userInitiated) {
                        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil as CGImage? }
                        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                                         kCGImageSourceCreateThumbnailWithTransform: true,
                                                         kCGImageSourceThumbnailMaxPixelSize: 1600]
                        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
                    }.value
                    try Task.checkCancellation()
                    guard let image else { throw PassIssue("无法预览此图片") }
                    thumbnail = UIImage(cgImage: image)
                } else {
                    let amount = min(pageSize + 3, entry.size - start)
                    var bytes = Data()
                    while bytes.count < amount {
                        let chunk = try await link.efs(2, path, offset: start + bytes.count, count: amount - bytes.count).data
                        guard !chunk.isEmpty else { throw PassIssue("文件已变化，请刷新后重试") }
                        bytes.append(chunk)
                    }
                    try Task.checkCancellation()
                    page = bytes
                }
            }
        }
    }

    private func download() {
        job.perform {
            progress = 0
            defer { progress = nil }
            let copy = try DownloadCopy(name: entry.name)
            try await link.exclusive {
                try await link.downloadFile(path, entry: entry, to: copy.file) { progress = $0 }
            }
            try Task.checkCancellation()
            document = copy
        }
    }
}
