import SwiftUI
import CoreText
import AVFoundation
import EPassShared

/// Text layout uses Core Text for local fonts and CJK fallback. Positioning,
/// decorations, animation, palette and dithering come from the shared renderer.
private final class PassGlyphs: NSObject, GlyphRasterizer {
    private var cache: [String: RasterizedLine] = [:]

    private func font(_ role: FontRole, _ px: Int32) -> UIFont {
        let size = CGFloat(px)
        if role == .display { return UIFont(name: "BebasNeue", size: size) ?? .systemFont(ofSize: size) }
        if role == .title {
            let heavy = UIFont.systemFont(ofSize: size, weight: .black)
            if let descriptor = heavy.fontDescriptor.withDesign(.serif) { return UIFont(descriptor: descriptor, size: size) }
            return heavy
        }
        return UIFont.systemFont(ofSize: size)
    }

    private func line(_ text: String, _ role: FontRole, _ px: Int32, _ space: Int32) -> CTLine {
        let input = NSAttributedString(string: text, attributes: [
            .font: font(role, px), .kern: CGFloat(space), .foregroundColor: UIColor.white
        ])
        return CTLineCreateWithAttributedString(input)
    }

    func hasGlyph(cp: Int32, role: FontRole, px: Int32) -> Bool {
        guard cp >= 0x20, cp < 0xf0000, Unicode.Scalar(UInt32(cp)) != nil,
              !(0xe000...0xf8ff).contains(cp), !(0x10000..<0x20000).contains(cp) else { return false }
        return role != .display || cp < 256
    }

    func measureGlyphWidth(cp: Int32, role: FontRole, px: Int32) -> Int32 {
        guard cp >= 0, let scalar = Unicode.Scalar(UInt32(cp)) else { return 0 }
        return measureWidth(text: String(scalar), role: role, px: px, letterSpace: 0)
    }

    func measureWidth(text: String, role: FontRole, px: Int32, letterSpace: Int32) -> Int32 {
        let width = CTLineGetTypographicBounds(line(text, role, px, letterSpace), nil, nil, nil)
        return Int32(max(0, width.rounded()))
    }

    func rasterizeLine(text: String, role: FontRole, px: Int32, letterSpace: Int32) -> RasterizedLine {
        let key = "\(role.ordinal):\(px):\(letterSpace):\(text)"
        if let hit = cache[key] { return hit }
        let textLine = line(text, role, px, letterSpace)
        var ascent: CGFloat = 0, descent: CGFloat = 0
        let advance = CTLineGetTypographicBounds(textLine, &ascent, &descent, nil)
        let width = min(2048, max(1, Int(advance.rounded()) + Int(ceil(Double(px) * 0.2)) + 2))
        let baseline = max(Int(px), Int(ceil(ascent)))
        let height = min(512, baseline + max(Int(ceil(descent)), Int(ceil(Double(px) * 0.35))) + 2)
        var alpha = Data(count: width * height)
        alpha.withUnsafeMutableBytes { bytes in
            guard let context = CGContext(data: bytes.baseAddress, width: width, height: height, bitsPerComponent: 8,
                                          bytesPerRow: width, space: CGColorSpaceCreateDeviceGray(),
                                          bitmapInfo: CGImageAlphaInfo.none.rawValue) else { return }
            context.textPosition = CGPoint(x: 0, y: height - baseline)
            CTLineDraw(textLine, context)
        }
        let result = ApplePassRenderer.companion.line(width: Int32(width), height: Int32(height),
                                                      baseline: Int32(baseline), alpha: alpha)
        if cache.count >= 256 { cache.removeAll(keepingCapacity: true) }
        cache[key] = result
        return result
    }
}

private struct PassPreviewFrame {
    let pixels: CGImage
    let offset: CGFloat
}

/// One session per draft revision. Never mutate its C8 state from the main actor.
private actor PassPreviewRenderer {
    private let engine = ApplePassRenderer()
    private static let assets: [String: Data] = {
        let names = ["ak_bar", "btm_left_bar", "top_left_rect", "top_left_rhodes", "top_right_bar", "top_right_arrow"]
        var result = [String: Data]()
        for name in names {
            let file = name + "_2x"
            if let url = Bundle.main.url(forResource: file, withExtension: "c8", subdirectory: "c8") {
                result[file + ".c8"] = try? Data(contentsOf: url)
            }
        }
        return result
    }()

    func prepare(_ draft: MaterialOverlay, name: String, detail: String) throws {
        for (key, _) in draft.type.imageKeys {
            try Task.checkCancellation()
            if draft.customImage && key != "image" { continue }
            guard let image = draft.preparedMark(key)?.cgImage else { continue }
            let width = image.width, height = image.height
            var data = Data(count: width * height * 4)
            try data.withUnsafeMutableBytes { bytes in
                guard let context = CGContext(data: bytes.baseAddress, width: width, height: height,
                                              bitsPerComponent: 8, bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
                                              bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue)
                else { throw MaterialError("无法建立叠加图画布") }
                context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
                // Android Bitmap.getPixels and the C8 quantizer consume straight alpha.
                let channels = bytes.bindMemory(to: UInt8.self)
                for i in stride(from: 0, to: bytes.count, by: 4) {
                    let alpha = Int(channels[i + 3])
                    if alpha == 0 || alpha == 255 { continue }
                    for c in i..<(i + 3) {
                        channels[c] = UInt8(clamping: (Int(channels[c]) * 255 + alpha / 2) / alpha)
                    }
                }
            }
            try engine.addImage(key: key, width: Int32(width), height: Int32(height), argb: data)
        }
        let rgb = Int64(draft.accent.materialHex.dropFirst(), radix: 16) ?? 0xffffff
        try engine.prepare(template: draft.type.token, text: draft.optionsText, color: 0xff000000 | rgb,
                           rating: Int32(draft.rating), opaque: draft.opaque, durationMs: Int64(draft.duration),
                           name: name, description: detail, assets: Self.assets, raster: PassGlyphs())
    }

    func frame(_ microseconds: Int64) throws -> PassPreviewFrame? {
        try Task.checkCancellation()
        return try autoreleasepool {
            guard let bytes = try engine.frame(elapsedUs: microseconds, exitMs: -1) else { return nil }
            let format = CGBitmapInfo.byteOrder32Little.union(CGBitmapInfo(rawValue: CGImageAlphaInfo.first.rawValue))
            guard bytes.count == 720 * 1280 * 4, let provider = CGDataProvider(data: bytes as CFData),
                  let frame = CGImage(width: 720, height: 1280, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: 720 * 4,
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: format, provider: provider, decode: nil,
                                      shouldInterpolate: true, intent: .defaultIntent) else { throw MaterialError("无法生成叠加图") }
            return PassPreviewFrame(pixels: frame, offset: CGFloat(engine.offsetY) / 1280)
        }
    }
}

