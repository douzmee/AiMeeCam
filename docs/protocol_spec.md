# OmniCam Hub — Unified Control & Streaming Protocol Specification (v1.0)

> **Scope**: Canonical wire specification shared identically by **OmniCam PC Hub (Windows/Python)**, **OmniCam Android (Kotlin)**, and **OmniCam iOS (Swift)**.

---

## 1. Architecture & Network Port Map

OmniCam separates **Control & Telemetry (WebSocket JSON)** from **Low-Latency Media Transport (SRT / Raw TCP)** so camera controls, Tally Lights, and Bluetooth mic fallback signals remain instantaneous even under 4K60 50 Mbps video load.

| Service | Protocol | Port(s) | Direction | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| **Control & Dashboard Server** | HTTP / WS | `TCP 8765` | Bidirectional | `/ws/device` (Mobile Control), `/ws/dashboard`, REST API, OBS Clean Feeds |
| **Wi-Fi Media Ingest (CAM 1–4)** | SRT (UDP) | `UDP 9001–9004` | Mobile → PC | Low-latency live H.264/HEVC + Audio MPEG-TS (`latency=20ms`) |
| **USB / TCP Media Ingest (CAM 1–4)** | Raw TCP | `TCP 9101–9104` | Mobile → PC | MPEG-TS over ADB `reverse` (Android), `usbmuxd` (iOS), or LAN TCP fallback |
| **LAN Auto-Discovery** | mDNS / DNS-SD | `UDP 5353` | Broadcast | Service `_omnicam._tcp.local.` advertising Hub IP, port `8765`, and Hub ID |

### Slot Port Mapping Formula
For camera slot `N ∈ {1, 2, 3, 4}`:
- **SRT Ingest URL**: `srt://<hub_ip>:<9000 + N>?mode=caller&latency=20&transtype=live&streamid=cam_<N>`
- **TCP Ingest URL (USB / Fallback)**: `tcp://127.0.0.1:<9100 + N>` (over USB tunnel) or `tcp://<hub_ip>:<9100 + N>` (over LAN)

---

## 2. Transport & USB ↔ Wi-Fi Failover Rules

### 2.1 USB Tunneling
- **Android (ADB)**: The PC Hub runs `adb -s <serial> reverse tcp:8765 tcp:8765` and `adb -s <serial> reverse tcp:<9100+N> tcp:<9100+N>`. The Android app detects `127.0.0.1:8765` reachability and connects with `"connection_type": "usb"`.
- **iOS (usbmuxd)**: The PC Hub binds local port forwarding through `usbmuxd` (Apple Mobile Device Service) to the iOS companion listener, or the iOS app connects over the forwarded loopback channel with `"connection_type": "usb"`.

### 2.2 Seamless USB-to-Wi-Fi Failover
1. Mobile devices SHOULD cache the Hub's LAN IP (discovered via mDNS or provided in `hub_welcome.payload.hub_lan_ips`).
2. Both sides exchange `heartbeat` every **2,000 ms**.
3. If USB disconnects or **3 consecutive heartbeats (6,000 ms)** time out:
   - Mobile immediately attempts reconnection to `ws://<hub_lan_ip>:8765/ws/device` reusing the same `device_id` and `preferred_slot_id`.
   - Mobile switches media ingest from `tcp://127.0.0.1:<9100+N>` to `srt://<hub_lan_ip>:<9000+N>`.
   - PC Hub preserves the assigned slot, active profile settings, and Tally state, logs a `"usb_to_wifi_failover"` event, and updates the UI badge from `USB` to `Wi-Fi`.
4. When USB is reconnected (if slot `transport_preference == "auto"`), PC Hub issues `transport_switch` (`target: "usb"`) to upgrade back to zero-congestion USB transport.

```mermaid
sequenceDiagram
    participant Phone as Mobile (Android/iOS)
    participant Hub as OmniCam PC Hub
    Phone->>Hub: WS Connect (USB 127.0.0.1:8765) -> device_hello
    Hub-->>Phone: hub_welcome (slot_id=1, hub_lan_ips, ingest_urls)
    Phone->>Hub: Media Stream (TCP :9101)
    Note over Phone,Hub: USB cable unplugged!
    Phone--xHub: Heartbeat timeout (3x)
    Phone->>Hub: WS Reconnect (Wi-Fi LAN IP:8765) -> device_hello (same device_id, preferred_slot=1)
    Hub-->>Phone: hub_welcome (re-attached to slot_id=1, full config sync)
    Phone->>Hub: Media Stream (SRT UDP :9001)
    Hub-->>Phone: tally_state (preserved)
```

