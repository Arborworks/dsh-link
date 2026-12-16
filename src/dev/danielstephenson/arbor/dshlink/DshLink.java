package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.AdvancementEarned;
import dev.danielstephenson.arbor.api.ArborMod;
import dev.danielstephenson.arbor.api.Events;
import dev.danielstephenson.arbor.api.ModContext;
import dev.danielstephenson.arbor.api.ModInfo;
import dev.danielstephenson.arbor.api.ModLogger;
import dev.danielstephenson.arbor.api.ServerStats;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * dsh-link: links an Arbor server to Dan's Server Hosting. Uses only Arbor's public API (optional newer
 * methods are found by reflection, see {@link Reflect}); all HTTP runs on background threads.
 * Off, with one log line, unless {@code DSH_API_URL} and {@code DSH_LINK_TOKEN} are set (see {@link LinkConfig}).
 */
public final class DshLink implements ArborMod {
    @Override
    public String id() {
        return "dsh-link";
    }

    @Override
    public String version() {
        return "0.1.1";
    }

    @Override
    public void onLoad(ModContext ctx) {
        ModLogger log = ctx.logger();
        LinkConfig cfg = LinkConfig.load(ctx.config(), System.getenv());
        if (!cfg.enabled()) {
            log.info("disabled: DSH_API_URL and DSH_LINK_TOKEN are not both set (environment, config/dsh-link.properties"
                    + " or config/dsh-link.token); nothing is sent anywhere");
            return;
        }
        String badUrl = ApiClient.badUrl(cfg.apiUrl());
        if (badUrl != null) {
            log.warn("disabled: " + badUrl + "; nothing is sent anywhere");
            return;
        }
        if (ApiClient.cleartextRemote(cfg.apiUrl())) {
            log.warn("the api url is http:// to another host: the link token would travel unencrypted. Use https://.");
        }
        GameState state = new GameState();
        MainThread main = new MainThread(log);
        int[] max = {readMaxPlayers()};
        LinkService link = new LinkService(cfg, new ApiClient(cfg.apiUrl(), cfg.token()), state, log,
                () -> hello(ctx), () -> max[0]);
        
        Privacy privacy = new Privacy(ctx, main, link);
        HttpSharedStore store = new HttpSharedStore(link, privacy::optedOut);
        ctx.services().provide(SharedStore.class, store);

        Events ev = ctx.events();
        ev.onServerStarted(s -> link.start());
        ev.onTick(s -> {
            state.tick();
            main.drain();
        });
        privacy.register();
        ev.onPlayerJoin(p -> {
            state.joined(p.uuid());
            privacy.onJoin(p.uuid(), () -> {
                if (privacy.allowed(p.uuid())) {
                    link.event("join", p.uuid(), p.name(), "");
                }
            });
        });
        ev.onPlayerLeave(p -> {
            boolean wasLast = state.left(p.uuid());
            if (privacy.allowed(p.uuid())) {
                link.event("leave", p.uuid(), p.name(), "");
            }
            privacy.left(p.uuid());
            if (wasLast) {
                link.signal("empty");
            }
        });
        ev.onPlayerDeath(d -> {
            if (privacy.allowed(d.player().uuid())) {
                link.event("death", d.player().uuid(), d.player().name(), d.message());
            }
        });
        ev.onChat(c -> {
            if (privacy.allowed(c.player().uuid())) {
                link.chat(c.player().uuid(), c.player().name(), c.text());
            }
        });
        ev.onServerStopping(s -> link.stopping());

        // Arbor 0.3.0 added the saved and advancement hooks and Server.stats().
        ev.onWorldSaved(w -> {
            // The event fires after the save finished, so this never claims an unfinished save. The save made
            // while stopping comes after the stopping flush: send it now, or it would never leave the queue.
            state.saved();
            link.signal("saved");
            if (w.shutdown()) {
                link.flush();
            }
        });
        ev.onAdvancement(a -> advancement(link, privacy, a));
        ev.onServerStarted(s -> {
            max[0] = s.stats().playersMax();
            ctx.scheduler().runEvery(100, () -> applyStats(state, s.stats()));
        });

        if (cfg.warps()) {
            new Warps(ctx, store, main, link, cfg.warpSetLevel()).register();
        }
        if (cfg.chatRelay()) {
            ChatRelay relay = new ChatRelay(link, main, ctx, privacy::optedOut);
            ev.onServerStarted(s -> relay.start());
            ev.onServerStopping(s -> relay.stop());
        }
        log.info("loaded: reporting to " + ApiClient.describe(cfg.apiUrl()) + " (events: join, leave, death, advancement; saved signal on"
                + "; server stats from Arbor; chat relay " + (cfg.chatRelay() ? "on" : "off") + "; warps "
                + (cfg.warps() ? "on" : "off") + ")");
    }

    private static void applyStats(GameState state, ServerStats stats) {
        state.override(stats.tps(), stats.mspt());
    }

    private static void advancement(LinkService link, Privacy privacy, AdvancementEarned event) {
        // Recipe unlocks and other hidden advancements have no title; they are not feed events, so only titled
        // advancements are sent.
        String detail = event.title() == null ? "" : event.title();
        UUID id = event.player().uuid();
        if (detail.isBlank() || !privacy.allowed(id)) {
            return;
        }
        link.event("advancement", id, event.player().name(), detail);
    }

    private static Map<String, Object> hello(ModContext ctx) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("arbor_version", ctx.arborVersion());
        m.put("game_version", ctx.gameVersion());
        List<Object> mods = new ArrayList<>();
        for (ModInfo info : ctx.modInfos()) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", info.id());
            e.put("version", info.version());
            mods.add(e);
        }
        m.put("mods", mods);
        return m;
    }

    /** {@code max-players} from server.properties in the working directory (vanilla default 20). */
    private static int readMaxPlayers() {
        Path p = Path.of("server.properties");
        try {
            if (Files.isRegularFile(p)) {
                for (String line : Files.readAllLines(p)) {
                    if (line.startsWith("max-players=")) {
                        return Integer.parseInt(line.substring("max-players=".length()).trim());
                    }
                }
            }
        } catch (IOException | NumberFormatException e) {
            // fall through to the default
        }
        return 20;
    }
}
