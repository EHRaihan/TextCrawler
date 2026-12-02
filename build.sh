#!/usr/bin/env bash
# One-click macOS / Linux build. Creates .venv, installs dependencies, builds dist/LinkBinder(.app)
# Extra arguments are passed through, e.g.:  ./build.sh --with-js
set -euo pipefail
cd "$(dirname "$0")"

PY="${PYTHON:-python3}"
if ! command -v "$PY" >/dev/null 2>&1; then
  echo "Python 3.9+ was not found. Install it from https://www.python.org/downloads/" >&2
  exit 1
fi

if [ ! -x ".venv/bin/python" ]; then
  echo "Creating virtual environment..."
  "$PY" -m venv .venv
fi

.venv/bin/python build_app.py "$@"
echo
echo "Done. Your app is in the dist folder."
