package dev.danielstephenson.arbor.dshlink;

import java.time.Duration;
import java.util.Map;

/** Runs {@link ApiClient} against a REAL uvicorn (the URL in DSH_LINK_UVICORN_URL, started by
 *  scripts/run-uvicorn-client-test.sh). Plain main; exits non-zero on the first failed check. */
public final class UvicornClientTest {
    private UvicornClientTest() {}

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.err.println("FAIL: " + what);
            System.exit(1);
        }
        System.out.println("ok: " + what);
    }

    public static void main(String[] args) throws Exception {
        String url = System.getenv("DSH_LINK_UVICORN_URL");
        if (url == null || url.isBlank()) {
            System.err.println("set DSH_LINK_UVICORN_URL (use scripts/run-uvicorn-client-test.sh)");
            System.exit(2);
        }
        ApiClient api = new ApiClient(url, "tok");
        Duration t = Duration.ofSeconds(5);
        ApiClient.Response post = api.send("POST", "/v1/link/hello", Map.of("v", 1, "name", "s1"), t);
        check(post.status() == 200, "POST with a body returns 200 (got " + post.status() + ")");
        check("POST".equals(post.json().get("method")), "POST reached the app");
        check(post.json().get("body") instanceof Map<?, ?> m && Integer.valueOf(1).equals(((Number) m.get("v")).intValue()),
                "the JSON request body arrived intact");
        ApiClient.Response put = api.send("PUT", "/v1/link/shared/homes/k", Map.of("value", "x"), t);
        check(put.status() == 200 && "PUT".equals(put.json().get("method")), "PUT with a body returns 200");
        ApiClient.Response get = api.send("GET", "/v1/link/chat?after=0", null, t);
        check(get.status() == 200 && "/v1/link/chat".equals(get.json().get("path")), "GET without a body returns 200");
        ApiClient.Response bad = new ApiClient(url, "wrong").send("POST", "/x", Map.of(), t);
        check(bad.status() == 401 && "unauthorized".equals(bad.error()), "401 error body parsed");
        System.out.println("UvicornClientTest: PASS");
    }
}
