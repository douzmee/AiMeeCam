"""Pydantic v2 data models for OmniCam Hub state, protocol payloads, and JSON profiles."""

from __future__ import annotations

import time
from typing import Any, Dict, List, Literal, Optional
from pydantic import BaseModel, Field


# --- Stream & Camera Configuration Models ---

ResolutionLiteral = Literal["3840x2160", "2560x1440", "1920x1080", "1280x720"]
CodecLiteral = Literal["h264", "hevc"]
TransportLiteral = Literal["srt", "tcp"]
TransportPreferenceLiteral = Literal["auto", "usb", "wifi"]
LensLiteral = Literal["0.5x", "1x", "2x", "3x", "5x"]
FacingLiteral = Literal["back", "front"]
ModeLiteral = Literal["auto", "manual"]
EisLiteral = Literal["off", "standard", "cinematic"]
OrientationLiteral = Literal["landscape_16_9", "portrait_9_16"]
RotateLiteral = Literal[0, 90, 180, 270]
AudioInputLiteral = Literal["builtin_mic", "bluetooth_mic", "disabled"]
FallbackPolicyLiteral = Literal["builtin_mic", "disabled"]
TallyLiteral = Literal["program", "preview", "idle"]
PlatformLiteral = Literal["android", "ios", "simulator", "unknown"]
ConnectionTypeLiteral = Literal["usb", "wifi", "offline"]


class StreamConfig(BaseModel):
    resolution: ResolutionLiteral = "1920x1080"
    fps: int = Field(default=120, ge=15, le=120)
    codec: CodecLiteral = "h264"
    bitrate_mbps: float = Field(default=20.0, ge=5.0, le=50.0)
    transport: TransportLiteral = "srt"
    keyframe_interval_sec: int = Field(default=1, ge=1, le=5)


class ExposureConfig(BaseModel):
    mode: ModeLiteral = "auto"
    iso: int = Field(default=400, ge=50, le=6400)
    shutter_us: int = Field(default=8333, ge=100, le=100000)
    ev: float = Field(default=0.0, ge=-3.0, le=3.0)


class FocusConfig(BaseModel):
    mode: ModeLiteral = "auto"
    distance: float = Field(default=0.5, ge=0.0, le=1.0)


class WhiteBalanceConfig(BaseModel):
    mode: ModeLiteral = "auto"
    kelvin: int = Field(default=5600, ge=2500, le=8500)
    tint: int = Field(default=0, ge=-50, le=50)


class CameraLocksConfig(BaseModel):
    ae_lock: bool = False
    awb_lock: bool = False
    af_lock: bool = False


class CameraControlConfig(BaseModel):
    lens: LensLiteral = "1x"
    facing: FacingLiteral = "back"
    zoom_ratio: float = Field(default=1.0, ge=0.5, le=20.0)
    exposure: ExposureConfig = Field(default_factory=ExposureConfig)
    focus: FocusConfig = Field(default_factory=FocusConfig)
    white_balance: WhiteBalanceConfig = Field(default_factory=WhiteBalanceConfig)
    locks: CameraLocksConfig = Field(default_factory=CameraLocksConfig)
    eis: EisLiteral = "standard"
    orientation: OrientationLiteral = "landscape_16_9"
    rotate: RotateLiteral = 0
    flip_h: bool = False
    flip_v: bool = False


class ColorAdjustments(BaseModel):
    brightness: float = Field(default=1.0, ge=0.5, le=1.5)
    contrast: float = Field(default=1.0, ge=0.5, le=1.5)
    saturation: float = Field(default=1.0, ge=0.0, le=2.0)
    gamma: float = Field(default=1.0, ge=0.5, le=2.0)


class AudioSlotConfig(BaseModel):
    input: AudioInputLiteral = "builtin_mic"
    muted: bool = False
    gain_db: float = Field(default=0.0, ge=-24.0, le=12.0)
    sync_offset_ms: int = Field(default=0, ge=-500, le=500)
    sample_rate: int = 48000
    channels: int = 1
    bitrate_kbps: int = 128
    fallback_policy: FallbackPolicyLiteral = "builtin_mic"


class PowerConfig(BaseModel):
    stealth_black_screen: bool = False
    standby_sleep: bool = False


