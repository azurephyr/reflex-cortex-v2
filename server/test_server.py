"""Unit and integration tests for Reflex + Cortex v2 server."""

from __future__ import annotations

import struct
import sys
import time
from pathlib import Path

from fastapi.testclient import TestClient

SERVER_DIR = Path(__file__).resolve().parent
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

from config import MAX_GOAL_CHARS, ServerConfig
from main import create_app
from protocol import pack_ril_response, sanitize_ril_token, unpack_frame


def test_sanitize_ril_tokens():
    assert sanitize_ril_token("«tap!180,400»") == "«tap!180,400»"
    assert sanitize_ril_token("«tap!999,-5»") == "«tap!359,0»"
    assert sanitize_ril_token("«tap!180,400") == "«tap!180,400»"
    assert sanitize_ril_token("«swipe!10,20,300,700,250»") == "«swipe!10,20,300,700,250»"
    assert sanitize_ril_token("«back»") == "«back»"
    assert sanitize_ril_token("«home»") == "«home»"
    assert sanitize_ril_token("«wait»") == "«wait»"
    assert sanitize_ril_token("garbage output") == "«wait»"


def test_binary_pack_unpack_roundtrip():
    ts = 1234567890123
    wire = pack_ril_response(ts, "«tap!180,400»")
    frame = unpack_frame(wire)
    assert frame.timestamp_ms == ts
    assert frame.webp_bytes.decode("utf-8") == "«tap!180,400»"


def test_health_token_goal_and_ws_mock_flow():
    cfg = ServerConfig(reflex_backend="mock", gemini_api_key="", cortex_enabled=False)
    app = create_app(cfg)
    with TestClient(app) as client:
        # Health
        health = client.get("/health")
        assert health.status_code == 200
        assert health.json()["backend"] == "mock"

        # Token endpoint returns mock ephemeral token for gemini-4-live
        tok = client.post("/token")
        assert tok.status_code == 200
        tok_data = tok.json()
        assert tok_data["model"] == "models/gemini-4-live"
        assert tok_data["api_version"] == "v1beta"
        assert tok_data["thinking_level"] == "MINIMAL"
        assert tok_data["automatic_activity_detection"] is False
        assert tok_data["token"].startswith("mock-ephemeral-")

        # Goal cap check
        long_goal = "A" * (MAX_GOAL_CHARS + 500)
        bad_goal = client.post("/goal", json={"goal": long_goal})
        assert bad_goal.status_code == 422

        ok_goal = client.post("/goal", json={"goal": "Open Wi-Fi settings"})
        assert ok_goal.status_code == 200
        assert ok_goal.json()["goal"] == "Open Wi-Fi settings"

        # WebSocket /ws/reflex echoes original 8-byte monotonic timestamp + «tap!180,400»
        with client.websocket_connect("/ws/reflex") as ws:
            sent_ts = time.monotonic_ns() // 1_000_000
            fake_webp = b"RIFF\x10\x00\x00\x00WEBPfake"
            ws.send_bytes(struct.pack(">Q", sent_ts) + fake_webp)
            reply = ws.receive_bytes()
            (echo_ts,) = struct.unpack_from(">Q", reply, 0)
            token = reply[8:].decode("utf-8")
            assert echo_ts == sent_ts
            assert token == "«tap!180,400»"

            # Control message ping
            ws.send_json({"type": "ping", "ts_ms": 42})
            pong = ws.receive_json()
            assert pong["type"] == "pong"
            assert pong["ts_ms"] == 42
