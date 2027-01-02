import SwiftUI

@main
struct EPassNext: App {
    var body: some Scene {
        WindowGroup { AppShell() }
    }
}

enum AppTab: String, CaseIterable, Identifiable {
    case device, photos, materials, street, apps
    var id: String { rawValue }

    var title: String {
        switch self {
        case .device: return "设备"
        case .photos: return "扩列图"
        case .materials: return "素材"
        case .street: return "擦身通信"
        case .apps: return "应用"
        }
    }

    var symbol: String {
        switch self {
        case .device: return "house.fill"
        case .photos: return "photo.fill"
        case .materials: return "folder.fill"
        case .street: return "arrow.left.arrow.right"
        case .apps: return "square.grid.3x3.fill"
        }
    }
}

private struct ActiveTabKey: EnvironmentKey { static var defaultValue: AppTab { .device } }

private struct DevicePickerKey: EnvironmentKey {
    static let defaultValue: () -> Void = {}
}

extension EnvironmentValues {
    var activeTab: AppTab {
        get { self[ActiveTabKey.self] }
        set { self[ActiveTabKey.self] = newValue }
    }
    var showPicker: () -> Void {
        get { self[DevicePickerKey.self] }
        set { self[DevicePickerKey.self] = newValue }
    }
}

/// A document can arrive before SwiftUI has created the target tab.
private final class DocumentInbox: ObservableObject {
    struct Request: Identifiable {
        let id = UUID()
        let tab: AppTab
        let url: URL
    }
    @Published var pending: Request?
}

private struct DocumentReceiver: ViewModifier {
    @EnvironmentObject private var inbox: DocumentInbox
    @Environment(\.activeTab) private var current
    let tab: AppTab
    let open: (URL) -> Void

    func body(content: Content) -> some View {
        content.task(id: current == tab ? inbox.pending?.id : nil) {
            guard !Task.isCancelled, current == tab, let item = inbox.pending, item.tab == tab else { return }
            inbox.pending = nil
            open(item.url)
        }
    }
}

extension View {
    func receiveDocument(for tab: AppTab, open: @escaping (URL) -> Void) -> some View {
        modifier(DocumentReceiver(tab: tab, open: open))
    }
}

private struct AppShell: View {
    @StateObject private var inbox = DocumentInbox()
    @StateObject private var link = DeviceLink()
    @State private var path = [DeviceTool]()
    @State private var initialCode: String?

    @Environment(\.nextTheme) private var theme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var selected = AppTab.device
    @State private var showingScanner = false

    private var fade: Animation? { reduceMotion ? nil : .easeInOut(duration: 0.18) }

    var body: some View {
        GeometryReader { bounds in
            let rail = bounds.size.width > bounds.size.height && bounds.size.width >= 520
            let layout = rail ? AnyLayout(HStackLayout(spacing: 0)) : AnyLayout(VStackLayout(spacing: 0))
            layout {
                if rail {
                    ScrollView { destinations(vertical: true) }
                        .frame(width: 72).background(theme.panel)
                }
                TabView(selection: $selected) {
                    ForEach(AppTab.allCases) { tab in
                        page(tab)
                            .background(theme.page.ignoresSafeArea())
                            .toolbar(.hidden, for: .tabBar)
                            .tag(tab)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                if !rail { destinations(vertical: false) }
            }
        }
        .safeAreaInset(edge: .top, spacing: 0) {
            CastBanner(onCastPage: selected == .device && path.last == .cast)
        }
        .foregroundStyle(theme.ink)
        .font(theme.body())
        .background(theme.page.ignoresSafeArea())
        .tint(theme.accent)
        .sheet(isPresented: $showingScanner, onDismiss: { initialCode = nil }) {
            ScannerSheet(initialCode: initialCode)
        }
        .transferNetworkOverlay()
        .environment(\.showPicker, { showingScanner = true })
        .environment(\.activeTab, selected)
        .environmentObject(inbox)
        .environmentObject(link)
        .environmentObject(link.network)
        .onOpenURL { url in
            guard !link.updatingFirmware else { return }
            if url.isFileURL {
                switch url.pathExtension.lowercased() {
                case "zip":
                    selected = .materials
                    inbox.pending = .init(tab: .materials, url: url)
                case "eppk":
                    selected = .apps
                    inbox.pending = .init(tab: .apps, url: url)
                default: break
                }
            } else if url.scheme == "https", url.host == "epnext.iccmc.cc", url.path == "/pair" {
                initialCode = url.absoluteString
                showingScanner = true
            }
        }
    }

    @ViewBuilder private func page(_ tab: AppTab) -> some View {
        switch tab {
        case .device:
            NavigationStack(path: $path) {
                DeviceDashboard(scan: { showingScanner = true }, open: { path.append($0) })
                    .background(theme.page.ignoresSafeArea())
                    .navigationDestination(for: DeviceTool.self) { tool in
                        tool.destination
                            .navigationTitle(tool.info.title)
                            .navigationBarTitleDisplayMode(.inline)
                            .toolbarBackground(theme.panel, for: .navigationBar)
                            .background(theme.page.ignoresSafeArea())
                    }
            }
        case .photos: DisplayImagesPage()
        case .materials: MaterialsPage()
        case .street: StreetPassPage()
        case .apps: AppsPage()
        }
    }

    private func destinations(vertical: Bool) -> some View {
        let layout = vertical ? AnyLayout(VStackLayout(spacing: 0)) : AnyLayout(HStackLayout(spacing: 0))
        return layout {
            ForEach(AppTab.allCases) { tab in
                let active = selected == tab
                Button {
                    withAnimation(fade) {
                        if tab == .device { path.removeAll() }
                        selected = tab
                    }
                } label: {
                    VStack(spacing: 3) {
                        Image(systemName: tab.symbol)
                            .font(.system(size: 20, weight: .medium))
                            .frame(height: 24).accessibilityHidden(true)
                        Text(tab.title).font(theme.body(12).weight(active ? .semibold : .regular))
                            .multilineTextAlignment(.center)
                    }
                    .padding(.vertical, 6)
                    .frame(maxWidth: .infinity, minHeight: 56)
                    .foregroundStyle(active ? theme.accent : theme.muted)
                    .background(active ? theme.highlight : theme.panel, ignoresSafeAreaEdges: [])
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(link.updatingFirmware)
                .accessibilityIdentifier("tab-\(tab.id)")
                .accessibilityAddTraits(active ? .isSelected : [])
            }
        }
        .background(theme.panel)
    }
}
