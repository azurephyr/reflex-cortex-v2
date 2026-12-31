"""Local/nearby GPU Reflex backend for Gemma 4 26B A4B or Gemma 4 12B Unified."""

from __future__ import annotations

import base64
import logging
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    import httpx

from backends.base import REFLEX_SYSTEM_PROMPT, ReflexBackend, build_reflex_user_prompt
from config import ServerConfig
from protocol import WAIT_TOKEN, sanitize_ril_token

logger = logging.getLogger("reflex_cortex.backend.flashcua_gemma4")


class FlashCUAGemma4Backend(ReflexBackend):
    """Forwards latest 360x800 WebP frame + CURRENT_GOAL to vLLM / FlashCUA.

    Targets ~120–220 ms over LAN/low-ping GPU using speculative decoding and
    strict stop token `»`.
    """

    name = "flashcua_gemma4"

    def __init__(self, config: ServerConfig) -> None:
        self._config = config
        self._http: httpx.AsyncClient | None = None

    async def startup(self) -> None:
        import httpx

        self._http = httpx.AsyncClient(
            base_url=self._config.flashcua_base_url.rstrip("/"),
            timeout=httpx.Timeout(self._config.flashcua_timeout_seconds, connect=0.5),
            headers={
                "Authorization": f"Bearer {self._config.flashcua_api_key}",
                "Content-Type": "application/json",
            },
            limits=httpx.Limits(max_connections=8, max_keepalive_connections=4),
        )
        logger.info(
            "Initialized flashcua_gemma4 backend (url=%s, model=%s, speculative=%s)",
            self._config.flashcua_base_url,
            self._config.flashcua_model,
            self._config.flashcua_speculative_decoding,
        )

    async def shutdown(self) -> None:
        if self._http is not None:
            await self._http.aclose()
            self._http = None

    def _build_payload(self, webp_bytes: bytes, current_goal: str) -> dict[str, Any]:
        b64_webp = base64.b64encode(webp_bytes).decode("ascii")
        payload: dict[str, Any] = {
            "model": self._config.flashcua_model,
            "temperature": 0.0,
            "max_tokens": self._config.flashcua_max_tokens,
            "stop": ["»"],
            "include_stop_str_in_output": True,
            "messages": [
                {"role": "system", "content": REFLEX_SYSTEM_PROMPT},
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": build_reflex_user_prompt(current_goal)},
                        {
                            "type": "image_url",
                            "image_url": {"url": f"data:image/webp;base64,{b64_webp}"},
                        },
                    ],
                },
            ],
        }
        if self._config.flashcua_speculative_decoding:
            # vLLM / FlashCUA accepts speculative decoding flags at request level when supported.
            payload["extra_body"] = {"use_speculative_decoding": True}
        return payload

    async def predict(self, webp_bytes: bytes, current_goal: str) -> str:
        if self._http is None:
            return WAIT_TOKEN
        payload = self._build_payload(webp_bytes, current_goal)
        try:
            resp = await self._http.post("/chat/completions", json=payload)
            resp.raise_for_status()
            data = resp.json()
            content = data["choices"][0]["message"]["content"]
            if isinstance(content, list):
                content = "".join(
                    part.get("text", "") for part in content if isinstance(part, dict)
                )
            return sanitize_ril_token(str(content))
        except Exception:
            logger.exception("flashcua_gemma4 request failed; returning «wait»")
            return WAIT_TOKEN
