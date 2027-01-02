import SwiftUI

struct SavedBadge: Identifiable, Equatable {
    let id: UUID
    var name: String
    let image: BadgePixels
}

@MainActor
final class BadgeLibrary: ObservableObject {
    static let shared = BadgeLibrary()
    @Published private(set) var badges = [SavedBadge]()
    @Published private(set) var readable = true
    private let file: URL

    private struct Entry: Codable {
        let id: UUID
        let name: String
        let image: Data
    }

    init(file: URL = URL.applicationSupportDirectory.appendingPathComponent("StreetPass/badges.json")) {
        self.file = file
        reload()
    }

    func reload() {
        do {
            let saved = try JSONDecoder().decode([Entry].self, from: Data(contentsOf: file))
            var ids = Set<UUID>()
            badges = try saved.map { item in
                guard let image = BadgePixels(bytes: item.image), item.image.count == 264,
                      ids.insert(item.id).inserted, !item.name.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
                return SavedBadge(id: item.id, name: item.name, image: image)
            }
            readable = true
        } catch CocoaError.fileReadNoSuchFile {
            badges = []
            readable = true
        } catch {
            readable = false
        }
    }

    func find(_ badge: BadgePixels) -> SavedBadge? {
        let expanded = badge.expanded
        return badges.first { $0.image == expanded }
    }

    var nextName: String {
        var number = 1
        while badges.contains(where: { $0.name == String(format: "徽章 %02d", number) }) { number += 1 }
        return String(format: "徽章 %02d", number)
    }

    func save(_ icon: BadgePixels, name: String, rename: SavedBadge?) throws {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        var next = badges
        guard !clean.isEmpty, !next.contains(where: { $0.id != rename?.id && $0.name == clean }) else {
            throw CocoaError(.fileWriteFileExists)
        }
        if let rename {
            guard let i = next.firstIndex(of: rename) else { throw CocoaError(.fileNoSuchFile) }
            next[i].name = clean
        } else {
            guard find(icon) == nil else { throw CocoaError(.fileWriteFileExists) }
            next.append(SavedBadge(id: UUID(), name: clean, image: icon.expanded))
        }
        try persist(next)
    }

    func move(_ badge: SavedBadge, by step: Int) throws {
        var next = badges
        guard let index = next.firstIndex(of: badge), next.indices.contains(index + step) else {
            throw CocoaError(.fileNoSuchFile)
        }
        next.swapAt(index, index + step)
        try persist(next)
    }

    func remove(_ badge: SavedBadge) throws {
        guard badges.contains(badge) else { throw CocoaError(.fileNoSuchFile) }
        try persist(badges.filter { $0.id != badge.id })
    }

    private func persist(_ next: [SavedBadge]) throws {
        guard readable else { throw CocoaError(.fileReadCorruptFile) }
        let entries = next.map { Entry(id: $0.id, name: $0.name, image: $0.image.bytes) }
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(entries).write(to: file, options: .atomic)
        badges = next
    }
}

extension BadgePixels {
    func rgb(_ i: Int) -> (Int, Int, Int) {
        let value = Int(self[color: i])
        return ((value >> 11) * 255 / 31, ((value >> 5) & 63) * 255 / 63, (value & 31) * 255 / 31)
    }

    func swatch(_ i: Int) -> Color {
        let (r, g, b) = rgb(i)
        return Color(red: Double(r) / 255, green: Double(g) / 255, blue: Double(b) / 255)
    }

    var bitmap: CGImage {
        let badge = expanded
        let palette = (0...3).map { badge.rgb($0) }
        var rgba = Data(capacity: 4096)
        for i in 0..<1024 {
            let (r, g, b) = palette[badge[i]]
            rgba.append(contentsOf: [UInt8(r), UInt8(g), UInt8(b), 255])
        }
        return CGImage(width: 32, height: 32, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: 128,
                       space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue),
                       provider: CGDataProvider(data: rgba as CFData)!, decode: nil, shouldInterpolate: false, intent: .defaultIntent)!
    }
}

struct BadgeImage: View {
    let icon: BadgePixels
    var size: CGFloat = 64
    var body: some View {
        Image(decorative: icon.bitmap, scale: 1)
            .interpolation(.none).resizable().frame(width: size, height: size)
            .accessibilityLabel("擦身徽章")
    }
}

struct BadgeSaveView: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var library = BadgeLibrary.shared
    let icon: BadgePixels
    var rename: SavedBadge?
    var onSaved: () -> Void = {}
    @State private var name = ""
    @State private var error = ""

    private var issue: String? {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !library.readable { return "本机徽章库读取失败" }
        if library.badges.contains(where: { $0.id != rename?.id && $0.name == clean }) { return "名称已存在" }
        if rename == nil, let match = library.find(icon) { return "相同的图案已保存为「\(match.name)」。" }
        return nil
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                HStack {
                    SectionHeading(rename == nil ? "保存到徽章库" : "重命名徽章")
                    Spacer()
                    Button("取消") { dismiss() }.frame(minHeight: 48)
                }
                BadgeImage(icon: icon, size: 96)
                TextField("徽章名称", text: $name)
                    .padding(12).background(theme.inset)
                    .onChange(of: name) { _ in error = "" }
                Text(issue ?? (error.isEmpty ? "名称仅保存在这台手机上" : error))
                    .font(theme.body(13)).foregroundStyle(issue == nil && error.isEmpty ? theme.muted : theme.danger)
                Button("保存") {
                    do {
                        try library.save(icon, name: name, rename: rename)
                        dismiss()
                        onSaved()
                    } catch {
                        self.error = "无法保存，请检查可用空间和徽章库后重试。"
                    }
                }
                .buttonStyle(ActionStyle()).disabled(issue != nil || name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(20)
        }
        .onAppear { name = rename?.name ?? library.nextName }
        .presentationDetents([.medium, .large])
        .streetStyle()
    }
}

