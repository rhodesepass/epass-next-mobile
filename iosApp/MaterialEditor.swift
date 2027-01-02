import SwiftUI
import EPassShared
import PhotosUI
import AVFoundation
import UniformTypeIdentifiers

private struct MaterialMovie: Transferable {
    let file: URL
    let name: String

    static func copy(_ url: URL) throws -> Self {
        let copy = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString)
            .appendingPathExtension(url.pathExtension.isEmpty ? "mov" : url.pathExtension)
        do {
            try FileManager.default.copyItem(at: url, to: copy)
            return Self(file: copy, name: url.deletingPathExtension().lastPathComponent)
        } catch {
            try? FileManager.default.removeItem(at: copy)
            throw error
        }
    }

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { incoming in
            try copy(incoming.file)
        }
    }
}

struct MaterialClip {
    var file: URL?
    var duration = 0.0
    var start = 0.0
    var end = 0.0
    var zoom = 1.0
    var x = 0.5
    var y = 0.5
    var size = CGSize(width: 720, height: 1280)
    var fps: Int32 = 30
    var length: Double { end - start }

    static func load(_ file: URL) async throws -> MaterialClip {
        let asset = AVURLAsset(url: file)
        let duration = try await asset.load(.duration).seconds
        guard let track = try await asset.loadTracks(withMediaType: .video).first,
              duration.isFinite else { throw MaterialError("请选择可播放的视频") }
        guard duration >= 0.5 else { throw MaterialError("视频时长至少需要 0.5 秒") }
        let raw = try await track.load(.naturalSize)
        let transform = try await track.load(.preferredTransform)
        let size = CGRect(origin: .zero, size: raw).applying(transform).standardized.size
        let rate = try await track.load(.nominalFrameRate)
        guard size.width > 0, size.height > 0 else { throw MaterialError("视频尺寸无效") }
        let fps: Int32 = rate.isFinite && rate > 0 ? Int32(max(1, min(rate.rounded(), 60))) : 30
        return MaterialClip(file: file, duration: duration, end: duration, size: size, fps: fps)
    }

    var valid: Bool {
        file != nil && start >= 0 && end <= duration && length >= 0.5 - 0.000_001
    }

    /// The crop is defined on the orientation-corrected source. Both the
    /// preview frame and the export transform use this same rectangle.
    var crop: CGRect {
        let width = min(size.width, size.height * 9 / 16) / min(4, max(1, zoom))
        let height = width * 16 / 9
        return CGRect(x: (size.width - width) * min(1, max(0, x)),
                      y: (size.height - height) * min(1, max(0, y)),
                      width: width, height: height)
    }

    func geometry(in frame: CGSize) -> CGRect {
        let scale = frame.width / crop.width
        return CGRect(x: -crop.minX * scale, y: -crop.minY * scale,
                      width: size.width * scale, height: size.height * scale)
    }

    mutating func adjustCrop(translation: CGSize, scale: CGFloat, viewport: CGSize) {
        guard viewport.width > 0, viewport.height > 0, scale > 0 else { return }
        let fit = min(viewport.width / size.width, viewport.height / size.height)
        zoom = min(4, max(1, zoom / scale))
        let travelX = (size.width - crop.width) * fit, travelY = (size.height - crop.height) * fit
        if travelX > 0.001 { x = min(1, max(0, x + translation.width / travelX)) }
        if travelY > 0.001 { y = min(1, max(0, y + translation.height / travelY)) }
    }
}

enum MaterialTransition: String, CaseIterable {
    case none, fade, move, swipe
    var title: String {
        switch self { case .none: return "无"; case .fade: return "渐隐"; case .move: return "移动"; case .swipe: return "扫掠" }
    }
}

struct TransitionDraft {
    var type = MaterialTransition.fade
    var milliseconds = 300
    var background = Color.black
    var image: UIImage?
    func json(_ folder: URL, name: String) throws -> [String: Any] {
        if type == .none { return ["type": "none"] }
        var options: [String: Any] = ["duration": milliseconds * 1000, "background_color": background.materialHex]
        if let image { options["image"] = try image.writeMaterial(folder, name: name, size: CGSize(width: 720, height: 1280), fill: true) }
        return ["type": type.rawValue, "options": options]
    }
}

typealias MaterialTemplate = OverlayType

