package com.starfall.bastion;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.ConstructionConfig;
import com.starfall.bastion.construction.ConstructionLedgerLogic;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.construction.FrontlineCorridorLogic;
import com.starfall.bastion.construction.SapperProtectionRules;
import com.starfall.bastion.construction.TrenchGeometryLogic;
import com.starfall.bastion.core.RulePredicates;
import com.starfall.bastion.state.LedgerState;
import com.starfall.bastion.state.SiteAnchor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public final class Phase2UnitTests {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testConstructionConfigAndBlueprintsReload();
        testFrontlineCorridorStrictAnchorsAndHeightLock();
        testLedgerConservationAndNoRefundDupe();
        testFieldConstructionStoreSerialization();
        testSapperProtectionAndBedrockFloor();
        testTrenchGeometryAndHostileSuppression();
        testComputeRoadColumnsPreservesSlopes();
        testDawnDiffV3ProgressiveAndEmplacementRoundTrip();
        System.out.println("[UNIT_PASS] All " + passed + " Phase 2 pure-Java unit checks passed.");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Phase 2 unit assertion failed: " + msg);
        }
        passed++;
    }

    private static void testConstructionConfigAndBlueprintsReload() throws Exception {
        Path realCfg = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        if (!Files.isDirectory(realCfg)) {
            realCfg = Path.of("01_blueprint/manual_overrides/config/starfall");
        }
        StarfallConfig.Snapshot prevCfg = StarfallConfig.get();
        BlueprintManifest.Catalog prevCat = BlueprintManifest.get();
        try {
            var res = StarfallConfig.reload(realCfg);
            check(res.ok(), "StarfallConfig.reload loads construction.json cleanly: " + res.errors());
            ConstructionConfig cc = StarfallConfig.get().construction();
            check(cc.corridorHalfWidth() == 180, "corridorHalfWidth == 180");
            check(cc.outdoorNormalMaxLiftAboveSurface() == 4, "normal height lock == 4");
            check(cc.outdoorFortFrameMaxLiftAboveSurface() == 8, "fort_frame height lock == 8");
            check(cc.heavyCrates().size() == 5, "5 heavy crates configured");
            check(cc.findCrate("bunker_crate") != null && cc.findCrate("bunker_crate").alloyCost() == 0, "bunker_crate -> 0 alloy");
            check("fcp:empl_m2".equals(cc.findCrate("starfall_bastion:mg_emplacement").entityType()), "mg_emplacement -> fcp:empl_m2");
            check("fcp:empl_zis3".equals(cc.findCrate("starfall_bastion:field_artillery").entityType()), "field_artillery -> fcp:empl_zis3");
            check(cc.hammer().foxholeProgressiveSpeedMultiplier() >= 2.0, "foxhole progressive speed multiplier >= 2.0");
            for (var ws : cc.hammer().lineWallStyles().values()) {
                check(ws.progressive(), "lineWallStyle '" + ws.id() + "' defaults to progressive=true");
            }
            for (var hc : cc.heavyCrates().values()) {
                check(hc.progressive(), "heavyCrate '" + hc.crateId() + "' defaults to progressive=true");
            }
            check(cc.hammer().mineSpurStyles().size() == 4, "4 solid road styles configured");
            check(cc.hammer().mineSpurStyles().containsKey("gravel_spur_3w")
                    && cc.hammer().mineSpurStyles().containsKey("asphalt_road_3w")
                    && cc.hammer().mineSpurStyles().containsKey("convoy_highway_5w")
                    && cc.hammer().mineSpurStyles().containsKey("tactical_bridge_3w"),
                    "all 4 named road styles present");
            for (var rs : cc.hammer().mineSpurStyles().values()) {
                check(!rs.surfaceBlock().contains("slab") && !rs.centerBlock().contains("slab")
                        && !rs.edgeBlock().contains("slab") && !rs.subBaseBlock().contains("slab"),
                        "road style '" + rs.id() + "' uses 100% solid full blocks (0 slabs)");
            }
            check(!cc.hammer().mineSpur().edgeBlock().contains("slab"), "legacy mineSpur edgeBlock has zero slabs");

            var bp = BlueprintManifest.reload(realCfg);
            check(bp.ok(), "BlueprintManifest reloads 4 field JSON blueprints: " + bp.errors());
            check(BlueprintManifest.get().jsonBlueprints().containsKey("json/field_foxhole"), "json/field_foxhole loaded");
            check(BlueprintManifest.get().jsonBlueprints().containsKey("json/field_fort_bunker"), "json/field_fort_bunker loaded");
            check(BlueprintManifest.get().jsonBlueprints().containsKey("json/field_mg_pit"), "json/field_mg_pit loaded");
            check(BlueprintManifest.get().jsonBlueprints().containsKey("json/field_artillery_pit"), "json/field_artillery_pit loaded");

            // Malformed construction.json must preserve previous snapshot atomically
            Path badDir = Files.createTempDirectory("starfall_bad_const");
            Files.copy(realCfg.resolve("core.json"), badDir.resolve("core.json"));
            Files.copy(realCfg.resolve("spawns.json"), badDir.resolve("spawns.json"));
            Files.copy(realCfg.resolve("recipe_filters.json"), badDir.resolve("recipe_filters.json"));
            Files.copy(realCfg.resolve("loot.json"), badDir.resolve("loot.json"));
            Files.copy(realCfg.resolve("buildings.json"), badDir.resolve("buildings.json"));
            Files.writeString(badDir.resolve("construction.json"), "{ broken", StandardCharsets.UTF_8);
            var badRes = StarfallConfig.reload(badDir);
            check(!badRes.ok(), "malformed construction.json fails reload");
            check(StarfallConfig.get().construction().corridorHalfWidth() == 180, "atomic rollback keeps construction config");
        } finally {
            StarfallConfig.setForTest(prevCfg);
            BlueprintManifest.setForTest(prevCat);
        }
    }

    private static void testFrontlineCorridorStrictAnchorsAndHeightLock() {
        ConstructionConfig cfg = ConstructionConfig.defaults();
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(
                0, 62, 0, "plains", 62, -50, -50, 50, 50, true, true, 100, 100, List.of()
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_friendly_0", StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1", "",
                1, 1, 320, 62, -10, 0, 320, 62, -10, 345, 75, 15, 320, -10, 345, 15,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "outpost_enemy_0", StructureRegistry.StructureKind.OUTPOST_ENEMY, "outposts/enemy_watchtower_t1", "",
                1, 1, -400, 62, -400, 0, -400, 62, -400, -380, 78, -380, -400, -400, -380, -380,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 1, List.of(), 0
        ));
        // Friendly highway connecting HQ (x=50,z=0) to outpost_friendly_0 (x=320,z=0)
        reg.register(new StructureRegistry.StructureEntry(
                "road_t1_0_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, 50, 61, -4, 0, 50, 61, -4, 200, 68, 4, 50, -4, 200, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                50, 50, true, 1, List.of(new int[]{50, 62, 0, 0}, new int[]{200, 62, 0, 0}), 9
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_t1_0_seg1", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, 200, 61, -4, 0, 200, 61, -4, 320, 68, 4, 200, -4, 320, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                50, 50, true, 1, List.of(new int[]{200, 62, 0, 0}, new int[]{320, 62, 0, 0}), 9
        ));
        // Enemy-bound road (materialized stub _seg0 near HQ + planned _seg1 touching outpost_enemy_0) MUST NOT grant corridor
        reg.register(new StructureRegistry.StructureEntry(
                "road_t1_9_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, -400, 61, -400, 0, -400, 61, -400, -40, 68, -40, -400, -400, -40, -40,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                50, 50, true, 1, List.of(new int[]{-40, 62, -40, 0}, new int[]{-120, 62, -120, 0}), 9
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_t1_9_seg1", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, -400, 61, -400, 0, -400, 61, -400, -120, 68, -120, -400, -400, -120, -120,
                StructureRegistry.BuildState.PLANNED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                0, 50, false, 1, List.of(new int[]{-120, 62, -120, 0}, new int[]{-390, 62, -390, 0}), 9
        ));
        // Single-end 48m stub pointing away from outpost_friendly_0 (to empty Z=+48, not touching any other anchor) MUST NOT grant corridor
        reg.register(new StructureRegistry.StructureEntry(
                "road_stub_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, 320, 61, 15, 0, 320, 61, 15, 325, 68, 63, 320, 15, 325, 63,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(new int[]{322, 62, 16, 0}, new int[]{322, 62, 64, 0}), 9
        ));
        // HQ sub-box + <=56m dead-end stub protruding from HQ_GATE MUST NOT grant corridor (R6 fix: same "HQ" group)
        reg.register(new StructureRegistry.StructureEntry(
                "hq_gate_south", StructureRegistry.StructureKind.HQ_GATE, "gate/gate_south_t1", "",
                1, 1, -10, 61, 48, 0, -10, 61, 48, 10, 72, 60, -10, 48, 10, 60,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "road_hq_stub_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, -4, 61, 50, 0, -4, 61, 50, 4, 68, 102, -4, 50, 4, 102,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(new int[]{0, 62, 50, 0}, new int[]{0, 62, 100, 0}), 9
        ));
        // SEA_HARBOR must be inside friendly base bounds (exempt from seaLevel 63 + 4 = 67 height lock)
        reg.register(new StructureRegistry.StructureEntry(
                "sea_harbor_east", StructureRegistry.StructureKind.SEA_HARBOR, "parts/hq_sea_carrier", "",
                1, 1, 70, 60, -20, 0, 70, 60, -20, 100, 76, 20, 70, -20, 100, 20,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(), 0
        ));

        var evHq = FrontlineCorridorLogic.evaluate(reg, new SiteAnchor(0, 62, 0), 10.0, 10.0, cfg);
        check(evHq.insideCorridor() && evHq.insideFriendlyBaseBounds(), "HQ interior inside corridor and base bounds");

        var evHighway = FrontlineCorridorLogic.evaluate(reg, null, 210.0, 150.0, cfg);
        check(evHighway.insideCorridor() && !evHighway.insideFriendlyBaseBounds(), "150m off friendly highway is inside 180m corridor");

        var evOutsideHighway = FrontlineCorridorLogic.evaluate(reg, null, 210.0, 210.0, cfg);
        check(!evOutsideHighway.insideCorridor(), "210m off friendly highway is outside 180m corridor");

        var evNearEnemy = FrontlineCorridorLogic.evaluate(reg, null, -350.0, -350.0, cfg);
        check(!evNearEnemy.insideCorridor(), "enemy outpost & enemy road do NOT create friendly 180m corridor");

        var evSingleStub = FrontlineCorridorLogic.evaluate(reg, null, 322.0, 240.0, cfg);
        check(!evSingleStub.insideCorridor(), "single-anchor 48m dead-end road stub does NOT extend 180m corridor");

        var evHqStub = FrontlineCorridorLogic.evaluate(reg, null, 0.0, 270.0, cfg);
        check(!evHqStub.insideCorridor(), "<=56m dead-end road stub anchored to HQ_GATE does NOT extend 180m corridor");

        var evSeaHarbor = FrontlineCorridorLogic.evaluate(reg, null, 85.0, 0.0, cfg);
        check(evSeaHarbor.insideFriendlyBaseBounds(), "SEA_HARBOR deck is inside friendly base bounds");
        check(FrontlineCorridorLogic.checkOutdoorHeight(evSeaHarbor.insideFriendlyBaseBounds(), 67, 63, false, cfg).allowed(),
                "SEA_HARBOR deck y=67 allowed above seaLevel=63");

        // Player mine spur road extends corridor dynamically
        reg.register(new StructureRegistry.StructureEntry(
                "spur_1", StructureRegistry.StructureKind.MINE_SPUR_ROAD, "road/mine_spur", "",
                1, 1, 345, 61, 0, 0, 345, 61, -2, 460, 66, 2, 345, -2, 460, 2,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(new int[]{345, 62, 0, 0}, new int[]{460, 62, 0, 0}), 3
        ));
        var evSpur = FrontlineCorridorLogic.evaluate(reg, null, 600.0, 0.0, cfg);
        check(evSpur.insideCorridor(), "mine spur extends 180m corridor to x=600");

        // Outdoor height lock & exemptions
        check(FrontlineCorridorLogic.checkOutdoorHeight(false, 65, 62, false, cfg).allowed(), "normal block at surf+3 allowed");
        check(!FrontlineCorridorLogic.checkOutdoorHeight(false, 66, 62, false, cfg).allowed(), "normal block at surf+4 blocked");
        check(FrontlineCorridorLogic.checkOutdoorHeight(false, 69, 62, true, cfg).allowed(), "fort_frame at surf+7 allowed");
        check(!FrontlineCorridorLogic.checkOutdoorHeight(false, 70, 62, true, cfg).allowed(), "fort_frame at surf+8 blocked");
        check(FrontlineCorridorLogic.checkOutdoorHeight(true, 95, 62, false, cfg).allowed(), "base interior exempt from outdoor height lock");
        check(FrontlineCorridorLogic.isExemptOutsideCorridor("starfall_bastion:foxhole_crate", cfg), "foxhole_crate exempt outside corridor");
        check(FrontlineCorridorLogic.isExemptOutsideCorridor("starfall_bastion:timed_c4", cfg), "timed_c4 exempt outside corridor");
        check(!FrontlineCorridorLogic.isExemptOutsideCorridor("starfall_bastion:mg_emplacement", cfg), "mg_emplacement requires corridor");
        check(!FrontlineCorridorLogic.isExemptOutsideCorridor("superbwarfare:sandbag", cfg), "superbwarfare:sandbag block NOT exempt outside corridor");
        check(!FrontlineCorridorLogic.isExemptOutsideCorridor("fcp:hesco_sand", cfg), "fcp:hesco_sand block NOT exempt outside corridor");
        check(!FrontlineCorridorLogic.isExemptOutsideCorridor("superbwarfare:tactical_beacon", cfg), "non-starfall beacon substring NOT exempt outside corridor");
        check(FrontlineCorridorLogic.isExemptOutsideCorridor("starfall_bastion:tactical_beacon", cfg), "starfall tactical beacon exempt outside corridor");
        check(!FrontlineCorridorLogic.evaluate(reg, null, 53.0, 0.0, cfg).insideFriendlyBaseBounds(),
                "outside HQ perimeter wall (+3m) is NOT exempt as insideFriendlyBaseBounds");
        check(FrontlineCorridorLogic.isVehicleExemptNamespace("superbwarfare:bmp_2", cfg), "superbwarfare vehicle exempt via vehicle namespace");
        check(!FieldConstructionStore.isFriendlyGhostTrackableKind(StructureRegistry.StructureKind.HQ_PERIMETER),
                "HQ_PERIMETER excluded from ghost tracking (anti-dupe)");
    }

    private static void testLedgerConservationAndNoRefundDupe() {
        ConstructionConfig cfg = ConstructionConfig.defaults();
        LedgerState ledger = new LedgerState();
        UUID p1 = UUID.randomUUID();
        ledger.ensurePlayerInitialized(p1, 100L);
        ledger.grantCredits(p1, 50L);
        // Deposit 80 to treasury -> personal=70, treasury=80 (total=150)
        check(ledger.depositToTreasury(p1, 80L), "deposit 80");
        // Spend 100 -> takes 70 from personal + 30 from treasury -> personal=0, treasury=50
        check(ConstructionLedgerLogic.executeCreditSplit(ledger, p1, 100L), "split deducts personal first then treasury");
        check(ledger.getCredits(p1) == 0L && ledger.getTeamTreasuryCredits() == 50L, "exact post-split balances");
        // Attempting to spend 60 when only 50 remains must fail atomically without mutating balances
        check(!ConstructionLedgerLogic.executeCreditSplit(ledger, p1, 60L), "insufficient combined funds fails cleanly");
        check(ledger.getCredits(p1) == 0L && ledger.getTeamTreasuryCredits() == 50L, "failed split keeps balances untouched");

        // Refund conservation: grace period 100%, post-grace/damaged strictly <= paid
        var paid = new ConstructionLedgerLogic.PaidCost(120L, 4, 0L, "");
        var fullRef = ConstructionLedgerLogic.computeSalvageRefund(paid, true, 1.0, 20L, cfg);
        check(fullRef.credits() == 120L && fullRef.alloy() == 4 && fullRef.fullGrace(), "grace refund 100%");

        var incompleteIntactRef = ConstructionLedgerLogic.computeSalvageRefund(paid, false, 1.0, 500L, cfg);
        check(incompleteIntactRef.credits() == 120L && incompleteIntactRef.alloy() == 4 && incompleteIntactRef.fullGrace(),
                "intact incomplete progressive site refunds 100% paid");
        var incompleteDmgRef = ConstructionLedgerLogic.computeSalvageRefund(paid, false, 0.25, 0L, cfg);
        check(incompleteDmgRef.credits() < 120L && !incompleteDmgRef.fullGrace(),
                "mined/damaged incomplete progressive site does NOT refund 100% (anti-dupe)");

        var postRef = ConstructionLedgerLogic.computeSalvageRefund(paid, true, 1.0, 120L, cfg);
        check(postRef.credits() == 90L && postRef.alloy() == 3 && !postRef.fullGrace(), "post-grace refunds 75%");

        var dmgCratePaid = new ConstructionLedgerLogic.PaidCost(0L, 0, 0L, "starfall_bastion:mg_emplacement");
        var dmgCrateRef = ConstructionLedgerLogic.computeSalvageRefund(dmgCratePaid, true, 0.5, 120L, cfg);
        check(dmgCrateRef.crateItemId().isEmpty(), "heavily damaged crate does not dupe intact crate");

        // Treasury-split anti-laundering: treasury portion returns to treasuryCredits separately from personal credits
        var treasPaid = new ConstructionLedgerLogic.PaidCost(100L, 0, 0L, "", 40L);
        var treasRef = ConstructionLedgerLogic.computeSalvageRefund(treasPaid, true, 1.0, 10L, cfg);
        check(treasRef.credits() == 60L && treasRef.treasuryCredits() == 40L, "grace refund preserves personal/treasury split");
        var treasPost = ConstructionLedgerLogic.computeSalvageRefund(treasPaid, true, 1.0, 120L, cfg);
        check(treasPost.credits() == 45L && treasPost.treasuryCredits() == 30L, "post-grace refund returns 75% to treasury without personal laundering");
    }

    private static void testFieldConstructionStoreSerialization() {
        FieldConstructionStore store = new FieldConstructionStore();
        String sid = store.allocateStructureId("fort");
        store.putSite(new FieldConstructionStore.FieldSiteRecord(
                sid, "PLAYER_FORTIFICATION", "json/field_fort_bunker", "fort_frame",
                UUID.randomUUID().toString(), 2, 1200L, 30L, 2, 0L, "starfall_bastion:fort_frame", 12L,
                90, "", "", 0, 0, 0, false,
                List.of(new FieldConstructionStore.SavedBlock(10, 62, 10, "oritech:iron_plating_block")),
                List.of(new FieldConstructionStore.SavedBlock(10, 62, 10, "minecraft:grass_block")),
                List.of(new int[]{10, 62, 10, 0}, new int[]{30, 62, 10, 0}), 3, true
        ));
        store.recordDamagedGhost(10, 62, 10, sid, "oritech:iron_plating_block", 2);
        UUID hmUuid = UUID.randomUUID();
        var hm = store.getOrCreateHammerState(hmUuid);
        var sh = store.getOrCreateShovelState(hmUuid);
        sh.mode = 1;
        sh.width = 2;
        sh.depth = 3;
        sh.nodes.add(new int[]{10, 62, 10});
        sh.nodes.add(new int[]{16, 62, 10});
        store.putActiveTrench(new FieldConstructionStore.ActiveTrenchJob(
                "tr_1", hmUuid.toString(), 10, 60, 10, 16, 62, 11, 20,
                List.of(new int[]{12, 62, 10}, new int[]{12, 61, 10}),
                List.of(new int[]{12, 63, 10})
        ));
        hm.mode = FieldConstructionStore.HammerMode.LINE_WALL;
        hm.wallStyleId = "steel_bastion_wall";
        hm.roadStyleId = "tactical_bridge_3w";
        hm.heightMode = 1;
        hm.airDistance = 16;
        hm.hasStartPos = true;
        hm.startX = 12; hm.startY = 70; hm.startZ = -8;
        hm.hasEndPos = true;
        hm.endX = 24; hm.endY = 70; hm.endZ = -8;

        byte[] gz = store.toCompressedBytes();
        FieldConstructionStore restored = new FieldConstructionStore();
        restored.loadCompressedBytes(gz);
        var hmBack = restored.getOrCreateHammerState(hmUuid);
        var shBack = restored.getOrCreateShovelState(hmUuid);
        check(shBack.mode == 1 && shBack.width == 2 && shBack.depth == 3 && shBack.nodes.size() == 2,
                "ShovelPlayerState multi-node settings survive GZIP");
        check(restored.findActiveTrenchForOwner(hmUuid) != null
                && restored.findActiveTrenchForOwner(hmUuid).remainingBlocks.size() == 2
                && restored.findActiveTrenchForOwner(hmUuid).markerBlocks.size() == 1
                && restored.findActiveTrenchByMarker(12, 63, 10) != null,
                "ActiveTrenchJob and markerBlocks survive GZIP");
        restored.putActiveTrench(new FieldConstructionStore.ActiveTrenchJob(
                "tr_2_near", hmUuid.toString(), 80, 60, 80, 85, 62, 85, 10,
                List.of(new int[]{82, 62, 82})
        ));
        var nearestJob = restored.findNearestActiveTrenchForOwner(hmUuid, 82.0, 62.0, 82.0);
        check(nearestJob != null && "tr_2_near".equals(nearestJob.id),
                "findNearestActiveTrenchForOwner selects closest incomplete trench over older distant job");
        check("steel_bastion_wall".equals(hmBack.wallStyleId)
                && "tactical_bridge_3w".equals(hmBack.roadStyleId)
                && hmBack.heightMode == 1
                && hmBack.airDistance == 16
                && hmBack.hasStartPos && hmBack.startX == 12 && hmBack.startY == 70 && hmBack.startZ == -8
                && hmBack.hasEndPos && hmBack.endX == 24 && hmBack.endY == 70 && hmBack.endZ == -8,
                "HammerPlayerState roadStyle/heightMode/airDistance/A->B anchors survive GZIP");
        check(restored.getSite(sid) != null && restored.getSite(sid).paidAlloy() == 2
                && restored.getSite(sid).suppressInitialAmmo(), "FieldSiteRecord and suppressInitialAmmo survive GZIP round-trip");
        check(restored.getSite(sid).paidTreasuryCredits() == 12L && restored.getSite(sid).roadWidth() == 3
                && restored.getSite(sid).roadCenterline().size() == 2, "paidTreasuryCredits & roadCenterline survive GZIP");
        check(restored.getSite(sid).originalTerrainBlocks().size() == 1, "originalTerrainBlocks preserved");
        check(restored.ghostCount() == 1 && restored.getGhostAt(10, 62, 10) != null, "DamagedGhostRecord survives GZIP round-trip");
        check(restored.findGhostsNear(12, 62, 12, 6, 8).size() == 1, "findGhostsNear locates ghost");

        // Exact diagonal footprint checks: diagonal MINE_SPUR_ROAD & LINE_WALL exclude empty AABB corners
        var diagSpurEntry = new StructureRegistry.StructureEntry(
                "spur_diag", StructureRegistry.StructureKind.MINE_SPUR_ROAD, "road/mine_spur", "",
                1, 1, 0, 60, 0, 0, 0, 60, 0, 20, 65, 20, 0, 0, 20, 20,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                20, 20, true, 1, List.of(new int[]{0, 62, 0, 0}, new int[]{10, 62, 10, 0}, new int[]{20, 62, 20, 0}), 3
        );
        check(FieldConstructionStore.doesSiteFootprintContain(diagSpurEntry, null, 10, 62, 10),
                "diagonal spur centerline matches midpoint");
        check(!FieldConstructionStore.doesSiteFootprintContain(diagSpurEntry, null, 19, 62, 1),
                "diagonal spur excludes untouched AABB triangle corner");

        var diagWallEntry = new StructureRegistry.StructureEntry(
                "wall_diag", StructureRegistry.StructureKind.PLAYER_FORTIFICATION, "wall/sandbag_wall", "",
                1, 1, 0, 62, 0, 0, 0, 62, 0, 10, 63, 10, 0, 0, 10, 10,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                10, 10, true, 1, List.of(), 0
        );
        var diagWallSite = new FieldConstructionStore.FieldSiteRecord(
                "wall_diag", "PLAYER_FORTIFICATION", "wall/sandbag_wall", "", "", 1, 1L, 10L, 0, 0L, "",
                0, "", "", 0, 0, 0, false,
                List.of(new FieldConstructionStore.SavedBlock(5, 62, 5, "fcp:hesco_sand")),
                List.of()
        );
        check(FieldConstructionStore.doesSiteFootprintContain(diagWallEntry, diagWallSite, 5, 62, 5),
                "diagonal wall plannedBlock matches");
        check(!FieldConstructionStore.doesSiteFootprintContain(diagWallEntry, diagWallSite, 9, 62, 1),
                "diagonal wall excludes untouched AABB triangle corner");

        // R7 LOW-2 guard: diagonal ROAD_SEGMENT excludes empty AABB corners while preserving roadbed + piers + overhead lamps
        var diagRoadEntry = new StructureRegistry.StructureEntry(
                "road_t1_diag_seg0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/tier_1", "",
                1, 1, 0, 50, 0, 0, 0, 50, 0, 40, 72, 40, 0, 0, 40, 40,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                50, 50, true, 1, List.of(new int[]{0, 62, 0, 0}, new int[]{40, 62, 40, 0}), 9
        );
        check(FieldConstructionStore.doesSiteFootprintContain(diagRoadEntry, null, 20, 62, 20),
                "diagonal ROAD_SEGMENT centerline matches midpoint");
        check(FieldConstructionStore.doesSiteFootprintContain(diagRoadEntry, null, 20, 52, 20),
                "diagonal ROAD_SEGMENT bridge pier beneath roadbed remains protected");
        check(!FieldConstructionStore.doesSiteFootprintContain(diagRoadEntry, null, 38, 62, 2),
                "diagonal ROAD_SEGMENT excludes untouched AABB triangle corner");
    }

    private static void testSapperProtectionAndBedrockFloor() {
        StructureRegistry reg = new StructureRegistry();
        reg.register(new StructureRegistry.StructureEntry(
                "slot:command_hub", StructureRegistry.StructureKind.HQ_SLOT, "base/command_hub_t0", "command_hub",
                0, 0, 0, 60, 0, 0, -10, 58, -10, 10, 75, 10, -10, -10, 10, 10,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 1, List.of(), 0
        ));

        reg.register(new StructureRegistry.StructureEntry(
                "hq_perimeter", StructureRegistry.StructureKind.HQ_PERIMETER, "procedural/hq_perimeter", "",
                1, 1, -50, 50, -50, 0, -50, 50, -50, 50, 80, 50, -50, -50, 50, 50,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "hq_gate_n", StructureRegistry.StructureKind.HQ_GATE, "gate/gate_north_t1", "",
                1, 1, -8, 60, -52, 0, -8, 60, -52, 8, 72, -46, -8, -52, 8, -46,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 1, List.of(), 0
        ));

        check(!SapperProtectionRules.canBreakAtY(48, 50), "y=48 bedrock break blocked");
        check(!SapperProtectionRules.canBreakAtY(49, 50), "y=49 thin crust break blocked");
        check(SapperProtectionRules.canBreakAtY(50, 50), "y=50 allowed");
        check(!SapperProtectionRules.canSapperDigAt(58, 62, false, 50, 3, "minecraft:dirt", reg, 100, 100),
                "sapper trench blocked below surf-3 (62-3=59)");
        check(SapperProtectionRules.canSapperDigAt(59, 62, false, 50, 3, "minecraft:dirt", reg, 100, 100),
                "sapper trench allowed at surf-3");
        check(!SapperProtectionRules.canSapperDigAt(62, 62, true, 50, 3, "minecraft:dirt", reg, 0, 0),
                "sapper trench blocked inside HQ_SLOT");
        check(!SapperProtectionRules.isInsideProtectedSystemFacility(reg, 25, 62, 25),
                "HQ_PERIMETER open courtyard is NOT coarse-blocked by isInsideProtectedSystemFacility");
        check(SapperProtectionRules.isInsideProtectedSystemFacility(reg, 0, 62, -49),
                "HQ_GATE remains protected by isInsideProtectedSystemFacility");
        check(SapperProtectionRules.canCraterFillAt(62, 62, 50, reg, 100, 100), "crater fill at surrounding surface allowed");
        check(!SapperProtectionRules.canCraterFillAt(63, 62, 50, reg, 100, 100), "crater fill above surface blocked (anti-skybridge)");
        check(!SapperProtectionRules.isAxeClearableBlock("minecraft:grass_block"), "sapper axe never deletes grass_block terrain");
        check(!SapperProtectionRules.isAxeClearableBlock("mcwfences:panelled_metal_fence"), "sapper axe never deletes metal guardrails");
        check(SapperProtectionRules.isAxeClearableBlock("superbwarfare:barbed_wire"), "sapper axe clears barbed_wire");
        check(SapperProtectionRules.isAxeClearableBlock("minecraft:oak_log"), "sapper axe clears oak_log");
        check(SapperProtectionRules.isAxeClearableBlock("minecraft:dandelion") || SapperProtectionRules.isAxeClearableBlock("minecraft:poppy") || SapperProtectionRules.isAxeClearableBlock("minecraft:cornflower"),
                "sapper axe flower coverage");
    }

    private static void testTrenchGeometryAndHostileSuppression() {
        List<int[]> nodes = List.of(new int[]{0, 64, 0}, new int[]{6, 64, 0}, new int[]{6, 64, 4});
        var flat = TrenchGeometryLogic.computePolylineTrench(nodes, 3, 2, false, 50, 0.0f);
        check(!flat.isEmpty(), "polyline trench produces voxels");
        // Verify top-to-bottom Y order for progressive top-down digging
        for (int i = 1; i < flat.size(); i++) {
            check(flat.get(i - 1).y() >= flat.get(i).y(), "trench voxels sorted top-to-bottom");
        }
        // Verify stepped mode ramps depth at start (layer depth 1 -> only y=64 at origin)
        var stepped = TrenchGeometryLogic.computePolylineTrench(nodes, 1, 3, true, 50, 0.0f);
        boolean hasOriginTop = stepped.stream().anyMatch(v -> v.x() == 0 && v.y() == 64 && v.z() == 0);
        boolean hasOriginDeep = stepped.stream().anyMatch(v -> v.x() == 0 && v.y() == 62 && v.z() == 0);
        boolean hasMidDeep = stepped.stream().anyMatch(v -> v.x() == 4 && v.y() == 62 && v.z() == 0);
        check(hasOriginTop && !hasOriginDeep && hasMidDeep, "stepped trench ramps down smoothly at midpoint");
        // Verify y >= 50 bedrock floor redline
        var clamped = TrenchGeometryLogic.computePolylineTrench(List.of(new int[]{0, 50, 0}), 3, 3, false, 50, 0.0f);
        check(clamped.stream().allMatch(v -> v.y() >= 50), "polyline trench enforces y>=50 redline");

        // Hostile suppression rule check (suppressHostileMonsters=true blocks even SPAWN_EGG zombie while keeping villager & FCP exempt)
        var baseSpawns = StarfallConfig.defaults().spawns();
        var peacefulSpawns = new StarfallConfig.SpawnRules(
                baseSpawns.suppressVanillaPassiveAnimals(), true,
                baseSpawns.blockedCategories(), baseSpawns.blockedEntityTypes(),
                baseSpawns.exemptEntityTypes(), baseSpawns.exemptNamespaces(), baseSpawns.allowedSpawnTypes()
        );
        check(RulePredicates.shouldSuppressSpawn("minecraft:zombie", "MONSTER", "NATURAL", true, false, peacefulSpawns),
                "suppressHostileMonsters blocks NATURAL zombie even during ACTIVE");
        check(RulePredicates.shouldSuppressSpawn("minecraft:zombie", "MONSTER", "SPAWN_EGG", true, false, peacefulSpawns),
                "suppressHostileMonsters blocks SPAWN_EGG zombie during global shutdown");
        check(!RulePredicates.shouldSuppressSpawn("minecraft:villager", "MISC", "NATURAL", false, false, peacefulSpawns),
                "villager stays exempt under suppressHostileMonsters");
        check(!RulePredicates.shouldSuppressSpawn("fcp:empl_m2", "MISC", "COMMAND", true, true, peacefulSpawns),
                "fcp namespace stays exempt under suppressHostileMonsters");

        // Verify updated crate config defaults (raised M2 mount + initial artillery 4 HE shells)
        ConstructionConfig def = ConstructionConfig.defaults();
        check(Math.abs(def.findCrate("mg_emplacement").entityOffsetY() - 2.05) < 0.01, "mg_emplacement entityOffsetY == 2.05");
        check(def.findCrate("field_artillery").initialAmmoCount() == 4
                && "superbwarfare:large_shell_he".equals(def.findCrate("field_artillery").initialAmmoItem()),
                "field_artillery grants 4 initial HE shells");
    }

    private static void testComputeRoadColumnsPreservesSlopes() {
        List<int[]> uphill = List.of(
                new int[]{10, 64, 20, 0},
                new int[]{11, 64, 20, 0},
                new int[]{12, 65, 20, 0},
                new int[]{13, 65, 20, 0},
                new int[]{14, 65, 20, 0},
                new int[]{15, 66, 20, 0},
                new int[]{16, 66, 20, 0},
                new int[]{17, 67, 20, 0},
                new int[]{18, 67, 20, 0}
        );
        List<FrontlineCorridorLogic.RoadColumn> upCols = FrontlineCorridorLogic.computeRoadColumns(uphill, 1, 10, 20, 18, 20);
        check(!upCols.isEmpty(), "uphill computeRoadColumns non-empty");
        java.util.Set<Long> seenXZ = new java.util.HashSet<>();
        java.util.Set<Integer> upYs = new java.util.HashSet<>();
        for (FrontlineCorridorLogic.RoadColumn col : upCols) {
            long xzKey = (((long) col.x()) << 32) ^ (col.z() & 0xFFFFFFFFL);
            check(seenXZ.add(xzKey), "unique (x,z) column for slope road");
            upYs.add(col.deckY());
            check(FrontlineCorridorLogic.resolveRoadColumnDeckY(uphill, col.x(), col.z()) == col.deckY(),
                    "resolveRoadColumnDeckY matches computeRoadColumns deckY");
        }
        check(upYs.size() == 4 && upYs.contains(64) && upYs.contains(65) && upYs.contains(66) && upYs.contains(67),
                "uphill slope preserves all 4 distinct Y elevations (64..67)");

        List<int[]> downhill = List.of(
                new int[]{10, 67, 40, 0},
                new int[]{11, 67, 40, 0},
                new int[]{12, 66, 40, 0},
                new int[]{13, 66, 40, 0},
                new int[]{14, 65, 40, 0},
                new int[]{15, 65, 40, 0},
                new int[]{16, 64, 40, 0},
                new int[]{17, 64, 40, 0}
        );
        List<FrontlineCorridorLogic.RoadColumn> downCols = FrontlineCorridorLogic.computeRoadColumns(downhill, 1, 10, 40, 17, 40);
        java.util.Set<Integer> downYs = new java.util.HashSet<>();
        for (FrontlineCorridorLogic.RoadColumn col : downCols) {
            downYs.add(col.deckY());
        }
        check(downYs.size() == 4 && downYs.contains(64) && downYs.contains(65) && downYs.contains(66) && downYs.contains(67),
                "downhill slope preserves all 4 distinct Y elevations (67..64)");
    }

    private static void testDawnDiffV3ProgressiveAndEmplacementRoundTrip() throws Exception {
        Path tmp = Files.createTempDirectory("starfall_dawn_v3");
        var file = new DawnDiffCodec.DawnStructureDiffFile(
                2,
                List.of(new DawnDiffCodec.SlotDawnState(
                        "fort_1", "json/field_fort_bunker", 1,
                        10, 62, 10, 10, 62, 10, 16, 65, 16, 120, false,
                        1, "UNDER_CONSTRUCTION", "PROGRESSIVE_SITE", 48
                )),
                List.of(new DawnDiffCodec.BlockDiffEntry(10, 62, 10, "minecraft:polished_deepslate")),
                List.of(new DawnDiffCodec.EmplacementDawnSnapshot(
                        "empl_1", "fcp:empl_m2", 25.5, 63.0, 25.5, 180.0f, 38.0f, 40.0f
                ))
        );
        DawnDiffCodec.writeDayFileAndPrune(tmp, file, 3);
        var loaded = DawnDiffCodec.readDayFile(tmp, 2);
        check(loaded != null && loaded.structureStates().size() == 1, "SFD3 loaded");
        var st = loaded.structureStates().get(0);
        check("UNDER_CONSTRUCTION".equals(st.buildStateName()) && "PROGRESSIVE_SITE".equals(st.constructionModeName()) && st.placedBlocks() == 48,
                "SFD3 preserves progressive state & placedBlocks");
        check(loaded.emplacements().size() == 1 && "fcp:empl_m2".equals(loaded.emplacements().get(0).entityType()),
                "SFD3 preserves emplacement entity snapshot");
    }
}
