package com.starfall.bastion.state;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * FIFO ring buffer retaining at most {@code maxDays} (default 3) 06:00 dawn snapshots.
 */
public final class DawnSnapshotRingBuffer {
    private final int maxDays;
    private final Deque<DawnSnapshot> snapshots = new ArrayDeque<>();

    public DawnSnapshotRingBuffer(int maxDays) {
        this.maxDays = Math.max(1, maxDays);
    }

    public int maxDays() {
        return maxDays;
    }

    public int size() {
        return snapshots.size();
    }

    public boolean isEmpty() {
        return snapshots.isEmpty();
    }

    /**
     * Records a dawn snapshot. If a snapshot for the same day already exists, replaces it idempotently.
     */
    public void push(DawnSnapshot snapshot) {
        if (snapshot == null) return;
        snapshots.removeIf(s -> s.dayNumber() == snapshot.dayNumber());
        snapshots.addLast(snapshot);
        while (snapshots.size() > maxDays) {
            snapshots.removeFirst();
        }
    }

    public DawnSnapshot latest() {
        return snapshots.peekLast();
    }

    public DawnSnapshot findDay(int dayNumber) {
        for (DawnSnapshot s : snapshots) {
            if (s.dayNumber() == dayNumber) return s;
        }
        return null;
    }

    public List<DawnSnapshot> listAll() {
        return List.copyOf(new ArrayList<>(snapshots));
    }

    public void clear() {
        snapshots.clear();
    }
}
