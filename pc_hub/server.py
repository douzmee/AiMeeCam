"""OmniCam Hub FastAPI Server: Mobile Control WS, Dashboard WS, REST API, and OBS Clean Feeds."""

from __future__ import annotations

import asyncio
import logging
import time
from collections import deque
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Deque, Dict, List, Optional, Set

from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles

from .audio_router import AudioRouter
from .config import (
    HTTP_PORT,
    HUB_ID,
    HUB_VERSION,
    MAX_SLOTS,
    PREVIEW_DECODE_HEIGHT,
    PREVIEW_DECODE_WIDTH,
    PREVIEW_TARGET_FPS,
    PROFILES_DIR,
    SRT_BASE_PORT,
    STATIC_DIR,
    TCP_BASE_PORT,
    THERMAL_WARNING_C,
    get_android_app_version_info,
    resolve_latest_apk_path,
)
from .models import (
    AudioOutputSelectRequest,
    CameraSlotConfig,
    CameraSlotState,
    DeviceCapabilities,
    DeviceInfo,
    HubEvent,
    ProfileSaveRequest,
    TapToFocusCommand,
    TransportPreferenceUpdate,
)
from .obs_output import OBSOutputManager
from .profile_manager import ProfileManager
from .protocol import build_envelope, build_tally_message, now_ms, parse_envelope
from .stream_manager import StreamManager
from .switcher import CameraSwitcher
from .transport_manager import TransportManager

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger("omnicam.server")


def _deep_merge(target: Dict[str, Any], patch: Dict[str, Any]) -> Dict[str, Any]:
    out = dict(target)
    for key, val in patch.items():
        if isinstance(val, dict) and isinstance(out.get(key), dict):
            out[key] = _deep_merge(out[key], val)
        else:
            out[key] = val
    return out


