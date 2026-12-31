#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

echo "=== Reflex + Cortex v2 (Real AI: gemini_helium) ==="

# Install Python deps only if missing (no -q so progress is always visible)
if ! python3 -c "import fastapi, uvicorn, websockets, httpx, pydantic, google.genai" >/dev/null 2>&1; then
  # On Termux, prebuilt native packages avoid slow Rust/C source builds
  if command -v pkg >/dev/null 2>&1; then
    echo "Installing Termux prebuilt Python native packages..."
    pkg install -y python-pydantic python-cryptography python-pillow 2>/dev/null || true
  fi
  echo "Installing remaining Python dependencies..."
  pip install --prefer-binary fastapi uvicorn websockets httpx pydantic google-genai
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
exec python3 main.py --backend gemini_helium --host 127.0.0.1 --port 8080
