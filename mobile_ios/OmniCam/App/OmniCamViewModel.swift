import AVFoundation
import Combine
import Foundation
import SwiftUI
import UIKit

/// Main orchestrator connecting AVFoundation (1080p60), VideoToolbox (H.264 18Mbps CBR Annex-B),
/// Network.framework (OMNI-RAW TCP_NODELAY), WebSocket Control (/ws/device), and SwiftUI Broadcast UI.
@MainActor
public final class OmniCamViewModel: ObservableObject {
    // MARK: - User-Configurable Settings (Persisted)

    @Published public var serverIP: String {
        didSet { UserDefaults.standard.set(serverIP, forKey: Self.keyServerIP) }
    }
    @Published public var serverPortText: String {
        didSet { UserDefaults.standard.set(serverPortText, forKey: Self.keyServerPort) }
    }
    @Published public var preferredSlot: Int {
        didSet { UserDefaults.standard.set(preferredSlot, forKey: Self.keyPreferredSlot) }
    }
    @Published public var selectedResolution: VideoResolutionPreset {
        didSet { UserDefaults.standard.set(selectedResolution.rawValue, forKey: Self.keyResolution) }
    }
    @Published public var selectedFps: Int {
        didSet { UserDefaults.standard.set(selectedFps, forKey: Self.keyFps) }
    }
    @Published public var selectedBitrateMbps: Double {
        didSet { UserDefaults.standard.set(selectedBitrateMbps, forKey: Self.keyBitrateMbps) }
    }
    @Published public var orientationMode: OutputOrientationMode {
        didSet { UserDefaults.standard.set(orientationMode.rawValue, forKey: Self.keyOrientationMode) }
    }

    // MARK: - Live Pipeline & UI State

    @Published public private(set) var cameraPermissionGranted: Bool = false
    @Published public private(set) var cameraPermissionDenied: Bool = false
    @Published public private(set) var isStreaming: Bool = false
    @Published public private(set) var isHubConnected: Bool = false
    @Published public private(set) var isMediaConnected: Bool = false
    @Published public private(set) var assignedSlotId: Int?
    @Published public private(set) var statusText: String = "Ready (720p30 • 8 Mbps)"
    @Published public private(set) var bannerMessage: String = ""

    // Telemetry HUD
    @Published public private(set) var actualFps: Double = 0.0
    @Published public private(set) var actualBitrateMbps: Double = 0.0
    @Published public private(set) var latencyMs: Int = 0
    @Published public private(set) var droppedFrames: Int = 0
    @Published public private(set) var batteryPct: Int = 100
    @Published public private(set) var isCharging: Bool = false
    @Published public private(set) var thermalC: Double = 34.0

    // Tally Light & Power
    @Published public private(set) var tallyState: TallyStatePayload = TallyStatePayload()
    @Published public var stealthActive: Bool = false
    @Published public private(set) var standbyActive: Bool = false

    // Camera Controls
    @Published public private(set) var availableLenses: [CameraLensOption] = []
    @Published public private(set) var activeLens: CameraLensOption?
    @Published public var currentEV: Float = 0.0
    @Published public private(set) var minEV: Float = -3.0
    @Published public private(set) var maxEV: Float = 3.0
    @Published public private(set) var aeLocked: Bool = false
    @Published public private(set) var awbLocked: Bool = false
    @Published public private(set) var afLocked: Bool = false
    @Published public private(set) var manualFocusEnabled: Bool = false
    @Published public var manualFocusDistance: Float = 0.5
    @Published public private(set) var currentZoom: CGFloat = 1.0
    @Published public private(set) var maxZoom: CGFloat = 5.0
    @Published public private(set) var showZoomBadge: Bool = false
    @Published public private(set) var torchSupported: Bool = false
    @Published public private(set) var torchEnabled: Bool = false
    @Published public private(set) var isMirrored: Bool = false
    @Published public private(set) var gridMode: Int = 0 // 0=OFF, 1=3x3, 2=3x3 + 9:16 Safe Zone
    @Published public private(set) var lockedVideoOrientation: AVCaptureVideoOrientation = .landscapeRight
    @Published public private(set) var focusReticlePoint: CGPoint?

    // Discovery
    @Published public private(set) var discoveredHubs: [DiscoveredHub] = []

    // Subsystems
    public let cameraManager = CameraCaptureManager()
    private let videoEncoder = H264HardwareEncoder()
    private let streamTransport = OmniStreamTransport()
    private let hubClient: HubControlClient
    private let mdnsBrowser = HubDiscoveryBrowser()

