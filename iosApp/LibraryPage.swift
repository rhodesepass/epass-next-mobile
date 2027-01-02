import SwiftUI
import VisionKit
import AVFoundation

@MainActor final class DeviceJob: ObservableObject {
    @Published var busy = false
    @Published var message = ""
    @Published var failure = false
    private var task: Task<Void, Never>?

    func perform(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        message = ""
        failure = false
        task = Task {
            defer { busy = false; task = nil }
            do { try await operation() }
            catch is CancellationError { message = "已取消" }
            catch { message = error.localizedDescription; failure = true }
        }
    }

    func cancel() { task?.cancel() }
}

/// Track the last attempted load. A transport error must not trigger a retry loop.
private struct DevicePageLoad: ViewModifier {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.activeTab) private var tab
    @ObservedObject var job: DeviceJob
    @State private var attempted: Int?
    let action: () -> Void

    func body(content: Content) -> some View {
        let ready = tab == .device && link.connected && !link.operationActive && !link.busy && !job.busy
        let generation = ready ? link.connectionGeneration : nil
        content.task(id: generation) {
            guard let generation, generation != attempted, !Task.isCancelled else { return }
            attempted = generation
            action()
        }
    }
}

extension View {
    func loadDevicePage(whenIdle job: DeviceJob, action: @escaping () -> Void) -> some View {
        modifier(DevicePageLoad(job: job, action: action))
    }
}

struct JobStatus: View {
    @ObservedObject var job: DeviceJob
    @Environment(\.nextTheme) private var theme
    var body: some View {
        if job.busy { ProgressView().frame(maxWidth: .infinity) }
        if !job.message.isEmpty {
            Text(job.message).font(theme.body(14))
                .foregroundStyle(job.failure ? theme.danger : theme.data)
                .textSelection(.enabled)
        }
    }
}

struct DevicePrompt: View {
    @Environment(\.showPicker) private var showPicker
    @Environment(\.nextTheme) private var theme
    var message = "请通过蓝牙连接通行证。"
    var body: some View {
        Panel {
            SectionHeading("设备连接")
            Text(message).foregroundStyle(theme.muted)
            Button("选择蓝牙设备", action: showPicker).buttonStyle(ActionStyle())
        }
    }
}

struct ScannerSheet: View {
    @EnvironmentObject private var link: DeviceLink
    @Environment(\.nextTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var camera = false
    @State private var manual = false
    @State private var code = ""
    @State private var error = ""
    @State private var started = false
    @State private var didPick = false
    let initialCode: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    SectionHeading("选择蓝牙设备")
                    Spacer()
                    Button("关闭") {
                        if didPick && link.busy { link.cancelPairing() }
                        dismiss()
                    }.frame(minWidth: 48, minHeight: 48)
                }
                if let prompt = link.pairingPrompt {
                    Text(prompt).font(theme.heading(18)).foregroundStyle(theme.accent)
                        .padding(14).frame(maxWidth: .infinity).background(theme.inset)
                }
                if link.busy || link.scanning { ProgressView().frame(maxWidth: .infinity) }
                Text(link.message).foregroundStyle(theme.muted)
                if !error.isEmpty { Text(error).foregroundStyle(theme.danger) }
                VStack(spacing: 12) {
                    Button { openCamera() } label: {
                        Label("扫码配对新设备", systemImage: "qrcode.viewfinder")
                    }.buttonStyle(ActionStyle())
                    HStack {
                        Button("输入配对链接") { manual = true }
                        Spacer()
                        Button("重新扫描") { error = ""; link.start() }
                    }.frame(minHeight: 44)
                    ForEach(link.devices) { device in
                        Button {
                            didPick = true
                            link.connect(device)
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(device.name).font(theme.heading())
                                    Text(device.detail).font(theme.body(13)).foregroundStyle(theme.data)
                                }
                                Spacer()
                                if device.selectable { Image(systemName: "chevron.right") }
                            }.padding(12).background(theme.inset)
                        }.buttonStyle(.plain).disabled(!device.selectable)
                    }
                }.disabled(link.busy || link.operationActive)
                Text("在通行证上打开「设置 → 连接与设备 → 蓝牙与设备 → 配对新设备」，扫码或点选附近的设备。")
                    .font(theme.body(13)).foregroundStyle(theme.muted)
            }
            .font(theme.body()).padding(20)
        }
        .foregroundStyle(theme.ink).tint(theme.accent)
        .background(theme.panel.ignoresSafeArea())
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .interactiveDismissDisabled(link.busy)
        .onAppear {
            guard !started else { return }
            started = true
            if let initialCode { startPair(initialCode) } else { link.start() }
        }
        .onDisappear { if !camera { link.stop() } }
        .onChange(of: link.connectionGeneration) { _ in
            if link.connected { dismiss() }
        }
        .alert("输入配对链接", isPresented: $manual) {
            SecureField("通行证配对链接", text: $code)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
            Button("配对") { startPair(code); code = "" }
            Button("取消", role: .cancel) { code = "" }
        }
        .fullScreenCover(isPresented: $camera) {
            ZStack(alignment: .topTrailing) {
                PairCamera { result in
                    camera = false
                    switch result {
                    case .success(let value): startPair(value)
                    case .failure(let failure): error = failure.localizedDescription
                    }
                }.ignoresSafeArea()
                Button("取消") { camera = false }.buttonStyle(.borderedProminent).padding()
            }
        }
    }

    private func startPair(_ value: String) {
        error = ""
        didPick = true
        link.pair(code: value.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    private func openCamera() {
        Task {
            guard DataScannerViewController.isSupported,
                  await AVCaptureDevice.requestAccess(for: .video), DataScannerViewController.isAvailable else {
                error = "相机不可用，请允许相机权限或输入配对链接。"
                return
            }
            camera = true
        }
    }
}

private struct PairCamera: UIViewControllerRepresentable {
    let done: (Result<String, Error>) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(done: done) }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                                recognizesMultipleItems: false, isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        Task { @MainActor in
            do { try scanner.startScanning() }
            catch { done(.failure(error)) }
        }
        return scanner
    }

    func updateUIViewController(_ controller: DataScannerViewController, context: Context) {}
    static func dismantleUIViewController(_ controller: DataScannerViewController, coordinator: Coordinator) {
        controller.stopScanning()
    }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let done: (Result<String, Error>) -> Void
        init(done: @escaping (Result<String, Error>) -> Void) { self.done = done }

        func dataScanner(_ scanner: DataScannerViewController, didAdd addedItems: [RecognizedItem],
                         allItems: [RecognizedItem]) {
            for case .barcode(let code) in addedItems {
                guard let text = code.payloadStringValue, scanner.isScanning else { continue }
                scanner.stopScanning()
                done(.success(text))
                return
            }
        }
    }
}
