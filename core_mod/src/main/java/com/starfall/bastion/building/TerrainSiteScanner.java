package com.starfall.bastion.building;

import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;

/**
 * Deterministic terrain-aware site scanner for Plains, Mountain, and Sea HQ + dry Citadel [minDist..maxDist].
 */
public final class TerrainSiteScanner {
    public record SiteCandidate(
            SiteAnchor hq,
            CitadelAnchor citadel,
            int landfallX,
            int landfallZ,
            double score,
            int relief,
            double waterRatio
    ) {}

    private TerrainSiteScanner() {}

    public static SiteCandidate findBestSite(
            long worldSeed,
            int rerollNonce,
            TerrainMode mode,
            int minCitadelDist,
            int maxCitadelDist,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        TerrainMode safeMode = mode == null ? TerrainMode.PLAINS : mode;
        int lo = Math.max(400, minCitadelDist);
        int hi = Math.max(lo, maxCitadelDist);

        long state = mix64(worldSeed ^ ((long) rerollNonce * 0xBF58476D1CE4E5B9L) ^ ((safeMode.ordinal() + 1L) * 0x9E3779B97F4A7C15L));
        int baseOffsetX = 0;
        int baseOffsetZ = 0;
        if (rerollNonce > 0) {
            double ang = nextUnitDouble(state) * Math.PI * 2.0;
            state = mix64(state);
            double rad = 320.0 + nextUnitDouble(state) * (1200.0 + Math.min(16, rerollNonce) * 160.0);
            baseOffsetX = (int) Math.round(Math.cos(ang) * rad);
            baseOffsetZ = (int) Math.round(Math.sin(ang) * rad);
        }

        SiteCandidate best = null;
        // Spiral rings around baseOffset to find terrain matching the requested mode cleanly
        int[] radii = rerollNonce <= 0
                ? new int[]{0, 120, 240, 380, 560, 800, 1100, 1500, 2000}
                : new int[]{0, 140, 280, 460, 700, 1000, 1400, 1900};

        for (int rIdx = 0; rIdx < radii.length; rIdx++) {
            int radius = radii[rIdx];
            int samples = radius == 0 ? 1 : 8;
            double angleBase = nextUnitDouble(mix64(state ^ (rIdx * 0x94D049BB133111EBL))) * Math.PI * 2.0;
            for (int s = 0; s < samples; s++) {
                double a = angleBase + (Math.PI * 2.0 * s) / samples;
                int cx = baseOffsetX + (int) Math.round(Math.cos(a) * radius);
                int cz = baseOffsetZ + (int) Math.round(Math.sin(a) * radius);

                SiteCandidate cand = evaluateCandidate(cx, cz, safeMode, worldSeed, rerollNonce, lo, hi, cfg, grid);
                if (best == null || cand.score() < best.score()) {
                    best = cand;
                }
                // Early exit when an ideal low-penalty candidate is found
                if (best.score() < 5.0) {
                    return best;
                }
            }
        }
        return best;
    }

    public static int sampleHqSurfaceY(TerrainMode mode, int x, int z, BuildingConfig cfg, TerrainGrid grid) {
        TerrainGrid.ColumnSample col = grid.sample(x, z);
        int minSafe = Math.max(cfg.minCutY() + 2, 52);
        if (mode == TerrainMode.SEA) {
            return Math.max(cfg.seaDeckY(), minSafe);
        }
        return Math.max(minSafe, col.surfaceY());
    }

