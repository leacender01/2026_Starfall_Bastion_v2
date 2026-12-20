package com.starfall.bastion.logistics;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.StructureRegistry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java outpost production, HQ refining queue, upkeep crate buffering,
 * and Smart Pool convoy dispatch scoring with strict resource conservation.
 */
public final class OutpostLogisticsLogic {
    @FunctionalInterface
    public interface CreditSpender {
        boolean trySpendTreasury(long amount);
    }

    public record DispatchDecision(
            String outpostId,
            boolean loadUpkeepCrate,
            double score
    ) {}

    private OutpostLogisticsLogic() {}

    /**
     * Synchronizes HQ dock and friendly outposts from StructureRegistry + BlueprintManifest.
     */
    public static boolean syncFromRegistry(
            LogisticsStore store,
            StructureRegistry reg,
            BlueprintManifest.Catalog catalog,
            LogisticsConfig cfg
    ) {
        if (store == null || reg == null) return false;
        boolean anchorChanged = false;
        LogisticsStore.HqLogisticsState hq = store.getHq();
        if (!hq.initializedDefaults) {
            hq.initializedDefaults = true;
            hq.unlockedConvoys = Math.max(1, cfg.convoyStartingCount());
            hq.upkeepCrateStock = Math.min(3, cfg.hqUpkeepBufferTarget());
        }

        StructureRegistry.StructureEntry logSlot = reg.findBySlot("ae2_logistics_center");
        if (logSlot != null) {
            int[] dock = resolveHqCargoDockPos(logSlot, catalog);
            hq.dockX = dock[0];
            hq.dockY = dock[1];
            hq.dockZ = dock[2];
            BlueprintManifest.SlotDef sd = catalog != null ? catalog.findSlot("ae2_logistics_center") : null;
            BlueprintManifest.TemplateDef td = catalog != null ? catalog.templates().get(logSlot.blueprintId()) : null;
            String face = sd != null && sd.roadFace() != null ? sd.roadFace() : "south";
            int[] outDir = rotateFaceXZ(face, logSlot.rotation());
            int ux = outDir[0];
            int uz = outDir[1];
            int sx = -uz;
            int sz = ux;
            int groundY = logSlot.originY() + (td != null ? td.groundY() : 0) + 1;

            // Align HQ dock bay directly onto the ae2_logistics_center spur axis & integrated turnaround yard (padExit + outDir * 5)
            int padEdgeX = ux > 0 ? logSlot.padMaxX() : (ux < 0 ? logSlot.padMinX() : ((logSlot.padMinX() + logSlot.padMaxX()) / 2));
            int padEdgeZ = uz > 0 ? logSlot.padMaxZ() : (uz < 0 ? logSlot.padMinZ() : ((logSlot.padMinZ() + logSlot.padMaxZ()) / 2));
            double baseBayX = padEdgeX + ux * 7.0 + 0.5;
            double baseBayZ = padEdgeZ + uz * 7.0 + 0.5;
            double bayX = baseBayX;
            double bayZ = baseBayZ;
            // If another HQ slot is somehow too close, shift slightly along spur axis
            if (hitsAnyOtherSlot(reg, logSlot.id(), bayX, bayZ, 2.5)) {
                double altX = padEdgeX + ux * 5.0 + 0.5;
                double altZ = padEdgeZ + uz * 5.0 + 0.5;
                if (!hitsAnyOtherSlot(reg, logSlot.id(), altX, altZ, 2.0)) {
                    bayX = altX;
                    bayZ = altZ;
                }
            }

            // Place outdoor 3x3 upkeep/unload pad directly beside the bay on the turnaround yard flank (strictly outside logSlot masonry)
            int padX = (int) Math.floor(bayX + sx * 3.5);
            int padZ = (int) Math.floor(bayZ + sz * 3.5);
            if (hitsAnyOtherSlot(reg, logSlot.id(), padX + 0.5, padZ + 0.5, 2.0)) {
                int altPadX = (int) Math.floor(bayX - sx * 3.5);
                int altPadZ = (int) Math.floor(bayZ - sz * 3.5);
                if (!hitsAnyOtherSlot(reg, logSlot.id(), altPadX + 0.5, altPadZ + 0.5, 2.0)) {
                    padX = altPadX;
                    padZ = altPadZ;
                    sx = -sx;
                    sz = -sz;
                }
            }
            for (int push = 0; push < 6; push++) {
                boolean overlapsLog = (padX + 1 >= logSlot.minX() && padX - 1 <= logSlot.maxX()
                        && padZ + 1 >= logSlot.minZ() && padZ - 1 <= logSlot.maxZ());
                boolean overlapsOther = hitsAnyOtherSlot(reg, logSlot.id(), padX + 0.5, padZ + 0.5, 2.0);
                if (!overlapsLog && !overlapsOther) break;
                padX += ux;
                padZ += uz;
            }

            hq.dockBayX = bayX;
            hq.dockBayZ = bayZ;
            // Face outward along the logistics spur axis (ux, uz) so trucks depart straight down the paved spur!
            hq.dockYaw = Math.toDegrees(Math.atan2(-ux, uz));
            hq.dockPadX = padX;
            hq.dockPadZ = padZ;
            // Snap dock Y to persisted ae2_logistics_center HQ_INTERNAL_ROAD deck if available
            int spurDeckY = groundY - 1;
            StructureRegistry.StructureEntry logSpur = reg.get("hq_road:spur_ae2_logistics_center");
            if (logSpur != null && logSpur.roadCenterline() != null && !logSpur.roadCenterline().isEmpty()) {
                double bestD = Double.MAX_VALUE;
                for (int[] pt : logSpur.roadCenterline()) {
                    if (pt.length < 3) continue;
                    double d = Math.hypot(pt[0] + 0.5 - bayX, pt[2] + 0.5 - bayZ);
                    if (d < bestD) {
                        bestD = d;
                        spurDeckY = pt[1];
                    }
                }
            }
            if (!hq.padPlatformBuilt) {
                hq.dockPadY = spurDeckY + 1;
                hq.dockBayY = spurDeckY + 1.0;
            }
        } else if (reg.getHqState() != null) {
            var hs = reg.getHqState();
            hq.dockX = hs.hqX();
            hq.dockY = hs.baseY() + 1;
            hq.dockZ = hs.hqZ();
            hq.dockBayX = hs.hqX() + 0.5;
            hq.dockBayZ = hs.hqZ() + 4.5;
            hq.dockPadX = hs.hqX() + 4;
            hq.dockPadZ = hs.hqZ() + 4;
            hq.dockYaw = -90.0;
            if (!hq.padPlatformBuilt) {
                hq.dockPadY = hs.baseY() + 1;
                hq.dockBayY = hs.baseY() + 1;
            }
        }

        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY) continue;
            // Register ALL friendly outposts immediately on Day 1 (even PLANNED before chunk streaming)
            boolean isNew = store.getOutpost(e.id()) == null;
            LogisticsStore.OutpostLogisticsState op = store.getOrCreateOutpost(e.id());
            double prevBayX = op.bayX;
            double prevBayZ = op.bayZ;
            op.tier = Math.max(1, Math.min(5, e.tier()));
            op.friendly = true;
            if (isNew && op.padOreCrateTiers.isEmpty()) {
                // Seed 1 initial raw ore crate so players and convoys can engage immediately on Day 1
                op.padOreCrateTiers.add(op.tier);
            }
            computeOutpostLogisticsAnchors(op, e, reg, catalog);
            if (isNew || Math.abs(op.bayX - prevBayX) > 0.1 || Math.abs(op.bayZ - prevBayZ) > 0.1) {
                anchorChanged = true;
            }
        }
        return anchorChanged;
    }

    private static boolean hitsAnyOtherSlot(StructureRegistry reg, String excludeId, double x, double z, double pad) {
        for (StructureRegistry.StructureEntry o : reg.all()) {
            if (o.id().equals(excludeId)) continue;
            if (o.kind() != StructureRegistry.StructureKind.HQ_SLOT && o.kind() != StructureRegistry.StructureKind.HQ_BASTION) continue;
            if (x >= o.minX() - pad && x <= o.maxX() + pad && z >= o.minZ() - pad && z <= o.maxZ() + pad) {
                return true;
            }
        }
        return false;
    }

    public static int[] resolveHqCargoDockPos(StructureRegistry.StructureEntry logSlot, BlueprintManifest.Catalog catalog) {
        if (logSlot == null) return new int[]{0, 64, 0};
        BlueprintManifest.TemplateDef td = catalog != null ? catalog.templates().get(logSlot.blueprintId()) : null;
        if (td != null && td.sockets() != null) {
            for (BlueprintManifest.SocketDef sk : td.sockets()) {
                if ("cargo_dock".equalsIgnoreCase(sk.socketType()) || "hq_cargo_unload_dock".equalsIgnoreCase(sk.name())) {
                    int[] rXZ = rotateLocalXZ(sk.posX(), sk.posZ(), td.sizeX(), td.sizeZ(), logSlot.rotation());
                    return new int[]{
                            logSlot.originX() + rXZ[0],
                            logSlot.originY() + sk.posY(),
                            logSlot.originZ() + rXZ[1]
                    };
                }
            }
        }
        int cx = (logSlot.minX() + logSlot.maxX()) / 2;
        int cz = (logSlot.minZ() + logSlot.maxZ()) / 2;
        int floorY = logSlot.originY() + (td != null ? td.groundY() : 0);
        return new int[]{cx, floorY, cz};
    }

    /**
     * Returns the inner masonry fortress keepout box for large 49x49 outposts (leaving outer
     * driveways and red-box corner notches clear for roadside pull-off terraces).
     */
    public static int[] innerFortressKeepoutBox(StructureRegistry.StructureEntry e) {
        if (e == null) return new int[]{0, 0, 0, 0};
        if ((e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)
                && (e.maxX() - e.minX()) >= 44 && (e.maxZ() - e.minZ()) >= 44) {
            return new int[]{e.minX() + 7, e.minZ() + 7, e.maxX() - 7, e.maxZ() - 7};
        }
        return new int[]{e.minX(), e.minZ(), e.maxX(), e.maxZ()};
    }

    private static void computeOutpostLogisticsAnchors(
            LogisticsStore.OutpostLogisticsState op,
            StructureRegistry.StructureEntry e,
            StructureRegistry reg,
            BlueprintManifest.Catalog catalog
    ) {
        StructureRegistry.HqCompoundState hqs = reg != null ? reg.getHqState() : null;
        double cx = (e.minX() + e.maxX()) * 0.5 + 0.5;
        double cz = (e.minZ() + e.maxZ()) * 0.5 + 0.5;
        BlueprintManifest.TemplateDef td = catalog != null ? catalog.templates().get(e.blueprintId()) : null;
        int floorY = e.originY() + (td != null ? td.groundY() : 0);
        double halfX = Math.max(12.0, (e.maxX() - e.minX()) * 0.5);
        double halfZ = Math.max(12.0, (e.maxZ() - e.minZ()) * 0.5);

        // 1. Determine cardinal approaching road face (preferring HQ-facing road when multiple roads meet at outpost)
        double searchR = Math.max(halfX, halfZ) + 48.0;
        double touchR = Math.max(halfX, halfZ) + 20.0;
        double hqDx = hqs != null ? (hqs.hqX() - cx) : 0.0;
        double hqDz = hqs != null ? (hqs.hqZ() - cz) : 0.0;
        double hqLen = Math.hypot(hqDx, hqDz);
        double hqUx = hqLen > 1e-3 ? (hqDx / hqLen) : 0.0;
        double hqUz = hqLen > 1e-3 ? (hqDz / hqLen) : 0.0;
        double bestRoadScore = -Double.MAX_VALUE;
        double hitX = Double.NaN;
        double hitZ = Double.NaN;
        boolean foundRoad = false;

        if (reg != null) {
            for (StructureRegistry.StructureEntry r : reg.all()) {
                if (r.kind() != StructureRegistry.StructureKind.ROAD_SEGMENT) continue;
                List<int[]> cl = r.roadCenterline();
                if (cl == null || cl.isEmpty()) continue;
                int[] indices = cl.size() >= 2 ? new int[]{0, cl.size() - 1} : new int[]{0};
                for (int endIdx : indices) {
                    int[] ep = cl.get(endIdx);
                    double ex = ep[0] + 0.5;
                    double ez = ep[2] + 0.5;
                    double d = Math.hypot(ex - cx, ez - cz);
                    if (d <= searchR) {
                        double hqAlign = hqLen > 1e-3
                                ? (((ex - cx) / Math.max(1.0, d)) * hqUx + ((ez - cz) / Math.max(1.0, d)) * hqUz)
                                : 0.0;
                        double score = (d <= touchR ? 200.0 : 0.0) + hqAlign * 80.0 - d;
                        if (score > bestRoadScore) {
                            bestRoadScore = score;
                            hitX = ex;
                            hitZ = ez;
                            foundRoad = true;
                        }
                    }
                }
            }
        }

        double refX = foundRoad ? hitX : (hqs != null ? hqs.hqX() : 0.0);
        double refZ = foundRoad ? hitZ : (hqs != null ? hqs.hqZ() : 0.0);
        double fdx = refX - cx;
        double fdz = refZ - cz;
        int dirX = 0;
        int dirZ = 0;
        if (Math.abs(fdx) >= Math.abs(fdz)) {
            dirX = fdx >= 0 ? 1 : -1;
        } else {
            dirZ = fdz >= 0 ? 1 : -1;
        }

        double halfD = dirX != 0 ? halfX : halfZ;
        int baseSx = -dirZ;
        int baseSz = dirX;
        int[] localNorth = rotateFaceXZ("north", e.rotation());

        // 2. Choose red-box corner pocket side: prefer local -Z notch when approaching on local E/W
        //    (avoiding the south bypass apron on local +Z); otherwise maximize clearance to other structures.
        int chosenSx = baseSx;
        int chosenSz = baseSz;
        double bestScore = -Double.MAX_VALUE;
        boolean large49 = halfD >= 23.0;
        double dPadProbe = large49 ? (halfD - 3.0) : (halfD + 6.0);
        double latPadProbe = large49 ? 12.0 : 10.5;

        for (int sign : new int[]{1, -1}) {
            int sx = baseSx * sign;
            int sz = baseSz * sign;
            double px = cx + dirX * dPadProbe + sx * latPadProbe;
            double pz = cz + dirZ * dPadProbe + sz * latPadProbe;
            double northAlign = sx * localNorth[0] + sz * localNorth[1]; // +1 = local -Z empty notch
            double minOther = minClearanceToOtherStructures(reg, e.id(), px, pz);
            double score = northAlign * 100.0 + Math.min(minOther, 40.0);
            if (score > bestScore) {
                bestScore = score;
                chosenSx = sx;
                chosenSz = sz;
            }
        }

        // 3. Pin bay & 3x3 cargo pad cleanly inside the red-box corner pocket (flush with outpost floorY)
        double bayD = large49 ? (halfD - 2.5) : (halfD + 6.0);
        double bayLat = large49 ? 8.0 : 6.5;
        double padD = large49 ? (halfD - 3.0) : (halfD + 6.0);
        double padLat = large49 ? 12.0 : 10.5;
        double joinD = large49 ? (halfD + 3.0) : (halfD + 12.0);
        double appD = large49 ? (halfD + 9.0) : (halfD + 18.0);

        op.bayX = cx + dirX * bayD + chosenSx * bayLat;
        op.bayZ = cz + dirZ * bayD + chosenSz * bayLat;
        op.padX = (int) Math.floor(cx + dirX * padD + chosenSx * padLat);
        op.padZ = (int) Math.floor(cz + dirZ * padD + chosenSz * padLat);
        op.roadJoinX = cx + dirX * joinD;
        op.roadJoinZ = cz + dirZ * joinD;
        op.approachX = cx + dirX * appD;
        op.approachZ = cz + dirZ * appD;
        // Face inward along the driveway (-dir) so trucks pull straight into the bay pocket
        op.bayYaw = Math.toDegrees(Math.atan2(dirX, -dirZ));
        // Always flush with the outpost driveway deck (never overridden to lakebed height!)
        op.bayY = floorY + 1.0;
        op.padY = floorY + 1;
    }

    private static double boxClearance(double px, double pz, double minX, double minZ, double maxX, double maxZ) {
        double dx = Math.max(Math.max(minX - px, px - maxX), 0.0);
        double dz = Math.max(Math.max(minZ - pz, pz - maxZ), 0.0);
        return Math.hypot(dx, dz);
    }

    private static double minClearanceToOtherStructures(StructureRegistry reg, String excludeId, double px, double pz) {
        if (reg == null) return 40.0;
        double best = 40.0;
        for (StructureRegistry.StructureEntry o : reg.all()) {
            if (o.id().equals(excludeId)) continue;
            if (o.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT
                    || o.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                    || o.kind() == StructureRegistry.StructureKind.HQ_INTERNAL_ROAD) continue;
            double d = boxClearance(px, pz, o.minX(), o.minZ(), o.maxX(), o.maxZ());
            if (d < best) best = d;
        }
        return best;
    }

    /**
     * Advances outpost upkeep drain, ore crate generation, HQ refinery queue, and upkeep buffer prep.
     */
    public static int stepEconomy(
            LogisticsStore store,
            int logisticsCenterTier,
            LogisticsConfig cfg,
            double deltaSeconds,
            CreditSpender creditSpender
    ) {
        if (store == null || cfg == null || deltaSeconds <= 0.0) return 0;
        int completedAlloy = 0;

        for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
            if (!op.friendly || op.disabledByDamage) continue;
            double drain = deltaSeconds * cfg.upkeepDrainMultForTier(op.tier);
            if (op.upkeepSecondsRemaining > 0.0) {
                op.upkeepSecondsRemaining = Math.max(0.0, op.upkeepSecondsRemaining - drain);
                if (op.upkeepSecondsRemaining > 0.0) {
                    op.productionProgressSeconds += deltaSeconds;
                    double interval = cfg.outpostProductionIntervalSeconds();
                    while (op.productionProgressSeconds >= interval) {
                        if (op.padOreCrateTiers.size() < cfg.outpostPadMaxCrates()) {
                            op.padOreCrateTiers.add(op.tier);
                            op.productionProgressSeconds -= interval;
                        } else {
                            op.productionProgressSeconds = interval;
                            break;
                        }
                    }
                }
            }
        }

        LogisticsStore.HqLogisticsState hq = store.getHq();
        int dtTicks = Math.max(1, (int) Math.round(deltaSeconds * 20.0));
        if (!hq.refineryQueue.isEmpty()) {
            List<LogisticsStore.RefineryJob> remaining = new ArrayList<>(hq.refineryQueue.size());
            for (LogisticsStore.RefineryJob rj : hq.refineryQueue) {
                LogisticsStore.RefineryJob updated = rj.tickDown(dtTicks);
                if (updated.remainingTicks() <= 0) {
                    hq.refinedAlloyPool += updated.alloyYield();
                    completedAlloy += updated.alloyYield();
                } else {
                    remaining.add(updated);
                }
            }
            hq.refineryQueue.clear();
            hq.refineryQueue.addAll(remaining);
        }

        // 3. Auto-prepare upkeep supply crates from HQ alloy pool + team treasury (strict conservation)
        while (hq.upkeepCrateStock < cfg.hqUpkeepBufferTarget()) {
            int alloyCost = cfg.upkeepCratePrepAlloyCost();
            int creditCost = cfg.upkeepCratePrepCreditsCost();
            if (hq.refinedAlloyPool < alloyCost) break;
            if (creditCost > 0 && (creditSpender == null || !creditSpender.trySpendTreasury(creditCost))) {
                break;
            }
            hq.refinedAlloyPool -= alloyCost;
            hq.upkeepCrateStock++;
        }

        return completedAlloy;
    }

    public static LogisticsStore.RefineryJob enqueueRawOreRefining(
            LogisticsStore store,
            int oreTier,
            int explicitYield,
            int logisticsCenterTier,
            LogisticsConfig cfg
    ) {
        int clampedTier = Math.max(1, Math.min(5, oreTier));
        int yield = explicitYield > 0 ? explicitYield : cfg.alloyYieldForTier(clampedTier);
        int ticks = Math.max(20, cfg.refinerySecondsForLogisticsTier(logisticsCenterTier) * 20);
        LogisticsStore.RefineryJob job = new LogisticsStore.RefineryJob(
                store.allocateRefineryJobId(),
                clampedTier,
                yield,
                ticks,
                ticks
        );
        store.getHq().refineryQueue.add(job);
        return job;
    }

    public static double deliverUpkeepToOutpost(LogisticsStore store, String outpostId, LogisticsConfig cfg) {
        LogisticsStore.OutpostLogisticsState op = store.getOutpost(outpostId);
        if (op == null) return 0.0;
        op.upkeepSecondsRemaining = Math.min(
                cfg.outpostUpkeepMaxSeconds(),
                op.upkeepSecondsRemaining + cfg.outpostUpkeepCrateRestoreSeconds()
        );
        return op.upkeepSecondsRemaining;
    }

    public static int claimRefinedAlloyIngots(LogisticsStore store, int requestedCount) {
        if (store == null || requestedCount <= 0) return 0;
        LogisticsStore.HqLogisticsState hq = store.getHq();
        int take = Math.min(requestedCount, hq.refinedAlloyPool);
        hq.refinedAlloyPool -= take;
        return take;
    }

    public static boolean isOutpostStarved(LogisticsStore store, String outpostId) {
        LogisticsStore.OutpostLogisticsState op = store != null ? store.getOutpost(outpostId) : null;
        return op != null && op.isStarved();
    }

    public static DispatchDecision selectBestDispatchOutpost(LogisticsStore store, LogisticsConfig cfg) {
        if (store == null || cfg == null) return null;
        LogisticsStore.HqLogisticsState hq = store.getHq();
        List<DispatchDecision> candidates = new ArrayList<>();

        for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
            if (!op.friendly || op.disabledByDamage) continue;
            int activeInboundCount = 0;
            for (LogisticsStore.ConvoyMissionRecord c : store.allConvoys()) {
                if (op.outpostId.equals(c.targetOutpostId) && c.state != LogisticsStore.ConvoyFsmState.IDLE_HQ) {
                    activeInboundCount++;
                }
            }
            boolean hasUpkeepStock = hq.upkeepCrateStock > 0;
            double upkeepFrac = Math.max(0.0, Math.min(1.0, op.upkeepSecondsRemaining / Math.max(1.0, cfg.outpostUpkeepMaxSeconds())));
            boolean needsUpkeep = hasUpkeepStock && upkeepFrac < 0.75;
            boolean hasOre = !op.padOreCrateTiers.isEmpty();
            if (!needsUpkeep && !hasOre) continue;

            double score = 0.0;
            if (op.isStarved() && hasUpkeepStock) {
                score += 1000.0;
            } else if (upkeepFrac < 0.35 && hasUpkeepStock) {
                score += 500.0 * (1.0 - upkeepFrac);
            } else if (needsUpkeep) {
                score += 120.0 * (1.0 - upkeepFrac);
            }
            score += op.padOreCrateTiers.size() * 140.0 + (hasOre ? op.tier * 20.0 : 0.0);
            score -= activeInboundCount * 650.0;
            if (score <= 0.0 && activeInboundCount > 0) continue;

            candidates.add(new DispatchDecision(op.outpostId, needsUpkeep, score));
        }

        if (candidates.isEmpty()) return null;
        candidates.sort(Comparator.comparingDouble(DispatchDecision::score).reversed());
        return candidates.get(0);
    }

    static int[] rotateFaceXZ(String face, int rotDeg) {
        int dx = 0;
        int dz = 0;
        String f = face == null ? "south" : face.trim().toLowerCase(java.util.Locale.ROOT);
        switch (f) {
            case "north" -> dz = -1;
            case "east" -> dx = 1;
            case "west" -> dx = -1;
            default -> dz = 1;
        }
        int steps = Math.floorMod(Math.round(rotDeg / 90.0f), 4);
        return switch (steps) {
            case 1 -> new int[]{-dz, dx};
            case 2 -> new int[]{-dx, -dz};
            case 3 -> new int[]{dz, -dx};
            default -> new int[]{dx, dz};
        };
    }

    private static int[] rotateLocalXZ(int lx, int lz, int sx, int sz, int rotDeg) {
        int steps = Math.floorMod(Math.round(rotDeg / 90.0f), 4);
        return switch (steps) {
            case 1 -> new int[]{sz - 1 - lz, lx};
            case 2 -> new int[]{sx - 1 - lx, sz - 1 - lz};
            case 3 -> new int[]{lz, sx - 1 - lx};
            default -> new int[]{lx, lz};
        };
    }
}
