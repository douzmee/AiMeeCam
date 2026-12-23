import Foundation

// MARK: - Canonical OmniCam Protocol v1.0 & OMNI-RAW Framing (iOS Swift)
// Matches pc_hub/models.py, pc_hub/stream_manager.py, and mobile_android/.../OmniCamProtocol.kt 100%.

public enum OmniCamProtocolConstants {
    public static let protocolVersion = "1.0"
    public static let defaultControlPort: Int = 8765
    public static let tcpIngestBasePort: Int = 9100 // CAM 1..4 -> TCP 9101..9104
    public static let mdnsServiceType = "_omnicam._tcp"
    public static let appVersion = "1.4.0"

    // Safe universal defaults (720p @ 30fps, 8 Mbps CBR H.264) for maximum compatibility across all devices.
    // Users can freely switch up to 1080p/1440p/4K and 60fps from either the phone or PC Hub Web Dashboard.
    public static let defaultWidth: Int32 = 1280
    public static let defaultHeight: Int32 = 720
    public static let defaultResolution: String = "1280x720"
    public static let defaultFps: Int = 30
    public static let defaultBitrateBps: Int = 8_000_000
    public static let defaultBitrateMbps: Double = 8.0
    public static let defaultGopSec: Int = 1
    public static let defaultCodec: String = "h264"
}

public enum VideoResolutionPreset: String, CaseIterable, Identifiable {
    case p720  = "1280x720"
    case p1080 = "1920x1080"
    case p1440 = "2560x1440"
    case p4k   = "3840x2160"

    public var id: String { rawValue }

    public var shortLabel: String {
        switch self {
        case .p720: return "720p"
        case .p1080: return "1080p"
        case .p1440: return "1440p"
        case .p4k: return "4K"
        }
    }

    public var displayName: String {
        switch self {
        case .p720: return "720p (1280×720)"
        case .p1080: return "1080p (1920×1080)"
        case .p1440: return "1440p (2560×1440)"
        case .p4k: return "4K (3840×2160)"
        }
    }

    public var dimensions: (width: Int32, height: Int32) {
        switch self {
        case .p720: return (1280, 720)
        case .p1080: return (1920, 1080)
        case .p1440: return (2560, 1440)
        case .p4k: return (3840, 2160)
        }
    }

    public static func from(_ resolution: String) -> VideoResolutionPreset {
        return VideoResolutionPreset(rawValue: resolution.lowercased()) ?? .p720
    }
}

public enum OutputOrientationMode: String, CaseIterable, Identifiable {
    case auto      = "auto"
    case landscape = "landscape_16_9"
    case portrait  = "portrait_9_16"

    public var id: String { rawValue }

    public var shortLabel: String {
        switch self {
        case .auto: return "Auto"
        case .landscape: return "16:9"
        case .portrait: return "9:16"
        }
    }

    public static func from(_ raw: String) -> OutputOrientationMode {
        return OutputOrientationMode(rawValue: raw.lowercased()) ?? .landscape
    }
}

public enum OmniMessageTypes {
    public static let deviceHello = "device_hello"
    public static let hubWelcome = "hub_welcome"
    public static let heartbeat = "heartbeat"
    public static let heartbeatAck = "heartbeat_ack"
    public static let streamConfig = "stream_config"
    public static let cameraControl = "camera_control"
    public static let tapToFocus = "tap_to_focus"
    public static let audioConfig = "audio_config"
    public static let audioFallbackEvent = "audio_fallback_event"
    public static let powerControl = "power_control"
    public static let tallyState = "tally_state"
    public static let telemetry = "telemetry"
    public static let transportSwitch = "transport_switch"
    public static let clientSettingsSync = "client_settings_sync"
    public static let commandAck = "command_ack"
    public static let error = "error"
}

public enum OmniErrorCodes {
    public static let unsupportedResolution = "UNSUPPORTED_RESOLUTION"
    public static let unsupportedCodec = "UNSUPPORTED_CODEC"
    public static let unsupportedLens = "UNSUPPORTED_LENS"
    public static let manualControlUnsupported = "MANUAL_CONTROL_UNSUPPORTED"
    public static let btAudioFallback = "BT_AUDIO_FALLBACK"
    public static let slotFull = "SLOT_FULL"
}

