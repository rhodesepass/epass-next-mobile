import SwiftUI
import EPassShared
import UniformTypeIdentifiers
import zlib

private struct LogoStatus: Decodable {
    let source: String
    let gzip_len: Int
    let capacity: Int
    let gzip_crc32: UInt32?

    static func read(_ data: Data) throws -> Self {
        let result = try JSONDecoder().decode(Self.self, from: data)
        guard ["custom", "default"].contains(result.source),
              (0...65536).contains(result.capacity), (0...65536).contains(result.gzip_len) else {
            throw PassIssue("设备返回的开机图信息无效")
        }
        return result
    }

    func verify(_ output: LogoArtwork) throws {
        guard source == "custom", gzip_len == output.gzip.count, gzip_crc32 == output.checksum else {
            throw PassIssue("设备上的开机图长度或 CRC32 不匹配，请重新读取设备状态。")
        }
    }
}

private struct LogoArtwork {
    let preview: UIImage
    let gzip: Data
    let colors: Int
    let block: Int
    var checksum: UInt32 {
        gzip.withUnsafeBytes { bytes in
            UInt32(crc32(0, bytes.bindMemory(to: UInt8.self).baseAddress, uInt(bytes.count)))
        }
    }

    private static let layout = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue

    // Pixels and palette use BGRA byte order in memory, matching BootLogo.scanout().
    private static func pixels(_ image: CGImage) throws -> [UInt32] {
        var pixels = [UInt32](repeating: 0, count: 480 * 480)
        try pixels.withUnsafeMutableBytes { raw in
            guard let context = CGContext(data: raw.baseAddress, width: 480, height: 480, bitsPerComponent: 8,
                                          bytesPerRow: 480 * 4, space: CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo: layout) else { throw PassIssue("创建开机图画布失败") }
            context.draw(image, in: CGRect(x: 0, y: 0, width: 480, height: 480))
        }
        return pixels
    }

    private static func sample(_ pixels: [UInt32], block: Int) -> KotlinIntArray {
        let width = 480 / block
        let output = KotlinIntArray(size: Int32(width * width))
        for i in 0..<(width * width) {
            let base = ((i / width) * 480 + i % width) * block
            if block == 1 {
                output.set(index: Int32(i), value: Int32(bitPattern: pixels[base]))
                continue
            }
            var red: UInt32 = 0, green: UInt32 = 0, blue: UInt32 = 0
            for row in 0..<block {
                for col in 0..<block {
                    let p = pixels[base + row * 480 + col]
                    red += (p >> 16) & 255
                    green += (p >> 8) & 255
                    blue += p & 255
                }
            }
            let area = UInt32(block * block)
            let value: UInt32 = 0xff000000 | ((red / area) << 16) | ((green / area) << 8) | (blue / area)
            output.set(index: Int32(i), value: Int32(bitPattern: value))
        }
        return output
    }