class OmniCamHub:
    """Central coordinator binding StreamManager, Switcher, AudioRouter, Transport, Profiles, and OBS Output."""

    def __init__(self, profiles_dir: Path = PROFILES_DIR, enable_background: bool = True) -> None:
        self.enable_background = enable_background
        self.stream_manager = StreamManager()
        self.audio_router = AudioRouter()
        self.switcher = CameraSwitcher()
        self.obs_output = OBSOutputManager(self.stream_manager, self.switcher)
        self.transport_manager = TransportManager()
        self.profile_manager = ProfileManager(profiles_dir=profiles_dir)

        self.active_profile_name: str = "default"
        self.slots: Dict[int, CameraSlotState] = {
            slot_id: CameraSlotState(
                slot_id=slot_id,
                tally="program" if slot_id == 1 else ("preview" if slot_id == 2 else "idle"),
                config=CameraSlotConfig(label=f"CAM {slot_id}"),
                srt_port=SRT_BASE_PORT + slot_id,
                tcp_port=TCP_BASE_PORT + slot_id,
            )
            for slot_id in range(1, MAX_SLOTS + 1)
        }

        self.device_sockets: Dict[int, WebSocket] = {}
        self.dashboard_sockets: Set[WebSocket] = set()
        self.events: Deque[HubEvent] = deque(maxlen=150)
        self._thermal_alerted: Dict[int, bool] = {i: False for i in range(1, MAX_SLOTS + 1)}

        self.switcher.set_change_callback(self._on_switcher_changed)

        # Auto-load default profile if present
        try:
            if (self.profile_manager.profiles_dir / "default.json").is_file():
                profile = self.profile_manager.load_profile("default")
                self._apply_profile_sync(profile)
        except Exception as exc:
            logger.warning("Could not pre-load default.json: %s", exc)

    async def startup(self) -> None:
        if self.enable_background:
            await self.transport_manager.start()
            if self.obs_output.should_autostart_spout():
                self.obs_output.start_spout()
        caps = self.stream_manager.get_hardware_summary()
        gpu = caps.get("gpu_name") or "Integrated / Software GPU"
        dec = caps.get("active_decoder", "CPU")
        self.log_event("info", "system", f"OmniCam Hub online ({gpu} • Decoder: {dec} • Port {HTTP_PORT})")

    async def shutdown(self) -> None:
        self.obs_output.stop_spout()
        self.audio_router.stop_output()
        self.stream_manager.shutdown()
        await self.transport_manager.stop()

    def log_event(
        self,
        level: str,
        category: str,
        message: str,
        slot_id: Optional[int] = None,
    ) -> HubEvent:
        evt = HubEvent(level=level, category=category, slot_id=slot_id, message=message)  # type: ignore[arg-type]
        self.events.appendleft(evt)
        return evt

    def _validate_slot(self, slot_id: int) -> CameraSlotState:
        if slot_id not in self.slots:
            raise HTTPException(status_code=404, detail=f"Invalid slot_id {slot_id}. Expected 1..{MAX_SLOTS}.")
        return self.slots[slot_id]

    def get_full_state(self, host: str = "127.0.0.1") -> Dict[str, Any]:
        # Refresh live audio VU / decoder status into slot telemetry snapshots
        for sid, slot in self.slots.items():
            aud = self.audio_router.get_slot_status(sid)
            worker = self.stream_manager.get_worker(sid)
            slot.telemetry.audio_warning = aud["audio_warning"]
            slot.telemetry.audio_level_db = aud["vu_db"]
            slot.telemetry.audio_muted = slot.config.audio.muted
            if worker.decoder_mode != "OFFLINE":
                slot.telemetry.decoder_mode = worker.decoder_mode
            elif not slot.connected:
                slot.telemetry.decoder_mode = "OFFLINE"

        return {
            "hub_id": HUB_ID,
            "hub_version": HUB_VERSION,
            "app_update": get_android_app_version_info(),
            "active_browsers": self.stream_manager.get_active_browser_count(),
            "active_profile": self.active_profile_name,
            "thermal_threshold_c": THERMAL_WARNING_C,
            "hardware": self.stream_manager.get_hardware_summary(),
            "transport": self.transport_manager.summary(),
            "switcher": self.switcher.state.model_dump(),
            "audio": self.audio_router.summary(),
            "obs": self.obs_output.get_obs_info(base_host=host),
            "profiles": self.profile_manager.list_profiles(),
            "slots": {str(sid): slot.model_dump() for sid, slot in self.slots.items()},
            "events": [e.model_dump() for e in list(self.events)[:50]],
        }

    # --- WebSocket Broadcast Helpers ---

    async def send_to_device(self, slot_id: int, message: Dict[str, Any]) -> bool:
        ws = self.device_sockets.get(slot_id)
        if ws is None:
            return False
        try:
            await ws.send_json(message)
            return True
        except Exception as exc:
            logger.debug("Failed to send WS message to CAM %d: %s", slot_id, exc)
            return False

    async def broadcast_dashboards(self, msg_type: str, payload: Dict[str, Any]) -> None:
        if not self.dashboard_sockets:
            return
        envelope = {"type": msg_type, "timestamp_ms": now_ms(), "payload": payload}
        dead: List[WebSocket] = []
        for ws in list(self.dashboard_sockets):
            try:
                await ws.send_json(envelope)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.dashboard_sockets.discard(ws)

    async def broadcast_event(self, evt: HubEvent) -> None:
        await self.broadcast_dashboards("event", evt.model_dump())

    def _compute_effective_fps(self, slot_id: int) -> tuple[int, bool]:
        slot = self.slots[slot_id]
        configured = slot.config.stream.fps
        if self.switcher.state.notebook_saver_mode and slot_id != self.switcher.state.program_slot:
            cap = int(self.switcher.state.notebook_inactive_fps)
            eff = min(configured, cap)
            return eff, eff < configured
        return configured, False

    def _sync_notebook_saver_local(self) -> Dict[int, tuple[int, bool]]:
        """Update local effective_fps & worker throttle limits across all 4 slots."""
        changed: Dict[int, tuple[int, bool]] = {}
        for sid in range(1, MAX_SLOTS + 1):
            slot = self.slots[sid]
            eff, throttled = self._compute_effective_fps(sid)
            prev_eff = slot.effective_fps
            slot.effective_fps = eff
            slot.fps_throttled = throttled
            self.stream_manager.get_worker(sid).set_fps_throttle(eff if throttled else None)
            if eff != prev_eff:
                changed[sid] = (eff, throttled)
        return changed

    def _effective_stream_payload(self, slot_id: int) -> Dict[str, Any]:
        slot = self.slots[slot_id]
        payload = slot.config.stream.model_dump()
        eff, _ = self._compute_effective_fps(slot_id)
        payload["fps"] = eff
        return payload

    async def _on_switcher_changed(self, tally_map: Dict[int, Any], sw_state: Any) -> None:
        self.audio_router.set_afv(sw_state.audio_follows_video, sw_state.program_slot)
        self.stream_manager.notify_program_slot_changed(sw_state.program_slot)
        fps_changes = self._sync_notebook_saver_local()

        for sid, tally in tally_map.items():
            self.slots[sid].tally = tally
            if sid in self.device_sockets:
                tally_msg = build_tally_message(sid, tally, sw_state.program_slot, sw_state.preview_slot)
                await self.send_to_device(sid, tally_msg)
                if sid in fps_changes:
                    await self.send_to_device(
                        sid,
                        build_envelope("stream_config", self._effective_stream_payload(sid), slot_id=sid),
                    )

        await self.broadcast_dashboards(
            "switcher_update",
            {
                "switcher": sw_state.model_dump(),
                "tally_map": {str(k): v for k, v in tally_map.items()},
                "slot_fps": {
                    str(sid): {
                        "effective_fps": self.slots[sid].effective_fps,
                        "fps_throttled": self.slots[sid].fps_throttled,
                    }
                    for sid in range(1, MAX_SLOTS + 1)
                },
                "audio": self.audio_router.summary(),
            },
        )

    # --- Slot Assignment & Mobile Lifecycle ---

    def assign_slot(self, device_id: str, preferred_slot_id: Optional[int]) -> Optional[int]:
        # 1. Check if device_id was previously attached to a slot
        existing_sid: Optional[int] = None
        for sid, slot in self.slots.items():
            if slot.device.device_id == device_id and device_id:
                existing_sid = sid
                break

        # If device explicitly requests a DIFFERENT free slot (e.g., user picked Preferred Slot in Settings),
        # move it cleanly to the requested slot instead of pinning it to the previous slot.
        if (
            preferred_slot_id in self.slots
            and preferred_slot_id != existing_sid
            and not self.slots[preferred_slot_id].connected
        ):
            if existing_sid is not None:
                old_slot = self.slots[existing_sid]
                old_slot.connected = False
                old_slot.device = DeviceInfo()
                self.device_sockets.pop(existing_sid, None)
            return preferred_slot_id

        # 2. Reuse existing slot (reconnect / USB <-> Wi-Fi failover)
        if existing_sid is not None:
            return existing_sid

        # 3. Check preferred slot requested by device
        if preferred_slot_id in self.slots and not self.slots[preferred_slot_id].connected:
            return preferred_slot_id

        # 4. Check historical device affinity from TransportManager (USB -> Wi-Fi failover)
        affinity = self.transport_manager.get_preferred_slot(device_id)
        if affinity in self.slots and not self.slots[affinity].connected:
            return affinity

        # 5. First available free slot
        for sid in range(1, MAX_SLOTS + 1):
            if not self.slots[sid].connected:
                return sid

        return None

    async def handle_device_hello(self, ws: WebSocket, msg: Dict[str, Any]) -> Optional[int]:
        p = msg.get("payload", {})
        device_id = str(p.get("device_id") or f"dev-{now_ms()}")
        preferred = p.get("preferred_slot_id")
        if preferred is not None:
            try:
                preferred = int(preferred)
            except Exception:
                preferred = None

        slot_id = self.assign_slot(device_id, preferred)
        if slot_id is None:
            err = build_envelope(
                "error",
                {"ref_id": msg.get("id"), "code": "SLOT_FULL", "message": "All 4 camera slots are occupied."},
            )
            await ws.send_json(err)
            return None

        # Close stale socket if same device is reconnecting
        old_ws = self.device_sockets.get(slot_id)
        if old_ws is not None and old_ws is not ws:
            try:
                await old_ws.close(code=1000, reason="Replaced by reconnect")
            except Exception:
                pass

        self.device_sockets[slot_id] = ws
        slot = self.slots[slot_id]
        conn_type = p.get("connection_type", "wifi")
        if conn_type not in ("usb", "wifi"):
            conn_type = "wifi"

        caps_raw = p.get("capabilities") or {}
        try:
            caps = DeviceCapabilities.model_validate(caps_raw)
        except Exception:
            caps = DeviceCapabilities()

        slot.connected = True
        slot.device = DeviceInfo(
            device_id=device_id,
            device_name=str(p.get("device_name") or f"Mobile {slot_id}"),
            platform=p.get("platform", "unknown") if p.get("platform") in ("android", "ios", "simulator") else "unknown",
            os_version=str(p.get("os_version") or ""),
            app_version=str(p.get("app_version") or "1.0.0"),
            lan_ip=p.get("lan_ip"),
            capabilities=caps,
        )
        slot.telemetry.connection_type = conn_type  # type: ignore[assignment]
        slot.telemetry.active_audio_source = slot.config.audio.input
        slot.telemetry.last_updated_ms = now_ms()
        self._thermal_alerted[slot_id] = False

        # Detect USB <-> Wi-Fi failover
        transition = self.transport_manager.record_connection(device_id, slot_id, conn_type)
        if transition == "usb_to_wifi_failover":
            evt = self.log_event(
                "warning",
                "failover",
                f"CAM {slot_id} ({slot.device.device_name}): USB disconnected — seamlessly failed over to Wi-Fi!",
                slot_id=slot_id,
            )
            await self.broadcast_event(evt)
        elif transition == "wifi_to_usb_upgrade":
            evt = self.log_event(
                "success",
                "failover",
                f"CAM {slot_id} ({slot.device.device_name}): Upgraded from Wi-Fi back to USB.",
                slot_id=slot_id,
            )
            await self.broadcast_event(evt)
        else:
            evt = self.log_event(
                "success",
                "connection",
                f"CAM {slot_id} connected: {slot.device.device_name} ({slot.device.platform.upper()} via {conn_type.upper()})",
                slot_id=slot_id,
            )
            await self.broadcast_event(evt)

        self._sync_notebook_saver_local()
        primary_ip = self.transport_manager.lan_ips[0] if self.transport_manager.lan_ips else "127.0.0.1"
        welcome = build_envelope(
            "hub_welcome",
            {
                "hub_id": HUB_ID,
                "hub_lan_ips": self.transport_manager.lan_ips,
                "assigned_slot_id": slot_id,
                "ingest": {
                    "srt_url": f"srt://{primary_ip}:{slot.srt_port}?mode=caller&latency=20&transtype=live&tlpktdrop=1&nakreport=0&streamid=cam_{slot_id}",
                    "tcp_url": f"tcp://127.0.0.1:{slot.tcp_port}",
                    "lan_tcp_url": f"tcp://{primary_ip}:{slot.tcp_port}",
                },
                "initial_config": {
                    "stream": self._effective_stream_payload(slot_id),
                    "camera": slot.config.camera.model_dump(),
                    "audio": slot.config.audio.model_dump(),
                    "power": slot.config.power.model_dump(),
                },
                "tally": {
                    "state": slot.tally,
                    "program_slot": self.switcher.state.program_slot,
                    "preview_slot": self.switcher.state.preview_slot,
                },
            },
            slot_id=slot_id,
        )
        await ws.send_json(welcome)

        # Sync PC-side audio & stream processing settings
        # Real Android/iOS apps apply rotate/flip in their GPU encoder pipeline; skip CPU double-transform.
        self.audio_router.configure_slot(slot_id, slot.config.audio)
        apply_pc_transforms = slot.device.platform not in ("android", "ios")
        self.stream_manager.get_worker(slot_id).update_processing(
            color=slot.config.color,
            rotate=slot.config.camera.rotate if apply_pc_transforms else 0,
            flip_h=slot.config.camera.flip_h if apply_pc_transforms else False,
            flip_v=slot.config.camera.flip_v if apply_pc_transforms else False,
        )
        self.stream_manager.get_worker(slot_id).set_standby(slot.config.power.standby_sleep)

        # Auto-start Zero-Decode Raw MPEG-TS Pass-Through Relay for real (non-simulator) devices.
        # Lightweight 480p@15fps preview decode only starts on-demand while a browser tab is connected.
        if p.get("start_ffmpeg_ingest", False) or slot.device.platform in ("android", "ios") and not p.get("synthetic_frames", False):
            transport = "tcp" if conn_type == "usb" else slot.config.stream.transport
            self.stream_manager.get_worker(slot_id).start_ingest(
                transport=transport,
                codec=slot.config.stream.codec,
                width=PREVIEW_DECODE_WIDTH,
                height=PREVIEW_DECODE_HEIGHT,
            )

        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot_id

    async def handle_device_disconnect(self, slot_id: int, ws: WebSocket) -> None:
        if self.device_sockets.get(slot_id) is not ws:
            return
        self.device_sockets.pop(slot_id, None)
        slot = self.slots[slot_id]
        name = slot.device.device_name
        slot.connected = False
        slot.telemetry.connection_type = "offline"
        slot.telemetry.actual_fps = 0.0
        slot.telemetry.actual_bitrate_mbps = 0.0
        slot.telemetry.decoder_mode = "OFFLINE"
        self.stream_manager.get_worker(slot_id).reset_offline()

        evt = self.log_event("warning", "connection", f"CAM {slot_id} ({name}) disconnected.", slot_id=slot_id)
        await self.broadcast_event(evt)
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})

    async def handle_device_message(self, slot_id: int, ws: WebSocket, msg: Dict[str, Any]) -> None:
        mtype = msg.get("type")
        p = msg.get("payload", {})
        slot = self.slots[slot_id]

        if mtype == "heartbeat":
            ack = build_envelope(
                "heartbeat_ack",
                {"client_time_ms": p.get("client_time_ms", now_ms()), "server_time_ms": now_ms()},
                slot_id=slot_id,
            )
            await ws.send_json(ack)
            return

        if mtype == "telemetry":
            t = slot.telemetry
            if "battery_pct" in p:
                t.battery_pct = int(max(0, min(100, p["battery_pct"])))
            if "charging" in p:
                t.charging = bool(p["charging"])
            if "thermal_c" in p:
                t.thermal_c = round(float(p["thermal_c"]), 1)
                was_hot = self._thermal_alerted[slot_id]
                t.thermal_warning = t.thermal_c > THERMAL_WARNING_C
                if t.thermal_warning and not was_hot:
                    self._thermal_alerted[slot_id] = True
                    evt = self.log_event(
                        "error",
                        "thermal",
                        f"CAM {slot_id} ({slot.device.device_name}) THERMAL WARNING: {t.thermal_c:.1f}°C (>{THERMAL_WARNING_C:.0f}°C)!",
                        slot_id=slot_id,
                    )
                    await self.broadcast_event(evt)
                elif not t.thermal_warning and was_hot:
                    self._thermal_alerted[slot_id] = False
                    evt = self.log_event(
                        "info",
                        "thermal",
                        f"CAM {slot_id} temperature cooled to {t.thermal_c:.1f}°C.",
                        slot_id=slot_id,
                    )
                    await self.broadcast_event(evt)

            if "connection_type" in p and p["connection_type"] in ("usb", "wifi"):
                prev = t.connection_type
                t.connection_type = p["connection_type"]
                if prev in ("usb", "wifi") and prev != t.connection_type:
                    kind = self.transport_manager.record_connection(slot.device.device_id, slot_id, t.connection_type)
                    if kind:
                        evt = self.log_event(
                            "warning" if kind == "usb_to_wifi_failover" else "success",
                            "failover",
                            f"CAM {slot_id} switched transport: {prev.upper()} → {t.connection_type.upper()}",
                            slot_id=slot_id,
                        )
                        await self.broadcast_event(evt)

            if "active_audio_source" in p and p["active_audio_source"] in ("builtin_mic", "bluetooth_mic", "disabled"):
                t.active_audio_source = p["active_audio_source"]
            if "audio_muted" in p:
                t.audio_muted = bool(p["audio_muted"])
            if "actual_fps" in p:
                t.actual_fps = round(float(p["actual_fps"]), 1)
            if "actual_bitrate_mbps" in p:
                t.actual_bitrate_mbps = round(float(p["actual_bitrate_mbps"]), 1)
            if "latency_ms" in p:
                t.latency_ms = int(p["latency_ms"])
            if "dropped_frames" in p:
                t.dropped_frames = int(p["dropped_frames"])
            if "stealth_active" in p:
                t.stealth_active = bool(p["stealth_active"])
                slot.config.power.stealth_black_screen = t.stealth_active
            if "standby_active" in p:
                t.standby_active = bool(p["standby_active"])
                slot.config.power.standby_sleep = t.standby_active
            if "wifi_rssi_dbm" in p:
                t.wifi_rssi_dbm = p["wifi_rssi_dbm"]

            self.audio_router.update_active_source_from_telemetry(
                slot_id, t.active_audio_source, p.get("audio_level_db")
            )
            aud = self.audio_router.get_slot_status(slot_id)
            t.audio_level_db = aud["vu_db"]
            t.audio_warning = aud["audio_warning"]
            worker = self.stream_manager.get_worker(slot_id)
            t.decoder_mode = worker.decoder_mode
            t.last_updated_ms = now_ms()

            await self.broadcast_dashboards(
                "telemetry_update",
                {"slot_id": slot_id, "telemetry": t.model_dump()},
            )
            return

        if mtype == "audio_fallback_event":
            req_in = str(p.get("requested_input", "bluetooth_mic"))
            act_in = str(p.get("active_input", slot.config.audio.fallback_policy))
            reason = str(p.get("reason_code", "bt_sco_route_failed"))
            text = str(p.get("message", "Bluetooth microphone unavailable; switched to fallback without dropping video."))
            evt = self.audio_router.handle_fallback_event(slot_id, req_in, act_in, reason, text)
            self.events.appendleft(evt)

            if act_in in ("builtin_mic", "bluetooth_mic", "disabled"):
                slot.telemetry.active_audio_source = act_in  # type: ignore[assignment]
            slot.telemetry.audio_warning = self.audio_router.get_slot_status(slot_id)["audio_warning"]

            await self.broadcast_event(evt)
            await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
            return

        if mtype == "error":
            code = str(p.get("code", "DEVICE_ERROR"))
            err_msg = str(p.get("message", "Device reported an error"))
            evt = self.log_event("warning", "device_error", f"CAM {slot_id} [{code}]: {err_msg}", slot_id=slot_id)
            await self.broadcast_event(evt)
            return

        if mtype == "command_ack":
            logger.debug("CAM %d ACK for %s: %s", slot_id, p.get("ack_id"), p.get("status"))
            return

        if mtype == "client_settings_sync":
            # Keep PC Hub state synced when the user adjusts Resolution/FPS/Codec/Orientation/Zoom on the phone
            stream_patch = p.get("stream")
            camera_patch = p.get("camera")
            restart_ingest = False
            major_change = False
            if isinstance(stream_patch, dict) and stream_patch:
                prev_stream = slot.config.stream
                merged_s = _deep_merge(prev_stream.model_dump(), stream_patch)
                try:
                    slot.config.stream = slot.config.stream.model_validate(merged_s)
                    self._sync_notebook_saver_local()
                    if (
                        slot.config.stream.resolution != prev_stream.resolution
                        or slot.config.stream.fps != prev_stream.fps
                        or slot.config.stream.codec != prev_stream.codec
                        or slot.config.stream.transport != prev_stream.transport
                    ):
                        restart_ingest = True
                        major_change = True
                except Exception as exc:
                    logger.warning("CAM %d ignored invalid client stream sync: %s", slot_id, exc)
            if isinstance(camera_patch, dict) and camera_patch:
                prev_orient = slot.config.camera.orientation
                prev_lens = slot.config.camera.lens
                merged_c = _deep_merge(slot.config.camera.model_dump(), camera_patch)
                try:
                    slot.config.camera = slot.config.camera.model_validate(merged_c)
                    if slot.config.camera.orientation != prev_orient:
                        restart_ingest = True
                        major_change = True
                    if slot.config.camera.lens != prev_lens:
                        major_change = True
                except Exception as exc:
                    logger.warning("CAM %d ignored invalid client camera sync: %s", slot_id, exc)
            if restart_ingest:
                self._restart_real_device_ingest(slot_id)
            if major_change:
                evt = self.log_event(
                    "info",
                    "settings",
                    f"CAM {slot_id} synced local phone settings ({slot.config.stream.resolution}@{slot.config.stream.fps} {slot.config.stream.codec.upper()}, {slot.config.camera.orientation}).",
                    slot_id=slot_id,
                )
                await self.broadcast_event(evt)
            await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
            return

    def _restart_real_device_ingest(self, slot_id: int, transport_override: Optional[str] = None) -> None:
        """Keep Zero-Decode OBS UDP pass-through uninterrupted on resolution/FPS/codec changes;
        only restart the lightweight on-demand 480p@15fps preview decoder (or switch transport if changed)."""
        slot = self.slots[slot_id]
        if not slot.connected or slot.device.platform not in ("android", "ios"):
            return
        transport = transport_override or (
            "tcp" if slot.telemetry.connection_type == "usb" else slot.config.stream.transport
        )
        self.stream_manager.get_worker(slot_id).restart_ingest(
            transport=transport,
            codec=slot.config.stream.codec,
            width=PREVIEW_DECODE_WIDTH,
            height=PREVIEW_DECODE_HEIGHT,
        )

    # --- Control Dispatchers (PC -> Mobile + Local State) ---

    async def update_stream_config(self, slot_id: int, patch: Dict[str, Any]) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        prev = slot.config.stream
        merged = _deep_merge(prev.model_dump(), patch)
        slot.config.stream = slot.config.stream.model_validate(merged)
        self._sync_notebook_saver_local()
        # Restart FFmpeg listener cleanly on resolution/FPS/codec/transport change so NVDEC never hangs!
        if (
            slot.config.stream.resolution != prev.resolution
            or slot.config.stream.fps != prev.fps
            or slot.config.stream.codec != prev.codec
            or slot.config.stream.transport != prev.transport
        ):
            self._restart_real_device_ingest(slot_id)
        await self.send_to_device(
            slot_id,
            build_envelope("stream_config", self._effective_stream_payload(slot_id), slot_id=slot_id),
        )
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot

    async def update_camera_control(self, slot_id: int, patch: Dict[str, Any]) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        prev_orient = slot.config.camera.orientation
        # If Dashboard clicked a Lens preset without an explicit zoom_ratio, sync zoom_ratio to that preset
        effective_patch = dict(patch)
        if "lens" in effective_patch and "zoom_ratio" not in effective_patch:
            preset_map = {"0.5x": 0.5, "1x": 1.0, "2x": 2.0, "3x": 3.0, "5x": 5.0}
            if str(effective_patch["lens"]) in preset_map:
                effective_patch["zoom_ratio"] = preset_map[str(effective_patch["lens"])]
        merged = _deep_merge(slot.config.camera.model_dump(), effective_patch)
        slot.config.camera = slot.config.camera.model_validate(merged)
        apply_pc_transforms = slot.device.platform not in ("android", "ios")
        self.stream_manager.get_worker(slot_id).update_processing(
            rotate=slot.config.camera.rotate if apply_pc_transforms else 0,
            flip_h=slot.config.camera.flip_h if apply_pc_transforms else False,
            flip_v=slot.config.camera.flip_v if apply_pc_transforms else False,
        )
        if slot.config.camera.orientation != prev_orient:
            self._restart_real_device_ingest(slot_id)
        await self.send_to_device(slot_id, build_envelope("camera_control", slot.config.camera.model_dump(), slot_id=slot_id))
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot

    async def send_tap_to_focus(self, slot_id: int, cmd: TapToFocusCommand) -> Dict[str, Any]:
        self._validate_slot(slot_id)
        msg = build_envelope("tap_to_focus", cmd.model_dump(), slot_id=slot_id)
        sent = await self.send_to_device(slot_id, msg)
        evt = self.log_event(
            "info",
            "optics",
            f"CAM {slot_id}: Tap-to-Focus at ({cmd.x:.2f}, {cmd.y:.2f})",
            slot_id=slot_id,
        )
        await self.broadcast_event(evt)
        return {"sent": sent, "slot_id": slot_id, "x": cmd.x, "y": cmd.y}

    async def update_audio_config(self, slot_id: int, patch: Dict[str, Any]) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        merged = _deep_merge(slot.config.audio.model_dump(), patch)
        slot.config.audio = slot.config.audio.model_validate(merged)
        self.audio_router.configure_slot(slot_id, slot.config.audio)

        # Send mobile-relevant audio fields
        mobile_payload = {
            "input": slot.config.audio.input,
            "muted": slot.config.audio.muted,
            "sample_rate": slot.config.audio.sample_rate,
            "channels": slot.config.audio.channels,
            "bitrate_kbps": slot.config.audio.bitrate_kbps,
            "fallback_policy": slot.config.audio.fallback_policy,
        }
        await self.send_to_device(slot_id, build_envelope("audio_config", mobile_payload, slot_id=slot_id))

        aud = self.audio_router.get_slot_status(slot_id)
        slot.telemetry.audio_muted = slot.config.audio.muted
        slot.telemetry.audio_warning = aud["audio_warning"]
        if not slot.connected:
            slot.telemetry.active_audio_source = slot.config.audio.input

        await self.broadcast_dashboards(
            "slot_update",
            {"slot_id": slot_id, "slot": slot.model_dump(), "audio": self.audio_router.summary()},
        )
        return slot

    async def update_power_config(self, slot_id: int, patch: Dict[str, Any]) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        was_standby = slot.config.power.standby_sleep
        merged = _deep_merge(slot.config.power.model_dump(), patch)
        slot.config.power = slot.config.power.model_validate(merged)
        slot.telemetry.stealth_active = slot.config.power.stealth_black_screen
        slot.telemetry.standby_active = slot.config.power.standby_sleep
        self.stream_manager.get_worker(slot_id).set_standby(slot.config.power.standby_sleep)
        if was_standby and not slot.config.power.standby_sleep:
            self._restart_real_device_ingest(slot_id)

        await self.send_to_device(slot_id, build_envelope("power_control", slot.config.power.model_dump(), slot_id=slot_id))
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot

    async def update_color_adjustments(self, slot_id: int, patch: Dict[str, Any]) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        merged = _deep_merge(slot.config.color.model_dump(), patch)
        slot.config.color = slot.config.color.model_validate(merged)
        self.stream_manager.get_worker(slot_id).update_processing(color=slot.config.color)
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot

    async def update_transport_preference(self, slot_id: int, pref: str) -> CameraSlotState:
        slot = self._validate_slot(slot_id)
        slot.config.transport_preference = pref  # type: ignore[assignment]
        primary_ip = self.transport_manager.lan_ips[0] if self.transport_manager.lan_ips else "127.0.0.1"
        if pref in ("usb", "wifi"):
            # Switch PC Hub's FFmpeg listener immediately to match the requested transport!
            if slot.connected and slot.device.platform in ("android", "ios"):
                w, h = _parse_resolution(slot.config.stream.resolution)
                target_ffmpeg_transport = "tcp" if pref == "usb" else slot.config.stream.transport
                self.stream_manager.get_worker(slot_id).start_ingest(
                    transport=target_ffmpeg_transport,
                    codec=slot.config.stream.codec,
                    width=min(w, 1280),
                    height=min(h, 720),
                )
            ingest_url = (
                f"tcp://127.0.0.1:{slot.tcp_port}"
                if pref == "usb"
                else f"srt://{primary_ip}:{slot.srt_port}?mode=caller&latency=20&transtype=live&tlpktdrop=1&nakreport=0&streamid=cam_{slot_id}"
            )
            await self.send_to_device(
                slot_id,
                build_envelope("transport_switch", {"target_transport": pref, "ingest_url": ingest_url}, slot_id=slot_id),
            )
        await self.broadcast_dashboards("slot_update", {"slot_id": slot_id, "slot": slot.model_dump()})
        return slot

    # --- Profiles ---

    def _apply_profile_sync(self, profile: Any) -> None:
        self.active_profile_name = profile.name
        self.switcher.state.program_slot = profile.switcher.program_slot
        self.switcher.state.preview_slot = profile.switcher.preview_slot
        self.switcher.state.audio_follows_video = profile.switcher.audio_follows_video
        self.switcher.state.notebook_saver_mode = profile.switcher.notebook_saver_mode
        self.switcher.state.notebook_inactive_fps = profile.switcher.notebook_inactive_fps
        self.audio_router.set_afv(profile.switcher.audio_follows_video, profile.switcher.program_slot)

        for sid in range(1, MAX_SLOTS + 1):
            cfg = profile.slots.get(str(sid))
            if cfg is not None:
                self.slots[sid].config = cfg.model_copy(deep=True)
                self.audio_router.configure_slot(sid, cfg.audio)
                apply_pc_transforms = self.slots[sid].device.platform not in ("android", "ios")
                self.stream_manager.get_worker(sid).update_processing(
                    color=cfg.color,
                    rotate=cfg.camera.rotate if apply_pc_transforms else 0,
                    flip_h=cfg.camera.flip_h if apply_pc_transforms else False,
                    flip_v=cfg.camera.flip_v if apply_pc_transforms else False,
                )
                self.stream_manager.get_worker(sid).set_standby(cfg.power.standby_sleep)
        self._sync_notebook_saver_local()

    async def apply_profile(self, name: str) -> Dict[str, Any]:
        profile = self.profile_manager.load_profile(name)
        self._apply_profile_sync(profile)
        await self.switcher.apply_state(profile.switcher)

        # Push updated configurations to all connected devices
        for sid in range(1, MAX_SLOTS + 1):
            if sid in self.device_sockets:
                cfg = self.slots[sid].config
                await self.send_to_device(
                    sid, build_envelope("stream_config", self._effective_stream_payload(sid), slot_id=sid)
                )
                await self.send_to_device(sid, build_envelope("camera_control", cfg.camera.model_dump(), slot_id=sid))
                await self.send_to_device(
                    sid,
                    build_envelope(
                        "audio_config",
                        {
                            "input": cfg.audio.input,
                            "muted": cfg.audio.muted,
                            "sample_rate": cfg.audio.sample_rate,
                            "channels": cfg.audio.channels,
                            "bitrate_kbps": cfg.audio.bitrate_kbps,
                            "fallback_policy": cfg.audio.fallback_policy,
                        },
                        slot_id=sid,
                    ),
                )
                await self.send_to_device(sid, build_envelope("power_control", cfg.power.model_dump(), slot_id=sid))

        evt = self.log_event("success", "profile", f"Loaded profile '{profile.name}' across all 4 cameras.")
        await self.broadcast_event(evt)
        state = self.get_full_state()
        await self.broadcast_dashboards("full_state", state)
        return state

    async def save_current_profile(self, name: str, description: str = "") -> Dict[str, Any]:
        slot_cfgs = {sid: slot.config for sid, slot in self.slots.items()}
        profile = self.profile_manager.save_profile(name, self.switcher.state, slot_cfgs, description=description)
        self.active_profile_name = profile.name
        evt = self.log_event("success", "profile", f"Saved profile '{profile.name}' to /profiles/{profile.name}.json")
        await self.broadcast_event(evt)
        await self.broadcast_dashboards(
            "profiles_update",
            {"active_profile": self.active_profile_name, "profiles": self.profile_manager.list_profiles()},
        )
        return profile.model_dump()


