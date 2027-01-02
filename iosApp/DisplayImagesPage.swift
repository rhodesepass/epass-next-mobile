import SwiftUI
import Photos

private struct DisplayCard: Identifiable {
    let entry: DeviceEntry
    let owner: String
    var key: DisplayCacheKey?
    // Formats unsupported by the device thumbnailer may only have a local first-frame preview.
    var thumbnail: DisplayCacheKey?
    var id: String { entry.name }
    var path: String { "/dispimg/" + id }
    var size: String { ByteCountFormatter.string(fromByteCount: Int64(entry.size), countStyle: .file) }
}

private struct DisplayPhoto: Identifiable {
    let card: DisplayCard
    let decoder: DisplayDecoder
    let first: DisplayDecoder.Frame
    let data: Data
    var id: String { card.id }
}

struct DisplayImagesPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @Environment(\.activeTab) private var activeTab
    @StateObject private var job = DeviceJob()
    @State private var cards = [DisplayCard]()
    @State private var delete: DisplayCard?
    @State private var preview: DisplayPhoto?
    @State private var original: DisplaySource?
    @State private var uploadData: Data?
    @State private var uploading: UIImage?
    @State private var fraction: Double?
    @State private var loaded = false
    @State private var refreshPending = false
    @State private var readingList = false

    private var readyToRead: Bool {
        refreshPending && activeTab == .photos && link.connected
            && !job.busy && !link.busy && !link.operationActive
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("扩列图").font(theme.heading(26)).accessibilityAddTraits(.isHeader)
                    Spacer()
                    if link.connected {
                        Button { refreshPending = true } label: {
                            Image(systemName: "arrow.clockwise").frame(width: 44, height: 44)
                        }.accessibilityLabel("刷新扩列图").disabled(job.busy || refreshPending)
                    }
                }
                if !link.connected {
                    DevicePrompt(message: "连接通行证后，可查看设备上的扩列图。")
                } else {
                    Panel {
                        HStack(spacing: 12) {
                            if let uploading {
                                Image(uiImage: uploading).resizable().scaledToFit().frame(width: 76)
                            }
                            VStack(alignment: .leading, spacing: 4) {
                                Text("720 × 1280 JPEG").font(theme.number)
                                if let uploadData {
                                    Text(ByteCountFormatter.string(fromByteCount: Int64(uploadData.count), countStyle: .file))
                                        .font(theme.body(13)).foregroundStyle(theme.muted)
                                }
                                DisplayImport(title: original == nil ? "添加扩列图" : "更换图片",
                                              output: CGSize(width: 720, height: 1280), preferred: original) { source, image in
                                    original = source
                                    uploading = image
                                    uploadData = image.jpegData(compressionQuality: 0.9)
                                    job.failure = uploadData == nil
                                    job.message = uploadData == nil ? "无法编码图片，请重试。" : ""
                                }
                            }
                        }
                        if let uploadData {
                            Button("上传到通行证") { upload(uploadData) }.buttonStyle(ActionStyle())
                            Button("放弃本次选图") { clearDraft() }
                        }
                        Text("传输超过 64 KiB 的图片时，会自动连接 Wi-Fi。")
                            .font(theme.body(13)).foregroundStyle(theme.muted)
                    }.disabled(job.busy || refreshPending)
                    JobStatus(job: job)
                    if refreshPending && !job.busy {
                        ProgressView("正在等待设备空闲")
                    }
                    if let fraction { ProgressView(value: fraction) }
                    if job.busy { Button("取消操作", action: job.cancel) }
                    SectionHeading("通行证 · \(cards.count) 张")
                    if cards.isEmpty && !job.busy && !refreshPending {
                        Text(loaded ? "暂无扩列图" : "请刷新后重试").foregroundStyle(theme.muted)
                    }
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 132), spacing: 12)], spacing: 12) {
                        ForEach(cards) { card in tile(card) }
                    }.disabled(job.busy || refreshPending)
                }
            }
            .padding(20)
        }
        .onAppear(perform: loadIfNeeded)
        .onChange(of: activeTab) { tab in
            if tab == .photos { loadIfNeeded() }
            else {
                refreshPending = false
                if readingList { job.cancel() }
            }
        }
        .onChange(of: readyToRead) { ready in if ready { refresh() } }
        .onChange(of: link.peerID) { _ in
            cards = []
            loaded = false
            refreshPending = false
            preview = nil
            delete = nil
            clearDraft()
            job.cancel()
            loadIfNeeded()
        }
        .sheet(item: $preview) { photo in DisplayPhotoView(photo: photo) }
        .confirmationDialog("从通行证删除这张扩列图？", isPresented: Binding(get: { delete != nil }, set: { if !$0 { delete = nil } }),
                            titleVisibility: .visible, presenting: delete) { card in
            Button("删除 \(card.id)", role: .destructive) { remove(card) }
            Button("取消", role: .cancel) {}
        }
    }

    private func clearDraft() { original = nil; uploading = nil; uploadData = nil }

    private func tile(_ card: DisplayCard) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Button { open(card) } label: {
                theme.inset.aspectRatio(9 / 16, contentMode: .fit).overlay {
                    DisplayThumbnail(key: card.thumbnail).id(card.thumbnail)
                }.overlay(alignment: .topLeading) {
                    if card.id.lowercased().hasSuffix(".gif") {
                        Text("GIF").font(.caption.bold()).foregroundStyle(.white)
                            .padding(4).background(.black.opacity(0.7)).padding(6)
                    }
                }.clipped()
            }.buttonStyle(.plain).accessibilityLabel("预览 \(card.id)")
            Text(card.id).lineLimit(1).truncationMode(.middle).font(theme.body(13))
                .padding(.horizontal, 8).padding(.top, 8)
            HStack {
                Text(card.size).font(theme.body(13)).foregroundStyle(theme.data)
                Spacer()
                Button { delete = card } label: {
                    Image(systemName: "trash").foregroundStyle(theme.danger).frame(width: 44, height: 44)
                }.accessibilityLabel("删除 \(card.id)")
            }.padding(.leading, 8)
        }.background(theme.panel).overlay(Rectangle().strokeBorder(theme.rule))
    }

    private func loadIfNeeded() {
        if activeTab == .photos && link.connected && !loaded { refreshPending = true }
    }

    private func artifact(_ path: String, owner: String) async throws -> (path: String, key: DisplayCacheKey) {
        let result = String(decoding: try await link.efs(13, path).data, as: UTF8.self)
        guard let key = DisplayCacheKey(owner: owner, artifact: result) else { throw PassIssue("缩略图路径无效") }
        return (result, key)
    }

    private func checkEntry(_ card: DisplayCard) async throws {
        guard link.peerID == card.owner, try await link.statFile(card.path) == card.entry else {
            throw PassIssue("图片已变更，请刷新后核对。")
        }
        try Task.checkCancellation()
    }

    private func refresh() {
        guard readyToRead else { return }
        readingList = true
        job.perform {
            defer { readingList = false }
            try Task.checkCancellation()
            // Another tab may have acquired the device between scheduling and starting this task.
            guard refreshPending, !link.busy, !link.operationActive else { return }
            refreshPending = false
            loaded = false
            try await link.exclusive {
                guard let owner = link.peerID else { throw PassIssue("设备已断开") }
                let names: [String]
                do { names = try await link.fileNames("/dispimg") }
                catch let error as CocoaError where error.code == .fileReadNoSuchFile { names = [] }
                try Task.checkCancellation()
                let formats = ["jpg", "jpeg", "png", "bmp", "gif"]
                cards = []
                var skipped = 0
                for name in names.sorted() where !name.hasPrefix(".") && formats.contains((name as NSString).pathExtension.lowercased()) {
                    try Task.checkCancellation()
                    let path = "/dispimg/" + name
                    let entry = try await link.statFile(path)
                    try Task.checkCancellation()
                    guard entry.regular else { continue }
                    var card = DisplayCard(entry: entry, owner: owner)
                    do {
                        let thumb = try await artifact(path, owner: owner)
                        try Task.checkCancellation()
                        card.key = thumb.key
                        if await DisplayCache.shared.thumbnail(thumb.key) == nil {
                            let image = try await link.readFile(thumb.path, limit: 65536)
                            guard await DisplayCache.shared.storeThumbnail(image, for: thumb.key) else {
                                throw PassIssue("设备缩略图无效")
                            }
                        }
                        card.thumbnail = thumb.key
                    } catch { skipped += 1 }
                    try Task.checkCancellation()
                    guard link.peerID == owner else { throw PassIssue("设备已改变，请重新连接。") }
                    cards.append(card)
                }
                loaded = true
                if skipped > 0 { job.message = "\(skipped) 张图片没有缩略图，可点开读取原图。" }
            }
        }
    }

    private func open(_ card: DisplayCard) {
        job.perform {
            guard (1...16 * 1024 * 1024).contains(card.entry.size) else { throw PassIssue("图片超过 16 MiB 或为空，无法预览。") }
            job.message = "正在读取 \(card.id)"
            let data = try await link.exclusive {
                try await checkEntry(card)
                // stat cannot distinguish all same-size replacements. Recheck the device digest
                // before a hit. If the thumbnail service is unavailable, verify a fresh read instead.
                if let key = card.key, let cached = await DisplayCache.shared.original(key, size: card.entry.size),
                   let current = try? await artifact(card.path, owner: card.owner) {
                    guard current.key == key else { throw PassIssue("图片内容已变化，请刷新后核对。") }
                    return cached
                }
                try Task.checkCancellation()
                guard link.peerID == card.owner else { throw PassIssue("设备已改变，请重新连接。") }
                let bytes = try await link.withFileNetwork(for: card.entry.size) {
                    try await link.readFile(card.path, limit: card.entry.size)
                }
                guard bytes.count == card.entry.size else { throw PassIssue("设备上的图片已改变，请刷新重试。") }
                if let key = card.key { try await DisplayCache.shared.storeOriginal(bytes, for: key) }
                return bytes
            }
            try Task.checkCancellation()
            let decoder = try DisplayDecoder(data)
            let first = try await decoder.frame(at: 0)
            if card.key == nil || card.thumbnail == nil,
               let key = card.key ?? DisplayCacheKey(owner: card.owner, digest: data.passDigest) {
                // No device digest (e.g. older GIF support)? Only reuse this thumbnail for the
                // current list. Always fetch the original afresh on the next open.
                await DisplayCache.shared.makeThumbnail(data, for: key)
                if let index = cards.firstIndex(where: { $0.owner == card.owner && $0.entry == card.entry }) {
                    cards[index].thumbnail = key
                }
            }
            try Task.checkCancellation()
            guard link.peerID == card.owner else { throw PassIssue("设备已改变，请重新连接。") }
            preview = DisplayPhoto(card: card, decoder: decoder, first: first, data: data)
            job.message = ""
        }
    }

    private func remove(_ card: DisplayCard) {
        job.perform {
            try await link.exclusive {
                try await checkEntry(card)
                if let key = card.key, try await artifact(card.path, owner: card.owner).key != key {
                    throw PassIssue("图片内容已变化，已停止删除。")
                }
                try await link.deleteFile(card.path)
                cards.removeAll { $0.id == card.id }
                if let key = card.key ?? card.thumbnail, !cards.contains(where: { ($0.key ?? $0.thumbnail) == key }) {
                    await DisplayCache.shared.remove(key)
                }
                job.message = await finish("已删除 \(card.id)")
            }
        }
    }

    private func finish(_ text: String) async -> String {
        do { _ = try await link.efs(10); return text }
        catch { return "\(text)，但设备重扫未确认，请刷新核对。" }
    }

    private func upload(_ data: Data) {
        job.perform {
            defer { fraction = nil }
            try await link.exclusive {
                guard let owner = link.peerID, let key = DisplayCacheKey(owner: owner, digest: data.passDigest) else {
                    throw PassIssue("设备已断开")
                }
                let stats = try await link.efs(14)
                guard let disk = try objectJSON(stats.data)["nand"] as? [String: Any],
                      let free = disk["availableBytes"] as? Int, let block = disk["blockBytes"] as? Int,
                      (1...16_777_216).contains(block), free >= 5 * 1024 * 1024 + ((data.count + block - 1) / block) * block else {
                    throw PassIssue("未能确认系统盘剩余容量，上传后需保留至少 5 MiB。")
                }
                do {
                    guard try await link.statFile("/dispimg").isDirectory else { throw PassIssue("设备扩列图路径无效") }
                } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
                    try await link.mkdir("/dispimg")
                }
                let date = DateFormatter()
                date.locale = Locale(identifier: "en_US_POSIX")
                date.dateFormat = "yyyyMMdd_HHmmss"
                let name = "IMG_\(date.string(from: Date()))_\(Int.random(in: 100000...999999)).jpg"
                let path = "/dispimg/" + name
                job.message = "正在发送 \(name)"
                try await link.writeFile(path, data: data) { fraction = $0 }
                clearDraft()
                job.message = await finish("已上传 \(name)")
                try await DisplayCache.shared.storeOriginal(data, for: key)
                await DisplayCache.shared.makeThumbnail(data, for: key)
                if let file = try? await link.statFile(path), link.peerID == owner {
                    cards.append(DisplayCard(entry: file, owner: owner, key: key, thumbnail: key))
                    cards.sort { $0.id < $1.id }
                } else {
                    job.message += "，请刷新列表查看。"
                }
            }
        }
    }
}

