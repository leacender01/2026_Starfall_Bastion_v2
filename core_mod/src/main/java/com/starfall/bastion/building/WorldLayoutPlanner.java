package com.starfall.bastion.building;

import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java full-campaign world layout planner (Plan-All, Stream-Build):
 * HQ compound + 3-Lane Deep Warfront (Tier 0 Friendly Vanguard + Tiers 1..4 Enemy Frontlines) +
 * Enemy Citadel shell [2200..3000m] + Wilderness POIs + Terrain-Weighted A* Road Network.
 */
public final class WorldLayoutPlanner {
    public record WorldBlueprintPlacement(
            String id,
            String kind,
            String blueprintId,
            int originX,
            int originY,
            int originZ,
            int rotation,
            int sizeX,
            int sizeY,
            int sizeZ,
            boolean immediateMaterialize,
            int floorY
    ) {}

    public record PlannedWorld(
            CompoundLayoutPlanner.PlannedCompound hqCompound,
            List<WorldBlueprintPlacement> externalStructures,
            List<RoadNetworkPlanner.RoadSegmentSpec> roadSegments,
            CompoundLayoutPlanner.PlannedGate primaryGate
    ) {}

    private static final String[] FRIENDLY_OUTPOST_TEMPLATES = {
            "outposts/friendly_universal_t1",
            "outposts/friendly_universal_t2",
            "outposts/friendly_bunker_t3"
    };

    private static final String[] ENEMY_OUTPOST_TEMPLATES = {
            "outposts/enemy_universal_t1",
            "outposts/enemy_universal_t2",
            "outposts/enemy_bastion_t3",
            "outposts/enemy_bio_relay_t3",
            "outposts/enemy_mining_rig_t3",
            "outposts/enemy_motor_pool_t3",
            "outposts/enemy_bastion_t4",
            "outposts/enemy_bio_relay_t4",
            "outposts/enemy_mining_rig_t4",
            "outposts/enemy_motor_pool_t4",
            "outposts/enemy_bastion_t5",
            "outposts/enemy_motor_pool_t5"
    };

    private static final String[] POI_CONNECTED_TEMPLATES = {
            "archetypes/open_pit_gantry_mine",
            "archetypes/subterranean_radar_lab_poi"
    };

    private static final String[] POI_WILD_TEMPLATES = {
            "archetypes/crashed_dropship_poi",
            "archetypes/apex_bio_hive_crater_poi"
    };

    private WorldLayoutPlanner() {}

