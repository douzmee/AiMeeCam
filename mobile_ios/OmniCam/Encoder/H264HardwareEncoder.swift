import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

/// Rolling 1-second hardware encoder metrics snapshot.
public struct EncoderMetrics: Sendable {
    public let actualFps: Double
    public let actualBitrateMbps: Double
    public let droppedFrames: Int
    public let isRunning: Bool
}

/// Hardware VideoToolbox H.264 encoder hard-locked to:
/// - 1920 x 1080 @ 60 fps
/// - H.264 High AutoLevel (Baseline fallback), CBR 18,000,000 bps (AverageBitRate + DataRateLimits + ConstantBitRate)
/// - Ultra-low-latency: RealTime = true, AllowFrameReordering = false (zero B-Frames), MaxFrameDelayCount = 0
/// - Keyframe Interval: MaxKeyFrameInterval = 60, MaxKeyFrameIntervalDuration = 1.0s
/// - AVCC (length-prefixed) -> Annex-B (0x00 0x00 0x00 0x01) conversion with SPS/PPS prepended to every IDR frame
///   so Python Server (PyAV SLICE 0-frame-delay -> Spout2) decodes identically to Android.
public final class H264HardwareEncoder {
    private static let annexBStartCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]

    private let encoderQueue = DispatchQueue(label: "com.omnicam.encoder.vt", qos: .userInteractive)
    private var compressionSession: VTCompressionSession?
    private var running: Bool = false
    private var forceNextKeyFrame: Bool = false
    private var currentWidth: Int32 = OmniCamProtocolConstants.defaultWidth
    private var currentHeight: Int32 = OmniCamProtocolConstants.defaultHeight
    private var currentFps: Int = OmniCamProtocolConstants.defaultFps
    private var currentBitrateBps: Int = OmniCamProtocolConstants.defaultBitrateBps
    private var currentGopSec: Int = OmniCamProtocolConstants.defaultGopSec

    // Cached Annex-B SPS + PPS parameter sets
    private var cachedConfigAnnexB: Data?

    // Rolling 1-second metrics (guarded by metricsLock)
    private let metricsLock = NSLock()
    private var windowFrames: Int = 0
    private var windowBytes: Int64 = 0
    private var windowStartNs: UInt64 = DispatchTime.now().uptimeNanoseconds
    private var lastFps: Double = 0.0
    private var lastBitrateMbps: Double = 0.0
    private var droppedFrames: Int = 0

    /// Called on VideoToolbox callback thread with Annex-B H.264 payload ready for OMNI-RAW framing.
    /// Parameters: `(annexBData, ptsUs, isKeyFrame, isConfig)`
    public var onEncodedFrame: ((Data, Int64, Bool, Bool) -> Void)?

    public init() {}

    deinit {
        stopSync()
    }

    // MARK: - Lifecycle

    public func start(
        width: Int32 = OmniCamProtocolConstants.defaultWidth,
        height: Int32 = OmniCamProtocolConstants.defaultHeight,
        fps: Int = OmniCamProtocolConstants.defaultFps,
        bitrateMbps: Double = OmniCamProtocolConstants.defaultBitrateMbps,
        gopSec: Int = OmniCamProtocolConstants.defaultGopSec
    ) {
        let alignedW = max(320, (width / 2) * 2)
        let alignedH = max(240, (height / 2) * 2)
        let clampedFps = max(15, min(60, fps))
        let clampedBps = Int(max(5.0, min(50.0, bitrateMbps)) * 1_000_000.0)
        let clampedGop = max(1, min(5, gopSec))

        encoderQueue.async { [weak self] in
            self?.startLocked(
                width: alignedW,
                height: alignedH,
                fps: clampedFps,
                bitrateBps: clampedBps,
                gopSec: clampedGop
            )
        }
    }

    /// Dynamically updates CBR bitrate (5–50 Mbps) live without restarting VTCompressionSession!
    public func updateBitrate(bitrateMbps: Double) {
        let clampedBps = Int(max(5.0, min(50.0, bitrateMbps)) * 1_000_000.0)
        encoderQueue.async { [weak self] in
            guard let self else { return }
            self.currentBitrateBps = clampedBps
            guard self.running, let session = self.compressionSession else { return }
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: clampedBps as CFNumber)
            let bytesPerSec = clampedBps / 8
            let dataRateLimits: [NSNumber] = [NSNumber(value: bytesPerSec), NSNumber(value: 1.0)]
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: dataRateLimits as CFArray)
            if #available(iOS 16.0, *) {
                VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ConstantBitRate, value: clampedBps as CFNumber)
            }
        }
    }

    public func stop() {
        encoderQueue.async { [weak self] in
            self?.stopLocked()
        }
    }

    public func stopSync() {
        encoderQueue.sync {
            stopLocked()
        }
    }

    /// Requests an immediate IDR sync frame (called on stream connect, seamless camera switch, and congestion recovery).
    public func requestKeyFrame() {
        encoderQueue.async { [weak self] in
            self?.forceNextKeyFrame = true
        }
    }

    public func getCachedConfigAnnexB() -> Data? {
        metricsLock.lock()
        defer { metricsLock.unlock() }
        return cachedConfigAnnexB
    }

    public func getMetrics() -> EncoderMetrics {
        metricsLock.lock()
        defer { metricsLock.unlock() }

        let nowNs = DispatchTime.now().uptimeNanoseconds
        let elapsedSec = Double(nowNs &- windowStartNs) / 1_000_000_000.0
        if elapsedSec >= 1.0 {
            lastFps = Double(windowFrames) / elapsedSec
            lastBitrateMbps = (Double(windowBytes) * 8.0) / (elapsedSec * 1_000_000.0)
            windowFrames = 0
            windowBytes = 0
            windowStartNs = nowNs
        }

        return EncoderMetrics(
            actualFps: running ? lastFps : 0.0,
            actualBitrateMbps: running ? lastBitrateMbps : 0.0,
            droppedFrames: droppedFrames,
            isRunning: running
        )
    }

    // MARK: - Frame Ingestion

    /// Encodes a live camera `CMSampleBuffer` directly from `AVCaptureVideoDataOutput` with zero copies.
    public func encode(sampleBuffer: CMSampleBuffer) {
        guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let duration = CMSampleBufferGetDuration(sampleBuffer)

        encoderQueue.async { [weak self] in
            guard let self, self.running else { return }

            let pbW = Int32(CVPixelBufferGetWidth(pixelBuffer))
            let pbH = Int32(CVPixelBufferGetHeight(pixelBuffer))
            if (pbH > pbW) != (self.currentHeight > self.currentWidth) {
                self.startLocked(
                    width: self.currentHeight,
                    height: self.currentWidth,
                    fps: self.currentFps,
                    bitrateBps: self.currentBitrateBps,
                    gopSec: self.currentGopSec
                )
            }

            guard let session = self.compressionSession else { return }

            var frameProperties: CFDictionary?
            if self.forceNextKeyFrame {
                self.forceNextKeyFrame = false
                frameProperties = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
            }

            var infoFlags = VTEncodeInfoFlags()
            let status = VTCompressionSessionEncodeFrame(
                session,
                imageBuffer: pixelBuffer,
                presentationTimeStamp: pts,
                duration: duration,
                frameProperties: frameProperties,
                sourceFrameRefcon: nil,
                infoFlagsOut: &infoFlags
            )

            if status != noErr || infoFlags.contains(.frameDropped) {
                self.incrementDroppedFrames()
            }
        }
    }

    // MARK: - Internal Session Setup (Runs Exclusively on encoderQueue)

    private func startLocked(width: Int32, height: Int32, fps: Int, bitrateBps: Int, gopSec: Int) {
        if running && compressionSession != nil
            && currentWidth == width
            && currentHeight == height
            && currentFps == fps
            && currentGopSec == gopSec
        {
            if currentBitrateBps != bitrateBps {
                currentBitrateBps = bitrateBps
                if let session = compressionSession {
                    VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrateBps as CFNumber)
                    let bytesPerSec = bitrateBps / 8
                    let limits: [NSNumber] = [NSNumber(value: bytesPerSec), NSNumber(value: 1.0)]
                    VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: limits as CFArray)
                    if #available(iOS 16.0, *) {
                        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ConstantBitRate, value: bitrateBps as CFNumber)
                    }
                }
            }
            forceNextKeyFrame = true
            return
        }
        stopLocked()

        currentWidth = width
        currentHeight = height
        currentFps = fps
        currentBitrateBps = bitrateBps
        currentGopSec = gopSec

        var sessionOut: VTCompressionSession?

        let outputCallback: VTCompressionOutputCallback = { refCon, _, status, infoFlags, sampleBuffer in
            guard let refCon else { return }
            let encoder = Unmanaged<H264HardwareEncoder>.fromOpaque(refCon).takeUnretainedValue()
            encoder.handleEncodedSampleBuffer(status: status, infoFlags: infoFlags, sampleBuffer: sampleBuffer)
        }

        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: width,
            height: height,
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: outputCallback,
            refcon: Unmanaged.passUnretained(self).toOpaque(),
            compressionSessionOut: &sessionOut
        )

        guard status == noErr, let session = sessionOut else {
            return
        }

        // 1. Low-Latency Real-Time & Zero B-Frames (0-frame encoder buffering)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxFrameDelayCount, value: 0 as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFNumber)

        // 2. Profile: High AutoLevel (sharpest quality at 18Mbps with zero B-frames); fallback to Baseline if rejected
        let highStatus = VTSessionSetProperty(
            session,
            key: kVTCompressionPropertyKey_ProfileLevel,
            value: kVTProfileLevel_H264_High_AutoLevel
        )
        if highStatus != noErr {
            VTSessionSetProperty(
                session,
                key: kVTCompressionPropertyKey_ProfileLevel,
                value: kVTProfileLevel_H264_Baseline_AutoLevel
            )
        }

        // 3. Hard-Locked CBR 18,000,000 bps (18 Mbps)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrateBps as CFNumber)
        let bytesPerSec = bitrateBps / 8 // 2,250,000 bytes/sec
        let dataRateLimits: [NSNumber] = [NSNumber(value: bytesPerSec), NSNumber(value: 1.0)]
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: dataRateLimits as CFArray)
        if #available(iOS 16.0, *) {
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ConstantBitRate, value: bitrateBps as CFNumber)
        }

        // 4. Keyframe Interval: I-Frame every 60 frames / 1.0 second
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: (fps * gopSec) as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, value: Double(gopSec) as CFNumber)

        // 5. Standard Rec.709 color signaling for clean OBS/Spout2 reproduction
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ColorPrimaries, value: kCVImageBufferColorPrimaries_ITU_R_709_2)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_TransferFunction, value: kCVImageBufferTransferFunction_ITU_R_709_2)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_YCbCrMatrix, value: kCVImageBufferYCbCrMatrix_ITU_R_709_2)

        VTCompressionSessionPrepareToEncodeFrames(session)

        compressionSession = session
        running = true
        forceNextKeyFrame = true

        metricsLock.lock()
        windowFrames = 0
        windowBytes = 0
        windowStartNs = DispatchTime.now().uptimeNanoseconds
        lastFps = 0.0
        lastBitrateMbps = 0.0
        cachedConfigAnnexB = nil
        metricsLock.unlock()
    }

    private func stopLocked() {
        running = false
        if let session = compressionSession {
            VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(session)
            compressionSession = nil
        }
        metricsLock.lock()
        lastFps = 0.0
        lastBitrateMbps = 0.0
        metricsLock.unlock()
    }

    // MARK: - VideoToolbox Output Callback & AVCC -> Annex-B Conversion

    private func handleEncodedSampleBuffer(
        status: OSStatus,
        infoFlags: VTEncodeInfoFlags,
        sampleBuffer: CMSampleBuffer?
    ) {
        guard status == noErr,
              !infoFlags.contains(.frameDropped),
              let sampleBuffer,
              CMSampleBufferDataIsReady(sampleBuffer)
        else {
            incrementDroppedFrames()
            return
        }

        // Determine whether this sample is an IDR keyframe
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]]
        let isNotSync = (attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false
        let isKeyFrame = !isNotSync

        // Compute monotonic PTS in microseconds
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let ptsUs: Int64
        if pts.isValid && !pts.isIndefinite && pts.timescale > 0 {
            ptsUs = Int64((Double(pts.value) / Double(pts.timescale)) * 1_000_000.0)
        } else {
            ptsUs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000)
        }

        // Extract H.264 parameter sets (SPS/PPS) and NAL length header size (typically 4 bytes)
        var nalHeaderLength: Int = 4
        var currentConfigAnnexB: Data?

        if let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer) {
            var paramCount: Int = 0
            var rawHeaderLen: Int32 = 4
            let countStatus = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                formatDesc,
                parameterSetIndex: 0,
                parameterSetPointerOut: nil,
                parameterSetSizeOut: nil,
                parameterSetCountOut: &paramCount,
                nalUnitHeaderLengthOut: &rawHeaderLen
            )
            if countStatus == noErr {
                nalHeaderLength = max(1, Int(rawHeaderLen))
                if paramCount > 0 && (isKeyFrame || getCachedConfigAnnexB() == nil) {
                    var configData = Data()
                    for idx in 0..<paramCount {
                        var ptr: UnsafePointer<UInt8>?
                        var size: Int = 0
                        let psStatus = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                            formatDesc,
                            parameterSetIndex: idx,
                            parameterSetPointerOut: &ptr,
                            parameterSetSizeOut: &size,
                            parameterSetCountOut: nil,
                            nalUnitHeaderLengthOut: nil
                        )
                        if psStatus == noErr, let ptr, size > 0 {
                            configData.append(contentsOf: Self.annexBStartCode)
                            configData.append(ptr, count: size)
                        }
                    }
                    if !configData.isEmpty {
                        currentConfigAnnexB = configData
                        metricsLock.lock()
                        let changed = (cachedConfigAnnexB != configData)
                        cachedConfigAnnexB = configData
                        metricsLock.unlock()

                        // Emit OMNI_FLAG_CONFIG whenever SPS/PPS is first discovered or changes
                        if changed {
                            onEncodedFrame?(configData, ptsUs, false, true)
                        }
                    }
                }
            }
        }

        // Convert AVCC length-prefixed NALUs in CMBlockBuffer -> Annex-B (0x00 0x00 0x00 0x01)
        guard let blockBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else {
            incrementDroppedFrames()
            return
        }

        let totalLength = CMBlockBufferGetDataLength(blockBuffer)
        guard totalLength > nalHeaderLength else { return }

        var annexBPayload = Data(capacity: totalLength + 128)

        // Prepend Annex-B SPS/PPS immediately before every IDR keyframe so PyAV decodes instantaneously
        if isKeyFrame {
            if let cfg = currentConfigAnnexB ?? getCachedConfigAnnexB() {
                annexBPayload.append(cfg)
            }
        }

        // Obtain contiguous access to blockBuffer bytes
        var rawDataCopy: Data?
        var dataPointer: UnsafeMutablePointer<Int8>?
        var lengthAtOffset: Int = 0

        let ptrStatus = CMBlockBufferGetDataPointer(
            blockBuffer,
            atOffset: 0,
            lengthAtOffsetOut: &lengthAtOffset,
            totalLengthOut: nil,
            dataPointerOut: &dataPointer
        )

        let bytesProvider: (UnsafePointer<UInt8>, Int) -> Void = { basePtr, count in
            var offset = 0
            while offset + nalHeaderLength <= count {
                var nalLength: Int = 0
                for i in 0..<nalHeaderLength {
                    nalLength = (nalLength << 8) | Int(basePtr[offset + i])
                }
                offset += nalHeaderLength

                guard nalLength > 0, offset + nalLength <= count else {
                    break
                }

                annexBPayload.append(contentsOf: Self.annexBStartCode)
                annexBPayload.append(basePtr.advanced(by: offset), count: nalLength)
                offset += nalLength
            }
        }

        if ptrStatus == kCMBlockBufferNoErr, let dataPointer, lengthAtOffset >= totalLength {
            dataPointer.withMemoryRebound(to: UInt8.self, capacity: totalLength) { u8Ptr in
                bytesProvider(u8Ptr, totalLength)
            }
        } else {
            var copy = Data(count: totalLength)
            let copyStatus = copy.withUnsafeMutableBytes { rawBuf -> OSStatus in
                guard let base = rawBuf.baseAddress else { return kCMBlockBufferBadPointerParameterErr }
                return CMBlockBufferCopyDataBytes(blockBuffer, atOffset: 0, dataLength: totalLength, destination: base)
            }
            guard copyStatus == kCMBlockBufferNoErr else {
                incrementDroppedFrames()
                return
            }
            rawDataCopy = copy
            rawDataCopy?.withUnsafeBytes { rawBuf in
                if let u8Ptr = rawBuf.bindMemory(to: UInt8.self).baseAddress {
                    bytesProvider(u8Ptr, totalLength)
                }
            }
        }

        guard !annexBPayload.isEmpty else { return }

        recordFrameMetrics(byteCount: annexBPayload.count)
        onEncodedFrame?(annexBPayload, ptsUs, isKeyFrame, false)
    }

    private func recordFrameMetrics(byteCount: Int) {
        metricsLock.lock()
        windowFrames += 1
        windowBytes += Int64(byteCount)
        let nowNs = DispatchTime.now().uptimeNanoseconds
        let elapsedSec = Double(nowNs &- windowStartNs) / 1_000_000_000.0
        if elapsedSec >= 1.0 {
            lastFps = Double(windowFrames) / elapsedSec
            lastBitrateMbps = (Double(windowBytes) * 8.0) / (elapsedSec * 1_000_000.0)
            windowFrames = 0
            windowBytes = 0
            windowStartNs = nowNs
        }
        metricsLock.unlock()
    }

    private func incrementDroppedFrames() {
        metricsLock.lock()
        droppedFrames += 1
        metricsLock.unlock()
    }
}