private struct DisplayThumbnail: View {
    let key: DisplayCacheKey?
    @Environment(\.nextTheme) private var theme
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            if let image { Image(uiImage: image).resizable().scaledToFit() }
            else { Image(systemName: "photo").foregroundStyle(theme.muted) }
        }
        .task {
            guard let key, let thumb = await DisplayCache.shared.thumbnail(key), !Task.isCancelled else { return }
            image = UIImage(cgImage: thumb)
        }
        .onDisappear { image = nil }
    }
}

private struct DisplayPhotoView: View {
    let photo: DisplayPhoto
    @Environment(\.dismiss) private var dismiss
    @Environment(\.nextTheme) private var theme
    @Environment(\.scenePhase) private var phase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var saving = false
    @State private var message = ""
    @State private var current: DisplayDecoder.Frame?
    @State private var playing: Bool?
    @State private var zoom: CGFloat = 1
    @State private var offset = CGSize.zero
    @GestureState private var magnification: CGFloat = 1
    @GestureState private var drag: CGSize = .zero

    private var wantsPlayback: Bool { playing ?? !reduceMotion }
    private var animating: Bool { photo.decoder.frameCount > 1 && wantsPlayback && phase == .active }

    var body: some View {
        NavigationStack {
            VStack {
                Image(uiImage: UIImage(cgImage: (current ?? photo.first).image)).resizable().scaledToFit()
                    .scaleEffect(max(1, min(6, zoom * magnification)))
                    .offset(x: offset.width + drag.width, y: offset.height + drag.height)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .clipped()
                    .gesture(MagnificationGesture().updating($magnification) { value, state, _ in state = value }
                        .onEnded { value in zoom = max(1, min(6, zoom * value)); if zoom == 1 { offset = .zero } })
                    .simultaneousGesture(DragGesture().updating($drag) { value, state, _ in if zoom > 1 { state = value.translation } }
                        .onEnded { value in
                            if zoom > 1 { offset.width += value.translation.width; offset.height += value.translation.height }
                        })
                    .onTapGesture(count: 2) { zoom = 1; offset = .zero }
                    .task(id: animating) { if animating { await play() } }
                if photo.decoder.frameCount > 1 {
                    Button { playing = !wantsPlayback } label: {
                        Label(wantsPlayback ? "暂停 GIF" : "播放 GIF", systemImage: wantsPlayback ? "pause.fill" : "play.fill")
                            .frame(minHeight: 44)
                    }
                }
                if !message.isEmpty { Text(message).font(theme.body(14)) }
                Button("保存原图到相册", action: save).buttonStyle(ActionStyle()).disabled(saving)
            }.padding(16)
            .background(theme.page.ignoresSafeArea())
            .navigationTitle(photo.id).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("关闭") { dismiss() } } }
        }
    }

    private func play() async {
        do {
            while !Task.isCancelled {
                let frame = current ?? photo.first
                let deadline = ContinuousClock.now.advanced(by: frame.delay)
                let index = (frame.index + 1) % photo.decoder.frameCount
                let next = index == 0 ? photo.first : try await photo.decoder.frame(at: index)
                try await Task.sleep(until: deadline, clock: .continuous)
                try Task.checkCancellation()
                current = next
            }
        } catch {
            guard !Task.isCancelled else { return }
            playing = false
            message = "无法继续播放 GIF，可保存原图。"
        }
    }

    private func save() {
        saving = true
        Task {
            defer { saving = false }
            let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard status == .authorized || status == .limited else { message = "请在设置中允许添加照片。"; return }
            do {
                try await PHPhotoLibrary.shared().performChanges {
                    PHAssetCreationRequest.forAsset().addResource(with: .photo, data: photo.data, options: nil)
                }
                message = "已保存到相册"
            } catch { message = error.localizedDescription }
        }
    }
}