    public static PlannedWorld planWorld(
            SiteAnchor hq,
            CitadelAnchor citadel,
            TerrainMode mode,
            long worldSeed,
            BuildingConfig cfg,
            BlueprintManifest.Catalog catalog,
            TerrainGrid rawGrid
    ) {
        Map<Long, TerrainGrid.ColumnSample> terrainCache = new HashMap<>(65536);
        TerrainGrid grid = (x, z) -> terrainCache.computeIfAbsent(
                (((long) x) << 32) | (z & 0xFFFFFFFFL),
                k -> rawGrid.sample(x, z)
        );

        CompoundLayoutPlanner.PlannedCompound hqCompound = CompoundLayoutPlanner.plan(hq, mode, worldSeed, cfg, catalog, grid);
        int hqX = hq.x();
        int hqZ = hq.z();
        double hqMaxRadius = Math.max(
                Math.hypot(hqCompound.maxX() - hqX, hqCompound.maxZ() - hqZ),
                Math.hypot(hqCompound.minX() - hqX, hqCompound.minZ() - hqZ)
        );

        double citDist = Math.max(200.0, Math.hypot(citadel.x() - hqX, citadel.z() - hqZ));
        double citAngle = Math.atan2(citadel.z() - hqZ, citadel.x() - hqX);
        double fwX = Math.cos(citAngle);
        double fwZ = Math.sin(citAngle);
        double latX = -fwZ;
        double latZ = fwX;

        CompoundLayoutPlanner.PlannedGate primaryGate = hqCompound.gates().get(0);
        double bestDot = -Double.MAX_VALUE;
        for (CompoundLayoutPlanner.PlannedGate g : hqCompound.gates()) {
            double gx = g.centerX() - hqX;
            double gz = g.centerZ() - hqZ;
            double len = Math.hypot(gx, gz);
            if (len < 1e-4) continue;
            double dot = (gx / len) * fwX + (gz / len) * fwZ;
            if (dot > bestDot) {
                bestDot = dot;
                primaryGate = g;
            }
        }

        List<WorldBlueprintPlacement> externals = new ArrayList<>();
        List<int[]> keepouts = new ArrayList<>();
        int[] hqCompoundBox = new int[]{hqCompound.minX(), hqCompound.minZ(), hqCompound.maxX(), hqCompound.maxZ()};
        keepouts.add(hqCompoundBox);
        List<RoadNetworkPlanner.StationNode> stations = new ArrayList<>();

        // 1. HQ gates as root portals (depthTier = -1)
        for (CompoundLayoutPlanner.PlannedGate g : hqCompound.gates()) {
            if (mode == TerrainMode.SEA && !g.gateId().equals(primaryGate.gateId())) continue;
            stations.add(new RoadNetworkPlanner.StationNode(
                    g.gateId(),
                    g.centerX(),
                    Math.max(cfg.minCutY(), g.baseY() - 1),
                    g.centerZ(),
                    g.departX(),
                    g.departZ(),
                    true,
                    14,
                    -1,
                    -1
            ));
        }

        // Sea secondary gate harbor docks / carriers (zero ocean gap against ±14 gate aprons)
        if (mode == TerrainMode.SEA) {
            int dockIdx = 0;
            for (CompoundLayoutPlanner.PlannedGate g : hqCompound.gates()) {
                if (g.gateId().equals(primaryGate.gateId())) continue;
                String tpl = (dockIdx == 0) ? "parts/hq_sea_carrier" : "json/sea_pier_dock";
                BlueprintManifest.TemplateDef td = catalog.templates().get(tpl);
                int sx = td != null ? td.sizeX() : 15;
                int sy = td != null ? td.sizeY() : 7;
                int sz = td != null ? td.sizeZ() : 15;
                int gy = td != null ? td.groundY() : 0;
                boolean swapped = Math.floorMod(g.rotation(), 180) == 90;
                int rotSx = swapped ? sz : sx;
                int rotSz = swapped ? sx : sz;
                int ux = "east".equals(g.direction()) ? 1 : ("west".equals(g.direction()) ? -1 : 0);
                int uz = "south".equals(g.direction()) ? 1 : ("north".equals(g.direction()) ? -1 : 0);
                int ox = ux > 0 ? g.departX() : (ux < 0 ? g.departX() - rotSx + 1 : g.centerX() - rotSx / 2);
                int oz = uz > 0 ? g.departZ() : (uz < 0 ? g.departZ() - rotSz + 1 : g.centerZ() - rotSz / 2);
                int oy = (hqCompound.baseY() - 1) - gy;
                externals.add(new WorldBlueprintPlacement(
                        "sea_harbor_" + g.direction(),
                        "SEA_HARBOR",
                        tpl,
                        ox, oy, oz, g.rotation(), rotSx, sy, rotSz, true,
                        oy + gy
                ));
                keepouts.add(new int[]{ox - 4, oz - 4, ox + rotSx + 4, oz + rotSz + 4});
                dockIdx++;
            }
        }

        // 2. Enemy Citadel shell (depthTier = 5) — exact floorY single source of truth
        WorldBlueprintPlacement citPlace = makePlacement(
                "enemy_citadel_shell",
                "CITADEL_SHELL",
                "citadel/enemy_citadel_v2",
                citadel.x(), citadel.z(), 0,
                cfg, catalog, grid, false
        );
        externals.add(citPlace);
        keepouts.add(new int[]{citPlace.originX() - 8, citPlace.originZ() - 8,
                citPlace.originX() + citPlace.sizeX() + 8, citPlace.originZ() + citPlace.sizeZ() + 8});
        int[] citApp = facingApproach(citadel.x(), citadel.z(), citPlace.sizeX() / 2 + 4, citPlace.sizeZ() / 2 + 4, hqX, hqZ);
        stations.add(new RoadNetworkPlanner.StationNode(
                citPlace.id(), citadel.x(), citPlace.floorY(), citadel.z(),
                citApp[0], citApp[1], true, citPlace.sizeX() / 2 + 2, citPlace.sizeZ() / 2 + 2, -1, 5
        ));

        long rng = mix64(worldSeed ^ 0x517CC1B727220A95L ^ ((long) hqX * 0x9E37L) ^ ((long) citadel.x() * 0xBF58L));

        // Track all placed field centers for organic Poisson-Disk spacing (HQ & Citadel included)
        List<int[]> poissonCenters = new ArrayList<>();
        poissonCenters.add(new int[]{hqX, hqZ});
        poissonCenters.add(new int[]{citadel.x(), citadel.z()});

        // Shuffle friendly and enemy outpost template pools deterministically
        List<String> friendlyPool = new ArrayList<>(List.of(FRIENDLY_OUTPOST_TEMPLATES));
        rng = shuffleStrings(friendlyPool, rng);
        List<String> enemyPool = new ArrayList<>(List.of(ENEMY_OUTPOST_TEMPLATES));
        rng = shuffleStrings(enemyPool, rng);

        // 3. Organic Poisson-Disk Warfront Outposts (3 Friendly Vanguard depthTier=0 + 12 Enemy Frontline depthTier=1..4; lane=-1 -> Planar Gabriel graph)
        int friendlyCount = cfg.worldStructures().friendlyOutpostCount();
        int enemyCount = cfg.worldStructures().enemyOutpostCount();
        double minFriendlyFwd = hqMaxRadius + 155.0;
        double maxFriendlyFwd = Math.max(minFriendlyFwd + 140.0, Math.min(citDist * 0.27, citDist - 420.0));
        double minEnemyFwd = Math.max(maxFriendlyFwd + 130.0, citDist * 0.28);
        double maxEnemyFwd = Math.max(minEnemyFwd + 220.0, citDist - 190.0);

        for (int fIdx = 0; fIdx < friendlyCount; fIdx++) {
            int[] ideal = null;
            for (int radiusPass = 0; radiusPass < 3 && ideal == null; radiusPass++) {
                double minSep = 250.0 - radiusPass * 45.0;
                for (int attempt = 0; attempt < 48; attempt++) {
                    rng = mix64(rng);
                    double fwd = minFriendlyFwd + nextUnitDouble(rng) * (maxFriendlyFwd - minFriendlyFwd);
                    rng = mix64(rng);
                    double maxLat = Math.max(220.0, citDist * 0.26);
                    double lat = (nextUnitDouble(rng) * 2.0 - 1.0) * maxLat;
                    int candX = hqX + (int) Math.round(fwX * fwd + latX * lat);
                    int candZ = hqZ + (int) Math.round(fwZ * fwd + latZ * lat);
                    if (passesPoisson(candX, candZ, minSep, poissonCenters)) {
                        ideal = new int[]{candX, candZ};
                        break;
                    }
                }
            }
            if (ideal == null) {
                rng = mix64(rng);
                double fwd = 0.5 * (minFriendlyFwd + maxFriendlyFwd);
                double lat = ((fIdx - (friendlyCount - 1) * 0.5) * 220.0) + (nextUnitDouble(rng) - 0.5) * 140.0;
                ideal = new int[]{hqX + (int) Math.round(fwX * fwd + latX * lat), hqZ + (int) Math.round(fwZ * fwd + latZ * lat)};
            }
            int[] pos = findBestNonOverlappingSpot(ideal[0], ideal[1], 44, keepouts, mode, grid);
            poissonCenters.add(pos);

            String tpl = friendlyPool.get(fIdx % friendlyPool.size());
            if (!catalog.templates().containsKey(tpl)) {
                tpl = "outposts/friendly_universal_t1";
            }
            rng = mix64(rng);
            int rot = (((int) Math.floorMod((long) Math.round(Math.toDegrees(citAngle) / 90.0) + (nextUnitDouble(rng) < 0.35 ? 1 : 0), 4)) * 90) % 360;
            WorldBlueprintPlacement p = makePlacement("outpost_friendly_" + fIdx, "OUTPOST_FRIENDLY", tpl, pos[0], pos[1], rot, cfg, catalog, grid, false);
            externals.add(p);
            keepouts.add(new int[]{p.originX() - 6, p.originZ() - 6,
                    p.originX() + p.sizeX() + 6, p.originZ() + p.sizeZ() + 6});
            int[] app = facingApproach(pos[0], pos[1], p.sizeX() / 2 + 3, p.sizeZ() / 2 + 3, hqX, hqZ);
            stations.add(new RoadNetworkPlanner.StationNode(
                    p.id(), pos[0], p.floorY(), pos[1],
                    app[0], app[1], true, p.sizeX() / 2 + 2, p.sizeZ() / 2 + 2, -1, 0
            ));
        }

        for (int eIdx = 0; eIdx < enemyCount; eIdx++) {
            double bandCenter = (eIdx + 0.5) / Math.max(1, enemyCount);
            int[] ideal = null;
            for (int radiusPass = 0; radiusPass < 3 && ideal == null; radiusPass++) {
                double minSep = 265.0 - radiusPass * 45.0;
                for (int attempt = 0; attempt < 56; attempt++) {
                    rng = mix64(rng);
                    // Broad overlapping depth distribution instead of stiff grid rows
                    double uFwd = Math.max(0.0, Math.min(1.0, bandCenter + (nextUnitDouble(rng) - 0.5) * 0.28));
                    double fwd = minEnemyFwd + uFwd * (maxEnemyFwd - minEnemyFwd);
                    double envelopeLat = Math.max(260.0, citDist * (0.18 + 0.19 * Math.sin(uFwd * Math.PI)));
                    rng = mix64(rng);
                    double lat = (nextUnitDouble(rng) * 2.0 - 1.0) * envelopeLat;
                    int candX = hqX + (int) Math.round(fwX * fwd + latX * lat);
                    int candZ = hqZ + (int) Math.round(fwZ * fwd + latZ * lat);
                    if (passesPoisson(candX, candZ, minSep, poissonCenters)) {
                        ideal = new int[]{candX, candZ};
                        break;
                    }
                }
            }
            if (ideal == null) {
                rng = mix64(rng);
                double fwd = minEnemyFwd + bandCenter * (maxEnemyFwd - minEnemyFwd);
                double lat = (nextUnitDouble(rng) * 2.0 - 1.0) * citDist * 0.30;
                ideal = new int[]{hqX + (int) Math.round(fwX * fwd + latX * lat), hqZ + (int) Math.round(fwZ * fwd + latZ * lat)};
            }
            int[] pos = findBestNonOverlappingSpot(ideal[0], ideal[1], 44, keepouts, mode, grid);
            poissonCenters.add(pos);

            double actualFwd = (pos[0] - hqX) * fwX + (pos[1] - hqZ) * fwZ;
            double fwdFrac = Math.max(0.0, Math.min(0.999, (actualFwd - minEnemyFwd) / Math.max(1.0, maxEnemyFwd - minEnemyFwd)));
            int depthTier = 1 + (int) Math.floor(fwdFrac * 4.0);

            String tpl = enemyPool.get(eIdx % enemyPool.size());
            if (!catalog.templates().containsKey(tpl)) {
                tpl = "outposts/enemy_universal_t1";
            }
            rng = mix64(rng);
            int rot = (((int) Math.floorMod((long) Math.round(Math.toDegrees(citAngle) / 90.0) + Math.floorMod(rng, 4), 4)) * 90) % 360;
            WorldBlueprintPlacement p = makePlacement("outpost_enemy_" + eIdx, "OUTPOST_ENEMY", tpl, pos[0], pos[1], rot, cfg, catalog, grid, false);
            externals.add(p);
            keepouts.add(new int[]{p.originX() - 6, p.originZ() - 6,
                    p.originX() + p.sizeX() + 6, p.originZ() + p.sizeZ() + 6});
            int[] app = facingApproach(pos[0], pos[1], p.sizeX() / 2 + 3, p.sizeZ() / 2 + 3, hqX, hqZ);
            stations.add(new RoadNetworkPlanner.StationNode(
                    p.id(), pos[0], p.floorY(), pos[1],
                    app[0], app[1], true, p.sizeX() / 2 + 2, p.sizeZ() / 2 + 2, -1, depthTier
            ));
        }

        // 4. Independent Wilderness POIs (4 shuffled landmarks: bridge_checkpoint removed; mine & radar connect 1 T2 spur, dropship & hive are pure wild exploration)
        record PoiCandidateSpec(String tpl, boolean connectRoad) {}
        List<PoiCandidateSpec> poiPool = new ArrayList<>();
        for (String cTpl : POI_CONNECTED_TEMPLATES) poiPool.add(new PoiCandidateSpec(cTpl, true));
        for (String wTpl : POI_WILD_TEMPLATES) poiPool.add(new PoiCandidateSpec(wTpl, false));
        for (int i = poiPool.size() - 1; i > 0; i--) {
            rng = mix64(rng);
            int j = (int) Math.floorMod(rng, i + 1);
            PoiCandidateSpec tmp = poiPool.get(i);
            poiPool.set(i, poiPool.get(j));
            poiPool.set(j, tmp);
        }

        int poiCount = cfg.worldStructures().poiCount();
        double poiMinFwd = hqMaxRadius + 170.0;
        double poiMaxFwd = Math.max(poiMinFwd + 240.0, citDist - 190.0);
        for (int i = 0; i < poiCount; i++) {
            PoiCandidateSpec spec = poiPool.get(i % poiPool.size());
            int[] ideal = null;
            for (int radiusPass = 0; radiusPass < 3 && ideal == null; radiusPass++) {
                double minSep = 300.0 - radiusPass * 45.0;
                for (int attempt = 0; attempt < 48; attempt++) {
                    rng = mix64(rng);
                    double fwd = poiMinFwd + nextUnitDouble(rng) * (poiMaxFwd - poiMinFwd);
                    rng = mix64(rng);
                    double sideSign = nextUnitDouble(rng) < 0.5 ? 1.0 : -1.0;
                    rng = mix64(rng);
                    double bandMin = spec.connectRoad() ? citDist * 0.24 : citDist * 0.28;
                    double bandSpan = spec.connectRoad() ? citDist * 0.16 : citDist * 0.20;
                    double lat = sideSign * (bandMin + nextUnitDouble(rng) * bandSpan);
                    int candX = hqX + (int) Math.round(fwX * fwd + latX * lat);
                    int candZ = hqZ + (int) Math.round(fwZ * fwd + latZ * lat);
                    if (passesPoisson(candX, candZ, minSep, poissonCenters)) {
                        ideal = new int[]{candX, candZ};
                        break;
                    }
                }
            }
            if (ideal == null) {
                rng = mix64(rng);
                double fwd = poiMinFwd + nextUnitDouble(rng) * (poiMaxFwd - poiMinFwd);
                double lat = (i % 2 == 0 ? 1.0 : -1.0) * citDist * 0.36;
                ideal = new int[]{hqX + (int) Math.round(fwX * fwd + latX * lat), hqZ + (int) Math.round(fwZ * fwd + latZ * lat)};
            }
            BlueprintManifest.TemplateDef poiTpl = catalog.templates().get(spec.tpl());
            TerrainMode poiSiteMode = (poiTpl != null && poiTpl.groundY() > 0) ? TerrainMode.PLAINS : mode;
            int[] pos = findBestNonOverlappingSpot(ideal[0], ideal[1], 38, keepouts, poiSiteMode, grid);
            poissonCenters.add(pos);
            BlueprintManifest.SocketDef roadSock = findRoadSocket(poiTpl);
            int rot;
            if (spec.connectRoad() && roadSock != null) {
                int targetX = hqX, targetZ = hqZ;
                double bestStDist = Double.MAX_VALUE;
                for (RoadNetworkPlanner.StationNode st : stations) {
                    double sd = Math.hypot(st.x() - pos[0], st.z() - pos[1]);
                    if (sd < bestStDist) {
                        bestStDist = sd;
                        targetX = st.x();
                        targetZ = st.z();
                    }
                }
                rot = pickRotationFacingTarget(roadSock.face(), targetX - pos[0], targetZ - pos[1]);
            } else {
                rng = mix64(rng);
                rot = (int) Math.floorMod(rng, 4) * 90;
            }
            WorldBlueprintPlacement p = makePlacement("poi_" + i, "POI", spec.tpl(), pos[0], pos[1], rot, cfg, catalog, grid, false);
            externals.add(p);
            keepouts.add(new int[]{p.originX() - 6, p.originZ() - 6,
                    p.originX() + p.sizeX() + 6, p.originZ() + p.sizeZ() + 6});
            if (spec.connectRoad()) {
                int[] app;
                if (roadSock != null && poiTpl != null) {
                    int[] rXZ = rotateLocalXZ(roadSock.posX(), roadSock.posZ(), poiTpl.sizeX(), poiTpl.sizeZ(), rot);
                    int[] dir = rotatedFaceVec(roadSock.face(), rot);
                    int sockWX = p.originX() + rXZ[0];
                    int sockWZ = p.originZ() + rXZ[1];
                    int ax = dir[0] > 0 ? p.originX() + p.sizeX()
                            : (dir[0] < 0 ? p.originX() - 1 : sockWX);
                    int az = dir[1] > 0 ? p.originZ() + p.sizeZ()
                            : (dir[1] < 0 ? p.originZ() - 1 : sockWZ);
                    app = new int[]{ax, az};
                } else {
                    app = facingApproach(pos[0], pos[1], p.sizeX() / 2 + 3, p.sizeZ() / 2 + 3, hqX, hqZ);
                }
                stations.add(new RoadNetworkPlanner.StationNode(
                        p.id(), pos[0], p.floorY(), pos[1],
                        app[0], app[1], false, p.sizeX() / 2 + 2, p.sizeZ() / 2 + 2, -1, -2
                ));
            }
        }

        // 5. 5-Stage Engineering Road Network
        List<RoadNetworkPlanner.RoadSegmentSpec> roadSegs = RoadNetworkPlanner.planNetwork(
                stations, hqX, hqZ, hqCompoundBox, keepouts, cfg, grid
        );

        return new PlannedWorld(
                hqCompound,
                Collections.unmodifiableList(externals),
                Collections.unmodifiableList(roadSegs),
                primaryGate
        );
    }