extension OverlayType {
    var materialAccent: Color {
        let rgb = self == .arknights ? 0xff0000 : accent
        return Color(red: Double((rgb >> 16) & 255) / 255, green: Double((rgb >> 8) & 255) / 255,
                     blue: Double(rgb & 255) / 255)
    }

    var formFields: [(String, String)] {
        if self == .arknights {
            return OverlayType.endfield.formFields + [("top_left_rhodes", "左上文字"), ("top_right_bar_text", "右上文字")]
        }
        let ordered = ["operator_name", "operator_code", "barcode_text", "staff_text", "aux_text",
                       "family_reading", "family_name", "given_name", "english_name", "short_name", "school",
                       "club", "birthday", "cv", "name", "alias", "group", "role", "code", "tag", "quote", "detail"]
        let titles = fields
        return ordered.compactMap { key in titles[key].map { (key, $0) } }
    }

    var imageKeys: [(String, String)] {
        switch self {
        case .none: return []
        case .image: return [("image", "透明叠加图")]
        case .bluearchive: return [("image", "整张透明叠加图"), ("school_logo", "校徽"), ("club_logo", "社团徽标"), ("logo", "作品标志")]
        case .arknights, .endfield: return [("operator_class_icon", "职业图标"), ("logo", "阵营标志")]
        default: return [("icon", "图标"), ("logo", "标志")]
        }
    }

    func markBox(_ key: String) -> CGSize {
        if key == "image" { return CGSize(width: 720, height: 1280) }
        if self == .arknights { return key == "logo" ? CGSize(width: 224, height: 112) : CGSize(width: 100, height: 100) }
        let size = markSize(key: key)
        return CGSize(width: size.first?.intValue ?? 1, height: size.second?.intValue ?? 1)
    }
}

extension Color {
    var materialHex: String {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        UIColor(self).getRed(&r, green: &g, blue: &b, alpha: &a)
        return String(format: "#%02X%02X%02X", Int((r * 255).rounded()), Int((g * 255).rounded()), Int((b * 255).rounded()))
    }
}

private extension UIImage {
    @discardableResult
    func writeMaterial(_ folder: URL, name: String, size: CGSize, fill: Bool = false) throws -> String {
        guard let data = renderMaterial(size: size, fill: fill)?.pngData() else { throw MaterialError("图片尺寸无效") }
        let path = name + ".png"
        try data.write(to: folder.appendingPathComponent(path))
        return path
    }

    func renderMaterial(size: CGSize, fill: Bool = false) -> UIImage? {
        guard self.size.width > 0, self.size.height > 0 else { return nil }
        let ratios = (size.width / self.size.width, size.height / self.size.height)
        let scale = fill ? max(ratios.0, ratios.1) : min(ratios.0, ratios.1)
        let width = self.size.width * scale, height = self.size.height * scale
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            draw(in: CGRect(x: (size.width - width) / 2, y: (size.height - height) / 2, width: width, height: height))
        }
    }
}

struct MaterialOverlay: Equatable {
    var type = MaterialTemplate.none
    var appearance = 500
    var duration = 500
    var text = [String: String]()
    var images = [String: UIImage]()
    var accent = Color.white
    var rating = 0
    var opaque = false
    var job = "vanguard"
    var logo = "arknights"

    var customImage: Bool { type == .image || (type == .bluearchive && images["image"] != nil) }

    func mark(_ key: String) -> UIImage? {
        if let image = images[key] { return image }
        guard type == .arknights else { return nil }
        let path = key == "logo" ? "logo/\(logo)" : "class_icons/\(job)"
        return UIImage(named: path)
    }

    var optionsText: [String: String] {
        if customImage { return [:] }
        var result = [String: String]()
        for (key, _) in type.formFields {
            if let value = text[key]?.trimmingCharacters(in: .whitespacesAndNewlines), !value.isEmpty {
                result[key] = value
            }
        }
        return result
    }

    /// Preview and export always consume the same fitted pixels, including the
    /// unpadded custom logo and double-size preset marks used by Arknights.
    func preparedMark(_ key: String) -> UIImage? {
        guard let source = mark(key) else { return nil }
        let size = type.markBox(key)
        if type == .arknights {
            let width = source.size.width * source.scale, height = source.size.height * source.scale
            if images[key] == nil {
                return source.renderMaterial(size: CGSize(width: width * 2, height: height * 2))
            }
            if key == "logo" {
                let factor = min(size.width / width, size.height / height, 1)
                return source.renderMaterial(size: CGSize(width: max(1, (width * factor).rounded()), height: max(1, (height * factor).rounded())))
            }
        }
        return source.renderMaterial(size: size, fill: key == "image")
    }