// MARK: - OMNI-RAW 17-Byte Header Framing (Matches pc_hub/stream_manager.py "!4sBIq")

public struct OmniRawFlags: OptionSet, Sendable {
    public let rawValue: UInt8
    public init(rawValue: UInt8) { self.rawValue = rawValue }

    public static let keyframe = OmniRawFlags(rawValue: 0x01)
    public static let config   = OmniRawFlags(rawValue: 0x02)
    public static let hevc     = OmniRawFlags(rawValue: 0x04)
}

public enum OmniRawPacketBuilder {
    public static let headerSize = 17
    private static let magicBytes: [UInt8] = [0x4F, 0x4D, 0x4E, 0x49] // "OMNI"

    /// Wraps raw Annex-B H.264/HEVC NAL bytes in the exact 17-byte OMNI-RAW header:
    /// `magic(4)="OMNI" | flags(1) | payload_len(4, uint32 BE) | pts_us(8, int64 BE) | payload`
    public static func buildPacket(
        payload: Data,
        ptsUs: Int64,
        flags: OmniRawFlags
    ) -> Data {
        var packet = Data(capacity: headerSize + payload.count)
        packet.append(contentsOf: magicBytes)
        packet.append(flags.rawValue)

        var lenBE = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &lenBE) { packet.append(contentsOf: $0) }

        var ptsBE = ptsUs.bigEndian
        withUnsafeBytes(of: &ptsBE) { packet.append(contentsOf: $0) }

        packet.append(payload)
        return packet
    }
}

// MARK: - WebSocket JSON Protocol Envelopes

public struct ProtocolEnvelope<T: Codable>: Codable {
    public let version: String
    public let type: String
    public let id: String
    public let timestamp_ms: Int64
    public let slot_id: Int?
    public let payload: T

    public init(
        type: String,
        payload: T,
        slotId: Int? = nil,
        id: String = UUID().uuidString,
        timestampMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.version = OmniCamProtocolConstants.protocolVersion
        self.type = type
        self.id = id
        self.timestamp_ms = timestampMs
        self.slot_id = slotId
        self.payload = payload
    }
}

/// Lightweight envelope header parser to inspect `type`, `id`, and `slot_id` before decoding typed payload.
public struct ProtocolEnvelopeHeader: Decodable {
    public let version: String?
    public let type: String
    public let id: String?
    public let timestamp_ms: Int64?
    public let slot_id: Int?
}

// MARK: - Handshake & Discovery Payloads

public struct DeviceCapabilities: Codable {
    public let lenses: [String]
    public let codecs: [String]
    public let max_resolution: String
    public let max_fps: Int
    public let supports_manual_exposure: Bool
    public let supports_manual_focus: Bool
    public let supports_manual_wb: Bool
    public let supports_eis: Bool
    public let supports_bt_hfp_mic: Bool
    public let supports_bt_ble_audio: Bool
    public let connected_bt_device: String?
    public let min_zoom_ratio: Double
    public let max_zoom_ratio: Double

    public init(
        lenses: [String] = ["1x"],
        codecs: [String] = ["h264"],
        maxResolution: String = "1920x1080",
        maxFps: Int = 60,
        supportsManualExposure: Bool = true,
        supportsManualFocus: Bool = true,
        supportsManualWb: Bool = true,
        supportsEis: Bool = true,
        supportsBtHfpMic: Bool = false,
        supportsBtBleAudio: Bool = false,
        connectedBtDevice: String? = nil,
        minZoomRatio: Double = 0.5,
        maxZoomRatio: Double = 5.0
    ) {
        self.lenses = lenses
        self.codecs = codecs
        self.max_resolution = maxResolution
        self.max_fps = maxFps
        self.supports_manual_exposure = supportsManualExposure
        self.supports_manual_focus = supportsManualFocus
        self.supports_manual_wb = supportsManualWb
        self.supports_eis = supportsEis
        self.supports_bt_hfp_mic = supportsBtHfpMic
        self.supports_bt_ble_audio = supportsBtBleAudio
        self.connected_bt_device = connectedBtDevice
        self.min_zoom_ratio = minZoomRatio
        self.max_zoom_ratio = maxZoomRatio
    }
}