    private static WorldBlueprintPlacement makePlacement(
            String id, String kind, String tplId, int cx, int cz, int rot,
            BuildingConfig cfg, BlueprintManifest.Catalog catalog, TerrainGrid grid, boolean immediate
    ) {
        BlueprintManifest.TemplateDef td = catalog.templates().get(tplId);
        int sx = td != null ? td.sizeX() : 25;
        int sy = td != null ? td.sizeY() : 14;
        int sz = td != null ? td.sizeZ() : 25;
        int gy = td != null ? td.groundY() : 0;
        boolean swapped = Math.floorMod(rot, 180) == 90;
        int rotSx = swapped ? sz : sx;
        int rotSz = swapped ? sx : sz;
        TerrainGrid.ColumnSample col = grid.sample(cx, cz);
        int surfY = col.isWater() ? Math.max(cfg.seaDeckY(), cfg.minCutY() + 2) : Math.max(cfg.minCutY() + 2, col.surfaceY());
        int ox = cx - rotSx / 2;
        int oz = cz - rotSz / 2;
        int oy = (surfY - 1) - gy;
        int floorY = Math.max(cfg.minWritableY(), oy + gy);
        return new WorldBlueprintPlacement(id, kind, tplId, ox, oy, oz, rot, rotSx, sy, rotSz, immediate, floorY);
    }

