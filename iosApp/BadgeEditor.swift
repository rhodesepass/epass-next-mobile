import SwiftUI

private enum Brush: String, CaseIterable {
    case pen = "画笔", line = "直线", fill = "填充", picker = "取色", eraser = "橡皮"
    var symbol: String {
        switch self {
        case .pen: return "pencil"
        case .line: return "line.diagonal"
        case .fill: return "paintbrush.fill"
        case .picker: return "eyedropper"
        case .eraser: return "eraser"
        }
    }
}

private struct Viewport {
    var scale: CGFloat = 1
    var origin = CGPoint.zero

    mutating func transform(_ from: CGPoint, _ to: CGPoint, factor: CGFloat) {
        let next = min(12, max(1, scale * factor))
        origin.x = max(1 - next, min(0, to.x - (from.x - origin.x) * next / scale))
        origin.y = max(1 - next, min(0, to.y - (from.y - origin.y) * next / scale))
        scale = next
    }

    func cell(_ point: CGPoint) -> Int {
        let x = min(31, max(0, Int((point.x - origin.x) * 32 / scale)))
        let y = min(31, max(0, Int((point.y - origin.y) * 32 / scale)))
        return y * 32 + x
    }
}

/// Single-finger strokes are only committed on release. A second finger converts
/// the whole gesture to pan and zoom, dropping the tentative first pixel.
private struct BadgeCanvas: UIViewRepresentable {
    let tool: Brush
    let color: Int
    let grid, mirrorX, mirrorY: Bool
    let image: BadgePixels
    @Binding var preview: BadgePixels?
    @Binding var viewport: Viewport
    let commit: (BadgePixels) -> Void
    let pick: (Int) -> Void

    func makeUIView(context: Context) -> Surface { Surface(canvas: self) }
    func updateUIView(_ view: Surface, context: Context) {
        view.canvas = self
        view.setNeedsDisplay()
    }

    final class Surface: UIView {
        var canvas: BadgeCanvas
        private var stroke: BadgePixels?
        private var first = 0, last = 0
        private var transforming = false

        init(canvas: BadgeCanvas) {
            self.canvas = canvas
            super.init(frame: .zero)
            contentMode = .redraw
            isMultipleTouchEnabled = true
            isAccessibilityElement = true
            accessibilityLabel = "32 × 32 像素画布"
            accessibilityTraits = .allowsDirectInteraction
        }
        required init?(coder: NSCoder) { nil }

        override func draw(_ rect: CGRect) {
            guard let context = UIGraphicsGetCurrentContext() else { return }
            let area = canvas.viewport
            let side = bounds.width * area.scale
            let x = bounds.width * area.origin.x, y = bounds.height * area.origin.y
            let step = side / 32
            context.interpolationQuality = .none
            UIImage(cgImage: (stroke ?? canvas.image).bitmap).draw(in: CGRect(x: x, y: y, width: side, height: side))
            for i in 1...31 {
                let major = i % 8 == 0
                let ink = UIColor.systemGray.withAlphaComponent(major ? 0.6 : 0.3)
                for vertical in [false, true] {
                    let axis = i == 16 && (vertical ? canvas.mirrorX : canvas.mirrorY)
                    guard canvas.grid || axis else { continue }
                    context.setStrokeColor((axis ? UIColor.systemOrange : ink).cgColor)
                    context.setLineWidth(axis ? 1 : (major ? 0.75 : 1 / contentScaleFactor))
                    let px = x + step * CGFloat(i), py = y + step * CGFloat(i)
                    context.move(to: vertical ? CGPoint(x: px, y: 0) : CGPoint(x: 0, y: py))
                    context.addLine(to: vertical ? CGPoint(x: px, y: bounds.height) : CGPoint(x: bounds.width, y: py))
                    context.strokePath()
                }
            }
            if stroke != nil {
                let cell = CGRect(x: x + CGFloat(last % 32) * step, y: y + CGFloat(last / 32) * step, width: step, height: step)
                context.setStrokeColor(UIColor.black.cgColor)
                context.stroke(cell, width: 2)
                context.setStrokeColor(UIColor.white.cgColor)
                context.stroke(cell, width: 1)
            }
        }

