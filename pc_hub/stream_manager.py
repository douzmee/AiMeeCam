"""Zero-Decode Raw MPEG-TS Pass-Through Relay + On-Demand Lightweight 480p@15fps Web Preview.

Architecture designed for BOTH RTX desktops AND onboard-GPU laptops (Intel UHD/Iris Xe, AMD Radeon iGPU):
  1. Primary OBS Path (Zero-Decode Pass-Through — ~1% CPU, 0% GPU, ~3 MB/s):
     - USB / LAN TCP (:9101..9104) is accepted directly in pure Python (NO FFmpeg process!),
       packetized on 188-byte MPEG-TS 0x47 boundaries into 1,316-byte datagrams, and forwarded
       straight to local UDP (:9201..9204 + live Program :9200) for OBS Media Source.
     - Wi-Fi SRT (:9001..9004) uses a zero-decode FFmpeg `-c:v copy` SRT->UDP bridge (0% GPU)
       feeding the same instant Python fan-out.
     - OBS Studio decodes the compressed H.264/HEVC stream directly on hardware (D3D11VA / QSV / NVDEC)
       with zero progressive latency even at 1080p@120fps or 4K@60fps.
  2. Secondary Web Preview Path (On-Demand 480p @ 15 fps):
     - Only starts a lightweight hardware-accelerated FFmpeg preview decoder (D3D11VA / QSV / NVDEC / CPU)
       when at least one Web Dashboard tab is connected to /ws/preview/cam_X (or MJPEG stream).
     - Reads from a separate local UDP fan-out copy (:9221..9224), so slow preview decode can NEVER
       backpressure or add latency to the OBS UDP feed.
     - Automatically stops the preview decoder 2.5s after the last browser tab closes -> 0% GPU idle!
"""

from __future__ import annotations

import io
import logging
import select
import socket
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from typing import Any, Callable, Deque, Dict, List, Optional, Set, Tuple

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance

try:
    import av  # type: ignore
except ImportError:  # pragma: no cover
    av = None  # type: ignore

OMNI_RAW_MAGIC = b"OMNI"
OMNI_RAW_HEADER_STRUCT = struct.Struct("!4sBIq")  # magic(4) + flags(1) + length(4) + pts_us(8) = 17 bytes
OMNI_FLAG_KEYFRAME = 0x01
OMNI_FLAG_CONFIG = 0x02
OMNI_FLAG_HEVC = 0x04

from .config import (
    MAX_SLOTS,
    OBS_UDP_BASE_PORT,
    OBS_UDP_INTERNAL_BASE_PORT,
    PREVIEW_DECODE_FPS,
    PREVIEW_DECODE_HEIGHT,
    PREVIEW_DECODE_WIDTH,
    PREVIEW_IDLE_STOP_SEC,
    PREVIEW_JPEG_QUALITY,
    PREVIEW_MAX_HEIGHT,
    PREVIEW_MAX_WIDTH,
    PREVIEW_UDP_BASE_PORT,
    SPOUT_DECODE_FPS,
    SPOUT_DECODE_HEIGHT,
    SPOUT_DECODE_WIDTH,
    SRT_BASE_PORT,
    SUBPROCESS_NO_WINDOW,
    TCP_BASE_PORT,
    detect_hardware_capabilities,
    find_ffmpeg,
)
from .models import ColorAdjustments

logger = logging.getLogger("omnicam.stream")

TS_PACKET_SIZE = 188
UDP_CHUNK_PACKETS = 7
UDP_CHUNK_SIZE = TS_PACKET_SIZE * UDP_CHUNK_PACKETS  # 1,316 bytes


def _disable_win_udp_connreset(sock: socket.socket) -> None:
    """Disable Windows SIO_UDP_CONNRESET so unbound OBS UDP ports never raise WinError 10054."""
    if sys.platform == "win32":
        try:
            sock.ioctl(0x9800000C, False)
        except Exception:
            pass


def _render_placeholder_frame(
    slot_id: int,
    status_text: str,
    subtitle: str,
    width: int = PREVIEW_DECODE_WIDTH,
    height: int = PREVIEW_DECODE_HEIGHT,
) -> Tuple[np.ndarray, bytes]:
    """Generate a clean dark-mode broadcast slate for offline or standby slots."""
    img = Image.new("RGB", (width, height), (14, 17, 24))
    draw = ImageDraw.Draw(img)

    grid_color = (24, 30, 42)
    for x in range(0, width, 60):
        draw.line([(x, 0), (x, height)], fill=grid_color, width=1)
    for y in range(0, height, 60):
        draw.line([(0, y), (width, y)], fill=grid_color, width=1)

    margin = 40
    draw.rectangle([margin, margin, width - margin, height - margin], outline=(42, 52, 70), width=2)
    cx, cy = width // 2, height // 2
    draw.line([(cx - 16, cy), (cx + 16, cy)], fill=(58, 72, 98), width=2)
    draw.line([(cx, cy - 16), (cx, cy + 16)], fill=(58, 72, 98), width=2)

    badge_color = (234, 179, 8) if "STANDBY" in status_text else (71, 85, 105)
    draw.rounded_rectangle(
        [cx - 110, cy - 64, cx + 110, cy - 26],
        radius=8,
        fill=(22, 28, 40),
        outline=badge_color,
        width=2,
    )
    draw.text((cx, cy - 45), f"CAM {slot_id}  •  {status_text}", fill=(226, 232, 240), anchor="mm")
    draw.text((cx, cy + 32), subtitle, fill=(148, 163, 184), anchor="mm")
    draw.text(
        (cx, cy + 56),
        f"OBS UDP :{OBS_UDP_BASE_PORT + slot_id}   |   USB/TCP :{TCP_BASE_PORT + slot_id}   |   SRT :{SRT_BASE_PORT + slot_id}",
        fill=(100, 116, 139),
        anchor="mm",
    )

    rgb = np.array(img, dtype=np.uint8)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=75)
    return rgb, buf.getvalue()


def _apply_transforms_and_color(
    img: Image.Image,
    color: ColorAdjustments,
    rotate: int,
    flip_h: bool,
    flip_v: bool,
) -> Image.Image:
    """Apply lightweight PC-side color grading and orientation transforms when non-default."""
    if rotate in (90, 180, 270):
        img = img.rotate(-rotate, expand=True)
    if flip_h:
        img = img.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
    if flip_v:
        img = img.transpose(Image.Transpose.FLIP_TOP_BOTTOM)

    if abs(color.brightness - 1.0) > 0.01:
        img = ImageEnhance.Brightness(img).enhance(color.brightness)
    if abs(color.contrast - 1.0) > 0.01:
        img = ImageEnhance.Contrast(img).enhance(color.contrast)
    if abs(color.saturation - 1.0) > 0.01:
        img = ImageEnhance.Color(img).enhance(color.saturation)
    if abs(color.gamma - 1.0) > 0.01:
        inv_gamma = 1.0 / max(color.gamma, 0.1)
        lut = [min(255, int(((i / 255.0) ** inv_gamma) * 255.0)) for i in range(256)]
        img = img.point(lut * 3)
    return img


