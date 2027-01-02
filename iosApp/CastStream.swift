import Foundation
import Network
import VideoToolbox

/// epass-display/1 uses little-endian packet headers and four-byte big-endian HEVC NAL lengths.
struct CastWire {
    private var configuration: Data?
    private var previousSets = [Data](repeating: Data(), count: 3)
    private let checkReceiver: Bool

    init(checkReceiver: Bool = true) { self.checkReceiver = checkReceiver }
    private static let maxSize = 1 << 20

    static func verify(_ header: Data) throws {
        guard header.count <= 4096, header.suffix(4) == Data("\r\n\r\n".utf8),
              let text = String(data: header, encoding: .ascii) else { throw PassIssue("无线副屏握手回复无效") }
        let lines = text.components(separatedBy: "\r\n")
        guard let first = lines.first, first.wholeMatch(of: #/HTTP\/1\.[01] [0-9]{3}( .*)?/#) != nil,
              let status = Int(first.dropFirst(9).prefix(3)) else { throw PassIssue("无线副屏握手状态无效") }
        guard status == 101 else {
            if status == 401 || status == 403 { throw PassIssue("无线副屏授权已失效，请重新验证 Wi-Fi（HTTP \(status)）") }
            throw PassIssue("设备拒绝投屏（HTTP \(status)），请确认通行证已回到主界面且没有其他投屏")
        }
        guard lines.dropFirst().contains(where: {
            let fields = $0.lowercased().split(separator: ":", maxSplits: 1)
            return fields.count == 2 && fields[0] == "upgrade" &&
                fields[1].trimmingCharacters(in: .whitespaces) == "epass-display/1"
        }) else { throw PassIssue("无线副屏协议不兼容") }
    }

    static func packet(_ tag: String, _ payload: Data = Data()) -> Data {
        var bytes = Data(tag.utf8)
        bytes.appendLE(payload.count, 4)
        bytes.append(payload)
        return bytes
    }

    // Rebuild the same minimal hvcC as Android DisplayStream.configuration().
    // Apple's container may include other arrays (e.g. SEI) or use shorter NAL lengths.
    static func configuration(_ sets: [Data]) throws -> Data {
        guard sets.count == 3, sets.allSatisfy({ (2...65535).contains($0.count) }) else {
            throw PassIssue("HEVC 缺少完整的 VPS、SPS 或 PPS")
        }
        var profile = Data(), zeros = 0
        for byte in sets[1].dropFirst(2) {
            if zeros == 2 && byte == 3 { zeros = 0; continue }
            profile.append(byte)
            zeros = byte == 0 ? zeros + 1 : 0
            if profile.count == 13 { break }
        }
        guard profile.count == 13 else { throw PassIssue("HEVC 的 SPS 数据不完整") }
        var record = Data([1]) + profile.dropFirst()
        let layers = 1 + ((profile[0] >> 1) & 7)
        let packed = (layers << 3) | ((profile[0] & 1) << 2) | 3
        record.append(contentsOf: [0xf0, 0, 0xfc, 0xfd, 0xf8, 0xf8, 0, 0, packed, 3])
        for (index, bytes) in sets.enumerated() {
            record.append(contentsOf: [0xa0 + UInt8(index), 0, 1, UInt8(bytes.count >> 8), UInt8(truncatingIfNeeded: bytes.count)])
            record.append(bytes)
        }
        return record
    }

    mutating func frame(_ sample: CMSampleBuffer) throws -> Data {
        guard let format = sample.formatDescription,
              let block = sample.dataBuffer, (3...Self.maxSize).contains(block.dataLength) else {
            throw PassIssue("HEVC 帧为空或超过 1 MiB")
        }
        var sets = [Data](repeating: Data(), count: 3)
        var count = 0, width: Int32 = 0
        let status = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: 0,
            parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &count, nalUnitHeaderLengthOut: &width)
        guard status == noErr, (0...64).contains(count), [1, 2, 4].contains(width) else {
            throw PassIssue("HEVC 参数读取失败（\(status)，NAL 长度 \(width)）")
        }
        for index in 0..<count {
            var ptr: UnsafePointer<UInt8>?, size = 0
            guard CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, parameterSetIndex: index,
                parameterSetPointerOut: &ptr, parameterSetSizeOut: &size, parameterSetCountOut: nil,
                nalUnitHeaderLengthOut: nil) == noErr, let ptr, size >= 2 else { throw PassIssue("HEVC 参数集无效") }
            let type = Int((ptr[0] >> 1) & 63)
            if (32...34).contains(type), size <= 65535 { sets[type - 32] = Data(bytes: ptr, count: size) }
        }
        var bytes = Data(count: block.dataLength)
        let copy = bytes.withUnsafeMutableBytes { ptr in
            CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: ptr.count, destination: ptr.baseAddress!)
        }
        guard copy == noErr else { throw PassIssue("HEVC 数据读取失败（\(copy)）") }
        return try frame(bytes, lengthWidth: Int(width), sets: sets)
    }

    mutating func frame(_ bytes: Data, lengthWidth: Int, sets input: [Data]) throws -> Data {
        var sets = input.isEmpty ? previousSets : input
        var offset = 0, slices = 0
        var frame = Data()
        guard sets.count == 3, [1, 2, 4].contains(lengthWidth) else { throw PassIssue("HEVC 参数格式无效") }
        while offset < bytes.count {
            guard bytes.count - offset >= lengthWidth + 2 else { throw PassIssue("HEVC NAL 数据不完整") }
            let size = bytes.dropFirst(offset).prefix(lengthWidth).reduce(0) { ($0 << 8) | Int($1) }
            offset += lengthWidth
            guard size >= 2, size <= bytes.count - offset else { throw PassIssue("HEVC NAL 长度无效") }
            let nal = bytes.dropFirst(offset).prefix(size)
            let type = Int((nal[nal.startIndex] >> 1) & 63)
            if (32...34).contains(type) {
                sets[type - 32] = Data(nal)
            } else {
                if type <= 31 { slices += 1 }
                guard size <= Self.maxSize - 4 - frame.count else { throw PassIssue("HEVC 帧超过 1 MiB") }
                frame.append(contentsOf: [0, UInt8(size >> 16), UInt8(truncatingIfNeeded: size >> 8), UInt8(truncatingIfNeeded: size)])
                frame.append(nal)
            }
            offset += size
        }
        guard slices == 1 else { throw PassIssue("设备只支持单分片 HEVC，编码器输出了 \(slices) 个分片") }
        let hvcc = try Self.configuration(sets)
        if let configuration, configuration != hvcc { throw PassIssue("HEVC 参数集发生变化，请重新投屏") }
        var packets = Data()
        if configuration == nil {
            if checkReceiver { try CastSPS.validate(sets[1]) }
            previousSets = sets
            packets = Self.packet("CFG1", hvcc)
            configuration = hvcc
        }
        packets.append(Self.packet("HEV1", frame))
        return packets
    }
}

