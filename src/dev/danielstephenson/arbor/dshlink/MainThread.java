package dev.danielstephenson.arbor.dshlink;

import dev.danielstephenson.arbor.api.ModLogger;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Hands work from background threads back to the server thread: posted tasks run in the next ticks. */
public final class MainThread {
    private static final int PER_TICK = 100;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final ModLogger log;

    public MainThread(ModLogger log) {
        this.log = log;
    }

    /** Safe from any thread. */
    public void post(Runnable task) {
        tasks.add(task);
    }

    /** Call from the server thread (an onTick listener). */
    public void drain() {
        for (int i = 0; i < PER_TICK; i++) {
            Runnable t = tasks.poll();
            if (t == null) {
                return;
            }
            try {
                t.run();
            } catch (RuntimeException e) {
                log.warn("task failed: " + e);
            }
        }
    }
}
