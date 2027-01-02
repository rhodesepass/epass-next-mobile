import SwiftUI
import PhotosUI
import ImageIO
import UniformTypeIdentifiers

struct DisplaySource: Identifiable {
    let id = UUID()
    let image: UIImage
    var crop = DisplayFrame()

    static func decode(_ data: Data, maxPixels: Int = 4096) throws -> UIImage {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: maxPixels,
                kCGImageSourceShouldCacheImmediately: true
              ] as CFDictionary) else { throw PassIssue("无法读取这张图片，请另选图片。") }
        return UIImage(cgImage: image)
    }
}

struct DisplayFrame {
    var rotation = 0
    var zoom: CGFloat = 1
    var offset = CGSize.zero
    var fit = false

    private func drawnSize(source: CGSize, target: CGSize) -> CGSize {
        let oriented = rotation.isMultiple(of: 2) ? source : CGSize(width: source.height, height: source.width)
        let sx = target.width / oriented.width, sy = target.height / oriented.height
        let ratio = fit ? min(sx, sy) : max(sx, sy) * zoom
        return CGSize(width: source.width * ratio, height: source.height * ratio)
    }

    func placement(source: CGSize, target: CGSize) -> CGRect {
        let size = drawnSize(source: source, target: target)
        let oriented = rotation.isMultiple(of: 2) ? size : CGSize(width: size.height, height: size.width)
        let xMax = max(0, (oriented.width - target.width) / 2)
        let yMax = max(0, (oriented.height - target.height) / 2)
        let dx = max(-xMax, min(xMax, offset.width * target.width))
        let dy = max(-yMax, min(yMax, offset.height * target.height))
        return CGRect(x: (target.width - size.width) / 2 + dx, y: (target.height - size.height) / 2 + dy,
                      width: size.width, height: size.height)
    }

    mutating func bound(source: CGSize, target: CGSize) {
        let box = placement(source: source, target: target)
        offset = CGSize(width: box.midX / target.width - 0.5, height: box.midY / target.height - 0.5)
    }

    func render(_ image: UIImage, size: CGSize, transparent: Bool = false) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = !transparent
        let box = placement(source: image.size, target: size)
        return UIGraphicsImageRenderer(size: size, format: format).image { renderer in
            let ctx = renderer.cgContext
            if !transparent {
                ctx.setFillColor(UIColor.black.cgColor)
                ctx.fill(CGRect(origin: .zero, size: size))
            }
            ctx.translateBy(x: box.midX, y: box.midY)
            ctx.rotate(by: CGFloat(rotation) * .pi / 2)
            ctx.interpolationQuality = .high
            image.draw(in: CGRect(x: -box.width / 2, y: -box.height / 2, width: box.width, height: box.height))
        }
    }
}

/// The crop candidate is independent from the confirmed image until Done.
struct DisplayImport: View {
    let title: String
    let output: CGSize
    let preferred: DisplaySource?
    var transparent = false
    var cropImage = true
    let save: (DisplaySource, UIImage) -> Void
    @State private var pick: PhotosPickerItem?
    @State private var importing = false
    @State private var candidate: DisplaySource?
    @State private var loading = false
    @State private var issue: String?

    var body: some View {
        VStack(spacing: 4) {
            HStack(spacing: 14) {
                if loading {
                    ProgressView()
                } else {
                    PhotosPicker(selection: $pick, matching: .images) {
                        Text(title).frame(minHeight: 44)
                    }
                    Button { importing = true } label: {
                        Image(systemName: "folder").frame(minWidth: 40, minHeight: 44)
                    }.accessibilityLabel("从文件选择图片")
                }
            }
            if let preferred {
                Button("重新裁剪") { candidate = preferred }.frame(minHeight: 44).disabled(loading)
            }
        }
        .task(id: pick) {
            guard let pick else { return }
            await read {
                guard let raw = try await pick.loadTransferable(type: Data.self) else { throw PassIssue("未能读取照片") }
                return raw
            }
            self.pick = nil
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.image]) { result in
            Task {
                await read {
                    let url = try result.get()
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    return try Data(contentsOf: url, options: .mappedIfSafe)
                }
            }
        }
        .fullScreenCover(item: $candidate) { source in
            DisplayCrop(source: source, output: output, transparent: transparent, save: save)
        }
        .alert("选图失败", isPresented: Binding(get: { issue != nil }, set: { if !$0 { issue = nil } })) {
            Button("好") {}
        } message: { Text(issue ?? "") }
    }

    private func read(_ source: @escaping () async throws -> Data) async {
        loading = true
        defer { loading = false }
        do {
            let bytes = try await source()
            let image = try await Task.detached(priority: .userInitiated) { try DisplaySource.decode(bytes) }.value
            try Task.checkCancellation()
            let selected = DisplaySource(image: image)
            if cropImage { candidate = selected }
            else { save(selected, image) }
        } catch { if !Task.isCancelled { issue = error.localizedDescription } }
    }
}