struct BadgePicker: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var library = BadgeLibrary.shared
    var selected: BadgePixels?
    var inCanvas = false
    var onPick: ((BadgePixels) -> Void)?
    @State private var manage = false
    @State private var target: SavedBadge?
    @State private var rename: SavedBadge?
    @State private var deleting: SavedBadge?
    @State private var editing: Drawing?
    @State private var error = false

    private struct Drawing: Identifiable {
        let id = UUID()
        let icon: BadgePixels
    }

    private var columns: [GridItem] { [GridItem(.adaptive(minimum: 80), spacing: 8)] }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("徽章库").font(theme.heading(22))
                Spacer()
                if !library.badges.isEmpty {
                    Button(manage ? "完成管理" : "管理") { manage.toggle() }.frame(minHeight: 48)
                }
                Button("关闭") { dismiss() }.frame(minWidth: 48, minHeight: 48)
            }
            .frame(minHeight: 64)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    SectionHeading("我的徽章 · \(library.badges.count)")
                    if !library.readable {
                        Button("本机徽章库读取失败，点此重试") { library.reload() }.foregroundStyle(theme.danger)
                    } else {
                        Text(manage ? "点选徽章可移动、重命名或删除" :
                                (onPick == nil ? "点选图案绘制副本，长按管理本机徽章" : "点选使用，长按管理本机徽章"))
                            .font(theme.body(13)).foregroundStyle(theme.muted)
                    }
                    localGrid
                    if !manage {
                        theme.rule.frame(height: 1).padding(.vertical, 8)
                        SectionHeading("预设徽章 · \(badgePresets.count)")
                        LazyVGrid(columns: columns, spacing: 8) {
                            ForEach(badgePresets.indices, id: \.self) { index in
                                let icon = BadgePixels(preset: UInt16(index))
                                tile(badgePresets[index].name, icon, active: selectedLocal == nil && selected?.expanded == icon.expanded) {
                                    choose(icon)
                                }
                            }
                        }
                    }
                }
                .padding(.bottom, 20)
            }
        }
        .padding(.horizontal, 20)
        .streetStyle()
        .onChange(of: library.badges.isEmpty) { if $0 { manage = false } }
        .fullScreenCover(item: $editing) { drawing in
            BadgeEditor(initial: drawing.icon, saveToLibrary: true) { icon in
                editing = nil
                if onPick != nil { choose(icon) }
            }
        }
        .sheet(item: $rename) { target in BadgeSaveView(icon: target.image, rename: target) }
        .confirmationDialog(target?.name ?? "", isPresented: present($target), titleVisibility: .visible, presenting: target) {
            actions($0)
        }
        .alert("删除「\(deleting?.name ?? "")」？", isPresented: present($deleting), presenting: deleting) { item in
            Button("确认删除", role: .destructive) { edit { try library.remove(item) } }
            Button("取消", role: .cancel) {}
        } message: { _ in Text("只从这台手机的徽章库移除，已使用的名片会保留图案。") }
        .alert("未能更新徽章库", isPresented: $error) { Button("知道了") {} }
            message: { Text("请检查存储空间和当前徽章库，再重新选择。") }
    }

    private var selectedLocal: SavedBadge? { selected.flatMap(library.find) }

    private var localGrid: some View {
        LazyVGrid(columns: columns, spacing: 8) {
            ForEach(library.badges) { badge in
                tile(badge.name, badge.image, active: selectedLocal?.id == badge.id) {
                    if manage { target = badge } else { choose(badge.image) }
                }
                .contextMenu { actions(badge) }
            }
            if !manage && library.readable {
                tile("新建", nil, active: false) {
                    let blank = BadgePixels().cleared
                    if inCanvas { choose(blank) } else { editing = Drawing(icon: blank) }
                }
            }
        }
    }

    private func tile(_ label: String, _ icon: BadgePixels?, active: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 6) {
                if let icon { BadgeImage(icon: icon, size: 52) }
                else { Image(systemName: "plus").font(.title).foregroundStyle(theme.accent).frame(width: 52, height: 52) }
                Text(label).lineLimit(1).minimumScaleFactor(0.75).font(theme.body(13))
            }
            .padding(.vertical, 10).frame(maxWidth: .infinity)
            .background(active ? theme.highlight : theme.inset)
            .overlay { if active { Rectangle().strokeBorder(theme.accent, lineWidth: 2) } }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label).accessibilityAddTraits(active ? .isSelected : [])
    }

    private func choose(_ icon: BadgePixels) {
        if let onPick {
            onPick(icon)
            dismiss()
        } else if library.readable {
            editing = Drawing(icon: icon)
        }
    }

    private func present(_ item: Binding<SavedBadge?>) -> Binding<Bool> {
        Binding(get: { item.wrappedValue != nil }, set: { if !$0 { item.wrappedValue = nil } })
    }

    @ViewBuilder private func actions(_ badge: SavedBadge) -> some View {
        Button("前移") { edit { try library.move(badge, by: -1) } }.disabled(library.badges.first == badge)
        Button("后移") { edit { try library.move(badge, by: 1) } }.disabled(library.badges.last == badge)
        Button("重命名") { rename = badge }
        Button("删除", role: .destructive) { deleting = badge }
    }

    private func edit(_ operation: () throws -> Void) {
        do { try operation() } catch { self.error = true }
    }
}
