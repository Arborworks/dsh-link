package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.CommandSender;
import dev.danielstephenson.arbor.api.ArgType;
import dev.danielstephenson.arbor.api.DataStore;
import dev.danielstephenson.arbor.api.ModContext;
import dev.danielstephenson.arbor.api.ModLogger;
import dev.danielstephenson.arbor.api.Player;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * Per-player opt-out: {@code /dsh privacy off|on|status}. An opted-out player is only ever part of the
 * anonymous counts: no join, leave, death or advancement events, no chat relay, no writes to the shared
 * {@code profiles} namespace. The choice is kept in a local side file (so it holds while dsh-api is
 * unreachable and is applied at once) and sent to {@code PUT /v1/link/players/{uuid}/privacy}; on join the
 * mod re-sends a local opt-out, or reads the API's value, so the tenant's servers agree.
 */
final class Privacy {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PREFIX = "privacy.";
    private final Set<UUID> out = ConcurrentHashMap.newKeySet();
    private final Set<UUID> syncing = ConcurrentHashMap.newKeySet();
    private final DataStore store;
    private final MainThread main;
    private final LinkService link;
    private final ModLogger log;
    private final ModContext ctx;
    private final ExecutorService pool = LinkService.pool("dsh-link-privacy");

    Privacy(ModContext ctx, MainThread main, LinkService link) {
        this.ctx = ctx;
        this.store = ctx.serverData();
        this.main = main;
        this.link = link;
        this.log = ctx.logger();
        for (String k : store.keys()) {
            if (k.startsWith(PREFIX) && "out".equals(store.get(k, ""))) {
                try {
                    out.add(UUID.fromString(k.substring(PREFIX.length())));
                } catch (IllegalArgumentException e) {
                    // not ours
                }
            }
        }
    }

    boolean optedOut(UUID id) {
        return out.contains(id);
    }

    /**
     * May anything about this player be sent? Not if opted out, and not while the join check with dsh-api
     * is still running (the player may have opted out on another of the tenant's servers).
     */
    boolean allowed(UUID id) {
        return !out.contains(id) && !syncing.contains(id);
    }

    /** Server thread only: the player left, so the join check no longer matters. */
    void left(UUID id) {
        syncing.remove(id);
    }

    /** Server thread only (persists). */
    private void remember(UUID id, boolean optOut) {
        if (optOut) {
            out.add(id);
            store.set(PREFIX + id, "out");
            link.purge(id);
        } else {
            out.remove(id);
            store.remove(PREFIX + id);
        }
    }

    void register() {
        ctx.commands().command("dsh").argument("topic", ArgType.WORD).optionalArgument("value", ArgType.WORD)
                .executes(this::command);
    }

    private void command(CommandSender sender) {
        String topic = sender.args().string("topic").toLowerCase(Locale.ROOT);
        String value = sender.args().has("value") ? sender.args().string("value").toLowerCase(Locale.ROOT) : "status";
        Optional<Player> who = sender.player();
        if (!topic.equals("privacy") || who.isEmpty() || !Set.of("on", "off", "status").contains(value)) {
            sender.reply(who.isEmpty() ? "Only players have a privacy setting."
                    : "Usage: /dsh privacy off | on | status");
            return;
        }
        UUID id = who.get().uuid();
        boolean optedOut = optedOut(id);
        if (value.equals("status")) {
            sender.reply(optedOut ? "Privacy: OFF for you. dsh-link sends nothing about you except anonymous player counts."
                    : "Privacy: ON. Your joins, leaves, deaths and chat may be shared with your server's dashboard"
                    + " and linked servers. Use /dsh privacy off to opt out.");
            return;
        }
        boolean wantOut = value.equals("off");
        remember(id, wantOut);
        log.info("privacy: " + who.get().name() + (wantOut ? " opted out of dsh-link events and chat relay"
                : " opted back in"));
        sender.reply(wantOut ? "Opted out: you are now only counted anonymously. Events about you are no longer sent."
                : "Opted back in.");
        if (link.connected()) {
            put(id, wantOut, msg -> main.post(() -> ctx.server().player(id).ifPresent(p -> p.sendMessage(msg))));
        } else {
            log.info("privacy: dsh-api not reachable; the choice holds locally and is sent at your next join");
        }
    }

    private void put(UUID id, boolean optOut, Consumer<String> then) {
        try {
            pool.execute(() -> {
                try {
                    Map<String, Object> body = new java.util.LinkedHashMap<>();
                    body.put("v", 1);
                    body.put("opt_out", optOut);
                    ApiClient.Response r = link.api().send("PUT", "/v1/link/players/" + id + "/privacy", body, TIMEOUT);
                    if (!r.ok()) {
                        then.accept("dsh-api answered " + r.status() + "; your choice holds on this server.");
                    }
                } catch (IOException e) {
                    then.accept("dsh-api is not reachable; your choice holds on this server and is re-sent at your next join.");
                }
            });
        } catch (RejectedExecutionException e) {
            // shutting down
        }
    }

    /**
     * At join: before anything about the player is sent, agree with dsh-api. {@code after} runs on the server
     * thread with the final state (immediately with the local state if dsh-api cannot be asked).
     */
    void onJoin(UUID id, Runnable afterSync) {
        if (!link.connected()) {
            afterSync.run();
            return;
        }
        syncing.add(id);
        Runnable after = () -> {
            if (syncing.remove(id)) { // false: the player already left; nothing about them is sent
                afterSync.run();
            }
        };
        boolean localOut = optedOut(id);
        try {
            pool.execute(() -> runSync(() -> {
                try {
                    if (localOut) {
                        Map<String, Object> body = new java.util.LinkedHashMap<>();
                        body.put("v", 1);
                        body.put("opt_out", true);
                        link.api().send("PUT", "/v1/link/players/" + id + "/privacy", body, TIMEOUT);
                    } else {
                        ApiClient.Response r = link.api().send("GET", "/v1/link/players/" + id + "/privacy", null, TIMEOUT);
                        if (r.ok() && Json.bool(r.json(), "opt_out", false)) {
                            main.post(() -> remember(id, true));
                        }
                    }
                } catch (IOException e) {
                    // offline: the local state stands
                }
            }, main::post, after));
        } catch (RejectedExecutionException e) {
            after.run();
        }
    }

    /**
     * Runs the join check, then always hands {@code after} to the server thread, also when the check throws
     * something unexpected: otherwise the player would stay "syncing" and nothing about them would ever be sent.
     */
    static void runSync(Runnable check, java.util.function.Consumer<Runnable> post, Runnable after) {
        try {
            check.run();
        } catch (RuntimeException e) {
            // the check failed: the local state stands, like an unreachable API
        } finally {
            post.accept(after);
        }
    }
}
