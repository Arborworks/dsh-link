package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ModLogger;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The link to dsh-api (contract sections 1 to 4): hello, status, signals and events. Everything runs on one
 * background thread that wakes every second; the game thread only appends to bounded queues, so nothing
 * here can slow or stop the game. Failures back off (see {@link Backoff}) with one log line per outage.
 */
public final class LinkService {
    /** What dsh-api said it wants (hello reply). */
    public record Features(boolean status, boolean events, boolean shared) {
        static final Features NONE = new Features(false, false, false);
    }

    /** One endpoint's retry state. */
    private final class Channel {
        final String name;
        final Backoff backoff = new Backoff(1_000, 5 * 60_000);
        long nextAtMs;
        boolean outage;

        Channel(String name) {
            this.name = name;
        }

        boolean due(long now) {
            return now >= nextAtMs;
        }

        void ok() {
            if (outage) {
                log.info(name + ": dsh-api reachable again");
                outage = false;
            }
            backoff.reset();
        }

        void failed(long now, String why, long minDelayMs) {
            if (!outage) {
                log.warn(name + ": " + why + "; retrying with backoff (one line per outage)");
                outage = true;
            }
            nextAtMs = now + Math.max(minDelayMs, backoff.next());
        }
    }

    static final long RECHECK_DISABLED_MS = 10 * 60_000L;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int BATCH = 50;

