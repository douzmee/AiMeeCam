"""Hybrid USB (Android ADB / iOS usbmuxd) + Wi-Fi LAN discovery and failover manager."""

from __future__ import annotations

import asyncio
import logging
import socket
import subprocess
from typing import Any, Dict, List, Optional, Set

from .config import HTTP_PORT, HUB_ID, MAX_SLOTS, SUBPROCESS_NO_WINDOW, TCP_BASE_PORT, find_adb, get_lan_ips

logger = logging.getLogger("omnicam.transport")


class TransportManager:
    """
    Manages:
      - Android USB detection & automatic `adb reverse` port forwarding
      - iOS `usbmuxd` availability check
      - mDNS (`_omnicam._tcp.local.`) LAN broadcast (optional zeroconf)
      - Device-to-slot affinity so USB-to-Wi-Fi failovers preserve slot & profile settings
    """

    def __init__(self) -> None:
        self.adb_path: Optional[str] = find_adb()
        self.lan_ips: List[str] = get_lan_ips()
        self.android_usb_serials: List[str] = []
        self.usbmuxd_available: bool = False
        self.mdns_active: bool = False
        self._forwarded_serials: Set[str] = set()
        self._task: Optional[asyncio.Task] = None
        self._zeroconf: Any = None
        self._service_info: Any = None

        # Remember device_id -> (slot_id, last_connection_type) for seamless USB <-> Wi-Fi failover
        self.device_slot_affinity: Dict[str, int] = {}
        self.device_last_transport: Dict[str, str] = {}

    async def start(self) -> None:
        self._start_mdns()
        self._task = asyncio.create_task(self._poll_loop(), name="OmniCam-TransportWatcher")

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None
        self._stop_mdns()

    def _start_mdns(self) -> None:
        try:
            from zeroconf import ServiceInfo, Zeroconf  # type: ignore

            primary_ip = self.lan_ips[0] if self.lan_ips else "127.0.0.1"
            self._zeroconf = Zeroconf()
            self._service_info = ServiceInfo(
                "_omnicam._tcp.local.",
                f"{HUB_ID}._omnicam._tcp.local.",
                addresses=[socket.inet_aton(primary_ip)],
                port=HTTP_PORT,
                properties={"hub_id": HUB_ID, "version": "1.0"},
            )
            self._zeroconf.register_service(self._service_info)
            self.mdns_active = True
            logger.info("mDNS advertised _omnicam._tcp.local. on %s:%d", primary_ip, HTTP_PORT)
        except Exception:
            self.mdns_active = False

    def _stop_mdns(self) -> None:
        if self._zeroconf and self._service_info:
            try:
                self._zeroconf.unregister_service(self._service_info)
                self._zeroconf.close()
            except Exception:
                pass
        self._zeroconf = None
        self._service_info = None
        self.mdns_active = False

    async def _poll_loop(self) -> None:
        while True:
            try:
                await asyncio.to_thread(self._scan_usb_devices)
            except Exception as exc:
                logger.debug("USB scan error: %s", exc)
            await asyncio.sleep(2.0)

    def _scan_usb_devices(self) -> None:
        # 1. Check Android ADB devices
        if not self.adb_path:
            self.adb_path = find_adb()

        if self.adb_path:
            try:
                out = subprocess.run(
                    [self.adb_path, "devices"],
                    capture_output=True,
                    text=True,
                    timeout=3,
                    check=False,
                    creationflags=SUBPROCESS_NO_WINDOW,
                ).stdout
                serials = []
                for line in out.splitlines()[1:]:
                    parts = line.strip().split()
                    if len(parts) >= 2 and parts[1] == "device":
                        serials.append(parts[0])
                self.android_usb_serials = serials

                # Verify active adb reverse tunnels on every connected serial (catches fast USB replugs!)
                for serial in serials:
                    if serial not in self._forwarded_serials or not self._has_active_reverse(serial):
                        self._setup_adb_reverse(serial)
                self._forwarded_serials.intersection_update(serials)
            except Exception:
                self.android_usb_serials = []

        # 2. Check iOS usbmuxd service on Windows (Apple Mobile Device Service listens on 127.0.0.1:27015)
        self.usbmuxd_available = self._probe_usbmuxd()

    def _has_active_reverse(self, serial: str) -> bool:
        """Check whether adb reverse rules for HTTP_PORT and CAM 1..4 TCP ports are active."""
        if not self.adb_path:
            return False
        try:
            out = subprocess.run(
                [self.adb_path, "-s", serial, "reverse", "--list"],
                capture_output=True,
                text=True,
                timeout=2,
                check=False,
                creationflags=SUBPROCESS_NO_WINDOW,
            ).stdout
            required = [f"tcp:{HTTP_PORT}"] + [f"tcp:{TCP_BASE_PORT + s}" for s in range(1, MAX_SLOTS + 1)]
            return all(tok in out for tok in required)
        except Exception:
            return False

    def _setup_adb_reverse(self, serial: str) -> None:
        if not self.adb_path:
            return
        ports = [HTTP_PORT] + [TCP_BASE_PORT + s for s in range(1, MAX_SLOTS + 1)]
        ok = True
        for port in ports:
            try:
                res = subprocess.run(
                    [self.adb_path, "-s", serial, "reverse", f"tcp:{port}", f"tcp:{port}"],
                    capture_output=True,
                    text=True,
                    timeout=3,
                    check=False,
                    creationflags=SUBPROCESS_NO_WINDOW,
                )
                if res.returncode != 0:
                    ok = False
            except Exception:
                ok = False
        if ok:
            self._forwarded_serials.add(serial)
            logger.info("Configured ADB USB reverse tunnels for Android device %s (ports %s)", serial, ports)

    @staticmethod
    def _probe_usbmuxd() -> bool:
        try:
            with socket.create_connection(("127.0.0.1", 27015), timeout=0.2):
                return True
        except OSError:
            return False

    def record_connection(self, device_id: str, slot_id: int, connection_type: str) -> Optional[str]:
        """
        Record device slot affinity and detect USB <-> Wi-Fi failover transitions.
        Returns transition kind ('usb_to_wifi_failover' | 'wifi_to_usb_upgrade') or None.
        """
        prev_transport = self.device_last_transport.get(device_id)
        self.device_slot_affinity[device_id] = slot_id
        self.device_last_transport[device_id] = connection_type

        if prev_transport == "usb" and connection_type == "wifi":
            return "usb_to_wifi_failover"
        if prev_transport == "wifi" and connection_type == "usb":
            return "wifi_to_usb_upgrade"
        return None

    def get_preferred_slot(self, device_id: str) -> Optional[int]:
        return self.device_slot_affinity.get(device_id)

    def summary(self) -> Dict[str, Any]:
        return {
            "hub_id": HUB_ID,
            "lan_ips": self.lan_ips,
            "adb_available": bool(self.adb_path),
            "android_usb_devices": self.android_usb_serials,
            "usbmuxd_available": self.usbmuxd_available,
            "mdns_active": self.mdns_active,
        }
