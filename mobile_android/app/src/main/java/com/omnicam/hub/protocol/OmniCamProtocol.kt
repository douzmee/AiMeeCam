package com.omnicam.hub.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/**
 * Canonical OmniCam Protocol v1.0 DTOs for Android (Kotlin).
 * Mirrors docs/protocol_spec.md and pc_hub/models.py identically.
 */
object OmniCamJson {
    val instance: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    inline fun <reified T> buildEnvelope(
        type: String,
        payload: T,
        slotId: Int? = null,
        id: String = UUID.randomUUID().toString(),
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val env = ProtocolEnvelope(
            version = PROTOCOL_VERSION,
            type = type,
            id = id,
            timestampMs = timestampMs,
            slotId = slotId,
            payload = payload
        )
        return instance.encodeToString(env)
    }

    fun parseRawEnvelope(rawJson: String): RawProtocolEnvelope {
        return instance.decodeFromString(rawJson)
    }

    inline fun <reified T> decodePayload(envelope: RawProtocolEnvelope): T {
        return instance.decodeFromJsonElement(envelope.payload)
    }

    inline fun <reified T> toJsonObject(value: T): JsonObject {
        return instance.encodeToJsonElement(value).jsonObject
    }
}

const val PROTOCOL_VERSION = "1.0"

object MessageTypes {
    const val DEVICE_HELLO = "device_hello"
    const val HUB_WELCOME = "hub_welcome"
    const val HEARTBEAT = "heartbeat"
    const val HEARTBEAT_ACK = "heartbeat_ack"
    const val STREAM_CONFIG = "stream_config"
    const val CAMERA_CONTROL = "camera_control"
    const val TAP_TO_FOCUS = "tap_to_focus"
    const val AUDIO_CONFIG = "audio_config"
    const val AUDIO_FALLBACK_EVENT = "audio_fallback_event"
    const val POWER_CONTROL = "power_control"
    const val TALLY_STATE = "tally_state"
    const val TELEMETRY = "telemetry"
    const val TRANSPORT_SWITCH = "transport_switch"
    const val CLIENT_SETTINGS_SYNC = "client_settings_sync"
    const val COMMAND_ACK = "command_ack"
    const val ERROR = "error"
}

object ErrorCodes {
    const val UNSUPPORTED_RESOLUTION = "UNSUPPORTED_RESOLUTION"
    const val UNSUPPORTED_CODEC = "UNSUPPORTED_CODEC"
    const val UNSUPPORTED_LENS = "UNSUPPORTED_LENS"
    const val MANUAL_CONTROL_UNSUPPORTED = "MANUAL_CONTROL_UNSUPPORTED"
    const val BT_AUDIO_FALLBACK = "BT_AUDIO_FALLBACK"
    const val HIGH_SPEED_AF_LOCKED = "HIGH_SPEED_AF_LOCKED"
    const val SLOT_FULL = "SLOT_FULL"
}

object AudioFallbackReasons {
    const val BT_DEVICE_NOT_CONNECTED = "bt_device_not_connected"
    const val BT_SCO_ROUTE_FAILED = "bt_sco_route_failed"
    const val BT_BLE_AUDIO_UNSUPPORTED = "bt_ble_audio_unsupported"
    const val BT_PERMISSION_DENIED = "bt_permission_denied"
    const val AUDIO_HARDWARE_BUSY = "audio_hardware_busy"
}

@Serializable
data class ProtocolEnvelope<T>(
    val version: String = PROTOCOL_VERSION,
    val type: String,
    val id: String = UUID.randomUUID().toString(),
    @SerialName("timestamp_ms")
    val timestampMs: Long = System.currentTimeMillis(),
    @SerialName("slot_id")
    val slotId: Int? = null,
    val payload: T
)

@Serializable
data class RawProtocolEnvelope(
    val version: String = PROTOCOL_VERSION,
    val type: String,
    val id: String = "",
    @SerialName("timestamp_ms")
    val timestampMs: Long = 0L,
    @SerialName("slot_id")
    val slotId: Int? = null,
    val payload: JsonObject = JsonObject(emptyMap())
)