    private static SiteCandidate evaluateCandidate(
            int cx,
            int cz,
            TerrainMode mode,
            long worldSeed,
            int rerollNonce,
            int minCitDist,
            int maxCitDist,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        int sumY = 0;
        int waterCount = 0;
        int totalCount = 0;
        int waterDepthSum = 0;

        // 5x5 probe across +/- 75m
        for (int gx = -2; gx <= 2; gx++) {
            for (int gz = -2; gz <= 2; gz++) {
                int px = cx + gx * 36;
                int pz = cz + gz * 36;
                TerrainGrid.ColumnSample col = grid.sample(px, pz);
                totalCount++;
                int y = col.surfaceY();
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                sumY += y;
                if (col.isWater()) {
                    waterCount++;
                    waterDepthSum += Math.max(0, col.surfaceY() - col.floorY());
                }
            }
        }

        // Outer rings at 120m, 175m, and 225m to detect valleys, mesa/cliff rims, and outer water
        int outerSum120 = 0;
        int outerCount120 = 8;
        int outerMinY = Integer.MAX_VALUE;
        int outerMaxY = Integer.MIN_VALUE;
        int outerWaterCount = 0;
        int outerTotalCount = 0;
        int[] outerRadii = {120, 175, 225};
        for (int rIdx = 0; rIdx < outerRadii.length; rIdx++) {
            int orad = outerRadii[rIdx];
            int pts = 8;
            double phase = rIdx * (Math.PI / 8.0);
            for (int i = 0; i < pts; i++) {
                double ang = phase + (Math.PI * 2.0 * i) / pts;
                TerrainGrid.ColumnSample oc = grid.sample(
                        cx + (int) Math.round(Math.cos(ang) * orad),
                        cz + (int) Math.round(Math.sin(ang) * orad)
                );
                int oy = oc.surfaceY();
                if (rIdx == 0) {
                    outerSum120 += oy;
                }
                outerMinY = Math.min(outerMinY, oy);
                outerMaxY = Math.max(outerMaxY, oy);
                if (oc.isWater()) {
                    outerWaterCount++;
                }
                outerTotalCount++;
            }
        }
        double centerMean = sumY / (double) totalCount;
        double outerMean = outerSum120 / (double) outerCount120;
        int relief = maxY - minY;
        int outerRelief = outerMaxY - outerMinY;
        int totalRelief = Math.max(maxY, outerMaxY) - Math.min(minY, outerMinY);
        double waterRatio = waterCount / (double) totalCount;
        double outerWaterRatio = outerTotalCount > 0 ? (outerWaterCount / (double) outerTotalCount) : 0.0;
        TerrainGrid.ColumnSample centerCol = grid.sample(cx, cz);

        double score = 0.0;
        int landfallX = cx;
        int landfallZ = cz;

        if (mode == TerrainMode.PLAINS) {
            // Prefer gentle land across both inner core and 120-225m outer perimeter (never straddle a mesa/cliff rim)
            int maxPlainsRel = cfg.hqScatter().plainsMaxRelief();
            score += relief * 1.5;
            if (relief > maxPlainsRel) {
                score += (relief - maxPlainsRel) * 12.0;
            }
            score += outerRelief * 1.1;
            if (outerRelief > maxPlainsRel + 4) {
                score += (outerRelief - (maxPlainsRel + 4)) * 10.0;
            }
            if (totalRelief > maxPlainsRel + 6) {
                score += (totalRelief - (maxPlainsRel + 6)) * 8.0;
            }
            if (outerMean > centerMean + 4.0) {
                score += (outerMean - centerMean) * 18.0; // Reject valleys
            }
            if (centerCol.isWater()) score += 200.0;
            score += waterRatio * 180.0;
            score += outerWaterRatio * 45.0;
            if (centerCol.surfaceY() < cfg.minCutY() + 3) {
                score += 40.0;
            }
        } else if (mode == TerrainMode.MOUNTAIN) {
            // Prefer elevated plateau/highland with bounded internal & outer rim relief
            if (centerCol.isWater()) score += 220.0;
            score += waterRatio * 180.0;
            score += outerWaterRatio * 35.0;
            double targetAlt = 72.0;
            if (centerMean < 66.0) {
                score += (66.0 - centerMean) * 8.0;
            } else {
                score += Math.abs(centerMean - targetAlt) * 0.5;
            }
            if (outerMean > centerMean + 5.0) {
                score += (outerMean - centerMean) * 14.0;
            }
            if (relief > 20) {
                score += (relief - 20) * 6.0;
            } else {
                score += relief * 0.6;
            }
            if (outerRelief > 26) {
                score += (outerRelief - 26) * 5.0;
            }
        } else { // SEA
            double minWater = cfg.hqScatter().seaMinWaterRatio();
            if (!centerCol.isWater()) score += 160.0;
            if (waterRatio < minWater) {
                score += (minWater - waterRatio) * 400.0;
            } else {
                score += (1.0 - waterRatio) * 10.0;
            }
            double avgDepth = waterCount > 0 ? (waterDepthSum / (double) waterCount) : 0.0;
            if (avgDepth < 2.0) {
                score += (2.0 - avgDepth) * 20.0;
            }
            int[] lf = findNearestDryLand(cx, cz, 80, 680, grid);
            if (lf != null) {
                landfallX = lf[0];
                landfallZ = lf[1];
                double distLf = Math.hypot(landfallX - cx, landfallZ - cz);
                score += Math.max(0.0, (distLf - 220.0) * 0.08);
            } else {
                score += 60.0;
            }
        }

        CitadelAnchor citadel = findDryCitadelAnchor(cx, cz, worldSeed, rerollNonce, mode, minCitDist, maxCitDist, landfallX, landfallZ, grid);
        // Penalize slightly if citadel had to fall back onto water
        if (grid.sample(citadel.x(), citadel.z()).isWater()) {
            score += 90.0;
        }

        int hqY = sampleHqSurfaceY(mode, cx, cz, cfg, grid);
        return new SiteCandidate(new SiteAnchor(cx, hqY, cz), citadel, landfallX, landfallZ, score, relief, waterRatio);
    }

