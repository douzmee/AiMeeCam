"""OmniCam Hub Studio — Pro Broadcast Desktop Launcher (Modular Text-Only Controller).

Cleanly decoupled from `pc_hub` with ZERO video preview overhead:
  - Launches/stops `python -m pc_hub.launcher` as a managed subprocess (no server code mixed here).
  - STRICTLY TEXT/STATUS ONLY: NEVER decodes, fetches, or renders video frames/MJPEG/JPEG inside
    the Launcher so it consumes ~0% CPU and 0% GPU and never competes with OBS Studio.
  - Polls lightweight `/api/state` JSON every 1.5 seconds (1–2s interval) and only refreshes
    UI widgets when a new state snapshot arrives (zero redundant redraws).
  - Provides a 1-click Web Preview button with a clear CPU-saving notice reminding operators
    that closing the browser stops JPEG compression immediately while Spout2 stays live at 60fps.
  - Includes a collapsible Mini Log Console for live on-site troubleshooting.
"""

from __future__ import annotations

import json
import os
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
from pathlib import Path
from typing import Any, Dict, Optional

try:
    import customtkinter as ctk
except ImportError as exc:  # pragma: no cover
    raise SystemExit(
        "Missing dependency 'customtkinter'. Run: pip install customtkinter (or launch_studio.bat)"
    ) from exc


# --- Pro Broadcast Dark Palette ---
BG_ROOT = "#0B0F17"
BG_CARD = "#131926"
BG_CARD_ACTIVE = "#162033"
BG_PANEL = "#0F1420"
BORDER_SUBTLE = "#1E293B"
BORDER_PGM = "#EF4444"
BORDER_ONLINE = "#22C55E"
TEXT_PRIMARY = "#F8FAFC"
TEXT_MUTED = "#94A3B8"
TEXT_DIM = "#64748B"
ACCENT_BLUE = "#2563EB"
ACCENT_BLUE_HOVER = "#1D4ED8"
ACCENT_GREEN = "#16A34A"
ACCENT_GREEN_HOVER = "#15803D"
ACCENT_RED = "#DC2626"
ACCENT_RED_HOVER = "#B91C1C"
ACCENT_AMBER = "#D97706"

# Strict low-overhead polling intervals (Text/Status only — ZERO video preview)
STATE_POLL_INTERVAL_SEC = 1.5       # Poll /api/state every 1.5s (within 1–2s budget)
IDLE_POLL_INTERVAL_SEC = 2.0        # Even lighter 2.0s poll when server is stopped
UI_REFRESH_TICK_MS = 500            # Drain log queue at most 2x/sec; cards only update on new poll
MAX_LOG_LINES = 300                 # Cap textbox buffer so long live streams stay ultra-lightweight


def resolve_project_root() -> Path:
    """Resolve OmniCam workspace root whether running from source or a PyInstaller .exe."""
    if getattr(sys, "frozen", False):
        exe_dir = Path(sys.executable).resolve().parent
        # If packed into dist/OmniCam_Launcher.exe, check parent directory for pc_hub
        if (exe_dir / "pc_hub").is_dir():
            return exe_dir
        if (exe_dir.parent / "pc_hub").is_dir():
            return exe_dir.parent
        return exe_dir
    return Path(__file__).resolve().parent


def resolve_server_python(root: Path) -> str:
    """Prefer project .venv Python so pc_hub runs with exact SpoutGL / FastAPI dependencies."""
    candidates = [
        root / ".venv" / "Scripts" / "python.exe",
        root / ".venv" / "bin" / "python",
    ]
    for c in candidates:
        if c.is_file():
            return str(c)
    if not getattr(sys, "frozen", False):
        return sys.executable
    return "python"


