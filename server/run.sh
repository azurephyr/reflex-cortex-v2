#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

echo "=== Reflex + Cortex v2 (Real AI: gemini_helium, Termux Pure-Python) ==="

# Install ONLY pure-Python packages (zero Rust / pydantic-core compilation)
if ! python3 -c "import starlette, uvicorn, websockets, httpx" >/dev/null 2>&1; then
  echo "Installing lightweight pure-Python dependencies..."
  pip install --only-binary=:all: starlette uvicorn websockets httpx
fi

# Prompt securely for API key if not already exported (never stored in git/repo)
if [[ -z "${GEMINI_API_KEY:-}" ]]; then
  read -rsp "Paste your GEMINI_API_KEY (hidden): " GEMINI_API_KEY
  echo ""
  export GEMINI_API_KEY
fi

if [[ -z "${GEMINI_API_KEY}" ]]; then
  echo "Error: GEMINI_API_KEY cannot be empty."
  exit 1
fi

export GEMINI_HELIUM_LOCATION="${GEMINI_HELIUM_LOCATION:-global}"
export CORTEX_THINKING_LEVEL="${CORTEX_THINKING_LEVEL:-medium}"

echo "Starting real server on http://127.0.0.1:8080 (backend=gemini_helium)..."
exec python3 termux_server.py --backend gemini_helium --host 127.0.0.1 --port 8080