class CameraStreamWorker:
    """Zero-decode raw MPEG-TS pass-through relay + on-demand 480p@15fps preview decoder for a single slot."""

    def __init__(
        self,
        slot_id: int,
        hw_caps: Dict[str, Any],
        is_program_slot_fn: Optional[Callable[[], bool]] = None,
        shared_frames: Optional[Dict[int, np.ndarray]] = None,
        frame_notify_event: Optional[threading.Event] = None,
    ) -> None:
        self.slot_id = slot_id
        self.hw_caps = hw_caps
        self.nvdec_caps = hw_caps  # Backwards-compatible alias
        self.srt_port = SRT_BASE_PORT + slot_id
        self.tcp_port = TCP_BASE_PORT + slot_id
        self.obs_udp_port = OBS_UDP_BASE_PORT + slot_id
        self.obs_udp_internal_port = OBS_UDP_INTERNAL_BASE_PORT + slot_id
        self.preview_udp_port = PREVIEW_UDP_BASE_PORT + slot_id
        self._is_program_slot_fn: Callable[[], bool] = is_program_slot_fn or (lambda: slot_id == 1)
        self._shared_frames: Optional[Dict[int, np.ndarray]] = shared_frames
        self._frame_notify_event: Optional[threading.Event] = frame_notify_event

        # Pass-through telemetry
        self.obs_udp_packets_sent: int = 0
        self.obs_udp_bytes_sent: int = 0
        self._bw_window_bytes: int = 0
        self._bw_window_start: float = time.monotonic()

        self._lock = threading.RLock()
        self._offline_rgb, self._offline_jpeg = _render_placeholder_frame(
            slot_id, "NO SIGNAL", "Waiting for Android / iOS device..."
        )
        self._standby_rgb, self._standby_jpeg = _render_placeholder_frame(
            slot_id, "STANDBY", "Camera in remote sleep mode (WS active)"
        )

        self._latest_rgb: np.ndarray = self._offline_rgb
        if self._shared_frames is not None:
            self._shared_frames[slot_id] = self._offline_rgb
        self._latest_jpeg: Optional[bytes] = self._offline_jpeg
        self._latest_jpeg_seq: int = 0
        self.frame_seq: int = 0
        self.decoder_mode: str = "OFFLINE"
        self.active_decoder_backend: str = str(hw_caps.get("active_decoder", "CPU"))
        self.standby: bool = False
        self.measured_fps: float = 0.0
        self.measured_bitrate_mbps: float = 0.0
        self.last_frame_ts: float = 0.0
        self.last_packet_ts: float = 0.0
        self.fps_throttle_limit: Optional[int] = None

        # Active PC-side grading/transform settings (used for simulator/preview only)
        self.color = ColorAdjustments()
        self.rotate: int = 0
        self.flip_h: bool = False
        self.flip_v: bool = False

        # Primary zero-decode relay state (pure-Python TCP + optional SRT -c copy bridge)
        self._relay_stop = threading.Event()
        self._relay_running: bool = False
        self._udp_send_sock: Optional[socket.socket] = None
        self._tcp_server_sock: Optional[socket.socket] = None
        self._tcp_thread: Optional[threading.Thread] = None
        self._srt_proc: Optional[subprocess.Popen] = None
        self._srt_thread: Optional[threading.Thread] = None
        self._active_transport: Optional[str] = None
        self._active_codec: str = "h264"
        self._raw_omni_active: bool = False

        # Secondary background decoder state:
        # Decoupled cleanly into independent Spout2 demand (_spout_active -> 60fps full speed)
        # vs Web Browser demand (_preview_consumers -> 480p@15fps only when Spout2 is off).
        # Closing all browsers NEVER stops ingest or Spout2!
        self._spout_active: bool = False
        self._preview_consumers: int = 0
        self._preview_stop = threading.Event()
        self._preview_proc: Optional[subprocess.Popen] = None
        self._preview_thread: Optional[threading.Thread] = None
        self._preview_idle_timer: Optional[threading.Timer] = None
        self._preview_width: int = PREVIEW_DECODE_WIDTH
        self._preview_height: int = PREVIEW_DECODE_HEIGHT
        self._preview_fps: int = PREVIEW_DECODE_FPS
        self._decoder_running_for_spout: bool = False

    # --- Configuration & State ---

    def set_fps_throttle(self, max_fps: Optional[int]) -> None:
        with self._lock:
            self.fps_throttle_limit = max_fps

    def update_processing(
        self,
        color: Optional[ColorAdjustments] = None,
        rotate: Optional[int] = None,
        flip_h: Optional[bool] = None,
        flip_v: Optional[bool] = None,
    ) -> None:
        with self._lock:
            if color is not None:
                self.color = color.model_copy(deep=True)
            if rotate is not None:
                self.rotate = rotate
            if flip_h is not None:
                self.flip_h = flip_h
            if flip_v is not None:
                self.flip_v = flip_v

    def set_standby(self, standby: bool) -> None:
        with self._lock:
            self.standby = standby
            if standby:
                self._latest_rgb = self._standby_rgb
                if self._shared_frames is not None:
                    self._shared_frames[self.slot_id] = self._standby_rgb
                self._latest_jpeg = self._standby_jpeg
                self.frame_seq += 1
                self._latest_jpeg_seq = self.frame_seq
                self.decoder_mode = "STANDBY"
                self.measured_fps = 0.0
                self._stop_preview_decoder_locked()
            elif self._relay_running and self._needs_decoder_locked():
                self._ensure_preview_decoder_locked()

    def reset_offline(self) -> None:
        self.stop_ingest()
        with self._lock:
            self.standby = False
            self._latest_rgb = self._offline_rgb
            if self._shared_frames is not None:
                self._shared_frames[self.slot_id] = self._offline_rgb
            self._latest_jpeg = self._offline_jpeg
            self.frame_seq += 1
            self._latest_jpeg_seq = self.frame_seq
            self.decoder_mode = "OFFLINE"
            self.measured_fps = 0.0
            self.measured_bitrate_mbps = 0.0

    def _needs_postprocess(self) -> bool:
        c = self.color
        return (
            self.rotate != 0
            or self.flip_h
            or self.flip_v
            or abs(c.brightness - 1.0) > 0.01
            or abs(c.contrast - 1.0) > 0.01
            or abs(c.saturation - 1.0) > 0.01
            or abs(c.gamma - 1.0) > 0.01
        )

    def _should_drop_for_throttle(self, now: float) -> bool:
        if self.fps_throttle_limit is None or self.last_frame_ts <= 0:
            return False
        min_dt = 1.0 / max(1, self.fps_throttle_limit)
        return (now - self.last_frame_ts) < (min_dt * 0.92)

    # --- Independent Spout2 Demand vs Browser Viewer Reference Counting ---

    def _needs_decoder_locked(self) -> bool:
        return self._spout_active or self._preview_consumers > 0

    def _target_decode_profile_locked(self) -> Tuple[int, int, int]:
        """Return (width, height, fps) for the background decoder:
        - Spout2 active -> full-speed 60fps (1080p on discrete GPU, 720p on iGPU) independent of browsers.
        - Browser-only (Spout2 off) -> ultra-lightweight 480p @ 15fps.
        """
        if self._spout_active:
            if self.hw_caps.get("has_nvidia", False):
                return SPOUT_DECODE_WIDTH, SPOUT_DECODE_HEIGHT, SPOUT_DECODE_FPS
            return min(SPOUT_DECODE_WIDTH, 1280), min(SPOUT_DECODE_HEIGHT, 720), SPOUT_DECODE_FPS
        return self._preview_width, self._preview_height, self._preview_fps

    def set_spout_active(self, active: bool) -> None:
        """Enable/disable independent 60fps background decoding for Spout2 (never tied to Web Browser)."""
        with self._lock:
            if self._spout_active == active:
                return
            self._spout_active = active
            if self._preview_idle_timer is not None and active:
                self._preview_idle_timer.cancel()
                self._preview_idle_timer = None
            if not self._relay_running or self.standby:
                return
            if active:
                # Upgrade/start background decoder at full 60fps for Spout2
                if self._preview_thread is not None and not self._decoder_running_for_spout:
                    self._stop_preview_decoder_locked()
                self._ensure_preview_decoder_locked()
            else:
                if self._preview_consumers == 0:
                    self._stop_preview_decoder_locked()
                    self.decoder_mode = f"PASS-THROUGH ({self._active_codec.upper()})"
                elif self._decoder_running_for_spout:
                    # Step down from 60fps Spout2 decode to lightweight 480p@15fps browser preview
                    self._stop_preview_decoder_locked()
                    self._ensure_preview_decoder_locked()

    def acquire_preview_consumer(self) -> None:
        """Called when a Web Dashboard tab or MJPEG client subscribes to this slot's preview."""
        with self._lock:
            self._preview_consumers += 1
            if self._preview_idle_timer is not None:
                self._preview_idle_timer.cancel()
                self._preview_idle_timer = None
            if self._relay_running and not self.standby:
                self._ensure_preview_decoder_locked()

    def release_preview_consumer(self) -> None:
        """Called when a Web Browser tab disconnects.
        CRITICAL: NEVER stops mobile ingest or Spout2! Only stops browser-only 480p preview if Spout2 is OFF.
        """
        with self._lock:
            self._preview_consumers = max(0, self._preview_consumers - 1)
            if self._spout_active:
                # Spout2 is active: keep 60fps background decoding running uninterrupted!
                # Zero JPEG compression runs automatically because no browser is calling get_jpeg().
                return
            if self._preview_consumers == 0 and self._preview_thread is not None:
                if self._preview_idle_timer is not None:
                    self._preview_idle_timer.cancel()
                timer = threading.Timer(PREVIEW_IDLE_STOP_SEC, self._idle_stop_preview_if_unused)
                timer.daemon = True
                timer.name = f"OmniCam-PreviewIdleStop-CAM{self.slot_id}"
                self._preview_idle_timer = timer
                timer.start()

    def _idle_stop_preview_if_unused(self) -> None:
        with self._lock:
            self._preview_idle_timer = None
            if self._preview_consumers == 0 and not self._spout_active:
                logger.info(
                    "CAM %d: No active Web Dashboard viewers and Spout2 OFF — stopping 480p@%dfps preview decoder (OBS UDP :%d stays live).",
                    self.slot_id,
                    self._preview_fps,
                    self.obs_udp_port,
                )
                self._stop_preview_decoder_locked()
                if self._relay_running and not self.standby:
                    self.decoder_mode = f"PASS-THROUGH ({self._active_codec.upper()})"

    def is_preview_decoder_active(self) -> bool:
        with self._lock:
            return self._preview_thread is not None and self._preview_thread.is_alive()

    # --- Frame Store (Simulator + On-Demand 480p Preview) ---

    def inject_jpeg_frame(self, jpeg_bytes: bytes, source_mode: str = "SIM") -> None:
        now = time.monotonic()
        with self._lock:
            if self.standby or self._should_drop_for_throttle(now):
                return
            needs_proc = self._needs_postprocess()
            color = self.color
            rotate = self.rotate
            flip_h = self.flip_h
            flip_v = self.flip_v

        rgb: Optional[np.ndarray] = None
        out_jpeg = jpeg_bytes
        if needs_proc:
            try:
                img = Image.open(io.BytesIO(jpeg_bytes)).convert("RGB")
                img = _apply_transforms_and_color(img, color, rotate, flip_h, flip_v)
                rgb = np.array(img, dtype=np.uint8)
                buf = io.BytesIO()
                img.save(buf, format="JPEG", quality=PREVIEW_JPEG_QUALITY)
                out_jpeg = buf.getvalue()
            except Exception:
                pass

        with self._lock:
            if self.last_frame_ts > 0:
                dt = max(now - self.last_frame_ts, 0.001)
                inst_fps = 1.0 / dt
                self.measured_fps = self.measured_fps * 0.8 + inst_fps * 0.2 if self.measured_fps > 0 else inst_fps
            self.last_frame_ts = now
            self._latest_jpeg = out_jpeg
            self._latest_rgb = rgb if rgb is not None else None  # type: ignore[assignment]
            self.decoder_mode = source_mode
            self.frame_seq += 1
            self._latest_jpeg_seq = self.frame_seq

    def inject_rgb_frame(self, rgb: np.ndarray, source_mode: str = "NVDEC") -> None:
        """Store decoded RGB24 or RGBA32 frame into shared latest_frames buffer and signal Spout2 immediately.
        ZERO JPEG compression happens here — JPEG is encoded ONLY when active_browsers > 0 pulls get_jpeg().
        """
        now = time.monotonic()
        with self._lock:
            if self.standby:
                return
            if self.last_frame_ts > 0:
                dt = max(now - self.last_frame_ts, 0.001)
                inst_fps = 1.0 / dt
                self.measured_fps = self.measured_fps * 0.8 + inst_fps * 0.2 if self.measured_fps > 0 else inst_fps
            self.last_frame_ts = now
            self._latest_rgb = rgb
            if self._shared_frames is not None:
                self._shared_frames[self.slot_id] = rgb
            self._latest_jpeg = None
            self.decoder_mode = source_mode
            self.frame_seq += 1
        if self._frame_notify_event is not None:
            self._frame_notify_event.set()

    def inject_rgba_frame(self, rgba: np.ndarray, source_mode: str = "DIRECT-0LAG") -> None:
        """Zero-copy RGBA32 fast path straight from in-process PyAV to Spout2."""
        self.inject_rgb_frame(rgba, source_mode=source_mode)

    def get_jpeg(self) -> Tuple[bytes, int]:
        """Return a fast 480p JPEG cached per frame_seq for Web Dashboard preview."""
        with self._lock:
            if self._latest_jpeg is not None and self._latest_jpeg_seq == self.frame_seq:
                return self._latest_jpeg, self.frame_seq
            rgb = self._latest_rgb
            seq = self.frame_seq
            needs_proc = self._needs_postprocess()
            color = self.color
            rotate = self.rotate
            flip_h = self.flip_h
            flip_v = self.flip_v

        if rgb is None:
            return self._offline_jpeg, seq

        rgb_view = rgb[:, :, :3] if (rgb.ndim == 3 and rgb.shape[2] == 4) else rgb
        img = Image.fromarray(rgb_view, mode="RGB")
        if needs_proc:
            img = _apply_transforms_and_color(img, color, rotate, flip_h, flip_v)
        if img.width > PREVIEW_MAX_WIDTH or img.height > PREVIEW_MAX_HEIGHT:
            img.thumbnail((PREVIEW_MAX_WIDTH, PREVIEW_MAX_HEIGHT), Image.Resampling.BILINEAR)

        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=PREVIEW_JPEG_QUALITY)
        jpeg_bytes = buf.getvalue()

        with self._lock:
            if self.frame_seq == seq:
                self._latest_jpeg = jpeg_bytes
                self._latest_jpeg_seq = seq
        return jpeg_bytes, seq

    def get_rgb(self) -> Tuple[np.ndarray, int]:
        with self._lock:
            if self._latest_rgb is None:
                try:
                    raw_jpeg = self._latest_jpeg or self._offline_jpeg
                    img = Image.open(io.BytesIO(raw_jpeg)).convert("RGB")
                    self._latest_rgb = np.array(img, dtype=np.uint8)
                except Exception:
                    self._latest_rgb = self._offline_rgb
            return self._latest_rgb, self.frame_seq

    # --- Hardware Decoder Priority & Command Builders ---

    def get_decoder_chain_for_codec(self, codec: str = "h264") -> List[str]:
        priority: List[str] = list(self.hw_caps.get("decoder_priority", ["CPU"]))
        valid: List[str] = []
        for backend in priority:
            if backend == "NVDEC":
                key = "hevc_cuvid" if codec == "hevc" else "h264_cuvid"
                if self.hw_caps.get(key, False):
                    valid.append("NVDEC")
            elif backend == "QSV":
                key = "hevc_qsv" if codec == "hevc" else "h264_qsv"
                if self.hw_caps.get(key, False):
                    valid.append("QSV")
            elif backend in ("D3D11VA", "DXVA2", "VIDEOTOOLBOX", "VAAPI", "CPU"):
                valid.append(backend)
        if "CPU" not in valid:
            valid.append("CPU")
        return valid

    def build_srt_passthrough_command(self) -> List[str]:
        """Zero-decode SRT->UDP MPEG-TS pass-through bridge (0% GPU, <1% CPU)."""
        ffmpeg_exe = self.hw_caps.get("ffmpeg_path") or find_ffmpeg() or "ffmpeg"
        srt_url = (
            f"srt://0.0.0.0:{self.srt_port}"
            f"?mode=listener&latency=20&transtype=live&tlpktdrop=1&nakreport=0"
        )
        return [
            ffmpeg_exe,
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "nobuffer+discardcorrupt",
            "-flags",
            "low_delay",
            "-analyzeduration",
            "0",
            "-probesize",
            "32768",
            "-thread_type",
            "slice",
            "-threads",
            "2",
            "-f",
            "mpegts",
            "-i",
            srt_url,
            "-map",
            "0:v:0",
            "-an",
            "-c:v",
            "copy",
            "-f",
            "mpegts",
            "-mpegts_flags",
            "+resend_headers",
            "-flush_packets",
            "1",
            f"udp://127.0.0.1:{self.obs_udp_internal_port}?pkt_size=1316",
        ]

    def build_ffmpeg_command(
        self,
        transport: str = "srt",
        codec: str = "h264",
        width: int = PREVIEW_DECODE_WIDTH,
        height: int = PREVIEW_DECODE_HEIGHT,
        decoder_backend: Optional[str] = None,
        input_url_override: Optional[str] = None,
        preview_fps: int = PREVIEW_DECODE_FPS,
    ) -> List[str]:
        """Build lightweight onboard-GPU friendly 480p@15fps preview FFmpeg command."""
        ffmpeg_exe = self.hw_caps.get("ffmpeg_path") or find_ffmpeg() or "ffmpeg"
        if input_url_override:
            input_url = input_url_override
        elif transport == "srt":
            input_url = (
                f"srt://0.0.0.0:{self.srt_port}"
                f"?mode=listener&latency=20&transtype=live&tlpktdrop=1&nakreport=0"
            )
        else:
            input_url = f"tcp://0.0.0.0:{self.tcp_port}?listen=1&tcp_nodelay=1"

        backend = (decoder_backend or self.get_decoder_chain_for_codec(codec)[0]).upper()

        cmd: List[str] = [
            ffmpeg_exe,
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "nobuffer+discardcorrupt",
            "-flags",
            "low_delay",
            "-analyzeduration",
            "0",
            "-probesize",
            "32768",
            "-thread_type",
            "slice",
            "-threads",
            "2",
            "-f",
            "mpegts",
        ]

        if backend == "NVDEC":
            cuvid = "hevc_cuvid" if codec == "hevc" else "h264_cuvid"
            cmd.extend(["-hwaccel", "cuda", "-c:v", cuvid])
        elif backend == "QSV":
            qsv = "hevc_qsv" if codec == "hevc" else "h264_qsv"
            cmd.extend(["-hwaccel", "qsv", "-c:v", qsv])
        elif backend == "D3D11VA":
            cmd.extend(["-hwaccel", "d3d11va"])
        elif backend == "DXVA2":
            cmd.extend(["-hwaccel", "dxva2"])
        elif backend == "VIDEOTOOLBOX":
            cmd.extend(["-hwaccel", "videotoolbox"])
            if codec == "h264" and self.hw_caps.get("h264_videotoolbox", False):
                cmd.extend(["-c:v", "h264_videotoolbox"])
        elif backend == "VAAPI":
            cmd.extend(["-hwaccel", "vaapi"])

        # Avoid FFmpeg's fps= filter for 60fps Spout2 (fps= buffers & paces frames, adding latency!)
        scale_part = (
            f"scale={width}:{height}:force_original_aspect_ratio=decrease,"
            f"pad={width}:{height}:(ow-iw)/2:(oh-ih)/2:black"
        )
        vf_chain = scale_part if preview_fps >= 50 else f"fps={max(1, preview_fps)},{scale_part}"
        cmd.extend(
            [
                "-i",
                input_url,
                "-map",
                "0:v:0",
                "-an",
                "-vf",
                vf_chain,
                "-pix_fmt",
                "rgb24",
                "-f",
                "rawvideo",
                "-flush_packets",
                "1",
                "pipe:1",
            ]
        )
        return cmd

    # --- Primary Zero-Decode Pass-Through Lifecycle ---

    def start_ingest(
        self,
        transport: str = "srt",
        codec: str = "h264",
        width: int = PREVIEW_DECODE_WIDTH,
        height: int = PREVIEW_DECODE_HEIGHT,
    ) -> bool:
        """Start Zero-Decode Raw MPEG-TS pass-through relay (TCP in pure Python + optional SRT bridge).

        Does NOT start any video decoder unless a browser tab is actively viewing /ws/preview/cam_X.
        """
        self.stop_ingest()
        with self._lock:
            self._relay_stop.clear()
            self._relay_running = True
            self._active_transport = transport
            self._active_codec = codec
            self._preview_width = min(width, PREVIEW_DECODE_WIDTH) if width > 0 else PREVIEW_DECODE_WIDTH
            self._preview_height = min(height, PREVIEW_DECODE_HEIGHT) if height > 0 else PREVIEW_DECODE_HEIGHT
            self._bw_window_bytes = 0
            self._bw_window_start = time.monotonic()
            self.decoder_mode = f"PASS-THROUGH ({codec.upper()})"

            # Shared non-blocking UDP output socket for OBS CAM N (:920N), Program (:9200), and Preview (:922N)
            send_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                send_sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4 * 1024 * 1024)
            except OSError:
                pass
            _disable_win_udp_connreset(send_sock)
            self._udp_send_sock = send_sock

            # Always run the zero-overhead Pure-Python TCP listener (:9101..9104) for USB & LAN TCP fallback
            self._tcp_thread = threading.Thread(
                target=self._tcp_relay_loop,
                name=f"OmniCam-TcpRelay-CAM{self.slot_id}",
                daemon=True,
            )
            self._tcp_thread.start()

            # When Wi-Fi SRT is requested, also run the zero-decode SRT->UDP bridge (:9001..9004 -> :9211..9214)
            if transport == "srt" and self.hw_caps.get("ffmpeg_available"):
                self._srt_thread = threading.Thread(
                    target=self._srt_relay_loop,
                    name=f"OmniCam-SrtRelay-CAM{self.slot_id}",
                    daemon=True,
                )
                self._srt_thread.start()

            # Start background decoder immediately if Spout2 is active OR a browser tab is already watching
            if self._needs_decoder_locked() and not self.standby:
                self._ensure_preview_decoder_locked()

        logger.info(
            "CAM %d Zero-Decode Raw MPEG-TS Relay ONLINE (TCP :%d%s -> OBS UDP :%d, Spout2=%s, Browsers=%d)",
            self.slot_id,
            self.tcp_port,
            f" + SRT :{self.srt_port}" if transport == "srt" else "",
            self.obs_udp_port,
            self._spout_active,
            self._preview_consumers,
        )
        return True

    def update_codec_and_restart_preview(self, codec: str) -> None:
        """Update codec metadata and restart ONLY the background decoder if active (zero OBS UDP drop!)."""
        with self._lock:
            self._active_codec = codec
            if not self._relay_running:
                return
            if self._needs_decoder_locked() and not self.standby:
                self._stop_preview_decoder_locked()
                self._ensure_preview_decoder_locked()
            else:
                self.decoder_mode = f"PASS-THROUGH ({codec.upper()})"

    def restart_ingest(
        self,
        transport: Optional[str] = None,
        codec: Optional[str] = None,
        width: Optional[int] = None,
        height: Optional[int] = None,
    ) -> bool:
        target_transport = transport or self._active_transport or "srt"
        target_codec = codec or self._active_codec or "h264"
        # If transport did not change and relay is already alive, keep OBS UDP pass-through uninterrupted!
        if self._relay_running and target_transport == self._active_transport:
            self.update_codec_and_restart_preview(target_codec)
            return True
        return self.start_ingest(
            transport=target_transport,
            codec=target_codec,
            width=width or self._preview_width,
            height=height or self._preview_height,
        )

    def _fanout_ts_datagram(self, data: bytes) -> None:
        """Forward a 1,316-byte MPEG-TS datagram immediately with ZERO buffering or decoding."""
        send_sock = self._udp_send_sock
        if send_sock is None or not data:
            return
        try:
            send_sock.sendto(data, ("127.0.0.1", self.obs_udp_port))
        except OSError:
            pass
        if self._is_program_slot_fn():
            try:
                send_sock.sendto(data, ("127.0.0.1", OBS_UDP_BASE_PORT))
            except OSError:
                pass
        if (self._spout_active or self._preview_consumers > 0) and not self.standby:
            try:
                send_sock.sendto(data, ("127.0.0.1", self.preview_udp_port))
            except OSError:
                pass

        now = time.monotonic()
        nbytes = len(data)
        self.obs_udp_packets_sent += 1
        self.obs_udp_bytes_sent += nbytes
        self.last_packet_ts = now
        self._bw_window_bytes += nbytes
        elapsed = now - self._bw_window_start
        if elapsed >= 1.0:
            self.measured_bitrate_mbps = (self._bw_window_bytes * 8.0) / (elapsed * 1_000_000.0)
            self._bw_window_bytes = 0
            self._bw_window_start = now

    def _tcp_relay_loop(self) -> None:
        """Pure-Python zero-decode TCP (:910N) -> MPEG-TS 1,316B aligned UDP (:920N) relay."""
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 2 * 1024 * 1024)
        except OSError:
            pass
        try:
            srv.bind(("0.0.0.0", self.tcp_port))
            srv.listen(2)
            srv.settimeout(0.5)
        except OSError as exc:
            logger.warning("CAM %d TCP pass-through listener failed to bind port %d: %s", self.slot_id, self.tcp_port, exc)
            srv.close()
            return

        self._tcp_server_sock = srv
        try:
            while not self._relay_stop.is_set():
                try:
                    conn, addr = srv.accept()
                except socket.timeout:
                    continue
                except OSError:
                    if self._relay_stop.is_set():
                        break
                    continue

                logger.info("CAM %d TCP stream connected from %s:%d", self.slot_id, addr[0], addr[1])
                try:
                    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    conn.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 512 * 1024)
                except OSError:
                    pass
                conn.settimeout(1.0)

                # Peek first 4 bytes to auto-detect Iriun-grade Raw H.264 ('OMNI') vs legacy MPEG-TS (0x47)
                buf = bytearray()
                try:
                    while len(buf) < 4 and not self._relay_stop.is_set():
                        try:
                            chunk = conn.recv(65536)
                        except socket.timeout:
                            continue
                        except OSError:
                            break
                        if not chunk:
                            break
                        buf.extend(chunk)

                    if len(buf) >= 4 and bytes(buf[:4]) == OMNI_RAW_MAGIC and av is not None:
                        self._handle_raw_omni_stream(conn, buf)
                        continue

                    while not self._relay_stop.is_set():
                        if not buf:
                            try:
                                chunk = conn.recv(65536)
                            except socket.timeout:
                                continue
                            except OSError:
                                break
                            if not chunk:
                                break
                            buf.extend(chunk)

                        # Align cleanly to MPEG-TS 0x47 sync byte on 188-byte boundaries
                        while len(buf) >= TS_PACKET_SIZE:
                            if buf[0] != 0x47:
                                sync_idx = buf.find(b"\x47")
                                if sync_idx < 0:
                                    buf.clear()
                                    break
                                del buf[:sync_idx]
                                if len(buf) < TS_PACKET_SIZE:
                                    break

                            if len(buf) >= UDP_CHUNK_SIZE:
                                self._fanout_ts_datagram(bytes(buf[:UDP_CHUNK_SIZE]))
                                del buf[:UDP_CHUNK_SIZE]
                            else:
                                # Flush remaining whole 188-byte TS packets immediately for zero latency
                                full_ts_bytes = (len(buf) // TS_PACKET_SIZE) * TS_PACKET_SIZE
                                if full_ts_bytes > 0:
                                    self._fanout_ts_datagram(bytes(buf[:full_ts_bytes]))
                                    del buf[:full_ts_bytes]
                                break

                        # Read next TCP chunk
                        try:
                            chunk = conn.recv(65536)
                        except socket.timeout:
                            continue
                        except OSError:
                            break
                        if not chunk:
                            break
                        buf.extend(chunk)
                finally:
                    try:
                        conn.close()
                    except Exception:
                        pass
        finally:
            try:
                srv.close()
            except Exception:
                pass
            if self._tcp_server_sock is srv:
                self._tcp_server_sock = None

    def _srt_relay_loop(self) -> None:
        """Zero-decode SRT (:900N) -> local UDP (:921N) -> fan-out (:920N / :9200 / :922N)."""
        recv_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        recv_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            recv_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
        except OSError:
            pass
        _disable_win_udp_connreset(recv_sock)
        try:
            recv_sock.bind(("127.0.0.1", self.obs_udp_internal_port))
            recv_sock.settimeout(0.3)
        except OSError as exc:
            logger.warning("CAM %d SRT relay port %d bind failed: %s", self.slot_id, self.obs_udp_internal_port, exc)
            recv_sock.close()
            return

        def _udp_pump() -> None:
            while not self._relay_stop.is_set():
                try:
                    data, _ = recv_sock.recvfrom(65535)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if data:
                    self._fanout_ts_datagram(data)

        pump_thread = threading.Thread(
            target=_udp_pump,
            name=f"OmniCam-SrtUdpPump-CAM{self.slot_id}",
            daemon=True,
        )
        pump_thread.start()

        try:
            while not self._relay_stop.is_set():
                cmd = self.build_srt_passthrough_command()
                try:
                    proc = subprocess.Popen(
                        cmd,
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.PIPE,
                        creationflags=SUBPROCESS_NO_WINDOW,
                    )
                    self._srt_proc = proc
                    assert proc.stderr is not None
                    err_lines: Deque[str] = deque(maxlen=10)
                    for raw in iter(proc.stderr.readline, b""):
                        if self._relay_stop.is_set():
                            break
                        line = raw.decode("utf-8", errors="ignore").strip()
                        if line:
                            err_lines.append(line)
                    rc = proc.wait(timeout=2)
                    if rc != 0 and not self._relay_stop.is_set() and err_lines:
                        logger.debug("CAM %d SRT pass-through bridge restarted (rc=%d): %s", self.slot_id, rc, err_lines[-1][:180])
                except Exception as exc:
                    if not self._relay_stop.is_set():
                        logger.warning("CAM %d SRT pass-through error: %s", self.slot_id, exc)
                finally:
                    self._terminate_proc_ref("_srt_proc")

                if not self._relay_stop.is_set():
                    time.sleep(0.35)
        finally:
            try:
                recv_sock.close()
            except Exception:
                pass
            pump_thread.join(timeout=1.0)

    def _handle_raw_omni_stream(self, conn: socket.socket, initial_buf: bytearray) -> None:
        """Iriun-grade Ultra-Low-Latency Raw H.264/HEVC receiver & in-process PyAV SLICE decoder.

        - Zero MPEG-TS container, zero SRT jitter buffer, zero FFmpeg subprocesses, zero Windows pipes!
        - `thread_type='SLICE'` + `flags='low_delay'` -> 0-frame decoder buffering!
        - Direct C `libswscale` RGBA output -> zero-copy `SpoutGL.sendImage()`!
        - Live-edge backlog catch-up: if newer packets are already waiting in the socket, skips RGBA
          conversion on stale intermediate frames while keeping H.264 reference state 100% intact,
          so delay can NEVER accumulate even under heavy CPU load.
        """
        logger.info("CAM %d ULTRA-LOW-LATENCY OMNI-RAW stream active (in-process PyAV 0-frame-delay -> Spout2)", self.slot_id)
        with self._lock:
            self._raw_omni_active = True
            self._stop_preview_decoder_locked()

        buf = initial_buf
        header_size = OMNI_RAW_HEADER_STRUCT.size
        dec: Any = None
        dec_codec_name: Optional[str] = None
        cached_config: Optional[bytes] = None
        skipped_rgba = 0

        def _ensure_bytes(needed: int) -> bool:
            while len(buf) < needed and not self._relay_stop.is_set():
                try:
                    chunk = conn.recv(65536)
                except socket.timeout:
                    continue
                except OSError:
                    return False
                if not chunk:
                    return False
                buf.extend(chunk)
            return len(buf) >= needed

        def _open_decoder(codec_name: str) -> Any:
            ctx = av.CodecContext.create(codec_name, "r")
            ctx.thread_type = "SLICE"  # CRITICAL: SLICE (never FRAME!) = 0 buffered frames!
            ctx.thread_count = 2       # Optimal for 4 concurrent cameras (8 total threads instead of 16 thrashing CPU)
            ctx.options = {"flags": "low_delay", "flags2": "fast"}
            ctx.open()
            return ctx

        try:
            while not self._relay_stop.is_set():
                if not _ensure_bytes(header_size):
                    break

                # Re-sync to 'OMNI' magic if ever misaligned
                if buf[:4] != OMNI_RAW_MAGIC:
                    idx = buf.find(OMNI_RAW_MAGIC)
                    if idx < 0:
                        del buf[:-3]
                        continue
                    del buf[:idx]
                    if not _ensure_bytes(header_size):
                        break

                magic, flags, payload_len, pts_us = OMNI_RAW_HEADER_STRUCT.unpack_from(buf, 0)
                del buf[:header_size]
                if payload_len <= 0 or payload_len > 8_000_000:
                    logger.warning("CAM %d OMNI-RAW invalid frame length %d; closing to resync.", self.slot_id, payload_len)
                    break

                if not _ensure_bytes(payload_len):
                    break
                payload = bytes(buf[:payload_len])
                del buf[:payload_len]

                # Update live bitrate telemetry
                now = time.monotonic()
                self.last_packet_ts = now
                self.obs_udp_packets_sent += 1
                self.obs_udp_bytes_sent += payload_len
                self._bw_window_bytes += payload_len
                elapsed = now - self._bw_window_start
                if elapsed >= 1.0:
                    self.measured_bitrate_mbps = (self._bw_window_bytes * 8.0) / (elapsed * 1_000_000.0)
                    self._bw_window_bytes = 0
                    self._bw_window_start = now

                is_key = bool(flags & OMNI_FLAG_KEYFRAME)
                is_cfg = bool(flags & OMNI_FLAG_CONFIG)
                is_hevc = bool(flags & OMNI_FLAG_HEVC)
                wanted_codec = "hevc" if is_hevc else "h264"

                if is_cfg:
                    cached_config = payload
                    if dec is not None and dec_codec_name != wanted_codec:
                        try:
                            dec.close()
                        except Exception:
                            pass
                        dec = None
                    if dec is None:
                        dec = _open_decoder(wanted_codec)
                        dec_codec_name = wanted_codec
                    try:
                        dec.decode(av.Packet(payload))
                    except Exception:
                        pass
                    continue

                if dec is None or dec_codec_name != wanted_codec:
                    if dec is not None:
                        try:
                            dec.close()
                        except Exception:
                            pass
                    dec = _open_decoder(wanted_codec)
                    dec_codec_name = wanted_codec

                # Prepend cached SPS/PPS to IDR if encoder omitted inline headers
                nal_bytes = payload
                if is_key and cached_config and not payload.startswith(cached_config):
                    nal_bytes = cached_config + payload

                try:
                    pkt = av.Packet(nal_bytes)
                    pkt.pts = pts_us
                    frames = dec.decode(pkt)
                except Exception:
                    continue

                if not frames:
                    continue

                # Live-edge catch-up: only skip YUV->RGBA conversion when an ENTIRE newer OMNI frame
                # is already buffered in RAM (never drop a good frame just because a partial TCP segment arrived!)
                has_complete_newer_frame = False
                if len(buf) >= header_size and buf[:4] == OMNI_RAW_MAGIC:
                    _, _, next_len, _ = OMNI_RAW_HEADER_STRUCT.unpack_from(buf, 0)
                    if 0 < next_len <= 8_000_000 and len(buf) >= (header_size + next_len):
                        has_complete_newer_frame = True

                if has_complete_newer_frame and skipped_rgba < 3:
                    # Skip expensive YUV->RGBA copy on genuinely stale frame so we snap immediately to live edge!
                    skipped_rgba += 1
                    continue

                skipped_rgba = 0
                latest_frame = frames[-1]
                rgba = latest_frame.to_ndarray(format="rgba")
                self.active_decoder_backend = "PyAV-0LAG"
                self.inject_rgba_frame(rgba, source_mode=f"DIRECT-0LAG ({wanted_codec.upper()})")
        finally:
            if dec is not None:
                try:
                    dec.close()
                except Exception:
                    pass
            with self._lock:
                self._raw_omni_active = False
            logger.info("CAM %d OMNI-RAW stream closed.", self.slot_id)

    # --- Secondary Independent Background Decoder (60fps Spout2 OR On-Demand 480p@15fps Web Preview) ---

    def _ensure_preview_decoder_locked(self) -> None:
        if self._raw_omni_active:
            return
        if not self.hw_caps.get("ffmpeg_available"):
            return
        if self._preview_thread is not None and self._preview_thread.is_alive():
            return
        self._preview_stop.clear()
        codec = self._active_codec
        width, height, fps = self._target_decode_profile_locked()
        for_spout = self._spout_active
        self._decoder_running_for_spout = for_spout
        self._preview_thread = threading.Thread(
            target=self._preview_decode_loop,
            args=(codec, width, height, fps, for_spout),
            name=f"OmniCam-Decode{'Spout' if for_spout else 'Prev'}-CAM{self.slot_id}",
            daemon=True,
        )
        self._preview_thread.start()

    def _stop_preview_decoder_locked(self) -> None:
        self._preview_stop.set()
        self._terminate_proc_ref("_preview_proc")
        t = self._preview_thread
        self._preview_thread = None
        self._decoder_running_for_spout = False
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=1.5)

    def _preview_decode_loop(self, codec: str, width: int, height: int, preview_fps: int, for_spout: bool = False) -> None:
        frame_bytes = width * height * 3
        chain = self.get_decoder_chain_for_codec(codec)
        chain_idx = 0
        stall_timeout_sec = 4.0
        udp_input = (
            f"udp://127.0.0.1:{self.preview_udp_port}"
            f"?pkt_size=1316&fifo_size=262144&overrun_nonfatal=1&timeout=2000000"
        )

        while not self._preview_stop.is_set() and not self._relay_stop.is_set():
            backend = chain[min(chain_idx, len(chain) - 1)]
            self.active_decoder_backend = backend
            tag = f"SPOUT {height}p{preview_fps}" if for_spout else f"480p{preview_fps}"
            mode_label = f"{backend} ({codec.upper()}) • {tag}"
            cmd = self.build_ffmpeg_command(
                transport="udp",
                codec=codec,
                width=width,
                height=height,
                decoder_backend=backend,
                input_url_override=udp_input,
                preview_fps=preview_fps,
            )

            logger.info("CAM %d starting decoupled background decoder [%s]", self.slot_id, mode_label)
            frames_decoded = 0
            stderr_lines: Deque[str] = deque(maxlen=20)
            last_decoded_ref = [0.0]
            proc_done = threading.Event()
            stalled_flag = [False]

            def _drain_stderr(pipe: Any) -> None:
                try:
                    for raw_line in iter(pipe.readline, b""):
                        line = raw_line.decode("utf-8", errors="ignore").strip()
                        if line:
                            stderr_lines.append(line)
                except Exception:
                    pass

            def _stall_watchdog(target_proc: subprocess.Popen) -> None:
                while not proc_done.wait(timeout=0.5):
                    if self._preview_stop.is_set() or self._relay_stop.is_set() or target_proc.poll() is not None:
                        return
                    last_ts = last_decoded_ref[0]
                    # Only treat as stalled if raw packets ARE arriving on the relay while preview outputs 0 frames
                    relay_active = (time.monotonic() - self.last_packet_ts) < 1.5
                    if relay_active and last_ts > 0.0 and (time.monotonic() - last_ts) > stall_timeout_sec:
                        stalled_flag[0] = True
                        try:
                            target_proc.terminate()
                        except Exception:
                            pass
                        return

            try:
                proc = subprocess.Popen(
                    cmd,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    bufsize=frame_bytes,
                    creationflags=SUBPROCESS_NO_WINDOW,
                )
                self._preview_proc = proc
                assert proc.stdout is not None
                assert proc.stderr is not None

                stderr_thread = threading.Thread(
                    target=_drain_stderr,
                    args=(proc.stderr,),
                    name=f"OmniCam-PrevErr-CAM{self.slot_id}",
                    daemon=True,
                )
                stderr_thread.start()

                watchdog_thread = threading.Thread(
                    target=_stall_watchdog,
                    args=(proc,),
                    name=f"OmniCam-PrevWd-CAM{self.slot_id}",
                    daemon=True,
                )
                watchdog_thread.start()

                while not self._preview_stop.is_set() and not self._relay_stop.is_set():
                    raw = proc.stdout.read(frame_bytes)
                    if not raw or len(raw) < frame_bytes:
                        break
                    rgb = np.frombuffer(raw, dtype=np.uint8).reshape((height, width, 3))
                    self.inject_rgb_frame(rgb, source_mode=mode_label)
                    frames_decoded += 1
                    last_decoded_ref[0] = time.monotonic()

                proc_done.set()
                rc = proc.wait(timeout=2)
                stderr_thread.join(timeout=0.5)
                err = " | ".join(stderr_lines).strip()

                if rc != 0 and frames_decoded == 0 and not stalled_flag[0] and not self._preview_stop.is_set():
                    err_low = err.lower()
                    is_hw_decoder_failure = any(
                        tok in err_low
                        for tok in (
                            "cuda", "cuvid", "nvdec", "qsv", "d3d11", "dxva",
                            "vaapi", "videotoolbox", "cannot load", "device creation failed",
                            "hardware", "unsupported",
                        )
                    )
                    if is_hw_decoder_failure and chain_idx < len(chain) - 1:
                        next_backend = chain[chain_idx + 1]
                        logger.warning(
                            "CAM %d preview decoder %s failed (%s); stepping down to %s.",
                            self.slot_id,
                            backend,
                            err[:200],
                            next_backend,
                        )
                        chain_idx += 1
                        continue
            except Exception as exc:
                proc_done.set()
                if not self._preview_stop.is_set():
                    logger.warning("CAM %d preview worker error: %s", self.slot_id, exc)
            finally:
                proc_done.set()
                self._terminate_proc_ref("_preview_proc")

            if not self._preview_stop.is_set() and not self._relay_stop.is_set():
                time.sleep(0.4)

    def _terminate_proc_ref(self, attr_name: str) -> None:
        proc = getattr(self, attr_name, None)
        setattr(self, attr_name, None)
        if proc is not None and proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=1.5)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def stop_ingest(self) -> None:
        self._relay_stop.set()
        self._relay_running = False
        with self._lock:
            if self._preview_idle_timer is not None:
                self._preview_idle_timer.cancel()
                self._preview_idle_timer = None
            self._stop_preview_decoder_locked()

        self._terminate_proc_ref("_srt_proc")

        srv = self._tcp_server_sock
        self._tcp_server_sock = None
        if srv is not None:
            try:
                srv.close()
            except Exception:
                pass

        if self._tcp_thread and self._tcp_thread.is_alive():
            self._tcp_thread.join(timeout=1.5)
        self._tcp_thread = None

        if self._srt_thread and self._srt_thread.is_alive():
            self._srt_thread.join(timeout=1.5)
        self._srt_thread = None

        send_sock = self._udp_send_sock
        self._udp_send_sock = None
        if send_sock is not None:
            try:
                send_sock.close()
            except Exception:
                pass


