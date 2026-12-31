"""Mock backend returning a fixed tap for baseline WebSocket transport latency tests."""

from __future__ import annotations

from backends.base import ReflexBackend


class MockReflexBackend(ReflexBackend):
    name = "mock"

    async def predict(self, webp_bytes: bytes, current_goal: str) -> str:
        return "«tap!180,400»"
