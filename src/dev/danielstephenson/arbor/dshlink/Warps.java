package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.CommandSender;
import dev.danielstephenson.arbor.api.ArgType;
import dev.danielstephenson.arbor.api.Location;
import dev.danielstephenson.arbor.api.ModContext;
import dev.danielstephenson.arbor.api.ModLogger;
import dev.danielstephenson.arbor.api.Player;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code /warp set|go|list|del}: named locations in the shared {@code warps} namespace, so every one of the
 * tenant's servers sees the same list. Coordinates are applied on the server where {@code /warp go} runs
 * (the servers are expected to share a world layout; the warp records which server set it).
 */
final class Warps {
    static final String NAMESPACE = "warps";
    private static final String NAME_RULE = "[a-z0-9_-]{1,32}";
    private final ModContext ctx;
    private final SharedStore store;
    private final MainThread main;
    private final LinkService link;
    private final int manageLevel;
    private final ModLogger log;

    Warps(ModContext ctx, SharedStore store, MainThread main, LinkService link, int manageLevel) {
        this.ctx = ctx;
        this.store = store;
        this.main = main;
        this.link = link;
        this.manageLevel = manageLevel;
        this.log = ctx.logger();
    }

    void register() {
        ctx.commands().command("warp").argument("action", ArgType.WORD).optionalArgument("name", ArgType.WORD)
                .executes(this::run);
    }

    private void run(CommandSender sender) {
        String action = sender.args().string("action").toLowerCase(java.util.Locale.ROOT);
        String name = sender.args().has("name") ? sender.args().string("name").toLowerCase(java.util.Locale.ROOT) : "";
        if (!store.available()) {
            sender.reply("Shared warps are not available (dsh-link is not connected, or shared data is off).");
            return;
        }
        switch (action) {
            case "list" -> list(sender);
            case "go" -> go(sender, name);
            case "set" -> set(sender, name);
            case "del" -> del(sender, name);
            default -> sender.reply("Usage: /warp set <name> | go <name> | list | del <name>");
        }
    }

    private boolean checkName(CommandSender sender, String name) {
        if (!name.matches(NAME_RULE)) {
            sender.reply("A warp name is 1 to 32 characters: letters, digits, '_' or '-'.");
            return false;
        }
        return true;
    }

    private boolean manager(CommandSender sender) {
        if (!sender.hasPermission(manageLevel)) {
            sender.reply("You may not do that (needs operator level " + manageLevel + ").");
            return false;
        }
        return true;
    }

    /** Runs the reply on the server thread, whatever thread the future finished on. */
    private void replyLater(UUID who, String message) {
        main.post(() -> {
            Optional<Player> p = ctx.server().player(who);
            if (p.isPresent()) {
                p.get().sendMessage(message);
            }
        });
    }

    private void set(CommandSender sender, String name) {
        if (!manager(sender) || !checkName(sender, name)) {
            return;
        }
        Optional<Player> who = sender.player();
        if (who.isEmpty()) {
            sender.reply("Only players can set a warp (it uses where you stand).");
            return;
        }
        Player p = who.get();
        Location at = p.location();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("server", link.serverId());
        value.put("dimension", at.dimension());
        value.put("x", at.x());
        value.put("y", at.y());
        value.put("z", at.z());
        value.put("yaw", (double) at.yaw());
        value.put("pitch", (double) at.pitch());
        value.put("by_uuid", p.uuid().toString());
        value.put("by_name", p.name());
        value.put("at", Instant.now().toString());
        UUID id = p.uuid();
        if (!Untrusted.validCoordinates(at.x(), at.y(), at.z()) || !Untrusted.validDimension(at.dimension())) {
            sender.reply("This place cannot be saved as a warp.");
            return;
        }
        // if_version 0 means "only if no warp has this name": two managers setting the same name cannot silently
        // overwrite each other, and an existing warp is only replaced after /warp del.
        store.put(NAMESPACE, name, value, 0L).whenComplete((v, err) -> {
            if (cause(err) instanceof SharedStore.VersionConflict) {
                replyLater(id, "A warp called " + name + " already exists. Use /warp del " + name + " first.");
            } else if (err != null) {
                replyLater(id, "Could not save the warp: " + reason(err));
                log.info("warp " + name + " not saved: " + reason(err));
            } else {
                replyLater(id, "Warp " + name + " set at " + at + " (shared, version " + v.version() + ").");
                log.info("warp " + name + " set by " + p.name() + " at " + at + " (version " + v.version() + ")");
            }
        });
    }

