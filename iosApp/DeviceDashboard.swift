import EPassShared
import SwiftUI

private struct IdentityHeader: UIViewControllerRepresentable {
    let dark: Bool
    let status: String

    func makeUIViewController(context: Context) -> UIViewController {
        DesignBridgeKt.deviceIdentityController(dark: dark, status: status)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

private struct BluetoothGlyph: Shape {
    func path(in rect: CGRect) -> Path {
        var path = Path()
        let points: [CGPoint] = [.init(x: 3, y: 4), .init(x: 15, y: 15),
                                 .init(x: 9, y: 19), .init(x: 9, y: 1),
                                 .init(x: 15, y: 5), .init(x: 3, y: 16)]
        path.addLines(points)
        return path
    }
}

enum DeviceTool: String, CaseIterable, Identifiable {
    case settings, cast, files, logo, update, terminal, debug, about
    var id: String { rawValue }

    @ViewBuilder var destination: some View {
        switch self {
        case .settings: DeviceSettingsPage()
        case .cast: CastPage()
        case .files: DeviceFilesPage()
        case .logo: LogoView()
        case .update: UpdatesPage()
        case .terminal: TerminalPage()
        case .debug: DebugPage()
        case .about: AboutPage()
        }
    }

    var info: (symbol: String, title: String, detail: String) {
        switch self {
        case .settings: return ("gearshape", "ePass 设置", "显示、播放、时间和网络")
        case .cast: return ("airplayvideo", "手机投屏", "连接无线副屏，按需开启热点")
        case .files: return ("folder", "文件管理", "蓝牙浏览，大文件自动使用 Wi-Fi")
        case .logo: return ("photo", "开机 Logo", "预览、设置或恢复启动图")
        case .update: return ("arrow.down.to.line", "系统更新", "查看固件版本，升级系统和预装组件")
        case .terminal: return ("terminal", "无线终端", "通过蓝牙收发 APP 串口")
        case .debug: return ("wrench.adjustable", "调试工具", "设备控制、实时日志和诊断采集")
        case .about:
            let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "—"
            return ("info.circle", "关于管理器", "iOS · \(version)")
        }
    }
}

struct DeviceDashboard: View {
    let scan: () -> Void
    let open: (DeviceTool) -> Void
    @EnvironmentObject private var link: DeviceLink
    @EnvironmentObject private var network: PassNetwork
    @State private var rename = false
    @State private var alias = ""
    @State private var forget = false
    @Environment(\.nextTheme) private var theme
    @ScaledMetric(relativeTo: .body) private var statusHeight = 22.0

    var body: some View {
        GeometryReader { proxy in
            let size = proxy.size
            if size.width >= 540 && size.width > size.height {
                let width = min(380, max(280, size.width * 0.36))
                HStack(alignment: .top, spacing: 12) {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 12) {
                            SectionHeading("设备管理")
                            connectionPanel
                        }
                    }
                    .frame(width: width)
                    ScrollView {
                        let count = size.width - width >= 460 ? 2 : 1
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: count),
                                  spacing: 8) {
                            tools(tileHeight: min(100, max(68, (size.height - 48) / 4)))
                        }
                    }
                }
                .padding(12)
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        SectionHeading("设备管理")
                        connectionPanel
                        VStack(spacing: 0) { tools() }
                    }
                    .padding(.horizontal, 20)
                    .padding(.vertical, 16)
                }
            }
        }
        .alert("修改蓝牙别名", isPresented: $rename) {
            TextField("留空恢复默认", text: $alias)
            Button("取消", role: .cancel) {}
            Button("保存") { link.rename(alias) }.disabled(alias.utf8.count > 32)
        } message: { Text("最多 32 个 UTF-8 字节") }
        .alert("忘记此设备的绑定？", isPresented: $forget) {
            Button("取消", role: .cancel) {}
            Button("确认忘记", role: .destructive) { link.forget() }
        } message: { Text("将断开 \(link.peerID ?? "") 并清除本机的绑定记录，下次连接需要重新配对。") }
    }

    private var connectionPanel: some View {
        Panel {
            let status = link.connected ? (network.client != nil ? "蓝牙 · Wi-Fi 已连接" : "蓝牙已连接") : "尚未连接设备"
            IdentityHeader(dark: theme.dark, status: status)
                .id("\(theme.dark)-\(status)")
                .frame(height: 88 + max(22, statusHeight))
                .allowsHitTesting(false)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("ePass Next，\(status)")
            if !link.status.isEmpty { Text(link.status).font(theme.body(13)).foregroundStyle(theme.muted) }
            if let device = link.identity {
                if !link.deviceAlias.isEmpty { Text(link.deviceAlias).font(theme.heading(19)) }
                let model = ["model", "platform"].compactMap { device[$0] as? String }
                    .filter { !$0.isEmpty && $0 != "unknown" }.joined(separator: " · ")
                if !model.isEmpty { Text(model).font(theme.heading()) }
                HStack {
                    Text(link.battery.isEmpty ? "电量未知" : link.battery).foregroundStyle(theme.data)
                    Spacer()
                    Button { link.refreshPower() } label: {
                        Image(systemName: "arrow.clockwise").frame(width: 44, height: 44)
                    }.accessibilityLabel("刷新电量").disabled(link.operationActive || link.busy)
                }
                NavigationLink(value: DeviceTool.settings) {
                    Label(network.client != nil ? "已连接 Wi-Fi · 管理网络" : "设备设置与无线网络", systemImage: "wifi")
                }
                Text("\(link.peerID ?? "—") · BMC \(device["bmc_version"] as? String ?? "—")")
                    .font(theme.number).textSelection(.enabled)
                if !link.automaticClock.isEmpty { Text(link.automaticClock).font(theme.body(13)) }
                HStack(spacing: 20) {
                    Button("改名") { alias = link.deviceAlias; rename = true }
                    Button("忘记绑定", role: .destructive) { forget = true }
                    Spacer()
                    Button("断开连接") { link.disconnect() }
                }
                .frame(minHeight: 48)
                .disabled(link.operationActive || link.busy)
            }
            theme.rule.frame(height: 1)
            Button(action: scan) {
                HStack(spacing: 6) {
                    BluetoothGlyph().stroke(style: StrokeStyle(lineWidth: 1.7, lineJoin: .round))
                        .frame(width: 18, height: 20).accessibilityHidden(true)
                    Text(link.connected ? "选择蓝牙设备" : "无线连接")
                }
            }
            .buttonStyle(ActionStyle())
            .disabled(link.busy || link.operationActive)
            .accessibilityIdentifier("wireless")
        }
    }

    private func tools(tileHeight: CGFloat? = nil) -> some View {
        ForEach(DeviceTool.allCases) { tool in
            let item = tool.info
            Button {
                open(tool)
            } label: {
                VStack(alignment: .leading, spacing: 0) {
                    if tileHeight == nil { theme.rule.frame(height: 1) }
                    HStack(spacing: tileHeight == nil ? 14 : 8) {
                        Image(systemName: item.symbol).font(.system(size: 19))
                            .foregroundStyle(tileHeight == nil ? theme.ink : theme.accent)
                            .frame(width: 22).accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.title).font(theme.heading(15))
                            if tileHeight == nil { detail(item.detail) }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(theme.muted).accessibilityHidden(true)
                    }
                    .padding(.vertical, tileHeight == nil ? 8 : 0)
                    .frame(minHeight: tileHeight == nil ? 58 : nil)
                    if tileHeight != nil { detail(item.detail).padding(.top, 4) }
                }
                .padding(.horizontal, tileHeight == nil ? 0 : 9)
                .padding(.vertical, tileHeight == nil ? 0 : 8)
                .frame(maxWidth: .infinity, minHeight: tileHeight, alignment: .leading)
                .background(tileHeight == nil ? Color.clear : theme.panel)
                .contentShape(Rectangle())
            }
            .buttonStyle(ToolStyle())
            .accessibilityIdentifier("tool-\(tool.id)")
        }
    }

    private func detail(_ text: String) -> some View {
        Text(text).font(theme.body(13)).foregroundStyle(theme.muted)
    }

    private struct ToolStyle: ButtonStyle {
        @Environment(\.nextTheme) private var theme

        func makeBody(configuration: Configuration) -> some View {
            configuration.label
                .multilineTextAlignment(.leading)
                .foregroundStyle(theme.ink)
                .opacity(configuration.isPressed ? 0.6 : 1)
        }
    }
}

private struct AboutPage: View {
    @Environment(\.nextTheme) private var theme

    var body: some View {
        ScrollView {
            VStack(spacing: 18) {
                Image("epass_next_silk").resizable().scaledToFit().frame(width: 184)
                    .accessibilityLabel("ePass Next")
                Text("ePass Next 手机管理器").font(theme.heading(20))
                Text(DeviceTool.about.info.detail).font(theme.number)
                Link("使用指南", destination: URL(string: "https://epnext.iccmc.cc/docs")!)
                Text("GNU GPL v3").font(theme.body(13)).foregroundStyle(theme.muted)
            }.frame(maxWidth: .infinity).padding(24)
        }
    }
}
