import AVFoundation
import SwiftUI

/// Keep a single, silent player while the editor switches panels. The playhead
/// is measured from the source's beginning, including after trimming.
@MainActor
final class MaterialPlayback: ObservableObject {
    let player = AVPlayer()
    @Published private(set) var position = 0.0
    @Published private(set) var playing = false
    @Published private(set) var failure: String?

    private var source: URL?
    private var range = 0.0...0.0
    private var tick: Any?
    private var ended: NSObjectProtocol?
    private var status: NSKeyValueObservation?
    private var seekID: UUID?
    private var cachedFrames: [URL: [CGImage]] = [:]

    init() {
        player.isMuted = true
        player.actionAtItemEnd = .pause
        tick = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 24), queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self, self.playing, self.seekID == nil else { return }
                let now = self.player.currentTime().seconds
                if now.isFinite { self.position = min(self.range.upperBound, max(self.range.lowerBound, now)) }
            }
        }
    }

    deinit {
        if let tick { player.removeTimeObserver(tick) }
        if let ended { NotificationCenter.default.removeObserver(ended) }
    }

    func setClip(_ clip: MaterialClip) {
        guard let file = clip.file, clip.length > 0 else { stop(); return }
        let replaced = source != file
        if replaced {
            stop()
            source = file
            let item = AVPlayerItem(url: file)
            player.replaceCurrentItem(with: item)
            status = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
                guard item.status == .failed else { return }
                Task { @MainActor [weak self] in
                    guard let self, self.player.currentItem === item else { return }
                    self.pause()
                    self.failure = "无法预览视频，请更换视频。"
                }
            }
            ended = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime,
                                                          object: item, queue: .main) { [weak self, weak item] _ in
                MainActor.assumeIsolated {
                    guard let self, let item, self.player.currentItem === item, self.playing, self.seekID == nil else { return }
                    self.seek(to: self.range.lowerBound)
                }
            }
        }
        range = clip.start...clip.end
        player.currentItem?.forwardPlaybackEndTime = CMTime(seconds: clip.end, preferredTimescale: 60_000)
        if replaced || !range.contains(position) || (playing && position >= clip.end) {
            seek(to: clip.start)
        }
    }

    func toggle() {
        guard source != nil, failure == nil else { return }
        if playing { pause(); return }
        playing = true
        if position >= range.upperBound - 0.05 { seek(to: range.lowerBound) }
        else if seekID == nil { player.play() }
    }

    func pause() {
        playing = false
        player.pause()
    }

    func stop() {
        pause()
        source = nil
        seekID = nil
        if let ended { NotificationCenter.default.removeObserver(ended) }
        ended = nil
        status = nil
        player.currentItem?.cancelPendingSeeks()
        player.replaceCurrentItem(with: nil)
        position = 0
        failure = nil
    }

    /// Only the latest drag or loop restart may resume this player.
    func seek(to seconds: Double) {
        guard source != nil else { return }
        let target = min(range.upperBound, max(range.lowerBound, seconds))
        position = playing && target >= range.upperBound ? range.lowerBound : target
        let id = UUID()
        seekID = id
        let time = CMTime(seconds: position, preferredTimescale: 60_000)
        player.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] finished in
            Task { @MainActor [weak self] in
                guard let self, self.seekID == id else { return }
                self.seekID = nil
                if finished && self.playing { self.player.play() }
            }
        }
    }

    func thumbnails(_ url: URL, duration: Double) async throws -> [CGImage] {
        if let frames = cachedFrames[url] { return frames }
        let generator = AVAssetImageGenerator(asset: AVURLAsset(url: url))
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 160, height: 160)
        let tolerance = CMTime(value: 1, timescale: 10)
        generator.requestedTimeToleranceBefore = tolerance
        generator.requestedTimeToleranceAfter = tolerance
        let frames = try await withTaskCancellationHandler {
            var frames: [CGImage] = []
            for index in 0..<10 {
                try Task.checkCancellation()
                let seconds = min(duration * Double(index) / 9, max(0, duration - 0.001))
                let time = CMTime(seconds: seconds, preferredTimescale: 60_000)
                if let frame = try? await generator.image(at: time) { frames.append(frame.image) }
                else if let last = frames.last { frames.append(last) }
            }
            try Task.checkCancellation()
            return frames
        } onCancel: {
            generator.cancelAllCGImageGeneration()
        }
        if !frames.isEmpty {
            if cachedFrames.count >= 2 { cachedFrames.removeAll() }
            cachedFrames[url] = frames
        }
        return frames
    }
}

/// The outer 12 points on either side leave room for the two handles even
/// when the whole clip is selected. Keep the initial target throughout a drag.
struct MaterialTrack {
    enum Target { case start, end, seek }
    let width: CGFloat
    let duration: Double

    private var usable: CGFloat { max(1, width - 24) }

    func x(_ seconds: Double) -> CGFloat {
        12 + usable * min(1, max(0, seconds / max(0.001, duration)))
    }

    func seconds(_ x: CGFloat) -> Double {
        min(1, max(0, (x - 12) / usable)) * duration
    }

    func target(at point: CGFloat, start: Double, end: Double) -> Target {
        let left = abs(point - x(start)), right = abs(point - x(end))
        if min(left, right) > 18 { return .seek }
        return left <= right ? .start : .end
    }

