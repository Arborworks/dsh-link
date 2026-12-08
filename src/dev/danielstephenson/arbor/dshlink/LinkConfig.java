package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ModConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Settings. {@code DSH_API_URL} and {@code DSH_LINK_TOKEN} come from the environment (the pod gets
 * them from the chart), else from {@code config/dsh-link.properties} ({@code api_url}, {@code token}),
 * else the token from the file {@code config/dsh-link.token}. Without both, dsh-link is off.
 */
public record LinkConfig(String apiUrl, String token, boolean chatRelay, boolean warps, int warpSetLevel,
        int statusMinIntervalSeconds, int queueSize) {

    public boolean enabled() {
        return !apiUrl.isEmpty() && !token.isEmpty();
    }

    public static LinkConfig load(ModConfig file, Map<String, String> env) {
        // Ask for every key (so the loader writes a complete default file), then let the environment win.
        String url = file.get("api_url", "");
        String token = file.get("token", "");
        boolean chat = file.getBoolean("chat_relay", false);
        boolean warps = file.getBoolean("warps", true);
        int warpLevel = file.getInt("warp_set_level", 2);
        int minStatus = file.getInt("status_min_interval_seconds", 10);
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