private struct DisplayCrop: View {
    let source: DisplaySource
    let output: CGSize
    let transparent: Bool
    let save: (DisplaySource, UIImage) -> Void
    @State private var crop: DisplayFrame
    @GestureState private var drag: CGSize = .zero
    @GestureState private var magnification: CGFloat = 1
    @Environment(\.dismiss) private var dismiss
    @Environment(\.nextTheme) private var theme

    init(source: DisplaySource, output: CGSize, transparent: Bool, save: @escaping (DisplaySource, UIImage) -> Void) {
        self.source = source
        self.output = output
        self.transparent = transparent
        self.save = save
        _crop = State(initialValue: source.crop)
    }

    private var image: UIImage { source.image }
    private var ratio: CGFloat { output.width / output.height }

    var body: some View {
        VStack(spacing: 10) {
            HStack {
                Button("取消") { dismiss() }.frame(minHeight: 48)
                Spacer()
                Text("裁剪图片").font(theme.heading())
                Spacer()
                Button("完成") {
                    var result = source
                    result.crop = crop
                    save(result, crop.render(image, size: output, transparent: transparent))
                    dismiss()
                }.frame(minHeight: 48)
            }
            GeometryReader { geo in
                let wide = geo.size.width > geo.size.height * 1.2
                let layout = wide ? AnyLayout(HStackLayout(spacing: 18)) : AnyLayout(VStackLayout(spacing: 18))
                layout {
                    Color.black.aspectRatio(ratio, contentMode: .fit)
                        .overlay {
                            GeometryReader { proxy in
                                editor(proxy.size)
                            }
                        }
                        .clipped()
                        .overlay(Rectangle().strokeBorder(theme.rule))
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                    ScrollView { controls }.frame(width: wide ? min(320, geo.size.width * 0.46) : nil,
                                                 height: wide ? nil : min(185, geo.size.height * 0.4))
                }
            }
        }
        .tint(theme.accent).padding(.horizontal, 20)
        .background(theme.page.ignoresSafeArea()).foregroundStyle(theme.ink)
    }

    private var controls: some View {
        VStack(spacing: 10) {
            Picker("填充方式", selection: $crop.fit) {
                Text("铺满裁剪").tag(false)
                Text(transparent ? "完整显示补透明边" : "完整显示补黑边").tag(true)
            }.pickerStyle(.segmented)
            HStack {
                Button { crop.rotation = (crop.rotation + 3) % 4; crop.offset = .zero } label: {
                    Image(systemName: "rotate.left").frame(width: 48, height: 48)
                }.accessibilityLabel("向左旋转")
                Spacer()
                Button("重置") { crop = DisplayFrame() }
                Spacer()
                Button { crop.rotation = (crop.rotation + 1) % 4; crop.offset = .zero } label: {
                    Image(systemName: "rotate.right").frame(width: 48, height: 48)
                }.accessibilityLabel("向右旋转")
            }
            if !crop.fit {
                Slider(value: $crop.zoom, in: 1...6)
                    .accessibilityLabel("缩放").onChange(of: crop.zoom) { _ in crop.bound(source: image.size, target: output) }
            }
            Text("\(Int(output.width)) × \(Int(output.height))" + (crop.fit ? "" : "  ·  拖动取景，双指缩放"))
                .font(theme.body(14)).foregroundStyle(theme.muted)
        }
    }

    private func editor(_ size: CGSize) -> some View {
        let frame = changed(size, drag, magnification)
        let box = frame.placement(source: image.size, target: size)
        return Color.black
            .overlay {
                if transparent {
                    Canvas { context, area in
                        for x in stride(from: 0, to: Int(area.width), by: 12) {
                            for y in stride(from: 0, to: Int(area.height), by: 12) {
                                let square = CGRect(x: x, y: y, width: 12, height: 12)
                                context.fill(Path(square), with: .color(.white.opacity((x + y) % 24 == 0 ? 0.4 : 0.6)))
                            }
                        }
                    }
                }
            }
            .overlay {
                Image(uiImage: image).resizable().frame(width: box.width, height: box.height)
                    .rotationEffect(.degrees(Double(crop.rotation * 90))).position(x: box.midX, y: box.midY)
            }
            .contentShape(Rectangle())
            .gesture(
                DragGesture().updating($drag) { value, state, _ in state = value.translation }
                    .onEnded { value in crop = changed(size, value.translation, 1) }
            )
            .simultaneousGesture(
                MagnificationGesture().updating($magnification) { value, state, _ in state = value }
                    .onEnded { value in crop = changed(size, .zero, value) }
            )
            .allowsHitTesting(!crop.fit)
    }

    private func changed(_ size: CGSize, _ translation: CGSize, _ amount: CGFloat) -> DisplayFrame {
        guard !crop.fit && size.width > 0 && size.height > 0 else { return crop }
        var frame = crop
        frame.zoom = min(6, max(1, crop.zoom * amount))
        frame.offset.width += translation.width / size.width
        frame.offset.height += translation.height / size.height
        frame.bound(source: image.size, target: size)
        return frame
    }
}