    /**
     * Searches expanding rings around (idealX, idealZ) for a non-overlapping dry land spot.
     * Even if SEA mode is active, avoids overlaps while allowing ocean bases where mainland is absent.
     */
    private static int[] findBestNonOverlappingSpot(
            int idealX, int idealZ, int padRadius,
            List<int[]> keepouts, TerrainMode mode, TerrainGrid grid
    ) {
        int bestX = idealX;
        int bestZ = idealZ;
        double bestPenalty = Double.MAX_VALUE;

        int[] radii = {0, 32, 64, 96, 136, 184};
        for (int rIdx = 0; rIdx < radii.length; rIdx++) {
            int rad = radii[rIdx];
            int samples = rad == 0 ? 1 : 12;
            for (int s = 0; s < samples; s++) {
                double ang = (Math.PI * 2.0 * s) / samples;
                int cx = idealX + (int) Math.round(Math.cos(ang) * rad);
                int cz = idealZ + (int) Math.round(Math.sin(ang) * rad);
                boolean overlap = false;
                for (int[] k : keepouts) {
                    if (cx + padRadius >= k[0] && cx - padRadius <= k[2]
                            && cz + padRadius >= k[1] && cz - padRadius <= k[3]) {
                        overlap = true;
                        break;
                    }
                }
                if (overlap) continue;

                TerrainGrid.ColumnSample col = grid.sample(cx, cz);
                boolean edgeWater = grid.sample(cx + 16, cz).isWater()
                        || grid.sample(cx - 16, cz).isWater()
                        || grid.sample(cx, cz + 16).isWater()
                        || grid.sample(cx, cz - 16).isWater();
                double waterPenalty = col.isWater() ? (mode == TerrainMode.SEA ? 20.0 : 5000.0) : (edgeWater ? 40.0 : 0.0);
                double depthPenalty = col.surfaceY() < 53 ? 800.0 : 0.0;
                double distPenalty = rad * 0.6;
                double pen = waterPenalty + depthPenalty + distPenalty;

                if (!col.isWater() && !edgeWater && col.surfaceY() >= 54 && rad <= 64) {
                    return new int[]{cx, cz};
                }
                if (pen < bestPenalty) {
                    bestPenalty = pen;
                    bestX = cx;
                    bestZ = cz;
                }
            }
        }
        return new int[]{bestX, bestZ};
    }