struct CastRate {
    private(set) var target = 2_500_000
    private var start: Double = 0
    private var occupied: Double = 0
    private var frames = 0
    private var bytes = 0
    private var clear = 0

    mutating func sent(_ count: Int, from before: Double, to now: Double) -> Int? {
        if frames == 0 { start = before }
        frames += 1
        bytes += count
        occupied += now - before
        let elapsed = now - start
        guard elapsed >= 1 else { return nil }
        let delivered = Int(Double(bytes * 8) / elapsed)
        let old = target
        if occupied * 2 >= elapsed {
            clear = 0
            target = max(400_000, target / 2, min(target * 3 / 4, delivered * 4 / 5))
        } else if frames >= 8 && occupied * 5 < elapsed && delivered >= target / 2 {
            clear += 1
            if clear >= 3 {
                target = min(2_500_000, target + 200_000)
                clear = 0
            }
        } else { clear = 0 }
        frames = 0
        bytes = 0
        occupied = 0
        return target == old ? nil : target
    }
}

/// ReplayKit owns a sample only until its callback returns. Keep a single
/// independent, downscaled NV12 frame during startup instead of the full screen.
struct CastFirstFrame: @unchecked Sendable {
    fileprivate let image: CVPixelBuffer

    init(_ sample: CMSampleBuffer, orientation: Int32) throws {
        try self.init(sample, orientation: orientation, renderer: CastRenderer())
    }

    fileprivate init(_ sample: CMSampleBuffer, orientation: Int32, renderer: CastRenderer) throws {
        guard let source = sample.imageBuffer else { throw PassIssue("系统未提供视频画面") }
        image = try renderer.render(source, orientation: orientation)
    }
}

