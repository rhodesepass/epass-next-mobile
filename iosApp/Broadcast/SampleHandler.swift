import Foundation
import ReplayKit

/// ReplayKit starts this extension only after the user accepts the system
/// broadcast prompt. Video stays in the extension. Audio buffers are ignored.
/// All mutable state is isolated to the serial control queue.
final class SampleHandler: RPBroadcastSampleHandler, @unchecked Sendable {
    private let control = DispatchQueue(label: "cc.iccmc.epassnext.broadcast.control")
    private var lease: CastHandoff.Lease?
    private var stream: CastStream?
    private var verification: Task<Void, Never>?
    private var timer: DispatchSourceTimer?
    private var memory: DispatchSourceMemoryPressure?
    private var memoryPressure = false
    private var paused = false
    private var stoppingSince: TimeInterval?
    private var stopped = false
    private var ready = false
    private var recording = false
    private var pending: CastFirstFrame?
    private var pendingError: String?
    private var submitted = false
    private var started = 0.0
    private var lastReport = 0.0
    private var frames = 0
    private var rate = 2_500_000

    private var stage: String {
        if stoppingSince != nil { return "正在等待通行证返回显示帧数" }
        let title: String
        if paused { title = "系统广播已暂停" }
        else if !ready { title = verification != nil ? "正在验证通行证 Wi-Fi" : "正在连接无线副屏并准备编码器" }
        else if frames > 0 { title = "正在共享整个屏幕" }
        else if submitted { title = "正在编码并发送首帧" }
        else { title = "等待系统广播首帧" }
        return memoryPressure ? title + "（系统内存紧张）" : title
    }

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        control.async { [self] in
            guard !stopped, lease == nil else { return }
            do {
                let (permission, client) = try CastHandoff.consume()
                lease = permission
                started = ProcessInfo.processInfo.systemUptime
                lastReport = started
                let watcher = DispatchSource.makeTimerSource(queue: control)
                watcher.setEventHandler { [weak self] in self?.checkPermission() }
                watcher.schedule(deadline: .now() + 0.5, repeating: 0.5)
                timer = watcher
                watcher.resume()
                let pressure = DispatchSource.makeMemoryPressureSource(eventMask: [.normal, .warning, .critical], queue: control)
                pressure.setEventHandler { [weak self] in self?.memoryChanged() }
                memory = pressure
                pressure.resume()
                verification = Task { [weak self] in
                    do {
                        // PassHTTP proves the device's identity using a fresh
                        // challenge before sending any bearer-authenticated request.
                        try await client.verify()
                        try Task.checkCancellation()
                        let origin = client.origin, request = client.displayUpgradeRequest()
                        // Release the management socket before opening the display stream.
                        client.invalidate()
                        self?.control.async { [weak self] in self?.connect(origin: origin, request: request) }
                    } catch {
                        client.invalidate()
                        let detail = Self.verificationFailure(error)
                        self?.control.async { [weak self] in self?.end(detail) }
                    }
                }
            } catch { end(error.localizedDescription) }
        }
    }

    private static func verificationFailure(_ error: Error) -> String {
        if let network = error as? URLError {
            let hint: String
            switch network.code {
            case .notConnectedToInternet, .cannotConnectToHost, .networkConnectionLost:
                hint = "无法连接通行证，请检查手机的 Wi-Fi 和 ePass Next 的本地网络权限。"
            case .timedOut: hint = "通行证未在限定时间内回复，请检查 Wi-Fi。"
            default: hint = network.localizedDescription
            }
            return "系统广播验证失败（\(network.errorCode)）。\(hint)"
        }
        return "系统广播验证失败。\(error.localizedDescription)"
    }

    private func connect(origin: URL, request: Data) {
        verification = nil
        guard !stopped, let lease else { return }
        do {
            guard try CastHandoff.readReport(lease).phase == .verifying else {
                end("整屏投屏授权已取消。")
                return
            }
            if try CastHandoff.stopRequested(lease) {
                end(nil, summary: "投屏已取消，尚未连接无线副屏。")
                return
            }
            started = ProcessInfo.processInfo.systemUptime
            publish()
            guard !stopped else { return }
            let pipe = try CastStream(origin: origin)
            stream = pipe
            pipe.start(request: request, ready: { [weak self] in
                self?.control.async { [weak self] in
                    guard let self, !self.stopped, self.stoppingSince == nil else { return }
                    self.ready = true
                    self.startRecording()
                }
            }, update: { [weak self] count, rate in
                self?.control.async { [weak self] in
                    guard let self, !self.stopped else { return }
                    let first = self.frames == 0 && count > 0
                    self.frames = count
                    self.rate = rate
                    if first { self.publish() }
                }
            }, completion: { [weak self] summary in
                self?.control.async { [weak self] in
                    guard let self, !self.stopped else { return }
                    if self.stoppingSince != nil {
                        self.end(nil, summary: summary)
                    } else if self.frames == 0, !self.submitted, let issue = self.pendingError {
                        self.end("系统广播首帧准备失败。\(issue) \(summary)")
                    } else {
                        self.end(summary)
                    }
                }
            })
        } catch { end(error.localizedDescription) }
    }

    private func startRecording() {
        guard !stopped, stoppingSince == nil, ready, !paused, !recording, let stream else { publish(); return }
        recording = true
        submitted = pending != nil
        publish()
        guard !stopped else { return }
        stream.recordingStarted(firstFrame: pending)
        pending = nil
    }

    private func memoryChanged() {
        guard !stopped, let memory else { return }
        memoryPressure = !memory.data.contains(.normal)
        if memory.data.contains(.critical) {
            pending = nil
            if !ready { pendingError = "系统内存不足，已释放缓存画面。" }
        }
        publish()
    }

    private func checkPermission() {
        guard !stopped, let lease else { return }
        let now = ProcessInfo.processInfo.systemUptime
        do {
            if try CastHandoff.stopRequested(lease), stoppingSince == nil {
                stoppingSince = now
                pending = nil
                guard let stream else {
                    end(nil, summary: "投屏已取消，尚未连接无线副屏。")
                    return
                }
                // Hold the stream until its completion callback receives the
                // display's END1 acknowledgement or the timeout fires.
                stream.stop()
                publish()
                return
            }
        } catch { end(error.localizedDescription); return }
        if let stoppingSince, now - stoppingSince > 10 {
            end(nil, summary: "整屏投屏已停止，手机发送 \(frames) 帧，等待通行证回执超时。")
        } else if stoppingSince == nil && !ready && now - started > 16 {
            end(stream == nil ? "验证通行证 Wi-Fi 超时，请检查网络连接。" : "等待无线副屏连接超时。")
        } else if now - lastReport >= 3 { publish() }
    }

    private func publish(stage override: String? = nil) {
        guard !stopped, let lease else { return }
        lastReport = ProcessInfo.processInfo.systemUptime
        let phase: CastHandoff.Phase = !ready ? .verifying : (paused ? .paused : .streaming)
        do {
            try CastHandoff.publish(.init(phase: phase, frames: frames, bitrate: rate, stage: override ?? stage), lease)
        } catch { end(error.localizedDescription) }
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, CMSampleBufferDataIsReady(sampleBuffer),
              sampleBuffer.imageBuffer != nil else { return }
        autoreleasepool {
            let rotation = CMGetAttachment(sampleBuffer, key: RPVideoSampleOrientationKey as CFString,
                                           attachmentModeOut: nil) as? NSNumber
            let orientation = rotation?.int32Value ?? 1
            let pipe: CastStream? = control.sync {
                guard !stopped, stoppingSince == nil, !paused, lease != nil else { return nil }
                guard ready else {
                    // A static screen may yield only one sample, before verification
                    // completes. Keep one scaled NV12 copy, never a ReplayKit buffer.
                    if pending == nil, pendingError == nil, !memoryPressure {
                        publish(stage: "正在缩放并缓存系统广播首帧")
                        guard !stopped else { return nil }
                        do { pending = try CastFirstFrame(sampleBuffer, orientation: orientation) }
                        catch { pendingError = error.localizedDescription }
                    }
                    return nil
                }
                if !submitted {
                    submitted = true
                    publish()
                }
                return stream
            }
            pipe?.capture(sampleBuffer, orientation: orientation)
        }
    }

    override func broadcastPaused() {
        control.sync {
            paused = true
            pending = nil
            pendingError = nil
            publish()
        }
    }

    override func broadcastResumed() {
        control.sync { paused = false; startRecording() }
    }

    override func broadcastFinished() {
        // ReplayKit may tear down the process immediately on system stop.
        // Never wait for a socket callback on this thread.
        control.sync {
            let detail = frames == 0 ? "未送出画面，最后进度为「\(stage)」" : "手机发送 \(frames) 帧"
            end(nil, summary: "系统广播已结束，\(detail)，未收到通行证显示回执。", systemFinished: true)
        }
    }

    private func end(_ failure: String?, summary: String? = nil, systemFinished: Bool = false) {
        guard !stopped else { return }
        stopped = true
        let lastStage = stage
        verification?.cancel()
        verification = nil
        timer?.cancel()
        timer = nil
        memory?.cancel()
        memory = nil
        pending = nil
        if let lease {
            try? CastHandoff.publish(.init(phase: failure == nil ? .finished : .failed,
                                          frames: frames, bitrate: rate, stage: lastStage,
                                          failure: failure, summary: summary), lease)
        }
        lease = nil
        if stoppingSince == nil { stream?.stop() }
        stream = nil
        if !systemFinished, let message = failure ?? summary {
            // ReplayKit exposes only finishBroadcastWithError to the upload
            // extension. Keep user cancellation distinct from transport errors.
            let error = NSError(domain: failure == nil ? NSCocoaErrorDomain : "cc.iccmc.epassnext.broadcast",
                                code: failure == nil ? NSUserCancelledError : 1,
                                userInfo: [NSLocalizedDescriptionKey: message])
            DispatchQueue.main.async { [weak self] in self?.finishBroadcastWithError(error) }
        }
    }
}
