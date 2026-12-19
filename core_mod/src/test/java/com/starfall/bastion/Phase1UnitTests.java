package com.starfall.bastion;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.CompoundLayoutPlanner;
import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.RoadNetworkPlanner;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.building.TerrainGrid;
import com.starfall.bastion.building.TerrainSiteScanner;
import com.starfall.bastion.building.WorldLayoutPlanner;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.state.TerrainMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class Phase1UnitTests {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        if (args != null && args.length >= 2 && "--dump-overview".equals(args[0])) {
            dumpOverviewJson(Path.of(args[1]));
            return;
        }
        testConfigAndBlueprintManifestReload();
        testTerrainSiteScannerAcrossModesAndSeeds();
        testCompoundLayout8StepsFloodFillAndCrustSafety();
        testRoadNetworkAndWorldLayoutPlanner();
        testStructureRegistryProgressiveAndCompression();
        testDawnDiffCodecRoundTripAndPrune();
        testHqRoadSmoothnessOuterReliefAndBridgeInvariants();
        System.out.println("[UNIT_PASS] All " + passed + " Phase 1 pure-Java unit checks passed.");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Phase 1 unit assertion failed: " + msg);
        }
        passed++;
    }

    private static void testConfigAndBlueprintManifestReload() throws Exception {
        Path realStarfallCfg = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        if (!Files.isDirectory(realStarfallCfg)) {
            realStarfallCfg = Path.of("01_blueprint/manual_overrides/config/starfall");
        }
        check(Files.isDirectory(realStarfallCfg), "real config/starfall dir exists");

        StarfallConfig.Snapshot prevCfg = StarfallConfig.get();
        BlueprintManifest.Catalog prevCat = BlueprintManifest.get();
        try {
            var res = BlueprintManifest.reload(realStarfallCfg);
            check(res.ok(), "real blueprints manifest.json reloads cleanly: " + res.errors());
            check(res.templateCount() >= 133, "expected >=133 templates, got " + res.templateCount());
            check(res.jsonCount() >= 2, "expected >=2 json blueprints, got " + res.jsonCount());
            check(BlueprintManifest.get().innerSlots().size() == 7, "7 inner slots");
            check(BlueprintManifest.get().outerSlots().size() == 8, "8 outer slots");
            check(BlueprintManifest.get().jsonBlueprints().containsKey("json/sea_pier_dock"), "sea_pier_dock json loaded");
            var mineTpl = BlueprintManifest.get().templates().get("archetypes/open_pit_gantry_mine");
            var radarTpl = BlueprintManifest.get().templates().get("archetypes/subterranean_radar_lab_poi");
            check(mineTpl != null && mineTpl.groundY() == 6, "open_pit_gantry_mine groundY==6");
            check(radarTpl != null && radarTpl.groundY() == 11, "subterranean_radar_lab_poi groundY==11");

            // Atomic preservation on malformed manifest
            Path tmpDir = Files.createTempDirectory("starfall_bp_bad");
            Files.createDirectories(tmpDir.resolve("blueprints"));
            Files.writeString(tmpDir.resolve("blueprints/manifest.json"), "{ invalid json", StandardCharsets.UTF_8);
            var badRes = BlueprintManifest.reload(tmpDir);
            check(!badRes.ok(), "malformed manifest fails");
            check(BlueprintManifest.get().templates().size() >= 133, "atomic preservation keeps previous catalog");

            BuildingConfig realCfg = BuildingConfig.loadOrCreate(realStarfallCfg.resolve("buildings.json"));
            check(realCfg.worldStructures().friendlyOutpostCount() == 3,
                    "real buildings.json friendlyOutpostCount==3, got " + realCfg.worldStructures().friendlyOutpostCount());
            check(realCfg.worldStructures().enemyOutpostCount() == 12,
                    "real buildings.json enemyOutpostCount==12, got " + realCfg.worldStructures().enemyOutpostCount());
            check(realCfg.worldStructures().poiCount() == 4,
                    "real buildings.json poiCount==4, got " + realCfg.worldStructures().poiCount());

            // Thin-crust clamp test on BuildingConfig
            Path tmpCfg = Files.createTempDirectory("starfall_bcfg_clamp");
            Files.writeString(tmpCfg.resolve("buildings.json"), "{\"minWritableY\": 10, \"minCutY\": 12}", StandardCharsets.UTF_8);
            BuildingConfig clamped = BuildingConfig.loadOrCreate(tmpCfg.resolve("buildings.json"));
            check(clamped.minWritableY() >= 49 && clamped.minCutY() >= 50, "BuildingConfig clamps minWritableY>=49 and minCutY>=50");
        } finally {
            StarfallConfig.setForTest(prevCfg);
            BlueprintManifest.setForTest(prevCat);
        }
    }

    private static TerrainGrid syntheticGrid(TerrainMode profile) {
        return (x, z) -> {
            if (profile == TerrainMode.SEA) {
                // Ocean around origin out to 240m, dry mainland beyond 240m
                double d = Math.hypot(x, z);
                if (d < 240.0) {
                    return new TerrainGrid.ColumnSample(62, true, 52);
                }
                int hill = 64 + (int) Math.round(Math.sin(x * 0.02) * 3.0 + Math.cos(z * 0.02) * 3.0);
                return new TerrainGrid.ColumnSample(Math.max(64, hill), false, Math.max(54, hill - 4));
            }
            if (profile == TerrainMode.MOUNTAIN) {
                // High plateau near (120, -80), rolling highland elsewhere
                double d = Math.hypot(x - 120, z + 80);
                int y = d < 180 ? 74 + (int) Math.round(Math.sin(x * 0.05) * 2.0) : 64 + (int) Math.round(Math.sin(x * 0.03) * 6.0);
                return new TerrainGrid.ColumnSample(y, false, 53);
            }
            // Plains with a sharp valley pit at (0,0) -> scanner should avoid valley on reroll or pick gentle shelf
            int gentle = 60 + (int) Math.round(Math.sin(x * 0.015) * 2.0 + Math.cos(z * 0.015) * 2.0);
            // Include isolated 2-block depression pits inside plains to verify Step 8 micro-fill
            if (Math.floorMod(x, 23) == 0 && Math.floorMod(z, 23) == 0) {
                return new TerrainGrid.ColumnSample(gentle - 3, false, 53);
            }
            return new TerrainGrid.ColumnSample(gentle, false, 53);
        };
    }

    private static void testTerrainSiteScannerAcrossModesAndSeeds() {
        BuildingConfig cfg = BuildingConfig.defaults();
        long[] seeds = {20260101L, 42L, 99999L};
        for (long seed : seeds) {
            for (TerrainMode mode : TerrainMode.values()) {
                TerrainGrid grid = syntheticGrid(mode);
                var cand = TerrainSiteScanner.findBestSite(seed, 0, mode, 2200, 3000, cfg, grid);
                double dist = Math.hypot(cand.citadel().x() - cand.hq().x(), cand.citadel().z() - cand.hq().z());
                check(dist >= 2200.0 && dist <= 3000.0, "citadel dist in [2200..3000] for " + mode + " seed=" + seed);
                check(!grid.sample(cand.citadel().x(), cand.citadel().z()).isWater(), "citadel placed on dry land");
                if (mode == TerrainMode.SEA) {
                    check(cand.hq().y() >= cfg.seaDeckY(), "sea HQ y >= seaDeckY");
                    check(cand.waterRatio() >= 0.5, "sea scanner finds ocean water");
                }
            }
        }
    }

    private static void testCompoundLayout8StepsFloodFillAndCrustSafety() throws Exception {
        Path realStarfallCfg = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        if (!Files.isDirectory(realStarfallCfg)) {
            realStarfallCfg = Path.of("01_blueprint/manual_overrides/config/starfall");
        }
        BlueprintManifest.Catalog prevCat = BlueprintManifest.get();
        BlueprintManifest.reload(realStarfallCfg);
        try {
            BuildingConfig cfg = BuildingConfig.defaults();
            BlueprintManifest.Catalog cat = BlueprintManifest.get();

            for (TerrainMode mode : TerrainMode.values()) {
                TerrainGrid grid = syntheticGrid(mode);
                var cand = TerrainSiteScanner.findBestSite(20260101L, 0, mode, 2200, 3000, cfg, grid);
                var comp = CompoundLayoutPlanner.plan(cand.hq(), mode, 20260101L, cfg, cat, grid);

                // Step 1: 15 slots (7 inner + 8 outer), 0 T5 bounding-box overlaps (including rotated 90/270 slots)
                check(comp.slots().size() == 15, "15 total slots for " + mode);
                for (int i = 0; i < comp.slots().size(); i++) {
                    var a = comp.slots().get(i);
                    var sd = cat.findSlot(a.slotId());
                    if (sd != null) {
                        int rot = Math.floorMod(a.rotation(), 360);
                        int reqX = (rot == 90 || rot == 270) ? sd.maxFootprintZ() : sd.maxFootprintX();
                        int reqZ = (rot == 90 || rot == 270) ? sd.maxFootprintX() : sd.maxFootprintZ();
                        check((a.maxPadMaxX() - a.maxPadMinX() + 1) >= reqX, "rotated T5 X span >= " + reqX + " for " + a.slotId() + " rot=" + rot);
                        check((a.maxPadMaxZ() - a.maxPadMinZ() + 1) >= reqZ, "rotated T5 Z span >= " + reqZ + " for " + a.slotId() + " rot=" + rot);
                        int baseDir = switch (sd.roadFace() == null ? "south" : sd.roadFace().toLowerCase()) {
                            case "north" -> 0;
                            case "east" -> 1;
                            case "west" -> 3;
                            default -> 2;
                        };
                        int expDir = (baseDir + (rot / 90)) & 3;
                        int expClear = cfg.roads().internalRoadSlotClearance() + cfg.roads().internalMainWidth() / 2 + 2;
                        boolean entryOk = switch (expDir) {
                            case 0 -> a.entryZ() == a.maxPadMinZ() - expClear;
                            case 1 -> a.entryX() == a.maxPadMaxX() + expClear;
                            case 3 -> a.entryX() == a.maxPadMinX() - expClear;
                            default -> a.entryZ() == a.maxPadMaxZ() + expClear;
                        };
                        check(entryOk, "rotated road entry aligns with face " + sd.roadFace() + " + rot=" + rot + " for " + a.slotId());
                    }
                    for (int j = i + 1; j < comp.slots().size(); j++) {
                        var b = comp.slots().get(j);
                        boolean overlap = a.maxPadMinX() <= b.maxPadMaxX() && a.maxPadMaxX() >= b.maxPadMinX()
                                && a.maxPadMinZ() <= b.maxPadMaxZ() && a.maxPadMaxZ() >= b.maxPadMinZ();
                        check(!overlap, "T5 slot pads do not overlap: " + a.slotId() + " vs " + b.slotId());
                        int gapX = Math.max(0, Math.max(a.maxPadMinX() - b.maxPadMaxX(), b.maxPadMinX() - a.maxPadMaxX()) - 1);
                        int gapZ = Math.max(0, Math.max(a.maxPadMinZ() - b.maxPadMaxZ(), b.maxPadMinZ() - a.maxPadMaxZ()) - 1);
                        int edgeGap = Math.max(gapX, gapZ);
                        check(edgeGap >= cfg.hqScatter().slotMargin(),
                                "slot spacing gap >= " + cfg.hqScatter().slotMargin() + " between " + a.slotId() + " & " + b.slotId() + " (got " + edgeGap + ")");
                    }
                    if (a.inner()) {
                        check(a.startTier() == 0, "inner slot starts at T0: " + a.slotId());
                    } else {
                        check(a.startTier() == 1, "outer slot starts at T1: " + a.slotId());
                    }
                }

                // Step 2: 4 gates
                check(comp.gates().size() == 4, "4 gates planned for " + mode);

                // Step 3-5: Bastions + curved wall + flood-fill seal proof
                check(comp.bastions().size() >= 4, "at least 4 corner bastions for " + mode);
                check(comp.sealCheck().sealed(), "2D Flood-Fill proves perimeter wall 100% sealed for " + mode);
                check(comp.sealCheck().reachableSlots() == 0, "0 slots reachable from outside for " + mode);

                // Step 6 & 7: Main artery non-empty, ZERO slot pad eating, and full-width unclipped trunk cross-sections
                check(!comp.mainArteryCells().isEmpty(), "internal main artery generated for " + mode);
                java.util.List<int[]> allInternal = new java.util.ArrayList<>(comp.mainArteryCells().size() + comp.spurCells().size());
                allInternal.addAll(comp.mainArteryCells());
                allInternal.addAll(comp.spurCells());
                java.util.Set<Long> mainCellSet = new java.util.HashSet<>();
                for (int[] mc : comp.mainArteryCells()) {
                    mainCellSet.add((((long) mc[0] & 0xFFFFFFFFL) << 32) | (mc[1] & 0xFFFFFFFFL));
                }
                for (int[] rc : allInternal) {
                    for (var sl : comp.slots()) {
                        boolean insidePad = rc[0] >= sl.maxPadMinX() - 1 && rc[0] <= sl.maxPadMaxX() + 1
                                && rc[1] >= sl.maxPadMinZ() - 1 && rc[1] <= sl.maxPadMaxZ() + 1;
                        check(!insidePad, "internal road must NEVER overlap slot pad " + sl.slotId() + " at (" + rc[0] + "," + rc[1] + ")");
                        boolean nearNonEntry = rc[0] >= sl.maxPadMinX() - 2 && rc[0] <= sl.maxPadMaxX() + 2
                                && rc[1] >= sl.maxPadMinZ() - 2 && rc[1] <= sl.maxPadMaxZ() + 2;
                        if (nearNonEntry) {
                            boolean inApron = Math.hypot(rc[0] - sl.entryX(), rc[1] - sl.entryZ()) <= 12.0;
                            check(inApron, "internal road ate slot margin for " + sl.slotId() + " at (" + rc[0] + "," + rc[1] + ")");
                        }
                    }
                }
                int trunkWideCount = 0;
                int trunkTested = 0;
                for (int[] mc : comp.mainArteryCells()) {
                    boolean nearEndpoint = false;
                    for (var sl : comp.slots()) {
                        if (Math.hypot(mc[0] - sl.entryX(), mc[1] - sl.entryZ()) <= 6.0) { nearEndpoint = true; break; }
                    }
                    for (var gt : comp.gates()) {
                        if (Math.hypot(mc[0] - gt.centerX(), mc[1] - gt.centerZ()) <= 16.0) { nearEndpoint = true; break; }
                    }
                    if (nearEndpoint) continue;
                    trunkTested++;
                    int neigh = 0;
                    for (int dx = -2; dx <= 2; dx++) {
                        for (int dz = -2; dz <= 2; dz++) {
                            if (mainCellSet.contains((((long) (mc[0] + dx) & 0xFFFFFFFFL) << 32) | ((mc[1] + dz) & 0xFFFFFFFFL))) {
                                neigh++;
                            }
                        }
                    }
                    if (neigh >= 15) trunkWideCount++;
                }
                check(trunkTested == 0 || (trunkWideCount / (double) trunkTested) >= 0.90,
                        "HQ main artery stays unclipped full 5w width >=90% (" + trunkWideCount + "/" + trunkTested + ")");

                // Polish checks: ZERO barbed wire, wall crest slabs on stepped walls, ZERO wall intrusion inside bastion octagon, solid foundations
                boolean hasWallSlab = false;
                java.util.Set<Long> solidCells = new java.util.HashSet<>();
                for (var blk : comp.proceduralBlocks()) {
                    check(blk.y() >= 49, "thin-crust guard y>=49 violated at y=" + blk.y());
                    boolean isAir = "minecraft:air".equals(blk.blockSpec());
                    if (isAir) {
                        check(blk.y() >= 50, "cut guard y>=50 violated at y=" + blk.y());
                    } else {
                        solidCells.add((((long) blk.x() & 0x3FFFFFFL) << 38) | (((long) blk.z() & 0x3FFFFFFL) << 12) | (blk.y() & 0xFFFL));
                        for (var bas : comp.bastions()) {
                            int dx = Math.abs(blk.x() - bas.centerX());
                            int dz = Math.abs(blk.z() - bas.centerZ());
                            if (dx <= 4 && dz <= 4 && (dx + dz) <= 6 && blk.y() > bas.baseY()) {
                                check(false, "curtain wall must not intrude inside bastion interior at (" + blk.x() + "," + blk.y() + "," + blk.z() + ")");
                            }
                        }
                    }
                    check(!blk.blockSpec().contains("barbed_wire"), "wall must not contain barbed_wire: " + blk.blockSpec());
                    if ("minecraft:deepslate_tile_slab[type=bottom]".equals(blk.blockSpec())) {
                        hasWallSlab = true;
                    }
                }
                if (mode == TerrainMode.MOUNTAIN) {
                    check(hasWallSlab, "MOUNTAIN perimeter wall uses deepslate_tile_slab[type=bottom] on slope transitions");
                }
                for (var bas : comp.bastions()) {
                    int floorY = Math.max(cfg.minWritableY(), bas.baseY() - 1);
                    long key = (((long) bas.centerX() & 0x3FFFFFFL) << 38) | (((long) bas.centerZ() & 0x3FFFFFFL) << 12) | (floorY & 0xFFFL);
                    check(solidCells.contains(key), "bastion center has solid foundation at floorY=" + floorY + ": " + bas.id());
                }
                for (var gate : comp.gates()) {
                    int floorY = Math.max(cfg.minWritableY(), gate.baseY() - 1);
                    long key = (((long) gate.centerX() & 0x3FFFFFFL) << 38) | (((long) gate.centerZ() & 0x3FFFFFFL) << 12) | (floorY & 0xFFFL);
                    check(solidCells.contains(key), "gate center has solid foundation at floorY=" + floorY + ": " + gate.gateId());
                    // Verify zero-gap gate threshold apron (step=9..14) connects flush to outbound road departX/Z
                    int ux = "east".equals(gate.direction()) ? 1 : ("west".equals(gate.direction()) ? -1 : 0);
                    int uz = "south".equals(gate.direction()) ? 1 : ("north".equals(gate.direction()) ? -1 : 0);
                    for (int step = 9; step <= 14; step++) {
                        int ax = gate.centerX() + ux * step;
                        int az = gate.centerZ() + uz * step;
                        long deckK = (((long) ax & 0x3FFFFFFL) << 38) | (((long) az & 0x3FFFFFFL) << 12) | (floorY & 0xFFFL);
                        check(solidCells.contains(deckK), "gate outbound apron solid at step=" + step + " for " + gate.gateId());
                    }
                }
            }
        } finally {
            BlueprintManifest.setForTest(prevCat);
        }
    }

    private static void testRoadNetworkAndWorldLayoutPlanner() throws Exception {
        Path realBuildings = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall/buildings.json");
        if (!Files.isRegularFile(realBuildings)) {
            realBuildings = Path.of("01_blueprint/manual_overrides/config/starfall/buildings.json");
        }
        BuildingConfig cfg = Files.isRegularFile(realBuildings)
                ? BuildingConfig.loadOrCreate(realBuildings)
                : BuildingConfig.defaults();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();

        // 1. Test SEA mode 3-lane warfront cross-sea bridges + zero harbor gaps
        TerrainGrid seaGrid = syntheticGrid(TerrainMode.SEA);
        var seaCand = TerrainSiteScanner.findBestSite(20260101L, 0, TerrainMode.SEA, 2200, 3000, cfg, seaGrid);
        var seaWorld = WorldLayoutPlanner.planWorld(seaCand.hq(), seaCand.citadel(), TerrainMode.SEA, 20260101L, cfg, cat, seaGrid);

        check(!seaWorld.externalStructures().isEmpty(), "external structures planned");
        check(!seaWorld.roadSegments().isEmpty(), "road segments planned");
        boolean hasImmediateRoad = seaWorld.roadSegments().stream().anyMatch(RoadNetworkPlanner.RoadSegmentSpec::immediateMaterialize);
        boolean hasStreamedRoad = seaWorld.roadSegments().stream().anyMatch(r -> !r.immediateMaterialize());
        check(hasImmediateRoad && hasStreamedRoad, "Plan-All Stream-Build produces both immediate <=150m and streamed >150m road segments");

        boolean hasBridgeGirder = false;
        for (var seg : seaWorld.roadSegments()) {
            check(RoadNetworkPlanner.validateMaxSlope2Per10(seg.centerlineXZ(), cfg.roads().maxSlopeRisePer10Blocks()),
                    "SEA road obeys <=2 rise per 10 blocks: " + seg.id());
            var blocks = RoadNetworkPlanner.rasterizeSegment(seg, cfg, seaGrid);
            for (var b : blocks) {
                check(b.y() >= 49, "road block respects y>=49");
                if ("create:metal_girder".equals(b.blockSpec())) {
                    hasBridgeGirder = true;
                }
            }
        }
        check(hasBridgeGirder, "SEA mode T1 highway builds steel truss bridge girders over water");
        long seaTotalPts = 0;
        long seaJuncPts = 0;
        int seaNonBridgeHigh = 0;
        for (var seg : seaWorld.roadSegments()) {
            for (int[] pt : seg.centerlineXZ()) {
                seaTotalPts++;
                if ((pt[3] & RoadNetworkPlanner.BIT_JUNCTION) != 0) seaJuncPts++;
                if ((pt[3] & RoadNetworkPlanner.BIT_BRIDGE) == 0) {
                    TerrainGrid.ColumnSample c = seaGrid.sample(pt[0], pt[2]);
                    if (c.isWater() || pt[1] - (c.surfaceY() - 1) >= cfg.roads().bridgeValleyThreshold()) {
                        seaNonBridgeHigh++;
                    }
                }
            }
        }
        check(seaNonBridgeHigh == 0, "SEA roads have 0 unbridged water/sky-wall points (got " + seaNonBridgeHigh + ")");
        check(seaTotalPts > 0 && (seaJuncPts / (double) seaTotalPts) < 0.35,
                "SEA roads zero self-crossing BIT_JUNCTION explosion (" + seaJuncPts + "/" + seaTotalPts + ")");
        for (var ext : seaWorld.externalStructures()) {
            if ("SEA_HARBOR".equals(ext.kind())) {
                var gate = seaWorld.hqCompound().gates().stream()
                        .filter(g -> ext.id().endsWith(g.direction()))
                        .findFirst().orElse(null);
                check(gate != null, "SEA_HARBOR matches HQ gate: " + ext.id());
                int gapX = Math.max(0, Math.max(ext.originX() - gate.departX(), gate.departX() - (ext.originX() + ext.sizeX() - 1)));
                int gapZ = Math.max(0, Math.max(ext.originZ() - gate.departZ(), gate.departZ() - (ext.originZ() + ext.sizeZ() - 1)));
                check(gapX <= 1 && gapZ <= 1, "SEA_HARBOR connects flush to gate apron without ocean gap: " + ext.id() + " gap=" + gapX + "," + gapZ);
            }
        }

        // 2. Test MOUNTAIN organic Poisson-Disk warfront (15 outposts + 4 POIs + Citadel), floorY alignment, half-slabs, and slope gate
        TerrainGrid mtnGrid = syntheticGrid(TerrainMode.MOUNTAIN);
        var mtnCand = TerrainSiteScanner.findBestSite(20260101L, 0, TerrainMode.MOUNTAIN, 2200, 3000, cfg, mtnGrid);
        var mtnWorld = WorldLayoutPlanner.planWorld(mtnCand.hq(), mtnCand.citadel(), TerrainMode.MOUNTAIN, 20260101L, cfg, cat, mtnGrid);
        long outpostCount = mtnWorld.externalStructures().stream().filter(e -> e.kind().startsWith("OUTPOST_")).count();
        long poiCount = mtnWorld.externalStructures().stream().filter(e -> "POI".equals(e.kind())).count();
        check(outpostCount >= 14, "organic warfront spawns >=14 strategic outposts, got " + outpostCount);
        check(poiCount == 4, "organic warfront spawns 4 POIs (bridge_checkpoint excluded), got " + poiCount);
        for (var ext : mtnWorld.externalStructures()) {
            if ("POI".equals(ext.kind())) {
                check(!"archetypes/steel_truss_bridge_checkpoint".equals(ext.blueprintId()),
                        "steel_truss_bridge_checkpoint must not appear as independent POI");
            }
        }
        java.util.List<int[]> outpostCenters = new java.util.ArrayList<>();
        for (var ext : mtnWorld.externalStructures()) {
            if (ext.kind().startsWith("OUTPOST_")) {
                outpostCenters.add(new int[]{ext.originX() + ext.sizeX() / 2, ext.originZ() + ext.sizeZ() / 2});
            }
        }
        for (int oi = 0; oi < outpostCenters.size(); oi++) {
            for (int oj = oi + 1; oj < outpostCenters.size(); oj++) {
                double d = Math.hypot(outpostCenters.get(oi)[0] - outpostCenters.get(oj)[0],
                        outpostCenters.get(oi)[1] - outpostCenters.get(oj)[1]);
                check(d >= 165.0, "Poisson-Disk outposts respect min spacing >=165m (got " + (int) d + ")");
            }
        }
        boolean hasMtnRoadSlab = false;
        java.util.Map<String, List<RoadNetworkPlanner.RoadSegmentSpec>> mtnRoutes = new java.util.LinkedHashMap<>();
        for (var seg : mtnWorld.roadSegments()) {
            check(RoadNetworkPlanner.validateMaxSlope2Per10(seg.centerlineXZ(), cfg.roads().maxSlopeRisePer10Blocks()),
                    "MOUNTAIN road obeys <=2 rise per 10 blocks: " + seg.id());
            String prefix = seg.id().replaceFirst("_seg\\d+$", "");
            mtnRoutes.computeIfAbsent(prefix, k -> new java.util.ArrayList<>()).add(seg);
            for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, mtnGrid)) {
                check(b.y() >= 49, "mtn road block respects y>=49");
                if (b.blockSpec().contains("_slab[type=bottom]")) {
                    hasMtnRoadSlab = true;
                }
            }
        }
        check(hasMtnRoadSlab, "MOUNTAIN road rasterizes half-slabs on slope transitions");
        // Verify ZERO >=2-block vertical cliffs at ANY outpost ring-to-road junction in mountain terrain
        int mtnOutpostCliffViolations = 0;
        for (var ext : mtnWorld.externalStructures()) {
            if (!ext.kind().startsWith("OUTPOST_")) continue;
            int ocx = ext.originX() + ext.sizeX() / 2;
            int ocz = ext.originZ() + ext.sizeZ() / 2;
            double ringOuterR = Math.max(ext.sizeX() - 1, ext.sizeZ() - 1) * 0.5 + 7.5;
            for (var seg : mtnWorld.roadSegments()) {
                for (int[] pt : seg.centerlineXZ()) {
                    double d = Math.hypot(pt[0] - ocx, pt[2] - ocz);
                    if (d <= ringOuterR + 1.5 && Math.abs(pt[1] - ext.floorY()) > 1) {
                        mtnOutpostCliffViolations++;
                    }
                }
            }
        }
        check(mtnOutpostCliffViolations == 0,
                "MOUNTAIN outpost ring-to-road junctions have 0 vertical cliff (>=2m) steps (got " + mtnOutpostCliffViolations + ")");
        long mtnTotalPts = 0;
        long mtnJuncPts = 0;
        int mtnNonBridgeHigh = 0;
        for (var seg : mtnWorld.roadSegments()) {
            for (int[] pt : seg.centerlineXZ()) {
                mtnTotalPts++;
                if ((pt[3] & RoadNetworkPlanner.BIT_JUNCTION) != 0) mtnJuncPts++;
                if ((pt[3] & RoadNetworkPlanner.BIT_BRIDGE) == 0) {
                    TerrainGrid.ColumnSample c = mtnGrid.sample(pt[0], pt[2]);
                    if (c.isWater() || pt[1] - (c.surfaceY() - 1) >= cfg.roads().bridgeValleyThreshold()) {
                        mtnNonBridgeHigh++;
                    }
                }
            }
        }
        check(mtnNonBridgeHigh == 0, "MOUNTAIN roads have 0 unbridged water/sky-wall points (got " + mtnNonBridgeHigh + ")");
        check(mtnTotalPts > 0 && (mtnJuncPts / (double) mtnTotalPts) < 0.35,
                "MOUNTAIN roads zero self-crossing BIT_JUNCTION explosion (" + mtnJuncPts + "/" + mtnTotalPts + ")");

        // 2b. Flat ocean bridge height cap, rolling meadow terrain-hugging, & rectangular POI short-axis portal alignment
        TerrainGrid flatOceanGrid = (x, z) -> Math.abs(x) <= 75
                ? new TerrainGrid.ColumnSample(62, true, 50)
                : new TerrainGrid.ColumnSample(66, false, 66);
        var owA = new RoadNetworkPlanner.StationNode("OC_W", -120, 66, 0, -120, 0, true, 2);
        var owB = new RoadNetworkPlanner.StationNode("OC_E", 120, 66, 0, 120, 0, true, 2);
        var oceanSegs = RoadNetworkPlanner.planNetwork(List.of(owA, owB), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, flatOceanGrid);
        int waterPts = 0, waterBrPts = 0, oceanMaxY = 0;
        for (var seg : oceanSegs) {
            for (int[] pt : seg.centerlineXZ()) {
                oceanMaxY = Math.max(oceanMaxY, pt[1]);
                if (flatOceanGrid.sample(pt[0], pt[2]).isWater()) {
                    waterPts++;
                    if ((pt[3] & RoadNetworkPlanner.BIT_BRIDGE) != 0) waterBrPts++;
                }
            }
        }
        check(waterPts > 50 && waterPts == waterBrPts && oceanMaxY <= 70,
                "flat ocean bridge converts 100% water spans to BIT_BRIDGE and caps Y<=70 (maxY=" + oceanMaxY + ", br=" + waterBrPts + "/" + waterPts + ")");

        TerrainGrid rollingGrid = (x, z) -> {
            int y = 66 + (int) Math.round(4.0 * Math.sin(x / 40.0));
            return new TerrainGrid.ColumnSample(y, false, y);
        };
        var rmA = new RoadNetworkPlanner.StationNode("RM_W", -180, rollingGrid.sample(-180, 0).surfaceY() - 1, 0, -180, 0, true, 2);
        var rmB = new RoadNetworkPlanner.StationNode("RM_E", 180, rollingGrid.sample(180, 0).surfaceY() - 1, 0, 180, 0, true, 2);
        var rollSegs = RoadNetworkPlanner.planNetwork(List.of(rmA, rmB), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, rollingGrid);
        int rollTotal = 0, rollHugging = 0, rollBridges = 0;
        for (var seg : rollSegs) {
            for (int[] pt : seg.centerlineXZ()) {
                rollTotal++;
                int surf = rollingGrid.sample(pt[0], pt[2]).surfaceY() - 1;
                if (Math.abs(pt[1] - surf) <= 1) rollHugging++;
                if ((pt[3] & RoadNetworkPlanner.BIT_BRIDGE) != 0) rollBridges++;
            }
        }
        check(rollTotal > 100 && (rollHugging / (double) rollTotal) >= 0.90 && rollBridges == 0,
                "rolling meadow hugs contour within <=1m >=90% without bridges (" + rollHugging + "/" + rollTotal + ", br=" + rollBridges + ")");

        TerrainGrid flatDry = (x, z) -> new TerrainGrid.ColumnSample(67, false, 60);
        var srcNode = new RoadNetworkPlanner.StationNode("SRC", 0, 66, 0, 0, 0, true, 2);
        var rectPoi = new RoadNetworkPlanner.StationNode("RECT_POI", 0, 66, 120, 0, 110, false, 19, 10, -1, -2);
        var rectSegs = RoadNetworkPlanner.planNetwork(List.of(srcNode, rectPoi), -500, -500, new int[]{-510, -490, -510, -490},
                List.of(new int[]{-17, 112, 17, 128}), cfg, flatDry);
        check(!rectSegs.isEmpty(), "rectangular 35x17 POI road planned");
        int[] lastRectPt = rectSegs.get(rectSegs.size() - 1).centerlineXZ()
                .get(rectSegs.get(rectSegs.size() - 1).centerlineXZ().size() - 1);
        check(lastRectPt[2] >= 108 && lastRectPt[2] <= 112 && lastRectPt[1] == 66,
                "rectangular 35x17 POI connects cleanly on short Z-axis without gap (endZ=" + lastRectPt[2] + ", y=" + lastRectPt[1] + ")");

        // Hill-cut T1 curb clearance & 2-block grass shoulder grading (no uncarved walls atop isEdge curbs)
        List<int[]> hillCutLine = new java.util.ArrayList<>();
        for (int z = 0; z <= 40; z++) {
            hillCutLine.add(new int[]{0, 66, z, 0});
        }
        var hillSeg = new RoadNetworkPlanner.RoadSegmentSpec("hill_cut_test", 1, 9, -8, 60, 0, 8, 80, 40, 0.0, true, hillCutLine);
        TerrainGrid hillCutGrid = (x, z) -> new TerrainGrid.ColumnSample(72, false, 64);
        var hillBlocks = RoadNetworkPlanner.rasterizeSegment(hillSeg, cfg, hillCutGrid);
        java.util.Map<Long, String> hillMap = new java.util.HashMap<>();
        for (var b : hillBlocks) {
            hillMap.put((((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL), b.blockSpec());
        }
        for (int cx : new int[]{-4, 4}) {
            for (int ry = 67; ry <= 73; ry++) {
                long k = (((long) cx & 0x3FFFFFFL) << 38) | ((20L & 0x3FFFFFFL) << 12) | (ry & 0xFFFL);
                check("minecraft:air".equals(hillMap.get(k)),
                        "hill-cut T1 road curb at x=" + cx + ",y=" + ry + " must clear air (got " + hillMap.get(k) + ")");
            }
        }
        long shKey = (((long) 5 & 0x3FFFFFFL) << 38) | ((20L & 0x3FFFFFFL) << 12) | (67 & 0xFFFL);
        check("minecraft:grass_block".equals(hillMap.get(shKey)),
                "hill-cut road outer ring grades stepped grass shoulder (got " + hillMap.get(shKey) + ")");
        // Verify exact road-to-structure floorY continuity (0 endpoint height mismatch across outposts/Citadel/POIs)
        for (var ext : mtnWorld.externalStructures()) {
            int cx = ext.originX() + ext.sizeX() / 2;
            int cz = ext.originZ() + ext.sizeZ() / 2;
            int rad = Math.max(ext.sizeX(), ext.sizeZ()) / 2 + 10;
            for (var routeSegs : mtnRoutes.values()) {
                int[] p0 = routeSegs.get(0).centerlineXZ().get(0);
                int[] p1 = routeSegs.get(routeSegs.size() - 1).centerlineXZ()
                        .get(routeSegs.get(routeSegs.size() - 1).centerlineXZ().size() - 1);
                if (Math.hypot(p0[0] - cx, p0[2] - cz) <= rad) {
                    check(Math.abs(p0[1] - ext.floorY()) <= 1, "road start Y matches " + ext.id() + " floorY=" + ext.floorY() + " (got " + p0[1] + ")");
                }
                if (Math.hypot(p1[0] - cx, p1[2] - cz) <= rad) {
                    check(Math.abs(p1[1] - ext.floorY()) <= 1, "road end Y matches " + ext.id() + " floorY=" + ext.floorY() + " (got " + p1[1] + ")");
                }
            }
        }
        // Verify zero external road segments carve air across tall HQ perimeter wall masonry (excluding gate outbound approach aprons)
        java.util.Set<Long> mtnWallFootprint = new java.util.HashSet<>();
        int mtnWallHeightMinY = mtnWorld.hqCompound().baseY() + 2;
        for (var b : mtnWorld.hqCompound().proceduralBlocks()) {
            if (("create:cut_deepslate_bricks".equals(b.blockSpec()) || "ae2:sky_stone_brick".equals(b.blockSpec()))
                    && b.y() >= mtnWallHeightMinY) {
                boolean onGateApron = false;
                for (var g : mtnWorld.hqCompound().gates()) {
                    if (Math.abs(b.x() - g.departX()) <= 6 && Math.abs(b.z() - g.departZ()) <= 6) {
                        onGateApron = true;
                        break;
                    }
                }
                if (!onGateApron) {
                    mtnWallFootprint.add((((long) b.x() & 0xFFFFFFFFL) << 32) | (b.z() & 0xFFFFFFFFL));
                }
            }
        }
        for (var seg : mtnWorld.roadSegments()) {
            if (!seg.immediateMaterialize()) continue;
            for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, mtnGrid)) {
                if ("minecraft:air".equals(b.blockSpec())) {
                    long k = (((long) b.x() & 0xFFFFFFFFL) << 32) | (b.z() & 0xFFFFFFFFL);
                    check(!mtnWallFootprint.contains(k), "external road " + seg.id() + " must not carve air across HQ perimeter masonry at (" + b.x() + "," + b.y() + "," + b.z() + ")");
                }
            }
        }
        List<int[]> routeEndpoints = new java.util.ArrayList<>();
        for (var routeSegs : mtnRoutes.values()) {
            var firstCl = routeSegs.get(0).centerlineXZ();
            var lastCl = routeSegs.get(routeSegs.size() - 1).centerlineXZ();
            if (!firstCl.isEmpty() && !lastCl.isEmpty()) {
                int[] p0 = firstCl.get(0);
                int[] p1 = lastCl.get(lastCl.size() - 1);
                routeEndpoints.add(new int[]{p0[0], p0[2]});
                routeEndpoints.add(new int[]{p1[0], p1[2]});
            }
        }
        for (var ext : mtnWorld.externalStructures()) {
            if ("POI".equals(ext.kind())) {
                int cx = ext.originX() + ext.sizeX() / 2;
                int cz = ext.originZ() + ext.sizeZ() / 2;
                double thresh = Math.max(ext.sizeX(), ext.sizeZ()) * 0.65 + 15.0;
                int nearbyEndpoints = 0;
                for (int[] ep : routeEndpoints) {
                    if (Math.hypot(ep[0] - cx, ep[1] - cz) <= thresh) {
                        nearbyEndpoints++;
                    }
                }
                boolean shouldConnect = "archetypes/open_pit_gantry_mine".equals(ext.blueprintId())
                        || "archetypes/subterranean_radar_lab_poi".equals(ext.blueprintId());
                if (shouldConnect) {
                    check(nearbyEndpoints >= 1, "connected POI " + ext.blueprintId() + " gets T2 spur (got " + nearbyEndpoints + ")");
                } else {
                    check(nearbyEndpoints == 0, "wild exploration POI " + ext.blueprintId() + " has no highway spur (got " + nearbyEndpoints + ")");
                }
            } else if (!"SEA_HARBOR".equals(ext.kind())) {
                int cx = ext.originX() + ext.sizeX() / 2;
                int cz = ext.originZ() + ext.sizeZ() / 2;
                double thresh = Math.max(ext.sizeX(), ext.sizeZ()) * 0.65 + 15.0;
                int nearbyEndpoints = 0;
                for (int[] ep : routeEndpoints) {
                    if (Math.hypot(ep[0] - cx, ep[1] - cz) <= thresh) {
                        nearbyEndpoints++;
                    }
                }
                check(nearbyEndpoints >= 2, "planar warfront station " + ext.id() + " has >=2 route connections within " + (int) thresh + "m (got " + nearbyEndpoints + ")");
            }
        }

        // 3D Intersecting Tunnels Check: two orthogonal tunnels crossing inside a y=92 ridge must NEVER place tunnel sidewalls inside each other
        TerrainGrid massifGrid = (x, z) -> {
            int y = (Math.abs(x) <= 60 && Math.abs(z) <= 60) ? 92 : 66;
            return new TerrainGrid.ColumnSample(y, false, y);
        };
        var tN = new RoadNetworkPlanner.StationNode("TN", 0, 65, -90, 0, -90, true, 2);
        var tS = new RoadNetworkPlanner.StationNode("TS", 0, 65, 90, 0, 90, true, 2);
        var tW = new RoadNetworkPlanner.StationNode("TW", -90, 65, 0, -90, 0, true, 2);
        var tE = new RoadNetworkPlanner.StationNode("TE", 90, 65, 0, 90, 0, true, 2);
        var crossTunnelNet = RoadNetworkPlanner.planNetwork(List.of(tN, tS, tW, tE), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, massifGrid);
        java.util.Map<Long, String> tunVoxelMap = new java.util.HashMap<>();
        for (var seg : crossTunnelNet) {
            for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, massifGrid)) {
                long k = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                tunVoxelMap.put(k, b.blockSpec());
            }
        }
        for (var seg : crossTunnelNet) {
            for (int[] pt : seg.centerlineXZ()) {
                for (int ry = 1; ry <= 6; ry++) {
                    long k = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | ((pt[1] + ry) & 0xFFFL);
                    check("minecraft:air".equals(tunVoxelMap.get(k)),
                            "intersecting tunnel has 0 intruding wall at (" + pt[0] + "," + (pt[1] + ry) + "," + pt[2] + ")");
                }
            }
        }

        // 3. Test high wide massif tunnel (wider than A* skirt radius), diagonal hole-free surface, merge, overpass, and T1-T5 visual tiers
        TerrainGrid ridgeGrid = (x, z) -> {
            int y = (Math.abs(x) <= 240 && Math.abs(z - 120) <= 22) ? 90 : 66;
            return new TerrainGrid.ColumnSample(y, false, y);
        };
        var stA = new RoadNetworkPlanner.StationNode("ST_A", 0, 66, 60, 0, 60, true, 2);
        var stB = new RoadNetworkPlanner.StationNode("ST_B", 0, 66, 180, 0, 180, true, 2);
        var tunnelNet = RoadNetworkPlanner.planNetwork(List.of(stA, stB), 0, 0, new int[]{-10, 10, -10, 10}, List.of(), cfg, ridgeGrid);
        check(!tunnelNet.isEmpty(), "ridge tunnel network planned");
        boolean hasTunnelAir = false;
        boolean hasTunnelCeiling = false;
        boolean hasTunnelSeaLantern = false;
        boolean hasTunnelBoostLight = false;
        int ridgeDeckY = -1;
        StringBuilder ridgeDiag = new StringBuilder();
        for (var seg : tunnelNet) {
            boolean hasTunnelFlag = seg.centerlineXZ().stream().anyMatch(pt -> (pt[3] & RoadNetworkPlanner.BIT_TUNNEL) != 0);
            int minY120 = Integer.MAX_VALUE, maxY120 = Integer.MIN_VALUE;
            for (int[] pt : seg.centerlineXZ()) {
                if (pt[2] == 120) {
                    minY120 = Math.min(minY120, pt[1]);
                    maxY120 = Math.max(maxY120, pt[1]);
                }
            }
            if (hasTunnelFlag && minY120 <= maxY120 && minY120 == maxY120 && minY120 >= 65 && minY120 <= 66) {
                ridgeDeckY = minY120;
            }
            int blocks120 = 0;
            int airClearedLayers = 0;
            boolean segCeil = false;
            int expectedCeilY = (minY120 <= maxY120 ? minY120 : 65) + cfg.roads().roadClearanceHeight() + 1;
            var blocks = RoadNetworkPlanner.rasterizeSegment(seg, cfg, ridgeGrid);
            java.util.Set<Integer> airYs = new java.util.HashSet<>();
            for (var b : blocks) {
                if (b.z() == 120) blocks120++;
                if (b.z() == 120 && "minecraft:air".equals(b.blockSpec())) {
                    airYs.add(b.y());
                }
                if (hasTunnelFlag && b.z() == 120 && b.y() == expectedCeilY
                        && ("ae2:sky_stone_brick".equals(b.blockSpec()) || "minecraft:sea_lantern".equals(b.blockSpec()))) {
                    segCeil = true;
                }
                if (hasTunnelFlag && "minecraft:sea_lantern".equals(b.blockSpec()) && b.y() >= 70) {
                    hasTunnelSeaLantern = true;
                }
                if (hasTunnelFlag && "minecraft:light[level=15]".equals(b.blockSpec())) {
                    hasTunnelBoostLight = true;
                }
            }
            if (minY120 <= maxY120) {
                for (int ry = 1; ry <= cfg.roads().roadClearanceHeight(); ry++) {
                    if (airYs.contains(minY120 + ry)) airClearedLayers++;
                }
                if (airClearedLayers == cfg.roads().roadClearanceHeight()) hasTunnelAir = true;
            }
            if (segCeil) hasTunnelCeiling = true;
            ridgeDiag.append(seg.id()).append("[pts=").append(seg.centerlineXZ().size())
                    .append(",tun=").append(hasTunnelFlag).append(",y120=").append(minY120).append("..").append(maxY120)
                    .append(",airLayers=").append(airClearedLayers).append(",ceil=").append(segCeil)
                    .append(",b120=").append(blocks120).append("] ");
        }
        check(ridgeDeckY >= 65 && hasTunnelAir && hasTunnelCeiling && hasTunnelSeaLantern && hasTunnelBoostLight,
                "ridge tunnel clears headroom and installs sea_lantern + light[15] :: deckY=" + ridgeDeckY
                        + " air=" + hasTunnelAir + " ceil=" + hasTunnelCeiling
                        + " lantern=" + hasTunnelSeaLantern + " boost=" + hasTunnelBoostLight + " " + ridgeDiag);

        // Diagonal 45-deg road hole-free test across deck columns (flat terrain top solid ground = surfaceY - 1 = 65)
        TerrainGrid flatGrid = (x, z) -> new TerrainGrid.ColumnSample(66, false, 66);
        var diagA = new RoadNetworkPlanner.StationNode("D0", 40, 65, 40, 40, 40, true, 2);
        var diagB = new RoadNetworkPlanner.StationNode("D1", 120, 65, 120, 120, 120, true, 2);
        var diagNet = RoadNetworkPlanner.planNetwork(List.of(diagA, diagB), 0, 0, new int[]{-10, 10, -10, 10}, List.of(), cfg, flatGrid);
        check(!diagNet.isEmpty(), "diagonal network planned");
        java.util.Set<Long> diagSurface = new java.util.HashSet<>();
        for (var seg : diagNet) {
            for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, flatGrid)) {
                if (b.y() == 65 && !"minecraft:air".equals(b.blockSpec())) {
                    diagSurface.add((((long) b.x() & 0xFFFFFFFFL) << 32) | (b.z() & 0xFFFFFFFFL));
                }
            }
        }
        for (var seg : diagNet) {
            for (int[] pt : seg.centerlineXZ()) {
                for (int ox = -2; ox <= 2; ox++) {
                    for (int oz = -2; oz <= 2; oz++) {
                        long k = (((long) (pt[0] + ox) & 0xFFFFFFFFL) << 32) | ((pt[2] + oz) & 0xFFFFFFFFL);
                        check(diagSurface.contains(k), "zero diagonal holes around road centerline at (" + (pt[0] + ox) + "," + (pt[2] + oz) + ")");
                    }
                }
            }
        }

        // Near-coplanar parallel merge & grade-separated overpass tests
        var m0 = new RoadNetworkPlanner.StationNode("M0", 0, 65, 50, 0, 50, true, 2);
        var m1 = new RoadNetworkPlanner.StationNode("M1", 4, 65, 50, 4, 50, true, 2);
        var m2 = new RoadNetworkPlanner.StationNode("M2", 0, 65, 180, 0, 180, true, 2);
        var m3 = new RoadNetworkPlanner.StationNode("M3", 4, 65, 180, 4, 180, true, 2);
        var mergeNet = RoadNetworkPlanner.planNetwork(List.of(m0, m1, m2, m3), 0, 0, new int[]{-10, 10, -10, 10}, List.of(), cfg, flatGrid);
        check(!mergeNet.isEmpty(), "multi-road network merges nearby parallel segments cleanly");

        // 48m seam clear-lane regression across Tunnel, Bridge, and T3 Lighted Highway
        TerrainGrid waterSpanGrid = (x, z) -> (Math.abs(z - 120) <= 30)
                ? new TerrainGrid.ColumnSample(62, true, 52)
                : new TerrainGrid.ColumnSample(66, false, 66);
        var wA = new RoadNetworkPlanner.StationNode("WA", 0, 65, 40, 0, 40, true, 2);
        var wB = new RoadNetworkPlanner.StationNode("WB", 0, 65, 200, 0, 200, true, 2);
        var bridgeNet = RoadNetworkPlanner.planNetwork(List.of(wA, wB), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, waterSpanGrid);
        check(bridgeNet.size() >= 2, "water bridge route splits into >=2 segments at 48m seams");

        java.util.List<RoadNetworkPlanner.RoadSegmentSpec> seamSuites = new java.util.ArrayList<>();
        seamSuites.addAll(tunnelNet);
        seamSuites.addAll(bridgeNet);
        for (var s : diagNet) {
            seamSuites.add(new RoadNetworkPlanner.RoadSegmentSpec(
                    s.id() + "_t3", 3, s.width(), s.minX(), s.minY(), s.minZ(), s.maxX(), s.maxY(), s.maxZ(),
                    s.distanceFromHq(), true, s.centerlineXZ()));
        }
        // Assert every centerline voxel across Tunnel / Bridge / T3 seams keeps 6-block AIR headroom (no end-cap fences/walls/lights)
        java.util.Map<Long, String> seamWorld = new java.util.HashMap<>();
        for (var seg : seamSuites) {
            TerrainGrid g = seg.id().contains("bridge") || seamSuites.indexOf(seg) >= tunnelNet.size() && seamSuites.indexOf(seg) < tunnelNet.size() + bridgeNet.size()
                    ? waterSpanGrid : (seg.id().endsWith("_t3") ? flatGrid : ridgeGrid);
            for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, g)) {
                long k = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                seamWorld.put(k, b.blockSpec());
            }
        }
        for (var seg : seamSuites) {
            for (int[] pt : seg.centerlineXZ()) {
                for (int ry = 1; ry <= 6; ry++) {
                    long k = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | ((pt[1] + ry) & 0xFFFL);
                    String spec = seamWorld.get(k);
                    check("minecraft:air".equals(spec), "48m seam/lane headroom must remain AIR at (" + pt[0] + "," + (pt[1] + ry) + "," + pt[2] + ") for " + seg.id() + " (got " + spec + ")");
                }
            }
        }

        // Overpass 2:10 stability, wide gantry pier bents, & underpass skyTop protection regression
        TerrainGrid hillBridgeGrid = (x, z) -> {
            int y = (Math.abs(x) <= 25 && Math.abs(z) >= 35) ? 78 : 66;
            return new TerrainGrid.ColumnSample(y, false, y);
        };
        var oA = new RoadNetworkPlanner.StationNode("OA", -120, 65, 0, -120, 0, true, 2);
        var oB = new RoadNetworkPlanner.StationNode("OB", 120, 65, 0, 120, 0, true, 2);
        var oC = new RoadNetworkPlanner.StationNode("OC", 0, 77, -120, 0, -120, true, 2);
        var oD = new RoadNetworkPlanner.StationNode("OD", 0, 77, 120, 0, 120, true, 2);
        var overpassNet = RoadNetworkPlanner.planNetwork(List.of(oA, oB, oC, oD), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, hillBridgeGrid);
        check(!overpassNet.isEmpty(), "overpass network planned cleanly");
        boolean hasOverpassSpan = false;
        boolean hasOverpassBentGirder = false;
        boolean hasOverpassBentLeg = false;
        for (var seg : overpassNet) {
            check(RoadNetworkPlanner.validateMaxSlope2Per10(seg.centerlineXZ(), cfg.roads().maxSlopeRisePer10Blocks()),
                    "overpass network satisfies <=2:10 slope: " + seg.id());
            if (seg.centerlineXZ().stream().anyMatch(pt -> (pt[3] & RoadNetworkPlanner.BIT_OVERPASS) != 0)) {
                hasOverpassSpan = true;
                for (var b : RoadNetworkPlanner.rasterizeSegment(seg, cfg, hillBridgeGrid)) {
                    if ("create:metal_girder".equals(b.blockSpec()) && b.y() <= 75) hasOverpassBentGirder = true;
                    if ("create:industrial_iron_block".equals(b.blockSpec()) && b.y() <= 73) hasOverpassBentLeg = true;
                }
            }
        }
        check(hasOverpassSpan && hasOverpassBentGirder && hasOverpassBentLeg,
                "grade-separated overpass builds wide gantry pier bents and girders :: span="
                        + hasOverpassSpan + " girder=" + hasOverpassBentGirder + " leg=" + hasOverpassBentLeg);

        // Bridge ramp half-slabs on sloped bridge deck
        List<int[]> rampBridgePts = new java.util.ArrayList<>();
        for (int z = 0; z <= 30; z++) {
            int y = 66 + (z / 8);
            int fl = RoadNetworkPlanner.BIT_BRIDGE | ((z > 0 && (z / 8) > ((z - 1) / 8)) ? RoadNetworkPlanner.BIT_RAMP_SLAB : 0);
            rampBridgePts.add(new int[]{0, y, z, fl});
        }
        var rampBridgeSeg = new RoadNetworkPlanner.RoadSegmentSpec("bridge_ramp_slab_test", 1, 9, -6, 50, 0, 6, 80, 30, 0.0, true, rampBridgePts);
        boolean hasBridgeRampSlab = false;
        for (var b : RoadNetworkPlanner.rasterizeSegment(rampBridgeSeg, cfg, seaGrid)) {
            if (b.blockSpec().contains("_slab[type=bottom]")) {
                hasBridgeRampSlab = true;
                break;
            }
        }
        check(hasBridgeRampSlab, "sloped bridge deck installs half-slab ramps without step cliff");

        // 3-seed randomness variance check across HQ slots and Citadel distances [2200..3000m]
        java.util.Set<String> armCoords = new java.util.HashSet<>();
        java.util.Set<Integer> citDists = new java.util.HashSet<>();
        for (long rSeed : new long[]{20260101L, 42L, 99999L}) {
            var cRand = TerrainSiteScanner.findBestSite(rSeed, 0, TerrainMode.PLAINS, 2200, 3000, cfg, flatGrid);
            int d = (int) Math.round(Math.hypot(cRand.citadel().x() - cRand.hq().x(), cRand.citadel().z() - cRand.hq().z()));
            check(d >= 2200 && d <= 3000, "multi-seed Citadel in [2200..3000m], got " + d);
            citDists.add(d / 20);
            var hqRand = CompoundLayoutPlanner.plan(cRand.hq(), TerrainMode.PLAINS, rSeed, cfg, cat, flatGrid);
            for (var sl : hqRand.slots()) {
                if (!sl.inner()) {
                    armCoords.add(sl.slotId() + ":" + (sl.centerX() - cRand.hq().x()) + "," + (sl.centerZ() - cRand.hq().z()));
                    break;
                }
            }
        }
        check(citDists.size() >= 2, "Citadel distances vary genuinely across [2200..3000m], buckets=" + citDists);
        check(armCoords.size() >= 2, "HQ slot scatter shuffles organically across seeds, sample=" + armCoords);
        // 45-degree diagonal bridge guardrails must form 4-connected corners (at least one orthogonal fence neighbor)
        List<int[]> diagBridgePts = new java.util.ArrayList<>();
        for (int s = 0; s <= 28; s++) {
            diagBridgePts.add(new int[]{s, 67, s, RoadNetworkPlanner.BIT_BRIDGE});
        }
        var diagBridgeSeg = new RoadNetworkPlanner.RoadSegmentSpec("diag_bridge_fence_test", 1, 9, 0, 0, 28, 28, 67, 67, 0.0, true, diagBridgePts);
        java.util.Set<Long> diagFenceCells = new java.util.HashSet<>();
        for (var b : RoadNetworkPlanner.rasterizeSegment(diagBridgeSeg, cfg, seaGrid)) {
            if ("mcwfences:panelled_metal_fence".equals(b.blockSpec())) {
                long k = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                diagFenceCells.add(k);
            }
        }
        int diagConnectedFences = 0;
        for (long k : diagFenceCells) {
            int fx = (int) ((k >> 38) << 38 >> 38);
            int fz = (int) (((k >> 12) & 0x3FFFFFFL) << 38 >> 38);
            int fy = (int) (k & 0xFFFL);
            boolean hasOrth = false;
            for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                long nk = (((long) (fx + d[0]) & 0x3FFFFFFL) << 38) | (((long) (fz + d[1]) & 0x3FFFFFFL) << 12) | (fy & 0xFFFL);
                if (diagFenceCells.contains(nk)) {
                    hasOrth = true;
                    break;
                }
            }
            if (hasOrth) diagConnectedFences++;
        }
        check(diagFenceCells.size() >= 10 && diagConnectedFences * 10 >= diagFenceCells.size() * 9,
                "45-degree diagonal bridge guardrails are 4-connected (" + diagConnectedFences + "/" + diagFenceCells.size() + ")");

        // Steep-hillside acute-angle converging routes must NEVER leave [2..8] forbidden mid-height deck overlaps
        TerrainGrid steepHillGrid = (x, z) -> {
            int hill = 66 + Math.max(0, Math.min(28, x / 6)) + Math.max(0, (int) Math.round(z / 14.0));
            return new TerrainGrid.ColumnSample(hill, false, hill - 4);
        };
        var hS1 = new RoadNetworkPlanner.StationNode("HS1", 0, 66, 0, 0, 0, true, 2);
        var hS2 = new RoadNetworkPlanner.StationNode("HS2", 180, 90, 8, 180, 8, true, 2);
        var hS3 = new RoadNetworkPlanner.StationNode("HS3", 12, 67, -28, 12, -28, true, 2);
        var hS4 = new RoadNetworkPlanner.StationNode("HS4", 190, 88, 28, 190, 28, true, 2);
        var acuteNet = RoadNetworkPlanner.planNetwork(List.of(hS1, hS2, hS3, hS4), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, steepHillGrid);
        assertZeroForbiddenMidHeightOverlaps(acuteNet, cfg, "steep-hillside acute overlap");

        // Multi-seed full warfront forbidden [2..8] overlap sweep + POI rotated road-socket alignment
        Path realCfgDir = Path.of("packs", "2026_Starfall_Bastion_v2", "01_blueprint", "manual_overrides", "config", "starfall");
        if (!Files.isDirectory(realCfgDir)) {
            realCfgDir = Path.of("01_blueprint", "manual_overrides", "config", "starfall");
        }
        BlueprintManifest.Catalog prevCatForPoi = BlueprintManifest.get();
        BlueprintManifest.Catalog realPoiCat = prevCatForPoi;
        if (Files.isDirectory(realCfgDir) && BlueprintManifest.reload(realCfgDir).ok()) {
            realPoiCat = BlueprintManifest.get();
        }
        try {
            for (long rSeed : new long[]{20260101L, 42L, 99999L}) {
                TerrainMode tm = rSeed == 42L ? TerrainMode.MOUNTAIN : (rSeed == 99999L ? TerrainMode.SEA : TerrainMode.PLAINS);
                TerrainGrid tGrid = syntheticGrid(tm);
                var cand = TerrainSiteScanner.findBestSite(rSeed, 0, tm, 2200, 3000, cfg, tGrid);
                var wPlan = WorldLayoutPlanner.planWorld(cand.hq(), cand.citadel(), tm, rSeed, cfg, realPoiCat, tGrid);
                assertZeroForbiddenMidHeightOverlaps(wPlan.roadSegments(), cfg, "full warfront seed=" + rSeed);

                // Verify connected POIs align a road endpoint right onto their rotated "road" socket face at floorY
                for (var ext : wPlan.externalStructures()) {
                    if (!"POI".equals(ext.kind())) continue;
                    boolean shouldConn = "archetypes/open_pit_gantry_mine".equals(ext.blueprintId())
                            || "archetypes/subterranean_radar_lab_poi".equals(ext.blueprintId());
                    if (!shouldConn) continue;
                    BlueprintManifest.TemplateDef td = realPoiCat.templates().get(ext.blueprintId());
                    if (td == null) continue;
                    BlueprintManifest.SocketDef rSock = td.sockets().stream().filter(s -> "road".equalsIgnoreCase(s.socketType())).findFirst().orElse(null);
                    if (rSock == null) continue;
                    int rotSteps = Math.floorMod(Math.round(ext.rotation() / 90.0f), 4);
                    int[] rXZ = switch (rotSteps) {
                        case 1 -> new int[]{td.sizeZ() - 1 - rSock.posZ(), rSock.posX()};
                        case 2 -> new int[]{td.sizeX() - 1 - rSock.posX(), td.sizeZ() - 1 - rSock.posZ()};
                        case 3 -> new int[]{rSock.posZ(), td.sizeX() - 1 - rSock.posX()};
                        default -> new int[]{rSock.posX(), rSock.posZ()};
                    };
                    int fx = 0, fz = 1;
                    switch (rSock.face().toLowerCase(java.util.Locale.ROOT)) {
                        case "north" -> { fx = 0; fz = -1; }
                        case "east" -> { fx = 1; fz = 0; }
                        case "south" -> { fx = 0; fz = 1; }
                        case "west" -> { fx = -1; fz = 0; }
                    }
                    for (int s = 0; s < rotSteps; s++) {
                        int nfx = -fz, nfz = fx;
                        fx = nfx;
                        fz = nfz;
                    }
                    int sockWX = ext.originX() + rXZ[0];
                    int sockWZ = ext.originZ() + rXZ[1];
                    int expX = fx > 0 ? ext.originX() + ext.sizeX() : (fx < 0 ? ext.originX() - 1 : sockWX);
                    int expZ = fz > 0 ? ext.originZ() + ext.sizeZ() : (fz < 0 ? ext.originZ() - 1 : sockWZ);
                    boolean matchedSock = false;
                    for (var seg : wPlan.roadSegments()) {
                        var cl = seg.centerlineXZ();
                        if (cl.isEmpty()) continue;
                        int[][] ends = {cl.get(0), cl.get(cl.size() - 1)};
                        for (int[] ep : ends) {
                            if (Math.hypot(ep[0] - expX, ep[2] - expZ) <= 1.5 && Math.abs(ep[1] - ext.floorY()) <= 1) {
                                matchedSock = true;
                                break;
                            }
                        }
                        if (matchedSock) break;
                    }
                    check(matchedSock, "POI " + ext.blueprintId() + " (seed=" + rSeed + ", rot=" + ext.rotation()
                            + ") has road endpoint aligned to road socket (" + expX + "," + ext.floorY() + "," + expZ + ")");
                }
            }
        } finally {
            BlueprintManifest.setForTest(prevCatForPoi);
        }

        // Rasterize lower-first then upper, AND upper-first then lower, checking crossing headroom & upper deck integrity
        java.util.List<RoadNetworkPlanner.RoadSegmentSpec> sortedUp = new java.util.ArrayList<>(overpassNet);
        sortedUp.sort(java.util.Comparator.comparingInt(s -> s.centerlineXZ().get(0)[1]));
        java.util.Map<Long, String> opMap = new java.util.HashMap<>();
        for (int idx = sortedUp.size() - 1; idx >= 0; idx--) { // upper first, lower second (worst-case skyTop check!)
            for (var b : RoadNetworkPlanner.rasterizeSegment(sortedUp.get(idx), cfg, hillBridgeGrid)) {
                long k = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                opMap.put(k, b.blockSpec());
            }
        }
        for (var seg : overpassNet) {
            for (int[] pt : seg.centerlineXZ()) {
                if ((pt[3] & RoadNetworkPlanner.BIT_OVERPASS) != 0) {
                    long deckK = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | (pt[1] & 0xFFFL);
                    String dSpec = opMap.get(deckK);
                    check(dSpec != null && !"minecraft:air".equals(dSpec),
                            "overpass deck at (" + pt[0] + "," + pt[1] + "," + pt[2] + ") survived lower-road skyTop");
                    // Either pt[1]-1 is the girder under pt[1], or ribbon snapped a +1 step slab at pt[1]+1 (making pt[1] itself the girder)
                    long aboveK = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | ((pt[1] + 1) & 0xFFFL);
                    String aboveSpec = opMap.get(aboveK);
                    if (aboveSpec == null || !aboveSpec.contains("_slab")) {
                        long beamK = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | ((pt[1] - 1) & 0xFFFL);
                        String bSpec = opMap.get(beamK);
                        check(bSpec != null && !"minecraft:air".equals(bSpec),
                                "overpass under-deck beam at (" + pt[0] + "," + (pt[1] - 1) + "," + pt[2] + ") survived underpass clearance");
                    }
                    if (Math.abs(pt[2]) <= 2) {
                        check(pt[1] >= 75, "overpass height above lower y=65 deck satisfies >=10m girder clearance, got y=" + pt[1]);
                        long lowerAirK = (((long) pt[0] & 0x3FFFFFFL) << 38) | (((long) pt[2] & 0x3FFFFFFL) << 12) | (72L & 0xFFFL);
                        check("minecraft:air".equals(opMap.get(lowerAirK)),
                                "underpass 7-block headroom at y=72 preserved below overpass");
                    }
                }
            }
        }

        java.util.Set<String> tierSurfaces = new java.util.HashSet<>();
        for (int t = 1; t <= 5; t++) {
            tierSurfaces.add(RoadNetworkPlanner.styleForTier(t).surface());
        }
        check(tierSurfaces.size() >= 4, "T1-T5 road styles define distinct visual surface progressions");

        // Uphill terminal spur (90->93) must NEVER clip/erase POI threshold at (101, 93, 100) with Pass 2 air (head-on or oblique)
        TerrainGrid apronTestGrid = (x, z) -> new TerrainGrid.ColumnSample(94, false, 90);
        for (boolean oblique : new boolean[]{false, true}) {
            List<int[]> upPts = new java.util.ArrayList<>();
            for (int step = 0; step <= 18; step++) {
                int px = 82 + step;
                int pz = oblique ? (100 - Math.max(0, 18 - step) / 2) : 100;
                int py = 90 + Math.min(3, step / 6);
                upPts.add(new int[]{px, py, pz, 0});
            }
            upPts.get(upPts.size() - 1)[0] = 100;
            upPts.get(upPts.size() - 1)[1] = 93;
            upPts.get(upPts.size() - 1)[2] = 100;
            var upSeg = new RoadNetworkPlanner.RoadSegmentSpec("poi_uphill_apron_" + oblique, 1, 7, 80, 50, 88, 105, 100, 105, 0.0, true, upPts);
            for (var b : RoadNetworkPlanner.rasterizeSegment(upSeg, cfg, apronTestGrid)) {
                if (b.x() == 101 && b.y() == 93 && b.z() == 100) {
                    check(!"minecraft:air".equals(b.blockSpec()),
                            "uphill terminal road (oblique=" + oblique + ") must never erase POI threshold at (101,93,100) with air");
                }
            }
        }

        // Three-route overpass + ramp interaction must preserve station endpoint Y and zero forbidden [3..9] overlaps
        var triA = new RoadNetworkPlanner.StationNode("TA", -120, 65, 0, -120, 0, true, 2);
        var triB = new RoadNetworkPlanner.StationNode("TB", 120, 65, 0, 120, 0, true, 2);
        var triC = new RoadNetworkPlanner.StationNode("TC", 0, 77, -120, 0, -120, true, 2);
        var triD = new RoadNetworkPlanner.StationNode("TD", 0, 77, 120, 0, 120, true, 2);
        var triE = new RoadNetworkPlanner.StationNode("TE", -90, 71, -60, -90, -60, true, 2);
        var triF = new RoadNetworkPlanner.StationNode("TF", 90, 71, 60, 90, 60, true, 2);
        var triNet = RoadNetworkPlanner.planNetwork(List.of(triA, triB, triC, triD, triE, triF), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, hillBridgeGrid);
        assertZeroForbiddenMidHeightOverlaps(triNet, cfg, "3-route overpass+ramp interaction");
    }

    private static void assertZeroForbiddenMidHeightOverlaps(
            List<RoadNetworkPlanner.RoadSegmentSpec> segs, BuildingConfig cfg, String label
    ) {
        int overpassMinDy = Math.max(cfg.roads().overpassMinDeltaY(), cfg.roads().roadClearanceHeight() + 3);
        java.util.Map<String, List<int[]>> routePts = new java.util.LinkedHashMap<>();
        java.util.Map<String, Integer> routeWidth = new java.util.HashMap<>();
        for (var seg : segs) {
            String baseId = seg.id().replaceFirst("_seg\\d+$", "");
            routeWidth.put(baseId, seg.width());
            routePts.computeIfAbsent(baseId, k -> new java.util.ArrayList<>()).addAll(seg.centerlineXZ());
        }
        List<String> keys = new java.util.ArrayList<>(routePts.keySet());
        for (int a = 0; a < keys.size(); a++) {
            String idA = keys.get(a);
            List<int[]> ptsA = routePts.get(idA);
            int wA = routeWidth.get(idA);
            for (int b = a + 1; b < keys.size(); b++) {
                String idB = keys.get(b);
                List<int[]> ptsB = routePts.get(idB);
                double thresh = (wA + routeWidth.get(idB)) * 0.5 + 2.0;
                for (int[] pa : ptsA) {
                    double bestD = thresh;
                    int[] bestPb = null;
                    for (int[] pb : ptsB) {
                        double d = Math.hypot(pa[0] - pb[0], pa[2] - pb[2]);
                        if (d <= bestD) {
                            bestD = d;
                            bestPb = pb;
                        }
                    }
                    if (bestPb != null) {
                        int dy = Math.abs(pa[1] - bestPb[1]);
                        check(dy <= 2 || dy >= overpassMinDy,
                                label + ": forbidden mid-height overlap dy=" + dy + " (dist=" + String.format("%.1f", bestD)
                                        + ") between " + idA + " & " + idB
                                        + " at (" + pa[0] + "," + pa[1] + "," + pa[2] + ") vs (" + bestPb[0] + "," + bestPb[1] + "," + bestPb[2] + ")");
                    }
                }
            }
        }
    }

    private static void testStructureRegistryProgressiveAndCompression() {
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(0, 62, 0, "plains", 62, -140, -140, 140, 140, true, false, 100, 5000, List.of(new int[]{-100, -100})));
        reg.register(new StructureRegistry.StructureEntry(
                "slot:command_hub", StructureRegistry.StructureKind.HQ_SLOT, "base/command_hub_t0", "command_hub",
                0, 0, -5, 61, -5, 0, -22, 60, -22, 22, 90, 22, -22, -22, 22, 22,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                500, 500, true, 1, List.of(), 0
        ));
        reg.register(new StructureRegistry.StructureEntry(
                "post_dawn_add", StructureRegistry.StructureKind.POI, "archetypes/crashed_dropship_poi", "",
                1, 1, 200, 61, 200, 0, 200, 61, 200, 235, 71, 217, 200, 200, 235, 217,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                100, 100, true, 2, List.of(), 0
        ));

        reg.register(new StructureRegistry.StructureEntry(
                "road_t1_0", StructureRegistry.StructureKind.ROAD_SEGMENT, "road/t1", "",
                1, 1, 0, 62, 10, 0, -4, 61, 10, 4, 69, 30, -4, 10, 4, 30,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                200, 200, true, 0, List.of(new int[]{0, 62, 10, 16}, new int[]{0, 63, 20, 0}), 9
        ));

        // Progressive upgrade API test (Phase 2 Hammer hook readiness)
        var up = reg.beginSlotUpgrade("command_hub", 1, "base/command_hub_t1", 49, 49, 88, 1000, StructureRegistry.ConstructionMode.PROGRESSIVE_SITE);
        check(up != null && up.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION, "slot enters UNDER_CONSTRUCTION");
        var mid = reg.advanceSlotProgress("command_hub", 400);
        check(mid.placedBlocks() == 400 && mid.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION, "partial progress tracked");
        var done = reg.advanceSlotProgress("command_hub", 600);
        check(done.buildState() == StructureRegistry.BuildState.COMPLETED && done.tier() == 1 && done.materialized(), "completes at 100%");

        byte[] gz = reg.toCompressedBytes();
        StructureRegistry restored = new StructureRegistry();
        restored.loadCompressedBytes(gz);
        var restoredRoad = restored.get("road_t1_0");
        check(restored.all().size() == 3 && restored.findBySlot("command_hub").tier() == 1, "compressed round-trip preserves registry");
        check(restoredRoad != null && restoredRoad.roadCenterline().size() == 2
                && restoredRoad.roadCenterline().get(0).length == 4
                && restoredRoad.roadCenterline().get(0)[3] == 16,
                "compressed round-trip preserves 4-int [x,deckY,z,flags] roadCenterline");

        var removed = restored.removeStructuresCreatedAfterDay(1);
        check(removed.size() == 1 && restored.get("post_dawn_add") == null, "post-dawn structure removed on dawn day 1 rollback");

        var rolled = restored.findBySlot("command_hub").withRestoredDawnBounds(
                "base/command_hub_t0", 0, -5, 61, -5, -22, 60, -22, 22, 90, 22, 500, true
        );
        check(rolled.originX() == -5 && rolled.originZ() == -5 && rolled.maxZ() == 22 && rolled.tier() == 0,
                "withRestoredDawnBounds restores exact originXZ and bounds");
    }

    private static void testDawnDiffCodecRoundTripAndPrune() throws Exception {
        Path tmp = Files.createTempDirectory("starfall_dawn_codec");
        for (int day = 1; day <= 5; day++) {
            var file = new DawnDiffCodec.DawnStructureDiffFile(
                    day,
                    List.of(new DawnDiffCodec.SlotDawnState(
                            "slot:command_hub", "base/command_hub_t0", 0,
                            -5, 60, 12, -22, 60, -6, 22, 86, 28, 1234, true
                    )),
                    List.of(new DawnDiffCodec.BlockDiffEntry(10, 62 + day, -5, "minecraft:stone_bricks"))
            );
            DawnDiffCodec.writeDayFileAndPrune(tmp, file, 3);
        }
        check(!Files.exists(DawnDiffCodec.resolveDayFile(tmp, 1)), "day 1 pruned");
        check(!Files.exists(DawnDiffCodec.resolveDayFile(tmp, 2)), "day 2 pruned");
        check(Files.exists(DawnDiffCodec.resolveDayFile(tmp, 3)), "day 3 retained");
        var d5 = DawnDiffCodec.readDayFile(tmp, 5);
        check(d5 != null && d5.dayNumber() == 5 && d5.sparseDiffs().get(0).y() == 67, "day 5 sparse diff round-trip");
        var st5 = d5.structureStates().get(0);
        check(st5.originX() == -5 && st5.originY() == 60 && st5.originZ() == 12
                && st5.minX() == -22 && st5.maxZ() == 28 && st5.totalBlocks() == 1234,
                "SlotDawnState 14-field bounds round-trip");

        var pending = new DawnDiffCodec.PendingRestoreRecord(
                5,
                List.of("slot:arms_logistics"),
                List.of(new int[]{-10, -10, 10, 10}),
                List.of(new int[]{-9, 65, -9, 9, 85, 9}),
                List.of(new DawnDiffCodec.BlockDiffEntry(1, 65, 1, "minecraft:stone"))
        );
        DawnDiffCodec.writePendingRestore(tmp, pending);
        var readPending = DawnDiffCodec.readPendingRestore(tmp);
        check(readPending != null && readPending.dayNumber() == 5
                && readPending.dirtyStructureIds().equals(List.of("slot:arms_logistics"))
                && readPending.changedPadsXZ().size() == 1
                && readPending.removedBoxes().size() == 1
                && readPending.postDawnOriginals().size() == 1,
                "PendingRestoreRecord round-trip");
        DawnDiffCodec.deletePendingRestore(tmp);
        check(DawnDiffCodec.readPendingRestore(tmp) == null, "deletePendingRestore removes file");
    }

    private static void testHqRoadSmoothnessOuterReliefAndBridgeInvariants() throws Exception {
        Path realStarfallCfg = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        if (!Files.isDirectory(realStarfallCfg)) {
            realStarfallCfg = Path.of("01_blueprint/manual_overrides/config/starfall");
        }
        BlueprintManifest.Catalog prevCat = BlueprintManifest.get();
        if (Files.isDirectory(realStarfallCfg)) {
            BlueprintManifest.reload(realStarfallCfg);
        }
        try {
            BuildingConfig cfg = BuildingConfig.defaults();
            BlueprintManifest.Catalog cat = BlueprintManifest.get();

            // 1. TerrainSiteScanner 120-225m outer ring relief avoids mesa/cliff rims for PLAINS HQ
            TerrainGrid mesaRimGrid = (x, z) -> {
                double dOrigin = Math.hypot(x, z);
                // Flat center (0..100m) surrounded by a +32m mesa cliff at 140..240m!
                int y = (dOrigin >= 130.0 && dOrigin <= 250.0) ? 96 : 64;
                return new TerrainGrid.ColumnSample(y, false, 60);
            };
            var mesaCand = TerrainSiteScanner.findBestSite(20260101L, 0, TerrainMode.PLAINS, 2200, 3000, cfg, mesaRimGrid);
            check(Math.hypot(mesaCand.hq().x(), mesaCand.hq().z()) > 260.0,
                    "PLAINS site scanner rejects origin ringed by 130-250m mesa cliff (picked "
                            + mesaCand.hq().x() + "," + mesaCand.hq().z() + ")");

            // 2. HQ Interior Road 2D Heightfield Invariant: EVERY orthogonally adjacent drivable HQ road pair has |dTop| <= 0.5
            TerrainGrid steepHqGrid = (x, z) -> {
                int y = 64 + (int) Math.round(Math.sin(x * 0.025) * 9.0 + Math.cos(z * 0.025) * 9.0);
                return new TerrainGrid.ColumnSample(y, false, 54);
            };
            for (TerrainMode mode : TerrainMode.values()) {
                TerrainGrid g = (mode == TerrainMode.SEA) ? syntheticGrid(TerrainMode.SEA) : steepHqGrid;
                var hqAnchor = new com.starfall.bastion.state.SiteAnchor(0, mode == TerrainMode.SEA ? 67 : 64, 0);
                var comp = CompoundLayoutPlanner.plan(hqAnchor, mode, 20260101L, cfg, cat, g);
                check(!comp.internalRoads().isEmpty(), "HQ internal roads persisted for " + mode);
                assertHqRoadSurfaceSmooth(comp, "HQ_" + mode.id());
            }

            // 3. Exterior Bridge Water-Span Tiering:
            //    (a) Wide water span (>= 10 blocks): preserves bridgeClearanceAboveWater=3 AND 100% flat over water, 0 gravity blocks
            TerrainGrid wideRiverGrid = (x, z) -> (z >= 70 && z <= 110)
                    ? new TerrainGrid.ColumnSample(62, true, 52)
                    : new TerrainGrid.ColumnSample(63, false, 60);
            var wrA = new RoadNetworkPlanner.StationNode("WR_N", 0, 62, 0, 0, 0, true, 2);
            var wrB = new RoadNetworkPlanner.StationNode("WR_S", 0, 62, 180, 0, 180, true, 2);
            var wideSegs = RoadNetworkPlanner.planNetwork(List.of(wrA, wrB), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, wideRiverGrid);
            int wideWaterMinY = Integer.MAX_VALUE, wideWaterMaxY = Integer.MIN_VALUE, wideWaterCnt = 0;
            for (var seg : wideSegs) {
                for (int[] pt : seg.centerlineXZ()) {
                    if (wideRiverGrid.sample(pt[0], pt[2]).isWater()) {
                        wideWaterCnt++;
                        wideWaterMinY = Math.min(wideWaterMinY, pt[1]);
                        wideWaterMaxY = Math.max(wideWaterMaxY, pt[1]);
                    }
                }
            }
            check(wideWaterCnt >= 30 && wideWaterMinY == wideWaterMaxY && wideWaterMinY == 62 + cfg.roads().bridgeClearanceAboveWater(),
                    "wide river (>=10m) bridge is 100% flat at water+3 (min=" + wideWaterMinY + ", max=" + wideWaterMaxY + ", cnt=" + wideWaterCnt + ")");
            assertExteriorRoadSurfaceAndBridgeInvariants(wideSegs, cfg, wideRiverGrid, "wide_river");

            //    (b) Short water stream (< 10 blocks): low flat bridge (waterSurface + 1), zero exaggerated 3-block hump
            TerrainGrid creekGrid = (x, z) -> (z >= 88 && z <= 92)
                    ? new TerrainGrid.ColumnSample(62, true, 58)
                    : new TerrainGrid.ColumnSample(64, false, 60);
            var ckA = new RoadNetworkPlanner.StationNode("CK_N", 0, 63, 20, 0, 20, true, 2);
            var ckB = new RoadNetworkPlanner.StationNode("CK_S", 0, 63, 160, 0, 160, true, 2);
            var creekSegs = RoadNetworkPlanner.planNetwork(List.of(ckA, ckB), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, creekGrid);
            int creekWaterMaxY = Integer.MIN_VALUE, creekWaterMinY = Integer.MAX_VALUE, creekWaterCnt = 0;
            for (var seg : creekSegs) {
                for (int[] pt : seg.centerlineXZ()) {
                    if (creekGrid.sample(pt[0], pt[2]).isWater()) {
                        creekWaterCnt++;
                        creekWaterMinY = Math.min(creekWaterMinY, pt[1]);
                        creekWaterMaxY = Math.max(creekWaterMaxY, pt[1]);
                    }
                }
            }
            check(creekWaterCnt >= 4 && creekWaterMinY == creekWaterMaxY && creekWaterMaxY <= 63,
                    "short stream (<10m) builds low flat bridge at water+1=63 (min=" + creekWaterMinY + ", max=" + creekWaterMaxY + ")");
            assertExteriorRoadSurfaceAndBridgeInvariants(creekSegs, cfg, creekGrid, "short_creek");

            //    (c) bridge && isEdge && junction && isStep regression: must place BOTH half-slab AND underlying metal_girder!
            List<int[]> jStepPts = new java.util.ArrayList<>();
            for (int z = 0; z <= 16; z++) {
                int y = 66 + (z / 6);
                int fl = RoadNetworkPlanner.BIT_BRIDGE | RoadNetworkPlanner.BIT_JUNCTION
                        | ((z > 0 && (z / 6) > ((z - 1) / 6)) ? RoadNetworkPlanner.BIT_RAMP_SLAB : 0);
                jStepPts.add(new int[]{0, y, z, fl});
            }
            var jStepSeg = new RoadNetworkPlanner.RoadSegmentSpec("bridge_edge_junc_step", 1, 9, -6, 50, 0, 6, 80, 16, 0.0, true, jStepPts);
            java.util.Map<Long, String> jStepMap = new java.util.HashMap<>();
            for (var b : RoadNetworkPlanner.rasterizeSegment(jStepSeg, cfg, wideRiverGrid)) {
                long k = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                jStepMap.put(k, b.blockSpec());
                check(!"minecraft:gravel".equals(b.blockSpec()) && !"minecraft:sand".equals(b.blockSpec()),
                        "T1 bridge must NEVER place gravity block " + b.blockSpec());
            }
            // At z=6, y=67 is step slab across full width including isEdge x=+-4, with metal_girder at y=66!
            for (int x : new int[]{-4, 0, 4}) {
                long slabK = (((long) x & 0x3FFFFFFL) << 38) | ((6L & 0x3FFFFFFL) << 12) | (67L & 0xFFFL);
                long girdK = (((long) x & 0x3FFFFFFL) << 38) | ((6L & 0x3FFFFFFL) << 12) | (66L & 0xFFFL);
                check(jStepMap.get(slabK) != null && jStepMap.get(slabK).contains("_slab[type=bottom]"),
                        "bridge+edge+junction+step places bottom slab at x=" + x + " (got " + jStepMap.get(slabK) + ")");
                check("create:metal_girder".equals(jStepMap.get(girdK)),
                        "bridge+edge+junction+step places underlying metal_girder at x=" + x + " (got " + jStepMap.get(girdK) + ")");
            }

            //    (d) Full-map 2D raster smoothness + zero gravity blocks on bridges across curved hillside Y-junction + SEA/MOUNTAIN/PLAINS
            TerrainGrid curvedHillGrid = (x, z) -> {
                int y = 64 + Math.max(0, Math.min(20, (x + z) / 10));
                boolean water = (x >= 40 && x <= 75);
                return new TerrainGrid.ColumnSample(water ? 62 : y, water, water ? 52 : y - 4);
            };
            var chA = new RoadNetworkPlanner.StationNode("CH_A", -60, 64, -40, -60, -40, true, 2);
            var chB = new RoadNetworkPlanner.StationNode("CH_B", 140, 82, 40, 140, 40, true, 2);
            var chC = new RoadNetworkPlanner.StationNode("CH_C", 130, 80, -60, 130, -60, true, 2);
            var curvedNet = RoadNetworkPlanner.planNetwork(List.of(chA, chB, chC), -500, -500, new int[]{-510, -490, -510, -490}, List.of(), cfg, curvedHillGrid);
            assertExteriorRoadSurfaceAndBridgeInvariants(curvedNet, cfg, curvedHillGrid, "curved_hill_bridge_y_junc");

            //    (e) Full-world PLAINS / MOUNTAIN / SEA exterior road + bridge 2D raster & post-Pass-2 air-carve invariant
            //        (tested in BOTH forward and reverse streaming order; enforces 0 same-route seam >0.5 steps across ALL modes!)
            for (TerrainMode wm : TerrainMode.values()) {
                TerrainGrid wg = syntheticGrid(wm);
                var wCand = TerrainSiteScanner.findBestSite(20260101L, 0, wm, 2200, 3000, cfg, wg);
                var world = WorldLayoutPlanner.planWorld(wCand.hq(), wCand.citadel(), wm, 20260101L, cfg, cat, wg);
                assertHqRoadSurfaceSmooth(world.hqCompound(), "FULL_HQ_" + wm.id());
                int maxCrossHalf = (wm == TerrainMode.PLAINS) ? 1 : 2;
                assertExteriorRoadSurfaceAndBridgeInvariants(world.roadSegments(), cfg, wg, "FULL_WORLD_FWD_" + wm.id(), maxCrossHalf);
                List<RoadNetworkPlanner.RoadSegmentSpec> revSegs = new java.util.ArrayList<>(world.roadSegments());
                java.util.Collections.reverse(revSegs);
                assertExteriorRoadSurfaceAndBridgeInvariants(revSegs, cfg, wg, "FULL_WORLD_REV_" + wm.id(), maxCrossHalf);
            }
        } finally {
            BlueprintManifest.setForTest(prevCat);
        }
    }

    private static void assertHqRoadSurfaceSmooth(CompoundLayoutPlanner.PlannedCompound comp, String label) {
        java.util.Set<Long> roadXZ = new java.util.HashSet<>();
        for (int[] c : comp.mainArteryCells()) {
            roadXZ.add((((long) c[0]) << 32) | (c[1] & 0xFFFFFFFFL));
        }
        for (int[] c : comp.spurCells()) {
            roadXZ.add((((long) c[0]) << 32) | (c[1] & 0xFFFFFFFFL));
        }
        // Build top drivable surface height (in half-block integers: full block at y -> 2*y+2, bottom slab at y -> 2*y+1)
        java.util.Map<Long, Integer> topHalf = new java.util.HashMap<>();
        for (var b : comp.proceduralBlocks()) {
            long xz = (((long) b.x()) << 32) | (b.z() & 0xFFFFFFFFL);
            if (!roadXZ.contains(xz)) continue;
            String spec = b.blockSpec();
            if ("minecraft:air".equals(spec)) continue;
            int th = spec.contains("_slab[type=bottom]") ? (b.y() * 2 + 1) : (b.y() * 2 + 2);
            Integer prev = topHalf.get(xz);
            if (prev == null || th > prev) {
                topHalf.put(xz, th);
            }
        }
        int badPairs = 0;
        int maxDiff = 0;
        String firstBad = "";
        int[][] dirs = {{1, 0}, {0, 1}};
        for (var e : topHalf.entrySet()) {
            long xz = e.getKey();
            int x = (int) (xz >> 32);
            int z = (int) xz;
            int h = e.getValue();
            for (int[] d : dirs) {
                Integer nh = topHalf.get((((long) (x + d[0])) << 32) | ((z + d[1]) & 0xFFFFFFFFL));
                if (nh == null) continue;
                int diff = Math.abs(h - nh);
                if (diff > maxDiff) maxDiff = diff;
                if (diff > 1) {
                    badPairs++;
                    if (firstBad.isEmpty()) {
                        firstBad = "(" + x + "," + z + ")=" + (h * 0.5) + " vs (" + (x + d[0]) + "," + (z + d[1]) + ")=" + (nh * 0.5);
                    }
                }
            }
        }
        check(badPairs == 0, label + ": HQ road adjacent top-surface delta <= 0.5 violated! badPairs="
                + badPairs + ", maxDelta=" + (maxDiff * 0.5) + ", first=" + firstBad);
    }

    private static void assertExteriorRoadSurfaceAndBridgeInvariants(
            List<RoadNetworkPlanner.RoadSegmentSpec> segs, BuildingConfig cfg, TerrainGrid grid, String label
    ) {
        assertExteriorRoadSurfaceAndBridgeInvariants(segs, cfg, grid, label, 1);
    }

    private static void assertExteriorRoadSurfaceAndBridgeInvariants(
            List<RoadNetworkPlanner.RoadSegmentSpec> segs, BuildingConfig cfg, TerrainGrid grid, String label, int maxCrossHalfSteps
    ) {
        // Rasterize every segment individually and verify:
        // 1) ZERO gravity blocks (gravel/sand) on bridges
        // 2) Within every segment AND across 48m seams, EVERY orthogonally adjacent pair of drivable blocks has |dTop| <= 0.5
        java.util.Map<Long, Integer> worldDrivableTopHalf = new java.util.HashMap<>();
        java.util.Map<Long, String> worldOwnerSeg = new java.util.HashMap<>();
        java.util.Map<Long, String> worldTopSpec = new java.util.HashMap<>();
        java.util.Set<Long> nonDrivableEdgeXZ = new java.util.HashSet<>();
        java.util.Map<Long, String> worldBlocks = new java.util.HashMap<>();

        for (var seg : segs) {
            boolean segHasBridge = seg.centerlineXZ().stream().anyMatch(pt -> (pt[3] & RoadNetworkPlanner.BIT_BRIDGE) != 0);
            var blocks = RoadNetworkPlanner.rasterizeSegment(seg, cfg, grid);
            java.util.Set<Long> segFenceXZ = new java.util.HashSet<>();
            java.util.Set<Long> segTunnelXZ = new java.util.HashSet<>();
            java.util.Map<Long, Integer> segRoadTopY = new java.util.HashMap<>();
            for (int[] pt : seg.centerlineXZ()) {
                if ((pt[3] & RoadNetworkPlanner.BIT_TUNNEL) != 0) {
                    int hw = seg.width() / 2 + 1;
                    for (int ox = -hw; ox <= hw; ox++) {
                        for (int oz = -hw; oz <= hw; oz++) {
                            segTunnelXZ.add((((long) (pt[0] + ox)) << 32) | ((pt[2] + oz) & 0xFFFFFFFFL));
                        }
                    }
                }
            }
            for (var b : blocks) {
                if ("mcwfences:panelled_metal_fence".equals(b.blockSpec())) {
                    segFenceXZ.add((((long) b.x()) << 32) | (b.z() & 0xFFFFFFFFL));
                }
                long k3 = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | (b.y() & 0xFFFL);
                worldBlocks.put(k3, b.blockSpec());
                if ("minecraft:gravel".equals(b.blockSpec())
                        || "minecraft:sand".equals(b.blockSpec())
                        || "minecraft:red_sand".equals(b.blockSpec())) {
                    TerrainGrid.ColumnSample cs = grid.sample(b.x(), b.z());
                    check(!cs.isWater(), label + ": gravity block " + b.blockSpec() + " placed over water in " + seg.id());
                    if (segHasBridge && b.y() > cs.surfaceY()) {
                        long belowK = (((long) b.x() & 0x3FFFFFFL) << 38) | (((long) b.z() & 0x3FFFFFFL) << 12) | ((b.y() - 1) & 0xFFFL);
                        String below = worldBlocks.get(belowK);
                        check(below != null && !"minecraft:air".equals(below),
                                label + ": unsupported gravity block " + b.blockSpec() + " over air in " + seg.id());
                    }
                }
            }
            nonDrivableEdgeXZ.addAll(segFenceXZ);

            java.util.Map<Long, Integer> segTopHalf = new java.util.HashMap<>();
            java.util.Map<Long, String> segTopSpec = new java.util.HashMap<>();
            for (var b : blocks) {
                String spec = b.blockSpec();
                if ("minecraft:air".equals(spec) || spec.startsWith("minecraft:light")
                        || "mcwfences:panelled_metal_fence".equals(spec)
                        || "ae2:sky_stone_brick".equals(spec) || "minecraft:sea_lantern".equals(spec)
                        || "minecraft:stone_bricks".equals(spec) || "create:metal_girder".equals(spec)
                        || "create:industrial_iron_block".equals(spec)
                        || "minecraft:grass_block".equals(spec) || "minecraft:dirt".equals(spec)
                        || "minecraft:sand".equals(spec) || "minecraft:red_sand".equals(spec)
                        || "minecraft:terracotta".equals(spec) || "minecraft:sandstone".equals(spec)) {
                    continue;
                }
                long xz = (((long) b.x()) << 32) | (b.z() & 0xFFFFFFFFL);
                if (segFenceXZ.contains(xz)) continue;
                int th = spec.contains("_slab[type=bottom]") ? (b.y() * 2 + 1) : (b.y() * 2 + 2);
                Integer prev = segTopHalf.get(xz);
                if (prev == null || th > prev) {
                    segTopHalf.put(xz, th);
                    segTopSpec.put(xz, spec);
                    segRoadTopY.put(xz, b.y());
                }
            }
            // Check per-segment smoothness
            int[][] dirs = {{1, 0}, {0, 1}};
            for (var e : segTopHalf.entrySet()) {
                long xz = e.getKey();
                int x = (int) (xz >> 32);
                int z = (int) xz;
                int h = e.getValue();
                for (int[] d : dirs) {
                    Integer nh = segTopHalf.get((((long) (x + d[0])) << 32) | ((z + d[1]) & 0xFFFFFFFFL));
                    if (nh != null) {
                        int diff = Math.abs(h - nh);
                        check(diff <= 1, label + " seg=" + seg.id() + ": adjacent drivable delta=" + (diff * 0.5)
                                + " > 0.5 at (" + x + "," + z + ")=" + (h * 0.5) + " [" + segTopSpec.get(xz)
                                + "] vs (" + (x + d[0]) + "," + (z + d[1]) + ")=" + (nh * 0.5) + " [" + segTopSpec.get((((long) (x + d[0])) << 32) | ((z + d[1]) & 0xFFFFFFFFL)) + "]");
                    }
                }
                worldDrivableTopHalf.put(xz, h);
                worldOwnerSeg.put(xz, seg.id());
                worldTopSpec.put(xz, segTopSpec.get(xz));
            }
        }
        // Check cross-segment / cross-route at-grade smoothness & zero Pass-2 air carving of road decks
        int[][] dirs = {{1, 0}, {0, 1}};
        for (var e : worldDrivableTopHalf.entrySet()) {
            long xz = e.getKey();
            if (nonDrivableEdgeXZ.contains(xz)) continue;
            int x = (int) (xz >> 32);
            int z = (int) xz;
            int h = e.getValue();
            int topY = ((h & 1) == 1) ? ((h - 1) / 2) : ((h - 2) / 2);
            long k3 = (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | (topY & 0xFFFL);
            String finalBlk = worldBlocks.get(k3);
            check(!"minecraft:air".equals(finalBlk), label + " Pass-2 air carved drivable road deck at ("
                    + x + "," + topY + "," + z + ") owned by " + worldOwnerSeg.get(xz));
            for (int[] d : dirs) {
                long nxz = (((long) (x + d[0])) << 32) | ((z + d[1]) & 0xFFFFFFFFL);
                if (nonDrivableEdgeXZ.contains(nxz)) continue;
                Integer nh = worldDrivableTopHalf.get(nxz);
                if (nh != null) {
                    int diff = Math.abs(h - nh);
                    if (diff < 16) { // exclude >=8-block grade-separated overpasses
                        String o1 = worldOwnerSeg.get(xz);
                        String o2 = worldOwnerSeg.get(nxz);
                        String r1 = o1 != null ? o1.replaceFirst("_seg\\d+$", "") : "";
                        String r2 = o2 != null ? o2.replaceFirst("_seg\\d+$", "") : "";
                        int allowedHalfSteps = r1.equals(r2) ? 1 : maxCrossHalfSteps;
                        check(diff <= allowedHalfSteps, label + (r1.equals(r2) ? " same-route-seam" : " cross-route")
                                + ": adjacent drivable delta=" + (diff * 0.5)
                                + " > " + (allowedHalfSteps * 0.5) + " at (" + x + "," + z + ")=" + (h * 0.5) + " [" + o1 + ":" + worldTopSpec.get(xz)
                                + "] vs (" + (x + d[0]) + "," + (z + d[1]) + ")=" + (nh * 0.5) + " [" + o2 + ":" + worldTopSpec.get(nxz) + "]");
                    }
                }
            }
        }
    }

    private static void dumpOverviewJson(Path outPath) throws Exception {
        Path realStarfallCfg = Path.of("packs/2026_Starfall_Bastion_v2/01_blueprint/manual_overrides/config/starfall");
        if (!Files.isDirectory(realStarfallCfg)) {
            realStarfallCfg = Path.of("01_blueprint/manual_overrides/config/starfall");
        }
        BlueprintManifest.reload(realStarfallCfg);
        BuildingConfig cfg = Files.isRegularFile(realStarfallCfg.resolve("buildings.json"))
                ? BuildingConfig.loadOrCreate(realStarfallCfg.resolve("buildings.json"))
                : BuildingConfig.defaults();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();

        TerrainGrid mtnGrid = syntheticGrid(TerrainMode.MOUNTAIN);
        var mtnCand = TerrainSiteScanner.findBestSite(20260101L, 0, TerrainMode.MOUNTAIN, 2200, 3000, cfg, mtnGrid);
        var world = WorldLayoutPlanner.planWorld(mtnCand.hq(), mtnCand.citadel(), TerrainMode.MOUNTAIN, 20260101L, cfg, cat, mtnGrid);
        var comp = world.hqCompound();

        com.google.gson.JsonObject root = new com.google.gson.JsonObject();
        com.google.gson.JsonObject hqObj = new com.google.gson.JsonObject();
        hqObj.addProperty("x", comp.hq().x());
        hqObj.addProperty("z", comp.hq().z());
        hqObj.addProperty("minX", comp.minX());
        hqObj.addProperty("minZ", comp.minZ());
        hqObj.addProperty("maxX", comp.maxX());
        hqObj.addProperty("maxZ", comp.maxZ());
        root.add("hq", hqObj);

        com.google.gson.JsonArray slotsArr = new com.google.gson.JsonArray();
        for (var s : comp.slots()) {
            com.google.gson.JsonObject so = new com.google.gson.JsonObject();
            so.addProperty("id", s.slotId());
            so.addProperty("inner", s.inner());
            so.addProperty("minX", s.maxPadMinX());
            so.addProperty("minZ", s.maxPadMinZ());
            so.addProperty("maxX", s.maxPadMaxX());
            so.addProperty("maxZ", s.maxPadMaxZ());
            so.addProperty("entryX", s.entryX());
            so.addProperty("entryZ", s.entryZ());
            slotsArr.add(so);
        }
        root.add("slots", slotsArr);

        com.google.gson.JsonArray hullArr = new com.google.gson.JsonArray();
        for (int[] hp : comp.hullVertices()) {
            com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
            pt.add(hp[0]);
            pt.add(hp[1]);
            hullArr.add(pt);
        }
        root.add("hull", hullArr);

        com.google.gson.JsonArray mainArr = new com.google.gson.JsonArray();
        for (int[] c : comp.mainArteryCells()) {
            com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
            pt.add(c[0]);
            pt.add(c[1]);
            mainArr.add(pt);
        }
        root.add("mainRoads", mainArr);

        com.google.gson.JsonArray spurArr = new com.google.gson.JsonArray();
        for (int[] c : comp.spurCells()) {
            com.google.gson.JsonArray pt = new com.google.gson.JsonArray();
            pt.add(c[0]);
            pt.add(c[1]);
            spurArr.add(pt);
        }
        root.add("spurRoads", spurArr);

        com.google.gson.JsonArray extArr = new com.google.gson.JsonArray();
        for (var ext : world.externalStructures()) {
            com.google.gson.JsonObject eo = new com.google.gson.JsonObject();
            eo.addProperty("id", ext.id());
            eo.addProperty("kind", ext.kind());
            eo.addProperty("ox", ext.originX());
            eo.addProperty("oz", ext.originZ());
            eo.addProperty("sx", ext.sizeX());
            eo.addProperty("sz", ext.sizeZ());
            eo.addProperty("floorY", ext.floorY());
            extArr.add(eo);
        }
        root.add("externals", extArr);

        com.google.gson.JsonArray roadArr = new com.google.gson.JsonArray();
        for (var seg : world.roadSegments()) {
            com.google.gson.JsonObject ro = new com.google.gson.JsonObject();
            ro.addProperty("id", seg.id());
            ro.addProperty("w", seg.width());
            com.google.gson.JsonArray pts = new com.google.gson.JsonArray();
            for (int[] p : seg.centerlineXZ()) {
                com.google.gson.JsonArray p3 = new com.google.gson.JsonArray();
                p3.add(p[0]);
                p3.add(p[1]);
                p3.add(p[2]);
                p3.add(p.length >= 4 ? p[3] : 0);
                pts.add(p3);
            }
            ro.add("pts", pts);
            roadArr.add(ro);
        }
        root.add("roads", roadArr);

        if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
        Files.writeString(outPath, new com.google.gson.GsonBuilder().create().toJson(root), StandardCharsets.UTF_8);
        System.out.println("[OVERVIEW_JSON] wrote " + outPath);
    }
}
