package com.starfall.bastion;

import com.google.gson.JsonParser;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.CompoundLayoutPlanner;
import com.starfall.bastion.building.RoadNetworkPlanner;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.building.TerrainGrid;
import com.starfall.bastion.building.WorldLayoutPlanner;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.logistics.ConvoyKinematicsLogic;
import com.starfall.bastion.logistics.ConvoyManeuverPlanner;
import com.starfall.bastion.logistics.ConvoyRoadGraph;
import com.starfall.bastion.logistics.ConvoySplinePath;
import com.starfall.bastion.logistics.FleetPolicyLogic;
import com.starfall.bastion.logistics.HqAStarPlanner;
import com.starfall.bastion.logistics.LogisticsConfig;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.LedgerState;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 1-second pure-Java unit tests for Phase 3:
 * - LogisticsConfig parsing & malformed JSON atomic rollback
 * - OutpostLogisticsLogic closed-loop conservation (T1-T5 purity, starvation halt, resume, refinery, upkeep prep)
 * - ConvoyRoadGraph merging ROAD_SEGMENT + completed MINE_SPUR_ROAD, Dijkstra detour, HALTED_SOS
 * - HqAStarPlanner 2D obstacle avoidance around HQ slots & gate passage
 * - ConvoyKinematicsLogic Ackermann, <28m REVERSING vs THREE_POINT_TURN, off-chunk virtual transit
 * - FleetPolicyLogic heavy crates, aircraft ban, team-shared fleet cap, tow anti-cheese
 * - LogisticsStore GZIP serialization round-trip fidelity
 */
