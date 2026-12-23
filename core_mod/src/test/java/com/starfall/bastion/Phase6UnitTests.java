package com.starfall.bastion;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.warfront.WarfrontConfig;
import com.starfall.bastion.warfront.WarfrontDirectorLogic;
import com.starfall.bastion.warfront.WarfrontStore;

import java.util.List;

/**
 * 1-second pure-Java unit test suite for Phase 6 warfront director logic, config, and store persistence.
 */
public final class Phase6UnitTests {
    private static int passed = 0;

    private Phase6UnitTests() {}

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Phase6UnitTests FAILED: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        WarfrontConfig cfg = WarfrontConfig.defaults();

        // 1. Config JSON round-trip
        String json = WarfrontConfig.toPrettyJson(cfg);
        WarfrontConfig parsed = WarfrontConfig.parse(json);
        check(parsed.maxActiveFriendlySquadUnits() == 16, "friendly squad cap 16");
        check(parsed.maxActiveEnemyUnits() == 24, "enemy cap 24");
        check(parsed.bloodMoonPeriodDays("relaxed") == 7, "relaxed bloodmoon 7d");
        check(parsed.bloodMoonPeriodDays("apocalypse") == 3, "apocalypse bloodmoon 3d");
        check(parsed.enemyRoles().containsKey("mortar") && parsed.enemyRoles().containsKey("breacher"), "mortar+breacher present");
        check(parsed.contracts().size() == 3, "3 HVT contract tiers");