@Serializable
data class DeviceCapabilities(
    val lenses: List<String> = listOf("1x"),
    val codecs: List<String> = listOf("h264", "hevc"),
    @SerialName("max_resolution")
    val maxResolution: String = "3840x2160",
    @SerialName("max_fps")
    val maxFps: Int = 120,
    @SerialName("supports_manual_exposure")
    val supportsManualExposure: Boolean = true,
    @SerialName("supports_manual_focus")
    val supportsManualFocus: Boolean = true,
    @SerialName("supports_manual_wb")
    val supportsManualWb: Boolean = true,
    @SerialName("supports_eis")
    val supportsEis: Boolean = true,
    @SerialName("supports_bt_hfp_mic")
    val supportsBtHfpMic: Boolean = true,
    @SerialName("supports_bt_ble_audio")
    val supportsBtBleAudio: Boolean = false,
    @SerialName("connected_bt_device")
    val connectedBtDevice: String? = null,
    @SerialName("min_zoom_ratio")
    val minZoomRatio: Double = 1.0,
    @SerialName("max_zoom_ratio")
    val maxZoomRatio: Double = 5.0
)

@Serializable
data class DeviceHelloPayload(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("device_name")
    val deviceName: String,
    val platform: String = "android",
    @SerialName("os_version")
    val osVersion: String,
    @SerialName("app_version")
    val appVersion: String = "1.0.0",
    @SerialName("connection_type")
    val connectionType: String, // "usb" | "wifi"
    @SerialName("preferred_slot_id")
    val preferredSlotId: Int? = null,
    @SerialName("lan_ip")
    val lanIp: String? = null,
    val capabilities: DeviceCapabilities = DeviceCapabilities()
)

@Serializable
data class IngestUrls(
    @SerialName("srt_url")
    val srtUrl: String = "",
    @SerialName("tcp_url")
    val tcpUrl: String = "",
    @SerialName("lan_tcp_url")
    val lanTcpUrl: String = ""
)

@Serializable
data class InitialConfig(
    val stream: StreamConfigPayload = StreamConfigPayload(),
    val camera: CameraControlPayload = CameraControlPayload(),
    val audio: AudioConfigPayload = AudioConfigPayload(),
    val power: PowerControlPayload = PowerControlPayload()
)

@Serializable
data class HubWelcomePayload(
    @SerialName("hub_id")
    val hubId: String = "omnicam-hub",
    @SerialName("hub_lan_ips")
    val hubLanIps: List<String> = emptyList(),
    @SerialName("assigned_slot_id")
    val assignedSlotId: Int = 1,
    val ingest: IngestUrls = IngestUrls(),
    @SerialName("initial_config")
    val initialConfig: InitialConfig = InitialConfig(),
    val tally: TallyStatePayload = TallyStatePayload()
)

@Serializable
data class HeartbeatPayload(
    @SerialName("client_time_ms")
    val clientTimeMs: Long = System.currentTimeMillis()
)

@Serializable
data class HeartbeatAckPayload(
    @SerialName("client_time_ms")
    val clientTimeMs: Long = 0L,
    @SerialName("server_time_ms")
    val serverTimeMs: Long = 0L
)

@Serializable
data class StreamConfigPayload(
    val resolution: String = "1920x1080",
    val fps: Int = 120,
    val codec: String = "h264", // "h264" | "hevc"
    @SerialName("bitrate_mbps")
    val bitrateMbps: Double = 20.0,
    val transport: String = "srt", // "srt" | "tcp"
    @SerialName("keyframe_interval_sec")
    val keyframeIntervalSec: Int = 1
) {
    fun parsedSize(): Pair<Int, Int> {
        val parts = resolution.lowercase().split("x")
        if (parts.size == 2) {
            val w = parts[0].toIntOrNull()
            val h = parts[1].toIntOrNull()
            if (w != null && h != null && w >= 320 && h >= 240) {
                return w to h
            }
        }
        return 1920 to 1080
    }
}

@Serializable
data class ExposureControl(
    val mode: String = "auto", // "auto" | "manual"
    val iso: Int = 400,
    @SerialName("shutter_us")
    val shutterUs: Int = 8333,
    val ev: Double = 0.0
)

@Serializable
data class FocusControl(
    val mode: String = "auto", // "auto" | "manual"
    val distance: Double = 0.5 // 0.0 (macro) .. 1.0 (infinity)
)

@Serializable
data class WhiteBalanceControl(
    val mode: String = "auto", // "auto" | "manual"
    val kelvin: Int = 5600,
    val tint: Int = 0
)

@Serializable
data class CameraLocks(
    @SerialName("ae_lock")
    val aeLock: Boolean = false,
    @SerialName("awb_lock")
    val awbLock: Boolean = false,
    @SerialName("af_lock")
    val afLock: Boolean = false
)

