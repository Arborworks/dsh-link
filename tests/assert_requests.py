#!/usr/bin/env python3
"""Assertions over the fake API's request log (tests/fake_api.py --log), each retried until --wait seconds pass.

  assert_requests.py LOG CHECK [ARGS...] [--wait 30]
Checks: hello SERVER | status_1_then_0 SERVER | signal SERVER KIND | events SERVER | chat_sent SERVER TEXT
        | warp_put SERVER NAME | warp_get SERVER NAME | opt_out SERVER NAME | events_of SERVER NAME | readback API_URL TOKEN NAME EXPECT_SERVER | no_pii
"""
import json
import sys
import time
import urllib.request


def load(log):
    out = []
    with open(log) as f:
        for line in f:
            line = line.strip()
            if line:
                try:
                    out.append(json.loads(line))
                except ValueError:
                    pass
    return out


def by(reqs, server, path, method="POST"):
    return [r for r in reqs if r["server"] == server and r["path"] == path and r["method"] == method]


def check_hello(reqs, server):
    hs = by(reqs, server, "/v1/link/hello")
    if not hs:
        return None
    b = hs[0]["body"]
    assert b["v"] == 1 and b["game_version"] and b["arbor_version"], b
    assert any(m["id"] == "dsh-link" for m in b["mods"]), b
    return "hello v=%s arbor=%s game=%s mods=%s" % (b["v"], b["arbor_version"], b["game_version"], [m["id"] for m in b["mods"]])


def check_status_1_then_0(reqs, server):
    sts = [r["body"] for r in by(reqs, server, "/v1/link/status")]
    counts = [s["players_online"] for s in sts]
    if 1 not in counts:
        return None
    first1 = counts.index(1)
    if 0 not in counts[first1:]:
        return None
    for s in sts:
        assert s["v"] == 1 and "tps" in s and "mspt" in s and "uptime_s" in s and "players_max" in s, s
        assert set(s) <= {"v", "players_online", "players_max", "tps", "mspt", "uptime_s", "empty_since", "last_save"}, s
    return "status players_online sequence %s (last %s)" % (counts, sts[-1])


def check_signal(reqs, server, kind):
    ss = [r["body"] for r in by(reqs, server, "/v1/link/signal") if r["body"]["kind"] == kind]
    if not ss:
        return None
    assert ss[0]["v"] == 1 and ss[0]["at"].endswith("Z") or "+" in ss[0]["at"], ss[0]
    return "signal %s at %s" % (kind, ss[0]["at"])


def check_events(reqs, server):
    evs = []
    for r in by(reqs, server, "/v1/link/events"):
        if r["status"] == 204:
            evs += r["body"]["events"]
    kinds = [e["kind"] for e in evs]
    if not all(k in kinds for k in ("join", "leave", "death")):
        return None
    death = next(e for e in evs if e["kind"] == "death")
    assert death["detail"] and death["player"]["name"].startswith("Dsh"), death
    assert len(death["player"]["uuid"]) == 36, death
    return "events %s; death detail %r" % (kinds, death["detail"])


def check_chat_sent(reqs, server, text):
    cs = [r["body"] for r in by(reqs, server, "/v1/link/chat") if r["status"] == 204]
    hit = [c for c in cs if c["text"] == text]
    if not hit:
        return None
    assert hit[0]["v"] == 1 and hit[0]["player"]["name"], hit[0]
    return "chat POST %s" % json.dumps(hit[0])


def check_warp_put(reqs, server, name):
    ps = [r for r in by(reqs, server, "/v1/link/shared/warps/" + name, "PUT") if r["status"] == 200]
    if not ps:
        return None
    v = ps[0]["body"]["value"]
    assert ps[0]["body"]["v"] == 1 and v["server"] == server and "x" in v and "dimension" in v, ps[0]
    return "PUT warps/%s by %s value=%s" % (name, server, json.dumps(v))


def check_warp_get(reqs, server, name):
    gs = [r for r in by(reqs, server, "/v1/link/shared/warps/" + name, "GET") if r["status"] == 200]
    return ("GET warps/%s by %s -> 200" % (name, server)) if gs else None


def check_opt_out(reqs, server, name):
    """name opted out (PUT opt_out=true) and, from then on, the mod sent no leave/death/chat about them."""
    puts = [r for r in reqs if r["server"] == server and r["method"] == "PUT" and r["path"].endswith("/privacy")
            and r["body"].get("opt_out") is True and r["status"] == 204]
    if not puts:
        return None
    uuid = puts[0]["path"].split("/")[4]
    t0 = puts[0]["t"]
    # the mod's own events are only sent after the opt-out is known; wait for the leave of a later bot too
    mine = []
    for r in by(reqs, server, "/v1/link/events"):
        mine += [e for e in r["body"]["events"] if e["player"]["uuid"] == uuid]
    bad = [e for e in mine if e["kind"] != "join"]
    assert not bad, "events about an opted-out player: %s" % bad
    chats = [r for r in by(reqs, server, "/v1/link/chat") if r["body"]["player"]["uuid"] == uuid]
    assert not chats, chats
    return "opt-out PUT for %s (%s); events about them after it: none (only the earlier join: %s)" % (name, uuid, [e["kind"] for e in mine])


def check_events_of(reqs, server, name):
    kinds = []
    for r in by(reqs, server, "/v1/link/events"):
        kinds += [e["kind"] for e in r["body"]["events"] if e["player"]["name"] == name]
    if "join" in kinds and "leave" in kinds:
        return "events for %s (not opted out) on %s: %s" % (name, server, kinds)
    return None


def check_no_pii(reqs):
    bad = ("ip", "address", "ip_address", "remote_address")
    def walk(o):
        if isinstance(o, dict):
            for k, v in o.items():
                assert k.lower() not in bad, "field %s in a request" % k
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)
    for r in reqs:
        walk(r["body"])
        if r["path"].endswith("/status"):
            assert set(r["body"]) <= {"v", "players_online", "players_max", "tps", "mspt", "uptime_s", "empty_since", "last_save"}
    assert "127.0.0.1" not in json.dumps([r["body"] for r in reqs])
    return "no ip/address fields and no player names in status bodies (%d requests)" % len(reqs)


def readback(api, token, name, expect_server):
    req = urllib.request.Request("%s/v1/link/shared/warps/%s" % (api, name), headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=10) as r:
        body = json.loads(r.read())
    assert body["value"]["server"] == expect_server and body["version"] >= 1, body
    return "API read-back warps/%s: %s (version %s)" % (name, json.dumps(body["value"]), body["version"])


def main():
    argv = sys.argv[1:]
    wait = 30.0
    if "--wait" in argv:
        i = argv.index("--wait")
        wait = float(argv[i + 1])
        del argv[i:i + 2]
    log, check, args = argv[0], argv[1], argv[2:]
    deadline = time.time() + wait
    while True:
        try:
            if check == "readback":
                result = readback(*args)
            else:
                fn = globals()["check_" + check]
                result = fn(load(log), *args)
        except (AssertionError, KeyError, StopIteration) as e:
            print("FAIL %s %s: %r" % (check, args, e))
            sys.exit(1)
        except OSError as e:
            result = None
            err = e
        if result:
            print("PROOF " + result)
            return
        if time.time() > deadline:
            print("FAIL %s %s: not seen within %ss" % (check, args, wait))
            sys.exit(1)
        time.sleep(0.5)


if __name__ == "__main__":
    main()