    private static boolean passesPoisson(int x, int z, double minDist, List<int[]> existing) {
        double minSq = minDist * minDist;
        for (int[] p : existing) {
            double dx = x - p[0];
            double dz = z - p[1];
            if (dx * dx + dz * dz < minSq) {
                return false;
            }
        }
        return true;
    }

    private static long shuffleStrings(List<String> list, long rng) {
        for (int i = list.size() - 1; i > 0; i--) {
            rng = mix64(rng);
            int j = (int) Math.floorMod(rng, i + 1);
            String tmp = list.get(i);
            list.set(i, list.get(j));
            list.set(j, tmp);
        }
        return rng;
    }

    static BlueprintManifest.SocketDef findRoadSocket(BlueprintManifest.TemplateDef td) {
        if (td == null || td.sockets() == null) return null;
        for (BlueprintManifest.SocketDef sk : td.sockets()) {
            if ("road".equalsIgnoreCase(sk.socketType())) return sk;
        }
        return null;
    }

    static int[] rotatedFaceVec(String face, int rotDeg) {
        int fx = 0, fz = 1;
        String f = face == null ? "south" : face.toLowerCase(java.util.Locale.ROOT);
        switch (f) {
            case "north" -> { fx = 0; fz = -1; }
            case "east" -> { fx = 1; fz = 0; }
            case "south" -> { fx = 0; fz = 1; }
            case "west" -> { fx = -1; fz = 0; }
            default -> { fx = 0; fz = 1; }
        }
        int steps = Math.floorMod(Math.round(rotDeg / 90.0f), 4);
        for (int s = 0; s < steps; s++) {
            int nx = -fz;
            int nz = fx;
            fx = nx;
            fz = nz;
        }
        return new int[]{fx, fz};
    }

