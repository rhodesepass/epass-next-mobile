import SwiftUI

extension View {
    func streetStyle() -> some View { modifier(StreetAppearance()) }
}

private struct StreetAppearance: ViewModifier {
    @Environment(\.nextTheme) private var theme
    func body(content: Content) -> some View {
        content.font(theme.body()).foregroundStyle(theme.ink)
            .background(theme.page.ignoresSafeArea()).tint(theme.accent)
    }
}

struct StreetPassPage: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.showPicker) private var showPicker
    @Environment(\.nextTheme) private var theme
    @ObservedObject private var library = BadgeLibrary.shared
    @State private var showingLibrary = false

    var body: some View {
        Group {
            if link.connected, let id = link.identity?["device_id"] as? String {
                StreetDevice(deviceID: id, showingLibrary: $showingLibrary).id(id)
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        Text("擦身通信").font(theme.heading(26)).accessibilityAddTraits(.isHeader)
                        Panel {
                            SectionHeading("徽章库")
                            HStack(spacing: 10) {
                                ForEach(0..<preview.count, id: \.self) { i in
                                    BadgeImage(icon: preview[i], size: 48)
                                }
                            }
                            Text("本机 \(library.badges.count) 枚 · 预设 \(badgePresets.count) 枚")
                            Button("打开徽章库") { showingLibrary = true }.buttonStyle(ActionStyle())
                        }
                        Panel {
                            SectionHeading("设备连接")
                            Text("连接通行证后可从徽章库选图、编辑名片、设置广播方式和查看擦身名册。")
                                .foregroundStyle(theme.muted)
                            Button("选择蓝牙设备") { showPicker() }.buttonStyle(ActionStyle())
                        }
                        Text("名片由附近的通行证离线交换，无需手机保持连接。")
                            .font(theme.body(13)).foregroundStyle(theme.muted)
                    }.padding(20)
                }
            }
        }
        .fullScreenCover(isPresented: $showingLibrary) { BadgePicker() }
    }

    private var preview: [BadgePixels] {
        library.badges.isEmpty ? [0, 3, 12, 14].map(BadgePixels.init(preset:)) : library.badges.prefix(4).map(\.image)
    }
}

