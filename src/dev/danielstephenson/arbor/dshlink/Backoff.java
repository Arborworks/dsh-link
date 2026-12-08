package dev.danielstephenson.arbor.dshlink;

/** Exponential retry delays: base, 2x base, 4x base ... capped at max; {@link #reset()} after a success. */
public final class Backoff {
    private final long baseMs;
    private final long maxMs;
    private int failures;

    public Backoff(long baseMs, long maxMs) {
        if (baseMs < 1 || maxMs < baseMs) {
            throw new IllegalArgumentException("need 1 <= base <= max");
        }
        this.baseMs = baseMs;
        this.maxMs = maxMs;
    }

    /** The delay before the next attempt after one more failure. */
    public long next() {
        long delay = baseMs << Math.min(failures, 30);
        if (delay > maxMs || delay < baseMs) {
            delay = maxMs;
        }
        failures++;
        return delay;
    }

    public void reset() {
        failures = 0;
    }

    public int failures() {
        return failures;
    }
}
