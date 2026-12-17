#!/usr/bin/env bash
# Proves dsh-link on REAL 26.3 servers with the arbor agent and a fake dsh-api (tests/fake_api.py), using
# arbor's test-server helpers and scripted client (scripts/join_bot.py there).
#
#   JAVA_HOME=<jdk 25> MC_SERVER_JAR=<official server.jar> ARBOR_REPO=<arbor checkout> \
#     ARBOR_SERVER_DIR=<folder with the accepted eula.txt> scripts/run-dsh-link-test.sh
#
# Ports: ARBOR_PORT (server 1, default 25605), +1 (server 2), +2 (the fake API). Loopback only.
# 1. Server "s1": the bot joins, sets the shared warp "base", chats, is killed (death), leaves; the server
#    stops. The fake API must have received hello, status (1 then 0 players), signal empty, events join /
#    leave / death, the chat message, the warp PUT, and the signal stopping.
# 2. Server "s2" (second instance, same tenant): a chat message injected into the API shows up in its chat
#    (relay), and a bot runs /warp go base: the warp set on s1 is read back through the API.
#    Then a bot runs /dsh privacy off and is killed: no leave, death or chat about it may reach the API.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
: "${MC_SERVER_JAR:?set MC_SERVER_JAR to the official server jar}"
: "${ARBOR_SERVER_DIR:?set ARBOR_SERVER_DIR to the test server folder}"
if [ -z "${ARBOR_REPO:-}" ]; then ARBOR_REPO="$HERE/../arbor"; [ -d "$ARBOR_REPO" ] || ARBOR_REPO="$HERE/../mc-arbor"; fi
ARBOR_REPO="$(cd "$ARBOR_REPO" && pwd)"
PORT="${ARBOR_PORT:-25605}"
PORT2=$((PORT + 1))
API_PORT=$((PORT + 2))
API="http://127.0.0.1:$API_PORT"
WORK="$ARBOR_SERVER_DIR"
source "$ARBOR_REPO/scripts/test-server-lib.sh"
for p in "$PORT" "$PORT2" "$API_PORT"; do
  arbor_port_free "$p" || { echo "port $p is in use; set ARBOR_PORT" >&2; exit 1; }
done
export ARBOR_AGENT="$ARBOR_REPO/build/jars/arbor-agent.jar"
BOT=(python3 -I "$ARBOR_REPO/scripts/join_bot.py")
ASSERT=(python3 -I "$HERE/tests/assert_requests.py" "$WORK/api.jsonl")

FAKE_PID=""
cleanup() { arbor_cleanup; if [ -n "$FAKE_PID" ]; then kill "$FAKE_PID" 2>/dev/null || true; fi; }
trap cleanup EXIT

python3 -I "$HERE/tests/fake_api.py" --port "$API_PORT" --log "$WORK/api.jsonl" --token s1=tok-s1 --token s2=tok-s2 \
  --poll-seconds 2 --longpoll 3 > "$WORK/fake-api.log" 2>&1 &
FAKE_PID=$!
for _ in $(seq 1 30); do grep -q listening "$WORK/fake-api.log" && break; sleep 0.5; done
grep -q listening "$WORK/fake-api.log" || { cat "$WORK/fake-api.log" >&2; echo "fake API did not start" >&2; exit 1; }

prepare() { # dir port token
  arbor_prepare_dir "$1" "$2" 1
  rm -f "$1"/mods/*.jar
  cp "$HERE/build/libs/dsh-link.jar" "$1/mods/"
  cat > "$1/config/dsh-link.properties" <<CFG
chat_relay=true
warp_set_level=0
status_min_interval_seconds=1
CFG
  export DSH_API_URL="$API" DSH_LINK_TOKEN="$3"
}

# ---------- server 1 ----------
S1="$WORK/s1"; mkdir -p "$S1"; cp "$WORK/eula.txt" "$S1/eula.txt"
prepare "$S1" "$PORT" tok-s1
cd "$S1"
start_server console.log
wait_for '1 mod(s) loaded' 60
wait_for 'loaded: reporting to' 60
wait_for 'Done (' 240
wait_for 'linked to dsh-api as server s1' 30
"${ASSERT[@]}" hello s1
"${BOT[@]}" "$PORT" DshBot 45 --act "--run=warp set base" > bot.log 2>&1 &
BOT_PID=$!
wait_for 'DshBot joined the game' 30
wait_for 'warp base set by DshBot' 30
sleep 3
echo "kill DshBot" >&3                     # a death event
wait_for 'DshBot left the game' 80          # the bot leaves when its time is up
wait "$BOT_PID" || true
cat bot.log
expect 'got reply: .*Warp base set' bot.log "the warp-set reply"
"${ASSERT[@]}" status_1_then_0 s1
"${ASSERT[@]}" signal s1 empty
"${ASSERT[@]}" events s1
"${ASSERT[@]}" chat_sent s1 "hello from the test bot"
"${ASSERT[@]}" warp_put s1 base
"${ASSERT[@]}" readback "$API" tok-s1 base s1
stop_server
"${ASSERT[@]}" signal s1 stopping
grep -E 'arbor' console.log | grep -v hooked

# ---------- server 2: a second instance reads the warp set on server 1 ----------
S2="$WORK/s2"; mkdir -p "$S2"; cp "$WORK/eula.txt" "$S2/eula.txt"
prepare "$S2" "$PORT2" tok-s2
cd "$S2"
start_server console2.log
wait_for 'linked to dsh-api as server s2' 240
wait_for 'chat relay started' 30
wait_for 'Done (' 240
curl -s -X POST "$API/_test/chat" -d '{"server":"elsewhere","name":"Zed","text":"hi from afar"}'
wait_for '\[elsewhere\] <Zed> hi from afar' 30
echo "PROOF chat relay: server s2 broadcast the message injected into the API"
"${BOT[@]}" "$PORT2" DshBot2 20 "--run=warp go base" > bot2.log 2>&1 &
BOT_PID=$!
wait_for 'DshBot2 warped to base (set on server s1)' 40
echo "PROOF cross-server: s2 teleported DshBot2 to the warp set on s1"
wait "$BOT_PID" || true
cat bot2.log
"${ASSERT[@]}" warp_get s2 base
# the opt-out: DshBot3 runs /dsh privacy off, then is killed (a death) and leaves
"${BOT[@]}" "$PORT2" DshBot3 25 "--run=dsh privacy off" > bot3.log 2>&1 &
BOT_PID=$!
wait_for 'privacy: DshBot3 opted out' 40
echo "kill DshBot3" >&3
wait_for 'DshBot3 left the game' 60
wait "$BOT_PID" || true
cat bot3.log
expect 'Opted out' bot3.log "the opt-out reply"
sleep 4                                     # let any (wrong) event batch reach the API
"${ASSERT[@]}" opt_out s2 DshBot3
# non-vacuous: the same flow for DshBot2 (not opted out) did produce leave events on s2
"${ASSERT[@]}" events_of s2 DshBot2
"${ASSERT[@]}" status_1_then_0 s2
stop_server
"${ASSERT[@]}" signal s2 stopping
"${ASSERT[@]}" no_pii
grep -E 'arbor' console2.log | grep -v hooked
trap - EXIT
cleanup
