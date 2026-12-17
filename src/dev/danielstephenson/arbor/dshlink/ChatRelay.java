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

    /** Most messages taken from one poll; the rest of a flood is dropped (it is only chat). */
    static final int MAX_PER_POLL = 20;
    private final java.util.function.Predicate<java.util.UUID> optedOut;

    ChatRelay(LinkService link, MainThread main, ModContext ctx, java.util.function.Predicate<java.util.UUID> optedOut) {
        this.optedOut = optedOut;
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
                    int taken = 0;
                    for (Object o : Json.asList(r.json().get("messages"))) {
                        if (taken++ >= MAX_PER_POLL) {
                            break;
                        }
                        deliver(Json.asMap(o), own);
                    }
                } else if (!announced) {
                    log.info("chat relay started");
                    announced = true;
                }
                String next = Json.str(r.json(), "cursor", cursor == null ? "" : cursor);
                cursor = next.length() > 256 ? (cursor == null ? "" : cursor) : next;
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) {
                    return; // stopping
                }
                if (!outage) {
                    log.warn("chat relay: " + link.api().scrub(String.valueOf(e.getMessage())) + "; retrying with backoff (one line per outage)");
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
        line(m, own, optedOut).ifPresent(line -> main.post(() -> ctx.server().broadcast(line)));
    }

    /**
     * The chat line to show for a message from another server, or empty to skip it. Everything in it came from
     * outside, so it is cleaned (control characters, formatting prefix, invisible marks, length). A player who
     * opted out here is skipped even if the sending side let the message through.
     */
    static java.util.Optional<String> line(Map<String, Object> m, String own,
            java.util.function.Predicate<java.util.UUID> optedOut) {
        String server = Untrusted.clean(Json.str(m, "server", "?"), 32);
        Map<String, Object> player = Json.asMap(m.get("player"));
        String text = Untrusted.clean(Json.str(m, "text", ""), 256);
        String name = Untrusted.clean(Json.str(player, "name", "?"), 32);
        if (text.isEmpty() || server.equals(own) || Json.str(m, "server", "?").equals(own)) {
            return java.util.Optional.empty();
        }
        try {
            if (optedOut.test(java.util.UUID.fromString(Json.str(player, "uuid", "")))) {
                return java.util.Optional.empty();
            }
        } catch (IllegalArgumentException e) {
            // no usable uuid: the other side's own opt-out check stands
        }
        return java.util.Optional.of("[" + (server.isEmpty() ? "?" : server) + "] <" + (name.isEmpty() ? "?" : name)
                + "> " + text);
    }
}
