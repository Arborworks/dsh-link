package dev.danielstephenson.arbor.dshlink;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** A thread-safe queue with a fixed capacity that drops its oldest entries instead of blocking or growing. */
public final class BoundedQueue<T> {
    private final int capacity;
    private final ArrayDeque<T> items = new ArrayDeque<>();
    private long dropped;

    public BoundedQueue(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be at least 1");
        }
        this.capacity = capacity;
    }

    /** Adds at the tail; if the queue is full the oldest entry is dropped. Never blocks. */
    public synchronized void offer(T item) {
        items.addLast(item);
        trim();
    }

    /** Removes and returns up to {@code max} entries, oldest first. */
    public synchronized List<T> drain(int max) {
        List<T> out = new ArrayList<>(Math.min(max, items.size()));
        while (out.size() < max && !items.isEmpty()) {
            out.add(items.pollFirst());
        }
        return out;
    }

    /** Puts entries back at the head, in their original order (after a failed send); capacity still applies. */
    public synchronized void requeueFront(List<T> batch) {
        for (int i = batch.size() - 1; i >= 0; i--) {
            items.addFirst(batch.get(i));
        }
        trim();
    }

    /** Removes every entry the test accepts; returns how many went. */
    public synchronized int removeIf(java.util.function.Predicate<T> test) {
        int before = items.size();
        items.removeIf(test);
        return before - items.size();
    }

    private void trim() {
        while (items.size() > capacity) {
            items.pollFirst();
            dropped++;
        }
    }

    public synchronized int size() {
        return items.size();
    }

    /** How many entries were dropped for lack of room, since the start. */
    public synchronized long dropped() {
        return dropped;
    }
}
