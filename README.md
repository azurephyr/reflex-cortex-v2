# Reflex + Cortex v2

Low-latency Android thin-client + hybrid split-stream assistant built for **POCO C85** (8 GB RAM, 720×1600 display, HyperOS 4 / Android 17).

## Architecture Summary
- **Audio (Direct, zero Python proxy hop):** Phone fetches a short-lived ephemeral token from `POST /token` and connects directly to `gemini-4-live` (`v1beta`) with `thinking_level="MINIMAL"` and `automatic_activity_detection` disabled. Local Silero VAD (`LocalVadAndCue.kt`, with zero-allocation RMS+ZCR fallback if `silero_vad.onnx` is not bundled) sends `ActivityStart` / `ActivityEnd` and plays a preloaded 45 ms PCM chime locally in `< 100 ms`.
- **Vision Delta Stream (`ScreenDeltaService.kt`):** Captures `360×800` frames in memory via `MediaProjection` + `VirtualDisplay` + `ImageReader`, drops consecutive frames with `< 1.5%` sampled pixel change, encodes changed frames to **WebP (quality 65)** using a reused `ByteArrayOutputStream`, and pushes `[8-byte big-endian monotonic ts_ms][WebP bytes]` over a `TCP_NODELAY` OkHttp WebSocket to `/ws/reflex`.
- **Fast-Tap Executor (`FastTapService.kt`):** Parses compact RIL tokens (`«tap!x,y»`, `«swipe!x1,y1,x2,y2,ms»`, `«back»`, `«home»`, `«wait»`), scales `360×800` coordinates by `2f` (clamped to `0..719` and `0..1599`), dispatches 35 ms tap strokes, and displays a draggable floating **STOP** overlay (`TYPE_ACCESSIBILITY_OVERLAY`).
- **Pluggable Server (`server/`):** FastAPI server hosting `POST /token`, `GET/POST /goal`, `GET /health`, and `WS /ws/reflex` with three `ReflexBackend` implementations:
  - `mock` — returns `«tap!180,400»` immediately for baseline transport latency testing.
  - `gemini_helium` — calls `gemini-helium` (`thinking_level="minimal"`, location `"global"`).
  - `flashcua_gemma4` — forwards latest frame + `CURRENT_GOAL` to an OpenAI-compatible vLLM / FlashCUA endpoint serving **Gemma 4 26B A4B** or **Gemma 4 12B Unified** with speculative decoding and strict stop token `»`.
- **Async Cortex Lane (`server/cortex.py`):** Non-blocking background `asyncio.Task` sampling keyframes every 1.5–2 s (or on visual stall) using `gemini-helium` (`medium`/`high` thinking, location `"global"`) and atomically swapping `CURRENT_GOAL` (capped under 6,000 chars).

## Startup Commands

### Install server dependencies
```bash
cd server
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
```

### 1. Baseline transport latency test (`--backend mock`)
```bash
python3 main.py --backend mock --host 0.0.0.0 --port 8080
```

### 2. Cloud fallback (`--backend gemini_helium`)
```bash
export GEMINI_API_KEY="YOUR_API_KEY"
export GEMINI_HELIUM_LOCATION="global"
export CORTEX_THINKING_LEVEL="medium"   # or "high"
python3 main.py --backend gemini_helium --host 0.0.0.0 --port 8080
```

### 3. Local / LAN GPU worker (`--backend flashcua_gemma4`)
```bash
export GEMINI_API_KEY="YOUR_API_KEY"    # needed for POST /token + async Cortex
export FLASHCUA_BASE_URL="http://192.168.1.50:8000/v1"
export FLASHCUA_MODEL="google/gemma-4-26b-a4b-it"   # or google/gemma-4-12b-unified-it
export FLASHCUA_SPECULATIVE_DECODING="1"
python3 main.py --backend flashcua_gemma4 --host 0.0.0.0 --port 8080
```