/// Scale before rotating so that even a landscape iPad only needs one additional
/// 720p buffer. VideoToolbox performs NV12 conversion without a Metal context.
private final class CastRenderer {
    private let transfer: VTPixelTransferSession
    private let rotation: VTPixelRotationSession
    private var scratch: CVPixelBuffer?
    private let pool: CVPixelBufferPool

    static func attributes(width: Int, height: Int) -> CFDictionary {
        [kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height,
         kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
         kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]] as CFDictionary
    }

    init() throws {
        var transfer: VTPixelTransferSession?, rotation: VTPixelRotationSession?, pool: CVPixelBufferPool?
        guard VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &transfer) == noErr,
              let transfer, VTSessionSetProperty(transfer, key: kVTPixelTransferPropertyKey_ScalingMode,
                                                  value: kVTScalingMode_Letterbox) == noErr,
              VTPixelRotationSessionCreate(nil, &rotation) == noErr, let rotation,
              CVPixelBufferPoolCreate(nil, nil, Self.attributes(width: 720, height: 1280), &pool) == kCVReturnSuccess,
              let pool else { throw PassIssue("无法初始化投屏画面转换") }
        self.transfer = transfer
        self.rotation = rotation
        self.pool = pool
    }

    deinit {
        VTPixelTransferSessionInvalidate(transfer)
        VTPixelRotationSessionInvalidate(rotation)
    }

    func render(_ source: CVPixelBuffer, orientation: Int32) throws -> CVPixelBuffer {
        var pixel: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixel) == kCVReturnSuccess, let output = pixel else {
            throw PassIssue("投屏画面缓冲区不可用")
        }
        let swap = (5...8).contains(orientation)
        let rotate = (2...8).contains(orientation)
        var scaled = output
        if rotate {
            let width = swap ? 1280 : 720, height = swap ? 720 : 1280
            if scratch.map(CVPixelBufferGetWidth) != width {
                scratch = nil
                let result = CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                                 Self.attributes(width: width, height: height), &scratch)
                guard result == kCVReturnSuccess else { throw PassIssue("投屏旋转缓冲区不可用（\(result)）") }
            }
            guard let scratch else { throw PassIssue("投屏旋转缓冲区不可用") }
            scaled = scratch
        }
        let status = VTPixelTransferSessionTransferImage(transfer, from: source, to: scaled)
        guard status == noErr else { throw PassIssue("投屏画面缩放失败（\(status)）") }
        if rotate {
            let direction: CFString
            switch orientation {
            case 3, 4: direction = kVTRotation_180
            case 5, 6: direction = kVTRotation_CW90
            case 7, 8: direction = kVTRotation_CCW90
            default: direction = kVTRotation_0
            }
            let flip = [2, 4, 5, 7].contains(orientation)
            guard VTSessionSetProperty(rotation, key: kVTPixelRotationPropertyKey_Rotation, value: direction) == noErr,
                  VTSessionSetProperty(rotation, key: kVTPixelRotationPropertyKey_FlipHorizontalOrientation,
                                       value: flip ? kCFBooleanTrue : kCFBooleanFalse) == noErr else {
                throw PassIssue("无法配置投屏方向")
            }
            let result = VTPixelRotationSessionRotateImage(rotation, scaled, output)
            guard result == noErr else { throw PassIssue("投屏画面旋转失败（\(result)）") }
        }
        // Never propagate ReplayKit attachments or changes in source color/HDR
        // metadata into the encoder's fixed, eight-bit stream configuration.
        CVBufferRemoveAllAttachments(output)
        return output
    }
}

// Parse only the SPS fields checked when the ePass live decoder opens CFG1.
// Do not edit them: the coefficients were encoded with the signalled matrices.
enum CastSPS {
    private struct Bits {
        let bytes: [UInt8]
        var offset = 0

        mutating func read(_ count: Int) throws -> Int {
            guard count <= 32, offset + count <= bytes.count * 8 else {
                throw PassIssue("HEVC 序列参数不完整")
            }
            var value = 0
            for _ in 0..<count {
                value = (value << 1) | Int((bytes[offset >> 3] >> (7 - (offset & 7))) & 1)
                offset += 1
            }
            return value
        }
        mutating func ue() throws -> Int {
            var zeros = 0
            while try read(1) == 0 {
                zeros += 1
                guard zeros <= 31 else { throw PassIssue("HEVC 参数值无效") }
            }
            return try (1 << zeros) - 1 + read(zeros)
        }
    }

