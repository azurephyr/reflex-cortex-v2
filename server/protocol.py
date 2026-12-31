"""Binary WebSocket frame contract and compact RIL token validation."""

from __future__ import annotations

import re
import struct
from dataclasses import dataclass

from config import REFLEX_HEIGHT, REFLEX_WIDTH

HEADER_STRUCT = struct.Struct(">Q")  # 8-byte big-endian unsigned monotonic timestamp (ms)
HEADER_SIZE = HEADER_STRUCT.size

# Compact RIL token grammar emitted on /ws/reflex:
#   «tap!x,y»
#   «swipe!x1,y1,x2,y2,ms»
#   «back»
#   «home»
#   «wait»
_TAP_RE = re.compile(r"«tap!(-?\d+),(-?\d+)»")
_SWIPE_RE = re.compile(r"«swipe!(-?\d+),(-?\d+),(-?\d+),(-?\d+),(\d+)»")
_SIMPLE_RE = re.compile(r"«(back|home|wait)»")

WAIT_TOKEN = "«wait»"


@dataclass(slots=True, frozen=True)
class IncomingFrame:
    timestamp_ms: int
    webp_bytes: bytes


def unpack_frame(payload: bytes) -> IncomingFrame:
    """Decode [8-byte big-endian uint64 ts_ms][WebP bytes]."""
    if len(payload) <= HEADER_SIZE:
        raise ValueError(f"Frame payload too short: {len(payload)} bytes (expected > {HEADER_SIZE})")
    (timestamp_ms,) = HEADER_STRUCT.unpack_from(payload, 0)
    return IncomingFrame(timestamp_ms=timestamp_ms, webp_bytes=payload[HEADER_SIZE:])


def pack_ril_response(timestamp_ms: int, token: str) -> bytes:
    """Encode [8-byte big-endian uint64 echoed_ts_ms][UTF-8 compact RIL token]."""
    normalized = sanitize_ril_token(token)
    return HEADER_STRUCT.pack(timestamp_ms & 0xFFFFFFFFFFFFFFFF) + normalized.encode("utf-8")


def _clamp(value: int, low: int, high: int) -> int:
    return max(low, min(high, value))


def sanitize_ril_token(raw: str) -> str:
    """Extract and clamp a single valid compact RIL token; fallback to «wait»."""
    if not raw:
        return WAIT_TOKEN

    text = raw.strip()
    # If the model stopped right before the closing guillemet, append it.
    if text.startswith("«") and not text.endswith("»") and "»" not in text:
        text = text + "»"

    if m := _TAP_RE.search(text):
        x = _clamp(int(m.group(1)), 0, REFLEX_WIDTH - 1)
        y = _clamp(int(m.group(2)), 0, REFLEX_HEIGHT - 1)
        return f"«tap!{x},{y}»"

    if m := _SWIPE_RE.search(text):
        x1 = _clamp(int(m.group(1)), 0, REFLEX_WIDTH - 1)
        y1 = _clamp(int(m.group(2)), 0, REFLEX_HEIGHT - 1)
        x2 = _clamp(int(m.group(3)), 0, REFLEX_WIDTH - 1)
        y2 = _clamp(int(m.group(4)), 0, REFLEX_HEIGHT - 1)
        ms = _clamp(int(m.group(5)), 50, 2000)
        return f"«swipe!{x1},{y1},{x2},{y2},{ms}»"

    if m := _SIMPLE_RE.search(text):
        return f"«{m.group(1)}»"

    return WAIT_TOKEN