    private var telemetryTimer: Timer?
    private var cancellables = Set<AnyCancellable>()
    private var savedBrightness: CGFloat = UIScreen.main.brightness
    private var currentStreamConfig = StreamConfigPayload()
    private var currentCameraControl = CameraControlPayload()
    private var isInitialized = false
    private var pinchBaseZoom: CGFloat = 1.0
    private var lastZoomSyncTime: TimeInterval = 0
    private var hideZoomBadgeWorkItem: DispatchWorkItem?

    private static let keyServerIP = "omnicam_ios_server_ip"
    private static let keyServerPort = "omnicam_ios_server_port"
    private static let keyPreferredSlot = "omnicam_ios_preferred_slot"
    private static let keyResolution = "omnicam_ios_resolution"
    private static let keyFps = "omnicam_ios_fps"
    private static let keyBitrateMbps = "omnicam_ios_bitrate_mbps"
    private static let keyOrientationMode = "omnicam_ios_orientation_mode"

    public init() {
        let defaults = UserDefaults.standard
        self.serverIP = defaults.string(forKey: Self.keyServerIP) ?? ""
        self.serverPortText = defaults.string(forKey: Self.keyServerPort) ?? "\(OmniCamProtocolConstants.defaultControlPort)"
        let savedSlot = defaults.integer(forKey: Self.keyPreferredSlot)
        self.preferredSlot = (1...4).contains(savedSlot) ? savedSlot : 1

        let savedRes = defaults.string(forKey: Self.keyResolution) ?? OmniCamProtocolConstants.defaultResolution
        let resPreset = VideoResolutionPreset.from(savedRes)
        self.selectedResolution = resPreset

        let savedFps = defaults.integer(forKey: Self.keyFps)
        let validFps = (savedFps == 30 || savedFps == 60) ? savedFps : OmniCamProtocolConstants.defaultFps
        self.selectedFps = validFps

        let savedBitrate = defaults.double(forKey: Self.keyBitrateMbps)
        let validBitrate = (savedBitrate >= 5.0 && savedBitrate <= 50.0) ? savedBitrate : OmniCamProtocolConstants.defaultBitrateMbps
        self.selectedBitrateMbps = validBitrate

        let savedOrient = defaults.string(forKey: Self.keyOrientationMode) ?? OutputOrientationMode.landscape.rawValue
        let orientMode = OutputOrientationMode.from(savedOrient)
        self.orientationMode = orientMode
        self.lockedVideoOrientation = (orientMode == .portrait) ? .portrait : .landscapeRight
        self.currentCameraControl.orientation = (orientMode == .portrait) ? "portrait_9_16" : "landscape_16_9"
        OmniCamAppDelegate.applyOrientationPolicy(orientMode)

        self.currentStreamConfig = StreamConfigPayload(
            resolution: resPreset.rawValue,
            fps: validFps,
            codec: OmniCamProtocolConstants.defaultCodec,
            bitrateMbps: validBitrate,
            transport: "tcp",
            keyframeIntervalSec: OmniCamProtocolConstants.defaultGopSec
        )
        self.statusText = "Ready (\(resPreset.shortLabel)\(validFps) • \(Int(validBitrate)) Mbps)"

        self.hubClient = HubControlClient(
            deviceName: UIDevice.current.name,
            osVersion: UIDevice.current.systemVersion
        )

        self.availableLenses = cameraManager.availableLenses
        self.activeLens = cameraManager.availableLenses.first(where: { $0.facing == "back" && $0.protocolLens == "1x" })
            ?? cameraManager.availableLenses.first

        wireSubsystems()
    }

    // MARK: - Lifecycle

    public func onAppAppear() {
        guard !isInitialized else {
            syncInterfaceOrientation()
            return
        }
        isInitialized = true
        UIDevice.current.isBatteryMonitoringEnabled = true
        syncInterfaceOrientation()
        mdnsBrowser.start()
        checkAndRequestCameraPermission()
        startTelemetryLoop()
    }

    public func handleEnterBackground() {
        if stealthActive {
            setStealthMode(false)
        }
        if isStreaming {
            stopStreaming()
        }
    }

    private var isPortraitVideo: Bool {
        lockedVideoOrientation == .portrait || lockedVideoOrientation == .portraitUpsideDown
    }

    private func activeEncodeDimensions(for preset: VideoResolutionPreset? = nil) -> (width: Int32, height: Int32) {
        let dims = (preset ?? selectedResolution).dimensions
        if isPortraitVideo {
            return (min(dims.width, dims.height), max(dims.width, dims.height))
        }
        return (max(dims.width, dims.height), min(dims.width, dims.height))
    }