public struct DeviceHelloPayload: Codable {
    public let device_id: String
    public let device_name: String
    public let platform: String // "ios"
    public let os_version: String
    public let app_version: String
    public let connection_type: String // "usb" | "wifi"
    public let preferred_slot_id: Int?
    public let lan_ip: String?
    public let capabilities: DeviceCapabilities

    public init(
        deviceId: String,
        deviceName: String,
        platform: String = "ios",
        osVersion: String,
        appVersion: String = OmniCamProtocolConstants.appVersion,
        connectionType: String = "wifi",
        preferredSlotId: Int? = nil,
        lanIp: String? = nil,
        capabilities: DeviceCapabilities
    ) {
        self.device_id = deviceId
        self.device_name = deviceName
        self.platform = platform
        self.os_version = osVersion
        self.app_version = appVersion
        self.connection_type = connectionType
        self.preferred_slot_id = preferredSlotId
        self.lan_ip = lanIp
        self.capabilities = capabilities
    }
}

public struct IngestUrls: Codable {
    public let srt_url: String
    public let tcp_url: String
    public let lan_tcp_url: String

    public init(srtUrl: String = "", tcpUrl: String = "", lanTcpUrl: String = "") {
        self.srt_url = srtUrl
        self.tcp_url = tcpUrl
        self.lan_tcp_url = lanTcpUrl
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.srt_url = try c.decodeIfPresent(String.self, forKey: .srt_url) ?? ""
        self.tcp_url = try c.decodeIfPresent(String.self, forKey: .tcp_url) ?? ""
        self.lan_tcp_url = try c.decodeIfPresent(String.self, forKey: .lan_tcp_url) ?? ""
    }
}

public struct InitialConfigPayload: Codable {
    public let stream: StreamConfigPayload
    public let camera: CameraControlPayload
    public let audio: AudioConfigPayload
    public let power: PowerControlPayload

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.stream = try c.decodeIfPresent(StreamConfigPayload.self, forKey: .stream) ?? StreamConfigPayload()
        self.camera = try c.decodeIfPresent(CameraControlPayload.self, forKey: .camera) ?? CameraControlPayload()
        self.audio = try c.decodeIfPresent(AudioConfigPayload.self, forKey: .audio) ?? AudioConfigPayload()
        self.power = try c.decodeIfPresent(PowerControlPayload.self, forKey: .power) ?? PowerControlPayload()
    }
}

public struct HubWelcomePayload: Codable {
    public let hub_id: String
    public let hub_lan_ips: [String]
    public let assigned_slot_id: Int
    public let ingest: IngestUrls
    public let initial_config: InitialConfigPayload
    public let tally: TallyStatePayload

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.hub_id = try c.decodeIfPresent(String.self, forKey: .hub_id) ?? "omnicam-hub"
        self.hub_lan_ips = try c.decodeIfPresent([String].self, forKey: .hub_lan_ips) ?? []
        self.assigned_slot_id = try c.decodeIfPresent(Int.self, forKey: .assigned_slot_id) ?? 1
        self.ingest = try c.decodeIfPresent(IngestUrls.self, forKey: .ingest) ?? IngestUrls()
        self.initial_config = try c.decode(InitialConfigPayload.self, forKey: .initial_config)
        self.tally = try c.decodeIfPresent(TallyStatePayload.self, forKey: .tally) ?? TallyStatePayload()
    }
}

// MARK: - Heartbeat Payloads

public struct HeartbeatPayload: Codable {
    public let client_time_ms: Int64

    public init(clientTimeMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) {
        self.client_time_ms = clientTimeMs
    }
}

public struct HeartbeatAckPayload: Codable {
    public let client_time_ms: Int64
    public let server_time_ms: Int64

    public init(clientTimeMs: Int64, serverTimeMs: Int64) {
        self.client_time_ms = clientTimeMs
        self.server_time_ms = serverTimeMs
    }
}

// MARK: - Stream & Camera Control Payloads

public struct StreamConfigPayload: Codable {
    public var resolution: String
    public var fps: Int
    public var codec: String // "h264" | "hevc"
    public var bitrate_mbps: Double
    public var transport: String // "srt" | "tcp"
    public var keyframe_interval_sec: Int

