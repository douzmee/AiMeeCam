"""Camera Switcher (Program / Preview) and Tally Light coordinator."""

from __future__ import annotations

import logging
from typing import Awaitable, Callable, Dict, Optional

from .config import MAX_SLOTS
from .models import SwitcherState, TallyLiteral

logger = logging.getLogger("omnicam.switcher")

TallyCallback = Callable[[Dict[int, TallyLiteral], SwitcherState], Awaitable[None]]


class CameraSwitcher:
    """Instant Program/Preview switcher for CAM 1–4 with Tally state calculation."""

    def __init__(self) -> None:
        self.state = SwitcherState(program_slot=1, preview_slot=2, audio_follows_video=False)
        self._on_change: Optional[TallyCallback] = None

    def set_change_callback(self, callback: TallyCallback) -> None:
        self._on_change = callback

    def get_tally_map(self) -> Dict[int, TallyLiteral]:
        tally: Dict[int, TallyLiteral] = {}
        for slot_id in range(1, MAX_SLOTS + 1):
            if slot_id == self.state.program_slot:
                tally[slot_id] = "program"
            elif slot_id == self.state.preview_slot:
                tally[slot_id] = "preview"
            else:
                tally[slot_id] = "idle"
        return tally

    async def set_program(self, slot_id: int) -> SwitcherState:
        if slot_id < 1 or slot_id > MAX_SLOTS:
            raise ValueError(f"Invalid slot_id {slot_id}; expected 1..{MAX_SLOTS}")
        if slot_id != self.state.program_slot:
            previous_program = self.state.program_slot
            self.state.program_slot = slot_id
            if self.state.preview_slot == slot_id:
                self.state.preview_slot = previous_program
            self.state.transition_count += 1
            logger.info("Switched PROGRAM -> CAM %d (PREVIEW -> CAM %d)", self.state.program_slot, self.state.preview_slot)
        await self._notify()
        return self.state

    async def set_preview(self, slot_id: int) -> SwitcherState:
        if slot_id < 1 or slot_id > MAX_SLOTS:
            raise ValueError(f"Invalid slot_id {slot_id}; expected 1..{MAX_SLOTS}")
        if slot_id != self.state.program_slot:
            self.state.preview_slot = slot_id
        await self._notify()
        return self.state

    async def cut(self) -> SwitcherState:
        """Broadcast-style CUT: swap Program and Preview instantly."""
        prev = self.state.preview_slot
        self.state.preview_slot = self.state.program_slot
        self.state.program_slot = prev
        self.state.transition_count += 1
        logger.info("CUT executed: PROGRAM -> CAM %d, PREVIEW -> CAM %d", self.state.program_slot, self.state.preview_slot)
        await self._notify()
        return self.state

    async def set_afv(self, enabled: bool) -> SwitcherState:
        self.state.audio_follows_video = bool(enabled)
        await self._notify()
        return self.state

    async def set_notebook_saver(self, enabled: bool, inactive_fps: Optional[int] = None) -> SwitcherState:
        self.state.notebook_saver_mode = bool(enabled)
        if inactive_fps in (30, 60):
            self.state.notebook_inactive_fps = inactive_fps  # type: ignore[assignment]
        logger.info(
            "Notebook Saver Mode -> %s (inactive slots capped at %d fps)",
            "ON" if self.state.notebook_saver_mode else "OFF",
            self.state.notebook_inactive_fps,
        )
        await self._notify()
        return self.state

    async def apply_state(self, new_state: SwitcherState) -> SwitcherState:
        self.state.program_slot = max(1, min(MAX_SLOTS, new_state.program_slot))
        self.state.preview_slot = max(1, min(MAX_SLOTS, new_state.preview_slot))
        if self.state.preview_slot == self.state.program_slot:
            self.state.preview_slot = 2 if self.state.program_slot == 1 else 1
        self.state.audio_follows_video = new_state.audio_follows_video
        self.state.notebook_saver_mode = new_state.notebook_saver_mode
        self.state.notebook_inactive_fps = new_state.notebook_inactive_fps
        await self._notify()
        return self.state

    async def _notify(self) -> None:
        if self._on_change is not None:
            await self._on_change(self.get_tally_map(), self.state)
