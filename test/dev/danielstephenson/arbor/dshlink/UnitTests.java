package dev.danielstephenson.arbor.dshlink;

import com.sun.net.httpserver.HttpServer;
import dev.danielstephenson.arbor.api.ModLogger;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Plain-main unit tests (no framework): JSON, backoff, bounded queue, API client, retry in the link service. */
public final class UnitTests {
    private static int checks;

    private UnitTests() {}

    public static void main(String[] args) throws Exception {
        json();
        backoff();
        queue();
        configDefaults();
        apiClient();
        serviceRetries();
        System.out.println("unit tests: PASS (" + checks + " checks)");
    }

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            throw new AssertionError("FAILED: " + what);
        }
    }

    static void json() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", 1);
        m.put("s", "quote\" back\\ nl\n tab\t ctl\u0001 uni\u00e9\u4e2d");
        m.put("d", 19.8);
        m.put("n", null);
        m.put("b", true);
        m.put("l", List.of(1, "x", List.of(), Map.of()));
        String text = Json.encode(m);
        check(text.startsWith("{\"v\":1,\"s\":\"quote\\\" back\\\\ nl\\n tab\\t ctl\\u0001"), "encode escapes: " + text);
        Map<String, Object> back = Json.asMap(Json.parse(text));
        check(back.get("v").equals(1L), "integers parse as Long");
        check(back.get("s").equals(m.get("s")), "string round trip");
        check(Json.dbl(back, "d", 0) == 19.8, "double round trip");
        check(back.containsKey("n") && back.get("n") == null, "null kept");
        check(Json.bool(back, "b", false), "boolean");
        check(Json.asList(back.get("l")).size() == 4, "list size");
        check(Json.encode(Double.NaN).equals("null"), "NaN encodes as null");
        check(Json.parse(" [ 1 , -2.5e1 , \"\\u0041\\/\" ] ").equals(List.of(1L, -25.0, "A/")), "whitespace, exponent, escapes");
        for (String bad : new String[] {"", "{", "{\"a\"}", "[1,]", "{\"a\":1,}", "tru", "\"abc", "[1] x", "{\"a\":\"\\q\"}", "01x", "\"\u0001\""}) {
            boolean threw = false;
            try {
                Json.parse(bad);
            } catch (Json.JsonException e) {
                threw = true;
            }
            check(threw, "rejects: " + bad);
        }
        String deep = "[".repeat(200) + "]".repeat(200);
        boolean threw = false;
        try {
            Json.parse(deep);
        } catch (Json.JsonException e) {
            threw = true;
        }
        check(threw, "depth limit");
    }

    static void backoff() {
        Backoff b = new Backoff(1000, 8000);
        check(b.next() == 1000 && b.next() == 2000 && b.next() == 4000 && b.next() == 8000 && b.next() == 8000,
                "doubles then caps");
        b.reset();
        check(b.next() == 1000 && b.failures() == 1, "reset");
        Backoff big = new Backoff(1, 60_000);
        for (int i = 0; i < 200; i++) {
            check(big.next() <= 60_000, "never above max");
        }
    }

    static void queue() {
        BoundedQueue<Integer> q = new BoundedQueue<>(3);
        for (int i = 1; i <= 5; i++) {
            q.offer(i);
        }
        check(q.size() == 3 && q.dropped() == 2, "drops oldest when full");
        List<Integer> two = q.drain(2);
        check(two.equals(List.of(3, 4)), "drains oldest first: " + two);
        q.requeueFront(two);
        check(q.drain(10).equals(List.of(3, 4, 5)), "requeue keeps order");
        q.offer(1);
        q.offer(2);
        q.offer(3);
        q.requeueFront(List.of(0));
        check(q.drain(10).equals(List.of(1, 2, 3)) && q.dropped() == 3, "requeue past capacity drops the oldest");
    }

    /** A stub dsh-api on a loopback port; records "METHOD path body". */
    static final class Stub {
        final HttpServer http;
        final List<String> seen = new CopyOnWriteArrayList<>();
        final AtomicInteger eventFailures = new AtomicInteger();

        Stub() throws IOException {
            http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/", x -> {
                String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = x.getRequestURI().getPath();
                seen.add(x.getRequestMethod() + " " + path + " " + body);
                boolean auth = "Bearer tok".equals(x.getRequestHeaders().getFirst("Authorization"));
                int code = 204;
                String reply = "";
                if (!auth) {
                    code = 401;
                    reply = "{\"v\":1,\"error\":\"unauthorized\",\"message\":\"no\"}";
                } else if (path.equals("/v1/link/hello")) {
                    code = 200;
                    reply = "{\"v\":1,\"server_id\":\"s1\",\"features\":{\"status\":true,\"events\":true,\"shared\":false},\"poll_seconds\":30}";
                } else if (path.equals("/v1/link/events") && eventFailures.getAndDecrement() > 0) {
                    code = 503;
                }
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(code, code == 204 ? -1 : bytes.length);
                if (code != 204) {
                    x.getResponseBody().write(bytes);
                }
                x.close();
            });
            http.start();
        }

        String url() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }
    }

    /** A config file that has no keys: every get returns the caller's default, as for a missing file. */
    static void configDefaults() {
        dev.danielstephenson.arbor.api.ModConfig empty = new dev.danielstephenson.arbor.api.ModConfig() {
            public String get(String key, String d) { return d; }
            public int getInt(String key, int d) { return d; }
            public boolean getBoolean(String key, boolean d) { return d; }
            public java.nio.file.Path file() { return java.nio.file.Path.of("no-such-dir", "dsh-link.properties"); }
        };
        LinkConfig cfg = LinkConfig.load(empty, Map.of());
        check(cfg.statusMinIntervalSeconds() == 11, "status_min_interval_seconds defaults to 11 (above dsh-api's 10 s bucket)");
        check(cfg.statusMinIntervalSeconds() == LinkConfig.DEFAULT_STATUS_MIN_INTERVAL_SECONDS, "default constant matches");
        check(!cfg.enabled(), "no url or token: disabled");
        check(ApiClient.reason(new IOException()).equals("IOException"), "reason: class name when no message");
        check(ApiClient.reason(new IOException("boom")).equals("boom"), "reason: message when present");
    }

    static void apiClient() throws Exception {
        Stub stub = new Stub();
        try {
            ApiClient good = new ApiClient(stub.url() + "/", "tok");
            ApiClient.Response r = good.send("POST", "/v1/link/hello", Map.of("v", 1), Duration.ofSeconds(5));
            check(r.ok() && Json.str(r.json(), "server_id", "").equals("s1"), "hello parsed");
            check(good.send("POST", "/v1/link/status", Map.of("v", 1), Duration.ofSeconds(5)).status() == 204, "204 no body");
            ApiClient.Response bad = new ApiClient(stub.url(), "wrong").send("POST", "/x", Map.of(), Duration.ofSeconds(5));
            check(bad.status() == 401 && bad.error().equals("unauthorized"), "error body parsed");
            boolean threw = false;
            try {
                new ApiClient("http://127.0.0.1:1", "tok").send("GET", "/", null, Duration.ofSeconds(2));
            } catch (IOException e) {
                threw = true;
            }
            check(threw, "unreachable throws IOException");
        } finally {
            stub.http.stop(0);
        }
    }

    static void serviceRetries() throws Exception {
        Stub stub = new Stub();
        stub.eventFailures.set(1);
        List<String> logs = new CopyOnWriteArrayList<>();
        ModLogger log = new ModLogger() {
            @Override
            public void info(String m) {
                logs.add("I " + m);
            }

            @Override
            public void warn(String m) {
                logs.add("W " + m);
            }
        };
        LinkConfig cfg = new LinkConfig(stub.url(), "tok", false, false, 2, 1, 100);
        GameState state = new GameState();
        LinkService svc = new LinkService(cfg, new ApiClient(stub.url(), "tok"), state, log,
                () -> new LinkedHashMap<>(Map.of("game_version", "26.3")), () -> 20);
        try {
            UUID id = UUID.randomUUID();
            svc.event("join", id, "Alex", "");
            svc.event("leave", id, "Alex", "");
            svc.start();
            long end = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < end && stub.seen.stream().filter(s -> s.contains("/v1/link/events")).count() < 2) {
                Thread.sleep(100);
            }
            List<String> evs = new ArrayList<>(stub.seen.stream().filter(s -> s.contains("/v1/link/events")).toList());
            check(evs.size() == 2, "one failed and one retried events post: " + evs.size());
            check(evs.get(1).contains("\"kind\":\"join\"") && evs.get(1).contains("\"kind\":\"leave\"")
                    && evs.get(1).indexOf("join") < evs.get(1).indexOf("leave"), "the retry carries both events in order");
            check(!evs.get(1).contains("\"ip\""), "no ip field");
            check(stub.seen.get(0).startsWith("POST /v1/link/hello"), "hello first");
            long warns = logs.stream().filter(l -> l.startsWith("W ")).count();
            check(warns == 1, "one warn line for the outage, got " + warns + " " + logs);
            check(logs.stream().anyMatch(l -> l.contains("reachable again")), "recovery logged");
        } finally {
            svc.close();
            stub.http.stop(0);
        }
    }
}