    private void go(CommandSender sender, String name) {
        if (!checkName(sender, name)) {
            return;
        }
        Optional<Player> who = sender.player();
        if (who.isEmpty()) {
            sender.reply("Only players can warp.");
            return;
        }
        UUID id = who.get().uuid();
        store.get(NAMESPACE, name).whenComplete((v, err) -> main.post(() -> {
            Optional<Player> p = ctx.server().player(id);
            if (p.isEmpty()) {
                return;
            }
            if (err != null) {
                p.get().sendMessage("Could not read the warp: " + reason(err));
            } else if (v.isEmpty()) {
                p.get().sendMessage("There is no warp called " + name + ".");
            } else {
                Map<String, Object> m = v.get().value();
                Location to = destination(m).orElse(null);
                if (to == null) {
                    p.get().sendMessage("The warp " + name + " has no safe destination data; nothing was done.");
                    log.warn("warp " + name + " ignored: its stored data is not a valid location");
                } else if (p.get().teleport(to)) {
                    p.get().sendActionBar("Warped to " + name);
                    log.info(p.get().name() + " warped to " + name + " (set on server "
                            + Untrusted.clean(Json.str(m, "server", "?"), 32) + ") at " + to);
                } else {
                    p.get().sendMessage("The game refused the warp (is " + to.dimension() + " missing here?).");
                }
            }
        }));
    }

    private void list(CommandSender sender) {
        Optional<Player> who = sender.player();
        UUID id = who.map(Player::uuid).orElse(null);
        store.list(NAMESPACE, "", 100).whenComplete((keys, err) -> main.post(() -> {
            String text = err != null ? "Could not list warps: " + reason(err)
                    : keys.isEmpty() ? "No warps yet."
                    : "Warps: " + keys.stream().map(SharedStore.KeyInfo::key).filter(k -> k.matches(NAME_RULE)).collect(Collectors.joining(", "));
            if (id == null) {
                log.info(text);
            } else {
                ctx.server().player(id).ifPresent(p -> p.sendMessage(text));
            }
        }));
        if (id == null) {
            sender.reply("Listing warps (see the log).");
        }
    }

    private void del(CommandSender sender, String name) {
        if (!manager(sender) || !checkName(sender, name)) {
            return;
        }
        UUID id = sender.player().map(Player::uuid).orElse(null);
        store.delete(NAMESPACE, name).whenComplete((deleted, err) -> main.post(() -> {
            String text = err != null ? "Could not delete: " + reason(err)
                    : deleted ? "Warp " + name + " deleted." : "There is no warp called " + name + ".";
            if (id == null) {
                log.info(text);
            } else {
                ctx.server().player(id).ifPresent(p -> p.sendMessage(text));
            }
        }));
        if (id == null) {
            sender.reply("Deleting warp (see the log).");
        }
    }

    /**
     * The place a stored warp names, or empty if it is not a usable one: the dimension id must be well formed,
     * every number finite and inside what the world can hold. (Whether the dimension exists on this server is
     * the game's answer: teleport returns false.) The player is never sent anywhere on bad data.
     */
    static Optional<Location> destination(Map<String, Object> m) {
        if (!(m.get("x") instanceof Number) || !(m.get("y") instanceof Number) || !(m.get("z") instanceof Number)) {
            return Optional.empty();
        }
        String dim = Json.str(m, "dimension", Location.OVERWORLD);
        double x = Json.dbl(m, "x", 0);
        double y = Json.dbl(m, "y", 0);
        double z = Json.dbl(m, "z", 0);
        double yaw = Json.dbl(m, "yaw", 0);
        double pitch = Json.dbl(m, "pitch", 0);
        if (!Untrusted.validDimension(dim) || !Untrusted.validCoordinates(x, y, z)
                || !Double.isFinite(yaw) || !Double.isFinite(pitch)) {
            return Optional.empty();
        }
        return Optional.of(new Location(dim, x, y, z, (float) (((yaw % 360) + 360) % 360),
                (float) Math.max(-90, Math.min(90, pitch))));
    }

    private static Throwable cause(Throwable t) {
        return t instanceof java.util.concurrent.CompletionException && t.getCause() != null ? t.getCause() : t;
    }

    private static String reason(Throwable t) {
        if (t == null) {
            return "";
        }
        Throwable c = cause(t);
        return Untrusted.clean(c.getMessage() == null ? c.toString() : c.getMessage(), 200);
    }
}
