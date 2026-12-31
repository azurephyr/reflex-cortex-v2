"""Backend factory for swappable Reflex engines."""

from __future__ import annotations

from backends.base import ReflexBackend
from backends.flashcua_gemma4_backend import FlashCUAGemma4Backend
from backends.gemini_helium_backend import GeminiHeliumReflexBackend
from backends.mock_backend import MockReflexBackend
from config import ServerConfig


def create_reflex_backend(config: ServerConfig) -> ReflexBackend:
    if config.reflex_backend == "mock":
        return MockReflexBackend()
    if config.reflex_backend == "gemini_helium":
        return GeminiHeliumReflexBackend(config)
    if config.reflex_backend == "flashcua_gemma4":
        return FlashCUAGemma4Backend(config)
    raise ValueError(f"Unsupported reflex backend: {config.reflex_backend!r}")


__all__ = [
    "ReflexBackend",
    "MockReflexBackend",
    "GeminiHeliumReflexBackend",
    "FlashCUAGemma4Backend",
    "create_reflex_backend",
]
