import AVFoundation
import CoreMedia
import CoreVideo
import Foundation
import UIKit

/// Represents an available physical camera lens on the iOS device.
public struct CameraLensOption: Identifiable, Equatable, Hashable {
    public let id: String           // e.g. "back_0.5x", "back_1x", "back_tele", "front_1x"
    public let label: String        // "0.5x", "1x", "2x"/"3x", "Front"
    public let protocolLens: String // Matches pc_hub LensLiteral: "0.5x", "1x", "2x", "3x"
    public let facing: String       // "back" | "front"
    public let deviceType: AVCaptureDevice.DeviceType
    public let position: AVCaptureDevice.Position
    public let zoomRatio: Double
}

/// Exposure hardware bounds & live status for the currently active lens.
public struct ExposureBounds: Equatable {
    public let minEV: Float
    public let maxEV: Float
    public let currentEV: Float
    public let aeLocked: Bool
}

/// Hard-locked 1080p @ 60fps Landscape AVFoundation camera capture manager.
///
/// Key production guarantees:
/// 1. Locks sensor format to 1920x1080 @ 60fps (CMTime 1/60), disables low-light frame-rate drops.
/// 2. Locks AVCaptureConnection videoOrientation to Landscape (Right/Left) to prevent tripod rotation glitches.
/// 3. Seamless lens/camera switching swaps ONLY AVCaptureDeviceInput inside beginConfiguration()/commitConfiguration()
///    without ever stopping VTCompressionSession or NWConnection.
/// 4. Real-time Exposure Compensation (setExposureTargetBias) + hardware AE Lock (.locked / .continuousAutoExposure).
public final class CameraCaptureManager: NSObject {
    public let session = AVCaptureSession()

    private let sessionQueue = DispatchQueue(label: "com.omnicam.camera.session", qos: .userInteractive)
    private let videoOutputQueue = DispatchQueue(label: "com.omnicam.camera.videoOutput", qos: .userInteractive)
    private let videoDataOutput = AVCaptureVideoDataOutput()

    private var currentInput: AVCaptureDeviceInput?
    private var currentDevice: AVCaptureDevice?
    private var activeLensOption: CameraLensOption?
    private var lockedVideoOrientation: AVCaptureVideoOrientation = .landscapeRight
    private var targetWidth: Int32 = OmniCamProtocolConstants.defaultWidth
    private var targetHeight: Int32 = OmniCamProtocolConstants.defaultHeight
    private var targetFps: Int = OmniCamProtocolConstants.defaultFps

    private var desiredEV: Float = 0.0
    private var desiredAELock: Bool = false
    private var desiredAFLock: Bool = false
    private var desiredEIS: String = "standard"
    private var isStandby: Bool = false
    private var isConfigured: Bool = false

    public private(set) var availableLenses: [CameraLensOption] = []

    /// Delivered on `videoOutputQueue` for zero-copy direct handoff into VideoToolbox.
    public var onVideoSampleBuffer: ((CMSampleBuffer) -> Void)?

    /// Delivered on main queue whenever the active lens changes (used to trigger fresh IDR keyframe & sync EV bounds).
    public var onCameraSwitched: ((CameraLensOption, ExposureBounds) -> Void)?

    /// Delivered on main queue when EV bounds or lock state change.
    public var onExposureUpdated: ((ExposureBounds) -> Void)?

    /// Delivered on main queue for non-fatal warnings/errors.
    public var onWarning: ((String, String) -> Void)?

    public override init() {
        super.init()
        self.availableLenses = Self.discoverAvailableLenses()
        self.activeLensOption = self.availableLenses.first(where: { $0.facing == "back" && $0.protocolLens == "1x" })
            ?? self.availableLenses.first
    }

    // MARK: - Lens Discovery

    public static func discoverAvailableLenses() -> [CameraLensOption] {
        var options: [CameraLensOption] = []

        if AVCaptureDevice.default(.builtInUltraWideCamera, for: .video, position: .back) != nil {
            options.append(
                CameraLensOption(
                    id: "back_0.5x",
                    label: "0.5x",
                    protocolLens: "0.5x",
                    facing: "back",
                    deviceType: .builtInUltraWideCamera,
                    position: .back,
                    zoomRatio: 0.5
                )
            )
        }

        if AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) != nil {
            options.append(
                CameraLensOption(
                    id: "back_1x",
                    label: "1x",
                    protocolLens: "1x",
                    facing: "back",
                    deviceType: .builtInWideAngleCamera,
                    position: .back,
                    zoomRatio: 1.0
                )
            )
        }