    public func applyOrientationMode(_ mode: OutputOrientationMode, syncToHub: Bool) {
        orientationMode = mode
        OmniCamAppDelegate.applyOrientationPolicy(mode)
        syncInterfaceOrientation(syncToHub: syncToHub)
    }

    public func syncInterfaceOrientation(syncToHub: Bool = true) {
        let interfaceOrient: UIInterfaceOrientation? = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first?.interfaceOrientation

        let nextVideoOrient: AVCaptureVideoOrientation
        switch orientationMode {
        case .landscape:
            nextVideoOrient = (interfaceOrient == .landscapeLeft) ? .landscapeLeft : .landscapeRight
        case .portrait:
            nextVideoOrient = (interfaceOrient == .portraitUpsideDown) ? .portraitUpsideDown : .portrait
        case .auto:
            switch interfaceOrient {
            case .portrait:
                nextVideoOrient = .portrait
            case .portraitUpsideDown:
                nextVideoOrient = .portraitUpsideDown
            case .landscapeLeft:
                nextVideoOrient = .landscapeLeft
            case .landscapeRight:
                nextVideoOrient = .landscapeRight
            default:
                switch UIDevice.current.orientation {
                case .portrait: nextVideoOrient = .portrait
                case .landscapeLeft: nextVideoOrient = .landscapeRight
                case .landscapeRight: nextVideoOrient = .landscapeLeft
                default: nextVideoOrient = lockedVideoOrientation
                }
            }
        }

        let wasPortrait = isPortraitVideo
        if lockedVideoOrientation != nextVideoOrient {
            lockedVideoOrientation = nextVideoOrient
        }
        cameraManager.updateVideoOrientation(nextVideoOrient)

        let nowPortrait = isPortraitVideo
        let targetProtocolOrient = nowPortrait ? "portrait_9_16" : "landscape_16_9"
        let orientChanged = (currentCameraControl.orientation != targetProtocolOrient)
        currentCameraControl.orientation = targetProtocolOrient

        if wasPortrait != nowPortrait && isStreaming && !standbyActive {
            let encDims = activeEncodeDimensions()
            streamTransport.flushQueue()
            videoEncoder.start(
                width: encDims.width,
                height: encDims.height,
                fps: selectedFps,
                bitrateMbps: selectedBitrateMbps,
                gopSec: OmniCamProtocolConstants.defaultGopSec
            )
        }

        if syncToHub && orientChanged {
            syncLocalCameraStateToHub()
        }
    }

    // MARK: - Camera Permissions

