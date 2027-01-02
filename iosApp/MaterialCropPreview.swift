import SwiftUI
import AVFoundation

/// Match the editor's full-source preview to the orientation used for export.
struct MaterialCropPreview: View {
    @Binding var clip: MaterialClip
    @ObservedObject var playback: MaterialPlayback
    let overlay: MaterialOverlay?
    let title: String
    let detail: String
    let animationID: Int

    var body: some View {
        GeometryReader { bounds in
            let video = AVMakeRect(aspectRatio: clip.size, insideRect: CGRect(origin: .zero, size: bounds.size))
            let scale = video.width / clip.size.width
            let box = clip.crop.applying(CGAffineTransform(scaleX: scale, y: scale))
                .offsetBy(dx: video.minX, dy: video.minY)
            ZStack {
                SourcePlayer(clip: $clip, player: playback.player)
                if let overlay, overlay.type != .none, box.width > 1, box.height > 1 {
                    MaterialPassPreview(overlay: overlay, name: title, detail: detail,
                                        animationID: animationID, playback: playback, start: clip.start)
                        .frame(width: box.width, height: box.height)
                        .position(x: box.midX, y: box.midY)
                        .allowsHitTesting(false)
                }
                Canvas { context, size in
                    var shade = Path(CGRect(origin: .zero, size: size))
                    shade.addRect(box)
                    context.fill(shade, with: .color(.black.opacity(0.60)), style: FillStyle(eoFill: true))
                    var grid = Path()
                    for amount in [1.0 / 3.0, 2.0 / 3.0] {
                        let x = box.minX + box.width * amount, y = box.minY + box.height * amount
                        grid.move(to: CGPoint(x: x, y: box.minY))
                        grid.addLine(to: CGPoint(x: x, y: box.maxY))
                        grid.move(to: CGPoint(x: box.minX, y: y))
                        grid.addLine(to: CGPoint(x: box.maxX, y: y))
                    }
                    context.stroke(grid, with: .color(.white.opacity(0.40)), lineWidth: 1)
                    context.stroke(Path(box), with: .color(Color(red: 1, green: 193/255, blue: 7/255)), lineWidth: 3)
                }
                .allowsHitTesting(false)
            }
            .clipped()
        }
        .background(.black)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("视频裁剪框")
        .accessibilityValue("\(Int(clip.crop.width)) × \(Int(clip.crop.height))")
        .accessibilityHint("拖动取景框，双指捏合调整大小，轻点两下恢复居中")
        .accessibilityAdjustableAction { direction in
            clip.zoom = max(1, min(4, clip.zoom + (direction == .increment ? 0.25 : -0.25)))
        }
        .accessibilityAction(named: "向左移") { clip.x = max(0, clip.x - 0.05) }
        .accessibilityAction(named: "向右移") { clip.x = min(1, clip.x + 0.05) }
        .accessibilityAction(named: "向上移") { clip.y = max(0, clip.y - 0.05) }
        .accessibilityAction(named: "向下移") { clip.y = min(1, clip.y + 0.05) }
        .accessibilityAction(named: "重置裁剪") { clip.centerCrop() }
    }
}

extension MaterialClip {
    mutating func centerCrop() {
        zoom = 1
        x = 0.5
        y = 0.5
    }
}

private struct SourcePlayer: UIViewRepresentable {
    @Binding var clip: MaterialClip
    let player: AVPlayer

    final class Surface: UIView, UIGestureRecognizerDelegate {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var video: AVPlayerLayer { layer as! AVPlayerLayer }
        var target: Binding<MaterialClip>?

        override init(frame: CGRect) {
            super.init(frame: frame)
            video.videoGravity = .resizeAspect
            let pan = UIPanGestureRecognizer(target: self, action: #selector(panCrop(_:)))
            let pinch = UIPinchGestureRecognizer(target: self, action: #selector(resize(_:)))
            pan.delegate = self
            pinch.delegate = self
            let reset = UITapGestureRecognizer(target: self, action: #selector(centerCrop))
            reset.numberOfTapsRequired = 2
            addGestureRecognizer(pan)
            addGestureRecognizer(pinch)
            addGestureRecognizer(reset)
        }
        required init?(coder: NSCoder) { nil }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
            otherGestureRecognizer.view === self
        }

        @objc private func panCrop(_ recognizer: UIPanGestureRecognizer) {
            let delta = recognizer.translation(in: self)
            recognizer.setTranslation(.zero, in: self)
            target?.wrappedValue.adjustCrop(translation: CGSize(width: delta.x, height: delta.y),
                                            scale: 1, viewport: bounds.size)
        }

        @objc private func resize(_ recognizer: UIPinchGestureRecognizer) {
            target?.wrappedValue.adjustCrop(translation: .zero, scale: recognizer.scale, viewport: bounds.size)
            recognizer.scale = 1
        }

        @objc private func centerCrop() { target?.wrappedValue.centerCrop() }
    }

    func makeUIView(context: Context) -> Surface { Surface(frame: .zero) }

    func updateUIView(_ view: Surface, context: Context) {
        if view.video.player !== player { view.video.player = player }
        view.target = $clip
        view.isUserInteractionEnabled = context.environment.isEnabled
    }

    static func dismantleUIView(_ view: Surface, coordinator: ()) {
        view.video.player = nil
        view.target = nil
    }
}