    public init(
        resolution: String = OmniCamProtocolConstants.defaultResolution,
        fps: Int = OmniCamProtocolConstants.defaultFps,
        codec: String = OmniCamProtocolConstants.defaultCodec,
        bitrateMbps: Double = OmniCamProtocolConstants.defaultBitrateMbps,
        transport: String = "tcp",
        keyframeIntervalSec: Int = OmniCamProtocolConstants.defaultGopSec
    ) {
        self.resolution = resolution
        self.fps = fps
        self.codec = codec
        self.bitrate_mbps = bitrateMbps
        self.transport = transport
        self.keyframe_interval_sec = keyframeIntervalSec
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.resolution = try c.decodeIfPresent(String.self, forKey: .resolution) ?? OmniCamProtocolConstants.defaultResolution
        self.fps = try c.decodeIfPresent(Int.self, forKey: .fps) ?? OmniCamProtocolConstants.defaultFps
        self.codec = try c.decodeIfPresent(String.self, forKey: .codec) ?? OmniCamProtocolConstants.defaultCodec
        self.bitrate_mbps = try c.decodeIfPresent(Double.self, forKey: .bitrate_mbps) ?? OmniCamProtocolConstants.defaultBitrateMbps
        self.transport = try c.decodeIfPresent(String.self, forKey: .transport) ?? "tcp"
        self.keyframe_interval_sec = try c.decodeIfPresent(Int.self, forKey: .keyframe_interval_sec) ?? OmniCamProtocolConstants.defaultGopSec
    }

    public func parsedSize() -> (width: Int32, height: Int32) {
        let parts = resolution.lowercased().split(separator: "x")
        if parts.count == 2,
           let w = Int32(parts[0]), let h = Int32(parts[1]),
           w >= 320, h >= 240
        {
            return (w, h)
        }
        return (OmniCamProtocolConstants.defaultWidth, OmniCamProtocolConstants.defaultHeight)
    }
}

public struct ExposureControl: Codable {
    public var mode: String // "auto" | "manual"
    public var iso: Int
    public var shutter_us: Int
    public var ev: Double

    public init(mode: String = "auto", iso: Int = 400, shutterUs: Int = 8333, ev: Double = 0.0) {
        self.mode = mode
        self.iso = iso
        self.shutter_us = shutterUs
        self.ev = ev
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.mode = try c.decodeIfPresent(String.self, forKey: .mode) ?? "auto"
        self.iso = try c.decodeIfPresent(Int.self, forKey: .iso) ?? 400
        self.shutter_us = try c.decodeIfPresent(Int.self, forKey: .shutter_us) ?? 8333
        self.ev = try c.decodeIfPresent(Double.self, forKey: .ev) ?? 0.0
    }
}

public struct FocusControl: Codable {
    public var mode: String // "auto" | "manual"
    public var distance: Double

    public init(mode: String = "auto", distance: Double = 0.5) {
        self.mode = mode
        self.distance = distance
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.mode = try c.decodeIfPresent(String.self, forKey: .mode) ?? "auto"
        self.distance = try c.decodeIfPresent(Double.self, forKey: .distance) ?? 0.5
    }
}

public struct WhiteBalanceControl: Codable {
    public var mode: String // "auto" | "manual"
    public var kelvin: Int
    public var tint: Int

    public init(mode: String = "auto", kelvin: Int = 5600, tint: Int = 0) {
        self.mode = mode
        self.kelvin = kelvin
        self.tint = tint
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.mode = try c.decodeIfPresent(String.self, forKey: .mode) ?? "auto"
        self.kelvin = try c.decodeIfPresent(Int.self, forKey: .kelvin) ?? 5600
        self.tint = try c.decodeIfPresent(Int.self, forKey: .tint) ?? 0
    }
}

public struct CameraLocks: Codable {
    public var ae_lock: Bool
    public var awb_lock: Bool
    public var af_lock: Bool