private struct StreetDevice: View {
    @Environment(\.activeTab) private var activeTab
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @ObservedObject private var library = BadgeLibrary.shared
    let deviceID: String
    @Binding var showingLibrary: Bool
    @State private var status: StreetStatus?
    @State private var card: StreetCard?
    @State private var editing: StreetCard?
    @State private var inbox = StreetInbox()
    @State private var collecting: StreetCard?
    @State private var inboxError = ""
    @State private var error = ""
    @State private var working = false
    @State private var notice = false
    @State private var loaded = false
    private var session: StreetSession { StreetSession(link: link, deviceID: deviceID) }
    private var busy: Bool { working || link.busy || link.operationActive }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("擦身通信").font(theme.heading(26)).accessibilityAddTraits(.isHeader)
                Spacer()
                Button("徽章库") { showingLibrary = true }.frame(minHeight: 48)
                Button(action: refresh) {
                    Image(systemName: "arrow.clockwise").frame(width: 48, height: 48)
                }.accessibilityLabel("刷新").disabled(busy)
            }
            .padding(.leading, 20).padding(.trailing, 8).padding(.top, 8)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 12) {
                    if working { ProgressView().frame(maxWidth: .infinity) }
                    if !error.isEmpty { Text(error).foregroundStyle(theme.danger) }
                    if let status {
                        Toggle("擦身总开关", isOn: Binding(get: { status.enabled }, set: { toggle($0) }))
                            .font(theme.heading()).tint(theme.action).frame(minHeight: 48).disabled(busy)
                        Panel {
                            SectionHeading("我的名片")
                            if let card { StreetPreview(card: card) }
                            Button(status.configured ? "编辑名片" : "制作名片") { editing = card ?? StreetCard() }
                                .buttonStyle(ActionStyle()).disabled(busy || (status.configured && card == nil))
                        }
                        policy(status)
                        roster(status)
                    }
                }.padding(20)
            }
        }
        .onAppear { loadIfReady() }
        .onChange(of: activeTab) { _ in loadIfReady() }
        .onChange(of: busy) { _ in loadIfReady() }
        .fullScreenCover(item: $editing) { draft in
            StreetCardEditor(draft: draft) { updated in
                let result = try await link.exclusive { try await session.writeCard(updated) }
                status = result
                card = updated
                editing = nil
            }
        }
        .sheet(item: $collecting) { item in BadgeSaveView(icon: item.icon) }
        .alert("开启擦身通信？", isPresented: $notice) {
            Button("暂不开启", role: .cancel) {}
            Button("我已知晓，开启") { toggle(true, confirmed: true) }
        } message: {
            Text("名片由设备间直接交换，内容未经审核。请文明用语。\n\n匿名不代表无法被追踪。蓝牙接收网络可能记录设备的行程。\n\n名片通过蓝牙公开广播，任何人都可能接收并保存，且无法撤回。请勿填写个人敏感信息。\n\n默认模式下，关机后仍可能持续收发名片，最长 24 小时。")
        }
    }

    private func policy(_ current: StreetStatus) -> some View {
        Panel {
            SectionHeading("广播策略")
            HStack(spacing: 8) {
                ForEach(["awake", "auto"], id: \.self) { mode in
                    let active = current.mode == mode
                    Button {
                        guard !active else { return }
                        request {
                            let next = try await session.status("ble-pass-mode \(mode)")
                            guard next.mode == mode else { throw StreetFailure.status }
                            status = next
                        }
                    } label: {
                        Text(mode == "awake" ? "仅开机" : "自动")
                            .foregroundStyle(active ? theme.accent : theme.ink)
                            .frame(maxWidth: .infinity, minHeight: 48)
                            .background(active ? theme.highlight : theme.inset)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).disabled(busy).accessibilityAddTraits(active ? .isSelected : [])
                }
            }
            Group {
                if !current.enabled { Text("已关闭擦身广播与接收。修改策略或写入名片不会自动开启。") }
                else if !current.configured { Text("已开启，写入名片后开始交换。") }
                else if current.mode == "auto" { Text("关机后最多继续擦身 24 小时，电量过低时停止。") }
                else { Text("仅在通行证开机时交换名片。") }
            }.font(theme.body(13)).foregroundStyle(theme.muted)
            if current.enabled && current.configured {
                Text(["L1", "L2"].contains(current.rf) ? "正在广播 · \(current.rf)" : "当前暂停广播")
                    .foregroundStyle(theme.accent)
            }
        }
    }

    @ViewBuilder private func roster(_ current: StreetStatus) -> some View {
        Text("擦身名册 · \(inbox.entries.count)").font(theme.heading(20))
        if current.unread > 0 { Text("还有 \(current.unread) 条记录待通行证同步，请稍后刷新。") }
        if !inboxError.isEmpty { Text(inboxError).foregroundStyle(theme.danger) }
        else if !working {
            if inbox.failed > 0 {
                let prefix = inbox.entries.isEmpty ? "名册中全部" : "另有"
                let tail = inbox.incompleteTail ? "末行可能尚未写完，" : ""
                Text("\(prefix) \(inbox.failed) 条记录无法解析。\(tail)请稍后刷新。").foregroundStyle(theme.danger)
            } else if inbox.entries.isEmpty {
                Text("暂无名片，靠近其他开启擦身的通行证即可交换。").foregroundStyle(theme.muted)
            }
            if inbox.limited { Text("仅显示最近 \(inbox.entries.count) 张名片。") }
        }
        ForEach(inbox.entries) { item in
            Panel {
                StreetPreview(card: item.card)
                let date = (1...0xffff_ffff).contains(item.time)
                    ? Date(timeIntervalSince1970: Double(item.time)).formatted(date: .numeric, time: .shortened) : "时间未知"
                Text("\(date) · \(item.count) 次 · \(item.signal) dBm").font(theme.body(13)).foregroundStyle(theme.muted)
                let saved = library.find(item.card.icon)
                Button(saved.map { "已收藏 · " + $0.name } ?? "保存到徽章库") { collecting = item.card }
                    .frame(minHeight: 48).disabled(saved != nil || !library.readable)
            }
        }
    }

    private func loadIfReady() {
        if activeTab == .street && !loaded && !busy { refresh() }
    }

    private func request(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        error = ""
        working = true
        Task {
            defer { working = false }
            do { try await link.exclusive(action) }
            catch { self.error = error.localizedDescription }
        }
    }

    private func refresh() {
        loaded = true
        request {
            let current = try await session.status()
            status = current
            card = nil
            if current.configured {
                let saved = try await StreetCard.decode(session.readCard())
                guard saved.id == current.peer_id.lowercased() else { throw StreetFailure.corrupt }
                card = saved
            }
            inboxError = ""
            do {
                let bytes = try await link.readFile("/root/.epass/streetpass/inbox.jsonl", limit: 128 * 1024)
                inbox = StreetInbox(bytes)
            } catch CocoaError.fileReadNoSuchFile { inbox = StreetInbox() }
            catch { inboxError = "名册读取失败，\(error.localizedDescription)" }
        }
    }

    private func toggle(_ enabled: Bool, confirmed: Bool = false) {
        request {
            if enabled && !confirmed {
                let current = try await session.status()
                status = current
                if !current.confirmed { notice = true; return }
            }
            let value = enabled ? (confirmed ? "on confirm" : "on") : "off"
            let next = try await session.status("ble-pass-enable \(value)")
            guard next.enabled == enabled else { throw StreetFailure.status }
            status = next
        }
    }
}

