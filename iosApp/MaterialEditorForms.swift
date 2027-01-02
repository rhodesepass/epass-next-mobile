import SwiftUI
import EPassShared

struct MaterialEditorForms: View {
    @Binding var draft: MaterialDraft
    let isOverlay: Bool
    @Binding var animationID: Int
    @Environment(\.nextTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if isOverlay {
                templateMenu
                if draft.overlay.type == .none {
                    hint("未配置叠加 UI。")
                } else {
                    animationControls
                    templateFields.id(draft.overlay.type.token)
                }
            } else {
                transitionCard("transition_in · 进入素材过渡", $draft.entrance)
                transitionCard("transition_loop · 入场 → 循环过渡", $draft.repeatEffect, enabled: draft.introEnabled)
            }
        }
        .font(theme.body())
    }

    private func hint(_ text: String) -> some View {
        Text(text).font(theme.body(13)).foregroundStyle(theme.muted).fixedSize(horizontal: false, vertical: true)
    }

    private func transitionCard(_ title: String, _ transition: Binding<TransitionDraft>, enabled: Bool = true) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title).font(theme.heading(15))
            if !enabled {
                Text("需先在「入场」中启用入场动画").font(theme.body(13)).foregroundStyle(theme.danger)
            }
            Picker(title, selection: transition.type) {
                ForEach(MaterialTransition.allCases, id: \.self) { type in
                    Text(type.title).tag(type)
                }
            }.pickerStyle(.segmented)
            if transition.wrappedValue.type != .none {
                MaterialTimeField(title: "每步过渡时长", helper: "建议至少 300 ms", value: transition.milliseconds)
                MaterialImageRow(title: "过渡图片（可选）", image: transition.image)
                MaterialColorField(title: "背景颜色", value: transition.background)
            }
        }
        .disabled(!enabled)
        .padding(12)
        .background(theme.panel)
        .overlay(Rectangle().strokeBorder(theme.rule))
    }

    private var templateMenu: some View {
        Menu {
            ForEach(MaterialTemplate.entries, id: \.self) { type in
                Button { choose(type) } label: {
                    if draft.overlay.type == type { Label(type.title, systemImage: "checkmark") }
                    else { Text(type.title) }
                }
            }
        } label: {
            HStack(spacing: 6) {
                Text("通行证模板 · " + draft.overlay.type.title)
                Image(systemName: "chevron.down").font(.caption)
            }
            .padding(.horizontal, 6)
            .frame(maxWidth: .infinity, minHeight: 44)
            .overlay(Rectangle().strokeBorder(theme.rule))
            .contentShape(Rectangle())
        }
        .accessibilityIdentifier("material-template")
    }

    // As on Android, related profile templates share text and custom marks.
    // Preserve a user-selected accent, but switch the default with the theme.
    private func choose(_ type: MaterialTemplate) {
        let previous = draft.overlay.type
        guard type != previous else { return }
        if !previous.labels.isEmpty && !type.labels.isEmpty {
            if draft.overlay.accent.materialHex == previous.materialAccent.materialHex {
                draft.overlay.accent = type.materialAccent
            }
            draft.overlay.type = type
        } else {
            var next = MaterialOverlay()
            next.type = type
            next.accent = type.materialAccent
            if type == .arknights {
                next.text = [
                    "operator_name": "OPERATOR", "operator_code": "ARKNIGHT - UNK0",
                    "barcode_text": "OPERATOR - ARKNIGHTS", "staff_text": "STAFF",
                    "aux_text": "Operator of Rhodes Island\nUndefined/Rhodes Island\n Hypergryph"
                ]
            }
            draft.overlay = next
        }
        animationID = 0
    }

    private var animationControls: some View {
        HStack(spacing: 8) {
            Button { animationID = animationID == 0 ? 1 : 0 } label: {
                Label(animationID == 0 ? "预览入场与待机动画" : "静止终态",
                      systemImage: animationID == 0 ? "play.fill" : "pause.fill")
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .overlay(Rectangle().strokeBorder(theme.rule))
                    .contentShape(Rectangle())
            }
            if animationID != 0 {
                Button { animationID += 1 } label: {
                    Image(systemName: "arrow.clockwise").frame(width: 44, height: 44)
                }.accessibilityLabel("重播动画")
            }
        }
    }

    @ViewBuilder private var templateFields: some View {
        let type = draft.overlay.type
        MaterialTimeField(title: "出现时间", helper: "从循环开始计时", value: $draft.overlay.appearance)
        if type == .image {
            MaterialTimeField(title: "上滑动画时长", helper: "图片从屏幕底部进入所用的时间", value: $draft.overlay.duration)
            imageRow("image", "叠加图片")
        } else if type == .arknights {
            textFields
            MaterialColorField(title: "渐变颜色", value: $draft.overlay.accent)
            logoPresets
            imageRow("logo", "自定义 Logo")
            classPresets
            imageRow("operator_class_icon", "自定义职业")
        } else {
            ForEach(type.imageKeys, id: \.0) { key, title in
                if key == "image" || !draft.overlay.customImage { imageRow(key, title) }
            }
            if !draft.overlay.customImage {
                hint("通行证会在播放时叠加资料和动画。导出的循环视频保留原画面。")
                textFields
                if type == .endfield {
                    Toggle("不透明信息牌", isOn: $draft.overlay.opaque)
                } else if !type.labels.isEmpty {
                    HStack {
                        Text("星级 · \(draft.overlay.rating)")
                        Slider(value: Binding(get: { Double(draft.overlay.rating) },
                                              set: { draft.overlay.rating = Int($0.rounded()) }), in: 0...5, step: 1)
                            .accessibilityLabel("星级").accessibilityValue(String(draft.overlay.rating))
                    }
                }
                MaterialColorField(title: "主题色", value: $draft.overlay.accent)
            }
        }
    }

    private func imageRow(_ key: String, _ title: String) -> some View {
        MaterialImageRow(title: title, image: Binding(
            get: { draft.overlay.images[key] },
            set: { draft.overlay.images[key] = $0 }
        ), allowsIcons: key != "image")
    }

    private var textFields: some View {
        ForEach(draft.overlay.type.formFields, id: \.0) { key, label in
            let field = Binding(get: { draft.overlay.text[key] ?? "" }, set: { draft.overlay.text[key] = $0 })
            VStack(alignment: .leading, spacing: 4) {
                Text(label).font(theme.body(12)).foregroundStyle(theme.muted)
                if key == "aux_text" && draft.overlay.type == .arknights {
                    TextField("最多显示三行", text: field, axis: .vertical).lineLimit(2...4)
                } else {
                    TextField(label, text: field)
                }
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .overlay(Rectangle().strokeBorder(theme.rule).allowsHitTesting(false))
        }
    }

    private var logoPresets: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("右下角 Logo")
            HStack(spacing: 0) {
                ForEach(["arknights", "starrail"], id: \.self) { code in
                    let selected = draft.overlay.images["logo"] == nil && draft.overlay.logo == code
                    Button {
                        draft.overlay.logo = code
                        draft.overlay.images["logo"] = nil
                    } label: {
                        Text(code == "arknights" ? "明日方舟" : "崩坏：星穹铁道")
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .foregroundStyle(selected ? theme.accent : theme.ink)
                            .background(selected ? theme.highlight : theme.panel)
                            .overlay(Rectangle().strokeBorder(selected ? theme.accent : theme.rule))
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }
        }
    }

    private static let jobs = [
        ("vanguard", "先锋"), ("guard", "近卫"), ("defender", "重装"), ("sniper", "狙击"),
        ("caster", "术师"), ("medic", "医疗"), ("supporter", "辅助"), ("specialist", "特种")
    ]

    private var classPresets: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("左下角职业图标")
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 4), spacing: 6) {
                ForEach(Self.jobs, id: \.0) { code, title in
                    let selected = draft.overlay.images["operator_class_icon"] == nil && draft.overlay.job == code
                    Button {
                        draft.overlay.job = code
                        draft.overlay.images["operator_class_icon"] = nil
                    } label: {
                        VStack(spacing: 3) {
                            Image("class_icons/\(code)").resizable().scaledToFit()
                                .frame(width: 32, height: 32).padding(2).background(Color(white: 0.13))
                            Text(title).font(theme.body(13))
                        }
                        .padding(.vertical, 6).frame(maxWidth: .infinity)
                        .background(selected ? theme.highlight : theme.inset)
                        .overlay(Rectangle().strokeBorder(selected ? theme.action : Color.clear, lineWidth: 2))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(title)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }
        }
    }
}