    private final LinkConfig cfg;
    private final ApiClient api;
    private final GameState state;
    private final ModLogger log;
    private final Supplier<Map<String, Object>> helloBody;
    private final Supplier<Integer> playersMax;
    private final BoundedQueue<Map<String, Object>> events;
    private final BoundedQueue<Map<String, Object>> signals = new BoundedQueue<>(50);
    private final BoundedQueue<Map<String, Object>> chatOut = new BoundedQueue<>(200);
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "dsh-link"));
    private final Channel hello = new Channel("hello");
    private final Channel status = new Channel("status");
    private final Channel signalCh = new Channel("signal");
    private final Channel eventCh = new Channel("events");
    private final Channel chatCh = new Channel("chat");
    private volatile Features features = Features.NONE;
    private volatile String serverId = "";
    private volatile boolean connected;
    private volatile int pollSeconds = 30;
    private long lastStatusMs;
    private long lastStatusChanges = -1;
    private Future<?> task;

    public LinkService(LinkConfig cfg, ApiClient api, GameState state, ModLogger log,
            Supplier<Map<String, Object>> helloBody, Supplier<Integer> playersMax) {
        this.cfg = cfg;
        this.api = api;
        this.state = state;
        this.log = log;
        this.helloBody = helloBody;
        this.playersMax = playersMax;
        this.events = new BoundedQueue<>(cfg.queueSize());
    }

    static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void start() {
        task = loop.scheduleWithFixedDelay(this::tickSafe, 0, 1, TimeUnit.SECONDS);
    }

    public ApiClient api() {
        return api;
    }

    public boolean connected() {
        return connected;
    }

    public Features features() {
        return features;
    }

    public String serverId() {
        return serverId;
    }

    // ---- called from the game thread: only queue appends ----

    public void event(String kind, java.util.UUID uuid, String name, String detail) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("kind", kind);
        e.put("at", Instant.now().toString());
        Map<String, Object> player = new LinkedHashMap<>();
        player.put("uuid", uuid.toString());
        player.put("name", name);
        e.put("player", player);
        e.put("detail", Untrusted.cut(detail, 256));
        events.offer(e);
    }

    /** A player opted out: nothing queued about them may still be sent. (An item already in flight cannot be recalled.) */
    public void purge(java.util.UUID uuid) {
        String id = uuid.toString();
        events.removeIf(e -> id.equals(Json.str(Json.asMap(e.get("player")), "uuid", "")));
        chatOut.removeIf(m -> id.equals(Json.str(Json.asMap(m.get("player")), "uuid", "")));
    }

    /** Sends what is queued now, waiting up to 1.5 s (server thread: only while the server is stopping). */
    public void flush() {
        try {
            loop.submit(() -> pass(System.currentTimeMillis(), true)).get(1500, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("could not flush before stopping: " + api.scrub(String.valueOf(e)));
        }
    }

    public void signal(String kind) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("kind", kind);
        s.put("at", Instant.now().toString());
        signals.offer(s);
    }

    public void chat(java.util.UUID uuid, String name, String text) {
        if (!cfg.chatRelay()) {
            return;
        }
        Map<String, Object> player = new LinkedHashMap<>();
        player.put("uuid", uuid.toString());
        player.put("name", name);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("player", player);
        m.put("text", Untrusted.cut(text, 256));
        chatOut.offer(m);
    }

    /**
     * Shutdown began: queue the signal and give the background thread up to a second and a half to send
     * everything pending. The game thread waits only in {@link #flush}: here, and after the save made while
     * stopping.
     */
    public void stopping() {
        signal("stopping");
        flush();
    }

    public void close() {
        if (task != null) {
            task.cancel(false);
        }
        loop.shutdown();
    }

    // ---- background thread ----

    private void tickSafe() {
        try {
            pass(System.currentTimeMillis(), false);
        } catch (Throwable t) {
            log.warn("link loop error: " + api.scrub(String.valueOf(t)));
        }
    }

    /** One pass; {@code force} ignores backoff timers (the final flush). */
    private void pass(long now, boolean force) {
        if (!connected) {
            if (force || !hello.due(now)) {
                return; // nothing can be sent before the first hello; the final flush does not retry it
            }
            if (!doHello(now)) {
                return;
            }
        }
        if (features.status()) {
            sendStatus(now, force);
            flushSignals(now, force);
        } else {
            signals.drain(Integer.MAX_VALUE);
        }
        if (features.events()) {
            flushEvents(now, force);
        } else {
            events.drain(Integer.MAX_VALUE);
        }
        if (features.shared() && cfg.chatRelay()) {
            flushChat(now, force);
        } else {
            chatOut.drain(Integer.MAX_VALUE);
        }
    }

    /** True if connected afterwards. */
    private boolean doHello(long now) {
        try {
            ApiClient.Response r = api.send("POST", "/v1/link/hello", withV(helloBody.get()), TIMEOUT);
            if (r.ok()) {
                Map<String, Object> f = Json.asMap(r.json().get("features"));
                features = new Features(Json.bool(f, "status", false), Json.bool(f, "events", false),
                        Json.bool(f, "shared", false));
                serverId = Json.str(r.json(), "server_id", "");
                pollSeconds = (int) Math.max(1, Math.min(3600, Json.num(r.json(), "poll_seconds", 30)));
                connected = true;
                hello.ok();
                lastStatusMs = 0;
                lastStatusChanges = -1;
                log.info("linked to dsh-api as server " + (serverId.isEmpty() ? "?" : serverId) + " (status="
                        + features.status() + ", events=" + features.events() + ", shared=" + features.shared()
                        + ", poll " + pollSeconds + " s)");
                return true;
            }
            if (r.status() == 403 && "link_disabled".equals(r.error())) {
                if (!hello.outage) {
                    log.info("dsh-link is turned off for this server in the portal; quiet, rechecking every 10 minutes");
                    hello.outage = true;
                }
                features = Features.NONE;
                hello.nextAtMs = now + RECHECK_DISABLED_MS;
                return false;
            }
            hello.failed(now, "hello answered " + r.status() + (r.error().isEmpty() ? "" : " " + r.error()), 0);
        } catch (IOException e) {
            hello.failed(now, "dsh-api unreachable (" + api.reason(e) + ")", 0);
        }
        return false;
    }

    private void sendStatus(long now, boolean force) {
        boolean changed = state.changes() != lastStatusChanges;
        long sinceMs = now - lastStatusMs;
        boolean dueByPoll = sinceMs >= pollSeconds * 1000L;
        boolean dueByChange = changed && sinceMs >= cfg.statusMinIntervalSeconds() * 1000L;
        if (!(dueByPoll || dueByChange) || !(force || status.due(now))) {
            return;
        }
        long changesAtSend = state.changes();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("v", 1);
        s.put("players_online", state.playersOnline());
        s.put("players_max", playersMax.get());
        s.put("tps", state.tps());
        s.put("mspt", state.mspt());
        s.put("uptime_s", state.uptimeSeconds());
        s.put("empty_since", state.emptySince() == null ? null : state.emptySince().toString());
        s.put("last_save", state.lastSave() == null ? null : state.lastSave().toString());
        if (post("/v1/link/status", s, status, now)) {
            lastStatusMs = now;
            lastStatusChanges = changesAtSend;
        }
    }

    private void flushSignals(long now, boolean force) {
        while (signals.size() > 0 && (force || signalCh.due(now))) {
            List<Map<String, Object>> batch = signals.drain(1);
            if (batch.isEmpty()) {
                return;
            }
            Map<String, Object> s = new LinkedHashMap<>(batch.get(0));
            s.put("v", 1);
            if (!post("/v1/link/signal", s, signalCh, now)) {
                signals.requeueFront(batch);
                return;
            }
        }
    }

    private void flushEvents(long now, boolean force) {
        while (events.size() > 0 && (force || eventCh.due(now))) {
            List<Map<String, Object>> batch = events.drain(BATCH);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("v", 1);
            body.put("events", new ArrayList<>(batch));
            if (!post("/v1/link/events", body, eventCh, now)) {
                events.requeueFront(batch);
                return;
            }
        }
    }

    private void flushChat(long now, boolean force) {
        for (int i = 0; i < 10 && chatOut.size() > 0 && (force || chatCh.due(now)); i++) {
            List<Map<String, Object>> batch = chatOut.drain(1);
            Map<String, Object> body = new LinkedHashMap<>(batch.get(0));
            body.put("v", 1);
            if (!post("/v1/link/chat", body, chatCh, now)) {
                chatOut.requeueFront(batch);
                return;
            }
        }
    }

    /**
     * POSTs and updates the channel; true if sent. A client error (400/413) drops the item (retrying cannot
     * help) and counts as sent; 403 link_disabled goes quiet; everything else backs off.
     */
    private boolean post(String path, Map<String, Object> body, Channel ch, long now) {
        try {
            ApiClient.Response r = api.send("POST", path, body, TIMEOUT);
            if (r.ok()) {
                ch.ok();
                return true;
            }
            if (r.status() == 403 && "link_disabled".equals(r.error())) {
                connected = false;
                features = Features.NONE;
                hello.nextAtMs = now + RECHECK_DISABLED_MS;
                log.info("dsh-link was turned off in the portal; quiet, rechecking every 10 minutes");
                return false;
            }
            if (r.status() == 400 || r.status() == 413 || r.status() == 403) {
                log.warn(ch.name + ": dsh-api refused a message (" + r.status() + " " + r.error() + "); dropped");
                return true;
            }
            ch.failed(now, ch.name + " answered " + r.status() + (r.error().isEmpty() ? "" : " " + r.error()),
                    r.status() == 429 ? r.retryAfterMs() : 0);
        } catch (IOException e) {
            ch.failed(now, "dsh-api unreachable (" + api.reason(e) + ")", 0);
        }
        return false;
    }

    private static Map<String, Object> withV(Map<String, Object> body) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", 1);
        m.putAll(body);
        return m;
    }

    /** For tests and the shared store: a small pool that never blocks the loop. */
    static ExecutorService pool(String name) {
        return Executors.newCachedThreadPool(r -> daemon(r, name));
    }
}