class StreamManager:
    """Coordinates all 4 camera zero-decode relays, independent Spout2 60fps decoders,
    shared latest_frames buffer, and active_browsers viewer tracking."""

    def __init__(self, hw_caps: Optional[Dict[str, Any]] = None) -> None:
        self.hw_caps: Dict[str, Any] = hw_caps or detect_hardware_capabilities()
        self.nvdec_caps = self.hw_caps  # Backwards-compatible alias
        self._program_slot_provider: Callable[[], int] = lambda: 1
        self._program_preview_consumers: int = 0
        self._program_preview_slot: int = 1
        self._feed_lock = threading.Lock()
        self.latest_frames: Dict[int, np.ndarray] = {}
        self.active_browsers: Set[str] = set()
        self.spout_frame_event = threading.Event()
        self._spout_demand: bool = False
        self.workers: Dict[int, CameraStreamWorker] = {
            slot_id: CameraStreamWorker(
                slot_id,
                self.hw_caps,
                is_program_slot_fn=lambda sid=slot_id: self._program_slot_provider() == sid,
                shared_frames=self.latest_frames,
                frame_notify_event=self.spout_frame_event,
            )
            for slot_id in range(1, MAX_SLOTS + 1)
        }

    def set_spout_demand(self, enabled: bool) -> None:
        """Decoupled Spout2 demand switch: keeps 60fps background decoding active across all 4 cameras
        even when len(active_browsers) == 0."""
        self._spout_demand = enabled
        for worker in self.workers.values():
            worker.set_spout_active(enabled)

    def register_browser(self, client_id: str, feed: str) -> None:
        with self._feed_lock:
            self.active_browsers.add(client_id)
        self.acquire_preview_feed(feed)

    def unregister_browser(self, client_id: str, feed: str) -> None:
        with self._feed_lock:
            self.active_browsers.discard(client_id)
        self.release_preview_feed(feed)

    def get_active_browser_count(self) -> int:
        with self._feed_lock:
            return len(self.active_browsers)

    def set_program_slot_provider(self, provider: Callable[[], int]) -> None:
        self._program_slot_provider = provider
        self._program_preview_slot = provider()

    def notify_program_slot_changed(self, new_program_slot: int) -> None:
        """Transfer active 'program' preview demand cleanly when the user switches Program."""
        with self._feed_lock:
            old_slot = self._program_preview_slot
            self._program_preview_slot = new_program_slot
            count = self._program_preview_consumers
        if count > 0 and old_slot != new_program_slot:
            for _ in range(count):
                if old_slot in self.workers:
                    self.workers[old_slot].release_preview_consumer()
                if new_program_slot in self.workers:
                    self.workers[new_program_slot].acquire_preview_consumer()

    def acquire_preview_feed(self, feed: str) -> None:
        if feed == "program":
            with self._feed_lock:
                self._program_preview_consumers += 1
                slot_id = self._program_slot_provider()
                self._program_preview_slot = slot_id
            if slot_id in self.workers:
                self.workers[slot_id].acquire_preview_consumer()
            return
        slot_id = int(feed.split("_")[1]) if feed.startswith("cam_") else int(feed)
        if slot_id in self.workers:
            self.workers[slot_id].acquire_preview_consumer()

    def release_preview_feed(self, feed: str) -> None:
        if feed == "program":
            with self._feed_lock:
                if self._program_preview_consumers > 0:
                    self._program_preview_consumers -= 1
                slot_id = self._program_preview_slot
            if slot_id in self.workers:
                self.workers[slot_id].release_preview_consumer()
            return
        slot_id = int(feed.split("_")[1]) if feed.startswith("cam_") else int(feed)
        if slot_id in self.workers:
            self.workers[slot_id].release_preview_consumer()

    def get_worker(self, slot_id: int) -> CameraStreamWorker:
        return self.workers[slot_id]

    def get_active_decoder_name(self) -> str:
        for worker in self.workers.values():
            if worker.decoder_mode not in ("OFFLINE", "STANDBY", "SIM") and not worker.decoder_mode.startswith("PASS-THROUGH"):
                return worker.active_decoder_backend
        return str(self.hw_caps.get("active_decoder", "CPU"))

    def get_hardware_summary(self) -> Dict[str, Any]:
        summary = dict(self.hw_caps)
        summary["active_decoder"] = self.get_active_decoder_name()
        summary["preview_decoders_running"] = sum(
            1 for w in self.workers.values() if w.is_preview_decoder_active()
        )
        summary["active_browsers"] = self.get_active_browser_count()
        summary["spout_demand"] = self._spout_demand
        return summary

    def get_frame_jpeg(self, slot_id: int) -> Tuple[bytes, int]:
        return self.workers[slot_id].get_jpeg()

    def get_frame_rgb(self, slot_id: int) -> Tuple[np.ndarray, int]:
        return self.workers[slot_id].get_rgb()

    def shutdown(self) -> None:
        for worker in self.workers.values():
            worker.stop_ingest()