private struct MaterialTimeField: View {
    let title: String
    let helper: String
    @Binding var value: Int
    @Environment(\.nextTheme) private var theme
    @State private var editing: String?
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(theme.body(12)).foregroundStyle(theme.muted)
                HStack {
                    TextField(title, text: Binding(get: { editing ?? String(value) }, set: { text in
                        let digits = String(text.filter(\.isNumber).prefix(7))
                        if digits.isEmpty { editing = ""; return }
                        guard let ms = Int(digits), ms <= Int(Int32.max) / 1000 else { return }
                        editing = digits
                        if ms > 0 { value = ms }
                    })).keyboardType(.numberPad).focused($focused).font(theme.number)
                    Text("ms").foregroundStyle(theme.muted)
                }
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .overlay(Rectangle().strokeBorder(focused ? theme.accent : theme.rule).allowsHitTesting(false))
            Text((editing.flatMap(Int.init) ?? (editing == nil ? value : 0)) == 0 ? "请输入大于 0 的毫秒数" : helper)
                .font(theme.body(12)).foregroundStyle(theme.muted)
        }
        .onChange(of: focused) { if !$0 { editing = nil } }
    }
}

private struct MaterialImageRow: View {
    let title: String
    @Binding var image: UIImage?
    var allowsIcons = false
    @Environment(\.nextTheme) private var theme
    @State private var source: DisplaySource?
    @State private var online = false

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                info.fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                actions.fixedSize(horizontal: true, vertical: false)
            }
            VStack(alignment: .leading, spacing: 4) {
                info
                HStack { Spacer(); actions }
            }
        }
        .padding(8).background(theme.inset)
        .sheet(isPresented: $online) {
            MaterialIconPicker { image = $0 }
        }
    }

    private var info: some View {
        HStack(spacing: 8) {
            ZStack {
                Color(white: 0.13)
                if let image {
                    Image(uiImage: image).resizable().scaledToFit()
                } else {
                    Image(systemName: "photo").foregroundStyle(.white.opacity(0.7))
                }
            }.frame(width: 48, height: 48)
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(theme.body(14))
                Text(image == nil ? "未选择" : "已选择").font(theme.body(12)).foregroundStyle(theme.muted)
            }
        }
    }

    private var actions: some View {
        HStack(spacing: 8) {
            if allowsIcons { Button("在线图标") { online = true }.frame(minHeight: 44) }
            DisplayImport(title: allowsIcons ? "本地" : (image == nil ? "选择" : "更换"),
                          output: CGSize(width: 720, height: 1280), preferred: source,
                          transparent: true, cropImage: !allowsIcons) { selected, result in
                source = allowsIcons ? nil : selected
                image = result
            }
            if image != nil {
                Button { image = nil; source = nil } label: {
                    Image(systemName: "xmark").frame(width: 40, height: 44)
                }.accessibilityLabel("清除" + title)
            }
        }.font(theme.body(14))
    }
}

