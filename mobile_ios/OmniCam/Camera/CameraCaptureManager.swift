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
            maxResolution: "1920x1080",
            maxFps: OmniCamProtocolConstants.lockedFps,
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

    public func startSession(initialOrientation: AVCaptureVideoOrientation = .landscapeRight) {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.lockedVideoOrientation = Self.clampToLandscape(initialOrientation)

            if !self.isConfigured {
                self.configureSessionLocked()
            }

            if !self.isStandby && !self.session.isRunning {
                self.session.startRunning()
            }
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

                // Re-lock 1080p @ 60fps & Landscape orientation on the newly bound camera
                self.lockDeviceFormat1080p60Locked(device)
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
            lockDeviceFormat1080p60Locked(device)
        }
        applyOutputConnectionSettingsLocked()
        session.commitConfiguration()

        if let device = currentDevice {
            applyExposureStateLocked(device)
            notifyExposureBoundsLocked()
        }
        isConfigured = true
    }

    /// Hard-locks the active AVCaptureDevice to exact 1920x1080 @ 60fps and disables low-light boost & HDR.
    private func lockDeviceFormat1080p60Locked(_ device: AVCaptureDevice) {
        let targetWidth = OmniCamProtocolConstants.lockedWidth
        let targetHeight = OmniCamProtocolConstants.lockedHeight
        let targetFps = Double(OmniCamProtocolConstants.lockedFps)

        let formats = device.formats

        // Score candidate formats: exact 1920x1080 + supports 60fps + 8-bit SDR NV12 (420v / 420f)
        func score(_ format: AVCaptureDevice.Format) -> Int {
            let dims = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
            guard dims.width == targetWidth && dims.height == targetHeight else { return -1 }

            let supports60 = format.videoSupportedFrameRateRanges.contains {
                $0.minFrameRate <= targetFps && $0.maxFrameRate >= targetFps
            }
            let subType = CMFormatDescriptionGetMediaSubType(format.formatDescription)
            var s = 100
            if supports60 { s += 1000 }
            if subType == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange { s += 200 }
            else if subType == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange { s += 150 }
            if !format.isVideoHDRSupported { s += 20 } // Prefer native SDR format when equal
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

                // Lock exact 60 fps (1/60s min & max frame duration) if supported by this format
                let supports60 = bestFormat.videoSupportedFrameRateRanges.contains {
                    $0.minFrameRate <= targetFps && $0.maxFrameRate >= targetFps
                }
                if supports60 {
                    let duration60 = CMTime(value: 1, timescale: CMTimeScale(OmniCamProtocolConstants.lockedFps))
                    device.activeVideoMinFrameDuration = duration60
                    device.activeVideoMaxFrameDuration = duration60
                } else if let highestRange = bestFormat.videoSupportedFrameRateRanges.max(by: { $0.maxFrameRate < $1.maxFrameRate }) {
                    device.activeVideoMinFrameDuration = highestRange.minFrameDuration
                    device.activeVideoMaxFrameDuration = highestRange.minFrameDuration
                    emitWarning(
                        OmniErrorCodes.unsupportedResolution,
                        "Lens supports max \(Int(highestRange.maxFrameRate))fps at 1080p; locked to \(Int(highestRange.maxFrameRate))fps."
                    )
                }
            }

            // Disable automatic low-light boost / frame-rate drops in dim environments
            if device.isLowLightBoostSupported {
                device.automaticallyEnablesLowLightBoostWhenAvailable = false
            }

            // Disable automatic Video HDR to maintain rock-solid 60fps & standard Rec.709 H.264 colors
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
            emitWarning(OmniErrorCodes.unsupportedResolution, "Failed to lock 1080p@60fps format: \(error.localizedDescription)")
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
