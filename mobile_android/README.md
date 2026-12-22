# OmniCam Android Companion App (Phase 2)

Native Kotlin Android camera streaming application (`minSdk = 26`, `targetSdk = 35`, `compileSdk = 35`) built on **Camera2 API**, **OpenGL ES 2.0 / EGL**, hardware **MediaCodec**, a pure-Kotlin low-latency **MPEG-TS muxer**, and dual **USB (ADB TCP) + Wi-Fi (SRT / mDNS)** connectivity matching [docs/protocol_spec.md](../docs/protocol_spec.md).

---

## Architecture & Module Map

| Module | File | Responsibility |
| :--- | :--- | :--- |
| **Protocol DTOs** | `app/src/main/java/com/omnicam/hub/protocol/OmniCamProtocol.kt` | `@Serializable` Protocol v1.0 envelopes, commands, telemetry, and error/fallback codes |
| **Camera2 & Focus** | `camera/Camera2Controller.kt`, `camera/LensCatalog.kt`, `camera/ColorTempConverter.kt` | 1080p@120fps `CameraConstrainedHighSpeedCaptureSession` priority (60/30fps fallback), 4K support, multi-lens enumeration (`0.5x`/`1x`/`2x`/`3x`/`5x`), Pro Focus (`CONTINUOUS_VIDEO` default, AF Lock, Manual Focus slider, Tap-to-Focus `CONTROL_AF_REGIONS`, 120fps AF-lock reporting), ISO/Shutter/EV/Kelvin WB/EIS |
| **GPU Surface Pipeline** | `video/GlVideoPipeline.kt` | EGL 1.4 / GLES 2.0 OES router: 16:9 / 9:16 orientation crop, rotate/mirror/flip, zero-glitch Stealth Black Screen preview detachment |
| **Hardware Encoder** | `video/VideoEncoder.kt` | Hardware `MediaCodec` (`video/avc` H.264 default, `video/hevc` optional), 5–50 Mbps live bitrate updates, zero B-frames, GOP control, IDR on demand |
| **MPEG-TS Muxer** | `streaming/MpegTsMuxer.kt` | Pure-Kotlin ISO 13818-1 packetizer (PAT/PMT + Annex-B SPS/PPS/VPS + optional AAC-LC ADTS in 1,316-byte SRT/TCP chunks) |
| **Media Transport** | `streaming/StreamClient.kt` | Bounded non-blocking sender for USB Raw TCP (`:9101-9104`) and Wi-Fi SRT (`:9001-9004`) with automatic reconnect & SRT→LAN-TCP fallback |
| **Control & Failover** | `network/WebSocketControlClient.kt`, `network/MdnsDiscoveryManager.kt` | `/ws/device` control channel, `_omnicam._tcp.` mDNS discovery, 2s heartbeat & automatic 6s USB→Wi-Fi failover preserving slot & Tally |
| **Audio & BT Mic** | `audio/AudioRouter.kt` | Built-in Mic (`CAMCORDER`), Bluetooth HFP/SCO & BLE Audio (API 31+, e.g. DJI Mic 2), Video-Only (`disabled`), AAC-LC 48kHz encoder, and guaranteed non-blocking `audio_fallback_event` |
| **UI, Stealth & Tally** | `MainActivity.kt`, `ui/StealthOverlayView.kt`, `ui/TallyBorderView.kt`, `ui/FramingGuideOverlayView.kt` | Pure `#000000` OLED-off Stealth Black Screen (`screenBrightness = 0.0f`, double-tap / swipe-up wake), Remote Standby/Sleep, Red/Green Tally border, Rule-of-Thirds & 9:16 Safe Zone, local Tap-to-Focus |
| **Telemetry & FGS** | `telemetry/TelemetryCollector.kt`, `service/StreamingForegroundService.kt` | 1 Hz JSON telemetry (Battery, Thermal °C, FPS, Mbps, Audio, Focus Mode/AF Lock) + `camera\|microphone` Foreground Service with WakeLock & Low-Latency WifiLock |

---

## Build & Verification Instructions

### 1. Build APK (Android Studio or Gradle CLI)

**Option A — Android Studio (Recommended)**
1. Open `e:\AiMeeCam\mobile_android` in **Android Studio Ladybug (2024.2+)** or newer with **JDK 17** and **Android SDK 35** installed.
2. Let Gradle sync automatically (downloads `kotlinx-serialization`, `okhttp`, and `srtdroid-core:1.9.2` from Maven Central / Google Maven).
3. Run **Build → Build APK(s)** or click **Run ▶** directly onto your connected Android phone.

**Option B — Command Line (PowerShell, requires `JAVA_HOME` JDK 17 + `ANDROID_HOME` SDK 35)**
```powershell
cd e:\AiMeeCam\mobile_android

# Run JVM unit tests (Protocol v1.0, MPEG-TS Muxer, Focus/Kelvin/Lens math)
gradle testDebugUnitTest

# Build Debug APK
gradle assembleDebug
```
*(If you prefer Gradle Wrapper, run `gradle wrapper --gradle-version 8.9` once or open the folder in Android Studio, then run `.\gradlew.bat assembleDebug`.)*

Output APK path:
`mobile_android\app\build\outputs\apk\debug\app-debug.apk`

---

### 2. Install APK & Test Over USB (`adb reverse`)

1. Start the **OmniCam PC Receiver Hub** on Windows:
   ```powershell
   cd e:\AiMeeCam
   .\start_hub.bat
   ```
   Dashboard opens at `http://127.0.0.1:8765`.
2. Connect your Android phone via USB with **USB Debugging** enabled and install the APK:
   ```powershell
   adb devices
   adb install -r e:\AiMeeCam\mobile_android\app\build\outputs\apk\debug\app-debug.apk
   ```
3. Set up USB reverse port forwarding (note: the PC Hub's `TransportManager` also runs these automatically every 5 seconds when `adb` is on `PATH`):
   ```powershell
   # Control WebSocket (port 8765)
   adb reverse tcp:8765 tcp:8765

   # USB Media Ingest TCP ports for CAM 1..4
   adb reverse tcp:9101 tcp:9101
   adb reverse tcp:9102 tcp:9102
   adb reverse tcp:9103 tcp:9103
   adb reverse tcp:9104 tcp:9104
   ```
4. Launch **OmniCam** on your phone and grant Camera, Microphone, Bluetooth (for BT mic routing), and Notification permissions.
5. The phone detects `127.0.0.1:8765` immediately, connects as **USB**, negotiates `1080p @ 120fps` (falling back gracefully to 60/30fps if unsupported on the chosen lens), and streams MPEG-TS into the PC Hub!

---

### 3. Testing Wi-Fi, mDNS & USB → Wi-Fi Auto-Failover

1. Ensure phone and PC are on the same 5 GHz / 6 GHz Wi-Fi network (allow inbound TCP `8765`, UDP `9001–9004`, and TCP `9101–9104` in Windows Firewall).
2. **Automatic mDNS**: OmniCam automatically discovers `_omnicam._tcp.local.` on LAN.
3. **Manual Hub IP**: Tap **HUB IP** on the phone's bottom bar to enter your PC's LAN IP directly if router multicast is restricted.
4. **Failover Test**: While streaming over USB, unplug the USB cable. Within ~6 seconds (3 missed heartbeats), the Android app automatically reconnects over Wi-Fi SRT (`UDP 9001–9004`) reusing the same `device_id` and camera slot, preserving Tally state and camera settings.
