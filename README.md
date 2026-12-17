# dsh-link

An [Arbor](https://github.com/Arborworks/arbor) mod that links an Arbor server to Dan's Server Hosting
(DSH): live status for the portal, save and sleep signals, events for the DSH feed, and data shared
across one tenant's servers (warps, chat, a store other mods can use). It uses Arbor's public API only;
Arbor and the game know nothing about DSH. The wire format is the dsh-link contract of
[RFC 0045](https://github.com/Stephenson-Software/rfcs/blob/main/rfcs/rfc_0045_arbor_server_type_dsh_link.md).
It is only useful on a server hosted by DSH (or a platform that implements the same API); elsewhere it stays off.

It is **opt-in**: without `DSH_API_URL` and `DSH_LINK_TOKEN` the mod logs one line and does nothing, and
dsh-api answers `403 link_disabled` until the tenant turns the link on for that server (the mod then
stays quiet and asks again every 10 minutes). It never affects the game: all HTTP runs on background
threads, queues are bounded (oldest dropped), failures back off, and one log line is written per outage.

**Needs Arbor 0.3.0 or later** (`Events.onWorldSaved`, `Events.onAdvancement`, `Server.stats()`); the jar says `requires-arbor=0.3.0`. Earlier versions of this mod found those by reflection and ran on Arbor 0.1.0.

## What it sends

All bodies carry `"v": 1` and go to `DSH_API_URL` with `Authorization: Bearer <token>`.

| Message | When | Content | Never contains |
|---|---|---|---|
| `POST /v1/link/hello` | after the server started | Arbor version, game version, loaded mod ids and versions | player data |
| `POST /v1/link/status` | every `poll_seconds` from hello, and early (at most once per `status_min_interval_seconds`) after a join or leave | players online, players max, tps, mspt, uptime, empty-since, last save | player names or UUIDs |
| `POST /v1/link/signal` | last player left (`empty`), shutdown began (`stopping`), a world save finished (`saved`) | kind, time | player data |
| `POST /v1/link/events` (batched) | join, leave, death, advancement (titled ones only: recipe unlocks are not sent) | kind, time, player UUID and name, death message or advancement title | IP addresses, positions, chat |
| `PUT/GET/DELETE /v1/link/shared/...` | `/warp`, or another mod using `SharedStore` | what that mod stores (warps: dimension, coordinates, who set it) | |
| `PUT/GET /v1/link/players/{uuid}/privacy` | `/dsh privacy off\|on` (PUT), and at a player's join (GET, or PUT again if they opted out locally) | the player's UUID and the opt-out flag | |
| `POST` and `GET /v1/link/chat` | only with `chat_relay=true` | player UUID, name and text of chat messages | commands |

**Player opt-out.** Every player can run `/dsh privacy off` (and `on`, `status`). An opted-out player is only
part of the anonymous counts: no join, leave, death or advancement events, no chat relay, no writes to the
shared `profiles` namespace (a `SharedStore.put` there fails with `opted_out`). The choice is saved at once in a
local side file (`arbor-data/dsh-link/`), so it holds while dsh-api is unreachable, and is sent to dsh-api, which
also drops that player's events and records server-side. Their join event, if already sent before they opted
out, is for dsh-api to delete (opt-out deletes the player's stored events). dsh-link never asks for a server to
sleep: sleeping stays with the router, dsh-link only reports `empty`, `saved` and `stopping`. Events go wherever
dsh-api sends them (the tenant's own webhook, if set); the mod does not know or care.

Features are gated by what the API's hello reply allows (`status`, `events`, `shared`): a feature the tenant
has not enabled is never called, and its data is dropped.

## Configuration

The token is read from the environment, else the config file, else `config/dsh-link.token`.

| Setting | Env | `config/dsh-link.properties` | Default |
|---|---|---|---|
| API base URL | `DSH_API_URL` | `api_url` | none (off) |
| Server token | `DSH_LINK_TOKEN` | `token` | none (off) |
| Cross-server chat relay | | `chat_relay` | `false` |
| `/warp` commands | | `warps` | `true` |
| Operator level for `/warp set` and `/warp del` | | `warp_set_level` | `2` |
| Fastest early status (dsh-api allows one status per 10 s; keep this above 10) | | `status_min_interval_seconds` | `11` |
| Event queue size | | `queue_size` | `1000` |

## Features

- **Status and signals.** tps and mspt come from Arbor's `server.stats()`, read every 100 ticks. Until its first
  reading they are measured from the tick hook: mspt is then the mean interval between tick starts (about 50 when
  healthy), not the work inside a tick. `players_max` is also taken from `server.stats()`, once, when the server has
  started.
- **`/warp set|go|list|del <name>`** in the shared `warps` namespace: every server of the tenant sees the same
  list. `go` teleports to the stored coordinates on the server where it runs.
- **`SharedStore`** (`dev.danielstephenson.arbor.dshlink.SharedStore`): other mods list `dsh-link` in
  `depends` or `optional-depends` and call `context.services().lookup(SharedStore.class)` for `get`, `put`
  (optional compare-and-set version), `delete` and `list` over the `homes`, `warps`, `profiles` and
  `mod:<id>` namespaces. Calls return futures completed on a background thread.
- **Chat relay** (`chat_relay=true`): chat is posted to the API and a long-poll loop broadcasts other servers'
  messages as `[server] <name> text`.

The mod writes nothing into the world; removing it leaves a world as it was.

## Safety notes

- The link token is sent only in the `Authorization` header. It is removed from any error text before that text is logged or shown, the configuration prints without it, and redirects are never followed, so it cannot be sent to another host. Use an `https://` API URL; an `http://` URL to another machine logs a warning (the token would travel unencrypted). A URL with a user name or password, or a scheme other than http(s), turns the mod off.
- Text that comes from outside (other servers' chat, error text, shared warp data) is cleaned before it is shown: control characters, the formatting prefix and invisible direction marks are dropped, and the length is capped. Replies larger than 1 MiB are ignored.
- Nothing about a player is sent until their privacy choice is agreed with the service at join, and queued events or chat of a player who opts out are discarded.
- `/warp set` never overwrites a warp: delete it first. `/warp go` refuses stored data that is not a valid place (bad dimension id, non-finite or out-of-range numbers).
- The `saved` signal is sent only after the game reports a finished save, and the save made while stopping is flushed at once.

## Build and check

Needs a JDK 25 (the game server needs Java 25) and a clone of [Arborworks/arbor](https://github.com/Arborworks/arbor) next to this repo (`../arbor`; `ARBOR_REPO=PATH` or `-ParborRepo=PATH` for another place).
The mod compiles against that checkout's `api` (composite build); no dependencies, no test framework.

```sh
JAVA_HOME=/path/to/jdk-25 ./gradlew jar        # build/libs/dsh-link.jar
JAVA_HOME=/path/to/jdk-25 ./gradlew unitTest   # JSON, queue, config, API client, retries, text cleaning, opt-out
JAVA_HOME=/path/to/jdk-25 ./check.sh           # the gate: build + unit tests + real uvicorn + real 26.3 servers
```

After the unit tests, `check.sh` runs the HTTP client against a real uvicorn (`tests/asgi_app.py`), so it needs a
Python with uvicorn: `pip install uvicorn`, or `UVICORN_PYTHON=PATH` for another interpreter. It listens on loopback
port 25620 (`UVICORN_TEST_PORT`). `ARBOR_SKIP_SERVER=1` stops after that step, without the real servers.

The real-server part runs `tests/fake_api.py` (a stdlib fake of the contract that records every request) and two real
servers (`ARBOR_PORT`, default 25605, and +1; the fake API on +2). On server `s1` a scripted client joins, sets the warp `base`,
chats, is killed and leaves; the check asserts the API received hello, status with 1 then 0 players, the
`empty` signal, join/leave/death events (no IPs), the chat message, the warp, and `stopping`. Server `s2` (same
tenant) then relays an injected chat message and a client runs `/warp go base`, which works from the data
set on `s1`; finally a client runs `/dsh privacy off` and is killed: the API receives the opt-out and no
leave, death or chat about that player. Game files are never in this repo (`MC_SERVER_JAR`, EULA via `ARBOR_EULA_FILE`, see `check.sh`).
The real-server part needs the official 26.3 server jar and an eula.txt you accepted, so on pull requests the maintainer's own runner runs it (`.github/workflows/check.yml`; that job is skipped on GitHub).

## Install

Put `dsh-link.jar` in the server's `mods/` folder next to the Arbor agent.

## License

MIT, see `LICENSE`.