    public init(aeLock: Bool = false, awbLock: Bool = false, afLock: Bool = false) {
        self.ae_lock = aeLock
        self.awb_lock = awbLock
        self.af_lock = afLock
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.ae_lock = try c.decodeIfPresent(Bool.self, forKey: .ae_lock) ?? false
        self.awb_lock = try c.decodeIfPresent(Bool.self, forKey: .awb_lock) ?? false
        self.af_lock = try c.decodeIfPresent(Bool.self, forKey: .af_lock) ?? false
    }
}

public struct CameraControlPayload: Codable {
    public var lens: String
    public var facing: String
    public var zoom_ratio: Double
    public var exposure: ExposureControl
    public var focus: FocusControl
    public var white_balance: WhiteBalanceControl
    public var locks: CameraLocks
    public var eis: String // "off" | "standard" | "cinematic"
    public var orientation: String // "landscape_16_9" | "portrait_9_16"
    public var rotate: Int
    public var flip_h: Bool
    public var flip_v: Bool

    public init(
        lens: String = "1x",
        facing: String = "back",
        zoomRatio: Double = 1.0,
        exposure: ExposureControl = ExposureControl(),
        focus: FocusControl = FocusControl(),
        whiteBalance: WhiteBalanceControl = WhiteBalanceControl(),
        locks: CameraLocks = CameraLocks(),
        eis: String = "standard",
        orientation: String = "landscape_16_9",
        rotate: Int = 0,
        flipH: Bool = false,
        flipV: Bool = false
    ) {
        self.lens = lens
        self.facing = facing
        self.zoom_ratio = zoomRatio
        self.exposure = exposure
        self.focus = focus
        self.white_balance = whiteBalance
        self.locks = locks
        self.eis = eis
        self.orientation = orientation
        self.rotate = rotate
        self.flip_h = flipH
        self.flip_v = flipV
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.lens = try c.decodeIfPresent(String.self, forKey: .lens) ?? "1x"
        self.facing = try c.decodeIfPresent(String.self, forKey: .facing) ?? "back"
        self.zoom_ratio = try c.decodeIfPresent(Double.self, forKey: .zoom_ratio) ?? 1.0
        self.exposure = try c.decodeIfPresent(ExposureControl.self, forKey: .exposure) ?? ExposureControl()
        self.focus = try c.decodeIfPresent(FocusControl.self, forKey: .focus) ?? FocusControl()
        self.white_balance = try c.decodeIfPresent(WhiteBalanceControl.self, forKey: .white_balance) ?? WhiteBalanceControl()
        self.locks = try c.decodeIfPresent(CameraLocks.self, forKey: .locks) ?? CameraLocks()
        self.eis = try c.decodeIfPresent(String.self, forKey: .eis) ?? "standard"
        self.orientation = try c.decodeIfPresent(String.self, forKey: .orientation) ?? "landscape_16_9"
        self.rotate = try c.decodeIfPresent(Int.self, forKey: .rotate) ?? 0
        self.flip_h = try c.decodeIfPresent(Bool.self, forKey: .flip_h) ?? false
        self.flip_v = try c.decodeIfPresent(Bool.self, forKey: .flip_v) ?? false
    }
}

public struct TapToFocusPayload: Codable {
    public let x: Double
    public let y: Double
    public let meter_exposure: Bool
    public let lock_after_focus: Bool

    public init(x: Double, y: Double, meterExposure: Bool = true, lockAfterFocus: Bool = false) {
        self.x = x
        self.y = y
        self.meter_exposure = meterExposure
        self.lock_after_focus = lockAfterFocus
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.x = try c.decodeIfPresent(Double.self, forKey: .x) ?? 0.5
        self.y = try c.decodeIfPresent(Double.self, forKey: .y) ?? 0.5
        self.meter_exposure = try c.decodeIfPresent(Bool.self, forKey: .meter_exposure) ?? true
        self.lock_after_focus = try c.decodeIfPresent(Bool.self, forKey: .lock_after_focus) ?? false
    }
}

public struct AudioConfigPayload: Codable {
    public let input: String // "builtin_mic" | "bluetooth_mic" | "disabled"
    public let muted: Bool
    public let sample_rate: Int
    public let channels: Int
    public let bitrate_kbps: Int
    public let fallback_policy: String // "builtin_mic" | "disabled"