    private func checkAndRequestCameraPermission() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            cameraPermissionGranted = true
            cameraPermissionDenied = false
            let dims = selectedResolution.dimensions
            cameraManager.startSession(
                initialOrientation: lockedVideoOrientation,
                width: dims.width,
                height: dims.height,
                fps: selectedFps
            )

        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.cameraPermissionGranted = granted
                    self.cameraPermissionDenied = !granted
                    if granted {
                        let dims = self.selectedResolution.dimensions
                        self.cameraManager.startSession(
                            initialOrientation: self.lockedVideoOrientation,
                            width: dims.width,
                            height: dims.height,
                            fps: self.selectedFps
                        )
                    }
                }
            }

        default:
            cameraPermissionGranted = false
            cameraPermissionDenied = true
        }
    }

    // MARK: - Start / Stop Streaming

    public func toggleStreaming() {
        if isStreaming {
            stopStreaming()
        } else {
            startStreaming()
        }
    }

    public func startStreaming() {
        let host = serverIP.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !host.isEmpty else {
            bannerMessage = "กรุณากรอก IP ของ PC Server (หรือเลือกจากรายการ mDNS)"
            return
        }
        let port = Int(serverPortText.trimmingCharacters(in: .whitespacesAndNewlines))
            ?? OmniCamProtocolConstants.defaultControlPort

        bannerMessage = ""
        isStreaming = true
        standbyActive = false
        UIApplication.shared.isIdleTimerDisabled = true

        // 1. Start VideoToolbox H.264 encoder with the currently selected Resolution / FPS / Bitrate & Orientation
        let sensorDims = selectedResolution.dimensions
        let encDims = activeEncodeDimensions()
        currentStreamConfig = StreamConfigPayload(
            resolution: selectedResolution.rawValue,
            fps: selectedFps,
            codec: OmniCamProtocolConstants.defaultCodec,
            bitrateMbps: selectedBitrateMbps,
            transport: "tcp",
            keyframeIntervalSec: OmniCamProtocolConstants.defaultGopSec
        )
        videoEncoder.start(
            width: encDims.width,
            height: encDims.height,
            fps: selectedFps,
            bitrateMbps: selectedBitrateMbps,
            gopSec: OmniCamProtocolConstants.defaultGopSec
        )
        cameraManager.setStandby(false)
        cameraManager.startSession(
            initialOrientation: lockedVideoOrientation,
            width: sensorDims.width,
            height: sensorDims.height,
            fps: selectedFps
        )

        // 2. Connect Control WebSocket (/ws/device) -> registers CAM 1-4 in PC Hub & Desktop Launcher
        //    Once `hub_welcome` arrives, we automatically connect OMNI-RAW TCP to port 910{assignedSlot}.
        hubClient.connect(host: host, port: port, preferredSlot: preferredSlot)
        statusText = "Connecting to \(host):\(port)..."
    }

    /// Applies Resolution / FPS / Bitrate changes live (from either iPhone Settings or PC Hub Web Dashboard)
    /// without dropping WebSocket or OMNI-RAW TCP socket, and optionally syncs back to PC Hub.
    public func applyVideoSettings(
        resolution: VideoResolutionPreset,
        fps: Int,
        bitrateMbps: Double,
        syncToHub: Bool
    ) {
        let clampedFps = (fps >= 50) ? 60 : 30
        let clampedBitrate = max(5.0, min(50.0, (bitrateMbps * 2.0).rounded() / 2.0))

        let resOrFpsChanged = (selectedResolution != resolution) || (selectedFps != clampedFps)
        let bitrateChanged = abs(selectedBitrateMbps - clampedBitrate) >= 0.1

        selectedResolution = resolution
        selectedFps = clampedFps
        selectedBitrateMbps = clampedBitrate

        currentStreamConfig = StreamConfigPayload(
            resolution: resolution.rawValue,
            fps: clampedFps,
            codec: OmniCamProtocolConstants.defaultCodec,
            bitrateMbps: clampedBitrate,
            transport: currentStreamConfig.transport,
            keyframeIntervalSec: OmniCamProtocolConstants.defaultGopSec
        )

        let sensorDims = resolution.dimensions
        let encDims = activeEncodeDimensions(for: resolution)
        if resOrFpsChanged {
            cameraManager.updateStreamFormat(width: sensorDims.width, height: sensorDims.height, fps: clampedFps)
            if isStreaming && !standbyActive {
                streamTransport.flushQueue()
                videoEncoder.start(
                    width: encDims.width,
                    height: encDims.height,
                    fps: clampedFps,
                    bitrateMbps: clampedBitrate,
                    gopSec: OmniCamProtocolConstants.defaultGopSec
                )
            }
        } else if bitrateChanged && isStreaming && !standbyActive {
            videoEncoder.updateBitrate(bitrateMbps: clampedBitrate)
        }

        if !isStreaming {
            statusText = "Ready (\(resolution.shortLabel)\(clampedFps) • \(Int(clampedBitrate)) Mbps)"
        } else if isMediaConnected, let slot = assignedSlotId {
            statusText = "CAM \(slot) • LIVE \(resolution.shortLabel)\(clampedFps)"
        }

        if syncToHub {
            syncLocalCameraStateToHub()
        }
    }

    public func stopStreaming() {
        isStreaming = false
        isHubConnected = false
        isMediaConnected = false
        assignedSlotId = nil
        tallyState = TallyStatePayload()

        streamTransport.disconnect()
        hubClient.disconnect()
        videoEncoder.stop()

        actualFps = 0.0
        actualBitrateMbps = 0.0
        statusText = "Stopped (Preview Active)"
    }

    public func selectDiscoveredHub(_ hub: DiscoveredHub) {
        serverIP = hub.host
        serverPortText = "\(hub.port)"
        bannerMessage = "Selected Hub: \(hub.name) (\(hub.host):\(hub.port))"
    }

    // MARK: - Seamless Camera Switch (Never Interrupts VideoToolbox or NWConnection)

    public func selectLens(_ option: CameraLensOption) {
        let wasSameLens = (activeLens?.id == option.id)
        activeLens = option
        currentCameraControl.facing = option.facing
        currentCameraControl.lens = option.protocolLens
        currentCameraControl.zoom_ratio = option.zoomRatio
        currentZoom = 1.0
        cameraManager.switchLens(to: option)
        if wasSameLens {
            // Brief visual confirmation when tapping 1x resets digital zoom back to 1.0x
            showZoomBadge = true
            let work = DispatchWorkItem { [weak self] in
                self?.showZoomBadge = false
            }
            hideZoomBadgeWorkItem?.cancel()
            hideZoomBadgeWorkItem = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.9, execute: work)
        }
        syncLocalCameraStateToHub()
    }

    public func flipFrontBack() {
        cameraManager.toggleFrontBack()
    }

    // MARK: - Exposure Compensation (EV) & AE Lock

    public func updateExposureEV(_ newValue: Float) {
        let clamped = max(minEV, min(maxEV, newValue))
        currentEV = clamped
        currentCameraControl.exposure.mode = "auto"
        currentCameraControl.exposure.ev = Double(clamped)
        cameraManager.setExposureBias(clamped)
        syncLocalCameraStateToHub()
    }

    public func stepExposureEV(delta: Float) {
        let stepped = ((currentEV + delta) * 10.0).rounded() / 10.0
        updateExposureEV(stepped)
    }

    public func resetExposureEV() {
        updateExposureEV(0.0)
    }

    public func toggleAELock() {
        let next = !aeLocked
        aeLocked = next
        currentCameraControl.locks.ae_lock = next
        cameraManager.setAELock(next)
        syncLocalCameraStateToHub()
    }

    public func toggleAWBLock() {
        let next = !awbLocked
        awbLocked = next
        currentCameraControl.locks.awb_lock = next
        cameraManager.setAWBLock(next)
        syncLocalCameraStateToHub()
    }

    public func toggleAFLock() {
        let next = !afLocked
        afLocked = next
        if next {
            manualFocusEnabled = false
            currentCameraControl.focus.mode = "auto"
        }
        currentCameraControl.locks.af_lock = next
        cameraManager.setAFLock(next)
        syncLocalCameraStateToHub()
    }

    public func toggleManualFocus() {
        let next = !manualFocusEnabled
        manualFocusEnabled = next
        if next {
            afLocked = false
            currentCameraControl.locks.af_lock = false
        }
        currentCameraControl.focus.mode = next ? "manual" : "auto"
        currentCameraControl.focus.distance = Double(manualFocusDistance)
        cameraManager.setManualFocus(enabled: next, lensPosition: manualFocusDistance)
        syncLocalCameraStateToHub()
    }

    public func updateManualFocusDistance(_ distance: Float) {
        let clamped = max(0.0, min(1.0, distance))
        manualFocusDistance = clamped
        manualFocusEnabled = true
        afLocked = false
        currentCameraControl.focus.mode = "manual"
        currentCameraControl.focus.distance = Double(clamped)
        currentCameraControl.locks.af_lock = false
        cameraManager.setManualFocus(enabled: true, lensPosition: clamped)
    }

    public func toggleTorch() {
        guard torchSupported else { return }
        cameraManager.setTorch(!torchEnabled)
    }

    public func toggleMirror() {
        let next = !isMirrored
        isMirrored = next
        currentCameraControl.flip_h = next
        cameraManager.setMirror(next)
        syncLocalCameraStateToHub()
    }

    public func cycleGridMode() {
        gridMode = (gridMode + 1) % 3
    }

    // MARK: - Smooth Two-Finger Pinch-to-Zoom

    public func handlePinchZoomBegan() {
        guard !stealthActive && !standbyActive else { return }
        pinchBaseZoom = currentZoom
        hideZoomBadgeWorkItem?.cancel()
        showZoomBadge = true
    }

    public func handlePinchZoomChanged(scale: CGFloat) {
        guard !stealthActive && !standbyActive else { return }
        let target = max(1.0, min(maxZoom, pinchBaseZoom * scale))
        currentZoom = target
        currentCameraControl.zoom_ratio = Double(target)
        cameraManager.setZoomFactor(target)
        hideZoomBadgeWorkItem?.cancel()
        showZoomBadge = true

        let now = ProcessInfo.processInfo.systemUptime
        if (now - lastZoomSyncTime) >= 0.12 && isHubConnected {
            lastZoomSyncTime = now
            syncLocalCameraStateToHub()
        }
    }

    public func handlePinchZoomEnded() {
        let work = DispatchWorkItem { [weak self] in
            self?.showZoomBadge = false
        }
        hideZoomBadgeWorkItem?.cancel()
        hideZoomBadgeWorkItem = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.1, execute: work)
        syncLocalCameraStateToHub()
    }

    public func handleTapToFocus(normalizedPoint: CGPoint) {
        guard !stealthActive && !standbyActive else { return }
        focusReticlePoint = normalizedPoint
        cameraManager.triggerTapToFocus(normalizedPoint: normalizedPoint, meterExposure: !aeLocked, lockAfterFocus: false)

        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            if self?.focusReticlePoint == normalizedPoint {
                self?.focusReticlePoint = nil
            }
        }
    }

    // MARK: - Stealth Black Screen & Remote Standby

    public func setStealthMode(_ enabled: Bool) {
        guard stealthActive != enabled else { return }
        stealthActive = enabled
        if enabled {
            savedBrightness = UIScreen.main.brightness
            UIScreen.main.brightness = 0.0
            UIApplication.shared.isIdleTimerDisabled = true
        } else {
            UIScreen.main.brightness = max(0.15, savedBrightness)
        }
        sendTelemetrySnapshot()
    }

    public func setStandbyMode(_ standby: Bool) {
        guard standbyActive != standby else { return }
        standbyActive = standby
        if standby {
            cameraManager.setStandby(true)
            videoEncoder.stop()
            streamTransport.disconnect()
            statusText = "STANDBY (Remote Sleep)"
        } else {
            cameraManager.setStandby(false)
            if isStreaming {
                let encDims = activeEncodeDimensions()
                videoEncoder.start(
                    width: encDims.width,
                    height: encDims.height,
                    fps: selectedFps,
                    bitrateMbps: selectedBitrateMbps,
                    gopSec: OmniCamProtocolConstants.defaultGopSec
                )
                connectMediaSocketForCurrentSlot()
            }
        }
        sendTelemetrySnapshot()
    }

    // MARK: - Wiring

    private func wireSubsystems() {
        mdnsBrowser.$discoveredHubs
            .receive(on: DispatchQueue.main)
            .sink { [weak self] hubs in
                self?.discoveredHubs = hubs
                if let self, self.serverIP.isEmpty, let first = hubs.first {
                    self.serverIP = first.host
                    self.serverPortText = "\(first.port)"
                }
            }
            .store(in: &cancellables)

        // Zero-copy AVFoundation CMSampleBuffer -> VideoToolbox H.264 Encoder
        cameraManager.onVideoSampleBuffer = { [weak self] sampleBuffer in
            self?.videoEncoder.encode(sampleBuffer: sampleBuffer)
        }

        // Seamless camera switch -> keep VideoToolbox + NWConnection alive, just emit immediate IDR keyframe!
        cameraManager.onCameraSwitched = { [weak self] option, bounds in
            guard let self else { return }
            self.activeLens = option
            self.minEV = bounds.minEV
            self.maxEV = bounds.maxEV
            self.currentEV = bounds.currentEV
            self.aeLocked = bounds.aeLocked
            self.currentCameraControl.facing = option.facing
            self.currentCameraControl.lens = option.protocolLens
            self.currentCameraControl.zoom_ratio = option.zoomRatio
            self.videoEncoder.requestKeyFrame()
            self.syncLocalCameraStateToHub()
        }

        cameraManager.onExposureUpdated = { [weak self] bounds in
            guard let self else { return }
            self.minEV = bounds.minEV
            self.maxEV = bounds.maxEV
            self.currentEV = bounds.currentEV
            self.aeLocked = bounds.aeLocked
        }

        cameraManager.onZoomUpdated = { [weak self] zoom, maxZ in
            guard let self else { return }
            self.currentZoom = zoom
            self.maxZoom = maxZ
        }

        cameraManager.onTorchUpdated = { [weak self] supported, enabled in
            guard let self else { return }
            self.torchSupported = supported
            self.torchEnabled = enabled
        }

        cameraManager.onWarning = { [weak self] code, message in
            guard let self else { return }
            self.bannerMessage = message
            self.hubClient.sendError(code: code, message: message)
        }

        // VideoToolbox Annex-B H.264 -> Network.framework OMNI-RAW TCP_NODELAY
        videoEncoder.onEncodedFrame = { [weak self] annexBData, ptsUs, isKeyFrame, isConfig in
            self?.streamTransport.enqueueAnnexBFrame(
                annexBData: annexBData,
                ptsUs: ptsUs,
                isKeyFrame: isKeyFrame,
                isConfig: isConfig
            )
        }

        streamTransport.onStreamConnected = { [weak self] in
            self?.videoEncoder.requestKeyFrame()
        }

        streamTransport.onCongestionNeedKeyFrame = { [weak self] in
            self?.videoEncoder.requestKeyFrame()
        }

        streamTransport.onStateChanged = { [weak self] connected, message in
            guard let self else { return }
            self.isMediaConnected = connected
            if self.isStreaming && !self.standbyActive {
                if connected, let slot = self.assignedSlotId {
                    self.statusText = "CAM \(slot) • LIVE \(self.selectedResolution.shortLabel)\(self.selectedFps)"
                } else if self.isHubConnected {
                    self.statusText = message
                }
            }
        }

        hubClient.capabilitiesProvider = { [weak self] in
            self?.cameraManager.buildDeviceCapabilities() ?? DeviceCapabilities()
        }
        hubClient.delegate = self
    }

    private func connectMediaSocketForCurrentSlot(explicitTcpUrl: String? = nil) {
        guard isStreaming && !standbyActive else { return }

        if let urlStr = explicitTcpUrl, !urlStr.isEmpty,
           let parsed = Self.parseHostAndPort(from: urlStr)
        {
            streamTransport.connect(host: parsed.host, port: parsed.port)
            return
        }

        let slot = assignedSlotId ?? preferredSlot
        let host = serverIP.trimmingCharacters(in: .whitespacesAndNewlines)
        let mediaPort = OmniCamProtocolConstants.tcpIngestBasePort + slot
        streamTransport.connect(host: host, port: mediaPort)
    }

    private func syncLocalCameraStateToHub() {
        guard isHubConnected else { return }
        hubClient.sendClientSettingsSync(stream: currentStreamConfig, camera: currentCameraControl)
    }

    // MARK: - 1 Hz Telemetry Loop

    private func startTelemetryLoop() {
        telemetryTimer?.invalidate()
        telemetryTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.sendTelemetrySnapshot()
            }
        }
    }

    private func sendTelemetrySnapshot() {
        let metrics = videoEncoder.getMetrics()
        actualFps = standbyActive ? 0.0 : metrics.actualFps
        actualBitrateMbps = standbyActive ? 0.0 : metrics.actualBitrateMbps
        droppedFrames = metrics.droppedFrames
        latencyMs = hubClient.latencyMs

        let rawBat = UIDevice.current.batteryLevel
        batteryPct = rawBat >= 0 ? Int((rawBat * 100.0).rounded()) : 100
        let batState = UIDevice.current.batteryState
        isCharging = (batState == .charging || batState == .full)
        thermalC = Self.estimateThermalCelsius(ProcessInfo.processInfo.thermalState)

        guard isHubConnected else { return }
        let payload = TelemetryPayload(
            battery_pct: batteryPct,
            charging: isCharging,
            thermal_c: thermalC,
            connection_type: "wifi",
            active_audio_source: "disabled",
            audio_muted: true,
            audio_level_db: -60.0,
            actual_fps: (actualFps * 10.0).rounded() / 10.0,
            actual_bitrate_mbps: (actualBitrateMbps * 10.0).rounded() / 10.0,
            latency_ms: latencyMs,
            dropped_frames: droppedFrames,
            stealth_active: stealthActive,
            standby_active: standbyActive,
            wifi_rssi_dbm: nil,
            focus_mode: "continuous_video",
            af_state: "active",
            high_speed_af_locked: false,
            focus_distance: 0.5
        )
        hubClient.sendTelemetry(payload)
    }

    private static func estimateThermalCelsius(_ state: ProcessInfo.ThermalState) -> Double {
        switch state {
        case .nominal: return 34.0
        case .fair: return 39.0
        case .serious: return 43.0
        case .critical: return 46.5
        @unknown default: return 35.0
        }
    }

    private static func parseHostAndPort(from urlString: String) -> (host: String, port: Int)? {
        guard let url = URL(string: urlString),
              let host = url.host, !host.isEmpty,
              let port = url.port, port > 0
        else { return nil }
        return (host, port)
    }
}