public final class Phase3UnitTests {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testLogisticsConfigParseAndReloadGuard();
        testOutpostClosedLoopConservationAndStarvation();
        testConvoyRoadGraphAndSpurDetour();
        testHqAStarAvoidanceAndGates();
        testKinematicsVirtualAndTurnback();
        testFleetPolicyAndTowAntiCheese();
        testLogisticsStoreGzipRoundTrip();
        testDay1PlannedOutpostsActiveAndSeeded();
        testOutpostBayAndPadRoadsideOffsetAndWallClearance();
        testConvoyRoutesZeroStructureIntersection();
        testAckermannNeverOrbitsWaypoint();
        testOutpostRedBoxTerraceCoords();
        testRoadGraphNoSelfSplitAndPulloffPreserved();
        testSplineLutAndRppZeroSpinTracking();
        testReedsSheppCuspTurnbackAndReturnReverse();
        testOutpostCircularRingBypassAndHqFacePreference();
        testRoadSlopeZeroTwoBlockSteps();
        testSplineCruiseBoostAndGradientDecel();
        testHqAStarPrefersPavedHqRoads();
        testOutpostRoadRimFlushPinning();
        testGentleHqTerracingAndPersistedHqRoadGraph();
        testRightHandNormalParityAndBidirectionalTraffic();
        System.out.println("[PASS] Phase3UnitTests: " + passed + " assertions passed.");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Phase3UnitTests failed: " + msg);
        }
        passed++;
    }

    private static void testLogisticsConfigParseAndReloadGuard() throws Exception {
        LogisticsConfig def = LogisticsConfig.defaults();
        check(def.alloyYieldForTier(1) == 4 && def.alloyYieldForTier(5) == 25, "default tier yields 4..25");
        check(def.convoyPoolCapForLogisticsTier(5) == 16, "T5 logistics pool cap is 16");
        check(def.teamPlayerFleetCapForAirpadTier(0) == 3 && def.teamPlayerFleetCapForAirpadTier(5) == 8, "team fleet cap 3..8");

        LogisticsConfig parsed = LogisticsConfig.parse(JsonParser.parseString("""
                {
                  "outpostProductionIntervalSeconds": 120,
                  "rawOreAlloyYieldByTier": {"1": 5, "5": 30},
                  "convoyPoolCapByLogisticsTier": {"5": 14}
                }
                """).getAsJsonObject());
        check(parsed.outpostProductionIntervalSeconds() == 120, "parsed interval 120");
        check(parsed.alloyYieldForTier(1) == 5 && parsed.alloyYieldForTier(5) == 30, "parsed yields 5 & 30");
        check(parsed.convoyPoolCapForLogisticsTier(5) == 14, "parsed pool cap 14");

        // Atomic reload rollback on malformed logistics.json
        Path tmpDir = Files.createTempDirectory("sf_p3_cfg_");
        try {
            StarfallConfig.ReloadResult okRes = StarfallConfig.reload(tmpDir);
            check(okRes.ok(), "initial reload creates all default configs including logistics.json");
            check(Files.exists(tmpDir.resolve("logistics.json")), "logistics.json created");
            Files.writeString(tmpDir.resolve("logistics.json"), "{ invalid_json ", StandardCharsets.UTF_8);
            StarfallConfig.ReloadResult badRes = StarfallConfig.reload(tmpDir);
            check(!badRes.ok(), "malformed logistics.json rejected");
            check(StarfallConfig.get().logistics().alloyYieldForTier(5) == 25, "previous logistics snapshot preserved on error");
        } finally {
            try (var s = Files.walk(tmpDir)) {
                s.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void testOutpostClosedLoopConservationAndStarvation() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        LogisticsStore store = new LogisticsStore();
        LedgerState ledger = new LedgerState();
        ledger.grantTeamTreasuryCredits(100L);

        LogisticsStore.OutpostLogisticsState op1 = store.getOrCreateOutpost("op_t1");
        op1.tier = 1;
        op1.upkeepSecondsRemaining = 100.0;

        LogisticsStore.OutpostLogisticsState op5 = store.getOrCreateOutpost("op_t5");
        op5.tier = 5;
        op5.upkeepSecondsRemaining = 400.0;

        // Advance 150s -> T1 drains 150*1.0=150 -> reaches 0 after 100s (cannot produce full 150s crate!)
        // while T5 drains 150*1.6=240 -> stays >0 -> produces 1 T5 crate!
        OutpostLogisticsLogic.stepEconomy(store, 0, cfg, 150.0, ledger::spendTeamTreasuryCredits);
        check(op1.isStarved(), "T1 outpost starved after 100s upkeep ran out");
        check(op1.padOreCrateTiers.isEmpty(), "starved outpost halted production before interval");
        check(!op5.isStarved() && op5.padOreCrateTiers.size() == 1 && op5.padOreCrateTiers.get(0) == 5,
                "T5 outpost produced 1 T5 raw ore crate");

        // Extra 200s while T1 starved -> still 0 crates on T1, T5 produces 2nd crate (upkeep 160 -> 0 -> stops)
        OutpostLogisticsLogic.stepEconomy(store, 0, cfg, 200.0, ledger::spendTeamTreasuryCredits);
        check(op1.padOreCrateTiers.isEmpty(), "starved outpost generates zero crates");
        check(op5.isStarved(), "T5 eventually starves after 400s / 1.6 = 250s");

        // Deliver upkeep to T1 -> resumes production immediately on next cycle
        double restored = OutpostLogisticsLogic.deliverUpkeepToOutpost(store, "op_t1", cfg);
        check(restored == cfg.outpostUpkeepCrateRestoreSeconds(), "upkeep crate restores full 1200s");
        check(!op1.isStarved(), "T1 no longer starved");
        OutpostLogisticsLogic.stepEconomy(store, 0, cfg, 150.0, ledger::spendTeamTreasuryCredits);
        check(op1.padOreCrateTiers.size() == 1 && op1.padOreCrateTiers.get(0) == 1, "resumed T1 produced 1 T1 crate");

        // Deliver T5 ore crate + T1 ore crate to HQ refinery (T5 logistics center = 15s)
        store.getHq().upkeepCrateStock = cfg.hqUpkeepBufferTarget(); // avoid immediate auto-prep consuming test ingots
        OutpostLogisticsLogic.enqueueRawOreRefining(store, 5, 0, 5, cfg);
        OutpostLogisticsLogic.enqueueRawOreRefining(store, 1, 0, 5, cfg);
        check(store.getHq().refineryQueue.size() == 2, "2 jobs queued in HQ refinery");

        OutpostLogisticsLogic.stepEconomy(store, 5, cfg, 14.0, ledger::spendTeamTreasuryCredits);
        check(store.getHq().refinedAlloyPool == 0, "refinery not done at 14s");
        OutpostLogisticsLogic.stepEconomy(store, 5, cfg, 2.0, ledger::spendTeamTreasuryCredits);
        check(store.getHq().refinedAlloyPool == 25 + 4, "refinery yields exact 25 + 4 = 29 alloy ingots");

        // Enable auto-prep by dropping stock by 2 -> consumes 2 alloy + 20 credits
        store.getHq().upkeepCrateStock = cfg.hqUpkeepBufferTarget() - 2;
        OutpostLogisticsLogic.stepEconomy(store, 5, cfg, 1.0, ledger::spendTeamTreasuryCredits);
        check(store.getHq().upkeepCrateStock == cfg.hqUpkeepBufferTarget(), "auto-prep refilled 2 upkeep crates");
        check(store.getHq().refinedAlloyPool == 27, "auto-prep deducted 2 refined alloy");
        check(ledger.getTeamTreasuryCredits() == 80L, "auto-prep deducted 20 treasury credits");

        int claimed = OutpostLogisticsLogic.claimRefinedAlloyIngots(store, 100);
        check(claimed == 27 && store.getHq().refinedAlloyPool == 0, "claim strictly conserved 27 ingots");
    }

    private static void testConvoyRoadGraphAndSpurDetour() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.register(new StructureRegistry.StructureEntry(
                "gate:north", StructureRegistry.StructureKind.HQ_GATE, "base/gate_north_t1", "", 1, 1,
                -5, 63, -45, 0, -5, 63, -45, 5, 70, -35, -5, -45, 5, -35,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2", "", 2, 2,
                -15, 63, -245, 0, -15, 63, -245, 15, 75, -215, -15, -245, 15, -215,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        // Primary direct road: (0,-40) -> (0,-210)
        reg.register(new StructureRegistry.StructureEntry(
                "road_main_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2", "", 2, 2,
                -4, 63, -210, 0, -4, 63, -210, 4, 66, -40, -4, -210, 4, -40,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{0, 64, -40}, new int[]{0, 64, -125}, new int[]{0, 64, -210}), 7
        ));
        // Player-built MINE_SPUR_ROAD bypass: (0,-40) -> (60,-125) -> (0,-210)
        reg.register(new StructureRegistry.StructureEntry(
                "spur_1", StructureRegistry.StructureKind.MINE_SPUR_ROAD, "spur/asphalt_road_3w", "", 1, 1,
                0, 63, -210, 0, 0, 63, -210, 64, 66, -40, 0, -210, 64, -40,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.PROGRESSIVE_SITE,
                10, 10, true, 1, List.of(new int[]{0, 64, -40}, new int[]{60, 64, -125}, new int[]{0, 64, -210}), 3
        ));

        LogisticsStore lstore = new LogisticsStore();
        var op = lstore.getOrCreateOutpost("outpost_friendly_0");
        op.bayX = 0.5; op.bayY = 64.0; op.bayZ = -210.0;

        ConvoyRoadGraph graph = ConvoyRoadGraph.build(reg, new FieldConstructionStore(), lstore);
        ConvoyRoadGraph.RouteResult r1 = graph.findRoute(0.5, -40.0, 0.5, -210.0, Set.of(), cfg);
        check(r1.reachable() && r1.edgeKeys().contains("road_main_seg0"), "normal route takes direct T2 main road");

        // Break primary road -> Dijkstra automatically detours through completed MINE_SPUR_ROAD!
        graph.markStructureIdDamaged("road_main_seg0");
        ConvoyRoadGraph.RouteResult r2 = graph.findRoute(0.5, -40.0, 0.5, -210.0, Set.of(), cfg);
        check(r2.reachable() && r2.edgeKeys().contains("spur_1"), "damaged main road detours via MINE_SPUR_ROAD");

        // Break spur as well -> completely severed (triggers HALTED_SOS)
        graph.markStructureIdDamaged("spur_1");
        ConvoyRoadGraph.RouteResult r3 = graph.findRoute(0.5, -40.0, 0.5, -210.0, Set.of(), cfg);
        check(!r3.reachable(), "severed road + spur yields unreachable for HALTED_SOS");

        // Regression: opposite-face intermediate station apron ring + SEA single-primary-gate isolation
        StructureRegistry seaReg = new StructureRegistry();
        seaReg.register(new StructureRegistry.StructureEntry(
                "gate:east", StructureRegistry.StructureKind.HQ_GATE, "base/gate_east_t1", "", 1, 1,
                40, 63, -5, 0, 40, 63, -5, 50, 72, 5, 40, -5, 50, 5,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        seaReg.register(new StructureRegistry.StructureEntry(
                "gate:west_harbor", StructureRegistry.StructureKind.HQ_GATE, "base/gate_west_t1", "", 1, 1,
                -50, 63, -5, 0, -50, 63, -5, -40, 72, 5, -50, -5, -40, 5,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        // 40x40 intermediate station centered at (160, 0): west face edge ends at x=138, east face next edge starts at x=182 (44m apart)
        seaReg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_1", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2", "", 2, 2,
                140, 63, -20, 0, 140, 63, -20, 180, 75, 20, 140, -20, 180, 20,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        seaReg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t3", "", 3, 3,
                280, 63, -15, 0, 280, 63, -15, 310, 75, 15, 280, -15, 310, 15,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        ));
        seaReg.register(new StructureRegistry.StructureEntry(
                "road_sea_0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "", 1, 1,
                50, 66, -3, 0, 50, 66, -3, 138, 69, 3, 50, -3, 138, 3,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{50, 67, 0}, new int[]{138, 67, 0}), 5
        ));
        seaReg.register(new StructureRegistry.StructureEntry(
                "road_sea_1", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "", 1, 1,
                182, 66, -3, 0, 182, 66, -3, 278, 69, 3, 182, -3, 278, 3,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{182, 67, 0}, new int[]{278, 67, 0}), 5
        ));
        LogisticsStore seaStore = new LogisticsStore();
        var op1 = seaStore.getOrCreateOutpost("outpost_friendly_1");
        op1.bayX = 138.0; op1.bayY = 67.0; op1.bayZ = 0.0;
        var op0 = seaStore.getOrCreateOutpost("outpost_friendly_0");
        op0.bayX = 278.0; op0.bayY = 67.0; op0.bayZ = 0.0;

        ConvoyRoadGraph seaGraph = ConvoyRoadGraph.build(seaReg, new FieldConstructionStore(), seaStore);
        ConvoyRoadGraph.RouteResult seaOk = seaGraph.findRoute(45.0, 0.0, 278.0, 0.0, Set.of(), cfg);
        check(seaOk.reachable() && seaOk.waypoints().size() >= 4, "opposite-face intermediate outpost apron ring enables multi-hop routing");
        ConvoyRoadGraph.RouteResult harborBlocked = seaGraph.findRoute(-45.0, 0.0, 278.0, 0.0, Set.of(), cfg);
        check(!harborBlocked.reachable() || seaGraph.findNearestNode(-45.0, 0.0, 28.0) == null,
                "SEA harbor-only gate >28m away from road does not falsely bridge across HQ");
    }

    private static void testHqAStarAvoidanceAndGates() {
        BuildingConfig bcfg = BuildingConfig.defaults();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        TerrainGrid flatGrid = (x, z) -> new TerrainGrid.ColumnSample(64, false, 64);
        CompoundLayoutPlanner.PlannedCompound hqc = CompoundLayoutPlanner.plan(
                new SiteAnchor(0, 64, 0), TerrainMode.PLAINS, 12345L, bcfg, cat, flatGrid
        );
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, hqc.minX(), hqc.minZ(), hqc.maxX(), hqc.maxZ(),
                true, true, 1, 1, hqc.hullVertices()
        ));
        for (var s : hqc.slots()) {
            reg.register(new StructureRegistry.StructureEntry(
                    "slot:" + s.slotId(), StructureRegistry.StructureKind.HQ_SLOT, "base/" + s.slotId() + "_t0",
                    s.slotId(), 0, 0, s.maxPadMinX(), 63, s.maxPadMinZ(), s.rotation(),
                    s.maxPadMinX(), 63, s.maxPadMinZ(), s.maxPadMaxX(), 75, s.maxPadMaxZ(),
                    s.maxPadMinX(), s.maxPadMinZ(), s.maxPadMaxX(), s.maxPadMaxZ(),
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    1, 1, true, 1, List.of(), 0
            ));
        }
        var northGate = hqc.gates().get(0);
        reg.register(new StructureRegistry.StructureEntry(
                "gate:" + northGate.gateId(), StructureRegistry.StructureKind.HQ_GATE, "base/gate_north_t1", "", 1, 1,
                northGate.centerX() - 10, 63, northGate.centerZ() - 6, 0,
                northGate.centerX() - 10, 63, northGate.centerZ() - 6,
                northGate.centerX() + 10, 74, northGate.centerZ() + 6,
                northGate.centerX() - 10, northGate.centerZ() - 6,
                northGate.centerX() + 10, northGate.centerZ() + 6,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                1, 1, true, 1, List.of(), 0
        ));

        var logSlot = reg.findBySlot("ae2_logistics_center");
        double sx = (logSlot.minX() + logSlot.maxX()) * 0.5;
        double sz = logSlot.maxZ() + 2.0;
        HqAStarPlanner.AStarResult res = HqAStarPlanner.planInsideHq(reg, sx, sz, northGate.centerX(), northGate.centerZ(), 64.0);
        check(res.waypoints().size() >= 2, "HQ A* generates valid waypoint path to gate");
        double[] last = res.waypoints().get(res.waypoints().size() - 1);
        check(Math.hypot(last[0] - northGate.centerX(), last[2] - northGate.centerZ()) <= 2.5, "HQ A* arrives at gate center");
    }

    private static void testKinematicsVirtualAndTurnback() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        check(ConvoyKinematicsLogic.chooseTurnbackAction(12.0, cfg) == ConvoyKinematicsLogic.TurnbackAction.REVERSING,
                "<28m from junction picks REVERSING");
        check(ConvoyKinematicsLogic.chooseTurnbackAction(45.0, cfg) == ConvoyKinematicsLogic.TurnbackAction.THREE_POINT_TURN,
                ">=28m from junction picks THREE_POINT_TURN");

        LogisticsStore.ConvoyMissionRecord m = new LogisticsStore.ConvoyMissionRecord("c_test");
        m.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
        m.x = 0.0; m.y = 64.0; m.z = 0.0;
        m.waypoints.add(new double[]{0.0, 64.0, 45.0, 5.0}); // T5 road = 0.75 blocks/tick
        ConvoyKinematicsLogic.VirtualStepResult step = ConvoyKinematicsLogic.advanceVirtualAlongWaypoints(m, cfg, 60);
        check(step.arrived() && Math.hypot(m.x - 0.0, m.z - 45.0) < 0.01, "virtual transit arrives cleanly after 60 ticks at T5 speed");

        LogisticsStore.ConvoyMissionRecord phys = new LogisticsStore.ConvoyMissionRecord("c_phys");
        phys.x = 0.0; phys.z = 0.0; phys.headingYaw = 0.0;
        for (int i = 0; i < 15; i++) {
            ConvoyKinematicsLogic.stepAckermannTick(phys, 10.0, 20.0, 0.45, false);
        }
        check(Math.abs(phys.steerAngleDeg) <= ConvoyKinematicsLogic.MAX_STEER_DEG + 1e-6, "Ackermann steer angle bounded");
        check(phys.z > 1.0 && phys.x > 0.0, "Ackermann truck steered toward target");
    }

    private static void testFleetPolicyAndTowAntiCheese() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        check(FleetPolicyLogic.isHeavyCrateId("starfall_bastion:raw_ore_crate"), "raw_ore_crate is heavy");
        check(FleetPolicyLogic.isHeavyCrateId("starfall_bastion:upkeep_supply_crate"), "upkeep_supply_crate is heavy");
        check(FleetPolicyLogic.isHeavyCrateId("starfall_bastion:foxhole_crate"), "Phase 2 foxhole_crate is heavy (aircraft ban)");
        check(FleetPolicyLogic.isHeavyCrateId("starfall_bastion:field_artillery"), "Phase 2 artillery crate is heavy (aircraft ban)");
        check(FleetPolicyLogic.isAircraftEntityId("superbwarfare:ah_6"), "ah_6 is aircraft");
        check(!FleetPolicyLogic.isAircraftEntityId("superbwarfare:sodayo_pick_up_hmg"), "pickup is NOT aircraft");
        check(FleetPolicyLogic.isPlayerFleetCandidateEntity(true, "superbwarfare:sodayo_pick_up_hmg"), "VehicleEntity pickup is fleet candidate");
        check(!FleetPolicyLogic.isPlayerFleetCandidateEntity(false, "superbwarfare:rpg_rocket"), "RPG projectile is NOT fleet candidate");
        check(!FleetPolicyLogic.isPlayerFleetCandidateEntity(false, "fcp:c4"), "FCP C4 is NOT fleet candidate");
        check(!FleetPolicyLogic.isPlayerFleetCandidateEntity(true, "fcp:empl_m2"), "Emplacement is exempt from fleet");

        // Verify outpost padY/bayY sit at floorY+1 and rotated HQ dockPad stays outside footprint
        StructureRegistry syncReg = new StructureRegistry();
        syncReg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -120, -120, 120, 120, true, true, 1, 1, List.of()
        ));
        syncReg.register(new StructureRegistry.StructureEntry(
                "slot:ae2_logistics_center", StructureRegistry.StructureKind.HQ_SLOT, "base/ae2_logistics_center_t3",
                "ae2_logistics_center", 3, 3, -20, 63, -20, 90, -20, 63, -20, 20, 78, 20, -20, -20, 20, 20,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 1, 1, true, 1, List.of(), 0
        ));
        syncReg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2",
                "", 2, 2, -15, 63, -220, 0, -15, 63, -220, 15, 75, -190, -15, -220, 15, -190,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 1, 1, true, 1, List.of(), 0
        ));
        LogisticsStore syncStore = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(syncStore, syncReg, BlueprintManifest.get(), cfg);
        check(syncStore.getOutpost("outpost_friendly_0").padY == 64, "outpost padY sits at floorY+1 above floor 63");
        check(syncStore.getHq().dockPadX < -20 || syncStore.getHq().dockPadX > 20
                || syncStore.getHq().dockPadZ < -20 || syncStore.getHq().dockPadZ > 20,
                "rotated ae2_logistics_center dockPad sits outside slot footprint");

        check(FleetPolicyLogic.getTeamPlayerFleetCap(0, cfg) == 3, "T0 airpad team cap = 3");
        check(FleetPolicyLogic.getTeamPlayerFleetCap(5, cfg) == 8, "T5 airpad team cap = 8");

        check(!FleetPolicyLogic.validateTowRequest(true, 1000L, 0L, 0, cfg).allowed(), "tow rejects occupied vehicle");
        check(!FleetPolicyLogic.validateTowRequest(false, 1000L, 900L, 0, cfg).allowed(), "tow rejects in-combat (<20s)");
        check(!FleetPolicyLogic.validateTowRequest(false, 1000L, 0L, 1, cfg).allowed(), "tow rejects loaded heavy crate (anti-cheese)");
        check(FleetPolicyLogic.validateTowRequest(false, 1000L, 0L, 0, cfg).allowed(), "tow allows empty out-of-combat vehicle");
    }

    private static void testLogisticsStoreGzipRoundTrip() {
        LogisticsStore src = new LogisticsStore();
        src.getHq().refinedAlloyPool = 42;
        src.getHq().upkeepCrateStock = 5;
        src.getHq().unlockedConvoys = 6;
        src.getHq().refineryQueue.add(new LogisticsStore.RefineryJob("ref_9", 4, 18, 120, 300));

        var op = src.getOrCreateOutpost("outpost_friendly_1");
        op.tier = 3;
        op.upkeepSecondsRemaining = 777.5;
        op.padOreCrateTiers.addAll(List.of(3, 3, 2));

        var cv = new LogisticsStore.ConvoyMissionRecord("convoy_1");
        cv.targetOutpostId = "outpost_friendly_1";
        cv.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
        cv.virtualMode = true;
        cv.x = 123.5; cv.y = 67.0; cv.z = -245.5;
        cv.cargo.add(new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, 3, 12, "outpost_friendly_1"));
        cv.waypoints.add(new double[]{10.0, 67.0, -20.0, 3.0});
        src.putConvoy(cv);

        UUID p1 = UUID.randomUUID();
        src.setCarriedCrate(new LogisticsStore.CarriedCrateRecord(p1, FleetPolicyLogic.CRATE_UPKEEP, 1, 0, "hq", 555L));
        UUID v1 = UUID.randomUUID();
        var fv = new LogisticsStore.PlayerFleetVehicleRecord(v1);
        fv.entityType = "superbwarfare:humvee";
        fv.ownerUuid = p1;
        fv.ownerName = "Tester";
        fv.bedCrates.add(new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, 2, 8, "outpost_friendly_1"));
        src.putFleetVehicle(fv);

        byte[] gz = src.toCompressedBytes();
        LogisticsStore dst = new LogisticsStore();
        dst.loadCompressedBytes(gz);

        check(dst.getHq().refinedAlloyPool == 42 && dst.getHq().upkeepCrateStock == 5, "HQ state preserved");
        check(dst.getHq().refineryQueue.size() == 1 && dst.getHq().refineryQueue.get(0).alloyYield() == 18, "refinery queue preserved");
        check(dst.getOutpost("outpost_friendly_1").tier == 3 && dst.getOutpost("outpost_friendly_1").padOreCrateTiers.size() == 3, "outpost state preserved");
        check(dst.getConvoy("convoy_1").cargo.size() == 1 && dst.getConvoy("convoy_1").x == 123.5, "convoy state preserved");
        check(dst.getCarriedCrate(p1).crateId().equals(FleetPolicyLogic.CRATE_UPKEEP), "player carry preserved");
        check(dst.getFleetVehicle(v1).ownerName.equals("Tester") && dst.getFleetVehicle(v1).bedCrates.size() == 1, "player fleet + bedCrates preserved");
    }

    private static void testDay1PlannedOutpostsActiveAndSeeded() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -120, -120, 120, 120, true, true, 1, 1, List.of()
        ));
        // PLANNED (unmaterialized) friendly outpost must still register immediately on Day 1!
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2",
                "", 2, 2, -15, 63, -240, 0, -15, 63, -240, 15, 75, -210, -15, -240, 15, -210,
                StructureRegistry.BuildState.PLANNED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 0, 100, false, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_main_0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1",
                "", 1, 1, -4, 63, -210, 0, -4, 63, -210, 4, 66, -120, -4, -210, 4, -120,
                StructureRegistry.BuildState.PLANNED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                0, 100, false, 1, List.of(new int[]{0, 64, -120}, new int[]{0, 64, -165}, new int[]{0, 64, -210}), 7
        ));
        LogisticsStore store = new LogisticsStore();
        boolean changed = OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg);
        check(changed, "syncFromRegistry reports change for PLANNED outpost");
        LogisticsStore.OutpostLogisticsState op = store.getOutpost("outpost_friendly_0");
        check(op != null && op.friendly && op.tier == 2, "PLANNED friendly outpost registered on Day 1");
        check(op.padOreCrateTiers.size() == 1 && op.padOreCrateTiers.get(0) == 2, "Day 1 outpost seeded with 1 initial raw ore crate");
        check(Math.hypot(op.roadJoinX - op.bayX, op.roadJoinZ - op.bayZ) >= 5.0, "bay offset laterally from roadJoin");
        check(Math.hypot(op.approachX - op.bayX, op.approachZ - op.bayZ) >= 8.0, "approach queue point behind bay");
    }

    private static void testOutpostBayAndPadRoadsideOffsetAndWallClearance() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -120, -120, 120, 120, true, true, 1, 1, List.of()
        ));
        int minX = -20, maxX = 20, minZ = -260, maxZ = -220;
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_bunker_t3",
                "", 3, 3, minX, 63, minZ, 0, minX, 63, minZ, maxX, 78, maxZ, minX, minZ, maxX, maxZ,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        ));
        // Road runs south along X=0 from Z=-220 to Z=-120
        reg.register(new StructureRegistry.StructureEntry(
                "road_south", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                "", 2, 2, -4, 63, -220, 0, -4, 63, -220, 4, 66, -120, -4, -220, 4, -120,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{0, 64, -220}, new int[]{0, 64, -170}, new int[]{0, 64, -120}), 7
        ));
        LogisticsStore store = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg);
        var op = store.getOutpost("outpost_friendly_0");

        double bayRoadOffset = Math.abs(op.bayX - 0.5);
        double padRoadOffset = Math.abs((op.padX + 0.5) - 0.5);
        double bayWallClear = Math.hypot(Math.max(Math.max(minX - op.bayX, op.bayX - maxX), 0),
                Math.max(Math.max(minZ - op.bayZ, op.bayZ - maxZ), 0));
        double padWallClear = Math.hypot(Math.max(Math.max(minX - (op.padX + 0.5), (op.padX + 0.5) - maxX), 0),
                Math.max(Math.max(minZ - (op.padZ + 0.5), (op.padZ + 0.5) - maxZ), 0));
        check(bayRoadOffset >= 5.0, "parking bay sits off road centerline (offset=" + bayRoadOffset + ")");
        check(padRoadOffset >= 8.0, "3x3 cargo pad sits off road centerline (offset=" + padRoadOffset + ")");
        check(bayWallClear >= 5.5, "parking bay clears outpost walls (clear=" + bayWallClear + ")");
        check(padWallClear >= 5.5, "3x3 cargo pad clears outpost walls (clear=" + padWallClear + ")");
    }

    private static void testConvoyRoutesZeroStructureIntersection() {
        BuildingConfig bcfg = BuildingConfig.defaults();
        LogisticsConfig lcfg = LogisticsConfig.defaults();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        TerrainGrid flatGrid = (x, z) -> new TerrainGrid.ColumnSample(64, false, 64);
        CompoundLayoutPlanner.PlannedCompound hqc = CompoundLayoutPlanner.plan(
                new SiteAnchor(0, 64, 0), TerrainMode.PLAINS, 12345L, bcfg, cat, flatGrid
        );
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, hqc.minX(), hqc.minZ(), hqc.maxX(), hqc.maxZ(),
                true, true, 1, 1, hqc.hullVertices()
        ));
        for (var s : hqc.slots()) {
            reg.register(new StructureRegistry.StructureEntry(
                    "slot:" + s.slotId(), StructureRegistry.StructureKind.HQ_SLOT, "base/" + s.slotId() + "_t0",
                    s.slotId(), 0, 0, s.maxPadMinX(), 63, s.maxPadMinZ(), s.rotation(),
                    s.maxPadMinX(), 63, s.maxPadMinZ(), s.maxPadMaxX(), 75, s.maxPadMaxZ(),
                    s.maxPadMinX(), s.maxPadMinZ(), s.maxPadMaxX(), s.maxPadMaxZ(),
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    1, 1, true, 1, List.of(), 0
            ));
        }
        var northGate = hqc.gates().get(0);
        reg.register(new StructureRegistry.StructureEntry(
                "gate:" + northGate.gateId(), StructureRegistry.StructureKind.HQ_GATE, "base/gate_north_t1", "", 1, 1,
                northGate.centerX() - 10, 63, northGate.centerZ() - 6, 0,
                northGate.centerX() - 10, 63, northGate.centerZ() - 6,
                northGate.centerX() + 10, 74, northGate.centerZ() + 6,
                northGate.centerX() - 10, northGate.centerZ() - 6,
                northGate.centerX() + 10, northGate.centerZ() + 6,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                1, 1, true, 1, List.of(), 0
        ));
        LogisticsStore store = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, reg, cat, lcfg);
        double sx = store.getHq().dockBayX;
        double sz = store.getHq().dockBayZ;
        HqAStarPlanner.AStarResult res = HqAStarPlanner.planInsideHq(reg, sx, sz, northGate.centerX() + 0.5, northGate.centerZ() + 0.5, 65.0);
        check(res.found() && res.waypoints().size() >= 2, "HQ A* finds collision-free path from dockBay to gate");
        int hits = 0;
        for (int i = 0; i < res.waypoints().size() - 1; i++) {
            double[] a = res.waypoints().get(i);
            double[] b = res.waypoints().get(i + 1);
            double segLen = Math.hypot(b[0] - a[0], b[2] - a[2]);
            int steps = Math.max(1, (int) Math.ceil(segLen));
            for (int k = 1; k < steps; k++) {
                double t = k / (double) steps;
                double px = a[0] + (b[0] - a[0]) * t;
                double pz = a[2] + (b[2] - a[2]) * t;
                if (HqAStarPlanner.isPointInsideAnyStructureObstacle(reg, px, pz)) {
                    hits++;
                }
            }
        }
        check(hits == 0, "HQ A* path has 0 interior building intersections (hits=" + hits + ")");
    }

    private static void testAckermannNeverOrbitsWaypoint() {
        // Case 1: target 3.5m sideways (yawErr = 90 deg, inside 5.36m turning radius)
        LogisticsStore.ConvoyMissionRecord m1 = new LogisticsStore.ConvoyMissionRecord("orbit_side");
        m1.x = 0.0; m1.z = 0.0; m1.headingYaw = 0.0; // facing +Z
        for (int t = 0; t < 120; t++) {
            ConvoyKinematicsLogic.stepAckermannTick(m1, -3.5, 0.0, 0.45, false, true);
            if (Math.hypot(-3.5 - m1.x, 0.0 - m1.z) <= 2.5) break;
        }
        check(Math.hypot(-3.5 - m1.x, 0.0 - m1.z) <= 2.5,
                "Ackermann side target inside Rmin converged without orbiting (dist=" + Math.hypot(-3.5 - m1.x, 0.0 - m1.z) + ")");

        // Case 2: target 4.0m directly behind (yawErr = 180 deg)
        LogisticsStore.ConvoyMissionRecord m2 = new LogisticsStore.ConvoyMissionRecord("orbit_back");
        m2.x = 0.0; m2.z = 0.0; m2.headingYaw = 0.0; // facing +Z
        for (int t = 0; t < 120; t++) {
            ConvoyKinematicsLogic.stepAckermannTick(m2, 0.0, -4.0, 0.45, false, true);
            if (Math.hypot(0.0 - m2.x, -4.0 - m2.z) <= 2.5) break;
        }
        check(Math.hypot(0.0 - m2.x, -4.0 - m2.z) <= 2.5,
                "Ackermann behind target converged without orbiting (dist=" + Math.hypot(0.0 - m2.x, -4.0 - m2.z) + ")");
    }

    private static void testOutpostRedBoxTerraceCoords() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -120, -120, 120, 120, true, true, 1, 1, List.of()
        ));
        // Real 49x49 outpost footprint (0..48 x -300..-252, floorY=63, driveway deck=64)
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_bunker_t3",
                "", 3, 3, 0, 63, -300, 0, 0, 63, -300, 48, 77, -252, 0, -300, 48, -252,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        ));
        // Road runs east from outpost at z=-276 (x=48..120) -> approaching local E face!
        reg.register(new StructureRegistry.StructureEntry(
                "road_east", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                "", 2, 2, 48, 63, -280, 0, 48, 63, -280, 120, 66, -272, 48, -280, 120, -272,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{48, 64, -276}, new int[]{120, 64, -276}), 7
        ));
        LogisticsStore store = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg);
        var op = store.getOutpost("outpost_friendly_0");
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(reg.get("outpost_friendly_0"));

        boolean bayOut = op.bayX < keep[0] || op.bayX > keep[2] || op.bayZ < keep[1] || op.bayZ > keep[3];
        boolean padOut = op.padX < keep[0] || op.padX > keep[2] || op.padZ < keep[1] || op.padZ > keep[3];
        check(bayOut && padOut, "49x49 red-box bay & pad clear inner fortress masonry keepout");
        check(op.bayY == 64.0 && op.padY == 64, "49x49 red-box terrace flush with outpost floorY+1");
        // Must pick local -Z notch (z < -276) instead of south bypass apron (z > -276)
        check(op.bayZ < -276.0 && op.padZ < -276, "49x49 red-box terrace selects empty north corner notch (not south bypass)");
        double latBay = Math.abs(op.bayZ - (-275.5));
        check(latBay >= 7.0, "49x49 bay sits >= 7m off driveway center (lat=" + latBay + ")");
        check(op.roadJoinX > 48.0, "roadJoin sits just outside east driveway exit (x=" + op.roadJoinX + ")");
    }

    private static void testRoadGraphNoSelfSplitAndPulloffPreserved() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -120, -120, 120, 120, true, true, 1, 1, List.of()
        ));
        // Real 49x49 outpost centered at (0, -276) with south driveway facing HQ
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_bunker_t3",
                "", 3, 3, -24, 63, -300, 0, -24, 63, -300, 24, 77, -252, -24, -300, 24, -252,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        ));
        // Chained 48m ROAD_SEGMENTs running north from z=-120 to z=-252 (seg0, seg1, seg2)
        for (int seg = 0; seg < 3; seg++) {
            int zStart = -120 - seg * 44;
            int zEnd = Math.max(-252, zStart - 44);
            List<int[]> cl = new java.util.ArrayList<>();
            for (int z = zStart; z >= zEnd; z -= 2) {
                cl.add(new int[]{0, 64, z});
            }
            if (cl.get(cl.size() - 1)[2] != zEnd) cl.add(new int[]{0, 64, zEnd});
            reg.register(new StructureRegistry.StructureEntry(
                    "road_north_seg" + seg, StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                    "", 2, 2, -4, 63, zEnd, 0, -4, 63, zEnd, 4, 66, zStart, -4, zEnd, 4, zStart,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    10, 10, true, 1, cl, 7
            ));
        }

        LogisticsStore store = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg);
        var op = store.getOutpost("outpost_friendly_0");

        ConvoyRoadGraph g = ConvoyRoadGraph.build(reg, new FieldConstructionStore(), store);
        check(g.edges().containsKey("pulloff_aj_outpost_friendly_0"), "pulloff_aj_ edge preserved (not merged into bay)");
        check(g.edges().containsKey("pulloff_jb_outpost_friendly_0"), "pulloff_jb_ edge preserved (not merged into bay)");
        // Ensure zero self-split fragments on chained 48m road segments!
        check(g.edges().containsKey("road_north_seg0") && g.edges().containsKey("road_north_seg1"),
                "48m road segments NOT self-split into fragments");

        // Adjacent road segments must meet continuously within < 0.1m
        ConvoyRoadGraph.RouteResult rr = g.findRouteToOutpost(0.5, -120.0, "outpost_friendly_0", Set.of(), cfg, 16.0, null);
        check(rr.reachable(), "route to 49x49 outpost reachable via explicit op_bay");
        check(rr.edgeKeys().contains("pulloff_jb_outpost_friendly_0"), "route monotonically traverses pulloff_jb_ into bay");
        double maxGap = 0.0;
        for (int i = 0; i < rr.waypoints().size() - 1; i++) {
            double[] a = rr.waypoints().get(i);
            double[] b = rr.waypoints().get(i + 1);
            maxGap = Math.max(maxGap, Math.hypot(b[0] - a[0], b[2] - a[2]));
        }
        check(maxGap <= 15.0, "chained road segments have zero 16-36m node-merge gaps (maxStep=" + maxGap + ")");
        double[] last = rr.waypoints().get(rr.waypoints().size() - 1);
        check(Math.hypot(last[0] - op.bayX, last[2] - op.bayZ) < 0.5, "route terminates exactly at op.bay");
    }

    private static void testSplineLutAndRppZeroSpinTracking() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        // L-bend (90 deg turn) + S-curve + terminal dock bay
        List<double[]> raw = List.of(
                new double[]{0.0, 64.0, 0.0, 2.0},
                new double[]{0.0, 64.0, 25.0, 2.0},
                new double[]{25.0, 64.0, 25.0, 2.0},
                new double[]{35.0, 64.0, 42.0, 2.0},
                new double[]{45.0, 64.0, 42.0, 1.0}
        );
        ConvoySplinePath spline = ConvoySplinePath.fromWaypoints(raw, cfg);
        check(spline.totalLength() > 50.0 && spline.size() > 200, "arc-length LUT generated at 0.25m resolution");

        // Verify physical 20-TPS RPP reaches end cleanly with bounded yaw rate (zero 9 deg/tick spin!)
        LogisticsStore.ConvoyMissionRecord m = new LogisticsStore.ConvoyMissionRecord("rpp_sim");
        m.x = 0.0; m.y = 64.0; m.z = 0.0; m.headingYaw = 0.0; m.splineS = 0.0;
        double maxYawStep = 0.0;
        double maxAbsD = 0.0;
        boolean arrived = false;
        for (int t = 0; t < 400; t++) {
            double prevYaw = m.headingYaw;
            var res = ConvoyKinematicsLogic.stepRppSplineTick(m, spline, cfg.convoySpeedForRoadTier(2), 0.0, false, cfg);
            double dy = Math.abs(ConvoyKinematicsLogic.wrapDeg(m.headingYaw - prevYaw));
            maxYawStep = Math.max(maxYawStep, dy);
            maxAbsD = Math.max(maxAbsD, Math.abs(res.lateralD()));
            if (res.arrived()) {
                arrived = true;
                break;
            }
        }
        check(arrived, "20-TPS RPP completed 90-deg bend + S-curve + terminal bay");
        check(maxYawStep <= 6.5, "RPP never exceeds physical Ackermann yaw rate (max=" + maxYawStep + " deg/tick)");
        check(maxAbsD <= 3.0, "RPP stays tightly bounded inside corridor (max|d|=" + maxAbsD + "m)");

        // Virtual spline transit reaches exact same endpoint with 1:1 parity
        LogisticsStore.ConvoyMissionRecord v = new LogisticsStore.ConvoyMissionRecord("rpp_virt");
        v.x = 0.0; v.y = 64.0; v.z = 0.0; v.splineS = 0.0;
        var vRes = ConvoyKinematicsLogic.advanceVirtualAlongSpline(v, spline, cfg, 400);
        check(vRes.arrived() && Math.hypot(v.x - 45.0, v.z - 42.0) < 0.5, "virtual spline arrived at exact same bay endpoint");
    }

    private static void testReedsSheppCuspTurnbackAndReturnReverse() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        // 1. Bay reverse departure enforces 3-tick STOP->SHIFT cusp and swings nose smoothly
        LogisticsStore.ConvoyMissionRecord dep = new LogisticsStore.ConvoyMissionRecord("rs_dep");
        dep.x = 8.0; dep.z = 0.0; dep.headingYaw = 180.0; // facing -Z into bay
        var depPlan = ConvoyManeuverPlanner.planBayReverseDeparture(8.0, 0.0, 180.0, 0.0, 10.0, 0.0, cfg.convoyReverseSpeed());
        double maxYawStep = 0.0;
        for (int t = 0; t < 120; t++) {
            double prevYaw = dep.headingYaw;
            boolean done = depPlan.stepTick(dep);
            maxYawStep = Math.max(maxYawStep, Math.abs(ConvoyKinematicsLogic.wrapDeg(dep.headingYaw - prevYaw)));
            if (done) break;
        }
        check(!depPlan.active, "bay reverse departure plan completed");
        check(dep.z > 4.0 && maxYawStep <= 6.5, "bay reverse backed cleanly out toward road without spin");

        // 2. Historical spline reverse strictly retreats along s (fixes return-leg backIdx orbiting!)
        List<double[]> straight = List.of(
                new double[]{0.0, 64.0, 0.0, 2.0},
                new double[]{0.0, 64.0, 40.0, 2.0}
        );
        ConvoySplinePath sp = ConvoySplinePath.fromWaypoints(straight, cfg);
        LogisticsStore.ConvoyMissionRecord rev = new LogisticsStore.ConvoyMissionRecord("rs_hist_rev");
        rev.x = 0.0; rev.z = 25.0; rev.headingYaw = 0.0; rev.splineS = 25.0; rev.returnLeg = true;
        var histPlan = ConvoyManeuverPlanner.planHistoricalReverse(sp, rev.splineS, 6.5, cfg.convoyReverseSpeed());
        for (int t = 0; t < 80; t++) {
            if (histPlan.stepTick(rev)) break;
        }
        check(rev.z < 20.0 && Math.abs(rev.x) < 0.25, "historical reverse retreated straight backward (z=" + rev.z + ")");

        // 3. Reeds-Shepp 3-point K-turn executes explicit cusp pauses and turns around cleanly
        LogisticsStore.ConvoyMissionRecord kt = new LogisticsStore.ConvoyMissionRecord("rs_kturn");
        kt.x = 0.0; kt.z = 0.0; kt.headingYaw = 0.0;
        var ktPlan = ConvoyManeuverPlanner.planThreePointKTurn(0.0, 180.0, 1.0, cfg.convoyReverseSpeed());
        boolean sawCuspPause = false;
        double maxKtYawStep = 0.0;
        for (int t = 0; t < 240; t++) {
            double prevYaw = kt.headingYaw;
            boolean done = ktPlan.stepTick(kt);
            if (kt.gearShiftTicks > 0) sawCuspPause = true;
            maxKtYawStep = Math.max(maxKtYawStep, Math.abs(ConvoyKinematicsLogic.wrapDeg(kt.headingYaw - prevYaw)));
            if (done) break;
        }
        check(!ktPlan.active && sawCuspPause, "3-point K-turn executed mandatory STOP->SHIFT cusp pause");
        check(maxKtYawStep <= 6.5, "3-point K-turn respected physical Ackermann yaw rate (max=" + maxKtYawStep + ")");
        check(Math.abs(ConvoyKinematicsLogic.wrapDeg(kt.headingYaw - 180.0)) <= 25.0,
                "3-point K-turn reversed heading cleanly (finalYaw=" + kt.headingYaw + ")");
    }

    private static void testOutpostCircularRingBypassAndHqFacePreference() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        // HQ located directly WEST of the outpost at (-300, 0)
        reg.setHqState(new StructureRegistry.HqCompoundState(
                -300, 64, 0, "plains", 64, -420, -120, -180, 120, true, true, 1, 1, List.of()
        ));
        // 49x49 intermediate outpost centered at (0, 0): bounds [-24..24, -24..24]
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_bunker_t3",
                "", 3, 3, -24, 63, -24, 0, -24, 63, -24, 24, 77, 24, -24, -24, 24, 24,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        ));
        // 3 roads meeting at this outpost: WEST (HQ-facing), NORTH, and SOUTH
        reg.register(new StructureRegistry.StructureEntry(
                "road_west_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                "", 2, 2, -100, 63, -4, 0, -100, 63, -4, -26, 66, 4, -100, -4, -26, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{-100, 64, 0}, new int[]{-26, 64, 0}), 7
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_north_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                "", 2, 2, -4, 63, -100, 0, -4, 63, -100, 4, 66, -26, -4, -100, 4, -26,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{0, 64, -26}, new int[]{0, 64, -100}), 7
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_south_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_2",
                "", 2, 2, -4, 63, 26, 0, -4, 63, 26, 4, 66, 100, -4, 26, 4, 100,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(new int[]{0, 64, 26}, new int[]{0, 64, 100}), 7
        ));

        LogisticsStore store = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg);
        var op = store.getOutpost("outpost_friendly_0");

        // Must pick WEST (HQ-facing) face: bayX < -15, roadJoinX < -24
        check(op.bayX < -15.0 && op.roadJoinX < -24.0,
                "3-road outpost selects HQ-facing WEST face (bayX=" + op.bayX + ", joinX=" + op.roadJoinX + ")");

        ConvoyRoadGraph g = ConvoyRoadGraph.build(reg, new FieldConstructionStore(), store);
        int bypassCount = 0;
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(reg.get("outpost_friendly_0"));
        for (var edge : g.edges().values()) {
            if (!edge.edgeKey().startsWith("bypass_outpost_friendly_0_")) continue;
            bypassCount++;
            for (double[] pt : edge.polyline()) {
                double r = Math.hypot(pt[0] - 0.5, pt[2] - 0.5);
                check(r >= 24.0 && r <= 31.5,
                        "circular bypass waypoint stays strictly on r=24..31.5m paved ring (r=" + r + ")");
                check(pt[0] < keep[0] || pt[0] > keep[2] || pt[2] < keep[1] || pt[2] > keep[3],
                        "circular bypass clears inner fortress keepout");
            }
        }
        check(bypassCount >= 2, "circular ring bypass edges generated around 3-road outpost (count=" + bypassCount + ")");
    }

    private static void testRoadSlopeZeroTwoBlockSteps() {
        List<int[]> xz = new ArrayList<>();
        int[] rawY = new int[40];
        for (int i = 0; i < 40; i++) {
            xz.add(new int[]{i, 0});
            // Sharp 4-block vertical cliff in the middle simulating a steep bridge transition
            rawY[i] = i < 20 ? 64 : 68;
        }
        Set<Integer> pins = Set.of(0, 39);
        int[] smoothed = RoadNetworkPlanner.enforceMaxSlope2Per10(xz, rawY, pins, 49, 2);
        List<int[]> pts3d = new ArrayList<>();
        for (int i = 0; i < smoothed.length; i++) {
            pts3d.add(new int[]{xz.get(i)[0], smoothed[i], xz.get(i)[1]});
            if (i > 0) {
                int step = Math.abs(smoothed[i] - smoothed[i - 1]);
                check(step <= 1, "road slope has zero 2-block vertical steps at i=" + i + " (step=" + step + ")");
            }
        }
        check(RoadNetworkPlanner.validateMaxSlope2Per10(pts3d, 2), "validateMaxSlope2Per10 accepts relaxed profile");

        // Validator MUST reject an adjacent 2-block jump even if maxRisePer10=2 over 10m
        List<int[]> badPts = List.of(
                new int[]{0, 64, 0},
                new int[]{1, 64, 0},
                new int[]{2, 66, 0},
                new int[]{3, 66, 0}
        );
        check(!RoadNetworkPlanner.validateMaxSlope2Per10(badPts, 2), "validateMaxSlope2Per10 rejects adjacent 2-block step");
    }

    private static void testSplineCruiseBoostAndGradientDecel() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        double baseTier2 = cfg.convoySpeedForRoadTier(2);

        // Long flat straightaway road (tier 2) should boost above baseTier2 in the middle
        List<double[]> flat = new ArrayList<>();
        for (int i = 0; i <= 6; i++) {
            flat.add(new double[]{0.0, 64.0, i * 15.0, 2.0});
        }
        ConvoySplinePath flatSp = ConvoySplinePath.fromWaypoints(flat, cfg);
        double flatMidSpeed = flatSp.sampleAtS(flatSp.totalLength() * 0.5).maxSpeed();
        check(flatMidSpeed > baseTier2 * 1.35,
                "flat straightaway road surges well above base speed (mid=" + flatMidSpeed + ", base=" + baseTier2 + ")");

        // Steady uphill road (rising 0.25 grade) should decelerate smoothly well below flat cruise speed
        List<double[]> uphill = new ArrayList<>();
        for (int i = 0; i <= 6; i++) {
            uphill.add(new double[]{0.0, 64.0 + i * 3.75, i * 15.0, 2.0});
        }
        ConvoySplinePath upSp = ConvoySplinePath.fromWaypoints(uphill, cfg);
        double upMidSpeed = upSp.sampleAtS(upSp.totalLength() * 0.5).maxSpeed();
        check(upMidSpeed < flatMidSpeed * 0.75,
                "uphill road progressively slows below flat cruise (up=" + upMidSpeed + ", flat=" + flatMidSpeed + ")");

        // Tight 90-degree curve should slow well below straightaway cruise
        List<double[]> turn = List.of(
                new double[]{0.0, 64.0, 0.0, 2.0},
                new double[]{0.0, 64.0, 30.0, 2.0},
                new double[]{30.0, 64.0, 30.0, 2.0}
        );
        ConvoySplinePath turnSp = ConvoySplinePath.fromWaypoints(turn, cfg);
        double turnSpeed = turnSp.sampleAtS(turnSp.totalLength() * 0.5).maxSpeed();
        check(turnSpeed < flatMidSpeed * 0.75,
                "curve decelerates smoothly below flat straightaway cruise (turn=" + turnSpeed + ", flat=" + flatMidSpeed + ")");
    }

    private static void testHqAStarPrefersPavedHqRoads() {
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "plains", 64, -60, 60, -60, 60, true, true, 1, 1, List.of()
        ));
        // Build a slightly longer paved road dogleg (x=20 from z=-30..30) vs direct unpaved diagonal (-30..30 straight at x=0)
        Set<Long> paved = new HashSet<>();
        for (int x = 0; x <= 20; x += 2) {
            paved.add(HqAStarPlanner.packGridCell(x, -30));
            paved.add(HqAStarPlanner.packGridCell(x, 30));
        }
        for (int z = -30; z <= 30; z += 2) {
            paved.add(HqAStarPlanner.packGridCell(20, z));
        }
        var res = HqAStarPlanner.planInsideHq(reg, 0.0, -30.0, 0.0, 30.0, 64.0, 64.0, Set.of(), paved);
        check(res.found() && !res.waypoints().isEmpty(), "HQ A* with preferred paved road finds valid path");
        double maxX = 0.0;
        for (double[] wp : res.waypoints()) {
            maxX = Math.max(maxX, wp[0]);
        }
        check(maxX >= 16.0, "HQ A* follows preferred paved road corridor instead of cutting across unpaved terrain (maxX=" + maxX + ")");

        // Odd-bounded HQ compound regression check (guards against packGridCell even-parity mismatch)
        StructureRegistry oddReg = new StructureRegistry();
        oddReg.setHqState(new StructureRegistry.HqCompoundState(
                0, 64, 0, "sea", 64, -61, 61, -61, 61, true, true, 1, 1, List.of()
        ));
        var oddRes = HqAStarPlanner.planInsideHq(oddReg, 0.0, -30.0, 0.0, 30.0, 64.0, 64.0, Set.of(), paved);
        check(oddRes.found() && !oddRes.waypoints().isEmpty(), "odd-bounded HQ A* finds valid path");
        double oddMaxX = 0.0;
        for (double[] wp : oddRes.waypoints()) {
            oddMaxX = Math.max(oddMaxX, wp[0]);
        }
        check(oddMaxX >= 16.0, "odd-bounded HQ A* preserves even-parity preferred road lookup (maxX=" + oddMaxX + ")");
    }

    private static void testOutpostRoadRimFlushPinning() {
        BuildingConfig cfg = BuildingConfig.defaults();
        // Terrain dips to y=60 right outside outpost circular ring while outpost floor is y=72
        TerrainGrid grid = (x, z) -> {
            double d = Math.hypot(x - 160, z);
            int sy = d <= 36 ? 73 : 61;
            return new TerrainGrid.ColumnSample(sy, false, 62);
        };
        var gate = new RoadNetworkPlanner.StationNode("gate_east", 0, 64, 0, 8, 0, true, 4);
        var outpost = new RoadNetworkPlanner.StationNode("outpost_friendly_0", 160, 72, 0, 134, 0, true, 24, 24, -1, 0);
        var segs = RoadNetworkPlanner.planNetwork(
                List.of(gate, outpost), -100, 0, new int[]{-150, -50, -50, 50},
                List.of(new int[]{-150, -50, -50, 50}, new int[]{136, -24, 184, 24}), cfg, grid
        );
        check(!segs.isEmpty(), "outpost road rim test produced segments");
        int rimPointsChecked = 0;
        for (var seg : segs) {
            var pts = seg.centerlineXZ();
            for (int i = 0; i < pts.size(); i++) {
                double d = Math.hypot(pts.get(i)[0] - 160, pts.get(i)[2]);
                if (d <= 24 + 6.5) {
                    check(pts.get(i)[1] == 72,
                            "road point inside outpost ring rim stays flush at floorY=72 (d=" + d + ", y=" + pts.get(i)[1] + ")");
                    rimPointsChecked++;
                }
                if (i > 0) {
                    int step = Math.abs(pts.get(i)[1] - pts.get(i - 1)[1]);
                    check(step <= 1, "outpost connecting road has zero 2-block vertical steps (step=" + step + ")");
                }
            }
        }
        check(rimPointsChecked > 0, "verified at least one road point pinned on outpost ring rim");
    }

    private static void testGentleHqTerracingAndPersistedHqRoadGraph() {
        BuildingConfig cfg = BuildingConfig.defaults();
        check(cfg.hqScatter().maxPlainsSlotDeltaY() == 4 && cfg.hqScatter().maxMountainSlotDeltaY() == 10,
                "BuildingConfig gentle terracing defaults maxPlainsSlotDeltaY=4, maxMountainSlotDeltaY=10");
        Path cfgDir = Path.of("01_blueprint/manual_overrides/config/starfall");
        if (!Files.exists(cfgDir.resolve("blueprints/manifest.json"))) {
            cfgDir = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        }
        if (Files.exists(cfgDir.resolve("blueprints/manifest.json"))) {
            var rr = BlueprintManifest.reload(cfgDir);
            check(rr.ok(), "reloaded blueprints for HQ road graph test");
        }
        var cat = BlueprintManifest.get();
        check(cat != null, "BlueprintManifest catalog loaded for HQ road graph test");

        // Rolling +24 hill covering NE quadrant of HQ compound: gentle terracing clamps plains <= +4, mountain <= +10
        int hqY = 64;
        TerrainGrid hillGrid = (x, z) -> {
            double dist = Math.hypot(x - 110, z + 110);
            int sy = hqY;
            if (dist < 140.0) {
                double t = Math.max(0.0, 1.0 - dist / 140.0);
                sy = hqY + (int) Math.round(24.0 * Math.pow(t, 0.65));
            }
            return new TerrainGrid.ColumnSample(sy, false, 62);
        };
        var hq = new SiteAnchor(0, hqY, 0);
        var plainsComp = CompoundLayoutPlanner.plan(hq, TerrainMode.PLAINS, 20260101L, cfg, cat, hillGrid);
        for (var sl : plainsComp.slots()) {
            check(Math.abs(sl.baseY() - hqY) <= cfg.hqScatter().maxPlainsSlotDeltaY(),
                    "PLAINS slot obeys gentle +-4 terracing: " + sl.slotId() + " baseY=" + sl.baseY());
        }
        var mtnComp = CompoundLayoutPlanner.plan(hq, TerrainMode.MOUNTAIN, 20260101L, cfg, cat, hillGrid);
        for (var sl : mtnComp.slots()) {
            check(Math.abs(sl.baseY() - hqY) <= cfg.hqScatter().maxMountainSlotDeltaY(),
                    "MOUNTAIN slot obeys gentle +-10 terracing: " + sl.slotId() + " baseY=" + sl.baseY());
        }
        check(!plainsComp.internalRoads().isEmpty(), "HQ planner exports persisted internal roads");

        // Persist HQ slots, gates, and HQ_INTERNAL_ROADs into StructureRegistry, round-trip GZIP, and route strictly on persisted HQ road graph!
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, hqY, 0, "plains", hqY, plainsComp.minX(), plainsComp.minZ(), plainsComp.maxX(), plainsComp.maxZ(),
                true, true, 1, 1, plainsComp.hullVertices()
        ));
        for (var s : plainsComp.slots()) {
            reg.register(new StructureRegistry.StructureEntry(
                    "slot:" + s.slotId(), StructureRegistry.StructureKind.HQ_SLOT, "base/" + s.slotId() + "_t0",
                    s.slotId(), 0, 0, s.maxPadMinX(), s.baseY() - 1, s.maxPadMinZ(), s.rotation(),
                    s.maxPadMinX(), s.baseY() - 1, s.maxPadMinZ(), s.maxPadMaxX(), s.baseY() + 12, s.maxPadMaxZ(),
                    s.maxPadMinX(), s.maxPadMinZ(), s.maxPadMaxX(), s.maxPadMaxZ(),
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    1, 1, true, 1, List.of(), 0
            ));
        }
        for (var g : plainsComp.gates()) {
            reg.register(new StructureRegistry.StructureEntry(
                    "gate:" + g.gateId(), StructureRegistry.StructureKind.HQ_GATE, "base/" + g.gateId() + "_t1", "", 1, 1,
                    g.centerX() - 10, g.baseY() - 1, g.centerZ() - 6, 0,
                    g.centerX() - 10, g.baseY() - 1, g.centerZ() - 6, g.centerX() + 10, g.baseY() + 10, g.centerZ() + 6,
                    g.centerX() - 10, g.centerZ() - 6, g.centerX() + 10, g.centerZ() + 6,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    1, 1, true, 1, List.of(), 0
            ));
        }
        for (var hqr : plainsComp.internalRoads()) {
            reg.register(new StructureRegistry.StructureEntry(
                    "hq_road:" + hqr.id(), StructureRegistry.StructureKind.HQ_INTERNAL_ROAD,
                    hqr.isMain() ? "hq_road/main" : "hq_road/spur", hqr.slotId(),
                    hqr.isMain() ? 2 : 1, hqr.isMain() ? 2 : 1,
                    plainsComp.minX(), hqY - 4, plainsComp.minZ(), 0,
                    plainsComp.minX(), hqY - 4, plainsComp.minZ(), plainsComp.maxX(), hqY + 10, plainsComp.maxZ(),
                    plainsComp.minX(), plainsComp.minZ(), plainsComp.maxX(), plainsComp.maxZ(),
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    hqr.centerline3D().size(), hqr.centerline3D().size(), true, 1, hqr.centerline3D(), hqr.width()
            ));
        }

        // GZIP round-trip verifies HQ_INTERNAL_ROAD persistence across cold restarts
        byte[] gz = reg.toCompressedBytes();
        StructureRegistry restored = new StructureRegistry();
        restored.loadCompressedBytes(gz);
        check(restored.listByKind(StructureRegistry.StructureKind.HQ_INTERNAL_ROAD).size() == plainsComp.internalRoads().size(),
                "HQ_INTERNAL_ROAD entries round-trip cleanly through GZIP persistence");

        LogisticsConfig lcfg = LogisticsConfig.defaults();
        LogisticsStore lstore = new LogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(lstore, restored, cat, lcfg);
        ConvoyRoadGraph graph = ConvoyRoadGraph.build(restored, new FieldConstructionStore(), lstore);
        check(graph.hasHqInternalRoads(), "ConvoyRoadGraph ingests persisted HQ_INTERNAL_ROAD subgraph");

        int reachableGates = 0;
        for (var g : plainsComp.gates()) {
            var hqRoute = graph.findHqInternalRoute(
                    lstore.getHq().dockBayX, lstore.getHq().dockBayZ,
                    g.centerX() + 0.5, g.centerZ() + 0.5,
                    Set.of(), lcfg
            );
            if (hqRoute.reachable() && !hqRoute.edgeKeys().isEmpty()) {
                reachableGates++;
            }
        }
        check(reachableGates == 4, "all 4 HQ gates reachable from dockBay strictly via persisted HQ_INTERNAL_ROAD graph (got " + reachableGates + ")");

        // Blocking one gate's trunk forces clean fallback to other gates
        var blockedGate = plainsComp.gates().get(0);
        Set<String> blockNorth = new HashSet<>();
        for (String ek : graph.edges().keySet()) {
            if (ek.contains(blockedGate.gateId())) blockNorth.add(ek);
        }
        var blockedRes = graph.findHqInternalRoute(
                lstore.getHq().dockBayX, lstore.getHq().dockBayZ,
                blockedGate.centerX() + 0.5, blockedGate.centerZ() + 0.5,
                blockNorth, lcfg
        );
        var altGate = plainsComp.gates().get(1);
        var altRes = graph.findHqInternalRoute(
                lstore.getHq().dockBayX, lstore.getHq().dockBayZ,
                altGate.centerX() + 0.5, altGate.centerZ() + 0.5,
                blockNorth, lcfg
        );
        check(!blockedRes.reachable() && altRes.reachable(),
                "blocked HQ gate trunk cleanly fails over to alternate HQ gate via persisted road graph");

        // HQ obstacle replanning MUST avoid snapping to far-side HQ nodes beyond a barrier ahead!
        ConvoyRoadGraph.RoadEdge sampleHqEdge = null;
        for (var e : graph.edges().values()) {
            if (ConvoyRoadGraph.isHqInternalEdgeKey(e.edgeKey()) && e.lengthMeters() >= 10.0) {
                sampleHqEdge = e;
                break;
            }
        }
        check(sampleHqEdge != null, "found long HQ internal road edge for obstacle-avoidance snap test");
        if (sampleHqEdge != null) {
            var nA = graph.nodes().get(sampleHqEdge.fromNodeId());
            var nB = graph.nodes().get(sampleHqEdge.toNodeId());
            // Place convoy 65% along A->B (closer to B), with a barrier between convoy and B at 80% along A->B
            double cx = nA.x() + (nB.x() - nA.x()) * 0.65;
            double cz = nA.z() + (nB.z() - nA.z()) * 0.65;
            double ox = nA.x() + (nB.x() - nA.x()) * 0.80;
            double oz = nA.z() + (nB.z() - nA.z()) * 0.80;
            String snapped = graph.findNearestHqNodeAvoidingForward(cx, cz, 48.0, new double[]{ox, oz});
            check(snapped != null && !snapped.equals(nB.id()),
                    "HQ obstacle-avoidance snap skips far-side node beyond barrier (snapped=" + snapped + ", far=" + nB.id() + ")");
            var closestHq = graph.findClosestHqEdge(ox, oz, 6.0);
            check(closestHq != null && ConvoyRoadGraph.isHqInternalEdgeKey(closestHq.edgeKey()),
                    "findClosestHqEdge resolves persisted HQ internal edge");
        }
    }

    private static void testRightHandNormalParityAndBidirectionalTraffic() {
        LogisticsConfig cfg = LogisticsConfig.defaults();
        // Straight road heading +Z (yaw = 0 deg -> MC fwd = (0, 1), MC right = (-1, 0))
        ConvoySplinePath southRoad = ConvoySplinePath.fromWaypoints(List.of(
                new double[]{0.0, 64.0, 0.0, 1.0},
                new double[]{0.0, 64.0, 60.0, 1.0}
        ), cfg);
        check(Math.abs(southRoad.sampleAtS(30.0).corridorHalfWidth() - 2.25) < 1e-6,
                "tier >= 1 corridorHalfWidth widened to 2.25");
        ConvoySplinePath hqRoad = ConvoySplinePath.fromWaypoints(List.of(
                new double[]{0.0, 64.0, 0.0, 0.0},
                new double[]{0.0, 64.0, 30.0, 0.0}
        ), cfg);
        check(Math.abs(hqRoad.sampleAtS(15.0).corridorHalfWidth() - 1.30) < 1e-6,
                "tier 0 corridorHalfWidth widened to 1.30");

        // projectLocal: right side of +Z heading is x = -1.2 -> signedD must be +1.2
        ConvoySplinePath.Projection pRight = southRoad.projectLocal(-1.2, 20.0, -1.0, 0.0, 0.0, 0.0);
        check(Math.abs(pRight.d() - 1.2) < 1e-3,
                "projectLocal right-hand normal (+Z heading, -X offset -> d=+1.2, got " + pRight.d() + ")");

        // stepRppSplineTick: lateralOffsetD = +1.30 on +Z road shifts lookX strictly to -1.30
        LogisticsStore.ConvoyMissionRecord mS = new LogisticsStore.ConvoyMissionRecord("rh_s");
        mS.x = 0.0; mS.z = 20.0; mS.headingYaw = 0.0; mS.splineS = 20.0;
        var stepS = ConvoyKinematicsLogic.stepRppSplineTick(mS, southRoad, 0.30, 1.30, false, cfg);
        check(Math.abs(stepS.lookX() - (-1.30)) < 1e-3,
                "stepRppSplineTick +1.30 on +Z shifts lookX to -1.30 (got " + stepS.lookX() + ")");

        // Straight road heading -Z (yaw = 180 deg -> MC fwd = (0, -1), MC right = (+1, 0))
        ConvoySplinePath northRoad = ConvoySplinePath.fromWaypoints(List.of(
                new double[]{0.0, 64.0, 60.0, 1.0},
                new double[]{0.0, 64.0, 0.0, 1.0}
        ), cfg);
        ConvoySplinePath.Projection pRightN = northRoad.projectLocal(1.2, 40.0, -1.0, 180.0, 0.0, 0.0);
        check(Math.abs(pRightN.d() - 1.2) < 1e-3,
                "projectLocal right-hand normal (-Z heading, +X offset -> d=+1.2, got " + pRightN.d() + ")");
        LogisticsStore.ConvoyMissionRecord mN = new LogisticsStore.ConvoyMissionRecord("rh_n");
        mN.x = 0.0; mN.z = 40.0; mN.headingYaw = 180.0; mN.splineS = 20.0;
        var stepN = ConvoyKinematicsLogic.stepRppSplineTick(mN, northRoad, 0.30, 1.30, false, cfg);
        check(Math.abs(stepN.lookX() - 1.30) < 1e-3,
                "stepRppSplineTick +1.30 on -Z shifts lookX to +1.30 (got " + stepN.lookX() + ")");

        // Bidirectional head-on passing on wide road: both shift right (+1.30m) and keep speed > 0 (<= 0.32)
        var aS = new ConvoyKinematicsLogic.TrafficAgent("vS", 0.0, 20.0, 0.0, 0.40, false);
        var aN = new ConvoyKinematicsLogic.TrafficAgent("vN", 0.0, 40.0, 180.0, 0.40, false);
        var adjS = ConvoyKinematicsLogic.evaluateTrafficInteraction("vS", 0.0, 20.0, 0.0, 0.45, 1, false, false, 20.0, 40.0, List.of(aS, aN));
        var adjN = ConvoyKinematicsLogic.evaluateTrafficInteraction("vN", 0.0, 40.0, 180.0, 0.45, 1, false, false, 20.0, 40.0, List.of(aS, aN));
        check(adjS.passingOncoming() && adjS.targetLateralOffsetD() >= 1.29 && adjS.maxSpeed() > 0.0 && adjS.maxSpeed() <= 0.32,
                "head-on southbound shifts right +1.30m and keeps moving <= 0.32");
        check(adjN.passingOncoming() && adjN.targetLateralOffsetD() >= 1.29 && adjN.maxSpeed() > 0.0 && adjN.maxSpeed() <= 0.32,
                "head-on northbound shifts right +1.30m and keeps moving <= 0.32");

        // Narrow 5m span: approaching vehicle yields at entrance if oncoming vehicle is already inside narrow span
        var inNarrow = new ConvoyKinematicsLogic.TrafficAgent("nIn", 0.0, 35.0, 180.0, 0.25, true);
        var waitAdj = ConvoyKinematicsLogic.evaluateTrafficInteraction("nWait", 0.0, 20.0, 0.0, 0.40, 1, false, false, 20.0, 40.0, List.of(inNarrow));
        check(waitAdj.maxSpeed() == 0.0 && waitAdj.yielding(), "vehicle outside narrow span yields to oncoming inside span");

        // Same-direction car-following: < 6.5m stops, 6.5..12.0m tapers speed
        var leadClose = new ConvoyKinematicsLogic.TrafficAgent("lead", 0.0, 25.5, 0.0, 0.20, false);
        var folClose = ConvoyKinematicsLogic.evaluateTrafficInteraction("fol", 0.0, 20.0, 0.0, 0.45, 1, false, false, 20.0, 40.0, List.of(leadClose));
        check(folClose.maxSpeed() == 0.0 && folClose.yielding(), "car-following stops at dist < 6.5m");
        var leadMid = new ConvoyKinematicsLogic.TrafficAgent("lead2", 0.0, 29.0, 0.0, 0.20, false);
        var folMid = ConvoyKinematicsLogic.evaluateTrafficInteraction("fol2", 0.0, 20.0, 0.0, 0.45, 1, false, false, 20.0, 40.0, List.of(leadMid));
        check(folMid.maxSpeed() > 0.0 && folMid.maxSpeed() < 0.45, "car-following tapers speed between 6.5m and 12.0m");
    }
}