    func json(_ folder: URL) throws -> [String: Any] {
        if type == .none { return ["type": "none"] }
        var options: [String: Any] = optionsText
        options["appear_time"] = appearance * 1000
        if customImage {
            guard images["image"] != nil else { throw MaterialError("请选择一张叠加图") }
            if type == .image { options["duration"] = duration * 1000 }
        } else {
            options["color"] = accent.materialHex
            if type == .endfield { options["opaque_panel"] = opaque }
            if !type.labels.isEmpty { options["rating"] = rating }
        }
        for (key, _) in type.imageKeys where !customImage || key == "image" {
            guard let mark = preparedMark(key) else {
                if key == "image" && customImage || type == .arknights { throw MaterialError("未能读取叠加图标，请重新选择。") }
                continue
            }
            let name = "overlay_" + key + ".png"
            guard let bytes = mark.pngData() else { throw MaterialError("无法编码叠加图标") }
            try bytes.write(to: folder.appendingPathComponent(name))
            options[key] = name
        }
        return ["type": type.token, "options": options]
    }
}

struct MaterialDraft {
    var title = ""
    var detail = ""
    var loop = MaterialClip()
    var intro = MaterialClip()
    var introEnabled = false
    var entrance = TransitionDraft()
    var repeatEffect = TransitionDraft()
    var overlay = MaterialOverlay()

    var canExport: Bool {
        !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && loop.valid && (!introEnabled || intro.valid)
    }

    mutating func select(_ clip: MaterialClip, name: String, forIntro: Bool) {
        if forIntro {
            intro = clip
            introEnabled = true
        } else {
            loop = clip
            if title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
                title = trimmed.isEmpty || UUID(uuidString: trimmed) != nil ? "新素材" : trimmed
            }
        }
    }

    func create(in store: MaterialStore = .shared,
                _ report: @escaping @MainActor (String, Double) -> Void) async throws -> MaterialItem {
        let folder = try MaterialStore.staging()
        defer { try? FileManager.default.removeItem(at: folder) }
        let name = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard canExport else { throw MaterialError("请填写素材名称并选好视频片段") }
        let id = UUID().uuidString.lowercased()
        var config: [String: Any] = [
            "version": 3, "uuid": id, "name": name, "description": detail, "screen": "720x1280",
            "loop": ["file": "loop.mp4"], "icon": "icon.png",
            "transition_in": try entrance.json(folder, name: "transition_in"),
            "overlay": try overlay.json(folder)
        ]
        let output = folder.appendingPathComponent("loop.mp4")
        let part = introEnabled ? 0.60 : 0.95
        try await loop.render(output) { report("正在压制循环动画", $0 * part) }
        if introEnabled {
            config["transition_loop"] = try repeatEffect.json(folder, name: "transition_loop")
            try await intro.render(folder.appendingPathComponent("intro.mp4")) { report("正在压制入场动画", 0.60 + $0 * 0.35) }
            config["intro"] = ["enabled": true, "file": "intro.mp4", "duration": Int((intro.length * 1_000_000).rounded())]
        }
        try Task.checkCancellation()
        await report("正在生成封面", 0.97)
        let image = try await AVAssetImageGenerator(asset: AVURLAsset(url: output)).image(at: .zero).image
        try UIImage(cgImage: image).writeMaterial(folder, name: "icon", size: CGSize(width: 256, height: 256), fill: true)
        try JSONSerialization.data(withJSONObject: config, options: [.prettyPrinted, .sortedKeys])
            .write(to: folder.appendingPathComponent("epconfig.json"))
        return try await store.install(folder, expected: id)
    }
}