// MARK: - HubControlClientDelegate

extension OmniCamViewModel: HubControlClientDelegate {
    public func hubClient(_ client: HubControlClient, didChangeState connected: Bool, statusText: String) {
        self.isHubConnected = connected
        if !connected {
            self.isMediaConnected = false
            self.streamTransport.disconnect()
        }
        if self.isStreaming {
            self.statusText = statusText
        }
    }

    public func hubClient(_ client: HubControlClient, didReceiveWelcome welcome: HubWelcomePayload) {
        self.assignedSlotId = welcome.assigned_slot_id
        self.tallyState = welcome.tally

        // Preserve this iPhone's local saved resolution/FPS/bitrate on initial connect so an older
        // PC Hub default profile never forces 4K onto an older phone. Sync our active spec back to PC Hub!
        self.currentStreamConfig = StreamConfigPayload(
            resolution: self.selectedResolution.rawValue,
            fps: self.selectedFps,
            codec: OmniCamProtocolConstants.defaultCodec,
            bitrateMbps: self.selectedBitrateMbps,
            transport: welcome.initial_config.stream.transport,
            keyframeIntervalSec: OmniCamProtocolConstants.defaultGopSec
        )

        self.setStandbyMode(welcome.initial_config.power.standby_sleep)
        self.setStealthMode(welcome.initial_config.power.stealth_black_screen)

        if !self.standbyActive {
            // Connect directly to `tcp://<hub_ip>:910{assigned_slot_id}` using OMNI-RAW 17-byte header!
            // Prefer the user-entered serverIP with the assigned slot port so multi-NIC PCs always route cleanly.
            let targetHost = self.serverIP.trimmingCharacters(in: .whitespacesAndNewlines)
            let slotPort = OmniCamProtocolConstants.tcpIngestBasePort + welcome.assigned_slot_id
            if !targetHost.isEmpty {
                self.streamTransport.connect(host: targetHost, port: slotPort)
            } else {
                self.connectMediaSocketForCurrentSlot(explicitTcpUrl: welcome.ingest.lan_tcp_url)
            }
            self.syncLocalCameraStateToHub()
        }
    }

