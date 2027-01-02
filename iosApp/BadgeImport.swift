import SwiftUI
import PhotosUI
import EPassShared

struct BadgeImportButton: View {
    let title: String
    let done: (BadgePixels) -> Void
    @State private var selection: PhotosPickerItem?
    @State private var source: Source?
    @State private var failed = false
    @State private var loading = false

    private struct Source: Identifiable {
        let id = UUID()
        let image: UIImage
    }

    var body: some View {
        PhotosPicker(selection: $selection, matching: .images) {
            Label(loading ? "读取中…" : title, systemImage: "photo.badge.plus").frame(minHeight: 48)
        }
        .disabled(loading)
        .task(id: selection) {
            guard let selection else { return }
            loading = true
            defer { loading = false; self.selection = nil }
            do {
                guard let data = try await selection.loadTransferable(type: Data.self),
                      let file = CGImageSourceCreateWithData(data as CFData, nil),
                      let thumbnail = CGImageSourceCreateThumbnailAtIndex(file, 0, [
                        kCGImageSourceThumbnailMaxPixelSize: 2048,
                        kCGImageSourceCreateThumbnailFromImageAlways: true,
                        kCGImageSourceCreateThumbnailWithTransform: true
                      ] as CFDictionary) else { failed = true; return }
                source = Source(image: UIImage(cgImage: thumbnail))
            } catch { if !Task.isCancelled { failed = true } }
        }
        .fullScreenCover(item: $source) { source in BadgeCrop(image: source.image, done: done) }
        .alert("无法导入图片，原图案已保留。", isPresented: $failed) { Button("确定") {} }
    }
}

private struct BadgeCrop: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.nextTheme) private var theme
    let image: UIImage
    let done: (BadgePixels) -> Void
    @State private var angle = 0
    @State private var fit = false
    @State private var zoom: CGFloat = 1
    @State private var offset = CGSize.zero
    @GestureState private var drag = CGSize.zero
    @GestureState private var pinch: CGFloat = 1
    @State private var failed = false

    var body: some View {
        VStack(spacing: 12) {
            HStack {
                Button("取消") { dismiss() }.frame(minWidth: 48, minHeight: 48)
                Spacer()
                SectionHeading("裁剪徽章")
                Spacer()
                Button("完成") {
                    if let badge = makeBadge() { done(badge); dismiss() }
                    else { failed = true }
                }.frame(minWidth: 48, minHeight: 48)
            }
            GeometryReader { proxy in
                let side = min(proxy.size.width, proxy.size.height)
                let scale = zoomFactor(zoom * pinch)
                let frame = size(scale)
                let shift = position(drag, side: side, zoom: scale)
                ZStack {
                    Color.black
                    Image(uiImage: image).resizable()
                        .frame(width: frame.width * side, height: frame.height * side)
                        .rotationEffect(.degrees(Double(angle) * 90))
                        .offset(x: shift.width * side, y: shift.height * side)
                }
                .frame(width: side, height: side).clipped().contentShape(Rectangle())
                .gesture(DragGesture().updating($drag) { value, state, _ in state = value.translation }
                    .onEnded { offset = position($0.translation, side: side, zoom: zoom) })
                .simultaneousGesture(MagnificationGesture().updating($pinch) { value, state, _ in state = value }
                    .onEnded { zoom = zoomFactor(zoom * $0); offset = position(.zero, side: side, zoom: zoom) })
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            Text("拖移取景，双指缩放。图片将转换为 32 × 32 四色徽章。")
                .font(theme.body(13)).foregroundStyle(theme.muted)
            HStack {
                Button { angle = (angle + 1) % 4; reset() } label: { Label("旋转", systemImage: "rotate.right") }
                Spacer()
                Button(fit ? "铺满裁剪" : "完整显示") { fit.toggle(); reset() }
                Spacer()
                Button("复位") { angle = 0; fit = false; reset() }
            }.frame(minHeight: 48)
        }
        .padding(.horizontal, 20).streetStyle()
        .alert("无法导入图片，请重试", isPresented: $failed) { Button("确定") {} }
    }

    private func reset() { zoom = 1; offset = .zero }
    private func zoomFactor(_ value: CGFloat) -> CGFloat { max(1, min(12, value)) }

    private func size(_ zoom: CGFloat) -> CGSize {
        let s = image.size
        let factor = zoom / (fit ? max(s.width, s.height) : min(s.width, s.height))
        return CGSize(width: s.width * factor, height: s.height * factor)
    }

    private func position(_ delta: CGSize, side: CGFloat, zoom: CGFloat) -> CGSize {
        let s = size(zoom)
        func shift(_ value: CGFloat, _ dim: CGFloat) -> CGFloat {
            let limit = max(0, (dim - 1) / 2)
            return min(limit, max(-limit, value))
        }
        return CGSize(width: shift(offset.width + delta.width / max(1, side), angle % 2 == 0 ? s.width : s.height),
                      height: shift(offset.height + delta.height / max(1, side), angle % 2 == 0 ? s.height : s.width))
    }

    private func makeBadge() -> BadgePixels? {
        var pixels = [UInt32](repeating: 0, count: 1024)
        let rendered = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let ctx = CGContext(data: buffer.baseAddress, width: 32, height: 32, bitsPerComponent: 8, bytesPerRow: 128,
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue |
                                      CGImageAlphaInfo.premultipliedFirst.rawValue), let source = image.cgImage else { return false }
            ctx.setFillColor(UIColor.black.cgColor)
            ctx.fill(CGRect(x: 0, y: 0, width: 32, height: 32))
            ctx.translateBy(x: 16 + offset.width * 32, y: 16 - offset.height * 32)
            ctx.rotate(by: -CGFloat(angle) * .pi / 2)
            ctx.interpolationQuality = .high
            let s = size(zoom)
            ctx.draw(source, in: CGRect(x: -s.width * 16, y: -s.height * 16, width: s.width * 32, height: s.height * 32))
            return true
        }
        guard rendered else { return nil }
        let argb = KotlinIntArray(size: 1024)
        for i in pixels.indices { argb.set(index: Int32(i), value: Int32(bitPattern: pixels[i])) }
        let indexed = BootLogo.companion.index(pixels: argb, colors: 4, block: 15)
        var badge = BadgePixels().cleared
        for i in 0..<4 {
            let rgb = Int32(i) < indexed.palette.size ? indexed.palette.get(index: Int32(i)) : 0
            badge[color: i] = UInt16((rgb >> 8) & 0xf800 | (rgb >> 5) & 0x7e0 | (rgb >> 3) & 31)
        }
        for i in 0..<1024 {
            let position = (i / 32 * 480 + i % 32) * 15
            badge[i] = Int(indexed.indices.get(index: Int32(position)))
        }
        return badge
    }
}