        if AVCaptureDevice.default(.builtInTelephotoCamera, for: .video, position: .back) != nil {
            options.append(
                CameraLensOption(
                    id: "back_tele",
                    label: "Tele",
                    protocolLens: "3x",
                    facing: "back",
                    deviceType: .builtInTelephotoCamera,
                    position: .back,
                    zoomRatio: 3.0
                )
            )
        }

        if AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .front) != nil {
            options.append(
                CameraLensOption(
                    id: "front_1x",
                    label: "Front",
                    protocolLens: "1x",
                    facing: "front",
                    deviceType: .builtInWideAngleCamera,
                    position: .front,
                    zoomRatio: 1.0
                )
            )
        }

        return options
    }

    public func buildDeviceCapabilities() -> DeviceCapabilities {
        let backLensLabels = availableLenses.filter { $0.facing == "back" }.map { $0.protocolLens }
        let minZ = availableLenses.contains(where: { $0.protocolLens == "0.5x" }) ? 0.5 : 1.0
        let maxZ = availableLenses.contains(where: { $0.protocolLens == "3x" }) ? 6.0 : 4.0
        return DeviceCapabilities(
            lenses: backLensLabels.isEmpty ? ["1x"] : backLensLabels,
            codecs: ["h264"],
            maxResolution: "3840x2160",
            maxFps: 60,
            supportsManualExposure: true,
            supportsManualFocus: true,
            supportsManualWb: true,
            supportsEis: true,
            supportsBtHfpMic: false,
            supportsBtBleAudio: false,
            connectedBtDevice: nil,
            minZoomRatio: minZ,
            maxZoomRatio: maxZ
        )
    }

    // MARK: - Session Lifecycle

    public func startSession(
        initialOrientation: AVCaptureVideoOrientation = .landscapeRight,
        width: Int32 = OmniCamProtocolConstants.defaultWidth,
        height: Int32 = OmniCamProtocolConstants.defaultHeight,
        fps: Int = OmniCamProtocolConstants.defaultFps
    ) {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.lockedVideoOrientation = Self.clampToLandscape(initialOrientation)
            self.targetWidth = width
            self.targetHeight = height
            self.targetFps = max(15, min(60, fps))

            if !self.isConfigured {
                self.configureSessionLocked()
            } else if let device = self.currentDevice {
                self.session.beginConfiguration()
                self.lockDeviceFormatLocked(device)
                self.applyOutputConnectionSettingsLocked()
                self.session.commitConfiguration()
            }

            if !self.isStandby && !self.session.isRunning {
                self.session.startRunning()
            }
        }
    }

    /// Updates capture resolution and frame rate live without dropping the capture session or network connection.
    public func updateStreamFormat(width: Int32, height: Int32, fps: Int) {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.targetWidth = width
            self.targetHeight = height
            self.targetFps = max(15, min(60, fps))
            guard self.isConfigured, let device = self.currentDevice else { return }

            self.session.beginConfiguration()
            self.lockDeviceFormatLocked(device)
            self.applyOutputConnectionSettingsLocked()
            self.session.commitConfiguration()
            self.applyExposureStateLocked(device)
        }
    }

    public func stopSession() {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            if self.session.isRunning {
                self.session.stopRunning()
            }
        }
    }

    public func setStandby(_ standby: Bool) {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.isStandby = standby
            if standby {
                if self.session.isRunning {
                    self.session.stopRunning()
                }
            } else {
                if !self.isConfigured {
                    self.configureSessionLocked()
                }
                if !self.session.isRunning {
                    self.session.startRunning()
                }
            }
        }
    }

    /// Updates locked landscape side (only `.landscapeRight` or `.landscapeLeft` accepted).
    public func updateLandscapeOrientation(_ orientation: AVCaptureVideoOrientation) {
        let clamped = Self.clampToLandscape(orientation)
        sessionQueue.async { [weak self] in
            guard let self else { return }
            guard self.lockedVideoOrientation != clamped else { return }
            self.lockedVideoOrientation = clamped
            self.applyOutputConnectionSettingsLocked()
        }
    }

    // MARK: - Seamless Camera / Lens Switch (Zero Encoder / Network Teardown)

    /// Swaps ONLY AVCaptureDeviceInput inside beginConfiguration()/commitConfiguration().
    /// VTCompressionSession and NWConnection remain 100% live and unbroken.
    public func switchLens(to option: CameraLensOption) {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            guard let device = AVCaptureDevice.default(option.deviceType, for: .video, position: option.position) else {
                self.emitWarning(OmniErrorCodes.unsupportedLens, "Lens \(option.label) is unavailable on this device.")
                return
            }

            if self.currentDevice?.uniqueID == device.uniqueID {
                self.activeLensOption = option
                self.notifyExposureBoundsLocked()
                return
            }

            do {
                let newInput = try AVCaptureDeviceInput(device: device)

                self.session.beginConfiguration()
                if let existingInput = self.currentInput {
                    self.session.removeInput(existingInput)
                }

                if self.session.canAddInput(newInput) {
                    self.session.addInput(newInput)
                    self.currentInput = newInput
                    self.currentDevice = device
                    self.activeLensOption = option
                } else {
                    // Restore previous input if addition failed so stream never stalls
                    if let existingInput = self.currentInput, self.session.canAddInput(existingInput) {
                        self.session.addInput(existingInput)
                    }
                    self.session.commitConfiguration()
                    self.emitWarning(OmniErrorCodes.unsupportedLens, "Could not attach input for lens \(option.label).")
                    return
                }

                // Re-lock active target resolution & FPS + Landscape orientation on the newly bound camera
                self.lockDeviceFormatLocked(device)
                self.applyOutputConnectionSettingsLocked()
                self.session.commitConfiguration()

                // Re-apply exposure compensation & AE lock state safely to new sensor
                self.applyExposureStateLocked(device)

                let bounds = self.readExposureBoundsLocked(device)
                DispatchQueue.main.async { [weak self] in
                    self?.onCameraSwitched?(option, bounds)
                }
            } catch {
                self.emitWarning(OmniErrorCodes.unsupportedLens, "Failed to switch lens to \(option.label): \(error.localizedDescription)")
            }
        }
    }

    /// Convenience toggle between Back (1x) and Front camera.
    public func toggleFrontBack() {
        let currentFacing = activeLensOption?.facing ?? "back"
        let targetFacing = (currentFacing == "back") ? "front" : "back"
        if let target = availableLenses.first(where: { $0.facing == targetFacing && $0.protocolLens == "1x" })
            ?? availableLenses.first(where: { $0.facing == targetFacing })
        {
            switchLens(to: target)
        }
    }

    // MARK: - Real-Time Exposure Compensation (EV) & AE Lock

    public func setExposureBias(_ requestedEV: Float) {
        sessionQueue.async { [weak self] in
            guard let self, let device = self.currentDevice else { return }
            let clamped = max(device.minExposureTargetBias, min(device.maxExposureTargetBias, requestedEV))
            self.desiredEV = clamped
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                device.setExposureTargetBias(clamped, completionHandler: nil)
            } catch {
                self.emitWarning(OmniErrorCodes.manualControlUnsupported, "Failed to set EV: \(error.localizedDescription)")
            }
            self.notifyExposureBoundsLocked()
        }
    }

    public func setAELock(_ locked: Bool) {
        sessionQueue.async { [weak self] in
            guard let self, let device = self.currentDevice else { return }
            self.desiredAELock = locked
            let targetMode: AVCaptureDevice.ExposureMode = locked ? .locked : .continuousAutoExposure
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                if device.isExposureModeSupported(targetMode) {
                    device.exposureMode = targetMode
                }
            } catch {
                self.emitWarning(OmniErrorCodes.manualControlUnsupported, "Failed to set AE Lock: \(error.localizedDescription)")
            }
            self.notifyExposureBoundsLocked()
        }
    }

    public func setAFLock(_ locked: Bool) {
        sessionQueue.async { [weak self] in
            guard let self, let device = self.currentDevice else { return }
            self.desiredAFLock = locked
            let targetMode: AVCaptureDevice.FocusMode = locked ? .locked : .continuousAutoFocus
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                if device.isFocusModeSupported(targetMode) {
                    device.focusMode = targetMode
                }
            } catch {
                self.emitWarning(OmniErrorCodes.manualControlUnsupported, "Failed to set AF Lock: \(error.localizedDescription)")
            }
        }
    }

    /// Triggers Tap-to-Focus & optional AE metering at normalized preview coordinates `(0..1, 0..1)`.
    public func triggerTapToFocus(normalizedPoint: CGPoint, meterExposure: Bool = true, lockAfterFocus: Bool = false) {
        sessionQueue.async { [weak self] in
            guard let self, let device = self.currentDevice else { return }
            let clampedPoint = CGPoint(
                x: max(0.0, min(1.0, normalizedPoint.x)),
                y: max(0.0, min(1.0, normalizedPoint.y))
            )
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }

                if device.isFocusPointOfInterestSupported {
                    device.focusPointOfInterest = clampedPoint
                    if lockAfterFocus && device.isFocusModeSupported(.autoFocus) {
                        device.focusMode = .autoFocus
                    } else if device.isFocusModeSupported(.continuousAutoFocus) {
                        device.focusMode = .continuousAutoFocus
                    }
                }

                if meterExposure && !self.desiredAELock && device.isExposurePointOfInterestSupported {
                    device.exposurePointOfInterest = clampedPoint
                    if device.isExposureModeSupported(.continuousAutoExposure) {
                        device.exposureMode = .continuousAutoExposure
                    }
                }
            } catch {
                self.emitWarning(OmniErrorCodes.manualControlUnsupported, "Tap-to-Focus failed: \(error.localizedDescription)")
            }
        }
    }

    /// Applies remote `camera_control` JSON commands from PC Hub without dropping the stream.
    public func applyRemoteCameraControl(_ control: CameraControlPayload) {
        // 1. Check if lens or facing changed -> perform seamless switch
        let targetOption = availableLenses.first(where: {
            $0.facing == control.facing && $0.protocolLens == control.lens
        }) ?? availableLenses.first(where: { $0.facing == control.facing })

        if let targetOption, targetOption.id != activeLensOption?.id {
            switchLens(to: targetOption)
        }

        // 2. Apply EV, AE lock, AF lock, and EIS live
        sessionQueue.async { [weak self] in
            guard let self, let device = self.currentDevice else { return }
            self.desiredEV = Float(control.exposure.ev)
            self.desiredAELock = control.locks.ae_lock
            self.desiredAFLock = control.locks.af_lock
            self.desiredEIS = control.eis

            self.applyExposureStateLocked(device)

            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }

                // Focus lock or manual lens position
                if control.focus.mode == "manual" && device.isLockingFocusWithCustomLensPositionSupported {
                    let pos = Float(max(0.0, min(1.0, control.focus.distance)))
                    device.setFocusModeLocked(lensPosition: pos, completionHandler: nil)
                } else {
                    let focusMode: AVCaptureDevice.FocusMode = control.locks.af_lock ? .locked : .continuousAutoFocus
                    if device.isFocusModeSupported(focusMode) {
                        device.focusMode = focusMode
                    }
                }

                // AWB lock
                let wbMode: AVCaptureDevice.WhiteBalanceMode = control.locks.awb_lock ? .locked : .continuousAutoWhiteBalance
                if device.isWhiteBalanceModeSupported(wbMode) {
                    device.whiteBalanceMode = wbMode
                }
            } catch {
                self.emitWarning(OmniErrorCodes.manualControlUnsupported, "Remote camera_control error: \(error.localizedDescription)")
            }

            self.applyOutputConnectionSettingsLocked()
            self.notifyExposureBoundsLocked()
        }
    }

    // MARK: - Internal Configuration (Runs Exclusively on sessionQueue)

    private func configureSessionLocked() {
        session.beginConfiguration()
        // Use .inputPriority so our explicit activeFormat + 60fps frame duration lock is NEVER overridden by a preset.
        session.sessionPreset = .inputPriority

        let initialOption = activeLensOption ?? availableLenses.first
        if let option = initialOption,
           let device = AVCaptureDevice.default(option.deviceType, for: .video, position: option.position)
        {
            do {
                let input = try AVCaptureDeviceInput(device: device)
                if session.canAddInput(input) {
                    session.addInput(input)
                    currentInput = input
                    currentDevice = device
                    activeLensOption = option
                }
            } catch {
                emitWarning(OmniErrorCodes.unsupportedLens, "Failed to open initial camera: \(error.localizedDescription)")
            }
        }

        // Video output configured for NV12 VideoRange (420v) — zero-copy native VideoToolbox H.264 input
        videoDataOutput.alwaysDiscardsLateVideoFrames = true
        videoDataOutput.videoSettings = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        ]
        videoDataOutput.setSampleBufferDelegate(self, queue: videoOutputQueue)

        if session.canAddOutput(videoDataOutput) {
            session.addOutput(videoDataOutput)
        }

        if let device = currentDevice {
            lockDeviceFormatLocked(device)
        }
        applyOutputConnectionSettingsLocked()
        session.commitConfiguration()

        if let device = currentDevice {
            applyExposureStateLocked(device)
            notifyExposureBoundsLocked()
        }
        isConfigured = true
    }

    /// Locks the active AVCaptureDevice to the user-selected resolution & FPS (with graceful fallback for lenses
    /// that don't support e.g. 4K60) while keeping Low-Light Boost OFF and Auto-HDR OFF for rock-solid cadence.
    private func lockDeviceFormatLocked(_ device: AVCaptureDevice) {
        let reqW = targetWidth
        let reqH = targetHeight
        let reqFps = Double(targetFps)

        let formats = device.formats

        // Score candidate formats:
        // 1. Exact resolution match (or closest >= target, or largest available if lens caps below target)
        // 2. Supports requested FPS
        // 3. Prefers 8-bit SDR NV12 (420v / 420f) for zero-copy VideoToolbox H.264 encoding
        func score(_ format: AVCaptureDevice.Format) -> Int {
            let dims = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
            guard dims.width >= 640 && dims.height >= 360 else { return -1 }

            let supportsFps = format.videoSupportedFrameRateRanges.contains {
                $0.minFrameRate <= reqFps && $0.maxFrameRate >= reqFps
            }
            let maxRate = format.videoSupportedFrameRateRanges.map { $0.maxFrameRate }.max() ?? 0.0
            let subType = CMFormatDescriptionGetMediaSubType(format.formatDescription)

            var s = 0
            if dims.width == reqW && dims.height == reqH {
                s += 5000
            } else if dims.width >= reqW && dims.height >= reqH {
                // Prefer closest larger 16:9 format if exact size isn't exposed by this sensor (e.g. 1440p -> 4K or 1080p)
                let diff = abs(Int(dims.width - reqW)) + abs(Int(dims.height - reqH))
                s += max(1000, 3500 - diff)
            } else {
                // Sensor max is smaller than requested (e.g. front camera requested 4K -> fall back cleanly to 1080p)
                let diff = abs(Int(reqW - dims.width)) + abs(Int(reqH - dims.height))
                s += max(100, 2500 - diff)
            }

            if supportsFps {
                s += 1500
            } else {
                s += Int(min(maxRate, reqFps) * 10.0)
            }

            // Prefer 16:9 aspect ratio formats
            let aspect = Double(dims.width) / Double(max(dims.height, 1))
            if abs(aspect - (16.0 / 9.0)) < 0.05 {
                s += 300
            }

            if subType == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange { s += 200 }
            else if subType == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange { s += 150 }
            if !format.isVideoHDRSupported { s += 20 }
            return s
        }

        let bestFormat = formats
            .map { ($0, score($0)) }
            .filter { $0.1 > 0 }
            .max(by: { $0.1 < $1.1 })?.0

        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }

            if let bestFormat {
                device.activeFormat = bestFormat

                let supportsReqFps = bestFormat.videoSupportedFrameRateRanges.contains {
                    $0.minFrameRate <= reqFps && $0.maxFrameRate >= reqFps
                }
                if supportsReqFps {
                    let duration = CMTime(value: 1, timescale: CMTimeScale(targetFps))
                    device.activeVideoMinFrameDuration = duration
                    device.activeVideoMaxFrameDuration = duration
                } else if let highestRange = bestFormat.videoSupportedFrameRateRanges.max(by: { $0.maxFrameRate < $1.maxFrameRate }) {
                    device.activeVideoMinFrameDuration = highestRange.minFrameDuration
                    device.activeVideoMaxFrameDuration = highestRange.minFrameDuration
                    let dims = CMVideoFormatDescriptionGetDimensions(bestFormat.formatDescription)
                    emitWarning(
                        OmniErrorCodes.unsupportedResolution,
                        "Lens supports max \(dims.width)x\(dims.height)@\(Int(highestRange.maxFrameRate))fps; adjusted automatically."
                    )
                }
            }

            // Disable automatic low-light boost / frame-rate drops in dim environments
            if device.isLowLightBoostSupported {
                device.automaticallyEnablesLowLightBoostWhenAvailable = false
            }

            // Disable automatic Video HDR to maintain rock-solid cadence & standard Rec.709 H.264 colors
            if device.activeFormat.isVideoHDRSupported {
                device.automaticallyAdjustsVideoHDREnabled = false
                if device.isVideoHDREnabled {
                    device.isVideoHDREnabled = false
                }
            }

            // Smooth continuous autofocus by default (like Android CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            if !desiredAFLock && device.isFocusModeSupported(.continuousAutoFocus) {
                device.focusMode = .continuousAutoFocus
            }
        } catch {
            emitWarning(OmniErrorCodes.unsupportedResolution, "Failed to lock \(reqW)x\(reqH)@\(targetFps)fps format: \(error.localizedDescription)")
        }
    }

    private func applyOutputConnectionSettingsLocked() {
        guard let connection = videoDataOutput.connection(with: .video) else { return }

        if connection.isVideoOrientationSupported {
            connection.videoOrientation = lockedVideoOrientation
        }

        if connection.isVideoMirroringSupported {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.isVideoMirrored = false
        }

        if connection.isVideoStabilizationSupported {
            switch desiredEIS {
            case "off":
                connection.preferredVideoStabilizationMode = .off
            case "cinematic":
                connection.preferredVideoStabilizationMode = .cinematic
            default:
                connection.preferredVideoStabilizationMode = .standard
            }
        }
    }

    private func applyExposureStateLocked(_ device: AVCaptureDevice) {
        let clampedEV = max(device.minExposureTargetBias, min(device.maxExposureTargetBias, desiredEV))
        desiredEV = clampedEV
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }

            device.setExposureTargetBias(clampedEV, completionHandler: nil)

            let targetMode: AVCaptureDevice.ExposureMode = desiredAELock ? .locked : .continuousAutoExposure
            if device.isExposureModeSupported(targetMode) {
                device.exposureMode = targetMode
            }
        } catch {
            // Best effort
        }
    }

    private func readExposureBoundsLocked(_ device: AVCaptureDevice) -> ExposureBounds {
        // Clamp UI range gently if hardware reports extreme values (e.g., -8..+8 EV) while honoring actual sensor limits
        let minEV = max(-4.0, device.minExposureTargetBias)
        let maxEV = min(4.0, device.maxExposureTargetBias)
        let curEV = max(minEV, min(maxEV, desiredEV))
        return ExposureBounds(
            minEV: minEV,
            maxEV: maxEV,
            currentEV: curEV,
            aeLocked: desiredAELock
        )
    }

    private func notifyExposureBoundsLocked() {
        guard let device = currentDevice else { return }
        let bounds = readExposureBoundsLocked(device)
        DispatchQueue.main.async { [weak self] in
            self?.onExposureUpdated?(bounds)
        }
    }

    private func emitWarning(_ code: String, _ message: String) {
        DispatchQueue.main.async { [weak self] in
            self?.onWarning?(code, message)
        }
    }

    private static func clampToLandscape(_ orientation: AVCaptureVideoOrientation) -> AVCaptureVideoOrientation {
        switch orientation {
        case .landscapeLeft:
            return .landscapeLeft
        default:
            return .landscapeRight
        }
    }
}

// MARK: - AVCaptureVideoDataOutputSampleBufferDelegate

extension CameraCaptureManager: AVCaptureVideoDataOutputSampleBufferDelegate {
    public func captureOutput(
        _ output: AVCaptureOutput,
        didOutput sampleBuffer: CMSampleBuffer,
        from connection: AVCaptureConnection
    ) {
        onVideoSampleBuffer?(sampleBuffer)
    }
}
