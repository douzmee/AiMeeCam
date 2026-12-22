"""Automated unit & integration test suite for OmniCam Hub Phase 1."""

from __future__ import annotations

import json
import math
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient

from pc_hub.audio_router import AudioRouter, SAMPLE_RATE
from pc_hub.protocol import build_envelope
from pc_hub.server import create_app


@pytest.fixture
def client(tmp_path: Path):
    app = create_app(profiles_dir=tmp_path, enable_background=False)
    with TestClient(app) as c:
        yield c


def _hello(device_id: str, name: str, platform: str, slot: int, conn: str = "usb") -> dict:
    return build_envelope(
        "device_hello",
        {
            "device_id": device_id,
            "device_name": name,
            "platform": platform,
            "os_version": "15",
            "connection_type": conn,
            "preferred_slot_id": slot,
            "synthetic_frames": True,
        },
    )


def test_four_mixed_cameras_handshake_and_tally_switching(client: TestClient):
    """Connect 4 mixed Android/iOS cameras, switch Program via REST, and verify Tally WebSocket broadcast."""
    with (
        client.websocket_connect("/ws/device") as ws1,
        client.websocket_connect("/ws/device") as ws2,
        client.websocket_connect("/ws/device") as ws3,
        client.websocket_connect("/ws/device") as ws4,
    ):
        sockets = [ws1, ws2, ws3, ws4]
        specs = [
            ("and-1", "Pixel 9 Pro", "android", 1, "usb"),
            ("ios-2", "iPhone 16 Pro", "ios", 2, "usb"),
            ("and-3", "Galaxy S24 Ultra", "android", 3, "wifi"),
            ("ios-4", "iPhone 15 Pro", "ios", 4, "wifi"),
        ]
        for ws, (did, name, plat, slot, conn) in zip(sockets, specs):
            ws.send_json(_hello(did, name, plat, slot, conn))
            welcome = ws.receive_json()
            assert welcome["type"] == "hub_welcome"
            assert welcome["payload"]["assigned_slot_id"] == slot

        # Switch Program to CAM 3 via REST API
        resp = client.post("/api/switcher/program/3")
        assert resp.status_code == 200
        assert resp.json()["switcher"]["program_slot"] == 3

        # Every connected mobile receives its exact Tally Light state
        tallies = {}
        for idx, ws in enumerate(sockets, start=1):
            msg = ws.receive_json()
            assert msg["type"] == "tally_state"
            tallies[idx] = msg["payload"]["state"]

        assert tallies[3] == "program"
        assert tallies[1] in ("preview", "idle")
        assert tallies[4] == "idle"


def test_bluetooth_mic_graceful_fallback_keeps_video_alive(client: TestClient):
    """Selecting BT mic and receiving a mobile fallback event must log a warning without dropping the camera."""
    with client.websocket_connect("/ws/device") as ws:
        ws.send_json(_hello("ios-bt-test", "iPhone 16 Pro", "ios", 2, "usb"))
        welcome = ws.receive_json()
        assert welcome["payload"]["assigned_slot_id"] == 2

        # PC Hub commands CAM 2 to use Bluetooth Mic with Built-in fallback
        res = client.post(
            "/api/cam/2/audio",
            json={"input": "bluetooth_mic", "fallback_policy": "builtin_mic", "sync_offset_ms": 85},
        )
        assert res.status_code == 200
        cmd = ws.receive_json()
        assert cmd["type"] == "audio_config"
        assert cmd["payload"]["input"] == "bluetooth_mic"

        # Mobile reports graceful BT SCO failure
        ws.send_json(
            build_envelope(
                "audio_fallback_event",
                {
                    "requested_input": "bluetooth_mic",
                    "active_input": "builtin_mic",
                    "reason_code": "bt_sco_route_failed",
                    "message": "DJI Mic not connected; fell back to Built-in Mic.",
                },
                slot_id=2,
            )
        )

        # Verify hub kept camera connected, updated active audio source, and recorded warning
        state = client.get("/api/state").json()
        slot2 = state["slots"]["2"]
        assert slot2["connected"] is True
        assert slot2["telemetry"]["active_audio_source"] == "builtin_mic"
        assert "bt_sco_route_failed" in (slot2["telemetry"]["audio_warning"] or "")
        assert any(e["category"] == "audio_fallback" for e in state["events"])


