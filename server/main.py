"""Reflex + Cortex v2 FastAPI server.

Endpoints:
  - GET  /health    : Server health, active backend, CURRENT_GOAL version
  - POST /token     : Mints short-lived gemini-4-live (v1beta) ephemeral token
  - GET  /goal      : Reads current pinned CURRENT_GOAL snapshot
  - POST /goal      : Atomically replaces CURRENT_GOAL (capped < 6,000 chars)
  - WS   /ws/reflex : Binary frame WebSocket ([8-byte BE ts_ms][WebP 360x800])
                      responding with ([8-byte BE echoed_ts_ms][UTF-8 RIL token])
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import time
from contextlib import asynccontextmanager
from dataclasses import asdict

import uvicorn
from fastapi import FastAPI, HTTPException, WebSocket, WebSocketDisconnect
from pydantic import BaseModel, Field

from backends import ReflexBackend, create_reflex_backend
from config import MAX_GOAL_CHARS, ServerConfig
from cortex import AsyncCortexLane
from goal_store import SharedState
from protocol import pack_ril_response, unpack_frame
from token_service import EphemeralTokenService

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("reflex_cortex.server")


class GoalUpdateRequest(BaseModel):
    goal: str = Field(..., min_length=1, max_length=MAX_GOAL_CHARS)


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


def create_app(config: ServerConfig | None = None) -> FastAPI:
    cfg = config or ServerConfig()
    cfg.validate()

    shared_state = SharedState(initial_goal=cfg.initial_goal)
    token_service = EphemeralTokenService(cfg)
    backend: ReflexBackend = create_reflex_backend(cfg)
    cortex = AsyncCortexLane(cfg, shared_state)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.config = cfg
        app.state.shared_state = shared_state
        app.state.token_service = token_service
        app.state.backend = backend
        app.state.cortex = cortex

        await backend.startup()
        cortex.start()
        logger.info("Reflex + Cortex v2 ready (backend=%s)", backend.name)
        try:
            yield
        finally:
            await cortex.stop()
            await backend.shutdown()
            logger.info("Reflex + Cortex v2 stopped.")

    app = FastAPI(
        title="Reflex + Cortex v2 Server",
        version="2.0.0",
        lifespan=lifespan,
    )

    @app.get("/health")
    async def health() -> dict:
        snap = shared_state.get_goal_snapshot()
        return {
            "status": "ok",
            "backend": backend.name,
            "live_model": cfg.live_model,
            "live_api_version": cfg.live_api_version,
            "helium_model": cfg.helium_model,
            "helium_location": cfg.helium_location,
            "cortex_thinking_level": cfg.cortex_thinking_level,
            "goal_version": snap.version,
            "goal_length": len(snap.text),
            "server_time_ms": int(time.time() * 1000),
        }

    @app.post("/token")
    async def mint_token() -> dict:
        try:
            result = await token_service.mint()
            return asdict(result)
        except Exception as exc:
            logger.exception("Failed to mint ephemeral token")
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/goal")
    async def get_goal() -> dict:
        snap = shared_state.get_goal_snapshot()
        return {
            "goal": snap.text,
            "version": snap.version,
            "updated_at_ms": snap.updated_at_ms,
        }

    @app.post("/goal")
    async def set_goal(body: GoalUpdateRequest) -> dict:
        snap = shared_state.replace_goal(body.goal)
        return {
            "goal": snap.text,
            "version": snap.version,
            "updated_at_ms": snap.updated_at_ms,
        }

    @app.websocket("/ws/reflex")
    async def ws_reflex(websocket: WebSocket) -> None:
        await websocket.accept()
        logger.info("Client connected to /ws/reflex (backend=%s)", backend.name)
        slot = _LatestFrameSlot()
        stop_worker = asyncio.Event()

        async def _eval_loop() -> None:
            while not stop_worker.is_set():
                try:
                    ts_ms, webp_bytes = await slot.take()
                except asyncio.CancelledError:
                    break
                goal_text = shared_state.current_goal
                token = await backend.predict(webp_bytes, goal_text)
                wire_bytes = pack_ril_response(ts_ms, token)
                await websocket.send_bytes(wire_bytes)

        worker_task = asyncio.create_task(_eval_loop(), name="reflex-eval-worker")
        try:
            while True:
                message = await websocket.receive()
                if message.get("type") == "websocket.disconnect":
                    break

                raw_bytes = message.get("bytes")
                if raw_bytes is not None:
                    try:
                        frame = unpack_frame(raw_bytes)
                    except ValueError as err:
                        logger.warning("Dropping malformed binary frame: %s", err)
                        continue
                    shared_state.record_frame(frame.timestamp_ms, frame.webp_bytes)
                    slot.put(frame.timestamp_ms, frame.webp_bytes)
                    continue

                raw_text = message.get("text")
                if raw_text is not None:
                    try:
                        cmd = json.loads(raw_text)
                    except json.JSONDecodeError:
                        continue
                    msg_type = cmd.get("type")
                    if msg_type == "goal" and isinstance(cmd.get("goal"), str):
                        snap = shared_state.replace_goal(cmd["goal"])
                        await websocket.send_json(
                            {"type": "goal_ack", "version": snap.version, "length": len(snap.text)}
                        )
                    elif msg_type == "clear":
                        slot.clear()
                        await websocket.send_json(
                            {"type": "cleared", "dropped_frames": slot.dropped_frames}
                        )
                    elif msg_type == "ping":
                        await websocket.send_json(
                            {"type": "pong", "ts_ms": cmd.get("ts_ms"), "backend": backend.name}
                        )
        except WebSocketDisconnect:
            pass
        finally:
            stop_worker.set()
            worker_task.cancel()
            try:
                await worker_task
            except asyncio.CancelledError:
                pass
            logger.info(
                "Client disconnected from /ws/reflex (dropped_stale_frames=%d)",
                slot.dropped_frames,
            )

    return app


def _parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Reflex + Cortex v2 FastAPI Server")
    parser.add_argument(
        "--backend",
        choices=("mock", "gemini_helium", "flashcua_gemma4"),
        default=None,
        help="Reflex backend (overrides REFLEX_BACKEND env var).",
    )
    parser.add_argument("--host", default=None, help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=None, help="Bind port (default: 8080)")
    return parser.parse_args()


# Default ASGI app for `uvicorn main:app`
app = create_app()


if __name__ == "__main__":
    args = _parse_args()
    if args.backend:
        os.environ["REFLEX_BACKEND"] = args.backend
    if args.host:
        os.environ["HOST"] = args.host
    if args.port is not None:
        os.environ["PORT"] = str(args.port)

    cfg = ServerConfig()
    cfg.validate()
    uvicorn.run(
        create_app(cfg),
        host=cfg.host,
        port=cfg.port,
        log_level=os.getenv("LOG_LEVEL", "info").lower(),
        ws_ping_interval=15.0,
        ws_ping_timeout=15.0,
    )