        private func unit(_ p: CGPoint) -> CGPoint {
            CGPoint(x: p.x / max(1, bounds.width), y: p.y / max(1, bounds.height))
        }

        private func paint(_ cell: Int) {
            var next = (canvas.tool == .pen || canvas.tool == .eraser) ? stroke ?? canvas.image : canvas.image
            let masks = (canvas.mirrorX ? [0, 31] : [0]).flatMap { canvas.mirrorY ? [$0, $0 ^ 992] : [$0] }
            for mask in masks {
                let target = cell ^ mask
                switch canvas.tool {
                case .pen, .eraser: next.line(from: last ^ mask, to: target, color: canvas.tool == .eraser ? 0 : canvas.color)
                case .line: next.line(from: first ^ mask, to: target, color: canvas.color)
                case .fill: next.fill(target, color: canvas.color)
                case .picker: break
                }
            }
            last = cell
            stroke = next
            canvas.preview = next
            setNeedsDisplay()
        }

        private func clear() {
            stroke = nil
            canvas.preview = nil
            setNeedsDisplay()
        }

        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
            guard let firstTouch = touches.first else { return }
            transforming = (event?.touches(for: self)?.count ?? 1) > 1
            if transforming { clear(); return }
            first = canvas.viewport.cell(unit(firstTouch.location(in: self)))
            last = first
            paint(first)
        }

        override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
            if transforming {
                guard let points = event?.touches(for: self)?.filter({ $0.phase == .moved || $0.phase == .stationary }),
                      points.count == 2 else { return }
                let pair = Array(points)
                func center(_ p: CGPoint, _ q: CGPoint) -> CGPoint {
                    unit(CGPoint(x: (p.x + q.x) / 2, y: (p.y + q.y) / 2))
                }
                let a = pair[0].previousLocation(in: self), b = pair[1].previousLocation(in: self)
                let c = pair[0].location(in: self), d = pair[1].location(in: self)
                let factor = hypot(c.x - d.x, c.y - d.y) / max(1, hypot(a.x - b.x, a.y - b.y))
                canvas.viewport.transform(center(a, b), center(c, d), factor: factor)
                setNeedsDisplay()
            } else if let finger = touches.first, stroke != nil {
                let cell = canvas.viewport.cell(unit(finger.location(in: self)))
                if cell != last { paint(cell) }
            }
        }

        override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
            defer { clear() }
            guard !transforming, let stroke else { return }
            if canvas.tool == .picker { canvas.pick(canvas.image[last]) } else { canvas.commit(stroke) }
        }
        override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) { clear() }
    }
}

