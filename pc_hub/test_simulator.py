"""
OmniCam Hub 4-Camera Mock & Real FFmpeg SRT/TCP Stream Simulator.

Usage:
  python pc_hub/test_simulator.py --cams 4 --demo-events
  python pc_hub/test_simulator.py --cams 2 --mode ffmpeg-srt

Connects simulated Android & iOS phones using the exact OmniCam Protocol v1.0
over /ws/device so you can immediately test 4-camera switching, Tally lights,
manual optics, BT mic graceful fallback, thermal >42°C alerts, USB->Wi-Fi failover,
OBS clean feeds, and profile saving before connecting physical phones.
"""

from __future__ import annotations

import argparse
import asyncio
import io
import json
import math
import random
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass, field
from typing import Any, Dict, Optional

import websockets
from PIL import Image, ImageDraw

from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from pc_hub.protocol import build_envelope, parse_envelope  # noqa: E402


DEVICE_PROFILES = [
    {
        "slot": 1,
        "device_id": "sim-android-pixel9pro",
        "device_name": "Pixel 9 Pro (SIM)",
        "platform": "android",
        "os_version": "15",
        "connection_type": "usb",
        "lan_ip": "192.168.1.101",
        "accent": (56, 189, 248),
        "bt_supported": True,
        "bt_device": "DJI Mic 2",
    },
    {
        "slot": 2,
        "device_id": "sim-ios-iphone16pro",
        "device_name": "iPhone 16 Pro (SIM)",
        "platform": "ios",
        "os_version": "18.2",
        "connection_type": "usb",
        "lan_ip": "192.168.1.102",
        "accent": (168, 85, 247),
        "bt_supported": False,  # Deliberately triggers graceful BT Mic fallback!
        "bt_device": None,
    },
    {
        "slot": 3,
        "device_id": "sim-android-s24ultra",
        "device_name": "Galaxy S24 Ultra (SIM)",
        "platform": "android",
        "os_version": "15",
        "connection_type": "wifi",
        "lan_ip": "192.168.1.103",
        "accent": (34, 197, 94),
        "bt_supported": True,
        "bt_device": "Rode Wireless PRO",
    },
    {
        "slot": 4,
        "device_id": "sim-ios-iphone15pro",
        "device_name": "iPhone 15 Pro (SIM)",
        "platform": "ios",
        "os_version": "18.1",
        "connection_type": "wifi",
        "lan_ip": "192.168.1.104",
        "accent": (249, 115, 22),
        "bt_supported": True,
        "bt_device": "AirPods Pro 2",
    },
]


