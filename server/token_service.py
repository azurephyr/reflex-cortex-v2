"""Mints short-lived ephemeral tokens for direct phone -> gemini-4-live (v1beta)."""

from __future__ import annotations

import asyncio
import datetime as dt
import logging
import secrets
import time
from dataclasses import dataclass

from config import ServerConfig

logger = logging.getLogger("reflex_cortex.token")


@dataclass(slots=True, frozen=True)
class EphemeralTokenResult:
    token: str
    model: str
    api_version: str
    ws_url: str
    thinking_level: str
    automatic_activity_detection: bool
    expires_at_ms: int
    refresh_after_ms: int
    is_mock: bool


class EphemeralTokenService:
    """Issues short-lived Gemini Live auth tokens so audio bypasses the Python server."""

    def __init__(self, config: ServerConfig) -> None:
        self._config = config
        self._client = None

    def _get_client(self):
        if self._client is None:
            from google import genai  # Lazy import so mock mode works with minimal deps

            self._client = genai.Client(
                api_key=self._config.gemini_api_key,
                http_options={"api_version": self._config.live_api_version},
            )
        return self._client

    def _build_ws_url(self) -> str:
        return (
            "wss://generativelanguage.googleapis.com/ws/"
            "google.ai.generativelanguage."
            f"{self._config.live_api_version}.GenerativeService.BidiGenerateContentConstrained"
        )

    async def mint(self) -> EphemeralTokenResult:
        now = dt.datetime.now(tz=dt.timezone.utc)
        expires_at = now + dt.timedelta(seconds=self._config.token_ttl_seconds)
        new_session_at = now + dt.timedelta(seconds=self._config.token_new_session_window_seconds)
        expires_at_ms = int(expires_at.timestamp() * 1000)
        # Refresh at 80% of TTL (or at least 30s before expiry)
        refresh_in_s = max(30, int(self._config.token_ttl_seconds * 0.8))
        refresh_after_ms = int(time.time() * 1000) + refresh_in_s * 1000

        if not self._config.gemini_api_key:
            if self._config.reflex_backend == "mock" or self._config.allow_mock_token:
                token_value = f"mock-ephemeral-{secrets.token_urlsafe(24)}"
                logger.warning("GEMINI_API_KEY not set; issuing mock ephemeral token for transport testing.")
                return EphemeralTokenResult(
                    token=token_value,
                    model=f"models/{self._config.live_model}",
                    api_version=self._config.live_api_version,
                    ws_url=self._build_ws_url(),
                    thinking_level="MINIMAL",
                    automatic_activity_detection=False,
                    expires_at_ms=expires_at_ms,
                    refresh_after_ms=refresh_after_ms,
                    is_mock=True,
                )
            raise RuntimeError(
                "GEMINI_API_KEY is required to mint ephemeral tokens for gemini-4-live. "
                "Set GEMINI_API_KEY or run with --backend mock (or ALLOW_MOCK_TOKEN=1)."
            )

        def _create_sync() -> str:
            from google.genai import types

            client = self._get_client()
            created = client.auth_tokens.create(
                config=types.CreateAuthTokenConfig(
                    uses=1,
                    expire_time=expires_at.isoformat(),
                    new_session_expire_time=new_session_at.isoformat(),
                    live_connect_constraints=types.LiveConnectConstraints(
                        model=f"models/{self._config.live_model}",
                        config=types.LiveConnectConfig(
                            response_modalities=[types.Modality.AUDIO],
                            thinking_config=types.ThinkingConfig(thinking_level="MINIMAL"),
                            realtime_input_config=types.RealtimeInputConfig(
                                automatic_activity_detection=types.AutomaticActivityDetection(
                                    disabled=True
                                )
                            ),
                        ),
                    ),
                )
            )
            return created.name

        token_name = await asyncio.to_thread(_create_sync)
        return EphemeralTokenResult(
            token=token_name,
            model=f"models/{self._config.live_model}",
            api_version=self._config.live_api_version,
            ws_url=self._build_ws_url(),
            thinking_level="MINIMAL",
            automatic_activity_detection=False,
            expires_at_ms=expires_at_ms,
            refresh_after_ms=refresh_after_ms,
            is_mock=False,
        )
