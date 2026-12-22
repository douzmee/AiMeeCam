"""Per-camera audio routing, Bluetooth Mic fallback handling, A/V sync delay buffer, and mixer."""

from __future__ import annotations

import logging
import math
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import numpy as np

from .config import MAX_SLOTS
from .models import AudioSlotConfig, HubEvent

logger = logging.getLogger("omnicam.audio")

SAMPLE_RATE = 48000
RING_BUFFER_SECONDS = 2.0
RING_BUFFER_SIZE = int(SAMPLE_RATE * RING_BUFFER_SECONDS)


@dataclass
class AudioChannelRuntime:
    slot_id: int
    config: AudioSlotConfig = field(default_factory=AudioSlotConfig)
    active_input: str = "builtin_mic"
    audio_warning: Optional[str] = None
    last_fallback_reason: Optional[str] = None
    last_fallback_ms: int = 0
    vu_db: float = -60.0
    ring_buffer: np.ndarray = field(default_factory=lambda: np.zeros(RING_BUFFER_SIZE, dtype=np.float32))
    write_pos: int = 0
    has_live_pcm: bool = False


class AudioRouter:
    """Manages independent audio channels for CAM 1–4 with sync delay & optional system output."""

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self.channels: Dict[int, AudioChannelRuntime] = {
            slot_id: AudioChannelRuntime(slot_id=slot_id)
            for slot_id in range(1, MAX_SLOTS + 1)
        }
        self._afv_enabled: bool = False
        self._program_slot: int = 1
        self._output_enabled: bool = False
        self._output_device_index: Optional[int] = None
        self._sd_stream: Any = None
        self._sd_available: bool = self._check_sounddevice()

    @staticmethod
    def _check_sounddevice() -> bool:
        try:
            import sounddevice  # noqa: F401
            return True
        except Exception:
            return False

    def configure_slot(self, slot_id: int, cfg: AudioSlotConfig) -> None:
        with self._lock:
            ch = self.channels[slot_id]
            prev_input = ch.config.input
            ch.config = cfg.model_copy(deep=True)
            # Clear stale BT warning when switching away from bluetooth_mic
            if cfg.input != "bluetooth_mic":
                ch.active_input = cfg.input
                ch.audio_warning = None
                ch.last_fallback_reason = None
            elif prev_input != "bluetooth_mic":
                ch.active_input = "bluetooth_mic"
                ch.audio_warning = None
            if cfg.input == "disabled" or cfg.muted:
                ch.vu_db = -60.0

    def set_afv(self, enabled: bool, program_slot: int) -> None:
        with self._lock:
            self._afv_enabled = enabled
            self._program_slot = program_slot

    def set_program_slot(self, program_slot: int) -> None:
        with self._lock:
            self._program_slot = program_slot

    def is_slot_audible(self, slot_id: int) -> bool:
        with self._lock:
            ch = self.channels[slot_id]
            if ch.config.muted or ch.active_input == "disabled":
                return False
            if self._afv_enabled and slot_id != self._program_slot:
                return False
            return True

    def handle_fallback_event(
        self,
        slot_id: int,
        requested_input: str,
        active_input: str,
        reason_code: str,
        message: str,
    ) -> HubEvent:
        """
        Gracefully handle a mobile Bluetooth Mic failure without disrupting video.
        Logs warning and updates channel state so the Dashboard surfaces the alert.
        """
        with self._lock:
            ch = self.channels[slot_id]
            ch.active_input = active_input
            ch.last_fallback_reason = reason_code
            ch.last_fallback_ms = int(time.time() * 1000)
            ch.audio_warning = f"[{reason_code}] {message}"
            if active_input == "disabled":
                ch.vu_db = -60.0

        logger.warning(
            "CAM %d audio fallback (%s -> %s, reason=%s): %s",
            slot_id,
            requested_input,
            active_input,
            reason_code,
            message,
        )
        return HubEvent(
            level="warning",
            category="audio_fallback",
            slot_id=slot_id,
            message=f"CAM {slot_id}: BT Mic fallback ({requested_input} → {active_input}) — {message}",
        )

    def update_active_source_from_telemetry(
        self,
        slot_id: int,
        active_source: str,
        level_db: Optional[float] = None,
    ) -> None:
        with self._lock:
            ch = self.channels[slot_id]
            ch.active_input = active_source
            if ch.config.input == "bluetooth_mic" and active_source == "bluetooth_mic":
                ch.audio_warning = None
            if level_db is not None and not ch.has_live_pcm:
                ch.vu_db = -60.0 if not self.is_slot_audible(slot_id) else max(-60.0, min(0.0, float(level_db)))

    def push_pcm(self, slot_id: int, samples: np.ndarray) -> None:
        """Push float32 mono PCM samples (-1.0..1.0) into a slot's circular sync delay buffer."""
        if samples.size == 0:
            return
        data = np.asarray(samples, dtype=np.float32).reshape(-1)
        n = data.size
        with self._lock:
            ch = self.channels[slot_id]
            ch.has_live_pcm = True
            if n >= RING_BUFFER_SIZE:
                ch.ring_buffer[:] = data[-RING_BUFFER_SIZE:]
                ch.write_pos = 0
            else:
                end = ch.write_pos + n
                if end <= RING_BUFFER_SIZE:
                    ch.ring_buffer[ch.write_pos:end] = data
                else:
                    first = RING_BUFFER_SIZE - ch.write_pos
                    ch.ring_buffer[ch.write_pos:] = data[:first]
                    ch.ring_buffer[: n - first] = data[first:]
                ch.write_pos = end % RING_BUFFER_SIZE

            rms = float(np.sqrt(np.mean(np.square(data)) + 1e-12))
            db = 20.0 * math.log10(max(rms, 1e-6))
            ch.vu_db = -60.0 if not self.is_slot_audible(slot_id) else max(-60.0, min(0.0, db))

    def get_effective_delays_ms(self) -> Dict[int, int]:
        """Compute non-negative relative delay (ms) per slot so negative offsets work across all 4 cams."""
        with self._lock:
            offsets = {sid: ch.config.sync_offset_ms for sid, ch in self.channels.items()}
            min_offset = min(offsets.values())
            return {sid: off - min_offset for sid, off in offsets.items()}

    def read_delayed_slot(self, slot_id: int, num_samples: int) -> np.ndarray:
        """Read delayed PCM samples for a single slot according to its A/V sync offset."""
        with self._lock:
            ch = self.channels[slot_id]
            delays = self.get_effective_delays_ms()
            delay_samples = int((delays[slot_id] / 1000.0) * SAMPLE_RATE)
            delay_samples = min(delay_samples, RING_BUFFER_SIZE - num_samples - 1)
            start = (ch.write_pos - delay_samples - num_samples) % RING_BUFFER_SIZE
            if start + num_samples <= RING_BUFFER_SIZE:
                out = ch.ring_buffer[start : start + num_samples].copy()
            else:
                first = RING_BUFFER_SIZE - start
                out = np.concatenate((ch.ring_buffer[start:], ch.ring_buffer[: num_samples - first]))
            gain = 10.0 ** (ch.config.gain_db / 20.0)
            return out * gain

    def read_mixed_frame(self, num_samples: int = 960) -> np.ndarray:
        """Mix all audible slots with their sync delay lines and soft-clip to [-1.0, 1.0]."""
        mixed = np.zeros(num_samples, dtype=np.float32)
        with self._lock:
            for slot_id in range(1, MAX_SLOTS + 1):
                if self.is_slot_audible(slot_id) and self.channels[slot_id].has_live_pcm:
                    mixed += self.read_delayed_slot(slot_id, num_samples)
        return np.tanh(mixed)

    def get_slot_status(self, slot_id: int) -> Dict[str, Any]:
        with self._lock:
            ch = self.channels[slot_id]
            delays = self.get_effective_delays_ms()
            return {
                "slot_id": slot_id,
                "requested_input": ch.config.input,
                "active_input": ch.active_input,
                "muted": ch.config.muted,
                "audible": self.is_slot_audible(slot_id),
                "gain_db": ch.config.gain_db,
                "sync_offset_ms": ch.config.sync_offset_ms,
                "effective_delay_ms": delays[slot_id],
                "fallback_policy": ch.config.fallback_policy,
                "audio_warning": ch.audio_warning,
                "vu_db": round(ch.vu_db, 1),
            }

    def list_output_devices(self) -> List[Dict[str, Any]]:
        if not self._sd_available:
            return []
        try:
            import sounddevice as sd

            devices = []
            for idx, dev in enumerate(sd.query_devices()):
                if dev.get("max_output_channels", 0) > 0:
                    devices.append(
                        {
                            "index": idx,
                            "name": dev["name"],
                            "channels": int(dev["max_output_channels"]),
                            "default_samplerate": int(dev.get("default_samplerate", SAMPLE_RATE)),
                        }
                    )
            return devices
        except Exception as exc:
            logger.debug("Could not enumerate audio output devices: %s", exc)
            return []

    def configure_output(self, device_index: Optional[int], enabled: bool) -> Dict[str, Any]:
        self.stop_output()
        self._output_device_index = device_index
        self._output_enabled = enabled and self._sd_available

        if self._output_enabled:
            try:
                import sounddevice as sd

                def _callback(outdata: np.ndarray, frames: int, _time: Any, _status: Any) -> None:
                    mono = self.read_mixed_frame(frames)
                    if outdata.shape[1] == 1:
                        outdata[:, 0] = mono
                    else:
                        outdata[:, 0] = mono
                        outdata[:, 1] = mono

                self._sd_stream = sd.OutputStream(
                    device=device_index,
                    samplerate=SAMPLE_RATE,
                    channels=2,
                    blocksize=960,
                    dtype="float32",
                    callback=_callback,
                )
                self._sd_stream.start()
                logger.info("Started live audio output stream on device index %s", device_index)
            except Exception as exc:
                logger.warning("Failed to open Windows audio output device %s: %s", device_index, exc)
                self._output_enabled = False
                self._sd_stream = None

        return {
            "sounddevice_available": self._sd_available,
            "enabled": self._output_enabled,
            "device_index": self._output_device_index,
        }

    def stop_output(self) -> None:
        if self._sd_stream is not None:
            try:
                self._sd_stream.stop()
                self._sd_stream.close()
            except Exception:
                pass
            self._sd_stream = None
        self._output_enabled = False

    def summary(self) -> Dict[str, Any]:
        return {
            "sounddevice_available": self._sd_available,
            "output_enabled": self._output_enabled,
            "output_device_index": self._output_device_index,
            "channels": {str(sid): self.get_slot_status(sid) for sid in range(1, MAX_SLOTS + 1)},
        }