@dataclass
class SimulatedPhone:
    profile: Dict[str, Any]
    host: str
    port: int
    mode: str = "synthetic"
    demo_events: bool = False

    slot_id: int = 0
    tally: str = "idle"
    battery_pct: float = 88.0
    charging: bool = True
    thermal_c: float = 35.0
    connection_type: str = "usb"
    active_audio_source: str = "builtin_mic"
    audio_muted: bool = False
    stealth_active: bool = False
    standby_active: bool = False
    tap_focus_point: Optional[tuple[float, float, float]] = None

    stream_cfg: Dict[str, Any] = field(default_factory=lambda: {"resolution": "1920x1080", "fps": 120, "codec": "h264", "bitrate_mbps": 20})
    camera_cfg: Dict[str, Any] = field(default_factory=lambda: {
        "lens": "1x",
        "exposure": {"mode": "auto", "iso": 400, "shutter_us": 8333, "ev": 0.0},
        "focus": {"mode": "auto", "distance": 0.5},
        "white_balance": {"mode": "auto", "kelvin": 5600, "tint": 0},
        "locks": {"ae_lock": False, "awb_lock": False, "af_lock": False},
        "eis": "standard",
        "orientation": "landscape_16_9",
    })
    audio_cfg: Dict[str, Any] = field(default_factory=lambda: {"input": "builtin_mic", "muted": False, "fallback_policy": "builtin_mic"})
    ffmpeg_proc: Optional[subprocess.Popen] = None

    def __post_init__(self) -> None:
        self.connection_type = self.profile["connection_type"]
        self.charging = self.connection_type == "usb"
        self.battery_pct = random.uniform(72.0, 96.0)
        self.thermal_c = random.uniform(33.5, 37.5)

    def render_synthetic_frame(self, frame_idx: int) -> bytes:
        w, h = 640, 360
        img = Image.new("RGB", (w, h), (12, 16, 24))
        draw = ImageDraw.Draw(img)
        accent = self.profile["accent"]

        # Animated broadcast gradient / motion wave so live FPS is obvious
        phase = frame_idx * 0.09
        for i in range(8):
            x0 = int((w / 8) * i)
            bar_h = int(42 + 28 * math.sin(phase + i * 0.65))
            color = (
                max(20, min(255, int(accent[0] * (0.35 + 0.08 * i)))),
                max(20, min(255, int(accent[1] * (0.35 + 0.08 * i)))),
                max(20, min(255, int(accent[2] * (0.35 + 0.08 * i)))),
            )
            draw.rectangle([x0 + 8, h - 68 - bar_h, x0 + int(w / 8) - 8, h - 68], fill=color)

        # Moving live scan ball
        bx = int(60 + (w - 120) * (0.5 + 0.48 * math.sin(phase * 0.7)))
        by = int(135 + 32 * math.cos(phase * 1.1))
        draw.ellipse([bx - 16, by - 16, bx + 16, by + 16], fill=accent, outline=(255, 255, 255), width=2)

        # Top HUD info
        lens = self.camera_cfg.get("lens", "1x")
        exp = self.camera_cfg.get("exposure", {})
        wb = self.camera_cfg.get("white_balance", {})
        foc = self.camera_cfg.get("focus", {})
        res = self.stream_cfg.get("resolution", "1920x1080")
        fps = self.stream_cfg.get("fps", 60)
        codec = str(self.stream_cfg.get("codec", "h264")).upper()

        draw.rectangle([16, 14, w - 16, 52], fill=(15, 20, 30), outline=(45, 58, 82))
        draw.text(
            (28, 33),
            f"CAM {self.slot_id}  |  {self.profile['device_name']}  |  {res}@{fps} {codec}",
            fill=(230, 237, 247),
            anchor="lm",
        )

        # Optics HUD
        tc = time.strftime("%H:%M:%S")
        draw.text(
            (28, 72),
            f"LENS {lens}   ISO {exp.get('iso', 400)} ({exp.get('mode','auto').upper()})   WB {wb.get('kelvin',5600)}K   FOC {foc.get('distance',0.5):.2f}   EIS {self.camera_cfg.get('eis','std').upper()}",
            fill=(186, 200, 224),
            anchor="lm",
        )
        draw.text(
            (28, 94),
            f"TC {tc}:{frame_idx % 30:02d}   LINK {self.connection_type.upper()}   AUDIO {self.active_audio_source.upper()}",
            fill=(148, 163, 184),
            anchor="lm",
        )

        # Tap-to-focus reticle if recent (< 3s)
        if self.tap_focus_point and (time.monotonic() - self.tap_focus_point[2]) < 3.0:
            fx = int(self.tap_focus_point[0] * w)
            fy = int(self.tap_focus_point[1] * h)
            draw.rectangle([fx - 22, fy - 22, fx + 22, fy + 22], outline=(250, 204, 21), width=3)
            draw.text((fx, fy - 30), "AF LOCKED", fill=(250, 204, 21), anchor="mm")

        # Stealth badge indicator (video still streams while phone OLED is black!)
        if self.stealth_active:
            draw.rounded_rectangle([w - 196, h - 46, w - 18, h - 16], radius=6, fill=(30, 27, 75), outline=(129, 140, 248), width=2)
            draw.text((w - 107, h - 31), "PHONE OLED: STEALTH", fill=(224, 231, 255), anchor="mm")

        # Tally Light border (matches mobile screen border behavior)
        if self.tally == "program":
            draw.rectangle([3, 3, w - 4, h - 4], outline=(239, 68, 68), width=6)
            draw.rounded_rectangle([18, h - 46, 134, h - 16], radius=6, fill=(239, 68, 68))
            draw.text((76, h - 31), "● LIVE PGM", fill=(255, 255, 255), anchor="mm")
        elif self.tally == "preview":
            draw.rectangle([3, 3, w - 4, h - 4], outline=(34, 197, 94), width=4)
            draw.rounded_rectangle([18, h - 46, 128, h - 16], radius=6, fill=(22, 101, 52), outline=(34, 197, 94), width=2)
            draw.text((73, h - 31), "PREVIEW", fill=(187, 247, 208), anchor="mm")

        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=76)
        return buf.getvalue()

    def _start_ffmpeg_srt(self, srt_url: str) -> None:
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            print(f"[SIM CAM {self.slot_id}] ffmpeg not found; cannot run ffmpeg-srt mode.")
            return
        self._stop_ffmpeg()
        codec = self.stream_cfg.get("codec", "h264")
        vcodec = "libx265" if codec == "hevc" else "libx264"
        cmd = [
            ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-re",
            "-f",
            "lavfi",
            "-i",
            f"testsrc2=size=1280x720:rate=30",
            "-c:v",
            vcodec,
            "-preset",
            "ultrafast",
            "-tune",
            "zerolatency",
            "-g",
            "30",
            "-b:v",
            "6M",
            "-f",
            "mpegts",
            srt_url,
        ]
        self.ffmpeg_proc = subprocess.Popen(cmd)
        print(f"[SIM CAM {self.slot_id}] Started real FFmpeg {vcodec} stream -> {srt_url}")

    def _stop_ffmpeg(self) -> None:
        if self.ffmpeg_proc and self.ffmpeg_proc.poll() is None:
            self.ffmpeg_proc.terminate()
            try:
                self.ffmpeg_proc.wait(timeout=2)
            except Exception:
                self.ffmpeg_proc.kill()
        self.ffmpeg_proc = None

    async def _apply_audio_request(self, ws: Any, cfg: Dict[str, Any]) -> None:
        self.audio_cfg.update(cfg)
        self.audio_muted = bool(self.audio_cfg.get("muted", False))
        req = self.audio_cfg.get("input", "builtin_mic")
        policy = self.audio_cfg.get("fallback_policy", "builtin_mic")

        if req == "bluetooth_mic" and not self.profile.get("bt_supported", True):
            # Simulate graceful non-blocking Bluetooth microphone fallback!
            self.active_audio_source = policy
            evt = build_envelope(
                "audio_fallback_event",
                {
                    "requested_input": "bluetooth_mic",
                    "active_input": policy,
                    "reason_code": "bt_sco_route_failed",
                    "message": f"{self.profile['device_name']}: Bluetooth mic unavailable/SCO failed; safely fell back to {policy} without dropping video.",
                },
                slot_id=self.slot_id,
            )
            await ws.send(json.dumps(evt))
        else:
            self.active_audio_source = req

    async def run(self) -> None:
        ws_uri = f"ws://{self.host}:{self.port}/ws/device"
        async with websockets.connect(ws_uri) as ws:
            hello = build_envelope(
                "device_hello",
                {
                    "device_id": self.profile["device_id"],
                    "device_name": self.profile["device_name"],
                    "platform": self.profile["platform"],
                    "os_version": self.profile["os_version"],
                    "app_version": "1.0.0-sim",
                    "connection_type": self.connection_type,
                    "preferred_slot_id": self.profile["slot"],
                    "lan_ip": self.profile["lan_ip"],
                    "synthetic_frames": self.mode == "synthetic",
                    "start_ffmpeg_ingest": self.mode == "ffmpeg-srt",
                    "capabilities": {
                        "lenses": ["0.5x", "1x", "2x", "3x"],
                        "codecs": ["h264", "hevc"],
                        "max_resolution": "3840x2160",
                        "max_fps": 120,
                        "supports_bt_hfp_mic": self.profile["bt_supported"],
                        "connected_bt_device": self.profile["bt_device"],
                    },
                },
            )
            await ws.send(json.dumps(hello))

            raw_welcome = await ws.recv()
            welcome = parse_envelope(raw_welcome)
            if welcome["type"] != "hub_welcome":
                print(f"[SIM] Rejected: {welcome}")
                return

            p = welcome["payload"]
            self.slot_id = int(p["assigned_slot_id"])
            self.tally = p.get("tally", {}).get("state", "idle")
            init_cfg = p.get("initial_config", {})
            self.stream_cfg.update(init_cfg.get("stream", {}))
            self.camera_cfg.update(init_cfg.get("camera", {}))
            self.stealth_active = bool(init_cfg.get("power", {}).get("stealth_black_screen", False))
            self.standby_active = bool(init_cfg.get("power", {}).get("standby_sleep", False))
            await self._apply_audio_request(ws, init_cfg.get("audio", {}))

            print(
                f"[SIM CAM {self.slot_id}] Connected {self.profile['device_name']} "
                f"({self.profile['platform'].upper()} via {self.connection_type.upper()}, tally={self.tally})"
            )

            tasks = [
                asyncio.create_task(self._recv_loop(ws)),
                asyncio.create_task(self._telemetry_loop(ws)),
            ]
            if self.mode == "synthetic":
                tasks.append(asyncio.create_task(self._frame_push_loop()))
            elif self.mode == "ffmpeg-srt":
                srt_url = f"srt://{self.host}:{9000 + self.slot_id}?mode=caller&latency=20&transtype=live"
                await asyncio.sleep(0.8)
                self._start_ffmpeg_srt(srt_url)

            if self.demo_events:
                tasks.append(asyncio.create_task(self._demo_scenario_loop(ws)))

            try:
                await asyncio.gather(*tasks)
            finally:
                for t in tasks:
                    t.cancel()
                self._stop_ffmpeg()

    async def _recv_loop(self, ws: Any) -> None:
        async for raw in ws:
            msg = parse_envelope(raw)
            mtype = msg["type"]
            p = msg["payload"]
            if mtype == "tally_state":
                self.tally = p.get("state", "idle")
                print(f"[SIM CAM {self.slot_id}] Tally -> {self.tally.upper()}")
            elif mtype == "stream_config":
                self.stream_cfg.update(p)
            elif mtype == "camera_control":
                self.camera_cfg.update(p)
            elif mtype == "tap_to_focus":
                self.tap_focus_point = (float(p.get("x", 0.5)), float(p.get("y", 0.5)), time.monotonic())
            elif mtype == "audio_config":
                await self._apply_audio_request(ws, p)
            elif mtype == "power_control":
                self.stealth_active = bool(p.get("stealth_black_screen", self.stealth_active))
                self.standby_active = bool(p.get("standby_sleep", self.standby_active))
            elif mtype == "transport_switch":
                target = p.get("target_transport")
                if target in ("usb", "wifi"):
                    self.connection_type = target
                    self.charging = target == "usb"

            if mtype not in ("heartbeat_ack", "tally_state"):
                ack = build_envelope("command_ack", {"ack_id": msg["id"], "status": "ok"}, slot_id=self.slot_id)
                await ws.send(json.dumps(ack))

    async def _frame_push_loop(self) -> None:
        frame_ws_uri = f"ws://{self.host}:{self.port}/ws/device_frame/{self.slot_id}"
        frame_idx = 0
        async with websockets.connect(frame_ws_uri) as fws:
            while True:
                if not self.standby_active:
                    jpeg = await asyncio.to_thread(self.render_synthetic_frame, frame_idx)
                    await fws.send(jpeg)
                    frame_idx += 1
                await asyncio.sleep(1.0 / 20.0)

    async def _telemetry_loop(self, ws: Any) -> None:
        tick = 0
        while True:
            tick += 1
            # Simulate gentle battery & thermal physics
            if self.charging:
                self.battery_pct = min(100.0, self.battery_pct + 0.05)
            else:
                self.battery_pct = max(5.0, self.battery_pct - 0.08)

            target_temp = 33.0 if self.standby_active else (37.5 if self.stealth_active else 39.2)
            self.thermal_c += (target_temp - self.thermal_c) * 0.05 + random.uniform(-0.15, 0.15)

            vu = -60.0 if (self.audio_muted or self.active_audio_source == "disabled") else (-22.0 + 10.0 * math.sin(tick * 0.9 + self.slot_id))
            fps = 0.0 if self.standby_active else float(self.stream_cfg.get("fps", 60)) - random.uniform(0.0, 0.4)
            bitrate = 0.0 if self.standby_active else float(self.stream_cfg.get("bitrate_mbps", 18.0)) * random.uniform(0.94, 1.03)
            latency = 14 if self.connection_type == "usb" else random.randint(24, 38)

            tele = build_envelope(
                "telemetry",
                {
                    "battery_pct": int(round(self.battery_pct)),
                    "charging": self.charging,
                    "thermal_c": round(self.thermal_c, 1),
                    "connection_type": self.connection_type,
                    "active_audio_source": self.active_audio_source,
                    "audio_muted": self.audio_muted,
                    "audio_level_db": round(vu, 1),
                    "actual_fps": round(fps, 1),
                    "actual_bitrate_mbps": round(bitrate, 1),
                    "latency_ms": latency,
                    "dropped_frames": 0,
                    "stealth_active": self.stealth_active,
                    "standby_active": self.standby_active,
                    "wifi_rssi_dbm": None if self.connection_type == "usb" else random.randint(-62, -48),
                },
                slot_id=self.slot_id,
            )
            await ws.send(json.dumps(tele))
            await asyncio.sleep(1.0)

    async def _demo_scenario_loop(self, ws: Any) -> None:
        """Exercise real-world alerts: BT fallback, Thermal >42°C warning, USB->Wi-Fi failover."""
        await asyncio.sleep(4.0)
        if self.slot_id == 3:
            # Trigger thermal warning (>42°C) on CAM 3
            self.thermal_c = 43.6
            print("[DEMO] CAM 3 thermal spike -> 43.6°C (Red alert expected in Dashboard)")
        await asyncio.sleep(4.0)
        if self.slot_id == 1:
            # Trigger USB -> Wi-Fi failover on CAM 1
            self.connection_type = "wifi"
            self.charging = False
            print("[DEMO] CAM 1 USB unplugged -> seamless failover to Wi-Fi")


async def main() -> None:
    parser = argparse.ArgumentParser(description="OmniCam Hub 4-Camera Simulator")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--cams", type=int, default=4, choices=[1, 2, 3, 4])
    parser.add_argument("--mode", default="synthetic", choices=["synthetic", "ffmpeg-srt"])
    parser.add_argument("--demo-events", action="store_true", help="Trigger thermal >42C & USB->WiFi failover alerts")
    args = parser.parse_args()

    phones = [
        SimulatedPhone(DEVICE_PROFILES[i], args.host, args.port, mode=args.mode, demo_events=args.demo_events)
        for i in range(args.cams)
    ]
    print(f"Launching {args.cams} simulated OmniCam devices ({args.mode}) -> ws://{args.host}:{args.port}/ws/device")
    await asyncio.gather(*(p.run() for p in phones))


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\nSimulator stopped.")