private struct MaterialColorField: View {
    let title: String
    @Binding var value: Color
    @Environment(\.nextTheme) private var theme
    @State private var editing: String?
    @FocusState private var focused: Bool
    private static let palette = ["FF0000", "FF8C00", "FFD700", "00C853", "00BCD4",
                                  "2196F3", "9C27B0", "E91E63", "FFFFFF", "000000"]

    var body: some View {
        VStack(spacing: 6) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(title).font(theme.body(12)).foregroundStyle(theme.muted)
                    TextField("#RRGGBB", text: Binding(get: { editing ?? value.materialHex }, set: { input in
                        let hex = String(input.uppercased().filter(\.isHexDigit).prefix(6))
                        editing = "#" + hex
                        if hex.count == 6 { select(hex) }
                    }))
                    .font(theme.number).keyboardType(.asciiCapable)
                    .autocorrectionDisabled().textInputAutocapitalization(.characters)
                    .focused($focused).accessibilityLabel(title)
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .overlay(Rectangle().strokeBorder(focused ? theme.accent : theme.rule).allowsHitTesting(false))
                ColorPicker(title, selection: $value, supportsOpacity: false)
                    .labelsHidden().frame(width: 44, height: 44)
            }
            HStack(spacing: 0) {
                ForEach(Self.palette, id: \.self) { hex in
                    let selected = value.materialHex == "#" + hex
                    Button { select(hex) } label: {
                        Rectangle().fill(color(hex)).frame(height: 26)
                            .overlay(Rectangle().strokeBorder(selected ? theme.ink : theme.rule, lineWidth: selected ? 2 : 1))
                            .padding(.horizontal, 2).frame(height: 44).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).accessibilityLabel("#" + hex)
                    .accessibilityAddTraits(selected ? .isSelected : [])
                }
            }
        }
        .onChange(of: focused) { if !$0 { editing = nil } }
        .onChange(of: value) { _ in editing = nil }
    }

    private func select(_ hex: String) {
        value = color(hex)
        editing = nil
    }

    private func color(_ hex: String) -> Color {
        let rgb = Int(hex, radix: 16) ?? 0
        return Color(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255, blue: Double(rgb & 255) / 255)
    }
}
