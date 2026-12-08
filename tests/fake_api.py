#!/usr/bin/env python3
"""A fake dsh-api for dsh-link's tests: implements /v1/link/* of the contract (stdlib only) and records
every request as one JSON line in --log: {seq, server, method, path, query, body, status}.

  fake_api.py --port 25607 --log requests.jsonl --token s1=tok-s1 --token s2=tok-s2 [--poll-seconds 2]
              [--disable shared|link|events|status]... [--longpoll 3]

Each --token NAME=TOKEN is one server of ONE tenant (shared data is per tenant). Player privacy (PUT/GET /v1/link/players/{uuid}/privacy) is stored but, deliberately, events of opted-out
players are NOT dropped here, so a test can prove the mod itself sends none. Test-only extras, no auth:
POST /_test/chat {"server","name","text"} injects a relayed chat message; GET /_test/requests dumps the log.
"""
import argparse
import json
import threading
import time
import urllib.parse
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_VALUE = 16 * 1024
NAMESPACES = ("homes", "warps", "profiles")


def now_iso():
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


class State:
    def __init__(self, args):
        self.args = args
        self.tokens = dict(t.split("=", 1)[::-1] for t in args.token)  # token -> server name
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self.log_lock = threading.Lock()
        self.seq = 0
        self.data = {}  # (namespace, key) -> (value, version, updated_at)
        self.chat = []  # list of messages, cursor = index + 1
        self.requests = []
        self.opt_out = set()  # player uuids, per tenant (one tenant here)
        self.disabled = set(args.disable)

    def record(self, entry):
        with self.log_lock:
            self.seq += 1
            entry["seq"] = self.seq
            self.requests.append(entry)
            with open(self.args.log, "a") as f:
                f.write(json.dumps(entry) + "\n")