    public init(
        input: String = "disabled",
        muted: Bool = true,
        sampleRate: Int = 48000,
        channels: Int = 1,
        bitrateKbps: Int = 128,
        fallbackPolicy: String = "disabled"
    ) {
        self.input = input
        self.muted = muted
        self.sample_rate = sampleRate
        self.channels = channels
        self.bitrate_kbps = bitrateKbps
        self.fallback_policy = fallbackPolicy
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.input = try c.decodeIfPresent(String.self, forKey: .input) ?? "disabled"
        self.muted = try c.decodeIfPresent(Bool.self, forKey: .muted) ?? true
        self.sample_rate = try c.decodeIfPresent(Int.self, forKey: .sample_rate) ?? 48000
        self.channels = try c.decodeIfPresent(Int.self, forKey: .channels) ?? 1
        self.bitrate_kbps = try c.decodeIfPresent(Int.self, forKey: .bitrate_kbps) ?? 128
        self.fallback_policy = try c.decodeIfPresent(String.self, forKey: .fallback_policy) ?? "disabled"
    }
}

public struct PowerControlPayload: Codable {
    public var stealth_black_screen: Bool
    public var standby_sleep: Bool

    public init(stealthBlackScreen: Bool = false, standbySleep: Bool = false) {
        self.stealth_black_screen = stealthBlackScreen
        self.standby_sleep = standbySleep
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.stealth_black_screen = try c.decodeIfPresent(Bool.self, forKey: .stealth_black_screen) ?? false
        self.standby_sleep = try c.decodeIfPresent(Bool.self, forKey: .standby_sleep) ?? false
    }
}

public struct TallyStatePayload: Codable, Equatable {
    public let state: String // "program" | "preview" | "idle"
    public let program_slot: Int
    public let preview_slot: Int
    public let border_hex: String

    public init(state: String = "idle", programSlot: Int = 1, previewSlot: Int = 2, borderHex: String = "#000000") {
        self.state = state
        self.program_slot = programSlot
        self.preview_slot = previewSlot
        self.border_hex = borderHex
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let decodedState = try c.decodeIfPresent(String.self, forKey: .state) ?? "idle"
        self.state = decodedState
        self.program_slot = try c.decodeIfPresent(Int.self, forKey: .program_slot) ?? 1
        self.preview_slot = try c.decodeIfPresent(Int.self, forKey: .preview_slot) ?? 2
        if let hex = try c.decodeIfPresent(String.self, forKey: .border_hex) {
            self.border_hex = hex
        } else {
            switch decodedState {
            case "program": self.border_hex = "#EF4444"
            case "preview": self.border_hex = "#22C55E"
            default: self.border_hex = "#000000"
            }
        }
    }
}

public struct TransportSwitchPayload: Codable {
    public let target_transport: String
    public let ingest_url: String

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.target_transport = try c.decodeIfPresent(String.self, forKey: .target_transport) ?? "wifi"
        self.ingest_url = try c.decodeIfPresent(String.self, forKey: .ingest_url) ?? ""
    }
}

public struct TelemetryPayload: Codable {
    public let battery_pct: Int
    public let charging: Bool
    public let thermal_c: Double
    public let connection_type: String // "usb" | "wifi"
    public let active_audio_source: String // "builtin_mic" | "bluetooth_mic" | "disabled"
    public let audio_muted: Bool
    public let audio_level_db: Double
    public let actual_fps: Double
    public let actual_bitrate_mbps: Double
    public let latency_ms: Int
    public let dropped_frames: Int
    public let stealth_active: Bool
    public let standby_active: Bool
    public let wifi_rssi_dbm: Int?
    public let focus_mode: String
    public let af_state: String
    public let high_speed_af_locked: Bool
    public let focus_distance: Double
}

public struct ClientSettingsSyncPayload: Codable {
    public let stream: StreamConfigPayload
    public let camera: CameraControlPayload
}

public struct CommandAckPayload: Codable {
    public let ack_id: String
    public let status: String

    public init(ackId: String, status: String = "ok") {
        self.ack_id = ackId
        self.status = status
    }
}

public struct ErrorPayload: Codable {
    public let ref_id: String?
    public let code: String
    public let message: String

    public init(refId: String? = nil, code: String, message: String) {
        self.ref_id = refId
        self.code = code
        self.message = message
    }
}