def _parse_resolution(res: str) -> tuple[int, int]:
    try:
        w, h = res.lower().split("x")
        return int(w), int(h)
    except Exception:
        return 1920, 1080


def create_app(profiles_dir: Path = PROFILES_DIR, enable_background: bool = True) -> FastAPI:
    hub = OmniCamHub(profiles_dir=profiles_dir, enable_background=enable_background)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        await hub.startup()
        try:
            yield
        finally:
            await hub.shutdown()

    app = FastAPI(title="OmniCam Hub", version="1.0.0", lifespan=lifespan)
    app.state.hub = hub

    if STATIC_DIR.is_dir():
        app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")

    # --- Dashboard, Health & OBS Clean Feed Pages ---

    @app.get("/health")
    async def health_check():
        return {"service": "omnicam-hub", "status": "ok", "version": HUB_VERSION}

    # --- Built-in LAN/USB OTA Android APK Updater API ---

    @app.get("/api/app/version")
    async def api_app_version():
        return get_android_app_version_info()

    @app.get("/api/app/download")
    async def api_app_download():
        apk_path = resolve_latest_apk_path()
        if apk_path is None:
            raise HTTPException(
                status_code=404,
                detail="No Android APK found. Build mobile_android or place an APK in pc_hub/updates/.",
            )
        info = get_android_app_version_info()
        return FileResponse(
            path=apk_path,
            media_type="application/vnd.android.package-archive",
            filename=info["apkFilename"],
        )

    @app.get("/", response_class=HTMLResponse)
    async def dashboard_index():
        index_path = STATIC_DIR / "index.html"
        if not index_path.is_file():
            return HTMLResponse("<h1>OmniCam Hub UI not found</h1>", status_code=404)
        return FileResponse(index_path, media_type="text/html", headers={"Cache-Control": "no-cache"})

    @app.get("/obs/program", response_class=HTMLResponse)
    async def obs_program_page():
        return FileResponse(STATIC_DIR / "obs_clean.html")

    @app.get("/obs/cam/{slot_id}", response_class=HTMLResponse)
    async def obs_cam_page(slot_id: int):
        hub._validate_slot(slot_id)
        return FileResponse(STATIC_DIR / "obs_clean.html")

    # --- MJPEG Streams for OBS Media Source ---

    @app.get("/stream/program.mjpeg")
    async def mjpeg_program():
        return StreamingResponse(
            hub.obs_output.mjpeg_stream("program", target_fps=PREVIEW_TARGET_FPS),
            media_type="multipart/x-mixed-replace; boundary=omnicamframe",
        )

    @app.get("/stream/cam/{slot_id}.mjpeg")
    async def mjpeg_cam(slot_id: int):
        hub._validate_slot(slot_id)
        return StreamingResponse(
            hub.obs_output.mjpeg_stream(f"cam_{slot_id}", target_fps=PREVIEW_TARGET_FPS),
            media_type="multipart/x-mixed-replace; boundary=omnicamframe",
        )

    # --- REST API ---

    @app.get("/api/state")
    async def api_get_state(request: Request):
        host = request.url.hostname or "127.0.0.1"
        return hub.get_full_state(host=host)

    @app.get("/api/switcher/state")
    async def api_switcher_state():
        return {"switcher": hub.switcher.state.model_dump(), "tally_map": hub.switcher.get_tally_map()}

    @app.post("/api/switcher/program/{slot_id}")
    async def api_set_program(slot_id: int):
        hub._validate_slot(slot_id)
        state = await hub.switcher.set_program(slot_id)
        return {"switcher": state.model_dump(), "tally_map": hub.switcher.get_tally_map()}

    @app.post("/api/switcher/preview/{slot_id}")
    async def api_set_preview(slot_id: int):
        hub._validate_slot(slot_id)
        state = await hub.switcher.set_preview(slot_id)
        return {"switcher": state.model_dump(), "tally_map": hub.switcher.get_tally_map()}

    @app.post("/api/switcher/cut")
    async def api_switcher_cut():
        state = await hub.switcher.cut()
        return {"switcher": state.model_dump(), "tally_map": hub.switcher.get_tally_map()}

    @app.post("/api/switcher/afv")
    async def api_switcher_afv(body: Dict[str, Any]):
        enabled = bool(body.get("enabled", False))
        state = await hub.switcher.set_afv(enabled)
        return {"switcher": state.model_dump()}

    @app.post("/api/switcher/notebook-saver")
    async def api_switcher_notebook_saver(body: Dict[str, Any]):
        enabled = bool(body.get("enabled", False))
        inactive_fps = body.get("inactive_fps")
        if inactive_fps is not None:
            inactive_fps = int(inactive_fps)
        state = await hub.switcher.set_notebook_saver(enabled, inactive_fps=inactive_fps)
        evt = hub.log_event(
            "info",
            "power",
            f"Notebook Saver Mode {'ENABLED' if state.notebook_saver_mode else 'DISABLED'} "
            f"(Active Program full FPS, inactive slots capped at {state.notebook_inactive_fps} fps).",
        )
        await hub.broadcast_event(evt)
        return {
            "switcher": state.model_dump(),
            "slots": {
                str(sid): {
                    "configured_fps": hub.slots[sid].config.stream.fps,
                    "effective_fps": hub.slots[sid].effective_fps,
                    "fps_throttled": hub.slots[sid].fps_throttled,
                }
                for sid in range(1, MAX_SLOTS + 1)
            },
        }

    @app.post("/api/cam/{slot_id}/stream")
    async def api_cam_stream(slot_id: int, patch: Dict[str, Any]):
        slot = await hub.update_stream_config(slot_id, patch)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/control")
    async def api_cam_control(slot_id: int, patch: Dict[str, Any]):
        slot = await hub.update_camera_control(slot_id, patch)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/tap-focus")
    async def api_cam_tap_focus(slot_id: int, cmd: TapToFocusCommand):
        return await hub.send_tap_to_focus(slot_id, cmd)

    @app.post("/api/cam/{slot_id}/audio")
    async def api_cam_audio(slot_id: int, patch: Dict[str, Any]):
        slot = await hub.update_audio_config(slot_id, patch)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/power")
    async def api_cam_power(slot_id: int, patch: Dict[str, Any]):
        slot = await hub.update_power_config(slot_id, patch)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/color")
    async def api_cam_color(slot_id: int, patch: Dict[str, Any]):
        slot = await hub.update_color_adjustments(slot_id, patch)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/transport")
    async def api_cam_transport(slot_id: int, body: TransportPreferenceUpdate):
        slot = await hub.update_transport_preference(slot_id, body.transport_preference)
        return slot.model_dump()

    @app.post("/api/cam/{slot_id}/ingest/start")
    async def api_start_ingest(slot_id: int, body: Optional[Dict[str, Any]] = None):
        slot = hub._validate_slot(slot_id)
        body = body or {}
        transport = body.get("transport", slot.config.stream.transport)
        codec = body.get("codec", slot.config.stream.codec)
        width = int(body.get("width", 1280))
        height = int(body.get("height", 720))
        ok = hub.stream_manager.get_worker(slot_id).start_ingest(
            transport=transport, codec=codec, width=width, height=height
        )
        return {"started": ok, "slot_id": slot_id, "transport": transport, "codec": codec}

    @app.post("/api/cam/{slot_id}/ingest/stop")
    async def api_stop_ingest(slot_id: int):
        hub._validate_slot(slot_id)
        hub.stream_manager.get_worker(slot_id).stop_ingest()
        return {"stopped": True, "slot_id": slot_id}

    @app.post("/api/obs/spout")
    async def api_toggle_spout(request: Request, body: Dict[str, Any]):
        enabled = bool(body.get("enabled", False))
        result = hub.obs_output.set_spout_enabled(enabled)
        host = request.url.hostname or "127.0.0.1"
        return {"result": result, "obs": hub.obs_output.get_obs_info(base_host=host)}

    # --- Audio Device Output API ---

    @app.get("/api/audio/devices")
    async def api_audio_devices():
        return {
            "sounddevice_available": hub.audio_router._sd_available,
            "devices": hub.audio_router.list_output_devices(),
        }

    @app.post("/api/audio/output")
    async def api_audio_output(req: AudioOutputSelectRequest):
        return hub.audio_router.configure_output(req.device_index, req.enabled)

    # --- Profile CRUD API ---

    @app.get("/api/profiles")
    async def api_list_profiles():
        return {"active": hub.active_profile_name, "profiles": hub.profile_manager.list_profiles()}

    @app.post("/api/profiles/{name}")
    async def api_save_profile(name: str, req: Optional[ProfileSaveRequest] = None):
        try:
            desc = req.description if req else ""
            return await hub.save_current_profile(name, description=desc)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.post("/api/profiles/{name}/load")
    async def api_load_profile(name: str):
        try:
            return await hub.apply_profile(name)
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc))
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))

    @app.delete("/api/profiles/{name}")
    async def api_delete_profile(name: str):
        deleted = hub.profile_manager.delete_profile(name)
        if not deleted:
            raise HTTPException(status_code=404, detail=f"Profile '{name}' not found.")
        await hub.broadcast_dashboards(
            "profiles_update",
            {"active_profile": hub.active_profile_name, "profiles": hub.profile_manager.list_profiles()},
        )
        return {"deleted": True, "name": name}

    # --- WebSockets ---

    @app.websocket("/ws/device")
    async def ws_device_endpoint(ws: WebSocket):
        await ws.accept()
        assigned_slot: Optional[int] = None
        try:
            while True:
                raw = await ws.receive_text()
                try:
                    msg = parse_envelope(raw)
                except Exception as exc:
                    await ws.send_json(build_envelope("error", {"code": "BAD_JSON", "message": str(exc)}))
                    continue

                if msg["type"] == "device_hello":
                    assigned_slot = await hub.handle_device_hello(ws, msg)
                    if assigned_slot is None:
                        await ws.close(code=1008, reason="All slots full")
                        return
                elif assigned_slot is not None:
                    await hub.handle_device_message(assigned_slot, ws, msg)
                else:
                    await ws.send_json(
                        build_envelope("error", {"code": "HANDSHAKE_REQUIRED", "message": "Send device_hello first."})
                    )
        except WebSocketDisconnect:
            pass
        except Exception as exc:
            logger.debug("Device WS error (slot=%s): %s", assigned_slot, exc)
        finally:
            if assigned_slot is not None:
                await hub.handle_device_disconnect(assigned_slot, ws)

    @app.websocket("/ws/device_frame/{slot_id}")
    async def ws_device_frame_ingest(ws: WebSocket, slot_id: int):
        """High-speed binary JPEG ingest used by test_simulator.py synthetic mode."""
        if slot_id not in hub.slots:
            await ws.close(code=1008)
            return
        await ws.accept()
        worker = hub.stream_manager.get_worker(slot_id)
        try:
            while True:
                jpeg_bytes = await ws.receive_bytes()
                worker.inject_jpeg_frame(jpeg_bytes, source_mode="SIM")
        except WebSocketDisconnect:
            pass
        except Exception:
            pass

    @app.websocket("/ws/dashboard")
    async def ws_dashboard_endpoint(ws: WebSocket):
        await ws.accept()
        hub.dashboard_sockets.add(ws)
        host = ws.url.hostname or "127.0.0.1"
        try:
            await ws.send_json({"type": "full_state", "timestamp_ms": now_ms(), "payload": hub.get_full_state(host=host)})
            while True:
                msg = await ws.receive_json()
                action = msg.get("action")
                data = msg.get("payload") or {}
                slot_id = msg.get("slot_id")

                try:
                    if action == "switch_program":
                        await hub.switcher.set_program(int(slot_id))
                    elif action == "switch_preview":
                        await hub.switcher.set_preview(int(slot_id))
                    elif action == "cut":
                        await hub.switcher.cut()
                    elif action == "set_afv":
                        await hub.switcher.set_afv(bool(data.get("enabled", False)))
                    elif action == "set_notebook_saver":
                        enabled = bool(data.get("enabled", False))
                        inactive_fps = data.get("inactive_fps")
                        state = await hub.switcher.set_notebook_saver(
                            enabled,
                            inactive_fps=int(inactive_fps) if inactive_fps is not None else None,
                        )
                        evt = hub.log_event(
                            "info",
                            "power",
                            f"Notebook Saver Mode {'ENABLED' if state.notebook_saver_mode else 'DISABLED'} "
                            f"(inactive slots -> {state.notebook_inactive_fps} fps).",
                        )
                        await hub.broadcast_event(evt)
                    elif action == "stream_config":
                        await hub.update_stream_config(int(slot_id), data)
                    elif action == "camera_control":
                        await hub.update_camera_control(int(slot_id), data)
                    elif action == "audio_config":
                        await hub.update_audio_config(int(slot_id), data)
                    elif action == "power_control":
                        await hub.update_power_config(int(slot_id), data)
                    elif action == "color_adjust":
                        await hub.update_color_adjustments(int(slot_id), data)
                    elif action == "tap_to_focus":
                        await hub.send_tap_to_focus(int(slot_id), TapToFocusCommand.model_validate(data))
                    elif action == "transport_preference":
                        await hub.update_transport_preference(int(slot_id), str(data.get("transport_preference", "auto")))
                    elif action == "load_profile":
                        await hub.apply_profile(str(data.get("name")))
                    elif action == "save_profile":
                        await hub.save_current_profile(str(data.get("name")), str(data.get("description", "")))
                except Exception as exc:
                    await ws.send_json({"type": "error", "payload": {"message": str(exc)}})
        except WebSocketDisconnect:
            pass
        finally:
            hub.dashboard_sockets.discard(ws)

    @app.websocket("/ws/preview/{feed}")
    async def ws_preview_stream(ws: WebSocket, feed: str):
        """Zero-waste Web Preview push: encodes JPEG ONLY while active_browsers > 0.
        Disconnecting NEVER stops mobile ingest, UDP relay, or Spout2 60fps publishing!
        """
        valid = {"program", "cam_1", "cam_2", "cam_3", "cam_4"}
        if feed not in valid:
            await ws.close(code=1008)
            return
        await ws.accept()
        client_id = f"ws-{feed}-{id(ws)}-{time.monotonic_ns()}"
        hub.stream_manager.register_browser(client_id, feed)
        last_seq = -1
        last_sent = 0.0
        interval = 1.0 / max(1, PREVIEW_TARGET_FPS)
        try:
            while True:
                jpeg, seq = await asyncio.to_thread(hub.obs_output.get_feed_jpeg, feed)
                now = time.monotonic()
                if seq != last_seq or (now - last_sent) >= 1.5:
                    try:
                        await asyncio.wait_for(ws.send_bytes(jpeg), timeout=0.5)
                        last_seq = seq
                        last_sent = now
                    except asyncio.TimeoutError:
                        last_seq = seq
                await asyncio.sleep(interval)
        except WebSocketDisconnect:
            pass
        except Exception:
            pass
        finally:
            # ONLY decrement active_browsers — NEVER stop ingest or Spout2!
            hub.stream_manager.unregister_browser(client_id, feed)

    return app


app = create_app()