    public func hubClient(_ client: HubControlClient, didReceiveTally tally: TallyStatePayload) {
        self.tallyState = tally
    }

    public func hubClient(_ client: HubControlClient, didReceiveCameraControl control: CameraControlPayload, messageId: String) {
        let nextOrientMode: OutputOrientationMode = (control.orientation == "portrait_9_16") ? .portrait : .landscape
        let orientChanged = (control.orientation != self.currentCameraControl.orientation)
        self.currentCameraControl = control
        self.awbLocked = control.locks.awb_lock
        self.afLocked = control.locks.af_lock
        self.manualFocusEnabled = (control.focus.mode == "manual")
        self.manualFocusDistance = Float(max(0.0, min(1.0, control.focus.distance)))
        self.isMirrored = control.flip_h
        if orientChanged {
            self.applyOrientationMode(nextOrientMode, syncToHub: false)
        }
        self.cameraManager.applyRemoteCameraControl(control)
        client.sendCommandAck(ackId: messageId, status: "ok")
    }

    public func hubClient(_ client: HubControlClient, didReceiveTapToFocus cmd: TapToFocusPayload, messageId: String) {
        let pt = CGPoint(x: cmd.x, y: cmd.y)
        self.focusReticlePoint = pt
        self.cameraManager.triggerTapToFocus(
            normalizedPoint: pt,
            meterExposure: cmd.meter_exposure,
            lockAfterFocus: cmd.lock_after_focus
        )
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { [weak self] in
            if self?.focusReticlePoint == pt {
                self?.focusReticlePoint = nil
            }
        }
        client.sendCommandAck(ackId: messageId, status: "ok")
    }