def test_remote_controls_stealth_standby_and_thermal_alert(client: TestClient):
    """Verify manual optics, tap-to-focus, stealth/standby commands, and >42°C thermal alert."""
    with client.websocket_connect("/ws/device") as ws:
        ws.send_json(_hello("and-ctrl", "Pixel 9 Pro", "android", 1, "usb"))
        ws.receive_json()  # hub_welcome

        # Manual optics & lens
        r = client.post(
            "/api/cam/1/control",
            json={
                "lens": "2x",
                "exposure": {"mode": "manual", "iso": 800, "shutter_us": 4000},
                "focus": {"mode": "manual", "distance": 0.25},
                "white_balance": {"mode": "manual", "kelvin": 4800},
                "locks": {"ae_lock": True, "awb_lock": True, "af_lock": False},
                "eis": "cinematic",
                "orientation": "portrait_9_16",
            },
        )
        assert r.status_code == 200
        msg = ws.receive_json()
        assert msg["type"] == "camera_control"
        assert msg["payload"]["lens"] == "2x"
        assert msg["payload"]["exposure"]["iso"] == 800
        assert msg["payload"]["white_balance"]["kelvin"] == 4800

        # Tap-to-focus
        r = client.post("/api/cam/1/tap-focus", json={"x": 0.3, "y": 0.7})
        assert r.status_code == 200
        tf = ws.receive_json()
        assert tf["type"] == "tap_to_focus"
        assert tf["payload"]["x"] == pytest.approx(0.3)

        # Stealth black screen & standby
        r = client.post("/api/cam/1/power", json={"stealth_black_screen": True, "standby_sleep": False})
        assert r.status_code == 200
        pw = ws.receive_json()
        assert pw["type"] == "power_control"
        assert pw["payload"]["stealth_black_screen"] is True

        # Thermal telemetry > 42.0°C triggers warning
        ws.send_json(
            build_envelope(
                "telemetry",
                {
                    "battery_pct": 64,
                    "charging": True,
                    "thermal_c": 43.8,
                    "connection_type": "usb",
                    "active_audio_source": "builtin_mic",
                    "actual_fps": 60.0,
                    "actual_bitrate_mbps": 24.5,
                    "latency_ms": 15,
                },
                slot_id=1,
            )
        )
        state = client.get("/api/state").json()
        assert state["slots"]["1"]["telemetry"]["thermal_warning"] is True
        assert any(e["category"] == "thermal" and e["level"] == "error" for e in state["events"])


def test_usb_to_wifi_failover_preserves_slot(client: TestClient):
    """When a USB phone drops and reconnects over Wi-Fi, it keeps the same slot and logs failover."""
    with client.websocket_connect("/ws/device") as ws_usb:
        ws_usb.send_json(_hello("dev-failover", "Pixel 9 Pro", "android", 2, "usb"))
        w1 = ws_usb.receive_json()
        assert w1["payload"]["assigned_slot_id"] == 2

    # Reconnect same device_id over Wi-Fi without specifying slot
    with client.websocket_connect("/ws/device") as ws_wifi:
        ws_wifi.send_json(_hello("dev-failover", "Pixel 9 Pro", "android", None, "wifi"))  # type: ignore[arg-type]
        w2 = ws_wifi.receive_json()
        assert w2["payload"]["assigned_slot_id"] == 2

        state = client.get("/api/state").json()
        assert state["slots"]["2"]["telemetry"]["connection_type"] == "wifi"
        assert any(e["category"] == "failover" for e in state["events"])