class CameraSlotCard(ctk.CTkFrame):
    """Compact Pro Broadcast status card for a single camera slot (CAM 1..4)."""

    def __init__(self, master: Any, slot_id: int) -> None:
        super().__init__(
            master,
            fg_color=BG_CARD,
            corner_radius=12,
            border_width=1,
            border_color=BORDER_SUBTLE,
        )
        self.slot_id = slot_id
        self.grid_columnconfigure(0, weight=1)

        # Header row: CAM label + Tally + Status Dot
        hdr = ctk.CTkFrame(self, fg_color="transparent")
        hdr.grid(row=0, column=0, sticky="ew", padx=14, pady=(12, 4))
        hdr.grid_columnconfigure(1, weight=1)

        self.dot_label = ctk.CTkLabel(hdr, text="●", text_color=TEXT_DIM, font=ctk.CTkFont(size=14, weight="bold"))
        self.dot_label.grid(row=0, column=0, padx=(0, 6))

        self.title_label = ctk.CTkLabel(
            hdr,
            text=f"CAM {slot_id}",
            text_color=TEXT_PRIMARY,
            font=ctk.CTkFont(size=14, weight="bold"),
            anchor="w",
        )
        self.title_label.grid(row=0, column=1, sticky="w")

        self.status_badge = ctk.CTkLabel(
            hdr,
            text="OFFLINE",
            fg_color="#1E293B",
            text_color=TEXT_MUTED,
            corner_radius=6,
            padx=8,
            pady=2,
            font=ctk.CTkFont(size=11, weight="bold"),
        )
        self.status_badge.grid(row=0, column=2, sticky="e")

        # Device name & IP row
        self.device_label = ctk.CTkLabel(
            self,
            text="Waiting for phone...",
            text_color=TEXT_MUTED,
            font=ctk.CTkFont(size=12),
            anchor="w",
        )
        self.device_label.grid(row=1, column=0, sticky="ew", padx=14, pady=(0, 2))

        self.net_label = ctk.CTkLabel(
            self,
            text="IP: —   •   Spout2: OmniCam_CAM" + str(slot_id),
            text_color=TEXT_DIM,
            font=ctk.CTkFont(size=11),
            anchor="w",
        )
        self.net_label.grid(row=2, column=0, sticky="ew", padx=14, pady=(0, 8))

        # Metrics row (FPS, Bitrate, Temp/Battery)
        metrics = ctk.CTkFrame(self, fg_color=BG_PANEL, corner_radius=8)
        metrics.grid(row=3, column=0, sticky="ew", padx=12, pady=(0, 12))
        metrics.grid_columnconfigure((0, 1, 2), weight=1)

        self.fps_label = ctk.CTkLabel(
            metrics, text="0 fps", text_color=TEXT_PRIMARY, font=ctk.CTkFont(size=12, weight="bold")
        )
        self.fps_label.grid(row=0, column=0, pady=6)

        self.bitrate_label = ctk.CTkLabel(
            metrics, text="0.0 Mbps", text_color="#60A5FA", font=ctk.CTkFont(size=12, weight="bold")
        )
        self.bitrate_label.grid(row=0, column=1, pady=6)

        self.health_label = ctk.CTkLabel(
            metrics, text="--% • --°C", text_color=TEXT_MUTED, font=ctk.CTkFont(size=11)
        )
        self.health_label.grid(row=0, column=2, pady=6)

    def set_offline(self) -> None:
        self.configure(fg_color=BG_CARD, border_color=BORDER_SUBTLE)
        self.dot_label.configure(text_color=TEXT_DIM)
        self.status_badge.configure(text="OFFLINE", fg_color="#1E293B", text_color=TEXT_MUTED)
        self.device_label.configure(text="Waiting for phone...")
        self.net_label.configure(text=f"IP: —   •   Spout2: OmniCam_CAM{self.slot_id}")
        self.fps_label.configure(text="0 fps", text_color=TEXT_DIM)
        self.bitrate_label.configure(text="0.0 Mbps", text_color=TEXT_DIM)
        self.health_label.configure(text="--% • --°C", text_color=TEXT_DIM)

    def update_from_slot(self, slot: Dict[str, Any]) -> None:
        connected = bool(slot.get("connected", False))
        if not connected:
            self.set_offline()
            return

        tally = str(slot.get("tally", "idle")).lower()
        dev = slot.get("device") or {}
        tel = slot.get("telemetry") or {}
        name = dev.get("device_name") or f"Mobile {self.slot_id}"
        conn_type = str(tel.get("connection_type", "wifi")).upper()
        lan_ip = dev.get("lan_ip") or ("127.0.0.1" if conn_type == "USB" else "—")
        fps = float(tel.get("actual_fps", 0.0) or 0.0)
        mbps = float(tel.get("actual_bitrate_mbps", 0.0) or 0.0)
        bat = int(tel.get("battery_pct", 0) or 0)
        temp = float(tel.get("thermal_c", 0.0) or 0.0)
        dec = str(tel.get("decoder_mode", "LIVE"))

        is_pgm = tally == "program"
        self.configure(
            fg_color=BG_CARD_ACTIVE,
            border_color=BORDER_PGM if is_pgm else BORDER_ONLINE,
        )
        self.dot_label.configure(text_color=BORDER_PGM if is_pgm else BORDER_ONLINE)
        if is_pgm:
            self.status_badge.configure(text="● LIVE PGM", fg_color="#7F1D1D", text_color="#FCA5A5")
        else:
            self.status_badge.configure(text=f"ONLINE • {conn_type}", fg_color="#14532D", text_color="#86EFAC")

        self.device_label.configure(text=f"{name}  ({dec})")
        self.net_label.configure(text=f"IP: {lan_ip}   •   Spout2: OmniCam_CAM{self.slot_id}")
        self.fps_label.configure(text=f"{fps:.0f} fps", text_color="#4ADE80" if fps >= 50 else TEXT_PRIMARY)
        self.bitrate_label.configure(text=f"{mbps:.1f} Mbps", text_color="#60A5FA")
        self.health_label.configure(
            text=f"{bat}% • {temp:.1f}°C",
            text_color="#F87171" if temp > 42.0 else TEXT_MUTED,
        )


