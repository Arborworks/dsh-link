package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ModContext;
import dev.danielstephenson.arbor.api.ModLogger;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * Cross-server chat, receiving side: a long-poll loop on {@code GET /v1/link/chat?after=<cursor>} (contract
 * section 5) on its own thread. The first call has no cursor and only learns the current one, so a restart
 * does not replay the last 24 hours. Messages from this server itself are skipped. Sending is in
 * {@link LinkService#chat}. Runs only with {@code chat_relay=true} and the {@code shared} feature.
 */
final class ChatRelay {
    private static final Duration TIMEOUT = Duration.ofSeconds(35);
    private final LinkService link;
    private final MainThread main;
    private final ModContext ctx;
    private final ModLogger log;
    private Thread thread;

    ChatRelay(LinkService link, MainThread main, ModContext ctx) {
        this.link = link;
        this.main = main;
        this.ctx = ctx;
        this.log = ctx.logger();
    }

    void start() {
        thread = LinkService.daemon(this::loop, "dsh-link-chat");
        thread.start();
    }

    void stop() {
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void loop() {
        Backoff backoff = new Backoff(1_000, 60_000);
        String cursor = null;
        boolean outage = false;
        boolean announced = false;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!link.connected() || !link.features().shared()) {
                    Thread.sleep(2_000);
                    continue;
                }
                String path = "/v1/link/chat" + (cursor == null ? "" : "?after=" + java.net.URLEncoder.encode(cursor,
                        java.nio.charset.StandardCharsets.UTF_8));
                ApiClient.Response r = link.api().send("GET", path, null, TIMEOUT);
                if (!r.ok()) {
                    throw new IOException("chat answered " + r.status() + " " + r.error());
                }
                if (outage) {
                    log.info("chat relay: dsh-api reachable again");
                    outage = false;
                }
                backoff.reset();
                String own = link.serverId();
                if (cursor != null) {
                    for (Object o : Json.asList(r.json().get("messages"))) {
                        deliver(Json.asMap(o), own);
                    }
                } else if (!announced) {
                    log.info("chat relay started");
                    announced = true;
                }
                cursor = Json.str(r.json(), "cursor", cursor == null ? "" : cursor);
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) {
                    return; // stopping
                }
                if (!outage) {
                    log.warn("chat relay: " + e.getMessage() + "; retrying with backoff (one line per outage)");
                    outage = true;
                }
                try {
                    Thread.sleep(backoff.next());
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private void deliver(Map<String, Object> m, String own) {
        String server = Json.str(m, "server", "?");
        String text = Json.str(m, "text", "");
        String name = Json.str(Json.asMap(m.get("player")), "name", "?");
        if (text.isEmpty() || server.equals(own)) {
            return;
        }
        String line = "[" + server + "] <" + name + "> " + (text.length() > 256 ? text.substring(0, 256) : text);
        main.post(() -> ctx.server().broadcast(line));
    }
}
