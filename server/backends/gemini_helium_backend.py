"""Cloud fallback Reflex backend using gemini-helium (minimal thinking, global)."""

from __future__ import annotations

import asyncio
import logging

from backends.base import REFLEX_SYSTEM_PROMPT, ReflexBackend, build_reflex_user_prompt
from config import ServerConfig
from protocol import WAIT_TOKEN, sanitize_ril_token

logger = logging.getLogger("reflex_cortex.backend.gemini_helium")


class GeminiHeliumReflexBackend(ReflexBackend):
    name = "gemini_helium"

    def __init__(self, config: ServerConfig) -> None:
        self._config = config
        self._client = None

    async def startup(self) -> None:
        if not self._config.gemini_api_key:
            logger.warning(
                "GEMINI_API_KEY is empty; gemini_helium backend will return «wait» until configured."
            )
            return
        from google import genai

        self._client = genai.Client(
            api_key=self._config.gemini_api_key,
            http_options={"api_version": "v1beta"},
        )
        logger.info(
            "Initialized gemini_helium backend (model=%s, location=%s, thinking_level=minimal)",
            self._config.helium_model,
            self._config.helium_location,
        )

    def _predict_sync(self, webp_bytes: bytes, current_goal: str) -> str:
        from google.genai import types

        assert self._client is not None
        response = self._client.models.generate_content(
            model=self._config.helium_model,
            contents=[
                types.Part.from_bytes(data=webp_bytes, mime_type="image/webp"),
                types.Part.from_text(text=build_reflex_user_prompt(current_goal)),
            ],
            config=types.GenerateContentConfig(
                system_instruction=REFLEX_SYSTEM_PROMPT,
                temperature=0.0,
                max_output_tokens=24,
                stop_sequences=["»"],
                thinking_config=types.ThinkingConfig(thinking_level="minimal"),
                http_options=types.HttpOptions(
                    headers={"x-goog-request-location": self._config.helium_location}
                ),
            ),
        )
        return sanitize_ril_token(response.text or "")

    async def predict(self, webp_bytes: bytes, current_goal: str) -> str:
        if self._client is None:
            return WAIT_TOKEN
        try:
            return await asyncio.to_thread(self._predict_sync, webp_bytes, current_goal)
        except Exception:
            logger.exception("gemini_helium reflex call failed; returning «wait»")
            return WAIT_TOKEN
