package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ArborMod;
import dev.danielstephenson.arbor.api.Events;
import dev.danielstephenson.arbor.api.ModContext;
import dev.danielstephenson.arbor.api.ModInfo;
import dev.danielstephenson.arbor.api.ModLogger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
        return "0.1.0";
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
                if (!privacy.optedOut(p.uuid())) {
                    link.event("join", p.uuid(), p.name(), "");
                }
            });
        });
        ev.onPlayerLeave(p -> {
            boolean wasLast = state.left(p.uuid());
            if (!privacy.optedOut(p.uuid())) {
                link.event("leave", p.uuid(), p.name(), "");
            }
            if (wasLast) {
                link.signal("empty");
            }
        });
        ev.onPlayerDeath(d -> {
            if (!privacy.optedOut(d.player().uuid())) {
                link.event("death", d.player().uuid(), d.player().name(), d.message());
            }
        });
        ev.onChat(c -> {
            if (!privacy.optedOut(c.player().uuid())) {
                link.chat(c.player().uuid(), c.player().name(), c.text());
            }
        });
        ev.onServerStopping(s -> link.stopping());

        // Arbor additions that may not exist in this loader yet (lane "hooks"): found by name, else skipped.
        boolean saved = Reflect.listen(ev, "onWorldSaved", o -> {
            state.saved();
            link.signal("saved");
        });
        boolean adv = Reflect.listen(ev, "onAdvancement", o -> advancement(link, privacy, o));
        boolean hasStats = Reflect.hasStats();
        ev.onServerStarted(s -> {
            Optional<Object> st = Reflect.stats(s);
            st.flatMap(o -> Reflect.number(o, "playersMax", "maxPlayers")).ifPresent(v -> max[0] = v.intValue());
            if (hasStats) {
                ctx.scheduler().runEvery(100, () -> Reflect.stats(s).ifPresent(o -> applyStats(state, o)));
            }
        });

        if (cfg.warps()) {
            new Warps(ctx, store, main, link, cfg.warpSetLevel()).register();
        }
        if (cfg.chatRelay()) {
            ChatRelay relay = new ChatRelay(link, main, ctx);
            ev.onServerStarted(s -> relay.start());
            ev.onServerStopping(s -> relay.stop());
        }
        log.info("loaded: reporting to " + cfg.apiUrl() + " (events: join, leave, death" + (adv ? ", advancement" : "")
                + "; saved signal " + (saved ? "on" : "unavailable in this Arbor") + "; server stats "
                + (hasStats ? "from Arbor" : "measured from ticks") + "; chat relay "
                + (cfg.chatRelay() ? "on" : "off") + "; warps " + (cfg.warps() ? "on" : "off") + ")");
    }

    private static void applyStats(GameState state, Object stats) {
        // TODO(lane A): confirm accessor names once Server.stats() is on Arbor main; these are probed by name.
        Optional<Double> tps = Reflect.number(stats, "tps", "ticksPerSecond");
        Optional<Double> mspt = Reflect.number(stats, "mspt", "msPerTick", "averageTickMs");
        if (tps.isPresent() || mspt.isPresent()) {
            state.override(tps.orElse(null), mspt.orElse(null));
        }
    }

    private static void advancement(LinkService link, Privacy privacy, Object event) {
        // Arbor's AdvancementEarned(player, advancementId, title). Recipe unlocks and other hidden advancements
        // have no title; they are not feed events, so only titled advancements are sent.
        Optional<Object> player = Reflect.call(event, "player");
        if (player.isEmpty()) {
            return;
        }
        Object uuid = Reflect.call(player.get(), "uuid").orElse(null);
        Object name = Reflect.call(player.get(), "name").orElse(null);
        if (!(uuid instanceof java.util.UUID id) || name == null) {
            return;
        }
        String detail = Reflect.call(event, "title").map(String::valueOf).orElse("");
        if (detail.isBlank() || privacy.optedOut(id)) {
            return;
        }
        link.event("advancement", id, String.valueOf(name), detail);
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
