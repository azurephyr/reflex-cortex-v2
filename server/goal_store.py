"""Lock-free atomic shared-memory store for CURRENT_GOAL and latest keyframe."""

from __future__ import annotations

import hashlib
import time
from dataclasses import dataclass

from config import MAX_GOAL_CHARS


@dataclass(slots=True, frozen=True)
class GoalSnapshot:
    text: str
    version: int
    updated_at_ms: int


@dataclass(slots=True, frozen=True)
class FrameSnapshot:
    timestamp_ms: int
    webp_bytes: bytes
    digest: str
    received_at_monotonic: float


def cap_goal(goal: str) -> str:
    """Cap CURRENT_GOAL strictly under 6,000 characters."""
    cleaned = goal.strip()
    if len(cleaned) <= MAX_GOAL_CHARS:
        return cleaned
    return cleaned[:MAX_GOAL_CHARS]


class SharedState:
    """Holds the pinned CURRENT_GOAL and latest frame reference atomically.

    CPython reference assignment is atomic, so Reflex reads CURRENT_GOAL without
    waiting on the async Cortex task or any lock contention.
    """

    def __init__(self, initial_goal: str) -> None:
        now_ms = int(time.time() * 1000)
        self._goal: GoalSnapshot = GoalSnapshot(
            text=cap_goal(initial_goal),
            version=1,
            updated_at_ms=now_ms,
        )
        self._latest_frame: FrameSnapshot | None = None
        self._last_frame_change_monotonic: float = time.monotonic()

    @property
    def current_goal(self) -> str:
        return self._goal.text

    def get_goal_snapshot(self) -> GoalSnapshot:
        return self._goal

    def replace_goal(self, new_goal: str) -> GoalSnapshot:
        """Atomically swap CURRENT_GOAL with a capped string."""
        capped = cap_goal(new_goal)
        prev = self._goal
        snap = GoalSnapshot(
            text=capped,
            version=prev.version + 1,
            updated_at_ms=int(time.time() * 1000),
        )
        self._goal = snap
        return snap

    def record_frame(self, timestamp_ms: int, webp_bytes: bytes) -> FrameSnapshot:
        """Update the latest frame reference for Cortex keyframe sampling."""
        now_mono = time.monotonic()
        digest = hashlib.blake2b(webp_bytes, digest_size=8).hexdigest()
        prev = self._latest_frame
        if prev is None or prev.digest != digest:
            self._last_frame_change_monotonic = now_mono
        snap = FrameSnapshot(
            timestamp_ms=timestamp_ms,
            webp_bytes=webp_bytes,
            digest=digest,
            received_at_monotonic=now_mono,
        )
        self._latest_frame = snap
        return snap

    def get_latest_frame(self) -> FrameSnapshot | None:
        return self._latest_frame

    def seconds_since_last_visual_change(self) -> float:
        return time.monotonic() - self._last_frame_change_monotonic