class OmniCamDesktopLauncher(ctk.CTk):
    """Standalone Pro Broadcast Controller for OmniCam Hub Server."""

    def __init__(self) -> None:
        super().__init__()
        ctk.set_appearance_mode("dark")
        ctk.set_default_color_theme("blue")

        self.project_root = resolve_project_root()
        self.server_python = resolve_server_python(self.project_root)
        self.server_proc: Optional[subprocess.Popen] = None
        self.active_port: int = int(os.environ.get("OMNICAM_PORT", "8765"))
        self.server_running: bool = False
        self.logs_visible: bool = False
        self.log_queue: "queue.Queue[str]" = queue.Queue(maxsize=400)
        self._stop_polling = threading.Event()
        self._latest_state: Optional[Dict[str, Any]] = None
        self._state_revision: int = 0
        self._rendered_revision: int = -1
        self._current_lan_ip: str = ""
        self._spout_active: bool = False
        self._spout_available: bool = False
        self._copy_feedback_until: float = 0.0

        self.title("OmniCam Hub Studio v1.4.0 — Broadcast Launcher")
        self.geometry("920x600")
        self.minsize(820, 520)
        self.configure(fg_color=BG_ROOT)
        self.protocol("WM_DELETE_WINDOW", self._on_close)

        self._build_ui()
        self._start_background_poller()
        self.after(150, self._drain_logs_and_refresh_ui)

    def _build_ui(self) -> None:
        self.grid_columnconfigure(0, weight=1)
        self.grid_rowconfigure(2, weight=1)

        # --- Top Broadcast Header Bar ---
        topbar = ctk.CTkFrame(self, fg_color=BG_CARD, corner_radius=0, height=68)
        topbar.grid(row=0, column=0, sticky="ew")
        topbar.grid_columnconfigure(1, weight=1)

        brand_box = ctk.CTkFrame(topbar, fg_color="transparent")
        brand_box.grid(row=0, column=0, sticky="w", padx=20, pady=14)

        ctk.CTkLabel(
            brand_box,
            text="OMNICAM HUB STUDIO",
            text_color=TEXT_PRIMARY,
            font=ctk.CTkFont(size=18, weight="bold"),
        ).grid(row=0, column=0, sticky="w")

        self.sub_info_label = ctk.CTkLabel(
            brand_box,
            text="Text-Only Telemetry (1.5s poll • No Video Preview • Zero OBS GPU/CPU Impact)",
            text_color=TEXT_MUTED,
            font=ctk.CTkFont(size=11),
        )
        self.sub_info_label.grid(row=1, column=0, sticky="w")

        # Live LAN IP Copy Pill + Server Status Lamp + Primary Start/Stop Button
        ctrl_box = ctk.CTkFrame(topbar, fg_color="transparent")
        ctrl_box.grid(row=0, column=2, sticky="e", padx=20, pady=14)

        self.btn_lan_ip = ctk.CTkButton(
            ctrl_box,
            text="LAN: —",
            width=155,
            height=32,
            corner_radius=8,
            fg_color="#1E293B",
            hover_color="#334155",
            text_color="#93C5FD",
            font=ctk.CTkFont(size=11, weight="bold"),
            command=self.copy_lan_ip,
        )
        self.btn_lan_ip.grid(row=0, column=0, padx=(0, 10))

        self.server_lamp = ctk.CTkLabel(
            ctrl_box,
            text="● STOPPED",
            fg_color="#1E293B",
            text_color="#94A3B8",
            corner_radius=8,
            padx=12,
            pady=6,
            font=ctk.CTkFont(size=12, weight="bold"),
        )
        self.server_lamp.grid(row=0, column=1, padx=(0, 10))

        self.btn_start_stop = ctk.CTkButton(
            ctrl_box,
            text="▶  Start Server",
            width=145,
            height=38,
            corner_radius=8,
            fg_color=ACCENT_GREEN,
            hover_color=ACCENT_GREEN_HOVER,
            font=ctk.CTkFont(size=13, weight="bold"),
            command=self.toggle_server,
        )
        self.btn_start_stop.grid(row=0, column=2)

        # --- Hardware & Web Preview Action Strip ---
        action_bar = ctk.CTkFrame(
            self, fg_color=BG_PANEL, corner_radius=12, border_width=1, border_color=BORDER_SUBTLE
        )
        action_bar.grid(row=1, column=0, sticky="ew", padx=18, pady=(14, 10))
        action_bar.grid_columnconfigure(0, weight=1)

        pills_row = ctk.CTkFrame(action_bar, fg_color="transparent")
        pills_row.grid(row=0, column=0, sticky="w", padx=14, pady=(10, 4))

        self.pill_gpu = ctk.CTkLabel(
            pills_row,
            text="GPU: Waiting...",
            fg_color="#1E293B",
            text_color=TEXT_MUTED,
            corner_radius=6,
            padx=10,
            pady=4,
            font=ctk.CTkFont(size=11, weight="bold"),
        )
        self.pill_gpu.grid(row=0, column=0, padx=(0, 8))

        self.pill_spout = ctk.CTkButton(
            pills_row,
            text="Spout2: Idle",
            width=150,
            height=28,
            corner_radius=6,
            fg_color="#1E293B",
            hover_color="#334155",
            text_color=TEXT_MUTED,
            font=ctk.CTkFont(size=11, weight="bold"),
            state="disabled",
            command=self.toggle_spout,
        )
        self.pill_spout.grid(row=0, column=1, padx=(0, 8))

        self.pill_browsers = ctk.CTkLabel(
            pills_row,
            text="Web Preview: 0 (0% CPU)",
            fg_color="#14532D",
            text_color="#86EFAC",
            corner_radius=6,
            padx=10,
            pady=4,
            font=ctk.CTkFont(size=11, weight="bold"),
        )
        self.pill_browsers.grid(row=0, column=2)

        btn_row = ctk.CTkFrame(action_bar, fg_color="transparent")
        btn_row.grid(row=0, column=1, sticky="e", padx=14, pady=(10, 4))

        self.btn_web_preview = ctk.CTkButton(
            btn_row,
            text="🌐  Open Web Preview",
            width=165,
            height=34,
            corner_radius=8,
            fg_color=ACCENT_BLUE,
            hover_color=ACCENT_BLUE_HOVER,
            font=ctk.CTkFont(size=12, weight="bold"),
            state="disabled",
            command=self.open_web_preview,
        )
        self.btn_web_preview.grid(row=0, column=0, padx=(0, 8))

        self.btn_toggle_logs = ctk.CTkButton(
            btn_row,
            text="▸ Show Logs",
            width=110,
            height=34,
            corner_radius=8,
            fg_color="#1E293B",
            hover_color="#334155",
            font=ctk.CTkFont(size=12),
            command=self.toggle_log_console,
        )
        self.btn_toggle_logs.grid(row=0, column=1)

        # CPU-saving notice banner
        notice = ctk.CTkLabel(
            action_bar,
            text="💡 Tip: เปิด Web Preview เพื่อเช็กมุมกล้อง/ตั้งค่า แล้วปิดเบราว์เซอร์ได้ทันทีเพื่อประหยัด CPU — Spout2 (60fps) และ OBS UDP จะยังคงทำงานต่อเนื่องไม่สะดุด",
            text_color="#93C5FD",
            font=ctk.CTkFont(size=11),
            anchor="w",
        )
        notice.grid(row=1, column=0, columnspan=2, sticky="ew", padx=14, pady=(2, 10))

        # --- 4-Camera Live Status Dashboard (2x2 Grid) ---
        grid_frame = ctk.CTkFrame(self, fg_color="transparent")
        grid_frame.grid(row=2, column=0, sticky="nsew", padx=18, pady=(2, 12))
        grid_frame.grid_columnconfigure((0, 1), weight=1, uniform="cam")
        grid_frame.grid_rowconfigure((0, 1), weight=1, uniform="camrow")

        self.cam_cards: Dict[int, CameraSlotCard] = {}
        for idx, slot_id in enumerate((1, 2, 3, 4)):
            card = CameraSlotCard(grid_frame, slot_id)
            r, c = divmod(idx, 2)
            card.grid(row=r, column=c, sticky="nsew", padx=6, pady=6)
            self.cam_cards[slot_id] = card

        # --- Collapsible Mini Log Console ---
        self.log_container = ctk.CTkFrame(
            self, fg_color=BG_PANEL, corner_radius=10, border_width=1, border_color=BORDER_SUBTLE
        )
        self.log_container.grid_columnconfigure(0, weight=1)
        self.log_container.grid_rowconfigure(1, weight=1)

        log_hdr = ctk.CTkFrame(self.log_container, fg_color="transparent")
        log_hdr.grid(row=0, column=0, sticky="ew", padx=12, pady=(8, 4))
        log_hdr.grid_columnconfigure(0, weight=1)

        ctk.CTkLabel(
            log_hdr,
            text="SERVER LOG CONSOLE",
            text_color=TEXT_MUTED,
            font=ctk.CTkFont(size=11, weight="bold"),
        ).grid(row=0, column=0, sticky="w")

        ctk.CTkButton(
            log_hdr,
            text="Clear",
            width=64,
            height=24,
            corner_radius=6,
            fg_color="#1E293B",
            hover_color="#334155",
            font=ctk.CTkFont(size=11),
            command=self._clear_logs,
        ).grid(row=0, column=1, sticky="e")

        self.log_box = ctk.CTkTextbox(
            self.log_container,
            height=145,
            fg_color="#070A10",
            text_color="#CBD5E1",
            font=ctk.CTkFont(family="Consolas", size=11),
            wrap="word",
        )
        self.log_box.grid(row=1, column=0, sticky="nsew", padx=10, pady=(0, 10))
        self.log_box.configure(state="disabled")

    # --- Subprocess Controller (Decoupled from pc_hub internals) ---

    def toggle_server(self) -> None:
        if self.server_proc is not None and self.server_proc.poll() is None:
            self.stop_server()
        else:
            self.start_server()

    def start_server(self) -> None:
        if self.server_proc is not None and self.server_proc.poll() is None:
            return
        env = os.environ.copy()
        env["PYTHONUNBUFFERED"] = "1"
        env["OMNICAM_NO_BROWSER"] = "1"
        env.setdefault("OMNICAM_ENABLE_SPOUT", "1")
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.platform == "win32" else 0
        if getattr(sys, "frozen", False):
            cmd = [sys.executable, "--run-server"]
            self._append_log(f"[Launcher] Starting standalone OmniCam Hub server ({sys.executable} --run-server)")
        else:
            cmd = [self.server_python, "-u", "-m", "pc_hub.launcher"]
            self._append_log(f"[Launcher] Starting OmniCam Hub via: {self.server_python} -m pc_hub.launcher")
        try:
            self.server_proc = subprocess.Popen(
                cmd,
                cwd=str(self.project_root),
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                creationflags=creationflags,
            )
        except Exception as exc:
            self._append_log(f"[Launcher ERROR] Failed to start server: {exc}")
            self.server_proc = None
            return

        self.server_running = True
        self.btn_start_stop.configure(text="■  Stop Server", fg_color=ACCENT_RED, hover_color=ACCENT_RED_HOVER)
        self.server_lamp.configure(text="● STARTING...", fg_color="#78350F", text_color="#FDE68A")
        self.btn_web_preview.configure(state="normal")

        threading.Thread(
            target=self._read_server_stdout,
            args=(self.server_proc,),
            name="OmniCam-LauncherLogReader",
            daemon=True,
        ).start()

    def stop_server(self) -> None:
        proc = self.server_proc
        self.server_proc = None
        self.server_running = False
        self._latest_state = None
        if proc is not None and proc.poll() is None:
            self._append_log("[Launcher] Stopping OmniCam Hub server...")
            try:
                proc.terminate()
                proc.wait(timeout=3.0)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
            self._append_log("[Launcher] Server stopped cleanly.")

        self.btn_start_stop.configure(text="▶  Start Server", fg_color=ACCENT_GREEN, hover_color=ACCENT_GREEN_HOVER)
        self.server_lamp.configure(text="● STOPPED", fg_color="#1E293B", text_color=TEXT_MUTED)
        self.btn_web_preview.configure(state="disabled")
        self.pill_gpu.configure(text="GPU: Stopped", fg_color="#1E293B", text_color=TEXT_MUTED)
        self.pill_spout.configure(text="Spout2: Stopped", fg_color="#1E293B", text_color=TEXT_MUTED, state="disabled")
        self.pill_browsers.configure(text="Web Preview: 0 (0% CPU)", fg_color="#1E293B", text_color=TEXT_MUTED)
        self.btn_lan_ip.configure(text="LAN: —")
        self._current_lan_ip = ""
        self._spout_active = False
        for card in self.cam_cards.values():
            card.set_offline()

    def _read_server_stdout(self, proc: subprocess.Popen) -> None:
        port_re = re.compile(r"http://(?:127\.0\.0\.1|0\.0\.0\.0|localhost):(\d+)")
        assert proc.stdout is not None
        try:
            for raw_line in iter(proc.stdout.readline, ""):
                line = raw_line.rstrip()
                if not line:
                    continue
                m = port_re.search(line)
                if m:
                    self.active_port = int(m.group(1))
                self._append_log(line)
        except Exception:
            pass
        finally:
            rc = proc.poll()
            self._append_log(f"[Launcher] Server process exited (code={rc}).")

    def open_web_preview(self) -> None:
        url = f"http://127.0.0.1:{self.active_port}/"
        self._append_log(f"[Launcher] Opening Web Preview in browser: {url}")
        webbrowser.open(url)

    def copy_lan_ip(self) -> None:
        if not self._current_lan_ip:
            return
        addr = f"{self._current_lan_ip}:{self.active_port}"
        try:
            self.clipboard_clear()
            self.clipboard_append(addr)
            self.update_idletasks()
            self._copy_feedback_until = time.monotonic() + 1.6
            self.btn_lan_ip.configure(text=f"✓ Copied {self._current_lan_ip}")
            self._append_log(f"[Launcher] Copied Hub LAN address to clipboard: {addr}")
        except Exception as exc:
            self._append_log(f"[Launcher] Clipboard copy failed: {exc}")

    def toggle_spout(self) -> None:
        target = not self._spout_active
        self.pill_spout.configure(text="Spout2: Switching...", state="disabled")

        def _req() -> None:
            try:
                body = json.dumps({"enabled": target}).encode("utf-8")
                req = urllib.request.Request(
                    f"http://127.0.0.1:{self.active_port}/api/obs/spout",
                    data=body,
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=3.0) as resp:
                    if resp.status == 200:
                        data = json.loads(resp.read().decode("utf-8"))
                        spout_info = (data.get("obs") or {}).get("spout2") or {}
                        self._spout_active = bool(spout_info.get("active", target))
                        self._append_log(
                            f"[Launcher] Spout2 toggled -> {'ACTIVE' if self._spout_active else 'OFF'}"
                        )
            except Exception as exc:
                self._append_log(f"[Launcher] Spout2 toggle failed: {exc}")

        threading.Thread(target=_req, name="OmniCam-ToggleSpout", daemon=True).start()

    def toggle_log_console(self) -> None:
        self.logs_visible = not self.logs_visible
        if self.logs_visible:
            self.log_container.grid(row=3, column=0, sticky="nsew", padx=18, pady=(0, 14))
            self.btn_toggle_logs.configure(text="▾ Hide Logs")
            self.geometry(f"{max(self.winfo_width(), 880)}x{max(self.winfo_height(), 730)}")
        else:
            self.log_container.grid_forget()
            self.btn_toggle_logs.configure(text="▸ Show Logs")

    def _clear_logs(self) -> None:
        self.log_box.configure(state="normal")
        self.log_box.delete("1.0", "end")
        self.log_box.configure(state="disabled")

    def _append_log(self, line: str) -> None:
        try:
            self.log_queue.put_nowait(line)
        except queue.Full:
            try:
                self.log_queue.get_nowait()
                self.log_queue.put_nowait(line)
            except queue.Empty:
                pass

    # --- Live HTTP /api/state Text-Only Telemetry Poller (1.5s interval, ZERO video frames) ---

    def _start_background_poller(self) -> None:
        def _poll() -> None:
            while not self._stop_polling.is_set():
                ports_to_try = [self.active_port] + [p for p in (8765, 8766, 8767) if p != self.active_port]
                fetched = None
                for port in ports_to_try:
                    try:
                        with urllib.request.urlopen(f"http://127.0.0.1:{port}/api/state", timeout=0.9) as resp:
                            if resp.status == 200:
                                data = json.loads(resp.read().decode("utf-8"))
                                if "slots" in data and "hub_id" in data:
                                    self.active_port = port
                                    fetched = data
                                    break
                    except Exception:
                        continue
                self._latest_state = fetched
                self._state_revision += 1
                interval = STATE_POLL_INTERVAL_SEC if (fetched is not None or self.server_running) else IDLE_POLL_INTERVAL_SEC
                self._stop_polling.wait(timeout=interval)

        threading.Thread(target=_poll, name="OmniCam-LauncherPoller", daemon=True).start()

    def _drain_logs_and_refresh_ui(self) -> None:
        # 1. Drain buffered logs into Mini Log Console (capped to MAX_LOG_LINES)
        lines = []
        while True:
            try:
                lines.append(self.log_queue.get_nowait())
            except queue.Empty:
                break
        if lines:
            self.log_box.configure(state="normal")
            self.log_box.insert("end", "\n".join(lines) + "\n")
            total_lines = int(self.log_box.index("end-1c").split(".")[0])
            if total_lines > MAX_LOG_LINES:
                self.log_box.delete("1.0", f"{total_lines - MAX_LOG_LINES}.0")
            if self.logs_visible:
                self.log_box.see("end")
            self.log_box.configure(state="disabled")

        # 2. Check subprocess exit state
        if self.server_proc is not None and self.server_proc.poll() is not None:
            self.server_proc = None
            self.server_running = False
            self.btn_start_stop.configure(text="▶  Start Server", fg_color=ACCENT_GREEN, hover_color=ACCENT_GREEN_HOVER)

        # 3. Render live /api/state text telemetry ONLY when a new 1.5s poll snapshot arrives
        if self._rendered_revision != self._state_revision:
            self._rendered_revision = self._state_revision
            st = self._latest_state
            if st is not None:
                self.server_lamp.configure(
                    text=f"● RUNNING :{self.active_port}", fg_color="#14532D", text_color="#86EFAC"
                )
                self.btn_web_preview.configure(state="normal")
                hw = st.get("hardware") or {}
                obs = st.get("obs") or {}
                spout = obs.get("spout2") or {}
                transport = st.get("transport") or {}
                lan_ips = transport.get("lan_ips") or []
                if lan_ips:
                    self._current_lan_ip = str(lan_ips[0])
                    if time.monotonic() >= self._copy_feedback_until:
                        self.btn_lan_ip.configure(text=f"📋 {self._current_lan_ip}:{self.active_port}")

                gpu = hw.get("gpu_name") or "Integrated GPU"
                dec = hw.get("active_decoder") or "CPU"
                self.pill_gpu.configure(text=f"GPU: {gpu} ({dec})", fg_color="#1E3A8A", text_color="#BFDBFE")

                self._spout_available = bool(spout.get("available", False))
                self._spout_active = bool(spout.get("active", False))
                if self._spout_active:
                    self.pill_spout.configure(
                        text="Spout2: ON 60fps",
                        fg_color="#14532D",
                        hover_color="#166534",
                        text_color="#86EFAC",
                        state="normal",
                    )
                elif self._spout_available:
                    self.pill_spout.configure(
                        text="Spout2: OFF (Click)",
                        fg_color="#1E293B",
                        hover_color="#334155",
                        text_color="#FDE68A",
                        state="normal",
                    )
                else:
                    self.pill_spout.configure(
                        text="Spout2: Unavailable",
                        fg_color="#1E293B",
                        hover_color="#1E293B",
                        text_color=TEXT_MUTED,
                        state="disabled",
                    )

                browsers = int(st.get("active_browsers", hw.get("active_browsers", 0)) or 0)
                if browsers > 0:
                    self.pill_browsers.configure(
                        text=f"Web Preview: {browsers} (JPEG)",
                        fg_color="#78350F",
                        text_color="#FDE68A",
                    )
                else:
                    self.pill_browsers.configure(
                        text="Web Preview: 0 (0% CPU)",
                        fg_color="#14532D",
                        text_color="#86EFAC",
                    )

                slots = st.get("slots") or {}
                for sid in (1, 2, 3, 4):
                    card = self.cam_cards[sid]
                    sdata = slots.get(str(sid))
                    if isinstance(sdata, dict):
                        card.update_from_slot(sdata)
                    else:
                        card.set_offline()
            elif not self.server_running:
                self.server_lamp.configure(text="● STOPPED", fg_color="#1E293B", text_color=TEXT_MUTED)
                self.btn_web_preview.configure(state="disabled")

        self.after(UI_REFRESH_TICK_MS, self._drain_logs_and_refresh_ui)

    def _on_close(self) -> None:
        self._stop_polling.set()
        self.stop_server()
        self.destroy()


def main() -> None:
    if "--run-server" in sys.argv:
        # Subprocess mode used by standalone PyInstaller .exe to run pc_hub without external Python!
        os.environ.setdefault("OMNICAM_NO_BROWSER", "1")
        from pc_hub.launcher import main as server_main

        server_main()
        return

    app = OmniCamDesktopLauncher()
    app.mainloop()


if __name__ == "__main__":
    main()
