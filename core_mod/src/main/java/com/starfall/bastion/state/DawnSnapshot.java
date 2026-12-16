package com.starfall.bastion.state;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Immutable 06:00 dawn snapshot used exclusively for core_zero rollback.
 * Stores serialized player NBT bytes so this class remains 100% pure-Java testable.
 */
public final class DawnSnapshot {
    private final int dayNumber;
    private final long worldDayTime;
    private final int coreHp;
    private final int coreMaxHp;
    private final long teamTreasuryCredits;
    private final long teamTechCores;
    private final Map<UUID, Long> playerCredits;
    private final Map<UUID, byte[]> playerNbtBytes;
    private final List<String> registeredStructureIds;

    public DawnSnapshot(
            int dayNumber,
            long worldDayTime,
            int coreHp,
            int coreMaxHp,
            long teamTreasuryCredits,
            long teamTechCores,
            Map<UUID, Long> playerCredits,
            Map<UUID, byte[]> playerNbtBytes,
            List<String> registeredStructureIds
    ) {
        this.dayNumber = dayNumber;
        this.worldDayTime = worldDayTime;
        this.coreHp = coreHp;
        this.coreMaxHp = coreMaxHp;
        this.teamTreasuryCredits = Math.max(0L, teamTreasuryCredits);
        this.teamTechCores = Math.max(0L, teamTechCores);

        Map<UUID, Long> creditsCopy = new LinkedHashMap<>();
        if (playerCredits != null) {
            for (Map.Entry<UUID, Long> e : playerCredits.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    creditsCopy.put(e.getKey(), Math.max(0L, e.getValue()));
                }
            }
        }
        this.playerCredits = Collections.unmodifiableMap(creditsCopy);

        Map<UUID, byte[]> nbtCopy = new LinkedHashMap<>();
        if (playerNbtBytes != null) {
            for (Map.Entry<UUID, byte[]> e : playerNbtBytes.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    nbtCopy.put(e.getKey(), Arrays.copyOf(e.getValue(), e.getValue().length));
                }
            }
        }
        this.playerNbtBytes = Collections.unmodifiableMap(nbtCopy);

        this.registeredStructureIds = registeredStructureIds == null
                ? List.of()
                : List.copyOf(new ArrayList<>(registeredStructureIds));
    }

    public int dayNumber() {
        return dayNumber;
    }

    public long worldDayTime() {
        return worldDayTime;
    }

    public int coreHp() {
        return coreHp;
    }

    public int coreMaxHp() {
        return coreMaxHp;
    }

    public long teamTreasuryCredits() {
        return teamTreasuryCredits;
    }

    public long teamTechCores() {
        return teamTechCores;
    }

    public Map<UUID, Long> playerCredits() {
        return playerCredits;
    }

    public Map<UUID, byte[]> copyPlayerNbtBytes() {
        Map<UUID, byte[]> out = new LinkedHashMap<>();
        for (Map.Entry<UUID, byte[]> e : playerNbtBytes.entrySet()) {
            out.put(e.getKey(), Arrays.copyOf(e.getValue(), e.getValue().length));
        }
        return out;
    }

    public byte[] copyPlayerNbt(UUID playerUuid) {
        byte[] raw = playerNbtBytes.get(playerUuid);
        return raw == null ? null : Arrays.copyOf(raw, raw.length);
    }

    public List<String> registeredStructureIds() {
        return registeredStructureIds;
    }

    public DawnSnapshot withPlayerSnapshot(UUID playerUuid, long credits, byte[] nbtBytes) {
        if (playerUuid == null) return this;
        Map<UUID, Long> nextCredits = new LinkedHashMap<>(playerCredits);
        nextCredits.putIfAbsent(playerUuid, Math.max(0L, credits));
        Map<UUID, byte[]> nextNbts = copyPlayerNbtBytes();
        if (nbtBytes != null) {
            nextNbts.putIfAbsent(playerUuid, Arrays.copyOf(nbtBytes, nbtBytes.length));
        }
        return new DawnSnapshot(
                dayNumber, worldDayTime, coreHp, coreMaxHp,
                teamTreasuryCredits, teamTechCores, nextCredits, nextNbts, registeredStructureIds
        );
    }
}
