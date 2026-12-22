"""OBS Studio Output Manager: Native Spout2 (GPU/RAM) + Zero-Plugin Clean Feeds (MJPEG & Browser Source)."""

from __future__ import annotations

import asyncio
import logging
import threading
import time
from typing import Any, AsyncIterator, Dict, List, Optional

import numpy as np

from .config import HTTP_PORT, MAX_SLOTS, OBS_UDP_BASE_PORT, PREVIEW_TARGET_FPS, SPOUT_MODE
from .stream_manager import StreamManager
from .switcher import CameraSwitcher

logger = logging.getLogger("omnicam.obs")


def format_obs_udp_url(port: int) -> str:
    """Return a zero-latency local UDP/MPEG-TS URL formatted for OBS Studio Media Source."""
    return f"udp://127.0.0.1:{port}?fifo_size=5000000&overrun_nonfatal=1"


class OBSOutputManager:
    """Exports OmniCam_Program and OmniCam_CAM1..4 via Spout2 (if installed) and HTTP/WS clean feeds."""

    def __init__(self, stream_manager: StreamManager, switcher: CameraSwitcher) -> None:
        self.stream_manager = stream_manager
        self.switcher = switcher
        self.is_integrated_gpu = not bool(stream_manager.hw_caps.get("has_nvidia", False))
        self.spout_available = False
        self.spout_active = False
        self._spout_senders: Dict[str, Any] = {}
        self._spout_registered: List[str] = []
        self._spout_thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()
        self.stream_manager.set_program_slot_provider(lambda: self.switcher.state.program_slot)
        self._init_spout_probe()

    def should_autostart_spout(self) -> bool:
        """Auto-start Spout2 on discrete GPUs (RTX/NVDEC); keep off by default on iGPU unless OMNICAM_ENABLE_SPOUT=1."""
        if not self.spout_available:
            return False
        if SPOUT_MODE in ("0", "false", "off", "no"):
            return False
        if SPOUT_MODE in ("1", "true", "on", "yes"):
            return True
        return not self.is_integrated_gpu

    def set_spout_enabled(self, enabled: bool) -> Dict[str, Any]:
        if enabled:
            started = self.start_spout()
            return {"active": self.spout_active, "started": started, "available": self.spout_available}
        self.stop_spout()
        return {"active": self.spout_active, "started": False, "available": self.spout_available}

    def _init_spout_probe(self) -> None:
        try:
            import SpoutGL  # type: ignore  # noqa: F401
            from OpenGL import GL  # type: ignore  # noqa: F401

            self.spout_available = True
        except Exception as exc:
            logger.info("Spout2 runtime probe unavailable (%s); using UDP/Browser/MJPEG feeds.", exc)
            self.spout_available = False

    def start_spout(self) -> bool:
        """Start independent Spout2 60fps publishing loop for Program + CAM 1–4 (decoupled from Web Browser)."""
        if not self.spout_available or self.spout_active:
            return False

        self._stop_event.clear()
        self.stream_manager.set_spout_demand(True)
        self._spout_thread = threading.Thread(
            target=self._spout_loop,
            name="OmniCam-Spout2",
            daemon=True,
        )
        self._spout_thread.start()
        self.spout_active = True
        logger.info("Spout2 decoupled 60fps exporter started (OmniCam_Program, OmniCam_CAM1..4 — independent of Web Browser)")
        return True

    def _spout_loop(self) -> None:
        try:
            import SpoutGL  # type: ignore
            from OpenGL import GL  # type: ignore
        except Exception as exc:
            logger.warning("Spout2 runtime dependencies unavailable (%s); continuing with OBS UDP/Browser/MJPEG feeds.", exc)
            self.spout_active = False
            return

        feed_names = ["OmniCam_Program"] + [f"OmniCam_CAM{i}" for i in range(1, MAX_SLOTS + 1)]
        senders: Dict[str, Any] = {}
        last_seqs: Dict[str, int] = {}
        last_sent_ts: Dict[str, float] = {}
        rgba_cache: Dict[str, np.ndarray] = {}
        gl_owner: Any = None

        def _to_rgba(key: str, frame: np.ndarray) -> np.ndarray:
            # Zero-copy fast path: in-process PyAV decoder already produces contiguous (H, W, 4) RGBA!
            if frame.ndim == 3 and frame.shape[2] == 4:
                return frame if frame.flags["C_CONTIGUOUS"] else np.ascontiguousarray(frame)
            h, w, _ = frame.shape
            buf = rgba_cache.get(key)
            if buf is None or buf.shape[0] != h or buf.shape[1] != w:
                buf = np.empty((h, w, 4), dtype=np.uint8)
                buf[:, :, 3] = 255
                rgba_cache[key] = buf
            buf[:, :, :3] = frame
            return buf

        try:
            # Create a real OpenGL context on this dedicated Spout2 thread (required by SpoutGL/DX11 interop;
            # without createOpenGL(), sendImage fails silently and OBS sees zero senders).
            gl_owner = SpoutGL.SpoutSender()
            if not gl_owner.createOpenGL():
                logger.error("Spout2 failed to initialize OpenGL context via SpoutSender.createOpenGL().")
                self.spout_active = False
                return

            gl_owner.setSenderName(feed_names[0])
            senders[feed_names[0]] = gl_owner
            last_seqs[feed_names[0]] = -1
            last_sent_ts[feed_names[0]] = 0.0

            for name in feed_names[1:]:
                sender = SpoutGL.SpoutSender()
                sender.setSenderName(name)
                senders[name] = sender
                last_seqs[name] = -1
                last_sent_ts[name] = 0.0

            # Push initial frames immediately so OBS Spout2 Capture sees OmniCam_Program & OmniCam_CAM1..4 right away
            init_ok = 0
            prog_slot = self.switcher.state.program_slot
            for slot_id in range(1, MAX_SLOTS + 1):
                rgb, seq = self.stream_manager.get_frame_rgb(slot_id)
                h, w, _ = rgb.shape
                cam_name = f"OmniCam_CAM{slot_id}"
                rgba = _to_rgba(cam_name, rgb)
                if senders[cam_name].sendImage(rgba, w, h, GL.GL_RGBA, False, 0):
                    init_ok += 1
                    last_seqs[cam_name] = seq
                    last_sent_ts[cam_name] = time.monotonic()
                if slot_id == prog_slot:
                    prog_rgba = _to_rgba("OmniCam_Program", rgb)
                    if senders["OmniCam_Program"].sendImage(prog_rgba, w, h, GL.GL_RGBA, False, 0):
                        init_ok += 1
                        last_seqs["OmniCam_Program"] = (slot_id * 1_000_000_000) + seq
                        last_sent_ts["OmniCam_Program"] = time.monotonic()

            try:
                probe_rx = SpoutGL.SpoutReceiver()
                self._spout_registered = [n for n in probe_rx.getSenderList() if n.startswith("OmniCam_")]
            except Exception:
                self._spout_registered = list(feed_names)

            logger.info(
                "Spout2 OpenGL context ready (GLDX=%s, initial_frames=%d/%d); registered OBS senders: %s",
                gl_owner.isGLDXReady(),
                init_ok,
                len(feed_names),
                self._spout_registered,
            )

            while not self._stop_event.is_set():
                # Clear wakeup flag BEFORE scanning all 4 slots so a frame arriving mid-scan is NEVER missed!
                self.stream_manager.spout_frame_event.clear()
                prog_slot = self.switcher.state.program_slot
                now = time.monotonic()
                sent_any = False

                for slot_id in range(1, MAX_SLOTS + 1):
                    rgb, seq = self.stream_manager.get_frame_rgb(slot_id)
                    if rgb is None or rgb.ndim != 3:
                        continue
                    h, w, _ = rgb.shape
                    cam_name = f"OmniCam_CAM{slot_id}"
                    # Re-publish at least every 1.0s on static slates so OBS keeps senders alive in dropdown
                    if seq != last_seqs[cam_name] or (now - last_sent_ts[cam_name]) >= 1.0:
                        rgba = _to_rgba(cam_name, rgb)
                        senders[cam_name].sendImage(rgba, w, h, GL.GL_RGBA, False, 0)
                        last_seqs[cam_name] = seq
                        last_sent_ts[cam_name] = now
                        sent_any = True

                    if slot_id == prog_slot:
                        prog_seq = (slot_id * 1_000_000_000) + seq
                        if prog_seq != last_seqs["OmniCam_Program"] or (now - last_sent_ts["OmniCam_Program"]) >= 1.0:
                            prog_rgba = _to_rgba("OmniCam_Program", rgb)
                            senders["OmniCam_Program"].sendImage(prog_rgba, w, h, GL.GL_RGBA, False, 0)
                            last_seqs["OmniCam_Program"] = prog_seq
                            last_sent_ts["OmniCam_Program"] = now
                            sent_any = True

                # Event-driven wake: immediately pushes decoded frames at full 60fps with near-0% idle CPU
                if not sent_any:
                    self.stream_manager.spout_frame_event.wait(timeout=0.008)
        except Exception as exc:
            logger.exception("Spout2 loop stopped due to error: %s", exc)
        finally:
            for sender in senders.values():
                try:
                    sender.releaseSender()
                except Exception:
                    pass
            if gl_owner is not None:
                try:
                    gl_owner.closeOpenGL()
                except Exception:
                    pass
            self._spout_registered = []
            self.spout_active = False

    def stop_spout(self) -> None:
        self._stop_event.set()
        self.stream_manager.spout_frame_event.set()
        self.stream_manager.set_spout_demand(False)
        if self._spout_thread and self._spout_thread.is_alive():
            self._spout_thread.join(timeout=1.5)
        self._spout_thread = None
        self.spout_active = False

    def get_feed_jpeg(self, feed: str) -> tuple[bytes, int]:
        if feed == "program":
            slot_id = self.switcher.state.program_slot
            jpeg, seq = self.stream_manager.get_frame_jpeg(slot_id)
            return jpeg, (slot_id * 1_000_000_000 + seq)
        if feed.startswith("cam_"):
            slot_id = int(feed.split("_")[1])
            return self.stream_manager.get_frame_jpeg(slot_id)
        slot_id = int(feed)
        return self.stream_manager.get_frame_jpeg(slot_id)

    async def mjpeg_stream(self, feed: str, target_fps: int = PREVIEW_TARGET_FPS) -> AsyncIterator[bytes]:
        """Yield multipart/x-mixed-replace JPEG frames (encodes JPEG ONLY while browser/VLC is connected)."""
        boundary = b"--omnicamframe\r\n"
        min_interval = 1.0 / max(1, target_fps)
        last_seq = -1
        last_send = 0.0
        client_id = f"mjpeg-{feed}-{id(asyncio.current_task())}-{time.monotonic_ns()}"

        self.stream_manager.register_browser(client_id, feed)
        try:
            while True:
                jpeg, seq = self.get_feed_jpeg(feed)
                now = time.monotonic()
                if seq != last_seq or (now - last_send) >= 0.75:
                    header = (
                        boundary
                        + b"Content-Type: image/jpeg\r\n"
                        + f"Content-Length: {len(jpeg)}\r\n\r\n".encode("ascii")
                    )
                    yield header + jpeg + b"\r\n"
                    last_seq = seq
                    last_send = now
                await asyncio.sleep(min_interval)
        finally:
            # Closing MJPEG client ONLY unregisters browser — NEVER stops ingest or Spout2!
            self.stream_manager.unregister_browser(client_id, feed)

    def get_obs_info(self, base_host: str = "127.0.0.1") -> Dict[str, Any]:
        base = f"http://{base_host}:{HTTP_PORT}"
        if not self.spout_available:
            spout_hint = "Optional: install SpoutGL + PyOpenGL (not needed when using Direct UDP/MPEG-TS)."
        elif self.spout_active:
            spout_hint = "Spout2 active — OmniCam_Program & OmniCam_CAM1..4 available in OBS Spout2 Capture."
        elif self.is_integrated_gpu:
            spout_hint = "Disabled by default on onboard/integrated GPU to save VRAM & power. Use Direct UDP/MPEG-TS above, or enable manually."
        else:
            spout_hint = "Paused — click Enable Spout2 if you prefer Spout2 over Direct UDP/MPEG-TS."

        return {
            "udp_streams": {
                "program": format_obs_udp_url(OBS_UDP_BASE_PORT),
                "cams": {
                    str(i): format_obs_udp_url(OBS_UDP_BASE_PORT + i)
                    for i in range(1, MAX_SLOTS + 1)
                },
                "input_format": "mpegts",
                "network_buffering_mb": 0,
                "hardware_decoding": True,
                "ffmpeg_options": "fflags=nobuffer flags=low_delay probesize=32 analyzeduration=0",
                "hint": (
                    "Zero-decode pass-through (~1% CPU, 0% GPU in PC Hub — ideal for PC & onboard-GPU laptops). "
                    "OBS → Add 'Media Source' → Uncheck 'Local File' → Paste URL & FFmpeg Options below."
                ),
                "setup_notes": [
                    "Input Format: mpegts",
                    "Network Buffering: 0 MB",
                    "Use hardware decoding when available: ON (D3D11VA / QSV / NVDEC)",
                    "FFmpeg Options: fflags=nobuffer flags=low_delay probesize=32 analyzeduration=0",
                ],
            },
            "spout2": {
                "available": self.spout_available,
                "active": self.spout_active,
                "integrated_gpu": self.is_integrated_gpu,
                "senders": ["OmniCam_Program"] + [f"OmniCam_CAM{i}" for i in range(1, MAX_SLOTS + 1)],
                "registered_senders": list(self._spout_registered),
                "hint": spout_hint,
            },
            "browser_sources": {
                "program": f"{base}/obs/program",
                "cams": {str(i): f"{base}/obs/cam/{i}" for i in range(1, MAX_SLOTS + 1)},
            },
            "mjpeg_streams": {
                "program": f"{base}/stream/program.mjpeg",
                "cams": {str(i): f"{base}/stream/cam/{i}.mjpeg" for i in range(1, MAX_SLOTS + 1)},
            },
        }