    static func validate(_ sps: Data) throws {
        guard (3...65535).contains(sps.count), let first = sps.first, first >> 1 == 33 else {
            throw PassIssue("未找到 HEVC 序列参数")
        }
        var rbsp = [UInt8](), zeros = 0
        for byte in sps.dropFirst(2) {
            if zeros == 2 && byte == 3 { zeros = 0; continue }
            rbsp.append(byte)
            zeros = byte == 0 ? zeros + 1 : 0
        }
        var bits = Bits(bytes: rbsp)
        _ = try bits.read(4)
        let layers = try bits.read(3)
        guard layers <= 6 else { throw PassIssue("HEVC 时域分层无效") }
        // temporal_id_nesting_flag followed by the general profile, tier and level.
        bits.offset += 1 + 96
        if layers > 0 {
            var flags = [Int]()
            for _ in 0..<layers { flags.append(try bits.read(2)) }
            bits.offset += (8 - layers) * 2
            for flags in flags {
                if flags & 2 != 0 { bits.offset += 88 }
                if flags & 1 != 0 { bits.offset += 8 }
            }
        }
        _ = try bits.ue()
        guard try bits.ue() == 1 else { throw PassIssue("无线副屏需要 4:2:0 画面") }
        let width = try bits.ue(), height = try bits.ue()
        var crop = [Int](repeating: 0, count: 4)
        if try bits.read(1) == 1 {
            for i in 0..<4 { crop[i] = try bits.ue() }
        }
        guard width <= 768, height == 1280, crop[0] == 0, crop[2] == 0, crop[3] == 0,
              width - crop[1] * 2 == 720 else { throw PassIssue("无线副屏需要 720 × 1280 画面") }
        guard try bits.ue() == 0, try bits.ue() == 0 else { throw PassIssue("无线副屏仅支持 8 位画面") }
        _ = try bits.ue() // log2_max_pic_order_cnt_lsb_minus4
        let start = try bits.read(1) == 1 ? 0 : layers
        for _ in start...layers {
            guard try bits.ue() < 8, try bits.ue() == 0 else {
                throw PassIssue("无线副屏无法处理当前编码器的参考帧或重排帧")
            }
            _ = try bits.ue()
        }
        for _ in 0..<6 { _ = try bits.ue() } // block sizes and transform hierarchy depths
        guard try bits.read(1) == 0 else { throw PassIssue("无线副屏不支持 HEVC 缩放列表") }
    }
}

enum CastCodec: String, Codable { case system, compatible }

final class CastEncoder {
    private let session: VTCompressionSession
    private var first = true

    init(fps: Int = 30, bitRate: Int = 2_500_000) throws {
        var result: VTCompressionSession?
        // Default Apple HEVC can enable scaling lists. libsrgnvdec rejects
        // the session before decoding any frames when that SPS bit is set.
        let spec = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true]
        let code = VTCompressionSessionCreate(allocator: nil, width: 720, height: 1280, codecType: kCMVideoCodecType_HEVC,
                                              encoderSpecification: spec as CFDictionary,
                                              imageBufferAttributes: CastRenderer.attributes(width: 720, height: 1280),
                                              compressedDataAllocator: nil, outputCallback: nil, refcon: nil,
                                              compressionSessionOut: &result)
        guard code == noErr, let session = result else { throw PassIssue("无法启动 HEVC 编码器（\(code)）") }
        self.session = session
        // Some encoder variants reject optional hints. Set each independently
        // so that those hints do not disable the required Main/no-B-frame mode.
        let profile = VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel,
                                           value: kVTProfileLevel_HEVC_Main_AutoLevel)
        let order = VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering,
                                         value: kCFBooleanFalse)
        guard profile == noErr, order == noErr else {
            throw PassIssue("HEVC Main 配置失败（\(profile)/\(order)）")
        }
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ReferenceBufferCount, value: NSNumber(value: 1))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowOpenGOP, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: fps))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: fps * 2))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, value: NSNumber(value: 2))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate,
                             value: NSNumber(value: bitRate))
        let prepare = VTCompressionSessionPrepareToEncodeFrames(session)
        guard prepare == noErr else { throw PassIssue("HEVC 编码准备失败（\(prepare)）") }
    }

    deinit { VTCompressionSessionInvalidate(session) }

    func setRate(_ bits: Int) {
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bits))
    }

    private final class Output: @unchecked Sendable {
        private let lock = NSLock()
        private var sample: CMSampleBuffer?
        private var status: OSStatus = noErr

        func store(_ code: OSStatus, _ flags: VTEncodeInfoFlags, _ sample: CMSampleBuffer?) {
            lock.lock()
            defer { lock.unlock() }
            status = code
            if !flags.contains(.frameDropped) { self.sample = sample }
        }

        func take() throws -> CMSampleBuffer? {
            lock.lock()
            defer { lock.unlock() }
            guard status == noErr else { throw PassIssue("HEVC 编码器回调失败（\(status)）") }
            return sample
        }
    }

    func encode(_ frame: CastFirstFrame, pts: CMTime) throws -> CMSampleBuffer? {
        try encode(frame.image, pts: pts, duration: .invalid)
    }

    func encode(_ image: CVPixelBuffer, pts: CMTime, duration: CMTime) throws -> CMSampleBuffer? {
        let output = Output()
        let keyframe = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
        let code = VTCompressionSessionEncodeFrame(session, imageBuffer: image, presentationTimeStamp: pts,
                                                   duration: duration, frameProperties: first ? keyframe : nil,
                                                   infoFlagsOut: nil, outputHandler: output.store)
        guard code == noErr else { throw PassIssue("无法送入 HEVC 画面（\(code)）") }
        // CompleteFrames delivers pending callbacks before returning, including
        // for a static screen that may not produce another ReplayKit callback.
        let flush = VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: pts)
        guard flush == noErr else { throw PassIssue("无法输出 HEVC 画面（\(flush)）") }
        let sample = try output.take()
        if sample != nil { first = false }
        return sample
    }
}