private extension MaterialClip {
    // Compose into a fixed 720×1280 surface and remove the track transform.
    // Only the video track is read, so the output never contains an audio track.
    func render(_ target: URL, report: @escaping @MainActor (Double) -> Void) async throws {
        guard let file, length > 0, start >= 0, end <= duration else { throw MaterialError("请先选择视频并设置裁剪范围") }
        let source = AVURLAsset(url: file)
        guard let original = try await source.loadTracks(withMediaType: .video).first else { throw MaterialError("找不到视频轨") }
        let raw = try await original.load(.naturalSize)
        let orientation = try await original.load(.preferredTransform)
        let bounds = CGRect(origin: .zero, size: raw).applying(orientation).standardized
        let frame = CGSize(width: 720, height: 1280)
        let crop = geometry(in: frame)
        let scaled = orientation
            .concatenating(CGAffineTransform(translationX: -bounds.minX, y: -bounds.minY))
            .concatenating(CGAffineTransform(scaleX: crop.width / bounds.width, y: crop.height / bounds.height))
            .concatenating(CGAffineTransform(translationX: crop.minX, y: crop.minY))
        let asset = AVMutableComposition()
        guard let track = asset.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid) else {
            throw MaterialError("无法建立视频轨")
        }
        let range = CMTimeRange(start: CMTime(seconds: start, preferredTimescale: 60_000),
                                duration: CMTime(seconds: length, preferredTimescale: 60_000))
        try track.insertTimeRange(range, of: original, at: .zero)
        track.preferredTransform = .identity
        let layer = AVMutableVideoCompositionLayerInstruction(assetTrack: track)
        layer.setTransform(scaled, at: .zero)
        let instruction = AVMutableVideoCompositionInstruction()
        instruction.timeRange = CMTimeRange(start: .zero, duration: range.duration)
        instruction.layerInstructions = [layer]
        let composition = AVMutableVideoComposition()
        composition.instructions = [instruction]
        composition.renderSize = frame
        composition.frameDuration = CMTime(value: 1, timescale: fps)
        composition.colorPrimaries = AVVideoColorPrimaries_ITU_R_709_2
        composition.colorTransferFunction = AVVideoTransferFunction_ITU_R_709_2
        composition.colorYCbCrMatrix = AVVideoYCbCrMatrix_ITU_R_709_2

        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderVideoCompositionOutput(videoTracks: [track], videoSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        ])
        output.videoComposition = composition
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw MaterialError("本机无法解码该视频") }
        reader.add(output)
        let encoder = try MaterialVideoEncoder(target: target, fps: fps)
        defer { if reader.status == .reading { reader.cancelReading() } }
        guard reader.startReading() else { throw reader.error ?? MaterialError("视频解码失败") }
        var frames = 0
        while let sample = output.copyNextSampleBuffer() {
            guard sample.numSamples > 0 else { continue } // Skip AVAssetReader timing markers.
            try await encoder.append(sample)
            if frames % 8 == 0 { await report(min(1, sample.presentationTimeStamp.seconds / length)) }
            frames += 1
        }
        guard reader.status == .completed else { throw reader.error ?? MaterialError("视频解码失败") }
        try await encoder.finish()
        let result = try await AVURLAsset(url: target).loadTracks(withMediaType: .video)
        guard let track = result.first, try await track.load(.naturalSize) == frame,
              let format = try await track.load(.formatDescriptions).first, CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_HEVC else {
            throw MaterialError("输出视频格式检查失败")
        }
    }
}

/// A full-screen image crop temporarily hides the editor without ending the draft.
private final class DraftFiles: ObservableObject {
    var files = Set<URL>()
    deinit { for url in files { try? FileManager.default.removeItem(at: url) } }

    func remove(_ url: URL) {
        if files.remove(url) != nil { try? FileManager.default.removeItem(at: url) }
    }
}

private enum EditorSection: String, CaseIterable {
    case trim = "裁剪", intro = "入场", transition = "过渡", overlay = "叠加"
}

struct MaterialEditor: View {
    let onBack: () -> Void
    let created: (MaterialItem) -> Void
    @Environment(\.nextTheme) private var theme
    @Environment(\.scenePhase) private var phase
    @Environment(\.activeTab) private var activeTab
    @State private var draft = MaterialDraft()
    @StateObject private var resources = DraftFiles()
    @StateObject private var playback = MaterialPlayback()
    @State private var section = EditorSection.trim
    @State private var video: PhotosPickerItem?
    @State private var showingPhotos = false
    @State private var choosingFile = false
    @State private var issue: String?
    @State private var importing = false
    @State private var work: Task<Void, Never>?
    @State private var progress = 0.0
    @State private var stage = ""
    @State private var exit = false
    @State private var animationID = 0
    @ScaledMetric(relativeTo: .body) private var basePanelHeight: CGFloat = 222
    @State private var panelExtra: CGFloat = 0
    @GestureState private var panelDrag: CGFloat = 0

