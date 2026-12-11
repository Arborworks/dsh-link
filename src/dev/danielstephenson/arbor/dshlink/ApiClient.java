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
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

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
        HttpResponse<String> r;
        try {
            r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("bad request: " + e.getMessage(), e);
        }
        Map<String, Object> json = Map.of();
        if (!r.body().isBlank()) {
            try {
                json = Json.asMap(Json.parse(r.body()));
            } catch (Json.JsonException e) {
                // a non-JSON body (a proxy's error page): treated as no body
            }
        }
        long retry = r.headers().firstValue("Retry-After").map(ApiClient::seconds).orElse(0L) * 1000L;
        return new Response(r.statusCode(), json, Json.str(json, "error", ""), retry);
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
    static String reason(IOException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