---

## 3. Common JSON WebSocket Envelope

Every message sent over `ws://<host>:8765/ws/device` MUST be UTF-8 JSON conforming to this envelope:

```json
{
  "version": "1.0",
  "type": "<message_type>",
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "timestamp_ms": 1734712443000,
  "slot_id": 1,
  "payload": {}
}
```

| Field | Type | Required | Description |
| :--- | :--- | :--- | :--- |
| `version` | `string` | Yes | Protocol version, currently `"1.0"`. |
| `type` | `string` | Yes | Message discriminator (see Section 4). |
| `id` | `string` | Yes | Unique UUIDv4 string used to correlate `command_ack` / `error`. |
| `timestamp_ms` | `int64` | Yes | Sender UTC epoch time in milliseconds. |
| `slot_id` | `int \| null` | No | Assigned camera slot (`1`–`4`); `null` prior to `hub_welcome`. |
| `payload` | `object` | Yes | Message-specific JSON object. |

---

## 4. Complete WebSocket Message Catalog

### 4.1 Handshake: `device_hello` (Mobile → PC)
Sent immediately after WebSocket open.

```json
{
  "version": "1.0",
  "type": "device_hello",
  "id": "uuid-1",
  "timestamp_ms": 1734712443000,
  "slot_id": null,
  "payload": {
    "device_id": "android-pixel9pro-9f8a1b",
    "device_name": "Pixel 9 Pro",
    "platform": "android",
    "os_version": "15",
    "app_version": "1.0.0",
    "connection_type": "usb",
    "preferred_slot_id": 1,
    "lan_ip": "192.168.1.42",
    "capabilities": {
      "lenses": ["0.5x", "1x", "2x", "3x"],
      "codecs": ["h264", "hevc"],
      "max_resolution": "3840x2160",
      "max_fps": 120,
      "supports_manual_exposure": true,
      "supports_manual_focus": true,
      "supports_manual_wb": true,
      "supports_eis": true,
      "supports_bt_hfp_mic": true,
      "supports_bt_ble_audio": true,
      "connected_bt_device": "DJI Mic 2"
    }
  }
}
```

### 4.2 Handshake Response: `hub_welcome` (PC → Mobile)
Assigns the camera slot, supplies ingest URLs, and pushes the full current slot configuration + Tally state so the phone starts in exact sync with the active Profile.

```json
{
  "version": "1.0",
  "type": "hub_welcome",
  "id": "uuid-2",
  "timestamp_ms": 1734712443015,
  "slot_id": 1,
  "payload": {
    "hub_id": "omnicam-hub-main",
    "hub_lan_ips": ["192.168.1.10"],
    "assigned_slot_id": 1,
    "ingest": {
      "srt_url": "srt://192.168.1.10:9001?mode=caller&latency=20&transtype=live&streamid=cam_1",
      "tcp_url": "tcp://127.0.0.1:9101",
      "lan_tcp_url": "tcp://192.168.1.10:9101"
    },
    "initial_config": {
      "stream": { "...": "same schema as stream_config" },
      "camera": { "...": "same schema as camera_control" },
      "audio": { "...": "same schema as audio_config" },
      "power": { "...": "same schema as power_control" }
    },
    "tally": {
      "state": "program",
      "program_slot": 1,
      "preview_slot": 2
    }
  }
}
```

### 4.3 Heartbeat: `heartbeat` / `heartbeat_ack` (Bidirectional)
```json
{
  "type": "heartbeat",
  "payload": { "client_time_ms": 1734712445000 }
}
```
```json
{
  "type": "heartbeat_ack",
  "payload": {
    "client_time_ms": 1734712445000,
    "server_time_ms": 1734712445004
  }
}
```