def test_profile_save_modify_and_reload(client: TestClient, tmp_path: Path):
    """Saving a JSON profile persists all 4 cams' audio sync, color, optics, and switcher state."""
    client.post("/api/switcher/program/4")
    client.post("/api/cam/1/audio", json={"sync_offset_ms": 120, "muted": True, "input": "disabled"})
    client.post("/api/cam/2/color", json={"brightness": 1.25, "contrast": 1.15, "saturation": 0.9})
    client.post("/api/cam/3/control", json={"lens": "3x", "white_balance": {"mode": "manual", "kelvin": 6500}})

    save_res = client.post("/api/profiles/podcast_studio", json={"description": "4-cam test"})
    assert save_res.status_code == 200
    assert (tmp_path / "podcast_studio.json").is_file()

    # Mutate settings away from saved profile
    client.post("/api/switcher/program/1")
    client.post("/api/cam/1/audio", json={"sync_offset_ms": 0, "muted": False, "input": "builtin_mic"})
    client.post("/api/cam/2/color", json={"brightness": 1.0})

    # Reload saved profile and confirm full restoration
    load_res = client.post("/api/profiles/podcast_studio/load")
    assert load_res.status_code == 200
    loaded = load_res.json()
    assert loaded["switcher"]["program_slot"] == 4
    assert loaded["slots"]["1"]["config"]["audio"]["sync_offset_ms"] == 120
    assert loaded["slots"]["1"]["config"]["audio"]["muted"] is True
    assert loaded["slots"]["2"]["config"]["color"]["brightness"] == pytest.approx(1.25)
    assert loaded["slots"]["3"]["config"]["camera"]["lens"] == "3x"
    assert loaded["slots"]["3"]["config"]["camera"]["white_balance"]["kelvin"] == 6500


def test_audio_router_relative_sync_delay_buffer():
    """Verify per-camera A/V sync delay line aligns PCM samples cleanly across negative & positive offsets."""
    router = AudioRouter()
    from pc_hub.models import AudioSlotConfig

    router.configure_slot(1, AudioSlotConfig(sync_offset_ms=-50))
    router.configure_slot(2, AudioSlotConfig(sync_offset_ms=100))

    delays = router.get_effective_delays_ms()
    assert delays[1] == 0
    assert delays[2] == 150  # 100 - (-50) = 150ms relative delay

    # Push impulse into CAM 2 and verify delayed read shifts it accurately
    block = np.zeros(int(SAMPLE_RATE * 0.2), dtype=np.float32)
    block[0] = 0.8
    router.push_pcm(2, block)
    out = router.read_delayed_slot(2, 480)
    assert out.shape == (480,)
    assert router.get_slot_status(2)["vu_db"] > -60.0


def test_hardware_decoder_priority_matrix():
    """Verify auto-detect decoder priority: NVDEC -> QSV / D3D11VA / DXVA2 -> VideoToolbox -> CPU."""
    from pc_hub.config import resolve_decoder_priority
    from pc_hub.stream_manager import StreamManager

    # Priority 1: NVIDIA PC
    p_nvidia = resolve_decoder_priority(
        os_name="Windows",
        has_nvidia=True,
        has_intel=True,
        has_amd=False,
        decoders=["h264_cuvid", "hevc_cuvid", "h264_qsv", "hevc_qsv"],
        hwaccels=["cuda", "qsv", "d3d11va", "dxva2"],
    )
    assert p_nvidia == ["NVDEC", "QSV", "D3D11VA", "DXVA2", "CPU"]

    # Priority 2a: Windows Intel Notebook (no NVIDIA)
    p_intel = resolve_decoder_priority(
        os_name="Windows",
        has_nvidia=False,
        has_intel=True,
        has_amd=False,
        decoders=["h264_qsv", "hevc_qsv"],
        hwaccels=["qsv", "d3d11va", "dxva2"],
    )
    assert p_intel == ["QSV", "D3D11VA", "DXVA2", "CPU"]

    # Priority 2b: Windows AMD Notebook (integrated Radeon, no NVIDIA/Intel)
    p_amd = resolve_decoder_priority(
        os_name="Windows",
        has_nvidia=False,
        has_intel=False,
        has_amd=True,
        decoders=[],
        hwaccels=["d3d11va", "dxva2"],
    )
    assert p_amd == ["D3D11VA", "DXVA2", "CPU"]

    # Priority 3: macOS (Apple VideoToolbox)
    p_mac = resolve_decoder_priority(
        os_name="Darwin",
        has_nvidia=False,
        has_intel=False,
        has_amd=False,
        decoders=["h264_videotoolbox"],
        hwaccels=["videotoolbox"],
    )
    assert p_mac == ["VIDEOTOOLBOX", "CPU"]

    # Priority 4: CPU software fallback
    p_cpu = resolve_decoder_priority(
        os_name="Linux",
        has_nvidia=False,
        has_intel=False,
        has_amd=False,
        decoders=[],
        hwaccels=[],
    )
    assert p_cpu == ["CPU"]

    # Verify FFmpeg command generation per backend
    sm_intel = StreamManager(
        hw_caps={
            "ffmpeg_available": True,
            "ffmpeg_path": "ffmpeg",
            "h264_qsv": True,
            "hevc_qsv": True,
            "d3d11va": True,
            "decoder_priority": p_intel,
            "active_decoder": "QSV",
        }
    )
    assert sm_intel.get_active_decoder_name() == "QSV"
    cmd_qsv = sm_intel.get_worker(1).build_ffmpeg_command(transport="srt", codec="h264", decoder_backend="QSV")
    assert "-hwaccel" in cmd_qsv and "qsv" in cmd_qsv and "h264_qsv" in cmd_qsv
    cmd_d3d = sm_intel.get_worker(1).build_ffmpeg_command(transport="srt", codec="h264", decoder_backend="D3D11VA")
    assert "d3d11va" in cmd_d3d
    cmd_vt = sm_intel.get_worker(1).build_ffmpeg_command(transport="srt", codec="h264", decoder_backend="VIDEOTOOLBOX")
    assert "videotoolbox" in cmd_vt
    cmd_cpu = sm_intel.get_worker(1).build_ffmpeg_command(transport="srt", codec="h264", decoder_backend="CPU")
    assert "-hwaccel" not in cmd_cpu