private final class CompatibleCastEncoder {
    private let handle: OpaquePointer
    init() throws {
        guard let handle = cast_x265_open() else { throw PassIssue("无法启动投屏，请重试") }
        self.handle = handle
    }
    deinit { cast_x265_close(handle) }

    func encode(_ pixel: CVPixelBuffer) throws -> Data {
        guard CVPixelBufferGetPixelFormatType(pixel) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
              CVPixelBufferGetWidth(pixel) == 720, CVPixelBufferGetHeight(pixel) == 1280,
              CVPixelBufferLockBaseAddress(pixel, .readOnly) == kCVReturnSuccess else {
            throw PassIssue("无法读取投屏画面，请重新开始投屏")
        }
        defer { CVPixelBufferUnlockBaseAddress(pixel, .readOnly) }
        var output: UnsafePointer<UInt8>?
        let size = cast_x265_encode(handle,
            CVPixelBufferGetBaseAddressOfPlane(pixel, 0)?.assumingMemoryBound(to: UInt8.self),
            CVPixelBufferGetBytesPerRowOfPlane(pixel, 0),
            CVPixelBufferGetBaseAddressOfPlane(pixel, 1)?.assumingMemoryBound(to: UInt8.self),
            CVPixelBufferGetBytesPerRowOfPlane(pixel, 1), &output)
        guard size > 0, let output else { throw PassIssue("未能生成投屏画面，请重试") }
        return Data(bytes: output, count: size)
    }
}

/// The first access unit must pass the receiver checks before submitting
/// CFG1. Once a stream starts, changing encoders would break the reference chain.
struct CastVideoEncoder {
    private var encoder: CastEncoder?
    private var software: CompatibleCastEncoder?
    private var wire = CastWire()
    private(set) var fallback: Bool

    init(codec: CastCodec = .system) { fallback = codec == .compatible }

    func setRate(_ bits: Int) { encoder?.setRate(bits) }

    mutating func encode(_ frame: CastFirstFrame, pts: CMTime) throws -> Data? {
        if let encoder {
            guard let sample = try encoder.encode(frame, pts: pts) else { return nil }
            return try wire.frame(sample)
        }
        if !fallback {
            do {
                let candidate = try CastEncoder()
                guard let sample = try candidate.encode(frame, pts: pts) else {
                    throw PassIssue("HEVC 编码器未输出首帧")
                }
                let data = try wire.frame(sample)
                encoder = candidate
                return data
            } catch {
                // Use Android's single-slice x265 preset if low-latency HEVC
                // isn't available or the encoder still signals scaling lists.
                fallback = true
            }
        }
        if software == nil { software = try CompatibleCastEncoder() }
        guard let software else { throw PassIssue("无法启动投屏，请重试") }
        return try wire.frame(software.encode(frame.image), lengthWidth: 4, sets: [])
    }
}