    private var clip: Binding<MaterialClip> { section == .intro ? $draft.intro : $draft.loop }
    private var selectedClip: MaterialClip {
        section == .intro && !draft.introEnabled ? MaterialClip() : clip.wrappedValue
    }
    private var busy: Bool { importing || work != nil }

    var body: some View {
        VStack(spacing: 0) {
            header
            if importing { ProgressView().progressViewStyle(.linear) }
            if draft.loop.file == nil {
                emptyPicker.disabled(busy)
            } else {
                GeometryReader { bounds in
                    workspace(bounds.size)
                }.disabled(busy)
            }
            if work != nil { exportProgress }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(theme.page.ignoresSafeArea())
        .foregroundStyle(theme.ink)
        .font(theme.body())
        .tint(theme.accent)
        .alert("未能完成操作", isPresented: Binding(get: { issue != nil }, set: { if !$0 { issue = nil } })) {
            Button("好") { issue = nil }
        } message: { Text(issue ?? "") }
        .confirmationDialog("放弃编辑中的素材？", isPresented: $exit, titleVisibility: .visible) {
            Button("放弃", role: .destructive) { playback.stop(); onBack() }
            Button("继续编辑", role: .cancel) {}
        }
        .photosPicker(isPresented: $showingPhotos, selection: $video, matching: .videos, preferredItemEncoding: .current)
        .onChange(of: video) { selected in
            guard let selected else { return }
            load {
                guard let movie = try await selected.loadTransferable(type: MaterialMovie.self) else {
                    throw MaterialError("没有可读取的视频")
                }
                return movie
            }
        }
        .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.movie]) { result in
            switch result {
            case .success(let url):
                load {
                    try await Task.detached(priority: .userInitiated) {
                        let access = url.startAccessingSecurityScopedResource()
                        defer { if access { url.stopAccessingSecurityScopedResource() } }
                        return try MaterialMovie.copy(url)
                    }.value
                }
            case .failure(let error):
                if (error as NSError).code != NSUserCancelledError { issue = error.localizedDescription }
            }
        }
        .onChange(of: selectedClip.file) { _ in playback.setClip(selectedClip) }
        .onChange(of: phase) { if $0 != .active { playback.pause() } }
        .onChange(of: activeTab) { if $0 != .materials { playback.pause(); animationID = 0 } }
        .onDisappear { playback.pause() }
    }

    private var header: some View {
        HStack(spacing: 8) {
            Button {
                playback.pause()
                if draft.loop.file == nil { onBack() } else { exit = true }
            } label: {
                Image(systemName: "arrow.backward").font(.system(size: 20, weight: .medium))
                    .frame(width: 48, height: 48).contentShape(Rectangle())
            }
            .accessibilityLabel("返回")
            .foregroundStyle(theme.ink).disabled(busy)
            Text("新建素材").font(theme.heading(22)).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            if draft.introEnabled, !draft.intro.valid, section != .intro {
                Button("待选入场视频") {
                    endEditing()
                    section = .intro
                }
                .font(theme.body(13))
                .foregroundStyle(theme.accent)
                .lineLimit(1).minimumScaleFactor(0.75)
            }
            Button(action: save) {
                Text(work == nil ? "完成" : "生成中…")
                    .font(theme.heading()).frame(minWidth: 56, minHeight: 48).contentShape(Rectangle())
            }
                .foregroundStyle(!busy && draft.canExport ? theme.accent : theme.muted.opacity(0.68))
                .disabled(busy || !draft.canExport)
        }
        .padding(.horizontal, 6)
        .frame(minHeight: 52)
    }

    private var emptyPicker: some View {
        let content = VStack(spacing: 0) {
            Image(systemName: "rectangle.stack.badge.play.fill")
                .font(.system(size: 58, weight: .medium))
                .foregroundStyle(theme.accent).padding(.bottom, 18)
                .accessibilityHidden(true)
            Text("选择循环动画视频开始制作素材").font(theme.heading(17))
            Text("循环和入场动画均导出为 720×1280 的 H.265 视频。")
                .font(theme.body(13)).foregroundStyle(theme.muted).padding(.top, 8)
            moviePicker("选择循环视频", primary: true).padding(.top, 24)
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(20)
        return ViewThatFits(in: .vertical) {
            content
            ScrollView { content }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func moviePicker(_ text: String, primary: Bool = false) -> some View {
        Menu {
            Button { playback.pause(); showingPhotos = true } label: {
                Label("从相册选择", systemImage: "photo.on.rectangle")
            }
            Button { playback.pause(); choosingFile = true } label: {
                Label("从文件选择", systemImage: "folder")
            }
        } label: {
            Text(text)
                .font(theme.body(15).weight(.semibold))
                .foregroundStyle(primary ? theme.actionText : theme.accent)
                .padding(.horizontal, primary ? 24 : 14)
                .frame(minHeight: 44)
                .background(primary ? theme.action : Color.clear)
                .overlay(Rectangle().strokeBorder(primary ? Color.clear : theme.rule))
                .contentShape(Rectangle())
        }
        .menuStyle(.button)
        .buttonStyle(.plain)
        .fixedSize(horizontal: true, vertical: false)
    }

    @ViewBuilder private func workspace(_ size: CGSize) -> some View {
        if size.width >= 520, size.width > size.height {
            HStack(spacing: 0) {
                if size.height >= 185 {
                    monitor
                    theme.rule.frame(width: 1)
                }
                inspector.frame(width: size.height < 185 ? size.width : min(size.width * 0.5, 410))
            }
        } else {
            // Keep the tabs stationary when switching clips and preserve the
            // inspector's identity as the keyboard changes the available space.
            let compact = size.height < 450
            let upper = max(56, size.height - 220 - 24 - 44)
            let initial = min(basePanelHeight, 246, max(56, upper - 40))
            let height = max(56, min(upper, initial + panelExtra + panelDrag))
            VStack(spacing: 0) {
                if !compact {
                    monitor
                    handle(defaultHeight: initial, maximum: upper)
                }
                inspector.frame(height: compact ? size.height : height + 44)
            }
        }
    }

    private var monitor: some View {
        VStack(spacing: 0) {
            if selectedClip.file != nil {
                MaterialCropPreview(clip: clip, playback: playback,
                                    overlay: work == nil && (section == .trim || section == .overlay) ? draft.overlay : nil,
                                    title: draft.title, detail: draft.detail, animationID: animationID)
                MaterialTimeline(clip: clip, playback: playback)
            } else {
                VStack(spacing: 10) {
                    if draft.introEnabled {
                        Text("请选择入场视频").font(theme.heading())
                        moviePicker("选择视频", primary: true)
                    } else {
                        Text("入场动画未启用").font(theme.heading())
                        Text("启用后可单独编辑入场视频。").font(theme.body(13)).foregroundStyle(.white.opacity(0.7))
                        Button("启用入场动画") { draft.introEnabled = true }
                            .buttonStyle(ActionStyle()).frame(width: 154)
                    }
                }
                .foregroundStyle(.white)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(.black)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func handle(defaultHeight: CGFloat, maximum: CGFloat) -> some View {
        func limit(_ value: CGFloat) -> CGFloat { min(maximum - defaultHeight, max(56 - defaultHeight, value)) }
        return Rectangle().fill(theme.inset.opacity(0.55))
            .frame(height: 24)
            .overlay { Capsule().fill(panelExtra == 0 ? theme.muted.opacity(0.6) : theme.accent).frame(width: 48, height: 4) }
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 2, coordinateSpace: .global)
                .updating($panelDrag) { value, state, _ in state = -value.translation.height }
                .onEnded { value in panelExtra = limit(panelExtra - value.translation.height) })
            .onTapGesture(count: 2) { panelExtra = panelExtra == 0 ? maximum - defaultHeight : 0 }
            .accessibilityElement()
            .accessibilityLabel("调整编辑面板高度")
            .accessibilityAdjustableAction { direction in
                panelExtra = limit(panelExtra + (direction == .increment ? 48 : -48))
            }
    }

    private var inspector: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                ForEach(EditorSection.allCases, id: \.self) { option in
                    let selected = section == option
                    Button {
                        if section != option {
                            endEditing()
                            section = option
                        }
                    } label: {
                        Text(option.rawValue)
                            .font(selected ? theme.heading(15) : theme.body(15))
                            .foregroundStyle(selected ? theme.accent : theme.muted)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .contentShape(Rectangle())
                            .overlay(alignment: .bottom) {
                                (selected ? theme.accent : theme.rule).frame(height: selected ? 3 : 1)
                            }
                    }.buttonStyle(.plain)
                        .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }.frame(height: 44)
            ScrollView {
                Group {
                    switch section {
                    case .trim: trimControls
                    case .intro: introControls
                    case .transition, .overlay:
                        MaterialEditorForms(draft: $draft, isOverlay: section == .overlay, animationID: $animationID)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 16).padding(.vertical, 12)
            }
            .scrollDismissesKeyboard(.interactively)
            .id(section)
        }
    }

    private var trimControls: some View {
        VStack(alignment: .leading, spacing: 10) {
            field("素材名称") {
                TextField("素材名称", text: $draft.title).submitLabel(.done)
            }
            field("素材描述（可选，最多两行）") {
                TextField("", text: $draft.detail, axis: .vertical).lineLimit(2...3).accessibilityLabel("素材描述")
            }
            sourceInfo(draft.loop, intro: false)
        }
    }

    private func field(_ name: String, @ViewBuilder _ content: () -> some View) -> some View {
        content()
            .font(theme.body())
            .padding(.horizontal, 12).padding(.top, 14).padding(.bottom, 8)
            .frame(minHeight: 46)
            .overlay(Rectangle().strokeBorder(theme.rule).allowsHitTesting(false))
            .overlay(alignment: .topLeading) {
                Text(name).font(theme.body(12)).foregroundStyle(theme.muted)
                    .padding(.horizontal, 4).background(theme.page)
                    .padding(.leading, 8).offset(y: -8).allowsHitTesting(false)
            }
            .padding(.top, 5)
    }

    private var introControls: some View {
        VStack(alignment: .leading, spacing: 12) {
            Toggle(isOn: $draft.introEnabled) {
                VStack(alignment: .leading, spacing: 4) {
                    Text("启用入场动画").font(theme.heading(15))
                    Text("先播放一次入场视频，再切到循环动画。").font(theme.body(13)).foregroundStyle(theme.muted)
                }
            }
            if draft.introEnabled {
                if draft.intro.file == nil { moviePicker("选择入场视频", primary: true) }
                else { sourceInfo(draft.intro, intro: true) }
            }
        }
    }

    private func sourceInfo(_ source: MaterialClip, intro: Bool) -> some View {
        let time = MaterialTimeline.time
        return HStack(spacing: 6) {
            VStack(alignment: .leading, spacing: 2) {
                Text("源 \(Int(source.size.width))×\(Int(source.size.height))，总时长 \(time(source.duration))")
                Text("裁切 \(Int(source.crop.width))×\(Int(source.crop.height)) → H.265 · 720×1280")
                if intro { Text("入场时长 \(time(source.length))") }
                else { Text("选区 \(time(source.start)) - \(time(source.end))") }
            }
            .font(theme.body(12)).foregroundStyle(theme.muted)
            .frame(maxWidth: .infinity, alignment: .leading)
            moviePicker(intro ? "更换入场视频" : "更换视频")
        }
    }

    private var exportProgress: some View {
        VStack(spacing: 4) {
            ProgressView(value: progress)
            HStack {
                Text(stage)
                Text(progress, format: .percent.precision(.fractionLength(0)))
                Spacer()
                Button("取消生成") { work?.cancel() }.frame(minHeight: 44)
            }
        }.padding(.horizontal, 16)
    }

    private func endEditing() {
        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
    }

    private func load(_ copy: @escaping () async throws -> MaterialMovie) {
        guard !busy else { return }
        importing = true
        let forIntro = section == .intro
        Task {
            defer { importing = false; video = nil }
            do {
                let movie = try await copy()
                do {
                    let newClip = try await MaterialClip.load(movie.file)
                    let old = forIntro ? draft.intro.file : draft.loop.file
                    resources.files.insert(movie.file)
                    draft.select(newClip, name: movie.name, forIntro: forIntro)
                    if let old { resources.remove(old) }
                } catch {
                    try? FileManager.default.removeItem(at: movie.file)
                    throw error
                }
            } catch is CancellationError {} catch { issue = error.localizedDescription }
        }
    }

    private func save() {
        guard draft.canExport, !busy else { return }
        endEditing()
        playback.pause()
        animationID = 0
        stage = "正在准备视频"
        progress = 0
        let snapshot = draft
        work = Task {
            defer { work = nil }
            do {
                let item = try await snapshot.create { title, value in stage = title; progress = value }
                playback.stop()
                created(item)
            } catch is CancellationError { stage = "" }
            catch { issue = error.localizedDescription }
        }
    }
}
