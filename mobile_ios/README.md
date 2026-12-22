# OmniCam iOS Companion App (Native Swift + SwiftUI)

แอปฝั่ง iOS (iPhone / iPad, iOS 16.0+) ที่ออกแบบมาให้ทำงานร่วมกับ **OmniCam PC Hub (`pc_hub/`)**, **Desktop Launcher (`desktop_launcher.py`)**, และ **OBS Studio / Spout2** ได้เหมือนฝั่ง Android 100% **โดยไม่ต้องแก้ไขโค้ดฝั่ง Python Server**

---

## สเปกและฟีเจอร์หลัก (100% Parity กับ Android)

- **Hard-Lock Broadcast Spec:** `1920 × 1080` @ `60 fps` ตายตัว (`CMTime(value: 1, timescale: 60)`), ปิด Low-Light Boost และ Auto-HDR เพื่อป้องกันเฟรมดรอป
- **Hardware VideoToolbox Encoder (`H264HardwareEncoder.swift`):**
  - Codec: **H.264** (`kVTProfileLevel_H264_High_AutoLevel` พร้อม fallback เป็น Baseline)
  - Bitrate: **CBR 18,000,000 bps (18 Mbps)** (`AverageBitRate`, `DataRateLimits`, `ConstantBitRate`)
  - Low-Latency: `RealTime = true`, ปิด B-Frames (`AllowFrameReordering = false`), `MaxFrameDelayCount = 0`, Keyframe ทุก `1.0` วินาที (`MaxKeyFrameInterval = 60`)
  - **Annex-B Conversion:** แปลง AVCC (Length-prefixed) → Annex-B (`0x00 0x00 0x00 0x01`) และแนบ SPS/PPS ไว้ก่อนหน้าทุก IDR Frame
- **Protocol รับส่งสัญญาณตรงกับ Python Server (`pc_hub/stream_manager.py`) 100%:**
  - **Control & Telemetry:** WebSocket JSON ที่ `ws://<PC_IP>:8765/ws/device` + ค้นหาอัตโนมัติผ่าน mDNS (`_omnicam._tcp.local.`)
  - **Media Transport (`Network.framework` `NWConnection`):** TCP `noDelay = true` ยิงเข้าพอร์ต `9101–9104` (CAM 1–4) พร้อม **17-byte `OMNI` Header** (`"OMNI"` + Flags + Length + PTS) + Annex-B H.264 → เข้าตัวถอดรหัส in-process PyAV `SLICE` 0-frame-delay → **Spout2 (`OmniCam_CAM1..4` / `OmniCam_Program`)** ทันที
- **ฟีเจอร์ควบคุมหน้างานครบ 3 จุด + Bonus:**
  1. **ล็อกแนวจอ (Landscape Lock):** ล็อก UI และ `AVCaptureVideoOrientation` แนวนอน (Left/Right) + `isIdleTimerDisabled = true` กันหน้าจอดับ
  2. **สลับกล้องแบบไม่หลุดสตรีม:** สลับ `0.5x` / `1x` / `Tele` / `Front` ภายใน `beginConfiguration()` / `commitConfiguration()` โดย **ไม่ปิด `VTCompressionSession` หรือ `NWConnection`**
  3. **ชดเชยแสง (EV) + AE Lock:** ดึงช่วง `minExposureTargetBias`–`maxExposureTargetBias` จริงของเลนส์มาปรับผ่าน Slider / `-` `+` แบบเรียลไทม์ + ปุ่ม **AE LOCK** กันแสงวูบวาบ
  4. **โบนัส:** Tap-to-Focus, ขอบไฟ Tally Light (แดง Program / เขียว Preview), Stealth Black Screen (แตะ 2 ครั้งเพื่อปลุก)

---

## โครงสร้างไฟล์

```text
mobile_ios/
├── OmniCam.xcodeproj/          # เปิดด้วย Xcode บน Mac ได้ทันที
├── project.yml                 # สเปก XcodeGen (สำหรับสร้างโปรเจกต์ใหม่ถ้าต้องการ)
└── OmniCam/
    ├── Info.plist              # สิทธิ์ Camera, Local Network, Bonjour, Landscape Lock
    ├── Assets.xcassets/
    ├── App/
    │   ├── OmniCamApp.swift
    │   └── OmniCamViewModel.swift
    ├── Camera/
    │   └── CameraCaptureManager.swift
    ├── Encoder/
    │   └── H264HardwareEncoder.swift
    ├── Network/
    │   ├── OmniStreamTransport.swift
    │   ├── HubControlClient.swift
    │   └── HubDiscoveryBrowser.swift
    ├── Protocol/
    │   └── OmniCamProtocol.swift
    └── UI/
        ├── ContentView.swift
        └── CameraPreviewView.swift
```