/// All stream state lives on one queue. Drop input before encoding if the TCP sender
/// is backed up; dropping an encoded P frame would break subsequent frames.
final class CastStream: @unchecked Sendable {
    private enum State { case preparing, ready, sending, ending, closed }
    private let queue = DispatchQueue(label: "cc.iccmc.epassnext.cast", qos: .userInitiated)
    private let connection: NWConnection
    private let timer: DispatchSourceTimer
    private var state = State.preparing
    private var upgrade: Data?
    private var video: CastVideoEncoder
    private var renderer: CastRenderer?
    private var pending: CastFirstFrame?
    private var framePending = false
    private var sent = 0
    private var rate = CastRate()
    private var previousTime = 0.0
    private var progress = ProcessInfo.processInfo.systemUptime
    private var started = 0.0
    private var lastUpdate = 0.0
    private var onReady: (() -> Void)?
    private var onUpdate: ((Int, Int) -> Void)?
    private var finished: ((String) -> Void)?

    init(origin: URL) throws {
        video = CastVideoEncoder()
        let secure = origin.scheme == "https"
        guard secure || origin.scheme == "http", let host = origin.host,
              let value = UInt16(exactly: origin.port ?? (secure ? 443 : 80)), value > 0,
              let port = NWEndpoint.Port(rawValue: value) else {
            throw PassIssue("无线副屏地址无效")
        }
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 5
        let parameters = NWParameters(tls: secure ? NWProtocolTLS.Options() : nil, tcp: tcp)
        parameters.prohibitedInterfaceTypes = [.cellular]
        connection = NWConnection(host: .init(host), port: port, using: parameters)
        timer = DispatchSource.makeTimerSource(queue: queue)
    }

    func start(request: Data, ready: @escaping () -> Void, update: @escaping (Int, Int) -> Void,
               completion: @escaping (String) -> Void) {
        queue.async { [self] in
            self.onReady = ready
            self.onUpdate = update
            self.finished = completion
            self.timer.schedule(deadline: .now() + 1, repeating: 1)
            self.timer.setEventHandler { [weak self] in self?.tick() }
            self.timer.resume()
            self.upgrade = request
            self.connection.viabilityUpdateHandler = { [weak self] viable in
                guard let self, !viable, self.state == .sending || self.state == .ready else { return }
                self.finish("无线网络已断开，投屏已停止。")
            }
            self.connection.stateUpdateHandler = { [weak self] state in
                guard let self, self.state != .closed else { return }
                switch state {
                case .ready:
                    guard let request = self.upgrade, self.state == .preparing else { return }
                    self.upgrade = nil
                    self.connection.send(content: request, completion: .contentProcessed { [weak self] error in
                        guard let self, self.state == .preparing else { return }
                        if let error { self.fail(error) }
                        else { self.readUpgrade(Data()) }
                    })
                case .failed(let error): self.fail(error)
                default: break
                }
            }
            self.connection.start(queue: self.queue)
        }
    }