    static func edit(_ target: Target, seconds: Double, clip: inout MaterialClip) {
        switch target {
        case .start: clip.start = max(0, min(clip.end - 0.5, seconds))
        case .end: clip.end = min(clip.duration, max(clip.start + 0.5, seconds))
        case .seek: break
        }
    }
}

struct MaterialTimeline: View {
    @Binding var clip: MaterialClip
    @ObservedObject var playback: MaterialPlayback
    @Environment(\.nextTheme) private var theme
    @Environment(\.scenePhase) private var phase
    @GestureState private var touching = false
    @State private var drag: (target: MaterialTrack.Target, anchor: Double)?
    @State private var images = [CGImage]()
    @State private var loading = true

    nonisolated static func time(_ seconds: Double) -> String {
        let tenths = Int(max(0, seconds) * 10 + 0.000001)
        return String(format: "%02d:%02d.%d", tenths / 600, tenths / 10 % 60, tenths % 10)
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                Button(action: playback.toggle) {
                    Image(systemName: playback.playing ? "pause.fill" : "play.fill")
                        .font(.system(size: 19))
                        .frame(width: 40, height: 40).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(playback.playing ? "暂停" : "播放")
                .disabled(playback.failure != nil)
                if let failure = playback.failure {
                    Text(failure).foregroundStyle(theme.danger)
                } else {
                    Text("\(Self.time(playback.position - clip.start)) / \(Self.time(clip.length))")
                        .monospacedDigit().foregroundStyle(theme.muted)
                }
                Spacer(minLength: 0)
            }
            .font(theme.body(14)).lineLimit(1).minimumScaleFactor(0.7)
            .frame(height: 40)
            GeometryReader { geometry in
                let track = MaterialTrack(width: geometry.size.width, duration: clip.duration)
                ZStack {
                    strip.padding(.horizontal, 12)
                    markers(track)
                }
                .contentShape(Rectangle())
                .gesture(gesture(track))
                .accessibilityRepresentation {
                    adjustable("起点", .start, clip.start)
                    adjustable("终点", .end, clip.end)
                    adjustable("播放位置", .seek, playback.position)
                }
            }.frame(height: 44).padding(.vertical, 2)
        }
        .padding(.horizontal, 12)
        .frame(height: 88)
        .onChange(of: touching) { if !$0 { drag = nil } }
        .onChange(of: phase) { if $0 != .active { playback.pause() } }
        .task(id: clip.file) {
            drag = nil
            images = []
            loading = true
            guard let file = clip.file else { return }
            let frames = try? await playback.thumbnails(file, duration: clip.duration)
            guard !Task.isCancelled, clip.file == file else { return }
            images = frames ?? []
            loading = false
        }
    }

    private var strip: some View {
        GeometryReader { geometry in
            Color(white: 0.1)
            if images.isEmpty {
                Text(loading ? "正在生成缩略图…" : "暂无缩略图")
                    .font(theme.body(12)).foregroundStyle(.white.opacity(0.65))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                HStack(spacing: 0) {
                    ForEach(images.indices, id: \.self) { index in
                        Image(decorative: images[index], scale: 1)
                            .resizable().scaledToFill()
                            .frame(width: geometry.size.width / CGFloat(images.count), height: geometry.size.height)
                            .clipped()
                    }
                }
            }
        }
    }

    private func markers(_ track: MaterialTrack) -> some View {
        let start = track.x(clip.start), end = track.x(clip.end), now = track.x(playback.position)
        let gold = Color(red: 1, green: 193 / 255, blue: 7 / 255)
        return Canvas { context, size in
            func bar(_ left: CGFloat, _ right: CGFloat) -> Path {
                Path(CGRect(x: left, y: 0, width: max(0, right - left), height: size.height))
            }
            let dim = GraphicsContext.Shading.color(.black.opacity(0.8))
            context.fill(bar(12, start), with: dim)
            context.fill(bar(end, size.width - 12), with: dim)
            context.stroke(bar(start, end), with: .color(gold), lineWidth: 2)
            context.fill(bar(start - 6, start), with: .color(gold))
            context.fill(bar(end, end + 6), with: .color(gold))
            context.fill(bar(now - 1, now + 1), with: .color(.white))
        }
    }

    private func gesture(_ track: MaterialTrack) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .updating($touching) { _, state, _ in state = true }
            .onChanged { change in
                if drag == nil {
                    let mode = track.target(at: change.startLocation.x, start: clip.start, end: clip.end)
                    drag = (mode, mode == .start ? clip.start : clip.end)
                }
                guard let drag else { return }
                if drag.target == .seek {
                    playback.seek(to: track.seconds(change.location.x))
                } else {
                    adjust(drag.target, track.seconds(track.x(drag.anchor) + change.translation.width))
                }
            }
            .onEnded { _ in drag = nil }
    }

    private func adjust(_ target: MaterialTrack.Target, _ seconds: Double) {
        if target == .seek { playback.seek(to: seconds); return }
        var next = clip
        MaterialTrack.edit(target, seconds: seconds, clip: &next)
        guard next.start != clip.start || next.end != clip.end else { return }
        clip = next
        playback.setClip(next)
    }

    private func adjustable(_ label: String, _ target: MaterialTrack.Target, _ value: Double) -> some View {
        Slider(value: Binding(get: { value }, set: { adjust(target, $0) }), in: 0...max(0.5, clip.duration)) {
            Text(label)
        }.accessibilityValue(Self.time(value))
    }
}