struct BadgeEditor: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var library = BadgeLibrary.shared
    private let initial: BadgePixels
    private let saveToLibrary: Bool
    private let done: (BadgePixels) -> Void
    @State private var history: BadgeHistory
    @State private var preview: BadgePixels?
    @State private var viewport = Viewport()
    @State private var brush = Brush.pen
    @State private var selected = 2
    @State private var grid = true
    @State private var mirrorX = false
    @State private var mirrorY = false
    @State private var discard = false
    @State private var choosing = false
    @State private var saving = false
    @State private var tuning = false
    @State private var duplicate = false

    init(initial: BadgePixels, saveToLibrary: Bool, done: @escaping (BadgePixels) -> Void) {
        self.initial = initial
        self.saveToLibrary = saveToLibrary
        self.done = done
        _history = State(initialValue: BadgeHistory(initial))
    }

    private var image: BadgePixels { preview ?? history.current }
    private var unchanged: Bool { history.current.expanded == initial.expanded }
    private var result: BadgePixels { unchanged ? initial : history.current }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button("取消") { if unchanged { dismiss() } else { discard = true } }.frame(minWidth: 48, minHeight: 48)
                Spacer()
                Text("像素画编辑器").font(theme.heading())
                Spacer()
                Button(saveToLibrary ? "下一步" : "完成") {
                    if !saveToLibrary { done(result) }
                    else if library.find(result) != nil { duplicate = true }
                    else { saving = true }
                }.frame(minWidth: 56, minHeight: 48).disabled(preview != nil)
            }
            theme.rule.frame(height: 1)
            GeometryReader { proxy in
                if proxy.size.width > proxy.size.height {
                    HStack(spacing: 16) {
                        canvas.frame(maxWidth: .infinity, maxHeight: .infinity)
                        ScrollView { actions; controls }.frame(width: proxy.size.width * 0.5)
                    }
                } else {
                    VStack(spacing: 8) {
                        actions
                        canvas.frame(maxWidth: .infinity, maxHeight: .infinity)
                        controls
                    }
                }
            }
        }
        .padding(.horizontal, 16).streetStyle()
        .sheet(isPresented: $saving) { BadgeSaveView(icon: result) { done(result) } }
        .sheet(isPresented: $tuning) {
            BadgeColorEditor(color: image.swatch(selected), slot: selected) { value in
                var next = image
                next[color: selected] = value
                history.commit(next)
            }
        }
        .fullScreenCover(isPresented: $choosing) {
            BadgePicker(selected: image, inCanvas: true, onPick: replace)
        }
        .alert("放弃这次修改？", isPresented: $discard) {
            Button("继续编辑", role: .cancel) {}
            Button("放弃修改", role: .destructive) { dismiss() }
        }
        .alert("徽章已在库中", isPresented: $duplicate) {
            Button("继续绘制", role: .cancel) {}
            Button("返回徽章库") { dismiss() }
        } message: { Text("相同图案已保存为「\(library.find(result)?.name ?? "")」。") }
    }

    private func replace(_ icon: BadgePixels) {
        history.commit(icon)
        viewport = Viewport()
        brush = .pen
    }

    private var canvas: some View {
        BadgeCanvas(tool: brush, color: selected, grid: grid, mirrorX: mirrorX, mirrorY: mirrorY,
                    image: history.current, preview: $preview, viewport: $viewport,
                    commit: { history.commit($0) }, pick: { selected = $0; brush = .pen })
            .aspectRatio(1, contentMode: .fit)
            .overlay(Rectangle().strokeBorder(theme.rule).allowsHitTesting(false))
    }

    private var actions: some View {
        HStack(spacing: 0) {
            BadgeImage(icon: image, size: 48)
            VStack(alignment: .leading) {
                Text("32 × 32").font(theme.number)
                Text("四色徽章").font(theme.body(13))
            }.padding(.leading, 8).minimumScaleFactor(0.75)
            Spacer()
            Button { history.undo() } label: { symbol("arrow.uturn.backward", "撤销") }.disabled(!history.canUndo)
            Button { history.redo() } label: { symbol("arrow.uturn.forward", "重做") }.disabled(!history.canRedo)
            Button { grid.toggle() } label: { symbol("grid", "显示网格").foregroundStyle(grid ? theme.accent : theme.muted) }
                .accessibilityAddTraits(grid ? .isSelected : [])
            Menu {
                Button("从徽章库选择") { choosing = true }
                Divider()
                Button("顺时针旋转 90°") { replace(image.remap { x, y in (31 - x) * 32 + y }) }
                Button("水平翻转") { replace(image.remap { x, y in y * 32 + 31 - x }) }
                Button("垂直翻转") { replace(image.remap { x, y in (31 - y) * 32 + x }) }
                Divider()
                Button("清空画布", role: .destructive) { replace(image.cleared) }
            } label: { symbol("ellipsis", "画布操作") }
        }
        .padding(.vertical, 6).disabled(preview != nil)
    }

    private func symbol(_ name: String, _ label: String) -> some View {
        Image(systemName: name).font(.system(size: 18)).frame(width: 44, height: 48).accessibilityLabel(label)
    }

    private var controls: some View {
        VStack(spacing: 4) {
            HStack(spacing: 8) {
                mirror("左右对称", $mirrorX)
                mirror("上下对称", $mirrorY)
                Spacer()
                BadgeImportButton(title: "导入", done: replace)
            }
            HStack {
                Text(brush == .eraser ? "橡皮使用第一种颜色" : "双指缩放和移动画布")
                    .font(theme.body(13)).foregroundStyle(theme.muted)
                Spacer()
                Button { viewport = Viewport() } label: {
                    Label("\(Int((viewport.scale * 100).rounded()))%", systemImage: "scope")
                        .font(theme.number).frame(minHeight: 44)
                }.accessibilityLabel("复位视图")
            }
            HStack(spacing: 6) {
                ForEach(0..<4) { i in
                    Button {
                        selected = i
                        if brush == .picker || brush == .eraser { brush = .pen }
                    } label: {
                        image.swatch(i).frame(height: 46)
                            .overlay(Rectangle().strokeBorder(theme.rule))
                            .overlay {
                                if selected == i {
                                    Image(systemName: "checkmark.circle.fill").symbolRenderingMode(.palette)
                                        .foregroundStyle(Color.black, Color.white)
                                }
                            }
                            .padding(4).overlay(Rectangle().strokeBorder(i == selected ? theme.accent : .clear, lineWidth: 2))
                    }.accessibilityLabel("颜色 \(i + 1)").accessibilityAddTraits(selected == i ? .isSelected : [])
                }
                Button { tuning = true } label: { Label("调色", systemImage: "paintpalette").fixedSize().frame(minHeight: 48) }
            }
            HStack(spacing: 4) {
                ForEach(Brush.allCases, id: \.self) { tool in
                    let active = tool == brush
                    Button { brush = tool } label: {
                        VStack(spacing: 5) {
                            Image(systemName: tool.symbol).font(.system(size: 19)).frame(height: 22)
                            Text(tool.rawValue).font(theme.body(14))
                        }
                        .frame(maxWidth: .infinity, minHeight: 62)
                        .foregroundStyle(active ? (theme.dark ? theme.actionText : theme.panel) : theme.ink)
                        .background(active ? theme.accent : theme.panel).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).accessibilityLabel(tool.rawValue).accessibilityAddTraits(active ? .isSelected : [])
                }
            }.padding(.vertical, 6)
        }.disabled(preview != nil)
    }

    private func mirror(_ label: String, _ active: Binding<Bool>) -> some View {
        Button { active.wrappedValue.toggle() } label: {
            Text(label).font(theme.body(14)).padding(.horizontal, 10).frame(minHeight: 44)
                .foregroundStyle(active.wrappedValue ? theme.accent : theme.ink)
                .background(active.wrappedValue ? theme.highlight : theme.panel).contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityAddTraits(active.wrappedValue ? .isSelected : [])
    }
}

private struct BadgeColorEditor: View {
    @Environment(\.dismiss) private var dismiss
    @State var color: Color
    let slot: Int
    let save: (UInt16) -> Void
    var body: some View {
        VStack(spacing: 16) {
            HStack {
                SectionHeading("修改颜色 \(slot + 1)")
                Spacer()
                Button("取消") { dismiss() }.frame(minHeight: 48)
            }
            color.frame(height: 72)
            ColorPicker("选择颜色", selection: $color, supportsOpacity: false).frame(minHeight: 48)
            Button("确定") {
                var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, alpha: CGFloat = 0
                guard UIColor(color).getRed(&r, green: &g, blue: &b, alpha: &alpha) else { return }
                func channel(_ value: CGFloat, _ max: CGFloat) -> UInt16 {
                    UInt16((min(1, Swift.max(0, value)) * max).rounded())
                }
                save((channel(r, 31) << 11) | (channel(g, 63) << 5) | channel(b, 31))
                dismiss()
            }.buttonStyle(ActionStyle())
        }.padding(20).frame(maxHeight: .infinity).streetStyle().presentationDetents([.medium, .large])
    }
}
