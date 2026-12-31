"""Async Cortex background lane using gemini-helium (medium/high thinking, global).

Samples keyframes every 1.5–2 seconds (or when consecutive frames stall) and
atomically swaps CURRENT_GOAL in SharedState without blocking /ws/reflex.
"""

from __future__ import annotations

import asyncio
import logging
import time

from config import MAX_GOAL_CHARS, ServerConfig
from goal_store import SharedState

logger = logging.getLogger("reflex_cortex.cortex")

CORTEX_SYSTEM_PROMPT = f"""You are the asynchronous Cortex planner for an Android GUI assistant.
You inspect periodic 360x800 screenshots and maintain a concise, actionable CURRENT_GOAL
instruction for a fast-tap Reflex engine that sees every frame.

Rules:
- Keep output strictly under {MAX_GOAL_CHARS} characters.
- Describe the exact immediate sub-goal, visible target labels, and when to stop or wait.
- If the screen stalled or a previous tap did not advance the UI, update the instruction with a recovery action (e.g., scroll, back, or wait).
- Output plain text only (no markdown fences)."""


class AsyncCortexLane:
    """Non-blocking background asyncio.Task updating SharedState.current_goal."""

    def __init__(self, config: ServerConfig, shared_state: SharedState) -> None:
        self._config = config
        self._state = shared_state
        self._client = None
        self._task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()
        self._last_sampled_digest: str | None = None
        self._last_sample_monotonic: float = 0.0

    def start(self) -> None:
        if not self._config.cortex_enabled:
            logger.info("Async Cortex lane disabled (CORTEX_ENABLED=0).")
            return
        if self._config.reflex_backend == "mock" and not self._config.gemini_api_key:
            logger.info("Async Cortex lane idle in mock mode (no GEMINI_API_KEY configured).")
            return
        if not self._config.gemini_api_key:
            logger.warning("Async Cortex lane requires GEMINI_API_KEY; skipping background planner.")
            return

        from google import genai

        self._client = genai.Client(
            api_key=self._config.gemini_api_key,
            http_options={"api_version": "v1beta"},
        )
        self._stop_event.clear()
        self._task = asyncio.create_task(self._run_loop(), name="async-cortex-lane")
        logger.info(
            "Started Async Cortex lane (model=%s, thinking_level=%s, location=%s, interval=%.2fs)",
            self._config.helium_model,
            self._config.cortex_thinking_level,
            self._config.helium_location,
            self._config.cortex_interval_seconds,
        )

    async def stop(self) -> None:
        self._stop_event.set()
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None
            logger.info("Stopped Async Cortex lane.")

    def _plan_sync(self, webp_bytes: bytes, previous_goal: str, stalled: bool) -> str:
        from google.genai import types

        assert self._client is not None
        stall_note = (
            "NOTE: The screen appears STALLED (no visual change for several seconds). "
            "Diagnose whether the previous action missed, needs scrolling, or should go back.\n\n"
            if stalled
            else ""
        )
        prompt = (
            f"{stall_note}"
            f"PREVIOUS CURRENT_GOAL:\n{previous_goal}\n\n"
            "Return the updated CURRENT_GOAL for the fast-tap Reflex worker:"
        )
        response = self._client.models.generate_content(
            model=self._config.helium_model,
            contents=[
                types.Part.from_bytes(data=webp_bytes, mime_type="image/webp"),
                types.Part.from_text(text=prompt),
            ],
            config=types.GenerateContentConfig(
                system_instruction=CORTEX_SYSTEM_PROMPT,
                temperature=0.2,
                max_output_tokens=512,
                thinking_config=types.ThinkingConfig(
                    thinking_level=self._config.cortex_thinking_level
                ),
                http_options=types.HttpOptions(
                    headers={"x-goog-request-location": self._config.helium_location}
                ),
            ),
        )
        return (response.text or "").strip()

    async def _run_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                await asyncio.wait_for(
                    self._stop_event.wait(),
                    timeout=self._config.cortex_interval_seconds,
                )
                break
            except asyncio.TimeoutError:
                pass

            frame = self._state.get_latest_frame()
            if frame is None:
                continue

            now_mono = time.monotonic()
            stall_age = self._state.seconds_since_last_visual_change()
            is_stalled = stall_age >= self._config.cortex_stall_seconds
            frame_changed = frame.digest != self._last_sampled_digest
            interval_elapsed = (now_mono - self._last_sample_monotonic) >= self._config.cortex_interval_seconds

            if not frame_changed and not is_stalled:
                continue
            if not interval_elapsed and not is_stalled:
                continue

            prev_goal = self._state.current_goal
            try:
                updated = await asyncio.to_thread(
                    self._plan_sync,
                    frame.webp_bytes,
                    prev_goal,
                    is_stalled,
                )
                self._last_sampled_digest = frame.digest
                self._last_sample_monotonic = time.monotonic()
                if updated:
                    snap = self._state.replace_goal(updated)
                    logger.debug(
                        "Cortex atomically updated CURRENT_GOAL v%d (%d chars, stalled=%s)",
                        snap.version,
                        len(snap.text),
                        is_stalled,
                    )
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Async Cortex planning step failed; keeping existing CURRENT_GOAL.")
