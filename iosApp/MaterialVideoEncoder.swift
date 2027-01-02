import AVFoundation

/// Encode first, then mux the compressed samples unchanged. AVAssetWriter's
/// own HEVC encoder can enable scaling lists that libsrgnvdec rejects.
final class MaterialVideoEncoder {
    private let fps: Int32
    private let writer: AVAssetWriter
    private var input: AVAssetWriterInput?
    private var hardware: CastEncoder?
    private var software: OpaquePointer?
    private var validator = CastWire()
    private(set) var fallback: Bool

    init(target: URL, fps: Int32, codec: CastCodec = .system) throws {
        guard (1...60).contains(fps) else { throw MaterialError("视频帧率无效") }
        self.fps = fps
        self.fallback = codec == .compatible
        self.writer = try AVAssetWriter(outputURL: target, fileType: .mp4)
    }

    deinit {
        if writer.status == .writing { writer.cancelWriting() }
        if let software { cast_x265_close(software) }
    }

    private func encode(_ frame: CMSampleBuffer) throws -> CMSampleBuffer {
        guard let image = frame.imageBuffer, CVPixelBufferGetWidth(image) == 720,
              CVPixelBufferGetHeight(image) == 1280,
              CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        else { throw MaterialError("无法读取 720 × 1280 视频画面") }
        let pts = frame.presentationTimeStamp
        let duration = frame.duration.isNumeric && frame.duration > .zero ? frame.duration : CMTime(value: 1, timescale: fps)
        // Only switch encoders before committing the first sample. MP4 stores
        // one set of HEVC parameters, and later frames depend on earlier ones.
        if !fallback {
            do {
                let encoder = try hardware ?? CastEncoder(fps: Int(fps), bitRate: 3_500_000)
                guard let sample = try encoder.encode(image, pts: pts, duration: duration) else {
                    throw MaterialError("HEVC 编码器未输出视频帧")
                }
                _ = try validator.frame(sample)
                hardware = encoder
                return sample
            } catch {
                guard input == nil else { throw MaterialError("视频编码中断，请重新导出") }
                fallback = true
            }
        }
        if software == nil { software = cast_x265_open_material(fps) }
        guard let software, let sample = cast_x265_copy_material_sample(software, image, pts, duration) else {
            throw MaterialError("无法生成兼容的 H.265 视频")
        }
        return sample
    }

    func append(_ frame: CMSampleBuffer) async throws {
        try Task.checkCancellation()
        let sample = try encode(frame)
        if input == nil {
            guard let format = sample.formatDescription else { throw MaterialError("未找到 HEVC 参数") }
            let track = AVAssetWriterInput(mediaType: .video, outputSettings: nil, sourceFormatHint: format)
            guard writer.canAdd(track) else { throw MaterialError("本机无法写入 H.265 视频") }
            writer.add(track)
            guard writer.startWriting() else { throw writer.error ?? MaterialError("无法创建视频文件") }
            writer.startSession(atSourceTime: .zero)
            input = track
        }
        guard let input else { throw MaterialError("无法创建视频轨") }
        let deadline = Date().addingTimeInterval(20)
        while !input.isReadyForMoreMediaData {
            guard writer.status == .writing, Date() < deadline else { throw writer.error ?? MaterialError("等待视频写入超时") }
            try await Task.sleep(nanoseconds: 6_000_000)
        }
        guard input.append(sample) else { throw writer.error ?? MaterialError("无法写入视频帧") }
    }

    func finish() async throws {
        try Task.checkCancellation()
        guard let input else { throw MaterialError("选区内没有可读取的视频帧") }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? MaterialError("视频压制失败") }
    }
}