        // 2. 80% base/outpost + 20% days threat curve
        StructureRegistry reg = new StructureRegistry();
        reg.register(makeSlot("command_hub", 0));
        reg.register(makeSlot("arms_logistics", 0));
        reg.register(makeSlot("airpad_radar", 0));
        reg.register(makeSlot("barracks_quarters", 0));
        reg.register(makeOutpost("op_f0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, 1, 100, 100));
        reg.register(makeOutpost("op_e0", StructureRegistry.StructureKind.OUTPOST_ENEMY, 2, 260, 100));
        reg.register(makeRoad("r0", 114, 100, 246, 100));

        WarfrontStore ws = new WarfrontStore();
        var tLow = WarfrontDirectorLogic.computeThreatScore(reg, ws, 1, cfg);
        var tHighDays = WarfrontDirectorLogic.computeThreatScore(reg, ws, 25, cfg);
        check(tHighDays.score() > tLow.score(), "days increase threat");
        check(Math.abs((tHighDays.score() - tLow.score()) - 0.20) < 0.02, "days weight is 20%");

        reg.register(makeSlot("command_hub", 5));
        reg.register(makeSlot("arms_logistics", 5));
        reg.register(makeSlot("airpad_radar", 5));
        reg.register(makeSlot("barracks_quarters", 5));
        var tMaxBase = WarfrontDirectorLogic.computeThreatScore(reg, ws, 1, cfg);
        check(tMaxBase.score() > 0.55 && tMaxBase.threatTier() >= 3, "base progress dominates 80%");

        // 3. Rotating 3-wave composition & spearhead charge/tier specs
        List<String> w0 = WarfrontDirectorLogic.selectRotatingWaveRoles(0, 0, 0);
        List<String> w1 = WarfrontDirectorLogic.selectRotatingWaveRoles(1, 3, 2);
        List<String> w2 = WarfrontDirectorLogic.selectRotatingWaveRoles(2, 4, 2);
        check(w0.size() == 4 && w1.size() == 4 && w2.size() == 4, "4 soldiers per squad");
        check(w1.contains("medic") && w1.contains("at"), "wave 2 gets medic+at when upgraded");
        check(w2.contains("heavy") && w2.contains("at"), "wave 3 gets heavy+at at high arms tier");

        check(WarfrontDirectorLogic.resolveSpearheadSpec(0).vehicleEntityId().isEmpty(), "T0 infantry spearhead");
        check("superbwarfare:lav_150".equals(WarfrontDirectorLogic.resolveSpearheadSpec(2).vehicleEntityId()), "T2 LAV-150 spearhead");
        check("superbwarfare:bmp_2".equals(WarfrontDirectorLogic.resolveSpearheadSpec(4).vehicleEntityId()), "T4 BMP-2 spearhead");

        ws.setSpearheadChargeRatio(0.0);
        check(!WarfrontDirectorLogic.stepSpearheadCharge(ws, false, 3, 200, cfg), "no charge during blackout");
        check(ws.getSpearheadChargeRatio() == 0.0, "charge stays 0 offline");
        WarfrontDirectorLogic.stepSpearheadCharge(ws, true, 5, 20 * 1000, cfg);
        check(ws.getSpearheadChargeRatio() == 1.0, "charge caps at 1.0");

        // 4. Lane heat escalation & cooldown decay
        double h1 = WarfrontDirectorLogic.stepLaneHeat(0.0, true, 20 * 40, cfg);
        check(h1 >= cfg.laneHeatLv2Threshold() && WarfrontDirectorLogic.laneHeatLevel(h1, cfg) >= 2, "heat escalates to lv2+");
        double hCool = WarfrontDirectorLogic.stepLaneHeat(h1, false, 20 * 600, cfg);
        check(hCool < h1, "heat decays when idle");

        // 5. Frontline adjacency & outpost capture/recapture/grace
        var adj = WarfrontDirectorLogic.computeFrontlineAdjacency(reg, ws);
        check(adj.borderFriendly().contains("op_f0"), "op_f0 is border friendly");
        check(adj.borderEnemy().contains("op_e0"), "op_e0 is border enemy");

        WarfrontStore.OutpostWarState enemyState = new WarfrontStore.OutpostWarState("op_e0", WarfrontStore.Faction.ENEMY, 2, 40);
        ws.putOutpost(enemyState);
        var capStep = WarfrontDirectorLogic.stepOutpostContest(enemyState, 2, 0, true, 100L, 20 * 16, cfg);
        check(capStep.event() == WarfrontDirectorLogic.ContestEvent.CAPTURED_BY_FRIENDLY, "capture after 15s");
        check(enemyState.owner == WarfrontStore.Faction.FRIENDLY, "owner flipped friendly");

        // Grace blocks immediate recapture
        var graceStep = WarfrontDirectorLogic.stepOutpostContest(enemyState, 0, 3, true, 200L, 20 * 30, cfg);
        check(graceStep.event() == WarfrontDirectorLogic.ContestEvent.NONE, "grace blocks enemy recapture");

        // After grace, enemy recaptures after enemyRecaptureSeconds (45s)
        check(cfg.enemyRecaptureSeconds() == 45, "enemyRecaptureSeconds default is 45");
        var lostStep = WarfrontDirectorLogic.stepOutpostContest(enemyState, 0, 3, true, enemyState.graceUntilGameTime + 20L, 20 * 46, cfg);
        check(lostStep.event() == WarfrontDirectorLogic.ContestEvent.LOST_TO_ENEMY, "enemy recaptures after grace");
        check(enemyState.owner == WarfrontStore.Faction.ENEMY, "owner flipped enemy");

        // 6. Structure integrity hysteresis (<50% disable -> stays disabled at 65% -> recovers >=75%)
        var i1 = WarfrontDirectorLogic.evaluateStructureIntegrity(21, 40, false, 0.50, 0.75);
        check(i1.disabled() && i1.changedDisabled(), "disabled below 50%");
        var iMid = WarfrontDirectorLogic.evaluateStructureIntegrity(14, 40, true, 0.50, 0.75);
        check(iMid.disabled() && !iMid.changedDisabled(), "stays disabled at 65%");
        var iRec = WarfrontDirectorLogic.evaluateStructureIntegrity(10, 40, true, 0.50, 0.75);
        check(!iRec.disabled() && iRec.changedDisabled(), "recovers at 75%");

        // 7. Hard redline block protection filter
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("ae2:controller", reg, 100, 65, 100, 50) == null, "AE2 protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("celestech:rocket_pad", reg, 100, 65, 100, 50) == null, "CelesTech protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("mffs:projector", reg, 100, 65, 100, 50) == null, "MFFS protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("createbigcannons:cannon_mount", reg, 100, 65, 100, 50) == null, "CBC protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("starfall_bastion:bastion_core", reg, 100, 65, 100, 50) == null, "Bastion Core protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:stone", reg, 100, 50, 100, 50) == null, "thin crust protected");
        check("op_f0".equals(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:deepslate_bricks", reg, 100, 65, 100, 50)), "outpost shell breakable");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:deepslate_bricks", reg, 100, 62, 100, 50) == null, "outpost subfloor protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:polished_deepslate", reg, 180, 65, 100, 50) == null, "road segment protected");
        reg.register(new StructureRegistry.StructureEntry(
                "hq_perimeter", StructureRegistry.StructureKind.HQ_PERIMETER, "", "",
                1, 1, 0, 64, 0, 0, -50, 49, -50, 50, 80, 50, -50, -50, 50, 50,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 100, 100, true, 1, List.of(), 0
        ));
        reg.setHqState(new StructureRegistry.HqCompoundState(0, 64, 0, "plains", 64, -50, -50, 50, 50, true, true, 100, 100, List.of()));
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:stone_bricks", reg, 25, 65, 25, 50) == null, "HQ courtyard protected");
        check(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:stone_bricks", reg, -50, 60, 0, 50) == null, "HQ perimeter sub-deck protected");
        check("hq_perimeter".equals(WarfrontDirectorLogic.evaluateProtectedBlockFilter("minecraft:stone_bricks", reg, -49, 68, 0, 50)), "HQ outer wall ring breakable");

        // 8. Weather difficulty matrix & Blood Moon cadence
        check("calm".equals(WarfrontDirectorLogic.pickNightWeather(DifficultyId.RELAXED, 12345L, cfg)), "relaxed always calm");
        check(WarfrontDirectorLogic.isBloodMoonDay(5, DifficultyId.STANDARD, cfg), "std day 5 blood moon");
        check(!WarfrontDirectorLogic.isBloodMoonDay(4, DifficultyId.STANDARD, cfg), "std day 4 not blood moon");
        check(WarfrontDirectorLogic.isBloodMoonDay(3, DifficultyId.APOCALYPSE, cfg), "apoc day 3 blood moon");

        // 9. HVT contracts: tech gates, daytime-only, independent per-tier cooldowns
        reg.register(makeSlot("command_hub", 1));
        reg.register(makeSlot("arms_logistics", 1));
        reg.register(makeSlot("airpad_radar", 1));
        reg.register(makeSlot("barracks_quarters", 1));
        check(WarfrontDirectorLogic.validateContractAccept(ws, reg, "t1", 1000L, 2000L, false, cfg).ok(), "T1 unlocked at T1");
        check(!WarfrontDirectorLogic.validateContractAccept(ws, reg, "t2", 1000L, 2000L, false, cfg).ok(), "T2 locked at T1");
        check(!WarfrontDirectorLogic.validateContractAccept(ws, reg, "t1", 1000L, 13000L, false, cfg).ok(), "blocked at night");
        check(!WarfrontDirectorLogic.validateContractAccept(ws, reg, "t1", 1000L, 2000L, true, cfg).ok(), "blocked while paused");

        reg.register(makeSlot("command_hub", 3));
        ws.getContract().tierCooldownUntilGameTime.put(1, 5000L);
        check(!WarfrontDirectorLogic.validateContractAccept(ws, reg, "t1", 1000L, 2000L, false, cfg).ok(), "T1 on CD");
        check(WarfrontDirectorLogic.validateContractAccept(ws, reg, "t2", 1000L, 2000L, false, cfg).ok(), "T2 independent CD ok");
        check(WarfrontDirectorLogic.validateContractAccept(ws, reg, "t3", 1000L, 2000L, false, cfg).ok(), "T3 independent CD ok");

        // 10. WarfrontStore GZIP round-trip & copyFrom deep copy isolation
        ws.setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.ASSAULT);
        ws.setAssaultTargetOutpostId("op_e0");
        byte[] gz = ws.toCompressedBytes();
        WarfrontStore loaded = new WarfrontStore();
        loaded.loadCompressedBytes(gz);
        check(loaded.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.ASSAULT, "order persisted");
        check("op_e0".equals(loaded.getAssaultTargetOutpostId()), "target persisted");
        check(loaded.getContract().tierCooldownUntilGameTime.getOrDefault(1, 0L) == 5000L, "contract CD persisted");

        WarfrontStore copied = new WarfrontStore();
        copied.copyFrom(loaded);
        copied.setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.RALLY);
        check(loaded.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.ASSAULT, "copyFrom deep isolated");

        // 11. RC2: default HOLD_OUTPOSTS, legacy save upgrade vs explicitOrderSet, garrison tiers & frontline pair
        WarfrontStore freshWs = new WarfrontStore();
        check(freshWs.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS, "default order HOLD_OUTPOSTS");
        freshWs.setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.DEFEND_HQ);
        freshWs.setExplicitOrderSet(false);
        WarfrontStore upgradedWs = new WarfrontStore();
        upgradedWs.loadCompressedBytes(freshWs.toCompressedBytes());
        check(upgradedWs.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS, "legacy DEFEND_HQ auto-upgrades to HOLD_OUTPOSTS");

        freshWs.setExplicitOrderSet(true);
        WarfrontStore explicitWs = new WarfrontStore();
        explicitWs.loadCompressedBytes(freshWs.toCompressedBytes());
        check(explicitWs.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.DEFEND_HQ && explicitWs.isExplicitOrderSet(), "explicit DEFEND_HQ preserved");

        check(WarfrontDirectorLogic.selectGarrisonRolesForTier(1).size() == 3, "T1 garrison 3");
        check(WarfrontDirectorLogic.selectGarrisonRolesForTier(4).size() == 5, "T4 garrison 5");
        check(WarfrontDirectorLogic.selectGarrisonRolesForTier(5).contains("mortar"), "T5 garrison has mortar");

        WarfrontStore.OutpostWarState opFState = new WarfrontStore.OutpostWarState("op_f0", WarfrontStore.Faction.FRIENDLY, 1, 40);
        opFState.graceUntilGameTime = 999999L; // Even under grace period, frontline pair must still resolve!
        ws.putOutpost(opFState);
        WarfrontStore.OutpostWarState opEState = new WarfrontStore.OutpostWarState("op_e0", WarfrontStore.Faction.ENEMY, 2, 40);
        ws.putOutpost(opEState);
        var fp = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, reg, ws, 0, 0);
        check("op_f0".equals(fp.friendlyOutpostId()) && "op_e0".equals(fp.enemyOutpostId()), "frontline pair resolves despite grace");

        // RC3: Shuttle vs spearhead vehicle cap isolation & SquadUnitRecord copy fidelity
        WarfrontStore wsRc3 = new WarfrontStore();
        WarfrontStore.SquadUnitRecord apcRec = new WarfrontStore.SquadUnitRecord("fa1");
        apcRec.faction = WarfrontStore.Faction.FRIENDLY;
        apcRec.isVehicle = true;
        apcRec.isShuttleApc = true;
        apcRec.originStopId = "hq";
        apcRec.targetOutpostId = "op_f0";
        apcRec.patrolPeerOutpostId = "op_e0";
        apcRec.shuttleReturning = false;
        apcRec.shuttleAgeTicks = 120;
        apcRec.slotIndex = 0;
        apcRec.alive = true;
        wsRc3.putUnit(apcRec);
        WarfrontStore.SquadUnitRecord paxRec = new WarfrontStore.SquadUnitRecord("fu1");
        paxRec.faction = WarfrontStore.Faction.FRIENDLY;
        paxRec.slotIndex = 3;
        paxRec.ridingVehicleId = "fa1";
        paxRec.patrolPeerOutpostId = "op_e0";
        paxRec.patrolReverse = true;
        paxRec.alive = true;
        wsRc3.putUnit(paxRec);
        check(wsRc3.countAliveShuttleVehicles(WarfrontStore.Faction.FRIENDLY) == 1
                && wsRc3.countAliveSpearheadVehicles(WarfrontStore.Faction.FRIENDLY) == 0,
                "shuttle APC does not consume spearhead vehicle cap");
        WarfrontStore.SquadUnitRecord apcCopy = apcRec.copy();
        WarfrontStore.SquadUnitRecord paxCopy = paxRec.copy();
        check(apcCopy.isShuttleApc && "hq".equals(apcCopy.originStopId) && apcCopy.shuttleAgeTicks == 120
                && paxCopy.slotIndex == 3 && "fa1".equals(paxCopy.ridingVehicleId)
                && "op_e0".equals(paxCopy.patrolPeerOutpostId) && paxCopy.patrolReverse,
                "SquadUnitRecord copy preserves all RC3 shuttle/slot/patrol fields");

        // RC3: 2D formation slot non-overlap invariant (pairwise dist >= 2.5m)
        double[][] pts = new double[4][2];
        for (int s = 0; s < 4; s++) {
            double lat = (s % 2 == 0) ? 1.8 : -1.8;
            double row = -(s / 2) * 2.6;
            pts[s][0] = lat;
            pts[s][1] = row;
        }
        double minPairDist = Double.MAX_VALUE;
        for (int a = 0; a < 4; a++) {
            for (int b = a + 1; b < 4; b++) {
                double d = Math.hypot(pts[a][0] - pts[b][0], pts[a][1] - pts[b][1]);
                if (d < minPairDist) minPairDist = d;
            }
        }
        check(minPairDist >= 2.5, "2D formation slot min pairwise dist >= 2.5m (got " + minPairDist + ")");

        // RC4: Lookahead waypoint skip anti-starvation (advances past wpIdx when near wpIdx+1 / wpIdx+2 or past segment plane)
        List<double[]> wpRoute = List.of(
                new double[]{0.0, 64.0, 0.0},
                new double[]{0.0, 64.0, 10.0},
                new double[]{0.0, 64.0, 20.0},
                new double[]{0.0, 64.0, 30.0},
                new double[]{0.0, 64.0, 40.0}
        );
        // Unit cut corner directly to wpIdx+2 (z=20)
        int advCut = WarfrontDirectorLogic.advanceWaypointIndexLookahead(wpRoute, 0, 1.5, 20.0, 5.0);
        check(advCut == 3, "lookahead advances past wpIdx+2 when reached (got " + advCut + ")");
        // Unit passed segment plane of wpIdx+1 (z=12.5, laterally 6.0m outside reachDist=5.0m)
        int advPlane = WarfrontDirectorLogic.advanceWaypointIndexLookahead(wpRoute, 0, 6.0, 12.5, 5.0);
        check(advPlane == 2, "lookahead advances past segment-passed wpIdx+1 (got " + advPlane + ")");
        // Unit still far before wpIdx (z=-8.0, > reachDist=5.0m) stays at wpIdx=0
        int stay = WarfrontDirectorLogic.advanceWaypointIndexLookahead(wpRoute, 0, 0.0, -8.0, 5.0);
        check(stay == 0, "lookahead holds wpIdx=0 when still approaching (got " + stay + ")");
        // Unit near final waypoint clamps cleanly at last index
        int endClamp = WarfrontDirectorLogic.advanceWaypointIndexLookahead(wpRoute, 3, 0.5, 39.5, 5.0);
        check(endClamp == 4, "lookahead clamps at final waypoint index (got " + endClamp + ")");

        // RC5: Fixed outpost approach anchor (zero sector ping-pong), forward waypoint projection,
        //      trailing start-node trim, and HQ polygon point-in-polygon check.
        double[] vehA = WarfrontDirectorLogic.resolveFixedOutpostApproachPoint(100.5, 65.0, 100.5, 0.5, 0.5, true, 123, 0);
        double vehR = Math.hypot(vehA[0] - 100.5, vehA[2] - 100.5);
        check(Math.abs(vehR - 20.5) < 1e-4, "vehicle fixed approach anchor r==20.5m (got " + vehR + ")");
        double baseAng = Math.atan2(0.5 - 100.5, 0.5 - 100.5);
        for (int sq = 0; sq < 5; sq++) {
            for (int slot = 0; slot < 4; slot++) {
                double[] inf = WarfrontDirectorLogic.resolveFixedOutpostApproachPoint(100.5, 65.0, 100.5, 0.5, 0.5, false, sq, slot);
                double r = Math.hypot(inf[0] - 100.5, inf[2] - 100.5);
                double ang = Math.atan2(inf[2] - 100.5, inf[0] - 100.5);
                double diff = Math.abs(Math.atan2(Math.sin(ang - baseAng), Math.cos(ang - baseAng)));
                check(r >= 18.999 && r <= 21.501, "infantry fixed approach r in [19.0,21.5] (got " + r + ")");
                check(diff <= Math.toRadians(28.0) + 1e-6, "infantry spread within +-28 deg (got " + Math.toDegrees(diff) + ")");
            }
        }

        // Forward projection selects segment ahead of unit instead of rewinding to 0
        int projMid = WarfrontDirectorLogic.projectNearestForwardWaypointIndex(wpRoute, 0.5, 24.0);
        check(projMid == 3, "forward projection at z=24 selects wp 3 (got " + projMid + ")");
        int projStart = WarfrontDirectorLogic.projectNearestForwardWaypointIndex(wpRoute, 0.0, -5.0);
        check(projStart == 0, "forward projection before start selects wp 0 (got " + projStart + ")");

        // Trailing waypoint trim removes/projects w0 lying behind start relative to w1
        List<double[]> trimList = new java.util.ArrayList<>(List.of(
                new double[]{0.0, 64.0, 0.0},
                new double[]{0.0, 64.0, 20.0},
                new double[]{0.0, 64.0, 40.0}
        ));
        WarfrontDirectorLogic.trimLeadingBackwardWaypoint(trimList, 0.0, 8.0);
        check(trimList.get(0)[2] >= 7.99, "trimLeadingBackwardWaypoint projects behind-start w0 forward (got " + trimList.get(0)[2] + ")");
        List<double[]> trimDrop = new java.util.ArrayList<>(List.of(
                new double[]{0.0, 64.0, 0.0},
                new double[]{0.0, 64.0, 20.0},
                new double[]{0.0, 64.0, 40.0}
        ));
        WarfrontDirectorLogic.trimLeadingBackwardWaypoint(trimDrop, 0.0, 19.0);
        check(trimDrop.size() == 2 && Math.abs(trimDrop.get(0)[2] - 20.0) < 1e-4, "trimLeadingBackwardWaypoint drops w0 when t>=0.9");

        // Polygon HQ hull excludes exterior AABB corners
        List<int[]> octagon = List.of(
                new int[]{-60, -100}, new int[]{60, -100},
                new int[]{100, -60}, new int[]{100, 60},
                new int[]{60, 100}, new int[]{-60, 100},
                new int[]{-100, 60}, new int[]{-100, -60}
        );
        check(WarfrontDirectorLogic.pointInPolygonXZ(0.0, 0.0, octagon), "octagon contains center");
        check(!WarfrontDirectorLogic.pointInPolygonXZ(95.0, 95.0, octagon), "octagon rejects exterior AABB corner (95,95)");
        check(WarfrontDirectorLogic.pointInPolygonXZ(50.0, 50.0, octagon), "octagon contains interior (50,50)");

        // RC6: Exact circular keepout (r=17.5m) routes cleanly around 49x49 outposts for ALL 360-deg
        // diagonal dismount/approach points (r=19.0m infantry & r=20.5m vehicle rings) without trapping!
        List<WarfrontDirectorLogic.KeepoutShape> circKeep = List.of(
                WarfrontDirectorLogic.KeepoutShape.circle(200.5, 200.5, 17.5)
        );
        for (int deg = 0; deg < 360; deg += 15) {
            double rad = Math.toRadians(deg);
            for (double rTest : new double[]{19.0, 20.5, 22.5}) {
                double[] startPt = {200.5 + Math.cos(rad) * rTest, 65.0, 200.5 + Math.sin(rad) * rTest};
                double[] goalFar = {0.5, 65.0, 0.5};
                List<double[]> routed = new java.util.ArrayList<>();
                boolean okOut = WarfrontDirectorLogic.appendKeepoutSafePath(routed, startPt, goalFar, circKeep, 11.0, 0);
                check(okOut && !routed.isEmpty(), "circular keepout exit trapped at deg=" + deg + " r=" + rTest);
                double[] prev = startPt;
                for (double[] wp : routed) {
                    check(!WarfrontDirectorLogic.segmentHitsCircleXZ(prev[0], prev[2], wp[0], wp[2], 200.5, 200.5, 17.45),
                            "circular keepout path clipped wall at deg=" + deg + " r=" + rTest);
                    prev = wp;
                }
                List<double[]> routedIn = new java.util.ArrayList<>();
                boolean okIn = WarfrontDirectorLogic.appendKeepoutSafePath(routedIn, goalFar, startPt, circKeep, 11.0, 0);
                check(okIn && !routedIn.isEmpty(), "circular keepout entry trapped at deg=" + deg + " r=" + rTest);
            }
        }
        // Rectangular AABB keepout still detours cleanly around HQ slots/bastions
        List<WarfrontDirectorLogic.KeepoutShape> boxKeep = List.of(
                WarfrontDirectorLogic.KeepoutShape.aabb(-10, -10, 10, 10)
        );
        List<double[]> boxOut = new java.util.ArrayList<>();
        check(WarfrontDirectorLogic.appendKeepoutSafePath(boxOut, new double[]{0, 64, -30}, new double[]{0, 64, 30}, boxKeep, 11.0, 0)
                && !boxOut.isEmpty(), "rectangular AABB keepout detour succeeds");

        // RC6: Frontline pair always selects opposing enemy outpost even during grace period for two-leg advance
        StructureRegistry regRc6 = new StructureRegistry();
        regRc6.register(makeOutpost("rc6_f", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, 1, 0, 200));
        regRc6.register(makeOutpost("rc6_e", StructureRegistry.StructureKind.OUTPOST_ENEMY, 2, 0, 420));
        regRc6.register(makeRoad("rc6_r", 0, 214, 0, 406));
        WarfrontStore wsRc6 = new WarfrontStore();
        WarfrontStore.OutpostWarState stF = new WarfrontStore.OutpostWarState("rc6_f", WarfrontStore.Faction.FRIENDLY, 1, 40);
        stF.graceUntilGameTime = 999999L;
        wsRc6.putOutpost(stF);
        wsRc6.putOutpost(new WarfrontStore.OutpostWarState("rc6_e", WarfrontStore.Faction.ENEMY, 2, 40));
        var adjRc6 = WarfrontDirectorLogic.computeFrontlineAdjacency(regRc6, wsRc6);
        var pairRc6 = WarfrontDirectorLogic.pickActiveFrontlinePair(adjRc6, regRc6, wsRc6, 0, 0);
        check("rc6_f".equals(pairRc6.friendlyOutpostId()) && "rc6_e".equals(pairRc6.enemyOutpostId()),
                "RC6 two-leg staging/advance pair resolves opposing enemy outpost");

        // RC7: Full 28-template outpost faction swap bijection (enemy <-> friendly across T1..T5)
        String[][] swapPairs = {
                {"outposts/enemy_universal_t1", "outposts/friendly_universal_t1", "1"},
                {"outposts/enemy_universal_t2", "outposts/friendly_universal_t2", "2"},
                {"outposts/enemy_bastion_t3", "outposts/friendly_bunker_t3", "3"},
                {"outposts/enemy_bastion_t4", "outposts/friendly_bunker_t4", "4"},
                {"outposts/enemy_bastion_t5", "outposts/friendly_bunker_t5", "5"},
                {"outposts/enemy_bio_relay_t3", "outposts/friendly_medbay_t3", "3"},
                {"outposts/enemy_bio_relay_t4", "outposts/friendly_medbay_t4", "4"},
                {"outposts/enemy_bio_relay_t5", "outposts/friendly_medbay_t5", "5"},
                {"outposts/enemy_mining_rig_t3", "outposts/friendly_mining_outpost_t3", "3"},
                {"outposts/enemy_mining_rig_t4", "outposts/friendly_mining_outpost_t4", "4"},
                {"outposts/enemy_mining_rig_t5", "outposts/friendly_mining_outpost_t5", "5"},
                {"outposts/enemy_motor_pool_t3", "outposts/friendly_motor_depot_t3", "3"},
                {"outposts/enemy_motor_pool_t4", "outposts/friendly_motor_depot_t4", "4"},
                {"outposts/enemy_motor_pool_t5", "outposts/friendly_motor_depot_t5", "5"}
        };
        java.util.Set<String> all28 = new java.util.HashSet<>();
        for (String[] sp : swapPairs) {
            all28.add(sp[0]);
            all28.add(sp[1]);
        }
        check(all28.size() == 28, "28 outpost templates in swap table");
        for (String[] sp : swapPairs) {
            int t = Integer.parseInt(sp[2]);
            String toF = WarfrontDirectorLogic.resolveSwappedOutpostBlueprint(sp[0], t, true, all28);
            String toE = WarfrontDirectorLogic.resolveSwappedOutpostBlueprint(sp[1], t, false, all28);
            check(sp[1].equals(toF), "swap enemy->friendly mismatch: " + sp[0] + " -> " + toF);
            check(sp[0].equals(toE), "swap friendly->enemy mismatch: " + sp[1] + " -> " + toE);
        }

        // RC7: Mid-edge 3D tunnel/highway projection in ConvoyRoadGraph (>110m from both endpoint nodes)
        StructureRegistry regMid = new StructureRegistry();
        regMid.register(makeOutpost("mid_f", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, 1, 0, 0));
        regMid.register(makeOutpost("mid_e", StructureRegistry.StructureKind.OUTPOST_ENEMY, 1, 320, 0));
        List<int[]> tunnelCl = new java.util.ArrayList<>();
        for (int x = 0; x <= 320; x += 10) {
            // Flat y=72 tunnel floor through the middle [80..240]
            int y = (x >= 80 && x <= 240) ? 72 : 64;
            tunnelCl.add(new int[]{x, y, 0});
        }
        regMid.register(new StructureRegistry.StructureEntry(
                "mid_tunnel_road", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2", "",
                2, 2, 0, 62, -4, 0, 0, 62, -4, 320, 76, 4, 0, -4, 320, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                tunnelCl.size(), tunnelCl.size(), true, 1, tunnelCl, 7
        ));
        var midGraph = com.starfall.bastion.logistics.ConvoyRoadGraph.build(regMid, null, null);
        var midProj = midGraph.findClosestExteriorEdgeProjection(160.5, 0.5, 48.0, java.util.Set.of());
        check(midProj != null && midProj.distMeters() < 2.0 && Math.abs(midProj.y() - 73.0) < 0.5,
                "mid-edge projection snaps to tunnel y=73 (deck 72+1)");
        var midRoute = midGraph.findRoute(160.5, 0.5, 300.5, 0.5, java.util.Set.of(),
                com.starfall.bastion.logistics.LogisticsConfig.defaults(), 110.0, null);
        check(midRoute.reachable() && midRoute.waypoints().size() >= 8,
                "mid-edge findRoute reachable >110m from endpoint nodes (got wps=" + midRoute.waypoints().size() + ")");
        boolean keptTunnelY = midRoute.waypoints().stream().anyMatch(w -> Math.abs(w[0] - 180.5) <= 6.0 && Math.abs(w[1] - 73.0) < 0.5);
        check(keptTunnelY, "mid-edge route preserves tunnel elevation y=73");
        var sameEdgeRoute = midGraph.findRoute(120.5, 0.5, 210.5, 0.5, java.util.Set.of(),
                com.starfall.bastion.logistics.LogisticsConfig.defaults(), 110.0, null);
        check(sameEdgeRoute.reachable() && sameEdgeRoute.waypoints().size() >= 4,
                "same-edge tunnel slice route reachable");
        // H2 regression: same-segment projection (t=0.2 -> t=0.8 inside [150.5..160.5]) MUST stay monotonic (zero backtrack/overshoot)
        var monoRoute = midGraph.findRoute(152.5, 0.5, 158.5, 0.5, java.util.Set.of(),
                com.starfall.bastion.logistics.LogisticsConfig.defaults(), 110.0, null);
        check(monoRoute.reachable() && monoRoute.waypoints().size() == 2
                        && monoRoute.waypoints().get(0)[0] >= 152.0 && monoRoute.waypoints().get(1)[0] <= 159.0,
                "H2 same-segment projection monotonic without backtrack/overshoot (wps=" + monoRoute.waypoints().size() + ")");
        // M3 regression: stacked bridge (y=88) vs tunnel (y=72) picks matching refY elevation
        regMid.register(new StructureRegistry.StructureEntry(
                "mid_bridge_road", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2", "",
                2, 2, 100, 86, -4, 0, 100, 86, -4, 220, 92, 4, 100, -4, 220, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                2, 2, true, 1, List.of(new int[]{100, 88, 0}, new int[]{220, 88, 0}), 7
        ));
        var stackedGraph = com.starfall.bastion.logistics.ConvoyRoadGraph.build(regMid, null, null);
        var lowProj = stackedGraph.findClosestExteriorEdgeProjection(160.5, 0.5, 73.0, 48.0, java.util.Set.of());
        var highProj = stackedGraph.findClosestExteriorEdgeProjection(160.5, 0.5, 89.0, 48.0, java.util.Set.of());
        check(lowProj != null && Math.abs(lowProj.y() - 73.0) < 0.5
                        && highProj != null && Math.abs(highProj.y() - 89.0) < 0.5,
                "M3 refY picks matching tunnel vs bridge elevation");

        System.out.println("[Phase6UnitTests] PASS " + passed + "/" + passed + " checks");
    }

    private static StructureRegistry.StructureEntry makeSlot(String slotId, int tier) {
        return new StructureRegistry.StructureEntry(
                "hq_slot:" + slotId, StructureRegistry.StructureKind.HQ_SLOT, "base/" + slotId + "_t" + tier, slotId,
                tier, tier, 0, 64, 0, 0, -10, 60, -10, 10, 75, 10, -12, -12, 12, 12,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 100, 100, true, 1, List.of(), 0
        );
    }

    private static StructureRegistry.StructureEntry makeOutpost(String id, StructureRegistry.StructureKind kind, int tier, int cx, int cz) {
        return new StructureRegistry.StructureEntry(
                id, kind, "outposts/test", "",
                tier, tier, cx, 64, cz, 0, cx - 12, 60, cz - 12, cx + 12, 75, cz + 12, cx - 14, cz - 14, cx + 14, cz + 14,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 100, 100, true, 1, List.of(), 0
        );
    }

    private static StructureRegistry.StructureEntry makeRoad(String id, int x1, int z1, int x2, int z2) {
        return new StructureRegistry.StructureEntry(
                id, StructureRegistry.StructureKind.ROAD_SEGMENT, "", "",
                1, 1, x1, 64, z1, 0, Math.min(x1, x2), 62, Math.min(z1, z2), Math.max(x1, x2), 68, Math.max(z1, z2),
                Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2),
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1,
                List.of(new int[]{x1, 64, z1}, new int[]{x2, 64, z2}), 7
        );
    }
}