    private static int pickRotationFacingTarget(String baseFace, int dx, int dz) {
        int bestRot = 0;
        double bestDot = -Double.MAX_VALUE;
        for (int rot : new int[]{0, 90, 180, 270}) {
            int[] v = rotatedFaceVec(baseFace, rot);
            double dot = v[0] * (double) dx + v[1] * (double) dz;
            if (dot > bestDot) {
                bestDot = dot;
                bestRot = rot;
            }
        }
        return bestRot;
    }

    static int[] rotateLocalXZ(int lx, int lz, int sx, int sz, int rotDeg) {
        int steps = Math.floorMod(Math.round(rotDeg / 90.0f), 4);
        return switch (steps) {
            case 1 -> new int[]{sz - 1 - lz, lx};
            case 2 -> new int[]{sx - 1 - lx, sz - 1 - lz};
            case 3 -> new int[]{lz, sx - 1 - lx};
            default -> new int[]{lx, lz};
        };
    }

    private static int[] facingApproach(int cx, int cz, int rx, int rz, int targetX, int targetZ) {
        int dx = targetX - cx;
        int dz = targetZ - cz;
        if (Math.abs(dx) >= Math.abs(dz)) {
            return new int[]{cx + (dx >= 0 ? rx : -rx), cz};
        }
        return new int[]{cx, cz + (dz >= 0 ? rz : -rz)};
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