@Serializable
data class CameraControlPayload(
    val lens: String = "1x",
    val facing: String = "back",
    @SerialName("zoom_ratio")
    val zoomRatio: Double = 1.0,
    val exposure: ExposureControl = ExposureControl(),
    val focus: FocusControl = FocusControl(),
    @SerialName("white_balance")
    val whiteBalance: WhiteBalanceControl = WhiteBalanceControl(),
    val locks: CameraLocks = CameraLocks(),
    val eis: String = "standard", // "off" | "standard" | "cinematic"
    val orientation: String = "landscape_16_9", // "landscape_16_9" | "portrait_9_16"
    val rotate: Int = 0, // 0, 90, 180, 270
    @SerialName("flip_h")
    val flipH: Boolean = false,
    @SerialName("flip_v")
    val flipV: Boolean = false
)

@Serializable
data class TapToFocusPayload(
    val x: Double,
    val y: Double,
    @SerialName("meter_exposure")
    val meterExposure: Boolean = true,
    @SerialName("lock_after_focus")
    val lockAfterFocus: Boolean = false
)

@Serializable
data class AudioConfigPayload(
    val input: String = "builtin_mic", // "builtin_mic" | "bluetooth_mic" | "disabled"
    val muted: Boolean = false,
    @SerialName("sample_rate")
    val sampleRate: Int = 48000,
    val channels: Int = 1,
    @SerialName("bitrate_kbps")
    val bitrateKbps: Int = 128,
    @SerialName("fallback_policy")
    val fallbackPolicy: String = "builtin_mic" // "builtin_mic" | "disabled"
)

@Serializable
data class AudioFallbackEventPayload(
    @SerialName("requested_input")
    val requestedInput: String,
    @SerialName("active_input")
    val activeInput: String,
    @SerialName("reason_code")
    val reasonCode: String,
    val message: String
)

@Serializable
data class PowerControlPayload(
    @SerialName("stealth_black_screen")
    val stealthBlackScreen: Boolean = false,
    @SerialName("standby_sleep")
    val standbySleep: Boolean = false
)

@Serializable
data class TallyStatePayload(
    val state: String = "idle", // "program" | "preview" | "idle"
    @SerialName("program_slot")
    val programSlot: Int = 1,
    @SerialName("preview_slot")
    val previewSlot: Int = 2,
    @SerialName("border_hex")
    val borderHex: String = "#000000"
)

@Serializable
data class TransportSwitchPayload(
    @SerialName("target_transport")
    val targetTransport: String, // "usb" | "wifi"
    @SerialName("ingest_url")
    val ingestUrl: String = ""
)

@Serializable
data class TelemetryPayload(
    @SerialName("battery_pct")
    val batteryPct: Int,
    val charging: Boolean,
    @SerialName("thermal_c")
    val thermalC: Double,
    @SerialName("connection_type")
    val connectionType: String, // "usb" | "wifi"
    @SerialName("active_audio_source")
    val activeAudioSource: String, // "builtin_mic" | "bluetooth_mic" | "disabled"
    @SerialName("audio_muted")
    val audioMuted: Boolean,
    @SerialName("audio_level_db")
    val audioLevelDb: Double,
    @SerialName("actual_fps")
    val actualFps: Double,
    @SerialName("actual_bitrate_mbps")
    val actualBitrateMbps: Double,
    @SerialName("latency_ms")
    val latencyMs: Int,
    @SerialName("dropped_frames")
    val droppedFrames: Int = 0,
    @SerialName("stealth_active")
    val stealthActive: Boolean = false,
    @SerialName("standby_active")
    val standbyActive: Boolean = false,
    @SerialName("wifi_rssi_dbm")
    val wifiRssiDbm: Int? = null,
    // Additive backwards-compatible Pro Focus status fields (Phase 2)
    @SerialName("focus_mode")
    val focusMode: String = "continuous_video",
    @SerialName("af_state")
    val afState: String = "inactive",
    @SerialName("high_speed_af_locked")
    val highSpeedAfLocked: Boolean = false,
    @SerialName("focus_distance")
    val focusDistance: Double = 0.5
)

@Serializable
data class ClientSettingsSyncPayload(
    val stream: StreamConfigPayload,
    val camera: CameraControlPayload
)

@Serializable
data class CommandAckPayload(
    @SerialName("ack_id")
    val ackId: String,
    val status: String = "ok",
    val applied: JsonObject? = null
)

@Serializable
data class ErrorPayload(
    @SerialName("ref_id")
    val refId: String? = null,
    val code: String,
    val message: String
)
