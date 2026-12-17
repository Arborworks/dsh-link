#!/usr/bin/env bash
# The one-command check for dsh-link: builds dsh-link.jar against an arbor checkout (composite build),
# builds arbor's agent, runs the unit tests, runs the HTTP client against a real uvicorn
# (scripts/run-uvicorn-client-test.sh), then proves the mod on real 26.3 servers with a fake
# dsh-api (scripts/run-dsh-link-test.sh), on fresh temporary worlds, deleted afterwards.
#
#   JAVA_HOME=<jdk 25> [ARBOR_REPO=<arbor checkout, default ../arbor, else ../mc-arbor>] [ARBOR_PORT=25605] ./check.sh
#
# Game files are never in this repo: MC_SERVER_JAR (default $ARBOR_DL/jar/server.jar, ARBOR_DL default
# /root/scratch/arbor-dl). EULA: the server only starts if eula=true is in $ARBOR_EULA_FILE (a file you
# accepted, default /root/scratch/arbor-server/eula.txt). ARBOR_SKIP_SERVER=1 stops after the
# uvicorn test. UVICORN_PYTHON is a python that has uvicorn (default python3).
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
if [ -z "${ARBOR_REPO:-}" ]; then ARBOR_REPO=../arbor; [ -d "$ARBOR_REPO" ] || ARBOR_REPO=../mc-arbor; fi
export ARBOR_REPO="$(cd "$ARBOR_REPO" && pwd)"
DL="${ARBOR_DL:-/root/scratch/arbor-dl}"
export MC_SERVER_JAR="${MC_SERVER_JAR:-$DL/jar/server.jar}"

step() { printf '\n== %s\n' "$*"; }

step "build dsh-link.jar (against $ARBOR_REPO) and the arbor agent"
./gradlew --console=plain -q -ParborRepo="$ARBOR_REPO" jar
(cd "$ARBOR_REPO" && ./gradlew --console=plain -q jars)
LISTING="$(unzip -l build/libs/dsh-link.jar)"  # not piped into grep -q: with pipefail, unzip's SIGPIPE fails it
grep -q 'META-INF/services/dev.danielstephenson.arbor.api.ArborMod' <<<"$LISTING" \
  || { echo "dsh-link.jar has no service file" >&2; exit 1; }
grep -q 'arbor-mod.properties' <<<"$LISTING" \
  || { echo "dsh-link.jar has no arbor-mod.properties" >&2; exit 1; }

step "unit tests (JSON, backoff, bounded queue, API client, retries)"
./gradlew --console=plain -q -ParborRepo="$ARBOR_REPO" unitTest

step "HTTP client against a real uvicorn (needs: pip install uvicorn; or UVICORN_PYTHON=<python with it>)"
scripts/run-uvicorn-client-test.sh

if [ "${ARBOR_SKIP_SERVER:-}" = 1 ]; then
  step "real servers skipped (ARBOR_SKIP_SERVER=1)"
  exit 0
fi

step "real 26.3 servers with the bot and a fake dsh-api (fresh worlds)"
[ -f "$MC_SERVER_JAR" ] || { echo "no server jar at $MC_SERVER_JAR" >&2; exit 1; }
WORK="$(mktemp -d "${TMPDIR:-/tmp}/dsh-link-check.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
EULA_FILE="${ARBOR_EULA_FILE:-/root/scratch/arbor-server/eula.txt}"
if grep -qs '^eula=true' "$EULA_FILE"; then cp "$EULA_FILE" "$WORK/eula.txt"; fi
ARBOR_SERVER_DIR="$WORK" scripts/run-dsh-link-test.sh

step "check.sh: PASS"