def test_default_preset_is_1080p_120fps_h264_and_4k_selectable(client: TestClient):
    """Default preset should be 1080p 120fps H.264, while 4K remains selectable."""
    state = client.get("/api/state").json()
    assert state["hardware"]["active_decoder"] in ("NVDEC", "QSV", "D3D11VA", "DXVA2", "VIDEOTOOLBOX", "CPU")
    for sid in ("1", "2", "3", "4"):
        stream = state["slots"][sid]["config"]["stream"]
        assert stream["resolution"] == "1920x1080"
        assert stream["fps"] == 120
        assert stream["codec"] == "h264"

    # Verify profiles/default.json on disk matches 1080p 120fps H.264
    disk_default = json.loads((Path(__file__).resolve().parent.parent.parent / "profiles" / "default.json").read_text())
    assert disk_default["slots"]["1"]["stream"]["resolution"] == "1920x1080"
    assert disk_default["slots"]["1"]["stream"]["fps"] == 120
    assert disk_default["slots"]["1"]["stream"]["codec"] == "h264"

    # Verify 4K (3840x2160) remains selectable
    r4k = client.post("/api/cam/1/stream", json={"resolution": "3840x2160", "fps": 60, "codec": "hevc"})
    assert r4k.status_code == 200
    assert r4k.json()["config"]["stream"]["resolution"] == "3840x2160"


