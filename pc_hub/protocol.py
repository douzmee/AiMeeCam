"""Unified JSON WebSocket protocol helpers matching docs/protocol_spec.md v1.0."""

from __future__ import annotations

import json
import time
import uuid
from typing import Any, Dict, Optional

PROTOCOL_VERSION = "1.0"

TALLY_COLORS: Dict[str, str] = {
    "program": "#EF4444",
    "preview": "#22C55E",
    "idle": "#000000",
}


def now_ms() -> int:
    return int(time.time() * 1000)


def build_envelope(
    msg_type: str,
    payload: Dict[str, Any],
    slot_id: Optional[int] = None,
    msg_id: Optional[str] = None,
) -> Dict[str, Any]:
    """Construct a protocol v1.0 compliant JSON message dictionary."""
    return {
        "version": PROTOCOL_VERSION,
        "type": msg_type,
        "id": msg_id or str(uuid.uuid4()),
        "timestamp_ms": now_ms(),
        "slot_id": slot_id,
        "payload": payload,
    }


def parse_envelope(raw_text: str) -> Dict[str, Any]:
    """Parse and lightly validate an incoming WebSocket JSON envelope."""
    data = json.loads(raw_text)
    if not isinstance(data, dict):
        raise ValueError("Protocol message must be a JSON object.")
    if "type" not in data or not isinstance(data["type"], str):
        raise ValueError("Protocol message missing string 'type' field.")
    if "payload" not in data or not isinstance(data["payload"], dict):
        data["payload"] = {}
    data.setdefault("version", PROTOCOL_VERSION)
    data.setdefault("id", str(uuid.uuid4()))
    data.setdefault("timestamp_ms", now_ms())
    data.setdefault("slot_id", None)
    return data


def build_tally_message(slot_id: int, state: str, program_slot: int, preview_slot: int) -> Dict[str, Any]:
    return build_envelope(
        "tally_state",
        {
            "state": state,
            "program_slot": program_slot,
            "preview_slot": preview_slot,
            "border_hex": TALLY_COLORS.get(state, "#000000"),
        },
        slot_id=slot_id,
    )
