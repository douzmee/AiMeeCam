"""Named JSON Profile Manager storing full 4-camera + audio + color + switcher configs in /profiles."""

from __future__ import annotations

import json
import logging
import re
import time
from pathlib import Path
from typing import Dict, List

from .config import MAX_SLOTS, PROFILES_DIR
from .models import CameraSlotConfig, HubProfile, SwitcherState

logger = logging.getLogger("omnicam.profiles")

SAFE_NAME_RE = re.compile(r"[^a-zA-Z0-9_\- ]+")


def sanitize_profile_name(name: str) -> str:
    cleaned = SAFE_NAME_RE.sub("", name.strip()).replace(" ", "_")
    if not cleaned:
        raise ValueError("Profile name must contain alphanumeric characters.")
    return cleaned[:64]


class ProfileManager:
    """CRUD manager for `/profiles/*.json`."""

    def __init__(self, profiles_dir: Path = PROFILES_DIR) -> None:
        self.profiles_dir = Path(profiles_dir)
        self.profiles_dir.mkdir(parents=True, exist_ok=True)

    def _profile_path(self, name: str) -> Path:
        safe = sanitize_profile_name(name)
        return self.profiles_dir / f"{safe}.json"

    def list_profiles(self) -> List[Dict[str, object]]:
        items: List[Dict[str, object]] = []
        for path in sorted(self.profiles_dir.glob("*.json")):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
                items.append(
                    {
                        "name": path.stem,
                        "description": data.get("description", ""),
                        "updated_at_ms": data.get("updated_at_ms", int(path.stat().st_mtime * 1000)),
                    }
                )
            except Exception as exc:
                logger.warning("Skipping invalid profile %s: %s", path.name, exc)
        return items

    def load_profile(self, name: str) -> HubProfile:
        path = self._profile_path(name)
        if not path.is_file():
            raise FileNotFoundError(f"Profile '{name}' does not exist.")
        raw = json.loads(path.read_text(encoding="utf-8"))
        profile = HubProfile.model_validate(raw)
        # Ensure all 4 slots exist in the loaded profile
        for slot_id in range(1, MAX_SLOTS + 1):
            key = str(slot_id)
            if key not in profile.slots:
                profile.slots[key] = CameraSlotConfig(label=f"CAM {slot_id}")
        return profile

    def save_profile(
        self,
        name: str,
        switcher: SwitcherState,
        slot_configs: Dict[int, CameraSlotConfig],
        description: str = "",
    ) -> HubProfile:
        safe_name = sanitize_profile_name(name)
        profile = HubProfile(
            name=safe_name,
            description=description,
            updated_at_ms=int(time.time() * 1000),
            switcher=switcher.model_copy(deep=True),
            slots={str(sid): cfg.model_copy(deep=True) for sid, cfg in slot_configs.items()},
        )
        target = self._profile_path(safe_name)
        tmp = target.with_suffix(".json.tmp")
        tmp.write_text(profile.model_dump_json(indent=2), encoding="utf-8")
        tmp.replace(target)
        logger.info("Saved profile '%s' -> %s", safe_name, target)
        return profile

    def delete_profile(self, name: str) -> bool:
        path = self._profile_path(name)
        if not path.is_file():
            return False
        path.unlink()
        logger.info("Deleted profile '%s'", path.stem)
        return True
