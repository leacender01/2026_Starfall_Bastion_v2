package com.starfall.bastion.core;

import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.TerrainMode;

/**
 * Deterministic pure-Java site coordinate planner for HQ + distant Enemy Citadel [minDist..maxDist].
 */
public final class SitePlanner {
    private SitePlanner() {}

    public record PlannedCoordinates(int hqX, int hqZ, int citadelX, int citadelZ) {}

    public static PlannedCoordinates planCoordinates(
            long worldSeed,
            int rerollNonce,
            TerrainMode terrainMode,
            int minCitadelDist,
            int maxCitadelDist
    ) {
        int lo = Math.max(400, minCitadelDist);
        int hi = Math.max(lo, maxCitadelDist);
        long modeSalt = terrainMode == null ? 0x11L : (terrainMode.ordinal() + 1L) * 0x9E3779B97F4A7C15L;
        long state = mix64(worldSeed ^ ((long) rerollNonce * 0xBF58476D1CE4E5B9L) ^ modeSalt);

        // First reroll (nonce == 0) keeps HQ near world origin if plains, otherwise spreads outward cleanly
        int hqX;
        int hqZ;
        if (rerollNonce <= 0) {
            hqX = 0;
            hqZ = 0;
        } else {
            double hqAngle = nextUnitDouble(state) * Math.PI * 2.0;
            state = mix64(state);
            double hqRadius = 280.0 + nextUnitDouble(state) * (1400.0 + Math.min(20, rerollNonce) * 180.0);
            hqX = (int) Math.round(Math.cos(hqAngle) * hqRadius);
            hqZ = (int) Math.round(Math.sin(hqAngle) * hqRadius);
        }

        state = mix64(state ^ 0x94D049BB133111EBL);
        double citAngle = nextUnitDouble(state) * Math.PI * 2.0;
        state = mix64(state);
        double citDist = lo + nextUnitDouble(state) * (hi - lo);

        int citX = hqX + (int) Math.round(Math.cos(citAngle) * citDist);
        int citZ = hqZ + (int) Math.round(Math.sin(citAngle) * citDist);

        // Enforce strict integer distance bounds after rounding
        double actual = Math.hypot(citX - hqX, citZ - hqZ);
        if (actual < lo || actual > hi) {
            double clamped = (hi - lo >= 8)
                    ? Math.max(lo + 4.0, Math.min(hi - 4.0, actual))
                    : Math.max((double) lo, Math.min((double) hi, actual));
            citX = hqX + (int) Math.round(Math.cos(citAngle) * clamped);
            citZ = hqZ + (int) Math.round(Math.sin(citAngle) * clamped);
        }
        return new PlannedCoordinates(hqX, hqZ, citX, citZ);
    }

    public static double horizontalDistance(int x1, int z1, CitadelAnchor cit) {
        if (cit == null) return 0.0;
        return Math.hypot(cit.x() - x1, cit.z() - z1);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static double nextUnitDouble(long mixed) {
        return ((mixed >>> 11) * 0x1.0p-53);
    }
}