struct MaterialPassPreview: View {
    let overlay: MaterialOverlay
    let name: String
    let detail: String
    let animationID: Int
    @ObservedObject var playback: MaterialPlayback
    let start: Double
    @Environment(\.scenePhase) private var scene
    @State private var renderer: PassPreviewRenderer?
    @State private var frame: PassPreviewFrame?
    @State private var issue: String?
    @State private var loading = false

    private struct Revision: Equatable {
        let overlay: MaterialOverlay
        let name: String
        let detail: String
    }

    /// The player clock stays out of task identity. A seek or a loop changes
    /// only the next frame, without rebuilding the C8 assets or glyph cache.
    private struct Animation: Equatable {
        let renderer: ObjectIdentifier?
        let playing: Bool
        let manual: Int
        let active: Bool
        let start: Double
    }

    var body: some View {
        GeometryReader { bounds in
            ZStack {
                if let frame {
                    Image(decorative: frame.pixels, scale: 1).resizable()
                        .frame(width: bounds.size.width, height: bounds.size.height)
                        .offset(y: frame.offset * bounds.size.height)
                }
                if loading { ProgressView().tint(.white).padding(6).background(.black.opacity(0.5)) }
                if let issue {
                    Text(issue).font(.footnote).foregroundColor(.white).padding(6).background(.black.opacity(0.85))
                }
            }.frame(width: bounds.size.width, height: bounds.size.height).clipped()
        }
        .task(id: Revision(overlay: overlay, name: name, detail: detail)) {
            renderer = nil
            loading = false
            issue = nil
            guard !overlay.customImage || overlay.images["image"] != nil else {
                frame = nil
                return
            }
            do {
                try await Task.sleep(nanoseconds: 120_000_000)
                loading = true
                let session = PassPreviewRenderer()
                try await session.prepare(overlay, name: name, detail: detail)
                try Task.checkCancellation()
                renderer = session
                loading = false
            } catch {
                guard !Task.isCancelled else { return }
                frame = nil
                issue = error.localizedDescription
                loading = false
            }
        }
        .task(id: Animation(renderer: renderer.map(ObjectIdentifier.init), playing: playback.playing,
                            manual: animationID, active: scene == .active, start: start)) {
            guard let renderer, scene == .active else { return }
            do {
                try await animate(renderer, followingVideo: playback.playing)
            } catch {
                if !Task.isCancelled { issue = error.localizedDescription }
            }
        }
    }

    @MainActor private func animate(_ session: PassPreviewRenderer, followingVideo: Bool) async throws {
        let image = overlay.type == .image
        let resting: Int64 = image ? Int64(max(1, overlay.duration)) * 1000 : 3_000_000
        if !followingVideo && animationID == 0 {
            let output = try await session.frame(resting)
            try Task.checkCancellation()
            frame = output
            return
        }

        let step: Int64 = image ? 20_000 : 1_000_000 / 30
        let appears = Double(max(1, overlay.appearance)) / 1000
        let origin = ProcessInfo.processInfo.systemUptime
        var last: Int64?
        while !Task.isCancelled {
            let tick = ProcessInfo.processInfo.systemUptime
            let elapsed: Double
            if followingVideo {
                let position = playback.player.currentTime().seconds
                elapsed = (position.isFinite ? position : playback.position) - start - appears
            } else {
                // Manual preview starts directly at the entrance, even when
                // the actual overlay has a long delay in the loop.
                elapsed = tick - origin
            }
            if elapsed < 0 || !elapsed.isFinite {
                if frame != nil { frame = nil }
                last = nil
            } else {
                let time = Int64(elapsed * 1_000_000) / step * step
                let target = image ? min(time, resting) : time
                if target != last {
                    let output = try await session.frame(target)
                    try Task.checkCancellation()
                    frame = output
                    last = target
                }
                if image && target == resting && !followingVideo { return }
            }
            let delay = tick + Double(step) / 1_000_000 - ProcessInfo.processInfo.systemUptime
            try await Task.sleep(nanoseconds: UInt64(max(0.001, delay) * 1_000_000_000))
        }
    }
}
