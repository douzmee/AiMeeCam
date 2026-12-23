"""Configuration, port allocations, and cross-platform hardware decoder auto-detection for OmniCam Hub."""

from __future__ import annotations

import json
import os
import platform
import re
import shutil
import socket
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence

IS_FROZEN: bool = bool(getattr(sys, "frozen", False))
if IS_FROZEN:
    _MEIPASS = Path(getattr(sys, "_MEIPASS", Path(sys.executable).resolve().parent))
    BASE_DIR: Path = Path(sys.executable).resolve().parent
    PC_HUB_DIR: Path = _MEIPASS / "pc_hub"
    STATIC_DIR: Path = _MEIPASS / "pc_hub" / "static"
    BUNDLED_PROFILES_DIR: Path = _MEIPASS / "profiles"
    USER_DATA_DIR: Path = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "OmniCamHubStudio"
    PROFILES_DIR: Path = USER_DATA_DIR / "profiles"
    UPDATES_DIR: Path = BASE_DIR / "updates"
else:
    BASE_DIR = Path(__file__).resolve().parent.parent
    PC_HUB_DIR = Path(__file__).resolve().parent
    STATIC_DIR = PC_HUB_DIR / "static"
    BUNDLED_PROFILES_DIR = BASE_DIR / "profiles"
    USER_DATA_DIR = BASE_DIR
    PROFILES_DIR = BASE_DIR / "profiles"
    UPDATES_DIR = PC_HUB_DIR / "updates"

DEFAULT_ANDROID_APK_PATH: Path = (
    BASE_DIR / "mobile_android" / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
)
ANDROID_GRADLE_FILE: Path = BASE_DIR / "mobile_android" / "app" / "build.gradle.kts"
HUB_VERSION: str = "1.4.0"
DEFAULT_ANDROID_VERSION_CODE: int = 7
DEFAULT_APP_CHANGELOG: str = (
    "v1.4.0: Full iOS & Android Pro Studio Parity — Two-Finger Pinch-to-Zoom, AWB Lock, AE Lock, "
    "AF Lock, Manual Focus, Framing Grid (3x3 / 9:16), LED Flash/Torch, Flip/Mirror, "
    "Preferred Camera Slot (C1-C4), 1-click LAN IP copy & Spout2 toggle in Desktop Launcher."
)

# Ensure writable profiles directory exists (seed bundled profiles on first run in frozen/installed mode)
try:
    PROFILES_DIR.mkdir(parents=True, exist_ok=True)
    if IS_FROZEN and BUNDLED_PROFILES_DIR.is_dir():
        for src_prof in BUNDLED_PROFILES_DIR.glob("*.json"):
            dst_prof = PROFILES_DIR / src_prof.name
            if not dst_prof.exists():
                shutil.copy2(src_prof, dst_prof)
except OSError:
    pass

try:
    UPDATES_DIR.mkdir(parents=True, exist_ok=True)
except OSError:
    pass

# Network & Port Allocation (matches docs/protocol_spec.md)
HUB_HOST: str = os.environ.get("OMNICAM_HOST", "0.0.0.0")
HTTP_PORT: int = int(os.environ.get("OMNICAM_PORT", "8765"))
SRT_BASE_PORT: int = 9000  # CAM 1..4 -> UDP 9001..9004
TCP_BASE_PORT: int = 9100  # CAM 1..4 -> TCP 9101..9104
OBS_UDP_BASE_PORT: int = 9200  # OBS Direct Media Source: Program -> 9200, CAM 1..4 -> 9201..9204
OBS_UDP_INTERNAL_BASE_PORT: int = 9210  # Internal SRT zero-decode bridge -> Python fan-out: 9211..9214
PREVIEW_UDP_BASE_PORT: int = 9220  # Internal Python fan-out -> On-demand 480p@15fps preview FFmpeg: 9221..9224
MAX_SLOTS: int = 4

