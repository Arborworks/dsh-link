package dev.danielstephenson.arbor.dshlink;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/** {@link SharedStore} over dsh-api's {@code /v1/link/shared} routes. */
final class HttpSharedStore implements SharedStore {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final LinkService link;
    private final java.util.function.Predicate<java.util.UUID> optedOut;
    private final ExecutorService pool = LinkService.pool("dsh-link-shared");

    HttpSharedStore(LinkService link, java.util.function.Predicate<java.util.UUID> optedOut) {
        this.link = link;
        this.optedOut = optedOut;
    }

    @Override
    public boolean available() {
        return link.connected() && link.features().shared();
    }

    static boolean validNamespace(String ns) {
        return ns.equals("homes") || ns.equals("warps") || ns.equals("profiles")
                || (ns.startsWith("mod:") && ns.length() > 4 && ns.substring(4).matches("[a-z0-9_-]{1,64}"));
    }

    /** Profile keys are player UUIDs; a key that is not a UUID is not a player. */
    private boolean isOptedOut(String key) {
        try {
            return optedOut.test(java.util.UUID.fromString(key));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private <T> CompletableFuture<T> run(String ns, Supplier<T> call) {
        CompletableFuture<T> f = new CompletableFuture<>();
        if (!validNamespace(ns)) {
            f.completeExceptionally(new StoreException("bad_namespace", "unknown namespace " + ns));
            return f;
        }
        if (!available()) {
            f.completeExceptionally(new StoreException("unavailable", "shared data is not available on this server"));
            return f;
        }
        try {
            pool.execute(() -> {
                try {
                    f.complete(call.get());
                } catch (RuntimeException e) {
                    f.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            f.completeExceptionally(new StoreException("unavailable", "shutting down"));
        }
        return f;
    }

    private ApiClient.Response call(String method, String path, Object body) {
        try {
            return link.api().send(method, path, body, TIMEOUT);
        } catch (IOException e) {
            throw new StoreException("unavailable", "dsh-api unreachable: " + link.api().reason(e));
        }
    }

    private static StoreException failure(ApiClient.Response r) {
        String code = r.error().isEmpty() ? "http_" + r.status() : r.error();
        String message = Untrusted.clean(Json.str(r.json(), "message", "dsh-api answered " + r.status()), 200);
        return r.status() == 409 ? new VersionConflict(message) : new StoreException(code, message);
    }

    private static Versioned versioned(ApiClient.Response r) {
        return new Versioned(Json.asMap(r.json().get("value")), Json.num(r.json(), "version", 0),
                Json.str(r.json(), "updated_at", ""));
    }

    @Override
    public CompletableFuture<Optional<Versioned>> get(String ns, String key) {
        return run(ns, () -> {
            ApiClient.Response r = call("GET", "/v1/link/shared/" + enc(ns) + "/" + enc(key), null);
            if (r.status() == 404) {
                return Optional.empty();
            }
            if (!r.ok()) {
                throw failure(r);
            }
            return Optional.of(versioned(r));
        });
    }

    @Override
    public CompletableFuture<Versioned> put(String ns, String key, Map<String, Object> value, Long ifVersion) {
        if (ns.equals("profiles") && isOptedOut(key)) {
            return CompletableFuture.failedFuture(new StoreException("opted_out", "this player opted out of dsh-link"));
        }
        return run(ns, () -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("v", 1);
            body.put("value", value);
            body.put("if_version", ifVersion);
            ApiClient.Response r = call("PUT", "/v1/link/shared/" + enc(ns) + "/" + enc(key), body);
            if (!r.ok()) {
                throw failure(r);
            }
            return versioned(r);
        });
    }

    @Override
    public CompletableFuture<Boolean> delete(String ns, String key) {
        return run(ns, () -> {
            ApiClient.Response r = call("DELETE", "/v1/link/shared/" + enc(ns) + "/" + enc(key), null);
            if (r.status() == 404) {
                return false;
            }
            if (!r.ok()) {
                throw failure(r);
            }
            return true;
        });
    }

    @Override
    public CompletableFuture<List<KeyInfo>> list(String ns, String prefix, int limit) {
        return run(ns, () -> {
            String path = "/v1/link/shared/" + enc(ns) + "?prefix=" + enc(prefix) + "&limit=" + Math.max(1, Math.min(limit, 1000));
            ApiClient.Response r = call("GET", path, null);
            if (!r.ok()) {
                throw failure(r);
            }
            List<KeyInfo> keys = new ArrayList<>();
            for (Object o : Json.asList(r.json().get("keys"))) {
                if (o instanceof String s) {
                    keys.add(new KeyInfo(s, 0));
                } else {
                    Map<String, Object> m = Json.asMap(o);
                    if (m.get("key") instanceof String k) {
                        keys.add(new KeyInfo(k, Json.num(m, "version", 0)));
                    }
                }
            }
            return keys;
        });
    }
}