    public func hubClient(_ client: HubControlClient, didReceivePowerControl power: PowerControlPayload, messageId: String) {
        self.setStandbyMode(power.standby_sleep)
        self.setStealthMode(power.stealth_black_screen)
        client.sendCommandAck(ackId: messageId, status: "ok")
    }

    public func hubClient(_ client: HubControlClient, didReceiveStreamConfig config: StreamConfigPayload, messageId: String) {
        // Bidirectional sync: apply Resolution / FPS / Bitrate changed from PC Hub Web Dashboard live!
        let preset = VideoResolutionPreset.from(config.resolution)
        let targetFps = (config.fps >= 50) ? 60 : 30
        self.applyVideoSettings(
            resolution: preset,
            fps: targetFps,
            bitrateMbps: config.bitrate_mbps,
            syncToHub: false
        )
        client.sendCommandAck(ackId: messageId, status: "ok")
    }

    public func hubClient(_ client: HubControlClient, didReceiveTransportSwitch cmd: TransportSwitchPayload, messageId: String) {
        if !self.standbyActive && self.isStreaming {
            self.connectMediaSocketForCurrentSlot()
        }
        client.sendCommandAck(ackId: messageId, status: "ok")
    }

    public func hubClient(_ client: HubControlClient, didReceiveError code: String, message: String) {
        self.bannerMessage = "[\(code)] \(message)"
    }
}