    static func encode(_ image: CGImage, colors: Int, capacity: Int) async throws -> Self {
        guard (1...65536).contains(capacity), (2...256).contains(colors) else { throw PassIssue("设备没有可用的开机图容量") }
        let source = try pixels(image)
        let levels = [colors] + [128, 64, 32, 16, 8, 4, 2].filter { $0 < colors }
        var best: (image: LogoArtwork, error: Int64)?
        for block in [1, 2, 3, 4, 6, 8, 16, 32, 480] {
            try Task.checkCancellation()
            let sampled = sample(source, block: block)
            for limit in (block == 480 ? [1] : levels) {
                try Task.checkCancellation()
                let indexed = BootLogo.companion.index(pixels: sampled, colors: Int32(limit), block: Int32(block))
                let raw = indexed.scanout()
                var bytes = [UInt8](repeating: 0, count: Int(raw.size))
                for i in bytes.indices { bytes[i] = UInt8(bitPattern: raw.get(index: Int32(i))) }
                let compressed = try compress(bytes)
                if compressed.count > capacity { continue }
                let palette = (0..<256).map { i -> UInt32 in
                    let base = i * 4
                    return 0xff000000 | (UInt32(bytes[base + 2]) << 16) | (UInt32(bytes[base + 1]) << 8) | UInt32(bytes[base])
                }
                var preview = [UInt32](repeating: 0, count: 480 * 480)
                var error: Int64 = 0
                for i in preview.indices {
                    let color = palette[Int(bytes[1024 + i])]
                    preview[i] = color
                    let r = Int64((source[i] >> 16) & 255) - Int64((color >> 16) & 255)
                    let g = Int64((source[i] >> 8) & 255) - Int64((color >> 8) & 255)
                    let b = Int64(source[i] & 255) - Int64(color & 255)
                    error += r * r + g * g + b * b
                }
                if error < (best?.error ?? .max) {
                    let bitmap = preview.withUnsafeMutableBytes { data -> CGImage? in
                        CGContext(data: data.baseAddress, width: 480, height: 480, bitsPerComponent: 8, bytesPerRow: 480 * 4,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: layout)?.makeImage()
                    }
                    guard let bitmap else { throw PassIssue("生成预览失败") }
                    let output = Self(preview: UIImage(cgImage: bitmap), gzip: compressed, colors: Int(indexed.palette.size), block: block)
                    best = (output, error)
                    if error == 0 { return output }
                }
                // The first fitting palette is the richest one at this resolution.
                break
            }
            if let best, block > best.image.block || best.image.colors == colors { return best.image }
        }
        guard let best else { throw PassIssue("压缩结果超过设备容量，请更换图片。") }
        return best.image
    }

    private static func compress(_ bytes: [UInt8]) throws -> Data {
        var stream = z_stream()
        let status = deflateInit2_(&stream, Z_BEST_COMPRESSION, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY,
                                   ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard status == Z_OK else { throw PassIssue("无法启动 gzip 压缩") }
        defer { deflateEnd(&stream) }
        var output = Data(count: Int(deflateBound(&stream, uLong(bytes.count))))
        let result = bytes.withUnsafeBytes { source in
            output.withUnsafeMutableBytes { destination in
                stream.next_in = UnsafeMutablePointer(mutating: source.bindMemory(to: UInt8.self).baseAddress)
                stream.avail_in = uInt(source.count)
                stream.next_out = destination.bindMemory(to: UInt8.self).baseAddress
                stream.avail_out = uInt(destination.count)
                return deflate(&stream, Z_FINISH)
            }
        }
        guard result == Z_STREAM_END, stream.avail_in == 0 else { throw PassIssue("开机图压缩未完成") }
        return output.prefix(Int(stream.total_out))
    }
}

private struct LogoDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.gzip] }
    var bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws { bytes = configuration.file.regularFileContents ?? Data() }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

struct LogoView: View {
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @Environment(\.nextTheme) private var theme
    @StateObject private var job = DeviceJob()
    @State private var origin = "http://192.168.4.1"
    @State private var token = ""
    @State private var manual: PassHTTP?
    @State private var status: LogoStatus?
    @State private var source: DisplaySource?
    @State private var cropped: UIImage?
    @State private var artwork: LogoArtwork?
    @State private var colors = 256
    private enum Destination {
        case device(Int)
        case manual(PassHTTP)
    }

    private struct Approval {
        let destination: Destination
        let logo: LogoArtwork?
    }

    @State private var approval: Approval?
    @State private var exporting = false
    @State private var document: LogoDocument?

