package com.starfall.bastion.client;

import com.starfall.bastion.network.SyncDownedStatePayload;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Pure data holder for synced downed player UUIDs on the client (safe to reference on both sides).
 */
public final class StarfallDownedClientState {
    private static volatile Set<UUID> downedUuids = Set.of();

    private StarfallDownedClientState() {}

    public static void applyPayload(SyncDownedStatePayload payload) {
        if (payload == null || payload.downedUuids() == null) {
            downedUuids = Set.of();
            return;
        }
        Set<UUID> next = new HashSet<>();
        for (String s : payload.downedUuids()) {
            try {
                next.add(UUID.fromString(s));
            } catch (IllegalArgumentException ignored) {
            }
        }
        downedUuids = Collections.unmodifiableSet(next);
    }

    public static boolean isDowned(UUID uuid) {
        return uuid != null && downedUuids.contains(uuid);
    }

    public static void clear() {
        downedUuids = Set.of();
    }
}