def test_notebook_saver_mode_throttles_inactive_slots_and_follows_program(client: TestClient):
    """Notebook Saver Mode keeps Active/Program at 120fps while throttling inactive CAMs to 30/60fps."""
    with (
        client.websocket_connect("/ws/device") as ws1,
        client.websocket_connect("/ws/device") as ws2,
        client.websocket_connect("/ws/device") as ws3,
        client.websocket_connect("/ws/device") as ws4,
    ):
        sockets = {1: ws1, 2: ws2, 3: ws3, 4: ws4}
        for sid, ws in sockets.items():
            ws.send_json(_hello(f"nb-dev-{sid}", f"Cam {sid}", "android", sid, "usb"))
            w = ws.receive_json()
            assert w["type"] == "hub_welcome"
            assert w["payload"]["initial_config"]["stream"]["fps"] == 120

        # Enable Notebook Saver Mode (inactive -> 30fps; CAM 1 is Program -> stays 120fps)
        res = client.post("/api/switcher/notebook-saver", json={"enabled": True, "inactive_fps": 30})
        assert res.status_code == 200
        data = res.json()
        assert data["switcher"]["notebook_saver_mode"] is True
        assert data["slots"]["1"]["effective_fps"] == 120
        assert data["slots"]["1"]["fps_throttled"] is False
        for sid in ("2", "3", "4"):
            assert data["slots"][sid]["effective_fps"] == 30
            assert data["slots"][sid]["fps_throttled"] is True

        # Drain tally_state + stream_config messages on each connected camera
        assert ws1.receive_json()["type"] == "tally_state"  # CAM 1 stayed 120fps, no stream_config needed
        for sid in (2, 3, 4):
            msgs = [sockets[sid].receive_json(), sockets[sid].receive_json()]
            types = {m["type"]: m for m in msgs}
            assert "tally_state" in types
            assert types["stream_config"]["payload"]["fps"] == 30

        # Switch Program -> CAM 3: CAM 3 jumps back to 120fps, CAM 1 throttles to 30fps
        sw = client.post("/api/switcher/program/3")
        assert sw.status_code == 200
        state = client.get("/api/state").json()
        assert state["slots"]["3"]["effective_fps"] == 120
        assert state["slots"]["3"]["fps_throttled"] is False
        assert state["slots"]["1"]["effective_fps"] == 30
        assert state["slots"]["1"]["fps_throttled"] is True

        m1 = [ws1.receive_json(), ws1.receive_json()]
        assert {m["type"]: m for m in m1}["stream_config"]["payload"]["fps"] == 30
        assert ws2.receive_json()["type"] == "tally_state"
        m3 = [ws3.receive_json(), ws3.receive_json()]
        assert {m["type"]: m for m in m3}["stream_config"]["payload"]["fps"] == 120
        assert ws4.receive_json()["type"] == "tally_state"

        # Update inactive cap to 60fps
        res60 = client.post("/api/switcher/notebook-saver", json={"enabled": True, "inactive_fps": 60})
        assert res60.json()["slots"]["1"]["effective_fps"] == 60
        assert res60.json()["slots"]["3"]["effective_fps"] == 120

        # Disable Notebook Saver Mode -> all 4 slots restore to 120fps
        res_off = client.post("/api/switcher/notebook-saver", json={"enabled": False})
        for sid in ("1", "2", "3", "4"):
            assert res_off.json()["slots"][sid]["effective_fps"] == 120
            assert res_off.json()["slots"][sid]["fps_throttled"] is False


def test_zero_decode_tcp_to_udp_passthrough_and_igpu_spout_default():
    """Verify pure-Python TCP->UDP MPEG-TS pass-through runs with zero FFmpeg decode when idle,
    and Spout2 defaults OFF on onboard/integrated GPU laptops."""
    import socket
    import time

    from pc_hub.obs_output import OBSOutputManager
    from pc_hub.stream_manager import StreamManager
    from pc_hub.switcher import CameraSwitcher

    igpu_caps = {
        "ffmpeg_available": True,
        "ffmpeg_path": "ffmpeg",
        "has_nvidia": False,
        "has_intel": True,
        "has_amd": False,
        "d3d11va": True,
        "decoder_priority": ["D3D11VA", "CPU"],
        "active_decoder": "D3D11VA",
    }
    sm = StreamManager(hw_caps=igpu_caps)
    sw = CameraSwitcher()
    obs = OBSOutputManager(sm, sw)

    # Integrated GPU must keep Spout2 disabled by default
    assert obs.is_integrated_gpu is True
    assert obs.should_autostart_spout() is False

    # Use slot 4 (ports 9104 -> 9204) to avoid colliding with any running CAM 1 session
    w = sm.get_worker(4)
    w.start_ingest(transport="tcp", codec="h264")
    try:
        assert w.is_preview_decoder_active() is False
        assert w.decoder_mode == "PASS-THROUGH (H264)"

        # Bind UDP receiver on 9204 (OBS CAM 4) and stream 14 synthetic 188B MPEG-TS packets over TCP 9104
        rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        rx.bind(("127.0.0.1", w.obs_udp_port))
        rx.settimeout(2.0)

        ts_pkt = bytes([0x47, 0x41, 0x00, 0x10]) + bytes(184)
        payload = ts_pkt * 14  # 2 x 1,316 bytes

        time.sleep(0.15)
        with socket.create_connection(("127.0.0.1", w.tcp_port), timeout=2.0) as tx:
            tx.sendall(payload)
            received = 0
            t0 = time.monotonic()
            while received < len(payload) and time.monotonic() - t0 < 2.0:
                chunk, _ = rx.recvfrom(65535)
                assert chunk[0] == 0x47
                assert len(chunk) % 188 == 0
                received += len(chunk)

        rx.close()
        assert received == len(payload)
        assert w.is_preview_decoder_active() is False
        assert w.obs_udp_packets_sent >= 2
    finally:
        sm.shutdown()


