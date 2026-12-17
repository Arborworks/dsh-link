package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ModConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Settings. {@code DSH_API_URL} and {@code DSH_LINK_TOKEN} come from the environment (set by the
 * hosting platform), else from {@code config/dsh-link.properties} ({@code api_url}, {@code token}),
 * else the token from the file {@code config/dsh-link.token}. Without both, dsh-link is off.
 */
public record LinkConfig(String apiUrl, String token, boolean chatRelay, boolean warps, int warpSetLevel,
        int statusMinIntervalSeconds, int queueSize) {

    static final int DEFAULT_STATUS_MIN_INTERVAL_SECONDS = 11;

    public boolean enabled() {
        return !apiUrl.isEmpty() && !token.isEmpty();
    }

    /** A token is one run of visible ASCII; anything else (a pasted newline, a space) would break the header. */
    static boolean tokenShapeOk(String token) {
        return token.chars().allMatch(c -> c > 0x20 && c < 0x7f);
    }

    /** The record's text form never contains the token (it would otherwise reach any log line that prints it). */
    @Override
    public String toString() {
        return "LinkConfig[apiUrl=" + ApiClient.describe(apiUrl) + ", token=" + (token.isEmpty() ? "(none)" : "(set)")
                + ", chatRelay=" + chatRelay + ", warps=" + warps + "]";
    }

    public static LinkConfig load(ModConfig file, Map<String, String> env) {
        // Ask for every key (so the loader writes a complete default file), then let the environment win.
        String url = file.get("api_url", "");
        String token = file.get("token", "");
        boolean chat = file.getBoolean("chat_relay", false);
        boolean warps = file.getBoolean("warps", true);
        int warpLevel = file.getInt("warp_set_level", 2);
        // 11 s, not 10: dsh-api's status bucket is 1 call per 10 s with burst 1 (link.py "status": (0.1, 1)),
        // so a change-triggered status sent exactly 10 s after the last can arrive just before the bucket
        // refills and draw a 429 plus a backoff. The 1 s margin avoids that. (Not clamped: the real-server
        // check, scripts/run-dsh-link-test.sh, deliberately sets 1 against a fake API.)
        int minStatus = file.getInt("status_min_interval_seconds", DEFAULT_STATUS_MIN_INTERVAL_SECONDS);
        int queue = file.getInt("queue_size", 1000);
        String envUrl = env.getOrDefault("DSH_API_URL", "").trim();
        String envToken = env.getOrDefault("DSH_LINK_TOKEN", "").trim();
        if (!envUrl.isEmpty()) {
            url = envUrl;
        }
        if (!envToken.isEmpty()) {
            token = envToken;
        }
        if (token.isEmpty()) {
            token = readTokenFile(file.file().resolveSibling("dsh-link.token"));
        }
        if (!tokenShapeOk(token.trim())) {
            token = ""; // unusable as a header value; the mod stays off rather than printing it
        }
        return new LinkConfig(url.trim(), token.trim(), chat, warps, warpLevel,
                Math.max(1, minStatus), Math.max(10, queue));
    }

    private static String readTokenFile(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8).trim() : "";
        } catch (IOException e) {
            return "";
        }
    }
}
