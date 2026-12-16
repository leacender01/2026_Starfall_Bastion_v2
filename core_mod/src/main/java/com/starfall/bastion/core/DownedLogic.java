package com.starfall.bastion.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pure-Java state machine for 75s downed crawl, 0-cost teammate/AI-medic revive,
 * Shift+RightClick shoulder carry, and solo self-revive injector cooldowns.
 */
public final class DownedLogic {
    public static final class DownedRecord {
        public final UUID playerUuid;
        public int bleedoutTicksRemaining;
        public float reviveProgress;
        public UUID carrierUuid;
        public int x;
        public int y;
        public int z;

        public DownedRecord(UUID playerUuid, int bleedoutTicksRemaining, int x, int y, int z) {
            this.playerUuid = playerUuid;
            this.bleedoutTicksRemaining = Math.max(1, bleedoutTicksRemaining);
            this.reviveProgress = 0.0f;
            this.carrierUuid = null;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public enum TickOutcome {
        NONE,
        STILL_DOWNED,
        BLEEDOUT_EXPIRED
    }

    private final Map<UUID, DownedRecord> downedMap = new LinkedHashMap<>();
    private final Map<UUID, Long> selfReviveCooldownUntilTick = new LinkedHashMap<>();

    public boolean isDowned(UUID playerUuid) {
        return playerUuid != null && downedMap.containsKey(playerUuid);
    }

    public DownedRecord getRecord(UUID playerUuid) {
        return playerUuid == null ? null : downedMap.get(playerUuid);
    }

    public List<DownedRecord> listDowned() {
        return List.copyOf(new ArrayList<>(downedMap.values()));
    }

    public boolean enterDowned(UUID playerUuid, int bleedoutTicks, int x, int y, int z) {
        if (playerUuid == null || downedMap.containsKey(playerUuid)) return false;
        dropCarriedBy(playerUuid);
        downedMap.put(playerUuid, new DownedRecord(playerUuid, bleedoutTicks, x, y, z));
        return true;
    }

    public void restoreRecord(UUID playerUuid, int bleedoutTicks, float reviveProgress, UUID carrierUuid, int x, int y, int z) {
        if (playerUuid == null) return;
        DownedRecord rec = new DownedRecord(playerUuid, bleedoutTicks, x, y, z);
        rec.reviveProgress = Math.max(0.0f, Math.min(1.0f, reviveProgress));
        rec.carrierUuid = carrierUuid;
        downedMap.put(playerUuid, rec);
    }

    public TickOutcome tickDowned(UUID playerUuid) {
        DownedRecord rec = downedMap.get(playerUuid);
        if (rec == null) return TickOutcome.NONE;
        if (rec.bleedoutTicksRemaining <= 1) {
            rec.bleedoutTicksRemaining = 0;
            return TickOutcome.BLEEDOUT_EXPIRED;
        }
        rec.bleedoutTicksRemaining -= 1;
        return TickOutcome.STILL_DOWNED;
    }

    /**
     * Advances revive progress in [0.0f .. 1.0f]. Returns true if revive reached 100% and cleared downed state.
     */
    public boolean advanceRevive(UUID downedUuid, float step) {
        DownedRecord rec = downedMap.get(downedUuid);
        if (rec == null || step <= 0.0f) return false;
        rec.reviveProgress = Math.min(1.0f, rec.reviveProgress + step);
        if (rec.reviveProgress >= 1.0f - 1e-5f) {
            clearDowned(downedUuid);
            return true;
        }
        return false;
    }

    public boolean toggleCarry(UUID carrierUuid, UUID woundedUuid) {
        if (carrierUuid == null || woundedUuid == null || carrierUuid.equals(woundedUuid)) return false;
        if (isDowned(carrierUuid)) return false;
        DownedRecord wounded = downedMap.get(woundedUuid);
        if (wounded == null) return false;

        if (carrierUuid.equals(wounded.carrierUuid)) {
            wounded.carrierUuid = null;
            return true;
        }
        // Carrier can hold at most one wounded teammate at a time
        dropCarriedBy(carrierUuid);
        wounded.carrierUuid = carrierUuid;
        return true;
    }

    public UUID getCarriedWounded(UUID carrierUuid) {
        if (carrierUuid == null) return null;
        for (DownedRecord rec : downedMap.values()) {
            if (carrierUuid.equals(rec.carrierUuid)) {
                return rec.playerUuid;
            }
        }
        return null;
    }

    public boolean isBeingCarried(UUID woundedUuid) {
        DownedRecord rec = downedMap.get(woundedUuid);
        return rec != null && rec.carrierUuid != null;
    }

    public UUID dropCarriedBy(UUID carrierUuid) {
        if (carrierUuid == null) return null;
        for (DownedRecord rec : downedMap.values()) {
            if (carrierUuid.equals(rec.carrierUuid)) {
                rec.carrierUuid = null;
                return rec.playerUuid;
            }
        }
        return null;
    }

    public boolean trySelfRevive(UUID playerUuid, long currentGameTick, long cooldownTicks) {
        if (!isDowned(playerUuid)) return false;
        long until = selfReviveCooldownUntilTick.getOrDefault(playerUuid, 0L);
        if (currentGameTick < until) return false;
        selfReviveCooldownUntilTick.put(playerUuid, currentGameTick + Math.max(20L, cooldownTicks));
        clearDowned(playerUuid);
        return true;
    }

    public long remainingSelfReviveCooldownTicks(UUID playerUuid, long currentGameTick) {
        long until = selfReviveCooldownUntilTick.getOrDefault(playerUuid, 0L);
        return Math.max(0L, until - currentGameTick);
    }

    public void setSelfReviveCooldownUntil(UUID playerUuid, long untilTick) {
        if (playerUuid != null && untilTick > 0L) {
            selfReviveCooldownUntilTick.put(playerUuid, untilTick);
        }
    }

    public Map<UUID, Long> snapshotCooldowns() {
        return Map.copyOf(selfReviveCooldownUntilTick);
    }

    public DownedRecord clearDowned(UUID playerUuid) {
        if (playerUuid == null) return null;
        dropCarriedBy(playerUuid);
        return downedMap.remove(playerUuid);
    }

    public void clearAll() {
        downedMap.clear();
        selfReviveCooldownUntilTick.clear();
    }

    public void clearAllDownedOnly() {
        downedMap.clear();
    }
}
