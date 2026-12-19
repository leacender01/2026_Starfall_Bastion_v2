package com.starfall.bastion.state;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Pure-Java 3-resource economy ledger:
 * 1) Tactical Credits: personal per-player wallets + optional team treasury
 * 2) Tech Cores: shared team progression ledger
 * 3) Refined Alloy: strictly physical items/crates in-world (ZERO wireless pool here)
 */
public final class LedgerState {
    private final Map<UUID, Long> playerCredits = new LinkedHashMap<>();
    private long teamTreasuryCredits = 0L;
    private long teamTechCores = 0L;

    public long getCredits(UUID player) {
        if (player == null) return 0L;
        return playerCredits.getOrDefault(player, 0L);
    }

    public Map<UUID, Long> snapshotPlayerCredits() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(playerCredits));
    }

    public long getTeamTreasuryCredits() {
        return teamTreasuryCredits;
    }

    public long getTeamTechCores() {
        return teamTechCores;
    }

    public boolean ensurePlayerInitialized(UUID player, long startingCredits) {
        if (player == null || startingCredits < 0L) return false;
        if (!playerCredits.containsKey(player)) {
            playerCredits.put(player, startingCredits);
            return true;
        }
        return false;
    }

    public boolean grantCredits(UUID player, long amount) {
        if (player == null || amount <= 0L) return false;
        long cur = getCredits(player);
        long next;
        try {
            next = Math.addExact(cur, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        playerCredits.put(player, next);
        return true;
    }

    public boolean grantTeamTreasuryCredits(long amount) {
        if (amount <= 0L) return false;
        long next;
        try {
            next = Math.addExact(teamTreasuryCredits, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        teamTreasuryCredits = next;
        return true;
    }

    public boolean spendTeamTreasuryCredits(long amount) {
        if (amount <= 0L || teamTreasuryCredits < amount) return false;
        teamTreasuryCredits -= amount;
        return true;
    }

    public boolean spendCredits(UUID player, long amount) {
        if (player == null || amount <= 0L) return false;
        long cur = getCredits(player);
        if (cur < amount) return false;
        playerCredits.put(player, cur - amount);
        return true;
    }

    public boolean transferCredits(UUID from, UUID to, long amount) {
        if (from == null || to == null || from.equals(to) || amount <= 0L) return false;
        long fromBal = getCredits(from);
        if (fromBal < amount) return false;
        long toBal = getCredits(to);
        long nextTo;
        try {
            nextTo = Math.addExact(toBal, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        playerCredits.put(from, fromBal - amount);
        playerCredits.put(to, nextTo);
        return true;
    }

    public boolean depositToTreasury(UUID player, long amount) {
        if (player == null || amount <= 0L) return false;
        long cur = getCredits(player);
        if (cur < amount) return false;
        long nextTreasury;
        try {
            nextTreasury = Math.addExact(teamTreasuryCredits, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        playerCredits.put(player, cur - amount);
        teamTreasuryCredits = nextTreasury;
        return true;
    }

    public boolean withdrawFromTreasury(UUID player, long amount) {
        if (player == null || amount <= 0L) return false;
        if (teamTreasuryCredits < amount) return false;
        long cur = getCredits(player);
        long nextPlayer;
        try {
            nextPlayer = Math.addExact(cur, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        teamTreasuryCredits -= amount;
        playerCredits.put(player, nextPlayer);
        return true;
    }

    public boolean grantTechCores(long amount) {
        if (amount <= 0L) return false;
        long next;
        try {
            next = Math.addExact(teamTechCores, amount);
        } catch (ArithmeticException ex) {
            return false;
        }
        teamTechCores = next;
        return true;
    }

    public boolean spendTechCores(long amount) {
        if (amount <= 0L || teamTechCores < amount) return false;
        teamTechCores -= amount;
        return true;
    }

    public long totalCreditsInSystem() {
        long sum = teamTreasuryCredits;
        for (long val : playerCredits.values()) {
            sum = Math.addExact(sum, val);
        }
        return sum;
    }

    public void restoreExact(Map<UUID, Long> restoredWallets, long restoredTreasury, long restoredTechCores) {
        playerCredits.clear();
        if (restoredWallets != null) {
            for (Map.Entry<UUID, Long> e : restoredWallets.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() >= 0L) {
                    playerCredits.put(e.getKey(), e.getValue());
                }
            }
        }
        this.teamTreasuryCredits = Math.max(0L, restoredTreasury);
        this.teamTechCores = Math.max(0L, restoredTechCores);
    }
}