# Telemetry & Lightweight Onboard-GPU Preview Defaults
THERMAL_WARNING_C: float = 42.0
HEARTBEAT_TIMEOUT_SEC: float = 8.0
PREVIEW_DECODE_WIDTH: int = 854  # Lightweight 480p (16:9) Web Dashboard preview
PREVIEW_DECODE_HEIGHT: int = 480
PREVIEW_DECODE_FPS: int = 15  # 15 fps cap (~18 MB/s vs 750 MB/s raw 1080p120 pipe)
SPOUT_DECODE_WIDTH: int = int(os.environ.get("OMNICAM_SPOUT_WIDTH", "1920"))
SPOUT_DECODE_HEIGHT: int = int(os.environ.get("OMNICAM_SPOUT_HEIGHT", "1080"))
SPOUT_DECODE_FPS: int = int(os.environ.get("OMNICAM_SPOUT_FPS", "60"))
PREVIEW_TARGET_FPS: int = 15
PREVIEW_JPEG_QUALITY: int = 68
PREVIEW_MAX_WIDTH: int = 854
PREVIEW_MAX_HEIGHT: int = 480
PREVIEW_IDLE_STOP_SEC: float = 2.5  # Shut down preview decoder 2.5s after last browser tab closes
SPOUT_MODE: str = os.environ.get("OMNICAM_ENABLE_SPOUT", "auto").strip().lower()  # "auto" | "1" | "0"

# Hardware defaults
HUB_ID: str = os.environ.get("OMNICAM_HUB_ID", f"omnicam-{socket.gethostname().lower()}")
SUBPROCESS_NO_WINDOW: int = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0


def find_ffmpeg() -> Optional[str]:
    """Locate ffmpeg executable on PATH or common Windows install locations."""
    found = shutil.which("ffmpeg")
    if found:
        return found
    env_path = os.environ.get("FFMPEG_PATH")
    if env_path and Path(env_path).is_file():
        return env_path
    return None


def find_adb() -> Optional[str]:
    """Locate Android ADB binary if installed."""
    found = shutil.which("adb")
    if found:
        return found
    candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        Path("C:/platform-tools/adb.exe"),
    ]
    for candidate in candidates:
        if candidate.is_file():
            return str(candidate)
    return None


