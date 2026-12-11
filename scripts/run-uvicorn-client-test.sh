#!/usr/bin/env bash
# Runs dsh-link's HTTP client (ApiClient) against a REAL uvicorn serving tests/asgi_app.py, so protocol-level
# bugs (e.g. the JDK HttpClient's h2c upgrade, which uvicorn rejects with 400) fail the build; the stdlib fake
# API used elsewhere hides them. Needs `pip install uvicorn` (UVICORN_PYTHON = a python that has it, default
# python3). Loopback only; UVICORN_TEST_PORT default 25620.
#
#   JAVA_HOME=<jdk 25> ARBOR_REPO=<arbor checkout> scripts/run-uvicorn-client-test.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
: "${ARBOR_REPO:?set ARBOR_REPO to an arbor checkout}"
export PYTHONDONTWRITEBYTECODE=1
PY="${UVICORN_PYTHON:-python3}"
PORT="${UVICORN_TEST_PORT:-25620}"
"$PY" -I -c 'import uvicorn' 2>/dev/null || { echo "uvicorn is not installed for $PY (pip install uvicorn, or set UVICORN_PYTHON)" >&2; exit 1; }
(exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null && { echo "port $PORT is in use; set UVICORN_TEST_PORT" >&2; exit 1; }
LOG="$(mktemp "${TMPDIR:-/tmp}/dsh-link-uvicorn.XXXXXX")"
PID=""
cleanup() { if [ -n "$PID" ]; then kill "$PID" 2>/dev/null || true; fi; rm -f "$LOG"; }
trap cleanup EXIT
(cd "$HERE/tests" && exec "$PY" -m uvicorn asgi_app:app --host 127.0.0.1 --port "$PORT" --log-level warning) >"$LOG" 2>&1 &
PID=$!
for _ in $(seq 1 40); do
  (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null && break
  kill -0 "$PID" 2>/dev/null || { cat "$LOG" >&2; echo "uvicorn did not start" >&2; exit 1; }
  sleep 0.25
done
cd "$HERE"
DSH_LINK_UVICORN_URL="http://127.0.0.1:$PORT" ./gradlew --console=plain -q -ParborRepo="$ARBOR_REPO" uvicornTest