class CameraSlotConfig(BaseModel):
    label: str = "CAM"
    transport_preference: TransportPreferenceLiteral = "auto"
    stream: StreamConfig = Field(default_factory=StreamConfig)
    camera: CameraControlConfig = Field(default_factory=CameraControlConfig)
    color: ColorAdjustments = Field(default_factory=ColorAdjustments)
    audio: AudioSlotConfig = Field(default_factory=AudioSlotConfig)
    power: PowerConfig = Field(default_factory=PowerConfig)


# --- Device & Telemetry Runtime State ---

class DeviceCapabilities(BaseModel):
    lenses: List[str] = Field(default_factory=lambda: ["0.5x", "1x", "2x", "3x"])
    codecs: List[str] = Field(default_factory=lambda: ["h264", "hevc"])
    max_resolution: str = "3840x2160"
    max_fps: int = 60
    supports_manual_exposure: bool = True
    supports_manual_focus: bool = True
    supports_manual_wb: bool = True
    supports_eis: bool = True
    supports_bt_hfp_mic: bool = True
    supports_bt_ble_audio: bool = False
    connected_bt_device: Optional[str] = None
    min_zoom_ratio: float = 0.5
    max_zoom_ratio: float = 10.0


class DeviceInfo(BaseModel):
    device_id: str = ""
    device_name: str = "Unassigned"
    platform: PlatformLiteral = "unknown"
    os_version: str = ""
    app_version: str = ""
    lan_ip: Optional[str] = None
    capabilities: DeviceCapabilities = Field(default_factory=DeviceCapabilities)


class TelemetryState(BaseModel):
    battery_pct: int = 0
    charging: bool = False
    thermal_c: float = 0.0
    thermal_warning: bool = False
    connection_type: ConnectionTypeLiteral = "offline"
    active_audio_source: AudioInputLiteral = "disabled"
    audio_muted: bool = False
    audio_warning: Optional[str] = None
    audio_level_db: float = -60.0
    actual_fps: float = 0.0
    actual_bitrate_mbps: float = 0.0
    latency_ms: int = 0
    dropped_frames: int = 0
    stealth_active: bool = False
    standby_active: bool = False
    decoder_mode: str = "OFFLINE"
    wifi_rssi_dbm: Optional[int] = None
    last_updated_ms: int = 0


class CameraSlotState(BaseModel):
    slot_id: int
    connected: bool = False
    tally: TallyLiteral = "idle"
    effective_fps: int = 120
    fps_throttled: bool = False
    device: DeviceInfo = Field(default_factory=DeviceInfo)
    config: CameraSlotConfig = Field(default_factory=CameraSlotConfig)
    telemetry: TelemetryState = Field(default_factory=TelemetryState)
    srt_port: int = 9001
    tcp_port: int = 9101


class SwitcherState(BaseModel):
    program_slot: int = Field(default=1, ge=1, le=4)
    preview_slot: int = Field(default=2, ge=1, le=4)
    audio_follows_video: bool = False
    notebook_saver_mode: bool = False
    notebook_inactive_fps: Literal[30, 60] = 30
    transition_count: int = 0


class HubEvent(BaseModel):
    timestamp_ms: int = Field(default_factory=lambda: int(time.time() * 1000))
    level: Literal["info", "warning", "error", "success"] = "info"
    category: str = "system"
    slot_id: Optional[int] = None
    message: str


# --- JSON Profile Schema ---

class HubProfile(BaseModel):
    name: str
    description: str = ""
    schema_version: str = "1.0"
    updated_at_ms: int = Field(default_factory=lambda: int(time.time() * 1000))
    switcher: SwitcherState = Field(default_factory=SwitcherState)
    slots: Dict[str, CameraSlotConfig] = Field(default_factory=dict)


# --- API / Command Payloads ---

class TapToFocusCommand(BaseModel):
    x: float = Field(ge=0.0, le=1.0)
    y: float = Field(ge=0.0, le=1.0)
    meter_exposure: bool = True
    lock_after_focus: bool = False


class TransportPreferenceUpdate(BaseModel):
    transport_preference: TransportPreferenceLiteral


class ProfileSaveRequest(BaseModel):
    description: str = ""


class AudioOutputSelectRequest(BaseModel):
    device_index: Optional[int] = None
    enabled: bool = False


class GenericDictPatch(BaseModel):
    data: Dict[str, Any] = Field(default_factory=dict)