    private var destination: Destination? {
        if link.connected { return .device(link.connectionGeneration) }
        return manual.map(Destination.manual)
    }
    private var capacity: Int { status?.capacity ?? 65536 }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Panel {
                    HStack(spacing: 14) {
                        Color.black.aspectRatio(1, contentMode: .fit)
                            .overlay {
                                if let preview = artwork?.preview ?? cropped {
                                    Image(uiImage: preview).interpolation(.none).resizable().scaledToFit()
                                        .accessibilityLabel("设备画面预览")
                                }
                            }.frame(maxWidth: 126)
                        VStack(alignment: .leading, spacing: 4) {
                            Text("480 × 480").font(theme.number)
                            Text("C8 · gzip").font(theme.body(14)).foregroundStyle(theme.muted)
                            if let artwork {
                                Text("\(artwork.colors) 色 · \(artwork.gzip.count) B").font(theme.body(13))
                                if artwork.block > 1 { Text("\(artwork.block) × \(artwork.block) 像素采样").font(theme.body(13)) }
                            }
                            DisplayImport(title: source == nil ? "导入图片" : "更换图片",
                                          output: CGSize(width: 480, height: 480), preferred: source) { selected, output in
                                source = selected
                                cropped = output
                                artwork = nil
                                job.message = ""
                            }
                        }
                    }
                    SectionHeading("调色板")
                    Picker("调色板", selection: $colors) {
                        ForEach([16, 64, 256], id: \.self) { count in Text("最多 \(count) 色").tag(count) }
                    }.pickerStyle(.segmented).onChange(of: colors) { _ in artwork = nil; job.message = "" }
                    if cropped != nil {
                        Button("生成开机画面预览") { build(export: false) }.buttonStyle(ActionStyle())
                        Button("导出 C8 gzip") { build(export: true) }.frame(maxWidth: .infinity, minHeight: 44)
                    }
                }
                JobStatus(job: job)
                if !link.connected {
                    DevicePrompt(message: "连接通行证后，即可写入或恢复开机 Logo。")
                    DisclosureGroup("手动连接局域网") {
                        VStack(alignment: .leading, spacing: 12) {
                            TextField("设备地址", text: $origin).keyboardType(.URL).font(theme.number)
                                .padding(12).background(theme.inset)
                            SecureField("会话令牌", text: $token).privacySensitive().padding(12).background(theme.inset)
                            Button("读取开机 Logo 状态", action: query)
                                .buttonStyle(ActionStyle())
                                .disabled(token.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }.padding(.top, 12)
                    }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                if let destination, link.connected || status != nil {
                    Panel {
                        if link.connected {
                            SectionHeading("通行证")
                            Button("读取开机 Logo 状态", action: query).frame(minHeight: 44)
                        }
                        if let status {
                            LabeledContent("来源", value: status.source == "custom" ? "自定义" : "默认")
                            LabeledContent("已用 / 容量", value: "\(status.gzip_len) / \(status.capacity) 字节")
                            if let crc = status.gzip_crc32 { LabeledContent("CRC32", value: String(format: "%08X", crc)) }
                        }
                        Button("写入开机 Logo") {
                            if let artwork { approval = Approval(destination: destination, logo: artwork) }
                        }.buttonStyle(ActionStyle()).disabled(artwork == nil)
                        Button("恢复设备默认 Logo", role: .destructive) {
                            approval = Approval(destination: destination, logo: nil)
                        }.frame(maxWidth: .infinity, minHeight: 44)
                    }
                }
            }
            .padding(.horizontal, 20).padding(.vertical, 12).disabled(job.busy)
        }
        .scrollDismissesKeyboard(.interactively)
        .onChange(of: origin) { _ in clearStatus() }
        .onChange(of: token) { _ in clearStatus() }
        .onChange(of: link.peerID) { _ in clearStatus() }
        .onChange(of: link.connectionGeneration) { _ in clearStatus() }
        .confirmationDialog(approval?.logo == nil ? "恢复默认开机 Logo？" : "写入当前预览作为下次开机画面？",
                            isPresented: Binding(get: { approval != nil }, set: { if !$0 { approval = nil } }),
                            titleVisibility: .visible, presenting: approval) { request in
            if let logo = request.logo {
                Button("写入") { write(logo, to: request.destination) }
            } else {
                Button("恢复默认", role: .destructive) { restore(request.destination) }
            }
            Button("取消", role: .cancel) {}
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: .gzip, defaultFilename: "boot-logo.c8.gz") { result in
            if case let .failure(error) = result { job.failure = true; job.message = error.localizedDescription }
        }
    }

    private func clearStatus() {
        approval = nil
        manual = nil
        status = nil
        job.message = ""
    }

    private func build(export: Bool) {
        guard let image = cropped?.cgImage else { return }
        job.perform {
            if artwork == nil || (artwork?.gzip.count ?? 0) > capacity {
                job.message = "正在量化颜色并压缩…"
                artwork = try await LogoArtwork.encode(image, colors: colors, capacity: capacity)
            }
            job.message = "预览已更新为设备使用的索引图。"
            if export, let artwork {
                document = LogoDocument(artwork.gzip)
                exporting = true
            }
        }
    }

    /// Pin the destination when the user taps the button. A reconnected pass
    /// must not receive the previous pass's pending write or reset.
    private func manage(_ target: Destination, _ action: @escaping @MainActor (PassHTTP) async throws -> Void) {
        job.perform {
            switch target {
            case .device(let generation):
                guard link.connectionGeneration == generation else { throw PassIssue("设备已改变，请重新确认。") }
                try await link.exclusive {
                    try await link.withManagementNetwork(action)
                }
            case .manual(let client):
                guard !link.connected, !link.operationActive, !link.busy, manual === client else {
                    throw PassIssue("会话已改变，请重新读取。")
                }
                link.operationActive = true
                defer { link.operationActive = false }
                try await client.verify()
                guard !link.connected, manual === client else { throw PassIssue("会话已改变，请重新读取。") }
                try await action(client)
            }
        }
    }

    private func check(_ client: PassHTTP) throws {
        guard (link.connected ? network.client : manual) === client else {
            throw PassIssue("会话已变化，请重新核对设备状态。")
        }
    }

    private func query() {
        if !link.connected {
            clearStatus()
            do {
                manual = try PassHTTP(address: origin, token: token.trimmingCharacters(in: .whitespacesAndNewlines))
            } catch {
                job.failure = true
                job.message = error.localizedDescription
                return
            }
        }
        guard let destination else { return }
        manage(destination) { client in
            status = nil
            let result = try await LogoStatus.read(client.request("GET", "boot-logo"))
            try check(client)
            status = result
            if let artwork, artwork.gzip.count > result.capacity {
                self.artwork = nil
                job.message = "设备容量较小，请按实际容量重新生成预览。"
            }
        }
    }

    private func write(_ artwork: LogoArtwork, to target: Destination) {
        manage(target) { client in
            let current = try await LogoStatus.read(client.request("GET", "boot-logo"))
            try check(client)
            status = current
            guard artwork.gzip.count <= current.capacity else {
                self.artwork = nil
                throw PassIssue("容量已变化，请重新生成预览后再写入。")
            }
            status = nil
            job.message = "正在写入并核对开机图…"
            let reply = try await LogoStatus.read(client.request("PUT", "boot-logo", artwork.gzip))
            try reply.verify(artwork)
            let result = try await LogoStatus.read(client.request("GET", "boot-logo"))
            try result.verify(artwork)
            try check(client)
            status = result
            job.message = "设备已确认长度与 CRC32，下次开机将使用此 Logo。"
        }
    }

    private func restore(_ target: Destination) {
        manage(target) { client in
            status = nil
            job.message = "正在恢复默认开机图…"
            try check(client)
            let reply = try await LogoStatus.read(client.request("DELETE", "boot-logo"))
            let result = try await LogoStatus.read(client.request("GET", "boot-logo"))
            try check(client)
            guard reply.source == "default", result.source == "default" else {
                throw PassIssue("未确认恢复结果，请重新读取设备状态。")
            }
            status = result
            job.message = "设备已恢复默认开机 Logo。"
        }
    }
}