### 4.4 Stream Configuration: `stream_config` (PC → Mobile)
```json
{
  "version": "1.0",
  "type": "stream_config",
  "id": "uuid-3",
  "timestamp_ms": 1734712446000,
  "slot_id": 1,
  "payload": {
    "resolution": "3840x2160",
    "fps": 60,
    "codec": "hevc",
    "bitrate_mbps": 25,
    "transport": "srt",
    "keyframe_interval_sec": 1
  }
}
```
- **Allowed `resolution`**: `"3840x2160"`, `"2560x1440"`, `"1920x1080"`, `"1280x720"`.
- **Allowed `fps`**: `24`, `30`, `60`, `120` (mobile clamps to nearest supported hardware FPS if unsupported and reports actual FPS in `telemetry`).
- **Allowed `codec`**: `"h264"`, `"hevc"`.
- **Allowed `bitrate_mbps`**: integer/float `5` to `50`.
- **Allowed `transport`**: `"srt"`, `"tcp"`.

### 4.5 Camera Optics & Transform: `camera_control` (PC → Mobile)
Partial updates are permitted; mobile applies all present keys atomically.

```json
{
  "version": "1.0",
  "type": "camera_control",
  "id": "uuid-4",
  "timestamp_ms": 1734712447000,
  "slot_id": 1,
  "payload": {
    "lens": "1x",
    "facing": "back",
    "exposure": {
      "mode": "manual",
      "iso": 400,
      "shutter_us": 8333,
      "ev": 0.0
    },
    "focus": {
      "mode": "manual",
      "distance": 0.35
    },
    "white_balance": {
      "mode": "manual",
      "kelvin": 5600,
      "tint": 0
    },
    "locks": {
      "ae_lock": false,
      "awb_lock": true,
      "af_lock": false
    },
    "eis": "standard",
    "orientation": "landscape_16_9",
    "rotate": 0,
    "flip_h": false,
    "flip_v": false
  }
}
```

| Field | Domain / Notes |
| :--- | :--- |
| `lens` | `"0.5x"` (Ultrawide), `"1x"` (Main Wide), `"2x"` (2x Sensor Crop / Tele), `"3x"` (Telephoto) |
| `facing` | `"back"` \| `"front"` |
| `exposure.mode` | `"auto"` \| `"manual"` |
| `exposure.iso` | `50` – `6400` (clamped to device sensor range) |
| `exposure.shutter_us` | Exposure time in microseconds (`100` to `100000`, e.g., `8333` ≈ 1/120s) |
| `exposure.ev` | `-3.0` to `+3.0` (used when `exposure.mode == "auto"`) |
| `focus.mode` | `"auto"` \| `"manual"` |
| `focus.distance` | Normalized `0.0` (closest macro) to `1.0` (infinity) |
| `white_balance.mode` | `"auto"` \| `"manual"` |
| `white_balance.kelvin` | `2500` – `8500` K |
| `white_balance.tint` | `-50` to `+50` (green ↔ magenta) |
| `locks.*` | Boolean `ae_lock`, `awb_lock`, `af_lock` |
| `eis` | `"off"` \| `"standard"` \| `"cinematic"` |
| `orientation` | `"landscape_16_9"` \| `"portrait_9_16"` |
| `rotate` | `0`, `90`, `180`, `270` degrees |
| `flip_h` / `flip_v` | Mirror horizontally / flip vertically |

### 4.6 Tap-to-Focus: `tap_to_focus` (PC → Mobile)
Coordinates are normalized relative to the current video frame (`0.0, 0.0` = top-left; `1.0, 1.0` = bottom-right).

```json
{
  "version": "1.0",
  "type": "tap_to_focus",
  "id": "uuid-5",
  "timestamp_ms": 1734712448000,
  "slot_id": 1,
  "payload": {
    "x": 0.52,
    "y": 0.41,
    "meter_exposure": true,
    "lock_after_focus": false
  }
}
```