def make_handler(state):
    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):
            pass

        # -- helpers --
        def reply(self, code, obj=None, headers=None):
            body = b"" if obj is None else json.dumps(obj).encode()
            self.send_response(code)
            for k, v in (headers or {}).items():
                self.send_header(k, v)
            if code != 204:
                self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body) if code != 204 else 0))
            self.end_headers()
            if code != 204:
                self.wfile.write(body)
            self._status = code

        def error(self, code, err, msg=""):
            self.reply(code, {"v": 1, "error": err, "message": msg or err})

        def read_body(self):
            n = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(n) if n else b""
            if not raw:
                return None
            try:
                return json.loads(raw)
            except ValueError:
                return "INVALID"

        def handle_any(self, method):
            url = urllib.parse.urlsplit(self.path)
            query = dict(urllib.parse.parse_qsl(url.query))
            path = url.path
            body = self.read_body()
            self._status = 0
            server = None
            try:
                if path.startswith("/_test/"):
                    return self.test_route(method, path, body)
                auth = self.headers.get("Authorization", "")
                server = state.tokens.get(auth[7:]) if auth.startswith("Bearer ") else None
                if server is None:
                    return self.error(401, "unauthorized")
                if "link" in state.disabled:
                    return self.error(403, "link_disabled")
                self.route(method, path, query, body, server)
            finally:
                state.record({"server": server, "method": method, "path": path, "query": query, "body": body,
                              "status": self._status, "t": time.time()})

        def route(self, method, path, query, body, server):
            if body == "INVALID":
                return self.error(400, "bad_request", "invalid JSON")
            if path == "/v1/link/hello" and method == "POST":
                feats = {k: k not in state.disabled for k in ("status", "events", "shared")}
                return self.reply(200, {"v": 1, "server_id": server, "features": feats,
                                        "poll_seconds": state.args.poll_seconds})
            if path == "/v1/link/status" and method == "POST":
                return self.reply(204)
            if path == "/v1/link/signal" and method == "POST":
                if not isinstance(body, dict) or body.get("kind") not in ("empty", "saved", "stopping"):
                    return self.error(400, "bad_request", "unknown signal kind")
                return self.reply(204)
            if path == "/v1/link/events" and method == "POST":
                if not isinstance(body, dict) or not isinstance(body.get("events"), list):
                    return self.error(400, "bad_request", "events missing")
                return self.reply(204)
            if path == "/v1/link/chat":
                if "shared" in state.disabled:
                    return self.error(403, "shared_disabled")
                if method == "POST":
                    text = (body or {}).get("text", "") if isinstance(body, dict) else ""
                    if not text or len(text) > 256:
                        return self.error(400, "bad_request", "text must be 1..256 chars")
                    with state.cond:
                        state.chat.append({"server": server, "player": body.get("player"), "text": text, "at": now_iso()})
                        state.cond.notify_all()
                    return self.reply(204)
                if method == "GET":
                    return self.chat_get(query, server)
            if path.startswith("/v1/link/players/") and path.endswith("/privacy"):
                uuid = path[len("/v1/link/players/"):-len("/privacy")]
                with state.lock:
                    if method == "PUT":
                        if not isinstance(body, dict) or not isinstance(body.get("opt_out"), bool):
                            return self.error(400, "bad_request", "opt_out must be a boolean")
                        (state.opt_out.add if body["opt_out"] else state.opt_out.discard)(uuid)
                        return self.reply(204)
                    if method == "GET":
                        return self.reply(200, {"v": 1, "opt_out": uuid in state.opt_out})
            if path.startswith("/v1/link/shared"):
                return self.shared(method, path, query, body)
            self.error(404, "not_found", path)

        def chat_get(self, query, server):
            def out(after):
                msgs = []
                for i, m in enumerate(state.chat):
                    if i >= after:
                        msgs.append(dict(m, cursor=str(i + 1)))
                return {"v": 1, "messages": msgs, "cursor": str(len(state.chat))}

            with state.cond:
                if "after" not in query:  # no cursor: only learn the current one
                    return self.reply(200, {"v": 1, "messages": [], "cursor": str(len(state.chat))})
                after = int(query["after"] or 0)
                deadline = time.time() + state.args.longpoll
                while len(state.chat) <= after and time.time() < deadline:
                    state.cond.wait(timeout=0.25)
                return self.reply(200, out(after))

        def shared(self, method, path, query, body):
            if "shared" in state.disabled:
                return self.error(403, "shared_disabled")
            parts = [urllib.parse.unquote(p) for p in path[len("/v1/link/shared"):].split("/") if p]
            if not parts:
                return self.error(404, "not_found")
            ns = parts[0]
            if ns not in NAMESPACES and not ns.startswith("mod:"):
                return self.error(400, "bad_request", "unknown namespace")
            if len(parts) == 1 and method == "GET":
                prefix = query.get("prefix", "")
                limit = int(query.get("limit", "100"))
                with state.lock:
                    keys = [{"key": k, "version": v[1]} for (n, k), v in sorted(state.data.items())
                            if n == ns and k.startswith(prefix)][:limit]
                return self.reply(200, {"v": 1, "keys": keys})
            if len(parts) != 2:
                return self.error(404, "not_found")
            key = parts[1]
            with state.lock:
                cur = state.data.get((ns, key))
                if method == "GET":
                    if cur is None:
                        return self.error(404, "not_found")
                    return self.reply(200, {"v": 1, "value": cur[0], "version": cur[1], "updated_at": cur[2]})
                if method == "DELETE":
                    if cur is None:
                        return self.error(404, "not_found")
                    del state.data[(ns, key)]
                    return self.reply(204)
                if method == "PUT":
                    if not isinstance(body, dict) or not isinstance(body.get("value"), dict):
                        return self.error(400, "bad_request", "value must be an object")
                    if len(json.dumps(body["value"])) > MAX_VALUE:
                        return self.error(413, "too_large")
                    want = body.get("if_version")
                    if want is not None and (cur[1] if cur else 0) != want:
                        return self.error(409, "version_conflict")
                    version = (cur[1] if cur else 0) + 1
                    state.data[(ns, key)] = (body["value"], version, now_iso())
                    return self.reply(200, {"v": 1, "value": body["value"], "version": version,
                                            "updated_at": state.data[(ns, key)][2]})
            self.error(405, "bad_request", "method not allowed")

        def test_route(self, method, path, body):
            if path == "/_test/chat" and method == "POST":
                with state.cond:
                    state.chat.append({"server": body.get("server", "elsewhere"),
                                       "player": {"uuid": "00000000-0000-0000-0000-000000000000", "name": body.get("name", "Zed")},
                                       "text": body["text"], "at": now_iso()})
                    state.cond.notify_all()
                return self.reply(204)
            if path == "/_test/requests":
                return self.reply(200, {"requests": state.requests})
            self.error(404, "not_found")

        def do_GET(self):
            self.handle_any("GET")

        def do_POST(self):
            self.handle_any("POST")

        def do_PUT(self):
            self.handle_any("PUT")

        def do_DELETE(self):
            self.handle_any("DELETE")

    return H


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, required=True)
    ap.add_argument("--log", required=True)
    ap.add_argument("--token", action="append", default=[], help="SERVER=TOKEN")
    ap.add_argument("--poll-seconds", type=int, default=30)
    ap.add_argument("--longpoll", type=float, default=25.0)
    ap.add_argument("--disable", action="append", default=[], choices=["shared", "link", "events", "status"])
    args = ap.parse_args()
    open(args.log, "w").close()
    state = State(args)
    srv = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(state))
    srv.daemon_threads = True
    print("fake dsh-api listening on 127.0.0.1:%d" % args.port, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
