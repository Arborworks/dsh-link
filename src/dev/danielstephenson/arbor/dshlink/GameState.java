package dev.danielstephenson.arbor.dshlink;

import java.time.Instant;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** What the status message reports, kept up to date from game events; read from the background thread. */
public final class GameState {
    private final Set<UUID> online = ConcurrentHashMap.newKeySet();
    private final AtomicLong changes = new AtomicLong();
    private final Instant started = Instant.now();
    private volatile Instant emptySince = started;
    private volatile Instant lastSave;
    private volatile double tps = 20.0;
    private volatile double mspt = 50.0;
    private volatile boolean external;
    private long ticks;
    private long windowStartNanos = System.nanoTime();

    public void joined(UUID id) {
        if (online.add(id)) {
            emptySince = null;
            changes.incrementAndGet();
        }
    }

    /** True if that was the last player. */
    public boolean left(UUID id) {
        if (!online.remove(id)) {
            return false;
        }
        changes.incrementAndGet();
        if (online.isEmpty()) {
            emptySince = Instant.now();
            return true;
        }
        return false;
    }

    public int playersOnline() {
        return online.size();
    }

    /** Bumped on every join and leave: the status sender sends early when it moved. */
    public long changes() {
        return changes.get();
    }

    public Instant emptySince() {
        return emptySince;
    }

    public Instant lastSave() {
        return lastSave;
    }

    public void saved() {
        lastSave = Instant.now();
    }

    public long uptimeSeconds() {
        return Math.max(0, Instant.now().getEpochSecond() - started.getEpochSecond());
    }

    /**
     * Called once per server tick (server thread). Arbor reports only the start of each tick, so the
     * fallback measures the mean interval between tick starts over 100 ticks: tps is capped at 20, and
     * mspt is that interval (about 50 when the server keeps up), not the work done inside a tick.
     */
    public void tick() {
        if (external || ++ticks % 100 != 0) {
            return;
        }
        long now = System.nanoTime();
        double ms = (now - windowStartNanos) / 1_000_000.0 / 100.0;
        windowStartNanos = now;
        if (ms > 0) {
            mspt = Math.round(ms * 10.0) / 10.0;
            tps = Math.min(20.0, Math.round(1000.0 / ms * 10.0) / 10.0);
        }
    }

    /** Values from Arbor's own server stats, when it has them; null keeps the measured one. */
    public void override(Double tpsValue, Double msptValue) {
        external = true;
        if (tpsValue != null) {
            tps = tpsValue;
        }
        if (msptValue != null) {
            mspt = msptValue;
        }
    }

    public double tps() {
        return tps;
    }

    public double mspt() {
        return mspt;
    }
}