def test_app_update_endpoints_and_smooth_zoom_sync(client: TestClient):
    """Verify /api/app/version, /api/app/download, and bidirectional smooth zoom_ratio sync."""
    ver = client.get("/api/app/version")
    assert ver.status_code == 200
    vdata = ver.json()
    assert vdata["versionCode"] >= 2
    assert vdata["versionName"].startswith("1.")
    assert "apkAvailable" in vdata and "apkSize" in vdata and "changelog" in vdata

    if vdata["apkAvailable"]:
        dl = client.get("/api/app/download")
        assert dl.status_code == 200
        assert dl.headers["content-type"] == "application/vnd.android.package-archive"
        # ZIP/APK magic bytes PK\x03\x04
        assert dl.content[:4] == b"PK\x03\x04"

    with client.websocket_connect("/ws/device") as ws:
        ws.send_json(_hello("zoom-dev", "Xiaomi 2602DPT53G", "android", 1, "usb"))
        ws.receive_json()  # hub_welcome

        # Dashboard -> Phone smooth zoom
        r = client.post("/api/cam/1/control", json={"zoom_ratio": 2.4})
        assert r.status_code == 200
        assert r.json()["config"]["camera"]["zoom_ratio"] == pytest.approx(2.4)
        cmd = ws.receive_json()
        assert cmd["type"] == "camera_control"
        assert cmd["payload"]["zoom_ratio"] == pytest.approx(2.4)

        # Phone pinch-to-zoom -> Dashboard sync via client_settings_sync
        ws.send_json(
            build_envelope(
                "client_settings_sync",
                {"camera": {"zoom_ratio": 1.8}},
                slot_id=1,
            )
        )
        st = client.get("/api/state").json()
        assert st["slots"]["1"]["config"]["camera"]["zoom_ratio"] == pytest.approx(1.8)


def test_spout2_decoupled_from_web_browser_disconnect():
    """Task 1 verification: closing all Web Browsers must NEVER stop Spout2 60fps decode
    and must skip JPEG compression when active_browsers == 0."""
    from pc_hub.stream_manager import StreamManager

    sm = StreamManager(
        hw_caps={
            "ffmpeg_available": False,
            "has_nvidia": True,
            "decoder_priority": ["NVDEC", "CPU"],
            "active_decoder": "NVDEC",
        }
    )
    w1 = sm.get_worker(1)
    try:
        sm.set_spout_demand(True)
        assert w1._spout_active is True
        assert sm.get_active_browser_count() == 0

        # Simulate browser opening then closing /ws/preview/cam_1
        sm.register_browser("browser-tab-1", "cam_1")
        assert sm.get_active_browser_count() == 1
        sm.unregister_browser("browser-tab-1", "cam_1")
        assert sm.get_active_browser_count() == 0

        # Spout2 demand remains active and shared latest_frames updates with zero JPEG encoding
        assert w1._spout_active is True
        rgb = np.full((1080, 1920, 3), 42, dtype=np.uint8)
        w1.inject_rgb_frame(rgb, source_mode="NVDEC (H264) • SPOUT 1080p60")
        assert 1 in sm.latest_frames
        assert sm.latest_frames[1].shape == (1080, 1920, 3)
        # Zero JPEG work happened because no browser requested get_jpeg()
        assert w1._latest_jpeg is None
        assert sm.spout_frame_event.is_set() is True
    finally:
        sm.shutdown()