def get_lan_ips() -> List[str]:
    """Return local LAN IPv4 addresses suitable for mobile Wi-Fi connections."""
    ips: List[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                ips.append(primary)
    except OSError:
        pass
    try:
        _, _, host_ips = socket.gethostbyname_ex(socket.gethostname())
        for ip in host_ips:
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    if not ips:
        ips.append("127.0.0.1")
    return ips


def detect_gpu_adapters(os_name: Optional[str] = None) -> Dict[str, Any]:
    """Detect NVIDIA, Intel, AMD, or Apple GPUs across Windows/macOS/Linux."""
    sys_name = os_name or platform.system()
    gpu_names: List[str] = []

    # 1. Authoritative NVIDIA probe via nvidia-smi
    smi = shutil.which("nvidia-smi")
    if smi:
        try:
            out = subprocess.run(
                [smi, "--query-gpu=name", "--format=csv,noheader"],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
                creationflags=SUBPROCESS_NO_WINDOW,
            ).stdout.strip()
            for line in out.splitlines():
                name = line.strip()
                if name and name not in gpu_names:
                    gpu_names.append(name)
        except Exception:
            pass

    # 2. Windows Display Adapter query (catches Intel Iris Xe / UHD & AMD Radeon integrated GPUs)
    if sys_name == "Windows":
        try:
            ps = shutil.which("powershell") or shutil.which("pwsh")
            if ps:
                out = subprocess.run(
                    [
                        ps,
                        "-NoProfile",
                        "-NonInteractive",
                        "-Command",
                        "(Get-CimInstance Win32_VideoController | Select-Object -ExpandProperty Name) -join \"`n\"",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=4,
                    check=False,
                    creationflags=SUBPROCESS_NO_WINDOW,
                ).stdout.strip()
                for line in out.splitlines():
                    name = line.strip()
                    if name and name not in gpu_names:
                        gpu_names.append(name)
        except Exception:
            pass
    elif sys_name == "Darwin":
        try:
            out = subprocess.run(
                ["system_profiler", "SPDisplaysDataType"],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
            ).stdout
            for line in out.splitlines():
                if "Chipset Model:" in line:
                    name = line.split(":", 1)[1].strip()
                    if name and name not in gpu_names:
                        gpu_names.append(name)
        except Exception:
            pass
        if not gpu_names:
            gpu_names.append(f"Apple GPU ({platform.machine()})")

    joined = " ".join(gpu_names).lower()
    has_nvidia = "nvidia" in joined or "geforce" in joined or "rtx" in joined or "gtx" in joined or "quadro" in joined
    has_intel = "intel" in joined
    has_amd = "amd" in joined or "radeon" in joined
    has_apple = sys_name == "Darwin" or "apple" in joined

    primary_gpu: Optional[str] = None
    if gpu_names:
        # Prefer discrete NVIDIA name first if both NVIDIA + iGPU exist on a laptop
        nvidia_first = [g for g in gpu_names if any(k in g.lower() for k in ("nvidia", "geforce", "rtx", "gtx"))]
        primary_gpu = nvidia_first[0] if nvidia_first else gpu_names[0]

    return {
        "gpu_names": gpu_names,
        "gpu_name": primary_gpu,
        "has_nvidia": has_nvidia,
        "has_intel": has_intel,
        "has_amd": has_amd,
        "has_apple": has_apple,
    }


def resolve_decoder_priority(
    os_name: str,
    has_nvidia: bool,
    has_intel: bool,
    has_amd: bool,
    decoders: Sequence[str],
    hwaccels: Sequence[str],
) -> List[str]:
    """
    Compute ordered hardware decoder fallback chain:
      Priority 1: NVDEC (h264_cuvid / hevc_cuvid) when an NVIDIA GPU is detected
      Priority 2: QSV (Intel QuickSync) or D3D11VA / DXVA2 on Windows notebooks (Intel/AMD iGPU)
      Priority 3: Apple VideoToolbox on macOS
      Priority 4: CPU software decode fallback
    """
    dec_set = set(decoders)
    hw_set = set(hwaccels)
    chain: List[str] = []

    # Priority 1: NVIDIA NVDEC
    if has_nvidia and ("h264_cuvid" in dec_set or "hevc_cuvid" in dec_set):
        chain.append("NVDEC")

    # Priority 2: Intel QuickSync (QSV) or Windows D3D11VA / DXVA2
    if has_intel and ("h264_qsv" in dec_set or "hevc_qsv" in dec_set) and ("qsv" in hw_set or not hw_set):
        chain.append("QSV")

    if os_name == "Windows":
        if "d3d11va" in hw_set:
            chain.append("D3D11VA")
        if "dxva2" in hw_set:
            chain.append("DXVA2")
    elif has_amd and "vaapi" in hw_set:
        chain.append("VAAPI")

    # Priority 3: Apple VideoToolbox on macOS
    if os_name == "Darwin" and ("videotoolbox" in hw_set or "h264_videotoolbox" in dec_set):
        chain.append("VIDEOTOOLBOX")

    # Priority 4: CPU Software Decode fallback (always present)
    chain.append("CPU")
    return chain


def detect_hardware_capabilities(ffmpeg_path: Optional[str] = None) -> Dict[str, Any]:
    """
    Auto-detect system GPUs, FFmpeg hardware decoders/hwaccels, and build the
    priority decoder chain (NVDEC -> QSV / D3D11VA / DXVA2 -> VideoToolbox -> CPU).
    """
    os_name = platform.system()
    exe = ffmpeg_path or find_ffmpeg()
    gpu_info = detect_gpu_adapters(os_name=os_name)

    found_decoders: List[str] = []
    found_hwaccels: List[str] = []
    srt_supported = False

    if exe:
        try:
            dec_out = subprocess.run(
                [exe, "-hide_banner", "-decoders"],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
                creationflags=SUBPROCESS_NO_WINDOW,
            ).stdout
            for token in (
                "h264_cuvid",
                "hevc_cuvid",
                "h264_qsv",
                "hevc_qsv",
                "h264_videotoolbox",
                "hevc_videotoolbox",
            ):
                if token in dec_out:
                    found_decoders.append(token)
        except Exception:
            pass

        try:
            hw_out = subprocess.run(
                [exe, "-hide_banner", "-hwaccels"],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
                creationflags=SUBPROCESS_NO_WINDOW,
            ).stdout
            for line in hw_out.splitlines():
                name = line.strip().lower()
                if name and name != "hardware acceleration methods:":
                    found_hwaccels.append(name)
        except Exception:
            pass

        try:
            protocols = subprocess.run(
                [exe, "-hide_banner", "-protocols"],
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
                creationflags=SUBPROCESS_NO_WINDOW,
            ).stdout
            srt_supported = "srt" in protocols.split()
        except Exception:
            pass

    priority = resolve_decoder_priority(
        os_name=os_name,
        has_nvidia=gpu_info["has_nvidia"],
        has_intel=gpu_info["has_intel"],
        has_amd=gpu_info["has_amd"],
        decoders=found_decoders,
        hwaccels=found_hwaccels,
    )

    return {
        "os_platform": os_name,
        "ffmpeg_available": bool(exe),
        "ffmpeg_path": exe,
        "srt_supported": srt_supported,
        "gpu_name": gpu_info["gpu_name"],
        "gpu_names": gpu_info["gpu_names"],
        "has_nvidia": gpu_info["has_nvidia"],
        "has_intel": gpu_info["has_intel"],
        "has_amd": gpu_info["has_amd"],
        "has_apple": gpu_info["has_apple"],
        "h264_cuvid": "h264_cuvid" in found_decoders,
        "hevc_cuvid": "hevc_cuvid" in found_decoders,
        "h264_qsv": "h264_qsv" in found_decoders,
        "hevc_qsv": "hevc_qsv" in found_decoders,
        "h264_videotoolbox": "h264_videotoolbox" in found_decoders,
        "d3d11va": "d3d11va" in found_hwaccels,
        "dxva2": "dxva2" in found_hwaccels,
        "videotoolbox": "videotoolbox" in found_hwaccels,
        "hwaccels": found_hwaccels,
        "decoders": found_decoders,
        "decoder_priority": priority,
        "active_decoder": priority[0] if priority else "CPU",
    }


# Backwards-compatible alias
detect_nvdec_capabilities = detect_hardware_capabilities


def resolve_latest_apk_path() -> Optional[Path]:
    """Return the latest available Android APK path (prefers pc_hub/updates/*.apk, falls back to Gradle debug APK)."""
    if UPDATES_DIR.is_dir():
        apks = sorted(
            (p for p in UPDATES_DIR.glob("*.apk") if p.is_file() and p.stat().st_size > 0),
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        if apks:
            return apks[0]
    if DEFAULT_ANDROID_APK_PATH.is_file() and DEFAULT_ANDROID_APK_PATH.stat().st_size > 0:
        return DEFAULT_ANDROID_APK_PATH
    return None


def get_android_app_version_info() -> Dict[str, Any]:
    """Read Android APK version metadata from updates/version.json or mobile_android/app/build.gradle.kts."""
    version_code = DEFAULT_ANDROID_VERSION_CODE
    version_name = HUB_VERSION
    changelog = DEFAULT_APP_CHANGELOG

    # 1. Optional override in pc_hub/updates/version.json
    meta_file = UPDATES_DIR / "version.json"
    if meta_file.is_file():
        try:
            meta = json.loads(meta_file.read_text(encoding="utf-8"))
            if "versionCode" in meta:
                version_code = int(meta["versionCode"])
            if "versionName" in meta:
                version_name = str(meta["versionName"])
            if "changelog" in meta:
                changelog = str(meta["changelog"])
        except Exception:
            pass
    elif ANDROID_GRADLE_FILE.is_file():
        # 2. Auto-read versionCode / versionName directly from mobile_android/app/build.gradle.kts
        try:
            gradle_txt = ANDROID_GRADLE_FILE.read_text(encoding="utf-8")
            m_code = re.search(r"versionCode\s*=\s*(\d+)", gradle_txt)
            m_name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle_txt)
            if m_code:
                version_code = int(m_code.group(1))
            if m_name:
                version_name = m_name.group(1)
        except Exception:
            pass

    apk_path = resolve_latest_apk_path()
    apk_available = apk_path is not None
    apk_size = int(apk_path.stat().st_size) if apk_path is not None else 0
    apk_filename = f"omnicam-v{version_name}-b{version_code}.apk"

    return {
        "hubVersion": HUB_VERSION,
        "versionCode": version_code,
        "versionName": version_name,
        "apkAvailable": apk_available,
        "apkSize": apk_size,
        "apkFilename": apk_filename,
        "changelog": changelog,
    }