### 4.7 Audio Input & Bluetooth Mic Routing: `audio_config` (PC → Mobile)
```json
{
  "version": "1.0",
  "type": "audio_config",
  "id": "uuid-6",
  "timestamp_ms": 1734712449000,
  "slot_id": 2,
  "payload": {
    "input": "bluetooth_mic",
    "muted": false,
    "sample_rate": 48000,
    "channels": 1,
    "bitrate_kbps": 128,
    "fallback_policy": "builtin_mic"
  }
}
```
- **`input`**: `"builtin_mic"` | `"bluetooth_mic"` (HFP / SCO / BLE Audio / External BT such as DJI Mic) | `"disabled"` (Video-only mode; audio encoder is stopped completely).
- **`fallback_policy`**: `"builtin_mic"` | `"disabled"` — what the mobile app MUST fall back to if `bluetooth_mic` cannot be activated.

### 4.8 Graceful Bluetooth Mic Fallback: `audio_fallback_event` (Mobile → PC)
**CRITICAL INVARIANT**: Failure to open or route a Bluetooth microphone MUST NEVER throw an unhandled exception, restart the camera session, or interrupt the video stream.

When `input == "bluetooth_mic"` fails (e.g., BT headset disconnected, SCO routing rejected, Bluetooth permission missing, or device doesn't support HFP/BLE capture), the mobile app MUST:
1. Immediately switch the audio pipeline to `fallback_policy` (`"builtin_mic"` or `"disabled"`).
2. Keep the video encoder running uninterrupted.
3. Send `audio_fallback_event`:

```json
{
  "version": "1.0",
  "type": "audio_fallback_event",
  "id": "uuid-7",
  "timestamp_ms": 1734712449120,
  "slot_id": 2,
  "payload": {
    "requested_input": "bluetooth_mic",
    "active_input": "builtin_mic",
    "reason_code": "bt_sco_route_failed",
    "message": "Bluetooth microphone (DJI Mic 2) unavailable or SCO routing failed; fell back to Built-in Mic without interrupting video."
  }
}
```
Standard `reason_code` values:
- `bt_device_not_connected`
- `bt_sco_route_failed`
- `bt_ble_audio_unsupported`
- `bt_permission_denied`
- `audio_hardware_busy`

### 4.9 Power, Stealth Black Screen & Standby: `power_control` (PC → Mobile)
```json
{
  "version": "1.0",
  "type": "power_control",
  "id": "uuid-8",
  "timestamp_ms": 1734712450000,
  "slot_id": 1,
  "payload": {
    "stealth_black_screen": true,
    "standby_sleep": false
  }
}
```
**Platform Implementation Contract**:
- **Stealth Black Screen (`stealth_black_screen: true`)**:
  - Video streaming continues at full resolution/FPS.
  - **Android**: Detach local `PreviewView` surface from Camera2/CameraX pipeline (saving GPU heat), set `window.attributes.screenBrightness = 0.0f` (minimum), render a fullscreen pure `#000000` OLED-off overlay view with `FLAG_KEEP_SCREEN_ON`, and listen for a **double-tap** gesture to exit Stealth Mode (which notifies PC Hub via `telemetry`).
  - **iOS**: Disable `AVCaptureVideoPreviewLayer.connection.isEnabled = false`, store current brightness and set `UIScreen.main.brightness = 0.0`, keep `isIdleTimerDisabled = true`, present a fullscreen `#000000` SwiftUI/UIKit overlay with `UITapGestureRecognizer(numberOfTapsRequired: 2)` to wake.
- **Remote Standby / Sleep (`standby_sleep: true`)**:
  - Pause camera capture session and stop video/audio encoders to minimize heat and battery drain.
  - Maintain the WebSocket connection + 1 Hz telemetry heartbeat so the PC Hub can remotely wake the camera (`standby_sleep: false`) within `< 1.5s`.

### 4.10 Tally Light Signaling: `tally_state` (PC → Mobile)
Sent immediately to all connected phones whenever the PC Hub Camera Switcher changes Program or Preview.

```json
{
  "version": "1.0",
  "type": "tally_state",
  "id": "uuid-9",
  "timestamp_ms": 1734712451000,
  "slot_id": 1,
  "payload": {
    "state": "program",
    "program_slot": 1,
    "preview_slot": 2,
    "border_hex": "#EF4444"
  }
}
```
- `"program"`: Solid red border/indicator (`#EF4444`) — Camera is LIVE on Program output.
- `"preview"`: Solid green border/indicator (`#22C55E`) — Camera is cued on Preview.
- `"idle"`: Indicator off.
- *Note*: If Stealth Black Screen is active, the mobile app SHOULD show either a 1-pixel dim red corner dot or keep the screen pure black based on local stealth preference, while always updating state when woken.

### 4.11 Real-Time Telemetry: `telemetry` (Mobile → PC, 1 Hz)
```json
{
  "version": "1.0",
  "type": "telemetry",
  "id": "uuid-10",
  "timestamp_ms": 1734712452000,
  "slot_id": 1,
  "payload": {
    "battery_pct": 84,
    "charging": true,
    "thermal_c": 38.4,
    "connection_type": "usb",
    "active_audio_source": "builtin_mic",
    "audio_muted": false,
    "audio_level_db": -18.5,
    "actual_fps": 59.94,
    "actual_bitrate_mbps": 24.8,
    "latency_ms": 18,
    "dropped_frames": 0,
    "stealth_active": false,
    "standby_active": false,
    "wifi_rssi_dbm": -52
  }
}
```
- **Thermal Warning Rule**: PC Hub flags `thermal_warning = true` and triggers a red UI alert whenever `thermal_c > 42.0`.

### 4.12 Transport Switch: `transport_switch` (PC → Mobile)
```json
{
  "version": "1.0",
  "type": "transport_switch",
  "id": "uuid-11",
  "timestamp_ms": 1734712453000,
  "slot_id": 1,
  "payload": {
    "target_transport": "wifi",
    "ingest_url": "srt://192.168.1.10:9001?mode=caller&latency=20&transtype=live&streamid=cam_1"
  }
}
```

### 4.13 Command Acknowledgment & Errors: `command_ack` / `error` (Mobile → PC)
```json
{
  "version": "1.0",
  "type": "command_ack",
  "id": "uuid-12",
  "timestamp_ms": 1734712453020,
  "slot_id": 1,
  "payload": {
    "ack_id": "uuid-4",
    "status": "ok",
    "applied": { "lens": "1x" }
  }
}
```
```json
{
  "version": "1.0",
  "type": "error",
  "id": "uuid-13",
  "timestamp_ms": 1734712453025,
  "slot_id": 1,
  "payload": {
    "ref_id": "uuid-4",
    "code": "UNSUPPORTED_LENS",
    "message": "Lens 3x is not available on this device; staying on 1x."
  }
}
```

| Error Code | Meaning |
| :--- | :--- |
| `UNSUPPORTED_RESOLUTION` | Requested resolution/FPS exceeds camera hardware capabilities |
| `UNSUPPORTED_CODEC` | HEVC encoder unavailable; fall back to H.264 |
| `UNSUPPORTED_LENS` | Requested lens factor not present on device |
| `MANUAL_CONTROL_UNSUPPORTED` | Sensor does not expose manual ISO/shutter/focus |
| `BT_AUDIO_FALLBACK` | Bluetooth mic failed; fell back safely per `fallback_policy` |
| `SLOT_FULL` | All 4 PC Hub camera slots are currently occupied |

---

## 5. Media Stream Framing Specification

### 5.1 Video Stream (SRT & USB TCP)
- **Container**: MPEG-TS (`mpegts`) with minimal mux delay (`max_delay=0`, `flush_packets=1`) for ultra-low-latency frame boundaries and embedded PTS timestamps.
- **Video Elementary Stream**: Annex-B H.264 (High Profile, zero B-frames / Baseline/Constrained High for lowest latency) or HEVC Main Profile (zero B-frames), periodic SPS/PPS/VPS repeated on every IDR keyframe (`keyframe_interval_sec = 1`) so NVDEC (`h264_cuvid` / `hevc_cuvid`) locks instantaneously after connect or failover.
- **Audio Elementary Stream** (omitted when `audio.input == "disabled"`): AAC-LC or Opus, 48 kHz, 128 kbps, 20 ms frames.

### 5.2 Simulator / Development Preview Ingest (`WS /ws/device_frame/{slot_id}`)
Used by `pc_hub/test_simulator.py` in `--mode synthetic` to push raw JPEG frames directly into a slot's decoded frame buffer for instant multi-cam UI/switcher/OBS testing without hardware encoders. Real mobile apps MUST use SRT (`9001–9004`) or TCP (`9101–9104`).