    private func readUpgrade(_ prefix: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 4096 - prefix.count) {
            [weak self] data, _, complete, error in
            guard let self, self.state == .preparing else { return }
            if let error { self.fail(error); return }
            let header = prefix + (data ?? Data())
            guard let delimiter = header.range(of: Data("\r\n\r\n".utf8)) else {
                if complete || header.count >= 4096 { self.finish("设备未返回有效的投屏握手。") }
                else { self.readUpgrade(header) }
                return
            }
            do {
                try CastWire.verify(Data(header[..<delimiter.upperBound]))
                guard !complete, delimiter.upperBound == header.endIndex else {
                    throw PassIssue("设备在握手后立即结束了投屏。")
                }
                self.renderer = try CastRenderer()
                self.state = .ready
                self.progress = ProcessInfo.processInfo.systemUptime
                self.onReady?()
                self.onReady = nil
            } catch { self.fail(error) }
        }
    }

    /// Only ReplayKit-authorized samples are passed in. A broadcast extension
    /// may have received its only frame before the HTTP handshake completed.
    func recordingStarted(firstFrame: CastFirstFrame? = nil) {
        queue.async { [self] in
            guard self.state == .ready else { return }
            self.state = .sending
            self.started = ProcessInfo.processInfo.systemUptime
            let initial = self.pending ?? firstFrame
            self.pending = nil
            if let initial { self.send(initial) }
        }
    }

    func capture(_ sample: CMSampleBuffer, orientation: Int32) {
        // Copy only the fitted image while the sample is valid. Running all
        // encoder work on the serial queue preserves P-frame dependencies.
        queue.sync {
            guard state == .ready || state == .sending, let renderer else { return }
            let now = ProcessInfo.processInfo.systemUptime
            if now - previousTime < (video.fallback ? 0.065 : 0.032) { return }
            previousTime = now
            do {
                let frame = try CastFirstFrame(sample, orientation: orientation, renderer: renderer)
                if state == .ready || framePending {
                    // Replace only an unencoded frame. If screen updates stop,
                    // the newest one will be sent as soon as TCP catches up.
                    pending = frame
                } else {
                    send(frame)
                }
            } catch { fail(error) }
        }
    }

    private func send(_ frame: CastFirstFrame) {
        do {
            let elapsed = max(0, ProcessInfo.processInfo.systemUptime - started)
            let pts = CMTime(seconds: elapsed, preferredTimescale: 1_000_000)
            guard let data = try video.encode(frame, pts: pts) else { return }
            framePending = true
            let start = ProcessInfo.processInfo.systemUptime
            connection.send(content: data, completion: .contentProcessed { [weak self] error in
                guard let self, self.state != .closed else { return }
                if let error { self.fail(error); return }
                self.framePending = false
                self.sent += 1
                self.progress = ProcessInfo.processInfo.systemUptime
                if !self.video.fallback, let rate = self.rate.sent(data.count, from: start, to: self.progress) {
                    self.video.setRate(rate)
                }
                if self.progress - self.lastUpdate >= 1 {
                    self.lastUpdate = self.progress
                    self.onUpdate?(self.sent, self.video.fallback ? 1_800_000 : self.rate.target)
                }
                if let next = self.pending, self.state == .sending {
                    self.pending = nil
                    self.send(next)
                }
            })
        } catch { fail(error) }
    }

    private func tick() {
        let now = ProcessInfo.processInfo.systemUptime
        if state == .ending && now - progress > 8 {
            finish("投屏已停止，未收到设备结束回执。")
        } else if now - progress > 10 {
            finish("投屏超时，请确认通行证的无线副屏已打开，网络可用。")
        } else if state == .sending && sent == 0 && now - started > 8 {
            finish("系统没有送出共享画面，请重新授权后重试。")
        } else if (state == .sending || state == .ready) && !framePending && now - progress >= 1 {
            connection.send(content: CastWire.packet("PING"), completion: .contentProcessed { [weak self] error in
                guard let self, self.state != .ending else { return }
                if let error { self.fail(error) }
                else { self.progress = ProcessInfo.processInfo.systemUptime }
            })
        }
    }

    func stop(reason: String? = nil) {
        queue.async { [self] in
            guard self.state != .closed, self.state != .ending else { return }
            guard self.state == .sending else { self.finish(reason ?? "投屏已取消"); return }
            self.state = .ending
            self.progress = ProcessInfo.processInfo.systemUptime
            self.connection.send(content: CastWire.packet("END1"), contentContext: .finalMessage,
                                 isComplete: true, completion: .contentProcessed { [weak self] error in
                guard let self, self.state == .ending else { return }
                if let error { self.fail(error); return }
                self.connection.receive(minimumIncompleteLength: 4, maximumLength: 4) {
                    [weak self] bytes, _, _, _ in
                    guard let self, self.state == .ending else { return }
                    guard let bytes, bytes.count == 4 else {
                        self.finish(reason ?? "投屏已停止，未收到设备结束回执。")
                        return
                    }
                    let shown = bytes.leValue(0, 4)
                    let summary = "通行证确认显示 \(shown) 帧" + (shown == self.sent ? "。" : "，手机发送 \(self.sent) 帧。")
                    self.finish((reason ?? "投屏已结束。") + summary)
                }
            })
        }
    }

    private func fail(_ error: Error) {
        finish("投屏中断。\(error.localizedDescription)")
    }

    private func finish(_ summary: String) {
        guard state != .closed else { return }
        state = .closed
        upgrade = nil
        timer.cancel()
        connection.cancel()
        if sent > 0 { onUpdate?(sent, video.fallback ? 1_800_000 : rate.target) }
        onReady = nil
        onUpdate = nil
        video = CastVideoEncoder()
        renderer = nil
        pending = nil
        finished?(summary)
        finished = nil
    }
}
