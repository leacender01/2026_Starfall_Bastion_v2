package com.starfall.bastion.warfront;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.state.DifficultyId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 100% pure-Java warfront director algorithms (zero Minecraft imports; covered by 1-second unit tests):
 * - 80% base/outpost progress + 20% elapsed days threat curve
 * - 2F-Plus rotating 3-wave barracks squads + airpad_radar armored spearhead charging
 * - Lane Heat escalation & cooldown decay
 * - Road-connected frontline adjacency graph (border friendly/enemy outposts)
 * - Outpost capture / recapture / grace period state machine
 * - Structure integrity hysteresis (<50% disable -> >=75% recover)
 * - Hard redline block protection filter for mortar/breacher blasts
 * - Weather difficulty matrix & Blood Moon cadence
 * - Daytime HVT T1/T2/T3 contract unlocks & independent per-tier cooldowns
 */
public final class WarfrontDirectorLogic {
    public record ThreatResult(double score, int threatTier, double baseRatio, double dayRatio) {}

    public record SpearheadSpec(String vehicleEntityId, int escortCount, List<String> escortRoles, String label) {}

    public enum ContestEvent {
        NONE,
        CAPTURED_BY_FRIENDLY,
        LOST_TO_ENEMY
    }

    public record ContestStepResult(double newProgress, ContestEvent event, String reason) {}

    public record IntegrityResult(double ratio, boolean disabled, boolean changedDisabled) {}

    public record AdjacencyResult(
            Map<String, Set<String>> neighbors,
            Set<String> borderFriendly,
            Set<String> borderEnemy
    ) {}

    public record ContractValidation(boolean ok, String reason, WarfrontConfig.ContractDef def) {}

    public record FrontlinePair(String friendlyOutpostId, String enemyOutpostId) {}

    private static final Set<String> PROTECTED_NAMESPACES = Set.of(
            "ae2",
            "celestech",
            "mffs",
            "securitycraft",
            "create",
            "createbigcannons",
            "ritchiesprojectilelib",
            "oritech",
            "tacz_turrets"
    );

    private static final Set<String> PROTECTED_EXACT_BLOCKS = Set.of(
            "starfall_bastion:bastion_core",
            "starfall_bastion:foxhole_relic_crate",
            "starfall_bastion:raw_ore_crate",
            "starfall_bastion:upkeep_supply_crate",
            "starfall_bastion:refined_alloy_crate",
            "starfall_bastion:ammo_supply_crate",
            "starfall_bastion:medical_supply_crate",
            "minecraft:bedrock",
            "minecraft:barrier",
            "minecraft:end_portal_frame",
            "minecraft:beacon"
    );

    private static final Set<String> PROTECTED_SLOTS_INTERIOR = Set.of(
            "command_hub",
            "ae2_logistics_center",
            "reactor_plant",
            "arms_logistics",
            "airpad_radar",
            "field_hospital"
    );

    private WarfrontDirectorLogic() {}

