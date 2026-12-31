"""Pure-Python Termux server for Reflex + Cortex v2 (zero pydantic / Rust deps).

Runs identically to main.py using only pure-Python packages:
  starlette, uvicorn, websockets, httpx

Endpoints:
  - GET  /health
  - POST /token      (mints short-lived gemini-4-live v1beta ephemeral token via REST)
  - GET  /goal
  - POST /goal
  - WS   /ws/reflex  ([8-byte BE ts_ms][WebP 360x800] -> [8-byte BE echoed_ts_ms][RIL])
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import datetime as dt
import json
import logging
import os
import secrets
import time
from contextlib import asynccontextmanager

import httpx
import uvicorn
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect

from backends.base import REFLEX_SYSTEM_PROMPT, build_reflex_user_prompt
from config import MAX_GOAL_CHARS, ServerConfig
from cortex import CORTEX_SYSTEM_PROMPT
from goal_store import SharedState
from protocol import WAIT_TOKEN, pack_ril_response, sanitize_ril_token, unpack_frame

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("reflex_cortex.termux")

GEMINI_API_BASE = "https://generativelanguage.googleapis.com"


class _LatestFrameSlot:
    """Single-slot mailbox that drops stale queued frames automatically."""

    def __init__(self) -> None:
        self._frame: tuple[int, bytes] | None = None
        self._event = asyncio.Event()
        self.dropped_frames = 0

    def put(self, timestamp_ms: int, webp_bytes: bytes) -> None:
        if self._frame is not None:
            self.dropped_frames += 1
        self._frame = (timestamp_ms, webp_bytes)
        self._event.set()

    async def take(self) -> tuple[int, bytes]:
        await self._event.wait()
        self._event.clear()
        frame = self._frame
        self._frame = None
        assert frame is not None
        return frame

    def clear(self) -> None:
        self._frame = None
        self._event.clear()


def _extract_gemini_text(data: dict) -> str:
    candidates = data.get("candidates") or []
    if not candidates:
        return ""
    content = candidates[0].get("content") or {}
    parts = content.get("parts") or []
    return "".join(p.get("text", "") for p in parts if isinstance(p, dict)).strip()


async def _mint_token_rest(cfg: ServerConfig, http: httpx.AsyncClient) -> dict:
    now = dt.datetime.now(tz=dt.timezone.utc)
    expires_at = now + dt.timedelta(seconds=cfg.token_ttl_seconds)
    new_session_at = now + dt.timedelta(seconds=cfg.token_new_session_window_seconds)
    expires_at_ms = int(expires_at.timestamp() * 1000)
    refresh_in_s = max(30, int(cfg.token_ttl_seconds * 0.8))
    refresh_after_ms = int(time.time() * 1000) + refresh_in_s * 1000
    ws_url = (
        "wss://generativelanguage.googleapis.com/ws/"
        f"google.ai.generativelanguage.{cfg.live_api_version}.GenerativeService.BidiGenerateContentConstrained"
    )

    if not cfg.gemini_api_key:
        if cfg.reflex_backend == "mock" or cfg.allow_mock_token:
            return {
                "token": f"mock-ephemeral-{secrets.token_urlsafe(24)}",
                "model": f"models/{cfg.live_model}",
                "api_version": cfg.live_api_version,
                "ws_url": ws_url,
                "thinking_level": "MINIMAL",
                "automatic_activity_detection": False,
                "expires_at_ms": expires_at_ms,
                "refresh_after_ms": refresh_after_ms,
                "is_mock": True,
            }
        raise RuntimeError("GEMINI_API_KEY is required for non-mock /token requests.")

    url = f"{GEMINI_API_BASE}/{cfg.live_api_version}/authTokens"
    body = {
        "uses": 1,
        "expireTime": expires_at.isoformat(),
        "newSessionExpireTime": new_session_at.isoformat(),
        "bidiGenerateContentSetup": {
            "model": f"models/{cfg.live_model}",
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "thinkingConfig": {"thinkingLevel": "MINIMAL"},
            },
            "realtimeInputConfig": {
                "automaticActivityDetection": {"disabled": True}
            },
        },
    }
    resp = await http.post(
        url,
        headers={"x-goog-api-key": cfg.gemini_api_key, "Content-Type": "application/json"},
        json=body,
        timeout=10.0,
    )
    resp.raise_for_status()
    data = resp.json()
    return {
        "token": data["name"],
        "model": f"models/{cfg.live_model}",
        "api_version": cfg.live_api_version,
        "ws_url": ws_url,
        "thinking_level": "MINIMAL",
        "automatic_activity_detection": False,
        "expires_at_ms": expires_at_ms,
        "refresh_after_ms": refresh_after_ms,
        "is_mock": False,
    }


async def _predict_reflex_rest(
    cfg: ServerConfig,
    http: httpx.AsyncClient,
    webp_bytes: bytes,
    current_goal: str,
) -> str:
    if cfg.reflex_backend == "mock":
        return "«tap!180,400»"

    b64_webp = base64.b64encode(webp_bytes).decode("ascii")

    if cfg.reflex_backend == "flashcua_gemma4":
        url = f"{cfg.flashcua_base_url.rstrip('/')}/chat/completions"
        payload = {
            "model": cfg.flashcua_model,
            "temperature": 0.0,
            "max_tokens": cfg.flashcua_max_tokens,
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
        try:
            resp = await http.post(
                url,
                headers={"Authorization": f"Bearer {cfg.flashcua_api_key}"},
                json=payload,
                timeout=cfg.flashcua_timeout_seconds,
            )
            resp.raise_for_status()
            content = resp.json()["choices"][0]["message"]["content"]
            return sanitize_ril_token(str(content))
        except Exception:
            logger.exception("flashcua_gemma4 call failed; returning «wait»")
            return WAIT_TOKEN

    # gemini_helium REST fallback (thinking_level="minimal", location="global")
    if not cfg.gemini_api_key:
        return WAIT_TOKEN
    url = f"{GEMINI_API_BASE}/v1beta/models/{cfg.helium_model}:generateContent"
    payload = {
        "systemInstruction": {"parts": [{"text": REFLEX_SYSTEM_PROMPT}]},
        "contents": [
            {
                "role": "user",
                "parts": [
                    {"inlineData": {"mimeType": "image/webp", "data": b64_webp}},
                    {"text": build_reflex_user_prompt(current_goal)},
                ],
            }
        ],
        "generationConfig": {
            "temperature": 0.0,
            "maxOutputTokens": 24,
            "stopSequences": ["»"],
            "thinkingConfig": {"thinkingLevel": "minimal"},
        },
    }
    try:
        resp = await http.post(
            url,
            headers={
                "x-goog-api-key": cfg.gemini_api_key,
                "x-goog-request-location": cfg.helium_location,
            },
            json=payload,
            timeout=5.0,
        )
        if resp.status_code == 429:
            retry_hdr = resp.headers.get("retry-after", "")
            logger.warning("gemini_helium rate-limited (HTTP 429); backing off (Retry-After=%r)", retry_hdr)
            return WAIT_TOKEN
        resp.raise_for_status()
        return sanitize_ril_token(_extract_gemini_text(resp.json()))
    except httpx.HTTPStatusError as exc:
        logger.warning("gemini_helium HTTP %d: %s", exc.response.status_code, exc.response.text[:160])
        return WAIT_TOKEN
    except Exception as exc:
        logger.warning("gemini_helium REST call failed (%s); returning «wait»", exc)
        return WAIT_TOKEN


async def _cortex_loop(
    cfg: ServerConfig,
    http: httpx.AsyncClient,
    state: SharedState,
    stop_event: asyncio.Event,
) -> None:
    if not cfg.cortex_enabled or not cfg.gemini_api_key or cfg.reflex_backend == "mock":
        return

    last_digest: str | None = None
    last_mono = 0.0
    url = f"{GEMINI_API_BASE}/v1beta/models/{cfg.helium_model}:generateContent"

    while not stop_event.is_set():
        try:
            await asyncio.wait_for(stop_event.wait(), timeout=cfg.cortex_interval_seconds)
            break
        except asyncio.TimeoutError:
            pass

        frame = state.get_latest_frame()
        if frame is None:
            continue

        now_mono = time.monotonic()
        is_stalled = state.seconds_since_last_visual_change() >= cfg.cortex_stall_seconds
        if frame.digest == last_digest and not is_stalled:
            continue
        if (now_mono - last_mono) < cfg.cortex_interval_seconds and not is_stalled:
            continue

        stall_note = (
            "NOTE: The screen appears STALLED. Suggest recovery (scroll, back, or wait).\n\n"
            if is_stalled
            else ""
        )
        b64_webp = base64.b64encode(frame.webp_bytes).decode("ascii")
        payload = {
            "systemInstruction": {"parts": [{"text": CORTEX_SYSTEM_PROMPT}]},
            "contents": [
                {
                    "role": "user",
                    "parts": [
                        {"inlineData": {"mimeType": "image/webp", "data": b64_webp}},
                        {
                            "text": (
                                f"{stall_note}PREVIOUS CURRENT_GOAL:\n{state.current_goal}\n\n"
                                "Return the updated CURRENT_GOAL:"
                            )
                        },
                    ],
                }
            ],
            "generationConfig": {
                "temperature": 0.2,
                "maxOutputTokens": 512,
                "thinkingConfig": {"thinkingLevel": cfg.cortex_thinking_level},
            },
        }
        try:
            resp = await http.post(
                url,
                headers={
                    "x-goog-api-key": cfg.gemini_api_key,
                    "x-goog-request-location": cfg.helium_location,
                },
                json=payload,
                timeout=10.0,
            )
            resp.raise_for_status()
            updated = _extract_gemini_text(resp.json())
            last_digest = frame.digest
            last_mono = time.monotonic()
            if updated:
                state.replace_goal(updated)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Async Cortex REST step failed; keeping existing CURRENT_GOAL.")


def create_termux_app(cfg: ServerConfig) -> Starlette:
    cfg.validate()
    state = SharedState(initial_goal=cfg.initial_goal)
    stop_event = asyncio.Event()
    holder: dict = {}

    @asynccontextmanager
    async def lifespan(_app: Starlette):
        http = httpx.AsyncClient(
            limits=httpx.Limits(max_connections=12, max_keepalive_connections=6)
        )
        holder["http"] = http
        cortex_task = asyncio.create_task(_cortex_loop(cfg, http, state, stop_event))
        logger.info("Reflex + Cortex v2 (Termux pure-Python) ready (backend=%s)", cfg.reflex_backend)
        try:
            yield
        finally:
            stop_event.set()
            cortex_task.cancel()
            try:
                await cortex_task
            except asyncio.CancelledError:
                pass
            await http.aclose()

    async def health(_req: Request) -> JSONResponse:
        snap = state.get_goal_snapshot()
        return JSONResponse(
            {
                "status": "ok",
                "mode": "termux-pure-python",
                "backend": cfg.reflex_backend,
                "live_model": cfg.live_model,
                "live_api_version": cfg.live_api_version,
                "helium_model": cfg.helium_model,
                "helium_location": cfg.helium_location,
                "cortex_thinking_level": cfg.cortex_thinking_level,
                "goal_version": snap.version,
                "goal_length": len(snap.text),
                "server_time_ms": int(time.time() * 1000),
            }
        )

    async def mint_token(_req: Request) -> JSONResponse:
        try:
            return JSONResponse(await _mint_token_rest(cfg, holder["http"]))
        except Exception as exc:
            logger.exception("Token mint failed")
            return JSONResponse({"detail": str(exc)}, status_code=500)

    async def get_goal(_req: Request) -> JSONResponse:
        snap = state.get_goal_snapshot()
        return JSONResponse(
            {"goal": snap.text, "version": snap.version, "updated_at_ms": snap.updated_at_ms}
        )

    async def set_goal(req: Request) -> JSONResponse:
        body = await req.json()
        goal = body.get("goal", "")
        if not isinstance(goal, str) or not goal.strip():
            return JSONResponse({"detail": "goal must be a non-empty string"}, status_code=422)
        if len(goal) > MAX_GOAL_CHARS:
            return JSONResponse({"detail": f"goal exceeds {MAX_GOAL_CHARS} chars"}, status_code=422)
        snap = state.replace_goal(goal)
        return JSONResponse(
            {"goal": snap.text, "version": snap.version, "updated_at_ms": snap.updated_at_ms}
        )

    async def ws_reflex(websocket: WebSocket) -> None:
        await websocket.accept()
        slot = _LatestFrameSlot()
        stop_worker = asyncio.Event()

        min_interval = float(
            os.getenv(
                "REFLEX_MIN_INTERVAL_SECONDS",
                "1.5" if cfg.reflex_backend == "gemini_helium" else "0.0",
            )
        )

        async def _eval_loop() -> None:
            last_call_mono = 0.0
            while not stop_worker.is_set():
                try:
                    ts_ms, webp_bytes = await slot.take()
                except asyncio.CancelledError:
                    break
                if min_interval > 0.0:
                    wait_s = min_interval - (time.monotonic() - last_call_mono)
                    if wait_s > 0.0:
                        await asyncio.sleep(wait_s)
                last_call_mono = time.monotonic()
                token = await _predict_reflex_rest(
                    cfg, holder["http"], webp_bytes, state.current_goal
                )
                await websocket.send_bytes(pack_ril_response(ts_ms, token))

        worker = asyncio.create_task(_eval_loop())
        try:
            while True:
                msg = await websocket.receive()
                if msg.get("type") == "websocket.disconnect":
                    break
                raw_bytes = msg.get("bytes")
                if raw_bytes is not None:
                    try:
                        frame = unpack_frame(raw_bytes)
                    except ValueError:
                        continue
                    state.record_frame(frame.timestamp_ms, frame.webp_bytes)
                    slot.put(frame.timestamp_ms, frame.webp_bytes)
                    continue
                raw_text = msg.get("text")
                if raw_text is not None:
                    try:
                        cmd = json.loads(raw_text)
                    except json.JSONDecodeError:
                        continue
                    if cmd.get("type") == "goal" and isinstance(cmd.get("goal"), str):
                        snap = state.replace_goal(cmd["goal"])
                        await websocket.send_json(
                            {"type": "goal_ack", "version": snap.version, "length": len(snap.text)}
                        )
                    elif cmd.get("type") == "clear":
                        slot.clear()
                        await websocket.send_json(
                            {"type": "cleared", "dropped_frames": slot.dropped_frames}
                        )
                    elif cmd.get("type") == "ping":
                        await websocket.send_json(
                            {"type": "pong", "ts_ms": cmd.get("ts_ms"), "backend": cfg.reflex_backend}
                        )
        except WebSocketDisconnect:
            pass
        finally:
            stop_worker.set()
            worker.cancel()
            try:
                await worker
            except asyncio.CancelledError:
                pass

    return Starlette(
        lifespan=lifespan,
        routes=[
            Route("/health", health, methods=["GET"]),
            Route("/token", mint_token, methods=["POST"]),
            Route("/goal", get_goal, methods=["GET"]),
            Route("/goal", set_goal, methods=["POST"]),
            WebSocketRoute("/ws/reflex", ws_reflex),
        ],
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Reflex + Cortex v2 Pure-Python Termux Server")
    parser.add_argument(
        "--backend",
        choices=("mock", "gemini_helium", "flashcua_gemma4"),
        default=None,
    )
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    args = parser.parse_args()

    if args.backend:
        os.environ["REFLEX_BACKEND"] = args.backend
    if args.host:
        os.environ["HOST"] = args.host
    if args.port is not None:
        os.environ["PORT"] = str(args.port)

    cfg = ServerConfig()
    uvicorn.run(
        create_termux_app(cfg),
        host=cfg.host,
        port=cfg.port,
        ws_ping_interval=15.0,
        ws_ping_timeout=15.0,
    )