private struct StreetPreview: View {
    @Environment(\.nextTheme) private var theme
    let card: StreetCard
    var body: some View {
        HStack(spacing: 14) {
            BadgeImage(icon: card.icon)
            VStack(alignment: .leading, spacing: 4) {
                Text(card.name).font(theme.heading())
                if !card.bio.isEmpty { Text(card.bio) }
                Text(card.id).font(theme.number).foregroundStyle(theme.muted)
            }
        }
    }
}

private struct StreetCardEditor: View {
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var library = BadgeLibrary.shared
    @State var draft: StreetCard
    let save: (StreetCard) async throws -> Void
    @State private var painting = false
    @State private var choosing = false
    @State private var collecting = false
    @State private var working = false
    @State private var error = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("编辑擦身名片").font(theme.heading(22))
                    Spacer()
                    Button("取消") { dismiss() }.frame(minHeight: 48)
                }
                Panel {
                    HStack(spacing: 14) {
                        BadgeImage(icon: draft.icon, size: 88)
                        VStack(alignment: .leading) {
                            Button(iconName) { choosing = true }.frame(minHeight: 48)
                            Button("像素画编辑器") { painting = true }.frame(minHeight: 48)
                        }
                    }
                    BadgeImportButton(title: "从图片制作徽章") { draft.icon = $0 }
                    let collected = library.find(draft.icon) != nil
                    Button(collected ? "已在徽章库" : "保存到徽章库") { collecting = true }
                        .frame(minHeight: 48).disabled(collected || !library.readable)
                }
                input("昵称", $draft.name, limit: 48)
                input("签名", $draft.bio, limit: draft.bioLimit, multiline: true)
                if draft.bio.utf8.count > draft.bioLimit && draft.bioLimit == 153 {
                    Text("自定义徽章的签名最多 153 字节，请缩短签名或改用预设徽章。").foregroundStyle(theme.danger)
                }
                Text("匿名 ID  \(draft.id)").font(theme.number)
                Button("换一个匿名 ID") { draft.id = StreetCard.newID() }.frame(minHeight: 48)
                Text("开启广播后，附近的通行证可以收到昵称、签名、徽章和匿名 ID。")
                    .font(theme.body(13)).foregroundStyle(theme.muted)
                if !error.isEmpty { Text(error).foregroundStyle(theme.danger) }
                Button(working ? "正在写入并回读…" : "写入名片") {
                    working = true
                    error = ""
                    var updated = draft
                    updated.name = updated.name.trimmingCharacters(in: .whitespacesAndNewlines)
                    Task {
                        defer { working = false }
                        do { try await save(updated) } catch { self.error = error.localizedDescription }
                    }
                }.buttonStyle(ActionStyle()).disabled(!draft.valid)
            }.padding(20)
        }
        .disabled(working).interactiveDismissDisabled(working)
        .streetStyle()
        .fullScreenCover(isPresented: $painting) {
            BadgeEditor(initial: draft.icon, saveToLibrary: false) { draft.icon = $0; painting = false }
        }
        .fullScreenCover(isPresented: $choosing) { BadgePicker(selected: draft.icon) { draft.icon = $0 } }
        .sheet(isPresented: $collecting) { BadgeSaveView(icon: draft.icon) }
    }

    private var iconName: String {
        library.find(draft.icon)?.name ?? draft.icon.preset.map { badgePresets[$0].name } ?? "选择徽章"
    }

    private func input(_ label: String, _ text: Binding<String>, limit: Int, multiline: Bool = false) -> some View {
        let count = text.wrappedValue.utf8.count
        return VStack(alignment: .leading, spacing: 6) {
            Text("\(label) · \(count) / \(limit) B").font(theme.body(13))
                .foregroundStyle(count > limit ? theme.danger : theme.muted)
            TextField(label, text: text, axis: multiline ? .vertical : .horizontal)
                .lineLimit(1...4).padding(12).background(theme.panel)
                .overlay(Rectangle().strokeBorder(theme.rule))
                .onChange(of: text.wrappedValue) { value in
                    if value.contains(where: \.isNewline) { text.wrappedValue = value.map { $0.isNewline ? " " : String($0) }.joined() }
                }
        }
    }
}