    /**
     * 80% base/outpost progress + 20% elapsed days threat curve -> [0.0..1.0] & tier [1..5].
     */
    public static ThreatResult computeThreatScore(
            StructureRegistry reg,
            WarfrontStore store,
            int dayNumber,
            WarfrontConfig cfg
    ) {
        int slotCount = 0;
        int tierSum = 0;
        int totalOutposts = 0;
        int friendlyOutposts = 0;
        if (reg != null) {
            for (StructureRegistry.StructureEntry e : reg.all()) {
                if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                    slotCount++;
                    tierSum += Math.max(0, Math.min(5, e.tier()));
                } else if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                    totalOutposts++;
                    boolean isFriendly = store != null && store.getOutpost(e.id()) != null
                            ? store.getOutpost(e.id()).owner == WarfrontStore.Faction.FRIENDLY
                            : e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY;
                    if (isFriendly) friendlyOutposts++;
                }
            }
        }
        double avgSlotRatio = slotCount > 0 ? Math.min(1.0, tierSum / (slotCount * 5.0)) : 0.0;
        double outpostRatio = totalOutposts > 0 ? Math.min(1.0, friendlyOutposts / (double) totalOutposts) : 0.0;
        double baseRatio = Math.max(0.0, Math.min(1.0, avgSlotRatio * 0.65 + outpostRatio * 0.35));
        double dayRatio = Math.max(0.0, Math.min(1.0, Math.max(0, dayNumber - 1) / (double) Math.max(1, cfg.daysScaleCap())));
        double score = Math.max(0.0, Math.min(1.0, baseRatio * cfg.baseProgressWeight() + dayRatio * cfg.daysWeight()));
        int tier;
        if (score >= 0.78) tier = 5;
        else if (score >= 0.58) tier = 4;
        else if (score >= 0.38) tier = 3;
        else if (score >= 0.20) tier = 2;
        else tier = 1;
        return new ThreatResult(score, tier, baseRatio, dayRatio);
    }

    /**
     * Track 1: 3-wave rotating friendly barracks squad composition linked to arms_logistics & field_hospital tiers.
     */
    public static List<String> selectRotatingWaveRoles(int cycleIndex, int armsTier, int hospitalTier) {
        int cycle = Math.floorMod(cycleIndex, 3);
        int arms = Math.max(0, Math.min(5, armsTier));
        int hosp = Math.max(0, Math.min(5, hospitalTier));
        if (cycle == 0) {
            // Wave 1: Standard Assault Line
            if (arms >= 3) return List.of("rifleman", "rifleman", "heavy", "marksman");
            return List.of("rifleman", "rifleman", "rifleman", "sapper");
        } else if (cycle == 1) {
            // Wave 2: Support AT + Medic
            String support = hosp >= 1 ? "medic" : "rifleman";
            String anti = arms >= 2 ? "at" : "marksman";
            return List.of("rifleman", support, anti, "rifleman");
        } else {
            // Wave 3: Heavy Suppress & Sapper
            String heavy2 = arms >= 2 ? "heavy" : "rifleman";
            String spec = arms >= 4 ? "at" : "sapper";
            return List.of("heavy", heavy2, spec, hosp >= 2 ? "medic" : "rifleman");
        }
    }

    /**
     * Track 2: Charges armored spearhead meter while HQ power grid is online.
     * Higher airpad_radar tiers charge slightly faster (up to +25% at T5).
     */
    public static boolean stepSpearheadCharge(
            WarfrontStore store,
            boolean powerOnline,
            int airpadTier,
            int dtTicks,
            WarfrontConfig cfg
    ) {
        if (store == null || !powerOnline || dtTicks <= 0) return false;
        double cur = store.getSpearheadChargeRatio();
        if (cur >= 1.0) return false;
        double speedBonus = 1.0 + Math.max(0, Math.min(5, airpadTier)) * 0.05;
        double inc = (dtTicks / 20.0) * speedBonus / Math.max(1.0, cfg.spearheadChargeSeconds());
        double next = Math.min(1.0, cur + inc);
        store.setSpearheadChargeRatio(next);
        return next >= 1.0;
    }

    public static SpearheadSpec resolveSpearheadSpec(int airpadTier) {
        int t = Math.max(0, Math.min(5, airpadTier));
        if (t >= 4) {
            return new SpearheadSpec("superbwarfare:bmp_2", 4,
                    List.of("heavy", "at", "medic", "marksman"),
                    "T4/T5 BMP-2 重型步坦矛頭排");
        }
        if (t >= 2) {
            return new SpearheadSpec("superbwarfare:lav_150", 4,
                    List.of("rifleman", "heavy", "at", "medic"),
                    "T2/T3 LAV-150 輪式裝甲矛頭排");
        }
        return new SpearheadSpec("", 6,
                List.of("heavy", "heavy", "at", "medic", "marksman", "rifleman"),
                "T0/T1 重裝精銳步兵突擊排");
    }

    public static int laneHeatLevel(double heat, WarfrontConfig cfg) {
        if (heat >= cfg.laneHeatLv3Threshold()) return 3;
        if (heat >= cfg.laneHeatLv2Threshold()) return 2;
        return 1;
    }

    public static double stepLaneHeat(double currentHeat, boolean playerCombatActive, int dtTicks, WarfrontConfig cfg) {
        double h = Math.max(0.0, Math.min(100.0, currentHeat));
        double dtSec = Math.max(0, dtTicks) / 20.0;
        if (playerCombatActive) {
            h += (cfg.laneHeatGainPerPlayerCombat() * (dtSec / 10.0));
        } else {
            h -= (cfg.laneHeatDecayPerMinute() * (dtSec / 60.0));
        }
        return Math.max(0.0, Math.min(100.0, h));
    }

    /**
     * Builds road-connected outpost adjacency graph so enemy counterattacks & Night Surges
     * occur strictly at real frontline border outposts (focusing player-active/high-heat lanes).
     */
    public static AdjacencyResult computeFrontlineAdjacency(StructureRegistry reg, WarfrontStore store) {
        Map<String, StructureRegistry.StructureEntry> ops = new LinkedHashMap<>();
        if (reg != null) {
            for (StructureRegistry.StructureEntry e : reg.all()) {
                if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                    ops.put(e.id(), e);
                }
            }
        }
        Map<String, Set<String>> neighbors = new LinkedHashMap<>();
        for (String id : ops.keySet()) neighbors.put(id, new LinkedHashSet<>());

        if (reg != null) {
            for (StructureRegistry.StructureEntry r : reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT)) {
                List<int[]> pts = r.roadCenterline();
                if (pts == null || pts.size() < 2) continue;
                int[] a = pts.get(0);
                int[] b = pts.get(pts.size() - 1);
                String opA = findNearestOutpostId(ops, a[0], a[2], 72.0);
                String opB = findNearestOutpostId(ops, b[0], b[2], 72.0);
                if (opA != null && opB != null && !opA.equals(opB)) {
                    neighbors.get(opA).add(opB);
                    neighbors.get(opB).add(opA);
                }
            }
        }
        // Fallback geometric proximity links for any isolated outpost so no outpost is permanently deadlocked
        List<String> ids = new ArrayList<>(ops.keySet());
        for (String id : ids) {
            if (!neighbors.get(id).isEmpty()) continue;
            StructureRegistry.StructureEntry me = ops.get(id);
            double mx = (me.minX() + me.maxX()) * 0.5;
            double mz = (me.minZ() + me.maxZ()) * 0.5;
            String closest = null;
            double bestD2 = Double.MAX_VALUE;
            for (String oid : ids) {
                if (oid.equals(id)) continue;
                StructureRegistry.StructureEntry o = ops.get(oid);
                double ox = (o.minX() + o.maxX()) * 0.5;
                double oz = (o.minZ() + o.maxZ()) * 0.5;
                double d2 = (ox - mx) * (ox - mx) + (oz - mz) * (oz - mz);
                if (d2 < bestD2) {
                    bestD2 = d2;
                    closest = oid;
                }
            }
            if (closest != null) {
                neighbors.get(id).add(closest);
                neighbors.get(closest).add(id);
            }
        }

        Set<String> borderFriendly = new LinkedHashSet<>();
        Set<String> borderEnemy = new LinkedHashSet<>();
        for (Map.Entry<String, StructureRegistry.StructureEntry> e : ops.entrySet()) {
            String id = e.getKey();
            WarfrontStore.Faction owner = effectiveOwner(e.getValue(), store);
            for (String nb : neighbors.getOrDefault(id, Set.of())) {
                StructureRegistry.StructureEntry nbEntry = ops.get(nb);
                if (nbEntry == null) continue;
                WarfrontStore.Faction nbOwner = effectiveOwner(nbEntry, store);
                if (owner != nbOwner) {
                    if (owner == WarfrontStore.Faction.FRIENDLY) borderFriendly.add(id);
                    else borderEnemy.add(id);
                    break;
                }
            }
        }
        return new AdjacencyResult(
                Collections.unmodifiableMap(neighbors),
                Collections.unmodifiableSet(borderFriendly),
                Collections.unmodifiableSet(borderEnemy)
        );
    }

    private static WarfrontStore.Faction effectiveOwner(StructureRegistry.StructureEntry e, WarfrontStore store) {
        if (store != null) {
            WarfrontStore.OutpostWarState st = store.getOutpost(e.id());
            if (st != null && st.owner != null) return st.owner;
        }
        return e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                ? WarfrontStore.Faction.FRIENDLY
                : WarfrontStore.Faction.ENEMY;
    }

    private static String findNearestOutpostId(Map<String, StructureRegistry.StructureEntry> ops, int x, int z, double maxDist) {
        String best = null;
        double bestD2 = maxDist * maxDist;
        for (StructureRegistry.StructureEntry e : ops.values()) {
            double cx = (e.minX() + e.maxX()) * 0.5;
            double cz = (e.minZ() + e.maxZ()) * 0.5;
            double d2 = (cx - x) * (cx - x) + (cz - z) * (cz - z);
            if (d2 <= bestD2) {
                bestD2 = d2;
                best = e.id();
            }
        }
        return best;
    }

    public static List<String> selectGarrisonRolesForTier(int outpostTier) {
        int t = Math.max(1, Math.min(5, outpostTier));
        return switch (t) {
            case 1 -> List.of("rifleman", "rifleman", "heavy");
            case 2 -> List.of("rifleman", "rifleman", "heavy", "marksman");
            case 3 -> List.of("rifleman", "heavy", "marksman", "at");
            case 4 -> List.of("heavy", "heavy", "marksman", "at", "breacher");
            default -> List.of("heavy", "heavy", "marksman", "at", "breacher", "mortar");
        };
    }

    /**
     * Picks the active opposing frontline outpost pair for visible tug-of-war clashes.
     * Prefers highest laneHeat (tie-broken by closest to HQ) across border outposts,
     * falling back to the closest friendly/enemy pair even during post-capture grace.
     */
    public static FrontlinePair pickActiveFrontlinePair(
            AdjacencyResult adj,
            StructureRegistry reg,
            WarfrontStore store,
            int hqX,
            int hqZ
    ) {
        if (reg == null) return new FrontlinePair("", "");
        String bestFriendly = null;
        String bestEnemy = null;
        double bestScore = -Double.MAX_VALUE;

        if (adj != null && !adj.borderFriendly().isEmpty()) {
            for (String fId : adj.borderFriendly()) {
                StructureRegistry.StructureEntry fe = reg.get(fId);
                if (fe == null) continue;
                WarfrontStore.OutpostWarState st = store != null ? store.getOutpost(fId) : null;
                double heat = st != null ? st.laneHeat : 0.0;
                double fcx = (fe.minX() + fe.maxX()) * 0.5;
                double fcz = (fe.minZ() + fe.maxZ()) * 0.5;
                double dHq = Math.hypot(fcx - hqX, fcz - hqZ);
                for (String nb : adj.neighbors().getOrDefault(fId, Set.of())) {
                    if (!adj.borderEnemy().contains(nb)) continue;
                    StructureRegistry.StructureEntry ee = reg.get(nb);
                    if (ee == null) continue;
                    double ecx = (ee.minX() + ee.maxX()) * 0.5;
                    double ecz = (ee.minZ() + ee.maxZ()) * 0.5;
                    double sep = Math.hypot(ecx - fcx, ecz - fcz);
                    double score = heat * 4.0 - dHq * 0.02 - sep * 0.01;
                    if (score > bestScore) {
                        bestScore = score;
                        bestFriendly = fId;
                        bestEnemy = nb;
                    }
                }
            }
        }
        if (bestFriendly != null && bestEnemy != null) {
            return new FrontlinePair(bestFriendly, bestEnemy);
        }

        // Geometric fallback if graph has no direct border edge (e.g. disconnected island / all captured)
        List<StructureRegistry.StructureEntry> friendlies = new ArrayList<>();
        List<StructureRegistry.StructureEntry> enemies = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    && e.kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY) continue;
            if (effectiveOwner(e, store) == WarfrontStore.Faction.FRIENDLY) friendlies.add(e);
            else enemies.add(e);
        }
        double bestDist = Double.MAX_VALUE;
        for (StructureRegistry.StructureEntry fe : friendlies) {
            double fcx = (fe.minX() + fe.maxX()) * 0.5;
            double fcz = (fe.minZ() + fe.maxZ()) * 0.5;
            for (StructureRegistry.StructureEntry ee : enemies) {
                double ecx = (ee.minX() + ee.maxX()) * 0.5;
                double ecz = (ee.minZ() + ee.maxZ()) * 0.5;
                double d = Math.hypot(ecx - fcx, ecz - fcz);
                if (d < bestDist) {
                    bestDist = d;
                    bestFriendly = fe.id();
                    bestEnemy = ee.id();
                }
            }
        }
        if (bestFriendly == null && !friendlies.isEmpty()) bestFriendly = friendlies.get(0).id();
        if (bestEnemy == null && !enemies.isEmpty()) bestEnemy = enemies.get(0).id();
        return new FrontlinePair(bestFriendly == null ? "" : bestFriendly, bestEnemy == null ? "" : bestEnemy);
    }

    /**
     * Picks priority border outpost target for enemy Night Surge / counterattack:
     * strictly focuses highest laneHeat (player-pushed frontline).
     */
    public static String pickPriorityCounterattackTarget(Set<String> borderFriendly, WarfrontStore store, long nowGameTime) {
        if (borderFriendly == null || borderFriendly.isEmpty()) return null;
        String best = null;
        double bestScore = -Double.MAX_VALUE;
        for (String id : borderFriendly) {
            WarfrontStore.OutpostWarState st = store != null ? store.getOutpost(id) : null;
            if (st != null && st.graceUntilGameTime > nowGameTime) continue;
            double heat = st != null ? st.laneHeat : 0.0;
            double tierBonus = st != null ? st.tier * 2.5 : 0.0;
            double score = heat * 2.0 + tierBonus;
            if (score > bestScore) {
                bestScore = score;
                best = id;
            }
        }
        return best;
    }

    /**
     * Outpost capture / recapture state machine:
     * - Friendly capture: 0 -> +100 in captureHoldSeconds when friendly present & zero enemies.
     * - Enemy recapture: 0 -> -100 in enemyRecaptureSeconds when enemies present & zero friendlies (or outpost disabled & undefended),
     *   blocked during post-capture grace period.
     */
    public static ContestStepResult stepOutpostContest(
            WarfrontStore.OutpostWarState state,
            int friendlyCount,
            int enemyCount,
            boolean isBorderAdjacent,
            long nowGameTime,
            int dtTicks,
            WarfrontConfig cfg
    ) {
        if (state == null || dtTicks <= 0) {
            return new ContestStepResult(state == null ? 0.0 : state.contestProgress, ContestEvent.NONE, "noop");
        }
        double dtSec = dtTicks / 20.0;
        double prog = state.contestProgress;

        if (state.owner == WarfrontStore.Faction.ENEMY) {
            if (friendlyCount > 0 && enemyCount == 0) {
                double rate = 100.0 / Math.max(1.0, cfg.captureHoldSeconds());
                prog = Math.min(100.0, prog + rate * dtSec);
                state.contestProgress = prog;
                if (prog >= 100.0) {
                    state.owner = WarfrontStore.Faction.FRIENDLY;
                    state.contestProgress = 0.0;
                    state.graceUntilGameTime = nowGameTime + cfg.postCaptureGraceSeconds() * 20L;
                    return new ContestStepResult(0.0, ContestEvent.CAPTURED_BY_FRIENDLY, "captured");
                }
                return new ContestStepResult(prog, ContestEvent.NONE, "capturing");
            }
            if (enemyCount > 0 && friendlyCount == 0 && prog > 0.0) {
                prog = Math.max(0.0, prog - (100.0 / 10.0) * dtSec);
                state.contestProgress = prog;
            }
            return new ContestStepResult(prog, ContestEvent.NONE, "contested_or_idle");
        }

        // Currently FRIENDLY
        if (state.graceUntilGameTime > nowGameTime) {
            state.contestProgress = 0.0;
            return new ContestStepResult(0.0, ContestEvent.NONE, "grace_protected");
        }
        if (!isBorderAdjacent && !state.disabled) {
            if (prog < 0.0) {
                prog = Math.min(0.0, prog + (100.0 / 10.0) * dtSec);
                state.contestProgress = prog;
            }
            return new ContestStepResult(prog, ContestEvent.NONE, "rear_safe");
        }
        if (enemyCount > 0 && friendlyCount == 0) {
            double rate = 100.0 / Math.max(1.0, cfg.enemyRecaptureSeconds());
            double mult = state.disabled ? 1.5 : 1.0;
            prog = Math.max(-100.0, prog - rate * mult * dtSec);
            state.contestProgress = prog;
            if (prog <= -100.0) {
                state.owner = WarfrontStore.Faction.ENEMY;
                state.contestProgress = 0.0;
                state.graceUntilGameTime = nowGameTime + 60L * 20L; // brief 60s anti-flip-flop
                return new ContestStepResult(0.0, ContestEvent.LOST_TO_ENEMY, "lost");
            }
            return new ContestStepResult(prog, ContestEvent.NONE, "enemy_recapturing");
        }
        if (friendlyCount > 0 && enemyCount == 0 && prog < 0.0) {
            prog = Math.min(0.0, prog + (100.0 / 8.0) * dtSec);
            state.contestProgress = prog;
        }
        return new ContestStepResult(prog, ContestEvent.NONE, "friendly_held");
    }

    /**
     * Hysteresis integrity evaluator:
     * - ratio < disableThreshold (0.50) -> disabled = true
     * - stays disabled until ratio >= recoverThreshold (0.75) -> disabled = false
     */
    public static IntegrityResult evaluateStructureIntegrity(
            int damagedBlocks,
            int maxBlocks,
            boolean currentlyDisabled,
            double disableThreshold,
            double recoverThreshold
    ) {
        int max = Math.max(1, maxBlocks);
        int dmg = Math.max(0, Math.min(max, damagedBlocks));
        double ratio = Math.max(0.0, Math.min(1.0, (max - dmg) / (double) max));
        boolean nextDisabled = currentlyDisabled;
        if (!currentlyDisabled && ratio < disableThreshold) {
            nextDisabled = true;
        } else if (currentlyDisabled && ratio >= recoverThreshold) {
            nextDisabled = false;
        }
        return new IntegrityResult(ratio, nextDisabled, nextDisabled != currentlyDisabled);
    }

    /**
     * Hard redline block protection filter for mortar & breacher siege blasts:
     * - Strictly forbids damaging thin crust, roads, Bastion Core, AE2, CelesTech, MFFS, SecurityCraft,
     *   Create/CBC, Oritech, and protected HQ inner facility slots (except barracks outer shell).
     * - Returns the matching StructureEntry ID if breakable (or "" for player-placed non-registry field blocks),
     *   or null if PROTECTED (must NEVER be broken).
     */
    public static String evaluateProtectedBlockFilter(
            String blockId,
            StructureRegistry reg,
            int x,
            int y,
            int z,
            int minCutY
    ) {
        if (y <= minCutY + 1) return null;
        String id = blockId == null ? "" : blockId.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty() || "minecraft:air".equals(id) || "minecraft:cave_air".equals(id) || "minecraft:water".equals(id)) {
            return null;
        }
        if (PROTECTED_EXACT_BLOCKS.contains(id)) return null;
        int colon = id.indexOf(':');
        String ns = colon > 0 ? id.substring(0, colon) : "";
        if (PROTECTED_NAMESPACES.contains(ns)) return null;
        if (id.contains("cable") || id.contains("conduit") || id.contains("pipe") || id.contains("wire")) {
            return null;
        }

        if (reg == null) return "";
        List<StructureRegistry.StructureEntry> hits = reg.findContaining(x, y, z);
        if (hits.isEmpty()) {
            // Outside any system structure -> reject natural terrain crust/grass/stone/dirt; allow player fortifications only via caller check
            return null;
        }
        String breakableId = null;
        for (StructureRegistry.StructureEntry e : hits) {
            switch (e.kind()) {
                case ROAD_SEGMENT, HQ_INTERNAL_ROAD, MINE_SPUR_ROAD -> {
                    if (isNearRoadCenterline(e, x, y, z)) {
                        return null;
                    }
                    // Coarse diagonal AABB outside actual road surface: do not block outpost/gate shell evaluation
                }
                case HQ_BASTION, CITADEL_SHELL, POI, SEA_HARBOR -> {
                    return null;
                }
                case HQ_SLOT -> {
                    if (e.slotId() != null && PROTECTED_SLOTS_INTERIOR.contains(e.slotId())) {
                        return null;
                    }
                    if ("barracks_quarters".equals(e.slotId())) {
                        // Allow outer shell ring damage on barracks (not center floor)
                        boolean onEdge = (x <= e.minX() + 2 || x >= e.maxX() - 2 || z <= e.minZ() + 2 || z >= e.maxZ() - 2 || y >= e.maxY() - 2);
                        if (!onEdge) return null;
                        breakableId = e.id();
                    } else {
                        return null;
                    }
                }
                case PLAYER_FORTIFICATION -> {
                    breakableId = e.id();
                }
                case HQ_PERIMETER -> {
                    int hqBaseY = reg.getHqState() != null ? reg.getHqState().baseY() : (minCutY + 2);
                    boolean onWallRing = (x <= e.minX() + 4 || x >= e.maxX() - 4 || z <= e.minZ() + 4 || z >= e.maxZ() - 4);
                    if (!onWallRing || y < hqBaseY) return null;
                    breakableId = e.id();
                }
                case HQ_GATE -> {
                    if (y < e.originY()) return null;
                    breakableId = e.id();
                }
                case OUTPOST_FRIENDLY, OUTPOST_ENEMY -> {
                    if (y < e.originY()) return null;
                    breakableId = e.id();
                }
                case PLAYER_EMPLACEMENT -> {
                    // Emplacements are entity-bound; protect pedestal
                    return null;
                }
            }
        }
        return breakableId;
    }

    private static boolean isNearRoadCenterline(StructureRegistry.StructureEntry road, int x, int y, int z) {
        List<int[]> pts = road.roadCenterline();
        if (pts == null || pts.isEmpty()) return true;
        double halfW = Math.max(2.0, road.roadWidth() * 0.5 + 1.5);
        double maxD2 = halfW * halfW;
        for (int i = 0; i < pts.size(); i++) {
            int[] a = pts.get(i);
            if (a.length < 3) continue;
            if (i + 1 < pts.size()) {
                int[] b = pts.get(i + 1);
                if (b.length >= 3) {
                    double dx = b[0] - a[0];
                    double dz = b[2] - a[2];
                    double len2 = dx * dx + dz * dz;
                    double t = len2 < 1e-4 ? 0.0 : Math.max(0.0, Math.min(1.0, ((x - a[0]) * dx + (z - a[2]) * dz) / len2));
                    double px = a[0] + dx * t;
                    double pz = a[2] + dz * t;
                    double py = a[1] + (b[1] - a[1]) * t;
                    if (Math.abs(y - py) <= 3.0 && ((x - px) * (x - px) + (z - pz) * (z - pz)) <= maxD2) {
                        return true;
                    }
                    continue;
                }
            }
            if (Math.abs(y - a[1]) <= 3 && ((x - a[0]) * (x - a[0]) + (z - a[2]) * (z - a[2])) <= maxD2) {
                return true;
            }
        }
        return false;
    }

    public static boolean isBloodMoonDay(int dayNumber, DifficultyId diff, WarfrontConfig cfg) {
        if (dayNumber <= 0) return false;
        int period = cfg.bloodMoonPeriodDays(diff != null ? diff.id() : "standard");
        return dayNumber >= period && (dayNumber % period) == 0;
    }

    public static String pickNightWeather(DifficultyId diff, long seed, WarfrontConfig cfg) {
        Map<String, Integer> weights = cfg.weatherWeights(diff != null ? diff.id() : "standard");
        int total = 0;
        for (int w : weights.values()) total += Math.max(0, w);
        if (total <= 0) return "calm";
        long mixed = seed ^ (seed >>> 33);
        mixed *= 0xff51afd7ed558ccdL;
        mixed ^= mixed >>> 33;
        int roll = Math.floorMod((int) (mixed & 0x7FFFFFFFL), total);
        int acc = 0;
        for (Map.Entry<String, Integer> e : weights.entrySet()) {
            acc += Math.max(0, e.getValue());
            if (roll < acc) return e.getKey();
        }
        return "calm";
    }

    public static int resolveMaxBaseTechTierForContract(StructureRegistry reg, int contractTier) {
        if (reg == null) return 0;
        if (contractTier == 2) {
            return Math.max(slotTier(reg, "command_hub"),
                    Math.max(slotTier(reg, "arms_logistics"), slotTier(reg, "barracks_quarters")));
        }
        if (contractTier == 3) {
            return Math.max(slotTier(reg, "airpad_radar"), slotTier(reg, "command_hub"));
        }
        return slotTier(reg, "command_hub");
    }

    private static int slotTier(StructureRegistry reg, String slotId) {
        StructureRegistry.StructureEntry e = reg.findBySlot(slotId);
        return e == null ? 0 : Math.max(0, e.tier());
    }

    public static ContractValidation validateContractAccept(
            WarfrontStore store,
            StructureRegistry reg,
            String rawTypeOrTier,
            long nowGameTime,
            long dayTime,
            boolean paused,
            WarfrontConfig cfg
    ) {
        if (store == null) return new ContractValidation(false, "戰區狀態未就緒。", null);
        if (paused) return new ContractValidation(false, "核心暫停期間無法接取合約。", null);
        long tod = Math.floorMod(dayTime, 24000L);
        if (tod >= 12000L) return new ContractValidation(false, "入夜後無法接取白日 HVT 合約，請於白天執行。", null);
        if (store.getContract().active) {
            return new ContractValidation(false, "目前已有進行中的合約：" + store.getContract().contractType, null);
        }
        String key = rawTypeOrTier == null ? "hvt_officer" : rawTypeOrTier.trim().toLowerCase(Locale.ROOT);
        WarfrontConfig.ContractDef def = switch (key) {
            case "t1", "1", "hvt", "hvt_officer" -> cfg.contract("hvt_officer");
            case "t2", "2", "radar", "jammer", "radar_jammer_strike" -> cfg.contract("radar_jammer_strike");
            case "t3", "3", "armor", "convoy", "armor_convoy_intercept" -> cfg.contract("armor_convoy_intercept");
            default -> cfg.contract(key);
        };
        if (def == null) {
            return new ContractValidation(false, "未知合約類型：" + rawTypeOrTier + "（可用：hvt_officer/t1, radar_jammer_strike/t2, armor_convoy_intercept/t3）", null);
        }
        int baseTier = resolveMaxBaseTechTierForContract(reg, def.tier());
        if (baseTier < def.minBaseTier()) {
            String reqDesc = def.tier() == 2 ? "指揮中樞/軍械/兵營 T" + def.minBaseTier() : "載具機庫/指揮中樞 T" + def.minBaseTier();
            return new ContractValidation(false, "科技階級不足，解鎖 " + def.label() + " 需先達 " + reqDesc + "（目前 T" + baseTier + "）。", def);
        }
        long cdUntil = store.getContract().tierCooldownUntilGameTime.getOrDefault(def.tier(), 0L);
        if (cdUntil > nowGameTime) {
            long remSec = Math.max(1L, (cdUntil - nowGameTime + 19L) / 20L);
            return new ContractValidation(false, "T" + def.tier() + " 合約獨立冷卻中（剩餘 " + remSec + " 秒）。", def);
        }
        return new ContractValidation(true, "ok", def);
    }

    /**
     * Pure-Java lookahead waypoint advancement that avoids carrotIdx corner-cut starvation.
     * Checks k in [currentWpIdx .. min(size-1, currentWpIdx+2)] and advances past the furthest reached
     * or segment-passed waypoint within the local window.
     */
    public static int advanceWaypointIndexLookahead(
            List<double[]> route,
            int currentWpIdx,
            double x,
            double z,
            double reachDist
    ) {
        if (route == null || route.isEmpty()) return 0;
        int last = route.size() - 1;
        int wpIdx = Math.max(0, Math.min(last, currentWpIdx));
        int maxLook = Math.min(last, wpIdx + 2);
        for (int k = maxLook; k >= wpIdx; k--) {
            double[] wk = route.get(k);
            double dist = Math.hypot(wk[0] - x, wk[2] - z);
            if (dist <= reachDist) {
                return Math.min(last, k + 1);
            }
            if (k > 0 && dist <= reachDist * 2.0) {
                double[] prev = route.get(k - 1);
                double sx = wk[0] - prev[0];
                double sz = wk[2] - prev[2];
                double segLenSq = sx * sx + sz * sz;
                if (segLenSq > 1e-3) {
                    double px = x - wk[0];
                    double pz = z - wk[2];
                    if (sx * px + sz * pz >= 0.0) {
                        return Math.min(last, k + 1);
                    }
                }
            }
        }
        return wpIdx;
    }

    /**
     * Computes a deterministic outpost exterior approach anchor strictly from a fixed reference
     * origin (never live moving unit coordinates) to eliminate 45-degree sector ping-pong.
     * - Vehicles always share the single fixed anchor at r=20.5m along the approach bearing.
     * - Dismounted infantry spread deterministically within +/-28 deg around that bearing at r in [19.0, 21.5].
     */
    public static double[] resolveFixedOutpostApproachPoint(
            double cx,
            double cy,
            double cz,
            double refX,
            double refZ,
            boolean isVehicle,
            int squadHash,
            int slotIndex
    ) {
        double dx = refX - cx;
        double dz = refZ - cz;
        if (Math.hypot(dx, dz) < 1e-3) {
            dx = 1.0;
            dz = 0.0;
        }
        double baseAng = Math.atan2(dz, dx);
        if (isVehicle) {
            return new double[]{cx + Math.cos(baseAng) * 20.5, cy, cz + Math.sin(baseAng) * 20.5};
        }
        double maxSpread = Math.toRadians(28.0);
        int sqOff = Math.floorMod(squadHash, 5) - 2; // [-2..2]
        double slotOff = ((slotIndex & 3) - 1.5) * 0.16; // [-0.24..0.24] rad
        double angOff = Math.max(-maxSpread, Math.min(maxSpread, sqOff * 0.10 + slotOff));
        double ang = baseAng + angOff;
        double baseR = 19.0 + (Math.floorMod(slotIndex, 4) * (2.5 / 3.0)); // [19.0..21.5]
        return new double[]{cx + Math.cos(ang) * baseR, cy, cz + Math.sin(ang) * baseR};
    }

    /**
     * Projects (ux, uz) onto a polyline and returns the nearest forward waypoint index
     * so route cache refreshes never rewind units back to waypoint 0.
     */
    public static int projectNearestForwardWaypointIndex(
            List<double[]> waypoints,
            double ux,
            double uz
    ) {
        if (waypoints == null || waypoints.size() <= 1) return 0;
        int bestSeg = 0;
        double bestT = 0.0;
        double bestD2 = Double.MAX_VALUE;
        for (int i = 0; i < waypoints.size() - 1; i++) {
            double[] a = waypoints.get(i);
            double[] b = waypoints.get(i + 1);
            double sx = b[0] - a[0];
            double sz = b[2] - a[2];
            double len2 = sx * sx + sz * sz;
            double t = len2 > 1e-6 ? ((ux - a[0]) * sx + (uz - a[2]) * sz) / len2 : 0.0;
            t = Math.max(0.0, Math.min(1.0, t));
            double px = a[0] + t * sx;
            double pz = a[2] + t * sz;
            double d2 = (ux - px) * (ux - px) + (uz - pz) * (uz - pz);
            if (d2 < bestD2) {
                bestD2 = d2;
                bestSeg = i;
                bestT = t;
            }
        }
        if (bestSeg == 0 && bestT < 0.05) {
            return 0;
        }
        return Math.min(waypoints.size() - 1, bestSeg + 1);
    }

    /**
     * Point-in-polygon check in XZ plane for curved HQ compound hulls (after AABB quick-reject).
     */
    public static boolean pointInPolygonXZ(double x, double z, List<int[]> poly) {
        if (poly == null || poly.size() < 3) return false;
        boolean inside = false;
        int n = poly.size();
        for (int i = 0, j = n - 1; i < n; j = i++) {
            int[] pi = poly.get(i);
            int[] pj = poly.get(j);
            if (pi == null || pj == null || pi.length < 2 || pj.length < 2) continue;
            double xi = pi[0], zi = pi[1];
            double xj = pj[0], zj = pj[1];
            boolean intersect = ((zi > z) != (zj > z))
                    && (x < (xj - xi) * (z - zi) / ((zj - zi) + (zj == zi ? 1e-12 : 0.0)) + xi);
            if (intersect) inside = !inside;
        }
        return inside;
    }

    /**
     * Trims or orthogonally projects a leading waypoint when the snapped start node lies behind
     * (fromX, fromZ) relative to w1 so mid-segment replans never U-turn backward.
     */
    public static void trimLeadingBackwardWaypoint(List<double[]> waypoints, double fromX, double fromZ) {
        if (waypoints == null || waypoints.size() < 2) return;
        double[] w0 = waypoints.get(0);
        double[] w1 = waypoints.get(1);
        double d0 = Math.hypot(w0[0] - fromX, w0[2] - fromZ);
        double dot = (w0[0] - fromX) * (w1[0] - w0[0]) + (w0[2] - fromZ) * (w1[2] - w0[2]);
        if (dot < 0.0 && d0 < 52.0) {
            double sx = w1[0] - w0[0];
            double sz = w1[2] - w0[2];
            double sLen2 = sx * sx + sz * sz;
            if (sLen2 > 1e-4) {
                double t = Math.max(0.0, Math.min(1.0, ((fromX - w0[0]) * sx + (fromZ - w0[2]) * sz) / sLen2));
                if (t >= 0.90) {
                    waypoints.remove(0);
                } else {
                    waypoints.set(0, new double[]{
                            w0[0] + t * sx,
                            w0[1] + t * (w1[1] - w0[1]),
                            w0[2] + t * sz
                    });
                }
            } else {
                waypoints.remove(0);
            }
        }
    }

    /**
     * Pure-Java exact segment-vs-circle intersection test in the XZ plane.
     * Returns true if the closest point on segment (ax,az)->(bx,bz) to (cx,cz) is within radius r.
     */
    public static boolean segmentHitsCircleXZ(
            double ax, double az, double bx, double bz, double cx, double cz, double r
    ) {
        double sx = bx - ax;
        double sz = bz - az;
        double len2 = sx * sx + sz * sz;
        double t = len2 > 1e-9 ? ((cx - ax) * sx + (cz - az) * sz) / len2 : 0.0;
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        double px = ax + t * sx;
        double pz = az + t * sz;
        double dx = px - cx;
        double dz = pz - cz;
        return dx * dx + dz * dz < r * r;
    }

    /**
     * Pure-Java exact keepout wrapper supporting both rectangular AABBs (HQ slots/bastions/small outposts)
     * and circular 49x49 outpost fortress walls (r=17.5m, strictly inside the 18.5m-22.5m dismount ring at all 360 deg).
     */
    public record KeepoutShape(int[] box, boolean circular, double cx, double cz, double r) {
        public static KeepoutShape aabb(int minX, int minZ, int maxX, int maxZ) {
            return new KeepoutShape(new int[]{minX, minZ, maxX, maxZ}, false, 0.0, 0.0, 0.0);
        }

        public static KeepoutShape circle(double cx, double cz, double r) {
            int x0 = (int) Math.floor(cx - r);
            int z0 = (int) Math.floor(cz - r);
            int x1 = (int) Math.ceil(cx + r);
            int z1 = (int) Math.ceil(cz + r);
            return new KeepoutShape(new int[]{x0, z0, x1, z1}, true, cx, cz, r);
        }

        public boolean contains(double x, double z) {
            if (circular) {
                double dx = x - cx;
                double dz = z - cz;
                return dx * dx + dz * dz < r * r;
            }
            return box != null && box.length >= 4 && x >= box[0] && x <= box[2] && z >= box[1] && z <= box[3];
        }

        public boolean segmentHits(double ax, double az, double bx, double bz) {
            if (circular) {
                return segmentHitsCircleXZ(ax, az, bx, bz, cx, cz, r);
            }
            if (box == null || box.length < 4) return false;
            double minX = box[0], minZ = box[1], maxX = box[2], maxZ = box[3];
            double dx = bx - ax;
            double dz = bz - az;
            double t0 = 0.0, t1 = 1.0;
            double[] p = {-dx, dx, -dz, dz};
            double[] q = {ax - minX, maxX - ax, az - minZ, maxZ - az};
            for (int i = 0; i < 4; i++) {
                if (Math.abs(p[i]) < 1e-12) {
                    if (q[i] < 0.0) return false;
                } else {
                    double t = q[i] / p[i];
                    if (p[i] < 0.0) {
                        if (t > t1) return false;
                        if (t > t0) t0 = t;
                    } else {
                        if (t < t0) return false;
                        if (t < t1) t1 = t;
                    }
                }
            }
            return t0 <= t1;
        }
    }

    /**
     * Plans a clean detour around circular or rectangular keepouts without diagonal corner trapping.
     */
    public static boolean appendKeepoutSafePath(
            List<double[]> out,
            double[] prev,
            double[] cur,
            List<KeepoutShape> keepouts,
            double maxStep,
            int depth
    ) {
        if (keepouts != null && !keepouts.isEmpty()) {
            KeepoutShape blocking = null;
            for (KeepoutShape k : keepouts) {
                if (k.contains(prev[0], prev[2]) || k.contains(cur[0], cur[2])) continue;
                if (k.segmentHits(prev[0], prev[2], cur[0], cur[2])) {
                    blocking = k;
                    break;
                }
            }
            if (blocking != null) {
                if (depth >= 3) {
                    return false;
                }
                double midY = 0.5 * (prev[1] + cur[1]);
                if (blocking.circular()) {
                    // Tangential arc around the circle at R = r + 3.5 (21.0m) strictly clears r=17.5m on all 360 deg
                    double ringR = blocking.r() + 3.5;
                    double a0 = Math.atan2(prev[2] - blocking.cz(), prev[0] - blocking.cx());
                    double a1 = Math.atan2(cur[2] - blocking.cz(), cur[0] - blocking.cx());
                    double delta = a1 - a0;
                    while (delta > Math.PI) delta -= Math.PI * 2.0;
                    while (delta < -Math.PI) delta += Math.PI * 2.0;
                    // Try shorter arc first, then longer arc if obstructed by another keepout
                    double[] arcDeltas = {delta, delta >= 0.0 ? delta - Math.PI * 2.0 : delta + Math.PI * 2.0};
                    for (double dAng : arcDeltas) {
                        int segs = Math.max(2, (int) Math.ceil(Math.abs(dAng) / Math.toRadians(25.0)));
                        List<double[]> chain = new ArrayList<>(segs);
                        boolean clear = true;
                        for (int s = 1; s < segs; s++) {
                            double ang = a0 + (dAng * s) / segs;
                            double wx = blocking.cx() + Math.cos(ang) * ringR;
                            double wz = blocking.cz() + Math.sin(ang) * ringR;
                            if (pointInsideAnyKeepoutShape(wx, wz, keepouts)) {
                                clear = false;
                                break;
                            }
                            chain.add(new double[]{wx, midY, wz});
                        }
                        if (!clear) continue;
                        double[] cPrev = prev;
                        boolean segsOk = true;
                        for (double[] wp : chain) {
                            if (segmentHitsAnyNonExemptShape(cPrev[0], cPrev[2], wp[0], wp[2], keepouts)) {
                                segsOk = false;
                                break;
                            }
                            cPrev = wp;
                        }
                        if (segsOk && !segmentHitsAnyNonExemptShape(cPrev[0], cPrev[2], cur[0], cur[2], keepouts)) {
                            cPrev = prev;
                            for (double[] wp : chain) {
                                appendDensifiedSegmentXZ(out, cPrev, wp, maxStep);
                                cPrev = wp;
                            }
                            appendDensifiedSegmentXZ(out, cPrev, cur, maxStep);
                            return true;
                        }
                    }
                    return false;
                }

                int[] box = blocking.box();
                double pad = 3.0;
                double[][] corners = new double[][]{
                        {box[0] - pad, midY, box[1] - pad},
                        {box[2] + pad, midY, box[1] - pad},
                        {box[0] - pad, midY, box[3] + pad},
                        {box[2] + pad, midY, box[3] + pad}
                };
                double[] bestCorner = null;
                double bestLen = Double.MAX_VALUE;
                for (double[] c : corners) {
                    if (pointInsideAnyKeepoutShape(c[0], c[2], keepouts)) continue;
                    if (segmentHitsAnyNonExemptShape(prev[0], prev[2], c[0], c[2], keepouts)) continue;
                    if (segmentHitsAnyNonExemptShape(c[0], c[2], cur[0], cur[2], keepouts)) continue;
                    double l = Math.hypot(c[0] - prev[0], c[2] - prev[2]) + Math.hypot(cur[0] - c[0], cur[2] - c[2]);
                    if (l < bestLen) {
                        bestLen = l;
                        bestCorner = c;
                    }
                }
                if (bestCorner != null) {
                    return appendKeepoutSafePath(out, prev, bestCorner, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafePath(out, bestCorner, cur, keepouts, maxStep, depth + 1);
                }
                double[][][] chains = new double[][][]{
                        {corners[0], corners[1]},
                        {corners[2], corners[3]},
                        {corners[0], corners[2]},
                        {corners[1], corners[3]}
                };
                double[] bestC1 = null;
                double[] bestC2 = null;
                double bestChain = Double.MAX_VALUE;
                for (double[][] ch : chains) {
                    double[] a = ch[0], b = ch[1];
                    for (int flip = 0; flip < 2; flip++) {
                        double[] p1 = flip == 0 ? a : b;
                        double[] p2 = flip == 0 ? b : a;
                        if (pointInsideAnyKeepoutShape(p1[0], p1[2], keepouts) || pointInsideAnyKeepoutShape(p2[0], p2[2], keepouts)) continue;
                        if (segmentHitsAnyNonExemptShape(prev[0], prev[2], p1[0], p1[2], keepouts)) continue;
                        if (segmentHitsAnyNonExemptShape(p1[0], p1[2], p2[0], p2[2], keepouts)) continue;
                        if (segmentHitsAnyNonExemptShape(p2[0], p2[2], cur[0], cur[2], keepouts)) continue;
                        double l = Math.hypot(p1[0] - prev[0], p1[2] - prev[2])
                                + Math.hypot(p2[0] - p1[0], p2[2] - p1[2])
                                + Math.hypot(cur[0] - p2[0], cur[2] - p2[2]);
                        if (l < bestChain) {
                            bestChain = l;
                            bestC1 = p1;
                            bestC2 = p2;
                        }
                    }
                }
                if (bestC1 != null) {
                    return appendKeepoutSafePath(out, prev, bestC1, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafePath(out, bestC1, bestC2, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafePath(out, bestC2, cur, keepouts, maxStep, depth + 1);
                }
                return false;
            }
        }
        appendDensifiedSegmentXZ(out, prev, cur, maxStep);
        return true;
    }

    private static boolean pointInsideAnyKeepoutShape(double x, double z, List<KeepoutShape> keepouts) {
        if (keepouts == null) return false;
        for (KeepoutShape k : keepouts) {
            if (k.contains(x, z)) return true;
        }
        return false;
    }

    private static boolean segmentHitsAnyNonExemptShape(
            double ax, double az, double bx, double bz, List<KeepoutShape> keepouts
    ) {
        if (keepouts == null || keepouts.isEmpty()) return false;
        for (KeepoutShape k : keepouts) {
            if (k.contains(ax, az) || k.contains(bx, bz)) continue;
            if (k.segmentHits(ax, az, bx, bz)) return true;
        }
        return false;
    }

    public static String resolveSwappedOutpostBlueprint(
            String currentBlueprintId, int tier, boolean toFriendly, Set<String> availableTemplates
    ) {
        int t = Math.max(1, Math.min(5, tier));
        String cur = currentBlueprintId == null ? "" : currentBlueprintId.toLowerCase(Locale.ROOT);
        String cand;
        if (toFriendly) {
            if (t == 1) {
                cand = "outposts/friendly_universal_t1";
            } else if (t == 2) {
                cand = "outposts/friendly_universal_t2";
            } else if (cur.contains("bio_relay") || cur.contains("medbay")) {
                cand = "outposts/friendly_medbay_t" + t;
            } else if (cur.contains("mining")) {
                cand = "outposts/friendly_mining_outpost_t" + t;
            } else if (cur.contains("motor")) {
                cand = "outposts/friendly_motor_depot_t" + t;
            } else {
                cand = "outposts/friendly_bunker_t" + t;
            }
        } else {
            if (t == 1) {
                cand = "outposts/enemy_universal_t1";
            } else if (t == 2) {
                cand = "outposts/enemy_universal_t2";
            } else if (cur.contains("medbay") || cur.contains("bio_relay")) {
                cand = "outposts/enemy_bio_relay_t" + t;
            } else if (cur.contains("mining")) {
                cand = "outposts/enemy_mining_rig_t" + t;
            } else if (cur.contains("motor")) {
                cand = "outposts/enemy_motor_pool_t" + t;
            } else {
                cand = "outposts/enemy_bastion_t" + t;
            }
        }
        if (availableTemplates != null && !availableTemplates.isEmpty() && !availableTemplates.contains(cand)) {
            String uni = toFriendly ? "outposts/friendly_universal_t1" : "outposts/enemy_universal_t1";
            if (availableTemplates.contains(uni)) {
                return uni;
            }
            return (currentBlueprintId != null && !currentBlueprintId.isBlank()) ? currentBlueprintId : cand;
        }
        return cand;
    }

    private static void appendDensifiedSegmentXZ(List<double[]> out, double[] from, double[] to, double maxStep) {
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        double dist = Math.hypot(dx, dz);
        int steps = Math.max(1, (int) Math.ceil(dist / maxStep));
        for (int s = 1; s <= steps; s++) {
            double t = (double) s / (double) steps;
            out.add(new double[]{from[0] + dx * t, from[1] + dy * t, from[2] + dz * t});
        }
    }
}
