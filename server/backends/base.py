"""Shared interface and prompt for pluggable fast-tap Reflex backends."""

from __future__ import annotations

from abc import ABC, abstractmethod

REFLEX_SYSTEM_PROMPT = """You are a real-time Android GUI fast-tap Reflex engine.
Input screen dimensions: 360x800 (origin 0,0 at top-left, x in 0..359, y in 0..799).
Output EXACTLY ONE compact RIL token and nothing else:
- «tap!x,y»
- «swipe!x1,y1,x2,y2,ms»
- «back»
- «home»
- «wait»
Rules:
- Emit only one token wrapped in « and ».
- Stop immediately at ».
- Prefer «wait» if the screen already reflects the goal or no action is safe.
- No prose, no markdown, no explanations."""


def build_reflex_user_prompt(current_goal: str) -> str:
    return f"CURRENT_GOAL:\n{current_goal}\n\nNext compact RIL token:"


class ReflexBackend(ABC):
    """Single contract implemented by mock, gemini_helium, and flashcua_gemma4."""

    name: str

    @abstractmethod
    async def predict(self, webp_bytes: bytes, current_goal: str) -> str:
        """Return a single compact RIL token string (e.g. '«tap!180,400»')."""

    async def startup(self) -> None:
        """Optional warm-up hook called on FastAPI lifespan startup."""

    async def shutdown(self) -> None:
        """Optional cleanup hook called on FastAPI lifespan shutdown."""
