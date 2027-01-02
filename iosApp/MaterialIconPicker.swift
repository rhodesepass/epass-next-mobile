import SwiftUI
import ImageIO
import UniformTypeIdentifiers

private struct MaterialCatalogIcon: Identifiable, Decodable {
    let category: String
    let name: String
    let file: String
    let keywords: [String]?
    var id: String { file }

    func matches(_ category: String, terms: [String]) -> Bool {
        guard category.isEmpty || self.category == category else { return false }
        let text = ([self.category, name, file] + (keywords ?? [])).joined(separator: " ").lowercased()
        return terms.allSatisfy { text.contains($0) }
    }
}

private actor MaterialIconCatalog {
    static let shared = MaterialIconCatalog()
    private let base = URL(string: "https://epmanifest.iccmc.cc/eprv/opinfo-icons/")!
    private var slots = 4
    private var queue = [CheckedContinuation<Void, Never>]()
    private let cache = NSCache<NSString, UIImage>()

    init() { cache.totalCostLimit = 8 << 20 }

    private func read(_ name: String) async throws -> Data {
        if slots > 0 { slots -= 1 }
        else { await withCheckedContinuation { queue.append($0) } }
        defer {
            if queue.isEmpty { slots += 1 }
            else { queue.removeFirst().resume() }
        }
        try Task.checkCancellation()
        let file = try await MaterialDownload { _ in }.fetch(base.appendingPathComponent(name), limit: 1 << 20)
        defer { try? FileManager.default.removeItem(at: file) }
        try Task.checkCancellation()
        return try Data(contentsOf: file)
    }

    func load() async throws -> [MaterialCatalogIcon] {
        let data = try await read("manifest.json")
        let icons = try JSONDecoder().decode([MaterialCatalogIcon].self, from: data)
        var seen = Set<String>()
        for icon in icons {
            guard icon.file.wholeMatch(of: #/[a-zA-Z0-9_-]+\.png/#) != nil, seen.insert(icon.file).inserted,
                  !icon.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  !icon.category.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
                throw MaterialError("图标清单格式无效")
            }
        }
        return icons
    }

    func image(_ icon: MaterialCatalogIcon) async throws -> UIImage {
        if let image = cache.object(forKey: icon.file as NSString) { return image }
        let data = try await read(icon.file)
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetType(source) as String? == UTType.png.identifier,
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int, (1...1024).contains(width),
              let height = properties[kCGImagePropertyPixelHeight] as? Int, (1...1024).contains(height),
              let pixels = CGImageSourceCreateImageAtIndex(source, 0, [kCGImageSourceShouldCacheImmediately: true] as CFDictionary)
        else { throw MaterialError("图标格式或尺寸无效") }
        let image = UIImage(cgImage: pixels)
        cache.setObject(image, forKey: icon.file as NSString, cost: pixels.bytesPerRow * height)
        return image
    }
}

struct MaterialIconPicker: View {
    let select: (UIImage) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.nextTheme) private var theme
    @State private var icons: [MaterialCatalogIcon]?
    @State private var categories = [String]()
    @State private var query = ""
    @State private var category = ""
    @State private var error: String?
    @State private var attempt = 0

    var body: some View {
        NavigationStack {
            VStack(spacing: 8) {
                if let icons {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(categories, id: \.self) { name in
                                Button(name.isEmpty ? "全部" : name) { category = name }
                                    .padding(.horizontal, 12).frame(minHeight: 40)
                                    .background(category == name ? theme.highlight : theme.inset)
                                    .foregroundStyle(category == name ? theme.accent : theme.ink)
                                    .accessibilityAddTraits(category == name ? .isSelected : [])
                            }
                        }
                    }
                    let terms = query.lowercased().split(whereSeparator: \.isWhitespace).map(String.init)
                    let results = icons.filter { $0.matches(category, terms: terms) }
                    if results.isEmpty {
                        Text("没有匹配的图标").foregroundStyle(theme.muted).padding(.top, 12)
                        Spacer()
                    } else {
                        ScrollView {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: 84), spacing: 8)], spacing: 12) {
                                ForEach(results) { icon in
                                    IconTile(icon: icon) { selected in
                                        select(selected)
                                        dismiss()
                                    }
                                }
                            }
                        }.scrollDismissesKeyboard(.interactively)
                    }
                } else if let error {
                    Text(error).foregroundStyle(theme.danger)
                    Button("重试") { attempt += 1 }.frame(minHeight: 44)
                } else {
                    ProgressView("正在加载图标")
                }
            }
            .padding(.horizontal, 16)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .font(theme.body(14)).foregroundStyle(theme.ink)
            .background(theme.page.ignoresSafeArea())
            .navigationTitle("在线图标")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "搜索名称、分类或关键词")
        }
        .tint(theme.accent)
        .task(id: attempt) {
            error = nil
            do {
                let result = try await MaterialIconCatalog.shared.load()
                try Task.checkCancellation()
                var seen = Set<String>()
                categories = [""] + result.map(\.category).filter { seen.insert($0).inserted }
                icons = result
            } catch {
                if !Task.isCancelled { self.error = "图标加载失败，" + error.localizedDescription }
            }
        }
    }
}

private struct IconTile: View {
    let icon: MaterialCatalogIcon
    let select: (UIImage) -> Void
    @State private var image: UIImage?
    @State private var failed = false
    @State private var attempt = 0

    var body: some View {
        Button {
            if let image { select(image) }
            else if failed { attempt += 1 }
        } label: {
            VStack(spacing: 4) {
                ZStack {
                    Color(red: 0.27, green: 0.31, blue: 0.37)
                    if let image {
                        Image(uiImage: image).resizable().scaledToFit().padding(8)
                    } else if failed {
                        Text("重试").foregroundStyle(.white)
                    } else { ProgressView().tint(.white) }
                }.frame(height: 72)
                Text(icon.name).lineLimit(2).font(.footnote)
            }
        }
        .buttonStyle(.plain)
        .disabled(image == nil && !failed)
        .task(id: attempt) {
            guard image == nil else { return }
            failed = false
            do {
                let loaded = try await MaterialIconCatalog.shared.image(icon)
                try Task.checkCancellation()
                image = loaded
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
    }
}
