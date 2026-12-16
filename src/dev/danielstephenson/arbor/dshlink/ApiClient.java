package dev.danielstephenson.arbor.dshlink;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Blocking JSON calls to dsh-api with the bearer token. Only ever call it from background threads.
 * A reply with any HTTP status is a {@link Response}; only a failure to talk at all throws IOException.
 */
public final class ApiClient {
    /** One reply: the status, the parsed JSON object (empty if none), the error code of an error body. */
    public record Response(int status, Map<String, Object> json, String error, long retryAfterMs) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private final String base;
    private final String token;
    // HTTP/1.1 only: the JDK's default asks for an h2c upgrade on cleartext http://, which uvicorn (dsh-api)
    // does not answer, so the request body is never read and every call fails with 400.
    // Redirects are never followed: a redirect would carry the bearer token to another host.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
    /** A reply larger than this is cut off and treated as garbage (no body), so a bad server cannot fill memory. */
    static final int MAX_BODY = 1 << 20;

    public ApiClient(String baseUrl, String token) {
        this.base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = token;
    }

    /** {@code body} is encoded with {@link Json} (null for none). */
    public Response send(String method, String path, Object body, Duration timeout) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                .header("Authorization", "Bearer " + token).header("Accept", "application/json");
        if (body == null) {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(Json.encode(body), StandardCharsets.UTF_8));
        }
        HttpResponse<java.io.InputStream> r;
        String text;
        try {
            r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream in = r.body()) {
                byte[] bytes = in.readNBytes(MAX_BODY + 1);
                text = bytes.length > MAX_BODY ? "" : new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("bad request: " + scrub(e.getMessage()), e);
        }
        Map<String, Object> json = Map.of();
        if (!text.isBlank()) {
            try {
                json = Json.asMap(Json.parse(text));
            } catch (Json.JsonException e) {
                // a non-JSON body (a proxy's error page): treated as no body
            }
        }
        long retry = r.headers().firstValue("Retry-After").map(ApiClient::seconds).orElse(0L) * 1000L;
        // The error code comes from the other side: short and printable before anything logs or shows it.
        return new Response(r.statusCode(), json, Untrusted.clean(Json.str(json, "error", ""), 64), retry);
    }

    private static long seconds(String v) {
        try {
            return Math.max(0, Math.min(3600, Long.parseLong(v.trim())));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Why a call failed, for one log line: the exception's message, or its class when it has none (a refused
     *  connection from HttpClient often carries a null message). */
    String reason(IOException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : scrub(message);
    }

    /** Text that may reach a log, a player or a report: the token removed, control characters dropped, short. */
    String scrub(String s) {
        String t = s == null ? "" : s;
        if (!token.isEmpty()) {
            t = t.replace(token, "***");
        }
        return Untrusted.clean(t, 200);
    }

    /** The URL without any user info, query or fragment, for the log. */
    static String describe(String url) {
        try {
            URI u = URI.create(url.trim());
            return u.getScheme() + "://" + u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : "");
        } catch (RuntimeException e) {
            return "(unreadable url)";
        }
    }

    /** Null if the base URL may be used; otherwise why not. Only http(s) with a host and no user info. */
    static String badUrl(String url) {
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                return "the api url must start with https:// (or http:// on this machine)";
            }
            if (u.getHost() == null || u.getHost().isEmpty()) {
                return "the api url has no host";
            }
            if (u.getUserInfo() != null) {
                return "the api url must not contain a user name or password";
            }
            return null;
        } catch (RuntimeException e) {
            return "the api url cannot be read";
        }
    }

    /** True for http:// to a host other than this machine: the token would travel unencrypted. */
    static boolean cleartextRemote(String url) {
        try {
            URI u = URI.create(url.trim());
            String h = u.getHost();
            boolean local = h != null && (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1"));
            return "http".equalsIgnoreCase(u.getScheme()) && !local;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
