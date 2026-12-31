"""Configuration for Reflex + Cortex v2 control server."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from typing import Literal

ReflexBackendName = Literal["mock", "gemini_helium", "flashcua_gemma4"]
ThinkingLevel = Literal["minimal", "medium", "high"]

MAX_GOAL_CHARS = 5999
REFLEX_WIDTH = 360
REFLEX_HEIGHT = 800


@dataclass(slots=True)
class ServerConfig:
    host: str = field(default_factory=lambda: os.getenv("HOST", "0.0.0.0"))
    port: int = field(default_factory=lambda: int(os.getenv("PORT", "8080")))

    # Swappable reflex backend
    reflex_backend: ReflexBackendName = field(
        default_factory=lambda: os.getenv("REFLEX_BACKEND", "mock").strip().lower()  # type: ignore[return-value]
    )

    # Direct phone -> gemini-4-live (v1beta) ephemeral token config
    gemini_api_key: str = field(default_factory=lambda: os.getenv("GEMINI_API_KEY", ""))
    live_model: str = field(default_factory=lambda: os.getenv("GEMINI_LIVE_MODEL", "gemini-4-live"))
    live_api_version: str = field(default_factory=lambda: os.getenv("GEMINI_LIVE_API_VERSION", "v1beta"))
    token_ttl_seconds: int = field(default_factory=lambda: int(os.getenv("LIVE_TOKEN_TTL_SECONDS", "1800")))
    token_new_session_window_seconds: int = field(
        default_factory=lambda: int(os.getenv("LIVE_TOKEN_NEW_SESSION_SECONDS", "60"))
    )
    allow_mock_token: bool = field(
        default_factory=lambda: os.getenv("ALLOW_MOCK_TOKEN", "0") == "1"
    )

    # Gemini Helium (cloud reflex fallback + async cortex planner)
    helium_model: str = field(default_factory=lambda: os.getenv("GEMINI_HELIUM_MODEL", "gemini-helium"))
    helium_location: str = field(default_factory=lambda: os.getenv("GEMINI_HELIUM_LOCATION", "global"))
    cortex_thinking_level: ThinkingLevel = field(
        default_factory=lambda: os.getenv("CORTEX_THINKING_LEVEL", "medium").strip().lower()  # type: ignore[return-value]
    )
    cortex_enabled: bool = field(default_factory=lambda: os.getenv("CORTEX_ENABLED", "1") == "1")
    cortex_interval_seconds: float = field(
        default_factory=lambda: float(os.getenv("CORTEX_INTERVAL_SECONDS", "1.75"))
    )
    cortex_stall_seconds: float = field(
        default_factory=lambda: float(os.getenv("CORTEX_STALL_SECONDS", "2.0"))
    )

    # Local/nearby GPU worker for flashcua_gemma4 (vLLM or FlashCUA OpenAI-compatible API)
    flashcua_base_url: str = field(
        default_factory=lambda: os.getenv("FLASHCUA_BASE_URL", "http://127.0.0.1:8000/v1")
    )
    flashcua_api_key: str = field(default_factory=lambda: os.getenv("FLASHCUA_API_KEY", "local"))
    flashcua_model: str = field(
        default_factory=lambda: os.getenv("FLASHCUA_MODEL", "google/gemma-4-26b-a4b-it")
    )
    flashcua_timeout_seconds: float = field(
        default_factory=lambda: float(os.getenv("FLASHCUA_TIMEOUT_SECONDS", "1.5"))
    )
    flashcua_speculative_decoding: bool = field(
        default_factory=lambda: os.getenv("FLASHCUA_SPECULATIVE_DECODING", "1") == "1"
    )
    flashcua_max_tokens: int = field(default_factory=lambda: int(os.getenv("FLASHCUA_MAX_TOKENS", "32")))

    # Initial goal string pinned in shared memory
    initial_goal: str = field(
        default_factory=lambda: os.getenv(
            "INITIAL_GOAL",
            "Wait for the user's spoken instruction and tap the most relevant UI control when requested.",
        )
    )

    def validate(self) -> None:
        if self.reflex_backend not in ("mock", "gemini_helium", "flashcua_gemma4"):
            raise ValueError(
                f"Invalid REFLEX_BACKEND={self.reflex_backend!r}. "
                "Expected one of: mock, gemini_helium, flashcua_gemma4."
            )
        if self.cortex_thinking_level not in ("medium", "high"):
            raise ValueError(
                f"Invalid CORTEX_THINKING_LEVEL={self.cortex_thinking_level!r}. "
                "Expected 'medium' or 'high'."
            )
        if self.cortex_interval_seconds < 0.5:
            raise ValueError("CORTEX_INTERVAL_SECONDS must be >= 0.5 seconds.")