    private static int[] findNearestDryLand(int cx, int cz, int minR, int maxR, TerrainGrid grid) {
        for (int r = minR; r <= maxR; r += 24) {
            for (int i = 0; i < 16; i++) {
                double a = (Math.PI * 2.0 * i) / 16.0;
                int tx = cx + (int) Math.round(Math.cos(a) * r);
                int tz = cz + (int) Math.round(Math.sin(a) * r);
                TerrainGrid.ColumnSample s = grid.sample(tx, tz);
                if (!s.isWater() && s.surfaceY() >= 54) {
                    return new int[]{tx, tz};
                }
            }
        }
        return null;
    }

    private static CitadelAnchor findDryCitadelAnchor(
            int hqX,
            int hqZ,
            long worldSeed,
            int rerollNonce,
            TerrainMode mode,
            int minDist,
            int maxDist,
            int biasX,
            int biasZ,
            TerrainGrid grid
    ) {
        long st = mix64(worldSeed ^ ((long) rerollNonce * 0x94D049BB133111EBL) ^ ((mode.ordinal() + 3L) * 0xD6E8FEB86659FD93L));
        double baseAngle = nextUnitDouble(st) * Math.PI * 2.0;
        if (mode == TerrainMode.SEA && (biasX != hqX || biasZ != hqZ)) {
            baseAngle = Math.atan2(biasZ - hqZ, biasX - hqX);
        }
        double span = Math.max(1.0, (double) (maxDist - minDist));
        double midDist = minDist + nextUnitDouble(mix64(st)) * span;
        double baseDist = minDist + nextUnitDouble(mix64(st ^ 0x517CC1B727220A95L)) * span;

        int fallbackX = hqX + (int) Math.round(Math.cos(baseAngle) * midDist);
        int fallbackZ = hqZ + (int) Math.round(Math.sin(baseAngle) * midDist);

        for (int attempt = 0; attempt < 24; attempt++) {
            double ang = baseAngle + (attempt % 2 == 0 ? 1 : -1) * (attempt / 2) * (Math.PI / 12.0);
            double d = minDist + ((baseDist - minDist + attempt * 137.0) % span);
            if (maxDist - minDist >= 24) {
                d = Math.max(minDist + 8.0, Math.min(maxDist - 8.0, d));
            } else {
                d = Math.max(minDist, Math.min(maxDist, d));
            }
            int cx = hqX + (int) Math.round(Math.cos(ang) * d);
            int cz = hqZ + (int) Math.round(Math.sin(ang) * d);
            double actual = Math.hypot(cx - hqX, cz - hqZ);
            if (actual < minDist || actual > maxDist) continue;
            TerrainGrid.ColumnSample col = grid.sample(cx, cz);
            if (!col.isWater() && col.surfaceY() >= 54) {
                return new CitadelAnchor(cx, cz);
            }
        }

        // Clamp fallback strictly inside [minDist, maxDist]
        double act = Math.hypot(fallbackX - hqX, fallbackZ - hqZ);
        if (act < minDist || act > maxDist) {
            double clamped = Math.max(minDist + 4.0, Math.min(maxDist - 4.0, act));
            fallbackX = hqX + (int) Math.round(Math.cos(baseAngle) * clamped);
            fallbackZ = hqZ + (int) Math.round(Math.sin(baseAngle) * clamped);
        }
        return new CitadelAnchor(fallbackX, fallbackZ);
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