---

## วิธี Build และติดตั้งลง iPhone / iPad

### วิธีที่ 1: มีเครื่อง Mac (ผ่าน Xcode — แนะนำที่สุด)
1. ก๊อปปี้โฟลเดอร์ `mobile_ios/` ไปยังเครื่อง Mac แล้วดับเบิลคลิกเปิด `mobile_ios/OmniCam.xcodeproj`
2. คลิกที่โปรเจกต์ **OmniCam** → แท็บ **Signing & Capabilities**:
   - ติ๊ก **Automatically manage signing**
   - เลือก **Team** เป็น Apple ID ของคุณ (ใช้ Apple ID ฟรีได้เลย ไม่ต้องเสียค่า Developer Account!)
   - เปลี่ยน **Bundle Identifier** ให้ไม่ซ้ำ (เช่น `com.yourname.omnicam`)
3. เสียบสาย USB ต่อ iPhone/iPad เข้าเครื่อง Mac → เปิด **Developer Mode** บน iPhone (`Settings > Privacy & Security > Developer Mode`)
4. เลือกชื่อ iPhone/iPad ที่ด้านบนของ Xcode แล้วกด **▶ Run (`Cmd + R`)**
5. ครั้งแรกที่เปิดแอปบน iPhone ให้ไปกดเชื่อถือที่ `Settings > General > VPN & Device Management > Apple Development > Trust`

---

### วิธีที่ 2: ไม่มีเครื่อง Mac (Cloud Build จาก Windows ด้วย GitHub Actions + Sideloadly / AltStore)
ในโปรเจกต์นี้ได้เตรียม GitHub Actions Workflow ไว้ให้แล้วที่ `.github/workflows/build_ios.yml`!

1. Push โค้ดขึ้น GitHub Repository ของคุณ (Public หรือ Private)
2. ไปที่แท็บ **Actions** บน GitHub → เลือก Workflow ชื่อ **Build OmniCam iOS (.ipa)** → กด **Run workflow**
3. รอประมาณ 2–3 นาที (GitHub จะใช้เครื่อง `macos-15` + Xcode บน Cloud Build ให้ฟรี) จากนั้นดาวน์โหลดไฟล์ Artifact ชื่อ **`OmniCam-iOS-IPA`** (`OmniCam-iOS-unsigned.ipa`) ลงเครื่อง Windows
4. ติดตั้งลง iPhone/iPad จาก Windows ด้วย **[Sideloadly](https://sideloadly.io/)** หรือ **[AltStore](https://altstore.io/)**:
   - เปิด **Sideloadly** บน Windows → เสียบสาย USB ต่อ iPhone/iPad (ต้องติดตั้ง iTunes/Apple Devices ไว้ใน Windows)
   - ลากไฟล์ `OmniCam-iOS-unsigned.ipa` วางลงใน Sideloadly → กรอก Apple ID ของคุณ → กด **Start**
   - เมื่อติดตั้งเสร็จ ให้ไปกด Trust ที่ `Settings > General > VPN & Device Management` บน iPhone แล้วเปิดใช้งานได้เลย!
   *(หมายเหตุ: Apple ID ฟรีจะต่ออายุแอปอัตโนมัติทุก 7 วันผ่าน AltStore/SideStore หรือกด Sideloadly ซ้ำใน 10 วินาที; หากใช้ Apple Developer Account รายปีจะอยู่ได้ 1 ปีเต็ม)*

---

## วิธีเชื่อมต่อกับ PC Server (Spout2 / OBS)
1. เปิด **`launch_studio.bat`** หรือ **`desktop_launcher.py`** บนเครื่อง PC แล้วกด **Start Server**
2. ตรวจสอบว่า iPhone/iPad และเครื่อง PC อยู่ใน Wi-Fi วง LAN เดียวกัน
3. เปิดแอป **OmniCam** บน iPhone/iPad → แตะไอคอนฟันเฟือง (Settings):
   - เลือก PC Hub จากรายการ **Auto-Discovered PC Hubs (mDNS)** หรือกรอก **Server IP** ของ PC + Port `8765`
   - เลือกช่องกล้อง **CAM 1 – CAM 4**
4. กด **START** → เครื่อง iPhone/iPad จะขึ้นออนไลน์บน Desktop Launcher (`DIRECT-0LAG (H264)`, ~60 fps, ~18 Mbps) และส่งภาพเข้า **OBS Studio → Spout2 Capture (`OmniCam_CAM1..4` / `OmniCam_Program`)** ทันที!
