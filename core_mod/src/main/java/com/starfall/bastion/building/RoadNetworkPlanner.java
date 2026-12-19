package com.starfall.bastion.building;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 5-Stage Physical Engineering Road Engine + Shared Geometry Helpers (Pure Java):
 * Stage 1: Layered 3-Lane Warfront Graph (HQ Gates -> L/C/R Depth Tiers -> Citadel + 1-2 POI T2 spurs),
 *          or MST/multi-connected fallback for ad-hoc test networks.
 * Stage 2: Bounded 16m Weighted Terrain A* (avoids water/cliffs/keepouts, hugs valley & ridge contours)
 *          -> smooth splines -> bridges/7-high tunnels -> hard <= 2:10 (1:5) slope limit pinned to exact station floorY.
 * Stage 3: Global 3D Crossing & Junction Detection (marks BIT_JUNCTION across intersecting lanes/tunnels so
 *          no tunnel sidewalls or bridge fences ever bisect another lane; no mid-air severed stubs).
 * Stage 4: Single-pass 2D distance-field Ribbon rasterization (zero diagonal holes, zero seam barricades, half-slabs).
 * Stage 5: T1..T5 modular visual upgrade tiers (starting at T1 on preserved 9w/7w roadbeds).
 */
public final class RoadNetworkPlanner {
    public static final int BIT_BRIDGE = 1;
    public static final int BIT_TUNNEL = 2;
    public static final int BIT_OVERPASS = 4;
    public static final int BIT_JUNCTION = 8;
    public static final int BIT_RAMP_SLAB = 16;
    public static final int BIT_UNDERPASS = 32;
    public static final int BIT_SEAM_START = 64;
    public static final int BIT_SEAM_END = 128;
    public static final int BIT_SEAM_TANGENT = 256;

    private static int packSeamTangent(int dx, int dz) {
        int cdx = Math.max(-15, Math.min(15, dx));
        int cdz = Math.max(-15, Math.min(15, dz));
        if (cdx == 0 && cdz == 0) return 0;
        return BIT_SEAM_TANGENT | (((cdx + 16) & 0x3F) << 9) | (((cdz + 16) & 0x3F) << 15);
    }

    private static int unpackSeamDx(int fl) {
        return ((fl >>> 9) & 0x3F) - 16;
    }

    private static int unpackSeamDz(int fl) {
        return ((fl >>> 15) & 0x3F) - 16;
    }

    public record StationNode(
            String id,
            int x,
            int y,
            int z,
            int departX,
            int departZ,
            boolean strategic,
            int halfKeepoutX,
            int halfKeepoutZ,
            int lane,
            int depthTier
    ) {
        public StationNode(
                String id, int x, int y, int z, int departX, int departZ, boolean strategic, int halfKeepout, int lane, int depthTier
        ) {
            this(id, x, y, z, departX, departZ, strategic, halfKeepout, halfKeepout, lane, depthTier);
        }

        public StationNode(
                String id, int x, int y, int z, int departX, int departZ, boolean strategic, int halfKeepout
        ) {
            this(id, x, y, z, departX, departZ, strategic, halfKeepout, halfKeepout, -1, -1);
        }

        public int halfKeepout() {
            return Math.max(halfKeepoutX, halfKeepoutZ);
        }
    }

    public record RoadSegmentSpec(
            String id,
            int roadTier,
            int width,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            double distanceFromHq,
            boolean immediateMaterialize,
            List<int[]> centerlineXZ
    ) {}

    public record RoadTierStyle(
            String surface,
            String altSurface,
            String slab,
            String curb,
            String centerLine,
            String tunnelWall,
            boolean hasCenterLine,
            boolean hasLights,
            int lightInterval,
            boolean beaconAccent
    ) {}

    public record Vec2d(double x, double z) {}

    private static final class PlannedRoute {
        final String id;
        final int width;
        final boolean strategic;
        final List<int[]> xz;
        final int[] y;
        final int[] flags;
        final Set<Integer> stationPins;

        PlannedRoute(String id, int width, boolean strategic, List<int[]> xz, int[] y, int[] flags, Set<Integer> stationPins) {
            this.id = id;
            this.width = width;
            this.strategic = strategic;
            this.xz = xz;
            this.y = y;
            this.flags = flags;
            this.stationPins = stationPins != null ? new HashSet<>(stationPins) : new HashSet<>();
        }
    }

    private RoadNetworkPlanner() {}

    public static RoadTierStyle styleForTier(int tier) {
        return switch (Math.max(1, Math.min(5, tier))) {
            case 1 -> new RoadTierStyle(
                    "minecraft:gravel",
                    "minecraft:coarse_dirt",
                    "minecraft:cobblestone_slab[type=bottom]",
                    "minecraft:cobblestone",
                    "minecraft:gravel",
                    "minecraft:stone_bricks",
                    false, false, 16, false
            );
            case 2 -> new RoadTierStyle(
                    "minecraft:light_gray_concrete",
                    "minecraft:stone_bricks",
                    "minecraft:stone_brick_slab[type=bottom]",
                    "minecraft:stone_bricks",
                    "minecraft:andesite",
                    "minecraft:deepslate_bricks",
                    false, false, 14, false
            );
            case 3 -> new RoadTierStyle(
                    "minecraft:polished_deepslate",
                    "minecraft:polished_deepslate",
                    "minecraft:deepslate_tile_slab[type=bottom]",
                    "ae2:sky_stone_brick",
                    "chipped:hazard_yellow_concrete",
                    "create:cut_deepslate_bricks",
                    true, true, 14, false
            );
            case 4 -> new RoadTierStyle(
                    "factory_blocks:large_plating",
                    "minecraft:polished_deepslate",
                    "minecraft:deepslate_tile_slab[type=bottom]",
                    "create:industrial_iron_block",
                    "chipped:hazard_yellow_concrete",
                    "create:cut_deepslate_bricks",
                    true, true, 10, false
            );
            default -> new RoadTierStyle(
                    "factory_blocks:large_plating",
                    "ae2:sky_stone_brick",
                    "minecraft:deepslate_tile_slab[type=bottom]",
                    "create:industrial_iron_block",
                    "chipped:hazard_yellow_concrete",
                    "ae2:sky_stone_brick",
                    true, true, 8, true
            );
        };
    }

    // =========================================================================
    // STAGE 1-3: Full Network Planning
    // =========================================================================

    public static List<RoadSegmentSpec> planNetwork(
            List<StationNode> stations,
            int hqX,
            int hqZ,
            int[] hqCompoundBoxXZ,
            List<int[]> keepoutBoxesXZ,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        if (stations == null || stations.size() < 2) return List.of();

        List<StationNode> strategic = new ArrayList<>();
        List<StationNode> pois = new ArrayList<>();
        for (StationNode s : stations) {
            if (s.strategic()) strategic.add(s);
            else pois.add(s);
        }

        List<StationNode> orderedStations = new ArrayList<>(strategic.size() + pois.size());
        orderedStations.addAll(strategic);
        orderedStations.addAll(pois);

        boolean hasWarfrontGraph = strategic.stream().anyMatch(s -> s.depthTier() >= 0);
        List<int[]> edges = hasWarfrontGraph
                ? buildPlanarWarfrontGraph(strategic, pois, hqCompoundBoxXZ, grid)
                : buildMultiConnectedGraph(strategic, pois, hqCompoundBoxXZ, grid);

        List<PlannedRoute> routes = new ArrayList<>(edges.size());
        int routeSeq = 0;

        for (int[] edge : edges) {
            StationNode a = orderedStations.get(edge[0]);
            StationNode b = orderedStations.get(edge[1]);
            boolean isStrategicEdge = a.strategic() && b.strategic();
            int width = isStrategicEdge ? cfg.roads().externalT1Width() : cfg.roads().externalT2Width();
            String rId = (isStrategicEdge ? "road_t1_" : "road_t2_") + (routeSeq++);
            PlannedRoute route = buildSingleEngineeringRoute(rId, a, b, width, isStrategicEdge, keepoutBoxesXZ, cfg, grid);
            if (route != null && route.xz.size() >= 4) {
                routes.add(route);
            }
        }

        // Prioritize T1 strategic highways before T2 spurs
        routes.sort((r1, r2) -> {
            if (r1.strategic != r2.strategic) return r1.strategic ? -1 : 1;
            return Integer.compare(r1.xz.size(), r2.xz.size());
        });

        resolveNetworkCrossingsAndJunctions(routes, cfg, grid);
        return sliceRoutesIntoSegments(routes, hqX, hqZ, hqCompoundBoxXZ, cfg, grid);
    }

    /**
     * Convenience wrapper matching pairwise segment planning (applies Stages 2 + 4 cleanly).
     */
    public static List<RoadSegmentSpec> planRoadSegments(
            String prefix,
            int visualTier,
            int width,
            int startX,
            int startZ,
            int endX,
            int endZ,
            int hqX,
            int hqZ,
            int immediateRadius,
            List<int[]> keepoutBoxesXZ,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        int startY = Math.max(cfg.minCutY(), grid.sample(startX, startZ).surfaceY() - 1);
        int endY = Math.max(cfg.minCutY(), grid.sample(endX, endZ).surfaceY() - 1);
        StationNode a = new StationNode("start", startX, startY, startZ, startX, startZ, width >= cfg.roads().externalT1Width(), 2);
        StationNode b = new StationNode("end", endX, endY, endZ, endX, endZ, width >= cfg.roads().externalT1Width(), 2);
        PlannedRoute route = buildSingleEngineeringRoute(prefix, a, b, width, true, keepoutBoxesXZ, cfg, grid);
        if (route == null || route.xz.isEmpty()) return List.of();
        markRampSlabFlags(route.y, route.flags);
        return sliceSingleRoute(prefix, visualTier, route, hqX, hqZ, null, immediateRadius, cfg, grid);
    }

    /**
     * Planar Organic Warfront Topology (Gabriel / Constrained Non-Crossing Delaunay + HQ Vanguard):
     * - Front/flank HQ gates -> Friendly vanguard (depthTier == 0) without HQ wrap-around
     * - Prim MST + Gabriel Graph + degree 2..3 planar augmentation across field stations (zero crossing edges)
     * - Connected POIs (mine & radar lab) -> 1 nearest non-crossing T2 tactical spur
     */
    private static List<int[]> buildPlanarWarfrontGraph(
            List<StationNode> strategic,
            List<StationNode> pois,
            int[] hqBoxXZ,
            TerrainGrid grid
    ) {
        int ns = strategic.size();
        List<int[]> edges = new ArrayList<>();
        Set<Long> keys = new HashSet<>();
        int[] degree = new int[ns];

        List<Integer> gates = new ArrayList<>();
        List<Integer> vanguards = new ArrayList<>();
        List<Integer> fieldNodes = new ArrayList<>();
        int citadelIdx = -1;

        for (int i = 0; i < ns; i++) {
            StationNode s = strategic.get(i);
            if (s.depthTier() == -1 && s.id().startsWith("gate_")) {
                gates.add(i);
            } else {
                fieldNodes.add(i);
                if (s.depthTier() == 0) {
                    vanguards.add(i);
                } else if (s.depthTier() >= 5 || "enemy_citadel_shell".equals(s.id())) {
                    citadelIdx = i;
                }
            }
        }
        if (fieldNodes.isEmpty()) {
            return buildMultiConnectedGraph(strategic, pois, hqBoxXZ, grid);
        }

        // Compute scale distance for edge capping
        int hqCx = (hqBoxXZ != null && hqBoxXZ.length >= 4) ? (hqBoxXZ[0] + hqBoxXZ[2]) / 2 : 0;
        int hqCz = (hqBoxXZ != null && hqBoxXZ.length >= 4) ? (hqBoxXZ[1] + hqBoxXZ[3]) / 2 : 0;
        double citDist = citadelIdx >= 0
                ? Math.hypot(strategic.get(citadelIdx).x() - hqCx, strategic.get(citadelIdx).z() - hqCz)
                : 1200.0;

        // 1. Connect each Vanguard (depthTier == 0) to its closest front/flank HQ gate without intersecting HQ walls
        List<Integer> gateTargets = vanguards.isEmpty() ? fieldNodes : vanguards;
        for (int vIdx : gateTargets) {
            if (vanguards.isEmpty() && gates.size() > 0 && degree[vIdx] > 0) continue;
            StationNode v = strategic.get(vIdx);
            int bestG = -1;
            double bestC = Double.MAX_VALUE;
            for (int gIdx : gates) {
                StationNode gate = strategic.get(gIdx);
                if (segmentHitsBox(gate.departX(), gate.departZ(), v.departX(), v.departZ(), hqBoxXZ, 2)) continue;
                if (edgesCrossAny(edges, strategic, gIdx, vIdx)) continue;
                double c = weightedEdgeCost(gate, v, hqBoxXZ, grid);
                if (c < bestC) {
                    bestC = c;
                    bestG = gIdx;
                }
            }
            if (bestG >= 0) {
                addEdge(edges, keys, degree, bestG, vIdx);
            }
        }
        // Connect remaining front-facing unlinked HQ gates to nearest unblocked vanguard
        for (int gIdx : gates) {
            if (degree[gIdx] > 0) continue;
            StationNode gate = strategic.get(gIdx);
            int bestV = -1;
            double bestD = Double.MAX_VALUE;
            for (int vIdx : gateTargets) {
                StationNode v = strategic.get(vIdx);
                if (segmentHitsBox(gate.departX(), gate.departZ(), v.departX(), v.departZ(), hqBoxXZ, 2)) continue;
                if (edgesCrossAny(edges, strategic, gIdx, vIdx)) continue;
                double d = Math.hypot(v.x() - gate.x(), v.z() - gate.z());
                if (d < bestD) {
                    bestD = d;
                    bestV = vIdx;
                }
            }
            if (bestV >= 0) {
                addEdge(edges, keys, degree, gIdx, bestV);
            }
        }

        // 2. Prim MST over all field nodes (outposts + Citadel) guaranteeing 100% single connected component
        int nf = fieldNodes.size();
        boolean[] inTree = new boolean[nf];
        inTree[0] = true;
        int treeCount = 1;
        while (treeCount < nf) {
            int bestU = -1;
            int bestV = -1;
            double bestCost = Double.MAX_VALUE;
            for (int a = 0; a < nf; a++) {
                if (!inTree[a]) continue;
                int uIdx = fieldNodes.get(a);
                for (int b = 0; b < nf; b++) {
                    if (inTree[b]) continue;
                    int vIdx = fieldNodes.get(b);
                    double c = weightedEdgeCost(strategic.get(uIdx), strategic.get(vIdx), hqBoxXZ, grid);
                    if (edgesCrossAny(edges, strategic, uIdx, vIdx)) c += 25000.0;
                    if (c < bestCost) {
                        bestCost = c;
                        bestU = a;
                        bestV = b;
                    }
                }
            }
            if (bestU < 0) break;
            inTree[bestV] = true;
            treeCount++;
            addEdge(edges, keys, degree, fieldNodes.get(bestU), fieldNodes.get(bestV));
        }

        // 3. Planar Gabriel Graph edges among field nodes (mathematically zero crossings in Euclidean plane)
        double maxGabrielLen = Math.max(800.0, citDist * 0.55);
        List<int[]> gabrielCands = new ArrayList<>();
        for (int a = 0; a < nf; a++) {
            int uIdx = fieldNodes.get(a);
            StationNode u = strategic.get(uIdx);
            for (int b = a + 1; b < nf; b++) {
                int vIdx = fieldNodes.get(b);
                long ek = (((long) Math.min(uIdx, vIdx)) << 16) | Math.max(uIdx, vIdx);
                if (keys.contains(ek)) continue;
                StationNode v = strategic.get(vIdx);
                if (segmentHitsBox(u.departX(), u.departZ(), v.departX(), v.departZ(), hqBoxXZ, 4)) continue;
                double d = Math.hypot(v.x() - u.x(), v.z() - u.z());
                if (d > maxGabrielLen) continue;
                double midX = 0.5 * (u.x() + v.x());
                double midZ = 0.5 * (u.z() + v.z());
                double halfR2 = (d * 0.5) * (d * 0.5);
                boolean emptyDisk = true;
                for (int wIdx : fieldNodes) {
                    if (wIdx == uIdx || wIdx == vIdx) continue;
                    StationNode w = strategic.get(wIdx);
                    double dw2 = (w.x() - midX) * (w.x() - midX) + (w.z() - midZ) * (w.z() - midZ);
                    if (dw2 < halfR2 - 1e-3) {
                        emptyDisk = false;
                        break;
                    }
                }
                if (emptyDisk) {
                    gabrielCands.add(new int[]{uIdx, vIdx, (int) Math.round(d)});
                }
            }
        }
        gabrielCands.sort(Comparator.comparingInt(c -> c[2]));
        for (int[] cand : gabrielCands) {
            int u = cand[0], v = cand[1];
            if (!edgesCrossAny(edges, strategic, u, v) && angleOkForExistingEdges(u, v, strategic, edges, 24.0)) {
                addEdge(edges, keys, degree, u, v);
            }
        }

        // 4. Non-crossing degree augmentation so every station reaches >=2..3 clean connections without overlaps
        List<int[]> augCands = new ArrayList<>();
        for (int a = 0; a < nf; a++) {
            int uIdx = fieldNodes.get(a);
            StationNode u = strategic.get(uIdx);
            for (int b = a + 1; b < nf; b++) {
                int vIdx = fieldNodes.get(b);
                long ek = (((long) Math.min(uIdx, vIdx)) << 16) | Math.max(uIdx, vIdx);
                if (keys.contains(ek)) continue;
                StationNode v = strategic.get(vIdx);
                if (segmentHitsBox(u.departX(), u.departZ(), v.departX(), v.departZ(), hqBoxXZ, 4)) continue;
                double d = Math.hypot(v.x() - u.x(), v.z() - u.z());
                if (d <= maxGabrielLen * 1.25) {
                    augCands.add(new int[]{uIdx, vIdx, (int) Math.round(d)});
                }
            }
        }
        augCands.sort(Comparator.comparingInt(c -> c[2]));
        for (int pass = 0; pass < 2; pass++) {
            int targetDeg = pass == 0 ? 2 : 3;
            double minAng = pass == 0 ? 22.0 : 28.0;
            for (int[] cand : augCands) {
                int u = cand[0], v = cand[1];
                if (degree[u] >= targetDeg && degree[v] >= targetDeg) continue;
                if (pass == 1 && (degree[u] >= 3 || degree[v] >= 3)) continue;
                if (!edgesCrossAny(edges, strategic, u, v) && angleOkForExistingEdges(u, v, strategic, edges, minAng)) {
                    addEdge(edges, keys, degree, u, v);
                }
            }
        }

        // 5. Connected POIs -> 1 clean non-crossing T2 spur to nearest field station
        for (int pIdx = 0; pIdx < pois.size(); pIdx++) {
            int globalP = ns + pIdx;
            StationNode poi = pois.get(pIdx);
            List<int[]> poiCands = new ArrayList<>();
            for (int stIdx : fieldNodes) {
                StationNode st = strategic.get(stIdx);
                if (segmentHitsBox(poi.x(), poi.z(), st.x(), st.z(), hqBoxXZ, 4)) continue;
                poiCands.add(new int[]{stIdx, (int) Math.round(Math.hypot(st.x() - poi.x(), st.z() - poi.z()))});
            }
            poiCands.sort(Comparator.comparingInt(c -> c[1]));
            int chosen = -1;
            for (int[] pc : poiCands) {
                StationNode st = strategic.get(pc[0]);
                boolean crosses = false;
                for (int[] e : edges) {
                    if (e[0] >= ns || e[1] >= ns) continue;
                    if (e[0] == pc[0] || e[1] == pc[0]) continue;
                    StationNode ea = strategic.get(e[0]);
                    StationNode eb = strategic.get(e[1]);
                    if (segmentsProperlyIntersect(poi.x(), poi.z(), st.x(), st.z(), ea.x(), ea.z(), eb.x(), eb.z())) {
                        crosses = true;
                        break;
                    }
                }
                if (!crosses) {
                    chosen = pc[0];
                    break;
                }
            }
            if (chosen < 0 && !poiCands.isEmpty()) {
                chosen = poiCands.get(0)[0];
            }
            if (chosen >= 0) {
                edges.add(new int[]{chosen, globalP});
            }
        }
        return edges;
    }

    private static boolean edgesCrossAny(List<int[]> edges, List<StationNode> nodes, int u, int v) {
        StationNode a = nodes.get(u);
        StationNode b = nodes.get(v);
        for (int[] e : edges) {
            if (e[0] >= nodes.size() || e[1] >= nodes.size()) continue;
            if (e[0] == u || e[1] == u || e[0] == v || e[1] == v) continue;
            StationNode c = nodes.get(e[0]);
            StationNode d = nodes.get(e[1]);
            if (segmentsProperlyIntersect(a.x(), a.z(), b.x(), b.z(), c.x(), c.z(), d.x(), d.z())) {
                return true;
            }
        }
        return false;
    }

    public static boolean segmentsProperlyIntersect(
            double ax, double az, double bx, double bz,
            double cx, double cz, double dx, double dz
    ) {
        double d1 = orient2d(cx, cz, dx, dz, ax, az);
        double d2 = orient2d(cx, cz, dx, dz, bx, bz);
        double d3 = orient2d(ax, az, bx, bz, cx, cz);
        double d4 = orient2d(ax, az, bx, bz, dx, dz);
        return ((d1 > 1e-3 && d2 < -1e-3) || (d1 < -1e-3 && d2 > 1e-3))
                && ((d3 > 1e-3 && d4 < -1e-3) || (d3 < -1e-3 && d4 > 1e-3));
    }

    private static double orient2d(double ax, double az, double bx, double bz, double cx, double cz) {
        return (bx - ax) * (cz - az) - (bz - az) * (cx - ax);
    }

    /**
     * Legacy 3-Lane Warfront Topology retained as fallback helper if callers explicitly construct lane>=0 nodes.
     */
    private static List<int[]> buildThreeLaneWarfrontGraph(
            List<StationNode> strategic,
            List<StationNode> pois,
            int[] hqBoxXZ,
            TerrainGrid grid
    ) {
        int ns = strategic.size();
        List<int[]> edges = new ArrayList<>();
        Set<Long> keys = new HashSet<>();
        int[] degree = new int[ns];

        List<Integer> gates = new ArrayList<>();
        int citadelIdx = -1;
        Map<Integer, Map<Integer, Integer>> gridTierLane = new LinkedHashMap<>();
        int maxOutpostTier = -1;

        for (int i = 0; i < ns; i++) {
            StationNode s = strategic.get(i);
            if (s.depthTier() == -1 && s.id().startsWith("gate_")) {
                gates.add(i);
            } else if (s.depthTier() >= 5 || "enemy_citadel_shell".equals(s.id())) {
                citadelIdx = i;
            } else if (s.depthTier() >= 0 && s.lane() >= 0) {
                gridTierLane.computeIfAbsent(s.depthTier(), k -> new LinkedHashMap<>()).put(s.lane(), i);
                maxOutpostTier = Math.max(maxOutpostTier, s.depthTier());
            }
        }

        // 1. Gates -> Tier 0 friendly outposts (strictly front/flank facing gates; never wrap backside gate around HQ)
        Map<Integer, Integer> tier0 = gridTierLane.getOrDefault(0, Map.of());
        for (int t0Idx : tier0.values()) {
            StationNode t0 = strategic.get(t0Idx);
            int bestG = -1;
            double bestC = Double.MAX_VALUE;
            for (int gIdx : gates) {
                StationNode gate = strategic.get(gIdx);
                if (segmentHitsBox(gate.departX(), gate.departZ(), t0.departX(), t0.departZ(), hqBoxXZ, 2)) continue;
                double c = weightedEdgeCost(gate, t0, hqBoxXZ, grid);
                if (c < bestC) {
                    bestC = c;
                    bestG = gIdx;
                }
            }
            if (bestG < 0 && !gates.isEmpty()) {
                for (int gIdx : gates) {
                    double c = weightedEdgeCost(strategic.get(gIdx), t0, hqBoxXZ, grid);
                    if (c < bestC) {
                        bestC = c;
                        bestG = gIdx;
                    }
                }
            }
            if (bestG >= 0) {
                addEdge(edges, keys, degree, bestG, t0Idx);
            }
        }
        // Connect any remaining front-facing gates to their closest unblocked Tier-0 outpost (without exceeding 1 edge per side gate)
        for (int gIdx : gates) {
            if (degree[gIdx] > 0) continue;
            StationNode gate = strategic.get(gIdx);
            int bestT0 = -1;
            double bestCost = Double.MAX_VALUE;
            for (int t0Idx : tier0.values()) {
                StationNode t0 = strategic.get(t0Idx);
                if (segmentHitsBox(gate.departX(), gate.departZ(), t0.departX(), t0.departZ(), hqBoxXZ, 2)) continue;
                double c = Math.hypot(t0.x() - gate.x(), t0.z() - gate.z());
                if (c < bestCost) {
                    bestCost = c;
                    bestT0 = t0Idx;
                }
            }
            if (bestT0 >= 0) {
                addEdge(edges, keys, degree, gIdx, bestT0);
            }
        }

        // 2. Longitudinal 3-lane advancement spines + within-tier cross links
        for (int t = 0; t <= maxOutpostTier; t++) {
            Map<Integer, Integer> cur = gridTierLane.getOrDefault(t, Map.of());
            Integer left = cur.get(0);
            Integer center = cur.get(1);
            Integer right = cur.get(2);
            if (left != null && center != null) addEdge(edges, keys, degree, left, center);
            if (center != null && right != null) addEdge(edges, keys, degree, center, right);

            if (t < maxOutpostTier) {
                Map<Integer, Integer> nxt = gridTierLane.getOrDefault(t + 1, Map.of());
                for (int lane = 0; lane <= 2; lane++) {
                    Integer u = cur.get(lane);
                    Integer v = nxt.get(lane);
                    if (u != null && v != null) {
                        addEdge(edges, keys, degree, u, v);
                    }
                }
            }
        }

        // 3. Final depth tier -> Enemy Citadel
        if (citadelIdx >= 0 && maxOutpostTier >= 0) {
            Map<Integer, Integer> lastTier = gridTierLane.getOrDefault(maxOutpostTier, Map.of());
            for (int laneIdx : lastTier.values()) {
                addEdge(edges, keys, degree, laneIdx, citadelIdx);
            }
        }

        // 4. POIs -> 1 clean T2 tactical spur to nearest non-gate outpost (avoids diagonal X meshes on flanks)
        List<Integer> outpostPool = new ArrayList<>();
        for (int i = 0; i < ns; i++) {
            if (!strategic.get(i).id().startsWith("gate_")) {
                outpostPool.add(i);
            }
        }
        if (outpostPool.isEmpty()) {
            for (int i = 0; i < ns; i++) outpostPool.add(i);
        }
        for (int pIdx = 0; pIdx < pois.size(); pIdx++) {
            int globalP = ns + pIdx;
            StationNode poi = pois.get(pIdx);
            int bestSt = -1;
            double bestDist = Double.MAX_VALUE;
            for (int stIdx : outpostPool) {
                StationNode st = strategic.get(stIdx);
                if (segmentHitsBox(poi.x(), poi.z(), st.x(), st.z(), hqBoxXZ, 6)) continue;
                double d = Math.hypot(st.x() - poi.x(), st.z() - poi.z());
                if (d < bestDist) {
                    bestDist = d;
                    bestSt = stIdx;
                }
            }
            if (bestSt >= 0) {
                edges.add(new int[]{bestSt, globalP});
            }
        }
        return edges;
    }

    private static List<int[]> buildMultiConnectedGraph(
            List<StationNode> strategic,
            List<StationNode> pois,
            int[] hqBoxXZ,
            TerrainGrid grid
    ) {
        int ns = strategic.size();
        List<int[]> edges = new ArrayList<>();
        if (ns == 0 || (ns < 2 && pois.isEmpty())) return edges;

        Set<Long> edgeKeys = new HashSet<>();
        int[] degree = new int[ns];

        boolean[] inTree = new boolean[ns];
        inTree[0] = true;
        int treeCount = 1;
        while (treeCount < ns) {
            int bestU = -1;
            int bestV = -1;
            double bestCost = Double.MAX_VALUE;
            for (int u = 0; u < ns; u++) {
                if (!inTree[u]) continue;
                for (int v = 0; v < ns; v++) {
                    if (inTree[v]) continue;
                    double c = weightedEdgeCost(strategic.get(u), strategic.get(v), hqBoxXZ, grid);
                    if (c < bestCost) {
                        bestCost = c;
                        bestU = u;
                        bestV = v;
                    }
                }
            }
            if (bestU < 0) break;
            inTree[bestV] = true;
            treeCount++;
            addEdge(edges, edgeKeys, degree, bestU, bestV);
        }

        int minDeg = Math.min(3, ns - 1);
        List<int[]> candidates = new ArrayList<>();
        for (int u = 0; u < ns; u++) {
            for (int v = u + 1; v < ns; v++) {
                long ek = (((long) u) << 16) | v;
                if (edgeKeys.contains(ek)) continue;
                double c = weightedEdgeCost(strategic.get(u), strategic.get(v), hqBoxXZ, grid);
                if (c < 1e11) {
                    candidates.add(new int[]{u, v, (int) Math.min(Integer.MAX_VALUE, Math.round(c))});
                }
            }
        }
        candidates.sort(Comparator.comparingInt(c -> c[2]));

        for (int pass = 0; pass < 3; pass++) {
            double minAngDeg = pass == 0 ? 22.0 : (pass == 1 ? 5.0 : 0.0);
            for (int[] c : candidates) {
                int u = c[0];
                int v = c[1];
                if (degree[u] >= minDeg && degree[v] >= minDeg) continue;
                if (pass == 2 || angleOkForExistingEdges(u, v, strategic, edges, minAngDeg)) {
                    addEdge(edges, edgeKeys, degree, u, v);
                }
            }
        }

        for (int pIdx = 0; pIdx < pois.size(); pIdx++) {
            int globalP = ns + pIdx;
            StationNode poi = pois.get(pIdx);
            List<int[]> byDist = new ArrayList<>();
            for (int s = 0; s < ns; s++) {
                StationNode st = strategic.get(s);
                double d = Math.hypot(st.departX() - poi.departX(), st.departZ() - poi.departZ());
                if (!segmentHitsBox(poi.departX(), poi.departZ(), st.departX(), st.departZ(), hqBoxXZ, 6)) {
                    byDist.add(new int[]{s, (int) Math.round(d)});
                }
            }
            byDist.sort(Comparator.comparingInt(x -> x[1]));
            if (!byDist.isEmpty()) {
                int first = byDist.get(0)[0];
                edges.add(new int[]{first, globalP});
                if (byDist.size() >= 2 && byDist.get(1)[1] <= byDist.get(0)[1] * 1.45) {
                    StationNode s0 = strategic.get(first);
                    StationNode s1 = strategic.get(byDist.get(1)[0]);
                    double a0 = Math.atan2(s0.departZ() - poi.departZ(), s0.departX() - poi.departX());
                    double a1 = Math.atan2(s1.departZ() - poi.departZ(), s1.departX() - poi.departX());
                    double diff = Math.abs(Math.IEEEremainder(a0 - a1, Math.PI * 2.0));
                    if (Math.toDegrees(diff) >= 40.0) {
                        edges.add(new int[]{byDist.get(1)[0], globalP});
                    }
                }
            }
        }
        return edges;
    }

    private static void addEdge(List<int[]> edges, Set<Long> keys, int[] deg, int u, int v) {
        int a = Math.min(u, v);
        int b = Math.max(u, v);
        long k = (((long) a) << 16) | b;
        if (keys.add(k)) {
            edges.add(new int[]{a, b});
            deg[a]++;
            deg[b]++;
        }
    }

    private static boolean angleOkForExistingEdges(int u, int v, List<StationNode> nodes, List<int[]> edges, double minDeg) {
        return checkNodeAngle(u, v, nodes, edges, minDeg) && checkNodeAngle(v, u, nodes, edges, minDeg);
    }

    private static boolean checkNodeAngle(int center, int other, List<StationNode> nodes, List<int[]> edges, double minDeg) {
        StationNode c = nodes.get(center);
        StationNode o = nodes.get(other);
        double targetAng = Math.atan2(o.departZ() - c.departZ(), o.departX() - c.departX());
        for (int[] e : edges) {
            int nbr = (e[0] == center) ? e[1] : ((e[1] == center) ? e[0] : -1);
            if (nbr < 0 || nbr >= nodes.size()) continue;
            StationNode n = nodes.get(nbr);
            double a = Math.atan2(n.departZ() - c.departZ(), n.departX() - c.departX());
            double diff = Math.abs(Math.IEEEremainder(targetAng - a, Math.PI * 2.0));
            if (Math.toDegrees(diff) < minDeg) {
                return false;
            }
        }
        return true;
    }

    private static double weightedEdgeCost(StationNode a, StationNode b, int[] hqBoxXZ, TerrainGrid grid) {
        double dist = Math.hypot(b.x() - a.x(), b.z() - a.z());
        if (segmentHitsBox(a.departX(), a.departZ(), b.departX(), b.departZ(), hqBoxXZ, 6)) {
            return dist + 100000.0;
        }
        double relief = Math.abs(b.y() - a.y());
        return dist + relief * 4.0;
    }

    private static boolean segmentHitsBox(int x0, int z0, int x1, int z1, int[] box, int shrink) {
        if (box == null || box.length < 4) return false;
        int minX = box[0] + shrink;
        int minZ = box[1] + shrink;
        int maxX = box[2] - shrink;
        int maxZ = box[3] - shrink;
        if (minX > maxX || minZ > maxZ) return false;
        double len = Math.hypot(x1 - x0, z1 - z0);
        int steps = Math.max(4, (int) Math.ceil(len / 8.0));
        for (int s = 1; s < steps; s++) {
            double t = s / (double) steps;
            int px = (int) Math.round(x0 + (x1 - x0) * t);
            int pz = (int) Math.round(z0 + (z1 - z0) * t);
            if (px >= minX && px <= maxX && pz >= minZ && pz <= maxZ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Picks the N/E/S/W cardinal portal of station node facing target (or fixed gate portal if HQ gate).
     */
    private static int[] resolvePortalFacing(StationNode s, int targetX, int targetZ) {
        if (s.id().startsWith("gate_") || s.id().startsWith("poi_") || Math.max(s.halfKeepoutX(), s.halfKeepoutZ()) <= 4) {
            return new int[]{s.departX(), s.departZ()};
        }
        int dx = targetX - s.x();
        int dz = targetZ - s.z();
        if (Math.abs(dx) >= Math.abs(dz)) {
            int r = s.halfKeepoutX();
            return new int[]{s.x() + (dx >= 0 ? r : -r), s.z()};
        }
        int r = s.halfKeepoutZ();
        return new int[]{s.x(), s.z() + (dz >= 0 ? r : -r)};
    }

    // =========================================================================
    // STAGE 2: Weighted 16m Terrain A* + Smoothing + Bridges/Tunnels + <= 2:10 Slope
    // =========================================================================

    private static PlannedRoute buildSingleEngineeringRoute(
            String id,
            StationNode a,
            StationNode b,
            int width,
            boolean strategic,
            List<int[]> keepoutBoxesXZ,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        int[] pA = resolvePortalFacing(a, b.x(), b.z());
        int[] pB = resolvePortalFacing(b, a.x(), a.z());
        int sx = pA[0], sz = pA[1];
        int ex = pB[0], ez = pB[1];
        double totalChord = Math.hypot(ex - sx, ez - sz);
        if (totalChord < 4.0) return null;

        int keepoutPad = width / 2 + 5;

        // Straight perpendicular lead-out from both station/gate portals so A* starts well clear of perimeter/outpost walls
        int[] hqBox = (keepoutBoxesXZ != null && !keepoutBoxesXZ.isEmpty() && keepoutBoxesXZ.get(0).length >= 4)
                ? keepoutBoxesXZ.get(0) : null;
        double aLeadLen = a.id().startsWith("gate_") ? 16.0 : (a.id().startsWith("outpost_") ? 14.0 : 8.0);
        double aLeadX = sx, aLeadZ = sz;
        double aVecLen = Math.hypot(sx - a.x(), sz - a.z());
        if (aVecLen > 2.0 && totalChord > 36.0) {
            double ux = (sx - a.x()) / aVecLen;
            double uz = (sz - a.z()) / aVecLen;
            aLeadX = sx + ux * aLeadLen;
            aLeadZ = sz + uz * aLeadLen;
            if (a.id().startsWith("gate_") && hqBox != null) {
                int clr = keepoutPad + 16;
                if (ux > 0.5) aLeadX = Math.max(aLeadX, hqBox[2] + clr);
                else if (ux < -0.5) aLeadX = Math.min(aLeadX, hqBox[0] - clr);
                if (uz > 0.5) aLeadZ = Math.max(aLeadZ, hqBox[3] + clr);
                else if (uz < -0.5) aLeadZ = Math.min(aLeadZ, hqBox[1] - clr);
            }
        }
        double bLeadLen = b.id().startsWith("gate_") ? 16.0 : (b.id().startsWith("outpost_") ? 14.0 : 8.0);
        double bLeadX = ex, bLeadZ = ez;
        double bVecLen = Math.hypot(ex - b.x(), ez - b.z());
        if (bVecLen > 2.0 && totalChord > 36.0) {
            double ux = (ex - b.x()) / bVecLen;
            double uz = (ez - b.z()) / bVecLen;
            bLeadX = ex + ux * bLeadLen;
            bLeadZ = ez + uz * bLeadLen;
            if (b.id().startsWith("gate_") && hqBox != null) {
                int clr = keepoutPad + 16;
                if (ux > 0.5) bLeadX = Math.max(bLeadX, hqBox[2] + clr);
                else if (ux < -0.5) bLeadX = Math.min(bLeadX, hqBox[0] - clr);
                if (uz > 0.5) bLeadZ = Math.max(bLeadZ, hqBox[3] + clr);
                else if (uz < -0.5) bLeadZ = Math.min(bLeadZ, hqBox[1] - clr);
            }
        }

        // Bounded 16m coarse weighted A* between lead-out and lead-in anchors (contour-hugging & dry-preferring)
        List<Vec2d> astarWaypoints = runCoarseTerrainAStar(
                (int) Math.round(aLeadX), (int) Math.round(aLeadZ), a.y(),
                (int) Math.round(bLeadX), (int) Math.round(bLeadZ), b.y(),
                keepoutBoxesXZ, keepoutPad, sx, sz, ex, ez, cfg, grid
        );

        List<Vec2d> controlPts = new ArrayList<>(astarWaypoints.size() + 2);
        controlPts.add(new Vec2d(sx, sz));
        if (aLeadX != sx || aLeadZ != sz) controlPts.add(new Vec2d(aLeadX, aLeadZ));
        for (int i = 1; i < astarWaypoints.size() - 1; i++) {
            controlPts.add(astarWaypoints.get(i));
        }
        if (bLeadX != ex || bLeadZ != ez) controlPts.add(new Vec2d(bLeadX, bLeadZ));
        controlPts.add(new Vec2d(ex, ez));

        List<Vec2d> smoothed = smoothCenterline(controlPts, 24.0);
        // Push any intermediate spline sample out of padded keepouts (excluding straight cardinal gate/station throat corridors)
        if (keepoutBoxesXZ != null && !keepoutBoxesXZ.isEmpty()) {
            int clearPad = width / 2 + 6;
            for (int si = 1; si < smoothed.size() - 1; si++) {
                Vec2d p = smoothed.get(si);
                boolean inStartThroat = (sx != aLeadX || sz != aLeadZ)
                        ? pointOnThroatSegment(p.x(), p.z(), sx, sz, aLeadX, aLeadZ, 4.0)
                        : Math.hypot(p.x() - sx, p.z() - sz) < 5.0;
                boolean inEndThroat = (ex != bLeadX || ez != bLeadZ)
                        ? pointOnThroatSegment(p.x(), p.z(), ex, ez, bLeadX, bLeadZ, 4.0)
                        : Math.hypot(p.x() - ex, p.z() - ez) < 5.0;
                if (inStartThroat || inEndThroat) continue;
                for (int[] box : keepoutBoxesXZ) {
                    if (box.length < 4) continue;
                    int bMinX = box[0] - clearPad, bMinZ = box[1] - clearPad;
                    int bMaxX = box[2] + clearPad, bMaxZ = box[3] + clearPad;
                    if (p.x() >= bMinX && p.x() <= bMaxX && p.z() >= bMinZ && p.z() <= bMaxZ) {
                        double dL = Math.abs(p.x() - bMinX), dR = Math.abs(bMaxX - p.x());
                        double dT = Math.abs(p.z() - bMinZ), dB = Math.abs(bMaxZ - p.z());
                        double minD = Math.min(Math.min(dL, dR), Math.min(dT, dB));
                        double nx = p.x(), nz = p.z();
                        if (minD == dL) nx = bMinX - 1;
                        else if (minD == dR) nx = bMaxX + 1;
                        else if (minD == dT) nz = bMinZ - 1;
                        else nz = bMaxZ + 1;
                        smoothed.set(si, new Vec2d(nx, nz));
                        p = smoothed.get(si);
                    }
                }
            }
        }
        List<int[]> centerXZ = densifyCenterline(smoothed);
        if (centerXZ.size() < 2) return null;

        int n = centerXZ.size();
        int[] rawY = new int[n];
        int[] flags = new int[n];
        int minAllowedY = Math.max(cfg.minWritableY() + 1, cfg.minCutY());

        for (int i = 0; i < n; i++) {
            int cx = centerXZ.get(i)[0];
            int cz = centerXZ.get(i)[1];
            double t = i / (double) (n - 1);
            int linY = (int) Math.round(a.y() + (b.y() - a.y()) * t);
            TerrainGrid.ColumnSample col = grid.sample(cx, cz);

            if (col.isWater()) {
                rawY[i] = Math.max(minAllowedY, col.surfaceY() + cfg.roads().bridgeClearanceAboveWater());
                flags[i] = BIT_BRIDGE;
            } else {
                int surf = col.surfaceY() - 1;
                if (surf - linY >= cfg.roads().tunnelMountainThreshold() + 2 && linY >= cfg.minCutY() + 1) {
                    rawY[i] = Math.max(cfg.minCutY() + 1, linY);
                    flags[i] = BIT_TUNNEL;
                } else {
                    rawY[i] = Math.max(minAllowedY, surf);
                    flags[i] = 0;
                }
            }
        }

        // Identify contiguous water spans (bridging tiny <=4-block sandbars) for water-span tiering & flat over-water decks
        boolean[] isWaterCol = new boolean[n];
        int[] waterSurfY = new int[n];
        for (int i = 0; i < n; i++) {
            TerrainGrid.ColumnSample col = grid.sample(centerXZ.get(i)[0], centerXZ.get(i)[1]);
            isWaterCol[i] = col.isWater();
            waterSurfY[i] = col.surfaceY();
        }
        // Merge narrow <=4-block dry sandbars between water columns
        for (int i = 0; i < n; ) {
            if (isWaterCol[i]) {
                int j = i + 1;
                while (j < n && isWaterCol[j]) j++;
                int gapEnd = j;
                while (gapEnd < n && !isWaterCol[gapEnd] && (gapEnd - j) <= 4) gapEnd++;
                if (gapEnd < n && isWaterCol[gapEnd] && (gapEnd - j) > 0 && (gapEnd - j) <= 4) {
                    int fillSurf = Math.max(waterSurfY[j - 1], waterSurfY[gapEnd]);
                    for (int k = j; k < gapEnd; k++) {
                        isWaterCol[k] = true;
                        waterSurfY[k] = fillSurf;
                        flags[k] = BIT_BRIDGE;
                    }
                    continue;
                }
                i = j;
            } else {
                i++;
            }
        }

        // Light 5-point moving average on dry surface points to prevent 1-block micro-jitter without lifting off hills
        int[] smoothedRawY = java.util.Arrays.copyOf(rawY, n);
        for (int i = 2; i < n - 2; i++) {
            if (flags[i] != 0 || isWaterCol[i]) continue;
            int sum = 0;
            int cnt = 0;
            for (int k = i - 2; k <= i + 2; k++) {
                if (flags[k] == 0 && !isWaterCol[k]) {
                    sum += rawY[k];
                    cnt++;
                }
            }
            if (cnt >= 3) {
                smoothedRawY[i] = Math.max(minAllowedY, (int) Math.round(sum / (double) cnt));
            }
        }
        System.arraycopy(smoothedRawY, 0, rawY, 0, n);

        // Gently flatten vertical grade across sharp curves (r < 18m) to prevent inner-curve Voronoi compression cliffs
        if (n >= 11) {
            int[] curveFlatY = java.util.Arrays.copyOf(rawY, n);
            for (int i = 4; i < n - 4; i++) {
                if (isWaterCol[i]) continue;
                Vec2d pPrev = new Vec2d(centerXZ.get(i - 4)[0], centerXZ.get(i - 4)[1]);
                Vec2d pCur = new Vec2d(centerXZ.get(i)[0], centerXZ.get(i)[1]);
                Vec2d pNext = new Vec2d(centerXZ.get(i + 4)[0], centerXZ.get(i + 4)[1]);
                if (circumradius(pPrev, pCur, pNext) < 18.0) {
                    int sum = 0;
                    int cnt = 0;
                    for (int k = i - 4; k <= i + 4; k++) {
                        if (!isWaterCol[k]) {
                            sum += rawY[k];
                            cnt++;
                        }
                    }
                    if (cnt >= 5) {
                        curveFlatY[i] = Math.max(minAllowedY, (int) Math.round(sum / (double) cnt));
                    }
                }
            }
            System.arraycopy(curveFlatY, 0, rawY, 0, n);
        }

        // Exact elevation pin to station blueprint floorY (+ slope-feasibility-aware flush ring rim / gate threshold aprons)
        int maxRise = cfg.roads().maxSlopeRisePer10Blocks();
        double feasGrad = Math.max(0.10, (maxRise - 0.16) / 10.0);
        rawY[0] = Math.max(minAllowedY, a.y());
        rawY[n - 1] = Math.max(minAllowedY, b.y());
        Set<Integer> pinned = new HashSet<>();
        Set<Integer> stationPins = new HashSet<>();
        pinned.add(0);
        pinned.add(n - 1);
        stationPins.add(0);
        stationPins.add(n - 1);

        boolean aIsOutpost = a.id().startsWith("outpost_");
        boolean bIsOutpost = b.id().startsWith("outpost_");
        double rPinAPrimary = aIsOutpost ? (a.halfKeepout() + 8.5) : (a.id().startsWith("gate_") ? 8.0 : 5.5);
        double rPinBPrimary = bIsOutpost ? (b.halfKeepout() + 8.5) : (b.id().startsWith("gate_") ? 8.0 : 5.5);
        double extAPrimary = aIsOutpost ? Math.max(0.0, rPinAPrimary - a.halfKeepout()) : rPinAPrimary;
        double extBPrimary = bIsOutpost ? Math.max(0.0, rPinBPrimary - b.halfKeepout()) : rPinBPrimary;

        double rPinAFallback = aIsOutpost ? (a.halfKeepout() + 6.5) : (a.id().startsWith("gate_") ? 6.0 : 4.0);
        double rPinBFallback = bIsOutpost ? (b.halfKeepout() + 6.5) : (b.id().startsWith("gate_") ? 6.0 : 4.0);
        double extAFallback = aIsOutpost ? Math.max(0.0, rPinAFallback - a.halfKeepout()) : rPinAFallback;
        double extBFallback = bIsOutpost ? Math.max(0.0, rPinBFallback - b.halfKeepout()) : rPinBFallback;

        double dyStations = Math.abs(a.y() - b.y());
        double rPinA = 0.0;
        double rPinB = 0.0;
        if (dyStations <= (totalChord - extAPrimary - extBPrimary) * feasGrad && totalChord > extAPrimary + extBPrimary + 8.0) {
            rPinA = rPinAPrimary;
            rPinB = rPinBPrimary;
        } else if (dyStations <= (totalChord - extAFallback - extBFallback) * feasGrad && totalChord > extAFallback + extBFallback + 6.0) {
            rPinA = rPinAFallback;
            rPinB = rPinBFallback;
        }

        if (rPinA > 0.0 || rPinB > 0.0) {
            int halfN = n / 2;
            int ayPin = Math.max(minAllowedY, a.y());
            int byPin = Math.max(minAllowedY, b.y());
            double refAX = aIsOutpost ? a.x() : sx;
            double refAZ = aIsOutpost ? a.z() : sz;
            for (int i = 1; i < halfN; i++) {
                if (Math.hypot(centerXZ.get(i)[0] - refAX, centerXZ.get(i)[1] - refAZ) <= rPinA) {
                    rawY[i] = ayPin;
                    pinned.add(i);
                    stationPins.add(i);
                }
            }
            double refBX = bIsOutpost ? b.x() : ex;
            double refBZ = bIsOutpost ? b.z() : ez;
            for (int i = halfN; i < n - 1; i++) {
                if (Math.hypot(centerXZ.get(i)[0] - refBX, centerXZ.get(i)[1] - refBZ) <= rPinB) {
                    rawY[i] = byPin;
                    pinned.add(i);
                    stationPins.add(i);
                }
            }
        }

        // Apply water-span length tiering & move ALL bridge approach ramps onto dry land so over-water decks are 100% FLAT
        for (int i = 0; i < n; ) {
            if (!isWaterCol[i]) {
                i++;
                continue;
            }
            int wStart = i;
            int maxWSurf = waterSurfY[i];
            while (i < n && isWaterCol[i]) {
                if (waterSurfY[i] > maxWSurf) maxWSurf = waterSurfY[i];
                i++;
            }
            int wEnd = i - 1;
            int spanLen = wEnd - wStart + 1;

            int desiredBridgeY;
            if (spanLen >= 10) {
                // Wide water span (>= 10 blocks): preserve ship clearance (bridgeClearanceAboveWater, default 3)
                desiredBridgeY = Math.max(minAllowedY, maxWSurf + cfg.roads().bridgeClearanceAboveWater());
            } else {
                // Short water crossing (< 10 blocks): low flat bridge (waterSurface + 1), smoothly flush with low banks
                int lowDeck = Math.max(minAllowedY, maxWSurf + 1);
                int leftBank = wStart > 0 ? rawY[wStart - 1] : lowDeck;
                int rightBank = wEnd + 1 < n ? rawY[wEnd + 1] : lowDeck;
                int bankMin = Math.min(leftBank, rightBank);
                desiredBridgeY = (bankMin == maxWSurf + 2) ? (maxWSurf + 2) : lowDeck;
            }

            // Clamp desiredBridgeY only if an endpoint is physically closer than ramp distance, while keeping deck >= water+1 & 100% flat
            double distStart = Math.hypot(centerXZ.get(wStart)[0] - centerXZ.get(0)[0], centerXZ.get(wStart)[1] - centerXZ.get(0)[1]);
            double distEnd = Math.hypot(centerXZ.get(wEnd)[0] - centerXZ.get(n - 1)[0], centerXZ.get(wEnd)[1] - centerXZ.get(n - 1)[1]);
            int minFeasStart = rawY[0] - (int) Math.floor(distStart * feasGrad);
            int maxFeasStart = rawY[0] + (int) Math.floor(distStart * feasGrad);
            int minFeasEnd = rawY[n - 1] - (int) Math.floor(distEnd * feasGrad);
            int maxFeasEnd = rawY[n - 1] + (int) Math.floor(distEnd * feasGrad);
            int loEnv = Math.max(minAllowedY, Math.max(minFeasStart, minFeasEnd));
            int hiEnv = Math.min(maxFeasStart, maxFeasEnd);
            int bridgeY = desiredBridgeY;
            if (loEnv <= hiEnv) {
                bridgeY = Math.max(loEnv, Math.min(hiEnv, desiredBridgeY));
            }
            bridgeY = Math.max(minAllowedY, Math.max(maxWSurf + 1, bridgeY));

            boolean canPinSpan = (loEnv <= hiEnv) && bridgeY >= loEnv && bridgeY <= hiEnv;
            for (int k = wStart; k <= wEnd; k++) {
                if (!pinned.contains(k)) {
                    rawY[k] = bridgeY;
                    if (canPinSpan) {
                        pinned.add(k);
                    }
                }
                flags[k] = BIT_BRIDGE;
            }
            // Grade dry-land approach ramps BEFORE wStart and AFTER wEnd so zero climb/descent happens over water!
            if (wStart > 1) {
                int bankY = rawY[wStart - 1];
                int rampLen = Math.max(12, Math.abs(bridgeY - bankY) * 6);
                int lo = Math.max(1, wStart - rampLen);
                for (int k = wStart - 1; k >= lo; k--) {
                    if (pinned.contains(k) || isWaterCol[k]) break;
                    double tRamp = (k - lo) / (double) Math.max(1, wStart - lo);
                    rawY[k] = Math.max(minAllowedY, (int) Math.round(rawY[k] * (1.0 - tRamp) + bridgeY * tRamp));
                }
            }
            if (wEnd < n - 2) {
                int bankY = rawY[wEnd + 1];
                int rampLen = Math.max(12, Math.abs(bridgeY - bankY) * 6);
                int hi = Math.min(n - 2, wEnd + rampLen);
                for (int k = wEnd + 1; k <= hi; k++) {
                    if (pinned.contains(k) || isWaterCol[k]) break;
                    double tRamp = (hi - k) / (double) Math.max(1, hi - wEnd);
                    rawY[k] = Math.max(minAllowedY, (int) Math.round(rawY[k] * (1.0 - tRamp) + bridgeY * tRamp));
                }
            }
        }

        int[] deckY = enforceMaxSlope2Per10(centerXZ, rawY, pinned, minAllowedY, maxRise);

        for (int i = 0; i < n; i++) {
            TerrainGrid.ColumnSample col = grid.sample(centerXZ.get(i)[0], centerXZ.get(i)[1]);
            int surf = col.surfaceY() - 1;
            if (col.isWater() || deckY[i] - surf >= cfg.roads().bridgeValleyThreshold()) {
                flags[i] = BIT_BRIDGE;
            } else if (surf - deckY[i] >= cfg.roads().tunnelMountainThreshold() && deckY[i] >= cfg.minCutY() + 1) {
                flags[i] = BIT_TUNNEL;
            } else {
                flags[i] = 0;
            }
        }
        cleanupShortTunnels(flags, 6);
        markRampSlabFlags(deckY, flags);
        return new PlannedRoute(id, width, strategic, centerXZ, deckY, flags, stationPins);
    }

    private static List<Vec2d> runCoarseTerrainAStar(
            int sx, int sz, int sy,
            int ex, int ez, int ey,
            List<int[]> keepouts, int keepoutPad,
            int rawStartX, int rawStartZ, int rawEndX, int rawEndZ,
            BuildingConfig cfg, TerrainGrid grid
    ) {
        final int STEP = 16;
        int sgx = Math.round(sx / (float) STEP);
        int sgz = Math.round(sz / (float) STEP);
        int egx = Math.round(ex / (float) STEP);
        int egz = Math.round(ez / (float) STEP);
        if (Math.abs(egx - sgx) <= 2 && Math.abs(egz - sgz) <= 2) {
            return List.of(new Vec2d(sx, sz), new Vec2d(ex, ez));
        }

        int padCells = Math.max(12, (int) Math.ceil(Math.hypot(ex - sx, ez - sz) * 0.45 / STEP));
        int minGx = Math.min(sgx, egx) - padCells;
        int maxGx = Math.max(sgx, egx) + padCells;
        int minGz = Math.min(sgz, egz) - padCells;
        int maxGz = Math.max(sgz, egz) + padCells;

        final class ANode {
            final int gx, gz;
            final double g, f;
            final int surfY;
            final ANode parent;

            ANode(int gx, int gz, double g, double f, int surfY, ANode parent) {
                this.gx = gx;
                this.gz = gz;
                this.g = g;
                this.f = f;
                this.surfY = surfY;
                this.parent = parent;
            }
        }

        PriorityQueue<ANode> open = new PriorityQueue<>(Comparator.comparingDouble(n -> n.f));
        Map<Long, Double> bestG = new HashMap<>(4096);
        Set<Long> closed = new HashSet<>(4096);

        int sSurf = grid.sample(sx, sz).surfaceY() - 1;
        open.add(new ANode(sgx, sgz, 0.0, Math.hypot(ex - sx, ez - sz), sSurf, null));
        bestG.put(packXZ(sgx, sgz), 0.0);

        int expanded = 0;
        ANode goalNode = null;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        double totalDist = Math.max(1.0, Math.hypot(ex - sx, ez - sz));

        while (!open.isEmpty() && expanded < 10000) {
            ANode cur = open.poll();
            long ck = packXZ(cur.gx, cur.gz);
            if (!closed.add(ck)) continue;
            expanded++;

            if (Math.abs(cur.gx - egx) <= 1 && Math.abs(cur.gz - egz) <= 1) {
                goalNode = cur;
                break;
            }

            int wx0 = cur.gx * STEP;
            int wz0 = cur.gz * STEP;

            for (int[] d : dirs) {
                int ngx = cur.gx + d[0];
                int ngz = cur.gz + d[1];
                if (ngx < minGx || ngx > maxGx || ngz < minGz || ngz > maxGz) continue;
                long nk = packXZ(ngx, ngz);
                if (closed.contains(nk)) continue;

                int wx = ngx * STEP;
                int wz = ngz * STEP;
                boolean diagonal = (d[0] != 0 && d[1] != 0);
                double stepD = diagonal ? STEP * 1.41421356 : STEP;

                double nearStart = Math.hypot(wx - rawStartX, wz - rawStartZ);
                double nearEnd = Math.hypot(wx - rawEndX, wz - rawEndZ);
                boolean hitKeepout = insidePaddedKeepout(wx, wz, keepouts, keepoutPad);
                if (hitKeepout && nearStart > 6.0 && nearEnd > 6.0) {
                    continue; // Strictly forbid A* from carving through HQ walls or station keepout boxes
                }
                double keepoutCost = 0.0;

                TerrainGrid.ColumnSample col = grid.sample(wx, wz);
                int nSurf = col.surfaceY() - 1;
                double progress = Math.max(0.0, Math.min(1.0, Math.hypot(wx - sx, wz - sz) / totalDist));
                double targetY = sy + (ey - sy) * progress;
                int tunThresh = cfg.roads().tunnelMountainThreshold();
                int effSurf = Math.min(nSurf, (int) Math.round(targetY) + tunThresh);
                int prevEff = Math.min(cur.surfY, (int) Math.round(targetY) + tunThresh);
                double dStepY = Math.abs(effSurf - prevEff);
                double waterCost = col.isWater() ? 42.0 : 0.0;
                double slopeCost = dStepY * dStepY * 1.15;
                double elevErr = Math.abs(effSurf - targetY) * 0.35;
                double tunnelBoreCost = (nSurf - targetY >= tunThresh) ? 24.0 : 0.0;

                double ng = cur.g + stepD + waterCost + slopeCost + elevErr + tunnelBoreCost + keepoutCost;
                Double prevG = bestG.get(nk);
                if (prevG == null || ng < prevG) {
                    bestG.put(nk, ng);
                    double h = Math.hypot(ex - wx, ez - wz) * 1.05;
                    open.add(new ANode(ngx, ngz, ng, ng + h, nSurf, cur));
                }
            }
        }

        if (goalNode == null) {
            return routeAroundKeepouts(sx, sz, ex, ez, keepouts, keepoutPad);
        }
        List<Vec2d> out = new ArrayList<>();
        ANode n = goalNode;
        while (n != null) {
            if (n.parent != null) {
                out.add(new Vec2d(n.gx * STEP, n.gz * STEP));
            }
            n = n.parent;
        }
        Collections.reverse(out);
        List<Vec2d> full = new ArrayList<>(out.size() + 2);
        full.add(new Vec2d(sx, sz));
        full.addAll(out);
        full.add(new Vec2d(ex, ez));
        return full;
    }

    private static void cleanupShortTunnels(int[] flags, int minTunnelLen) {
        int n = flags.length;
        int i = 0;
        while (i < n) {
            if ((flags[i] & BIT_TUNNEL) != 0) {
                int j = i;
                while (j < n && (flags[j] & BIT_TUNNEL) != 0) j++;
                if (j - i < minTunnelLen) {
                    for (int k = i; k < j; k++) flags[k] &= ~BIT_TUNNEL;
                }
                i = j;
            } else {
                i++;
            }
        }
    }

    // =========================================================================
    // STAGE 3: Global 3D Crossing & Cluster Equalization (Zero [2..8] Mid-Height Overlaps)
    // =========================================================================

    private static void resolveNetworkCrossingsAndJunctions(List<PlannedRoute> routes, BuildingConfig cfg, TerrainGrid grid) {
        int overpassMinDy = Math.max(cfg.roads().overpassMinDeltaY(), cfg.roads().roadClearanceHeight() + 3);
        int minAllowedY = Math.max(cfg.minWritableY() + 1, cfg.minCutY());
        int maxRise = cfg.roads().maxSlopeRisePer10Blocks();

        Map<Long, List<int[]>> spatialBuckets = new HashMap<>(); // chunk -> [routeIdx, pointIdx]
        List<Set<Integer>> protectedPins = new ArrayList<>(routes.size());
        List<boolean[]> protectedOverpass = new ArrayList<>(routes.size());
        for (PlannedRoute r : routes) {
            Set<Integer> pins = new HashSet<>(r.stationPins);
            pins.add(0);
            if (r.xz.size() > 1) pins.add(r.xz.size() - 1);
            protectedPins.add(pins);
            protectedOverpass.add(new boolean[r.xz.size()]);
        }

        for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
            PlannedRoute r = routes.get(rIdx);
            int n = r.xz.size();
            Set<Integer> eqPinned = new HashSet<>(protectedPins.get(rIdx));

            for (int otherR = 0; otherR < rIdx; otherR++) {
                PlannedRoute hr = routes.get(otherR);
                double overlapThresh = (r.width + hr.width) * 0.5 + 3.5;
                int[] matchHi = findClosestRouteOverlaps(r, hr, otherR, overlapThresh, spatialBuckets);

                int idx = 0;
                while (idx < n) {
                    if (matchHi[idx] < 0) {
                        idx++;
                        continue;
                    }
                    int cStart = idx;
                    while (idx + 1 < n && matchHi[idx + 1] >= 0) {
                        idx++;
                    }
                    int cEnd = idx;
                    idx++;

                    int spanLen = cEnd - cStart + 1;
                    int rLo = Math.max(0, cStart - 4);
                    int rHi = Math.min(n - 1, cEnd + 4);
                    double tRx = r.xz.get(rHi)[0] - r.xz.get(rLo)[0];
                    double tRz = r.xz.get(rHi)[1] - r.xz.get(rLo)[1];
                    int h0 = matchHi[cStart], h1 = matchHi[cEnd];
                    int hLo = Math.max(0, Math.min(h0, h1) - 4);
                    int hHi = Math.min(hr.xz.size() - 1, Math.max(h0, h1) + 4);
                    double tHx = hr.xz.get(hHi)[0] - hr.xz.get(hLo)[0];
                    double tHz = hr.xz.get(hHi)[1] - hr.xz.get(hLo)[1];
                    double absCos = Math.abs(tRx * tHx + tRz * tHz)
                            / (Math.max(1e-4, Math.hypot(tRx, tRz)) * Math.max(1e-4, Math.hypot(tHx, tHz)));
                    boolean crispCrossing = (spanLen <= 38 && absCos <= 0.72);

                    int maxAbsDy = 0;
                    int minAbsDy = Integer.MAX_VALUE;
                    int signSum = 0;
                    for (int k = cStart; k <= cEnd; k++) {
                        int d = r.y[k] - hr.y[matchHi[k]];
                        int ad = Math.abs(d);
                        if (ad > maxAbsDy) maxAbsDy = ad;
                        if (ad < minAbsDy) minAbsDy = ad;
                        signSum += d;
                    }
                    if (maxAbsDy == 0) {
                        continue;
                    }
                    // Already cleanly full-span overpass at a crisp crossing
                    if (crispCrossing && minAbsDy >= overpassMinDy) {
                        markProtectedSpan(r, eqPinned, protectedPins.get(rIdx), protectedOverpass.get(rIdx), cStart, cEnd, maxRise);
                        int hMin = Integer.MAX_VALUE, hMax = Integer.MIN_VALUE;
                        for (int k = cStart; k <= cEnd; k++) {
                            if (matchHi[k] >= 0) {
                                hMin = Math.min(hMin, matchHi[k]);
                                hMax = Math.max(hMax, matchHi[k]);
                            }
                        }
                        if (hMin <= hMax) {
                            markProtectedSpan(hr, null, protectedPins.get(otherR), protectedOverpass.get(otherR), hMin - 4, hMax + 4, maxRise);
                        }
                        continue;
                    }

                    boolean solvedOverpass = false;
                    if (crispCrossing && cStart >= 14 && cEnd <= n - 15 && maxAbsDy >= 6) {
                        solvedOverpass = tryFullSpanOverpass(
                                r, hr, matchHi, cStart, cEnd, signSum >= 0,
                                overpassMinDy, minAllowedY, maxRise, eqPinned
                        );
                        if (solvedOverpass) {
                            markProtectedSpan(r, eqPinned, protectedPins.get(rIdx), protectedOverpass.get(rIdx), cStart - 4, cEnd + 4, maxRise);
                            int hMin = Integer.MAX_VALUE, hMax = Integer.MIN_VALUE;
                            for (int k = cStart; k <= cEnd; k++) {
                                if (matchHi[k] >= 0) {
                                    hMin = Math.min(hMin, matchHi[k]);
                                    hMax = Math.max(hMax, matchHi[k]);
                                }
                            }
                            if (hMin <= hMax) {
                                markProtectedSpan(hr, null, protectedPins.get(otherR), protectedOverpass.get(otherR), hMin - 4, hMax + 4, maxRise);
                            }
                        }
                    }
                    if (!solvedOverpass) {
                        equalizeClusterAndBlend(r, hr, matchHi, cStart, cEnd, minAllowedY, maxRise, eqPinned, null);
                    }
                }
            }

            clampRouteSlopeSafe(r, eqPinned, minAllowedY, maxRise);

            // Insert finalized route points AFTER checking prior routes
            for (int i = 0; i < n; i++) {
                long bk = packXZ(r.xz.get(i)[0] >> 4, r.xz.get(i)[1] >> 4);
                spatialBuckets.computeIfAbsent(bk, k -> new ArrayList<>()).add(new int[]{rIdx, i});
            }
        }

        // Stage A: Unified Multi-Route Closest-Point Equalization across earlier routes (symmetric r<->hr), 8 passes max
        for (int convPass = 0; convPass < 8; convPass++) {
            boolean anyChanged = false;
            for (int rIdx = 1; rIdx < routes.size(); rIdx++) {
                PlannedRoute r = routes.get(rIdx);
                int n = r.xz.size();
                boolean[] routeOverpass = protectedOverpass.get(rIdx);
                int[] minRefY = new int[n];
                int[] maxRefY = new int[n];
                java.util.Arrays.fill(minRefY, Integer.MAX_VALUE);
                java.util.Arrays.fill(maxRefY, Integer.MIN_VALUE);
                boolean[] hasOverlap = new boolean[n];
                boolean[] needEq = new boolean[n];

                for (int otherR = 0; otherR < rIdx; otherR++) {
                    PlannedRoute hr = routes.get(otherR);
                    double overlapThresh = (r.width + hr.width) * 0.5 + 3.0;
                    int[] rToHr = findClosestRouteOverlaps(r, hr, otherR, overlapThresh, spatialBuckets);
                    int[] hrToR = findClosestRouteOverlaps(hr, r, rIdx, overlapThresh, spatialBuckets);

                    for (int k = 1; k < n - 1; k++) {
                        int hi = rToHr[k];
                        if (hi < 0 || routeOverpass[k]) continue;
                        int hy = hr.y[hi];
                        int ady = Math.abs(r.y[k] - hy);
                        if (ady >= overpassMinDy) continue;
                        hasOverlap[k] = true;
                        if (hy < minRefY[k]) minRefY[k] = hy;
                        if (hy > maxRefY[k]) maxRefY[k] = hy;
                        if (ady >= 1) needEq[k] = true;
                    }
                    for (int hi = 0; hi < hrToR.length; hi++) {
                        int k = hrToR[hi];
                        if (k <= 0 || k >= n - 1 || routeOverpass[k] || rToHr[k] >= 0) continue;
                        int hy = hr.y[hi];
                        int ady = Math.abs(r.y[k] - hy);
                        if (ady >= overpassMinDy) continue;
                        hasOverlap[k] = true;
                        if (hy < minRefY[k]) minRefY[k] = hy;
                        if (hy > maxRefY[k]) maxRefY[k] = hy;
                        if (ady >= 1) needEq[k] = true;
                    }
                }

                int[] targetY = new int[n];
                java.util.Arrays.fill(targetY, -1);
                boolean[] blendStopMask = new boolean[n];
                for (int k = 0; k < n; k++) {
                    blendStopMask[k] = hasOverlap[k] || routeOverpass[k];
                    if (hasOverlap[k]) {
                        targetY[k] = Math.max(minAllowedY, (int) Math.round((minRefY[k] + maxRefY[k]) * 0.5));
                    }
                }

                int i = 0;
                while (i < n) {
                    if (!hasOverlap[i]) {
                        i++;
                        continue;
                    }
                    int cStart = i;
                    boolean clusterNeedsEq = needEq[i];
                    boolean hasDiff = r.y[i] != targetY[i];
                    while (i + 1 < n && hasOverlap[i + 1]) {
                        i++;
                        if (needEq[i]) clusterNeedsEq = true;
                        if (r.y[i] != targetY[i]) hasDiff = true;
                    }
                    int cEnd = i;
                    i++;
                    if (!clusterNeedsEq || !hasDiff) continue;

                    Set<Integer> clusterPins = new HashSet<>(protectedPins.get(rIdx));
                    equalizeClusterTargets(r, targetY, hasOverlap, cStart, cEnd, minAllowedY, maxRise, clusterPins, blendStopMask);
                    clampRouteSlopeSafe(r, clusterPins, protectedPins.get(rIdx), minAllowedY, maxRise);
                    anyChanged = true;
                }
            }
            if (!anyChanged) break;
        }

        // Stage B: Two-phase Symmetric Relaxation: first eliminate ALL [2..overpassMinDy-1] gaps, then close remaining dy==1 gaps!
        for (int minGap = 2; minGap >= 1; minGap--) {
            int maxPasses = (minGap == 2) ? 10 : 6;
            for (int symPass = 0; symPass < maxPasses; symPass++) {
                boolean anyForbidden = false;
                boolean[] routeModified = new boolean[routes.size()];
                @SuppressWarnings("unchecked")
                Set<Integer>[] symPins = new Set[routes.size()];
                for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
                    symPins[rIdx] = new HashSet<>(protectedPins.get(rIdx));
                }

                for (int a = 0; a < routes.size(); a++) {
                    PlannedRoute ra = routes.get(a);
                    boolean[] opA = protectedOverpass.get(a);
                    for (int b = a + 1; b < routes.size(); b++) {
                        PlannedRoute rb = routes.get(b);
                        boolean[] opB = protectedOverpass.get(b);
                        double overlapThresh = (ra.width + rb.width) * 0.5 + 3.0;
                        int[] aToB = findClosestRouteOverlaps(ra, rb, b, overlapThresh, spatialBuckets);
                        int[] bToA = findClosestRouteOverlaps(rb, ra, a, overlapThresh, spatialBuckets);

                        Map<Integer, Integer> nudgeA = new LinkedHashMap<>();
                        Map<Integer, Integer> nudgeB = new LinkedHashMap<>();
                        Map<Integer, Integer> prioA = new HashMap<>();
                        Map<Integer, Integer> prioB = new HashMap<>();
                        for (int ia = 0; ia < ra.xz.size(); ia++) {
                            int ib = aToB[ia];
                            if (ib < 0) continue;
                            int ady = Math.abs(ra.y[ia] - rb.y[ib]);
                            if (ady >= minGap && ady < overpassMinDy) {
                                anyForbidden = true;
                                boolean freeA = ia > 0 && ia < ra.xz.size() - 1 && !opA[ia] && !symPins[a].contains(ia);
                                boolean freeB = ib > 0 && ib < rb.xz.size() - 1 && !opB[ib] && !symPins[b].contains(ib);
                                int sumY = ra.y[ia] + rb.y[ib];
                                int midY = Math.max(minAllowedY, ((symPass & 1) == 0) ? (sumY / 2) : ((sumY + 1) / 2));
                                if (freeA && ady > prioA.getOrDefault(ia, 0)) {
                                    prioA.put(ia, ady);
                                    nudgeA.put(ia, freeB ? midY : rb.y[ib]);
                                }
                                if (freeB && ady > prioB.getOrDefault(ib, 0)) {
                                    prioB.put(ib, ady);
                                    nudgeB.put(ib, freeA ? midY : ra.y[ia]);
                                }
                            }
                        }
                        for (int ib = 0; ib < rb.xz.size(); ib++) {
                            int ia = bToA[ib];
                            if (ia < 0) continue;
                            int ady = Math.abs(ra.y[ia] - rb.y[ib]);
                            if (ady >= minGap && ady < overpassMinDy) {
                                anyForbidden = true;
                                boolean freeA = ia > 0 && ia < ra.xz.size() - 1 && !opA[ia] && !symPins[a].contains(ia);
                                boolean freeB = ib > 0 && ib < rb.xz.size() - 1 && !opB[ib] && !symPins[b].contains(ib);
                                int sumY = ra.y[ia] + rb.y[ib];
                                int midY = Math.max(minAllowedY, ((symPass & 1) == 0) ? (sumY / 2) : ((sumY + 1) / 2));
                                if (freeA && ady > prioA.getOrDefault(ia, 0)) {
                                    prioA.put(ia, ady);
                                    nudgeA.put(ia, freeB ? midY : rb.y[ib]);
                                }
                                if (freeB && ady > prioB.getOrDefault(ib, 0)) {
                                    prioB.put(ib, ady);
                                    nudgeB.put(ib, freeA ? midY : ra.y[ia]);
                                }
                            }
                        }
                        if (minGap == 2) {
                            // Also catch ribbon-edge touches (d <= halfW_a + halfW_b + 1.6) where closest-point matched a different point on rb!
                            double touchThresh = (ra.width / 2 + rb.width / 2) + 1.6;
                            for (int ia = 0; ia < ra.xz.size(); ia++) {
                                int ax = ra.xz.get(ia)[0], az = ra.xz.get(ia)[1];
                                int bx = ax >> 4, bz = az >> 4;
                                for (int dx = -1; dx <= 1; dx++) {
                                    for (int dz = -1; dz <= 1; dz++) {
                                        List<int[]> refs = spatialBuckets.get(packXZ(bx + dx, bz + dz));
                                        if (refs == null) continue;
                                        for (int[] ref : refs) {
                                            if (ref[0] != b) continue;
                                            int ib = ref[1];
                                            double d = Math.hypot(ax - rb.xz.get(ib)[0], az - rb.xz.get(ib)[1]);
                                            if (d > touchThresh) continue;
                                            int ady = Math.abs(ra.y[ia] - rb.y[ib]);
                                            if (ady >= 2 && ady < overpassMinDy) {
                                                anyForbidden = true;
                                                boolean freeA = ia > 0 && ia < ra.xz.size() - 1 && !opA[ia] && !symPins[a].contains(ia);
                                                boolean freeB = ib > 0 && ib < rb.xz.size() - 1 && !opB[ib] && !symPins[b].contains(ib);
                                                int sumY = ra.y[ia] + rb.y[ib];
                                                int midY = Math.max(minAllowedY, ((symPass & 1) == 0) ? (sumY / 2) : ((sumY + 1) / 2));
                                                if (freeA && ady > prioA.getOrDefault(ia, 0)) {
                                                    prioA.put(ia, ady);
                                                    nudgeA.put(ia, freeB ? midY : rb.y[ib]);
                                                }
                                                if (freeB && ady > prioB.getOrDefault(ib, 0)) {
                                                    prioB.put(ib, ady);
                                                    nudgeB.put(ib, freeA ? midY : ra.y[ia]);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!nudgeA.isEmpty()) {
                            applyResidualNudges(ra, nudgeA, minAllowedY, maxRise, symPins, a);
                            routeModified[a] = true;
                        }
                        if (!nudgeB.isEmpty()) {
                            applyResidualNudges(rb, nudgeB, minAllowedY, maxRise, symPins, b);
                            routeModified[b] = true;
                        }
                    }
                }
                for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
                    if (routeModified[rIdx] && symPins[rIdx] != null) {
                        clampRouteSlopeSafe(routes.get(rIdx), symPins[rIdx], protectedPins.get(rIdx), minAllowedY, maxRise);
                    }
                }
                if (!anyForbidden) break;
            }
        }

        // Stage C: Per-point coplanar exact-snap pass over combined ribbon touch width: copy earlier route's exact integer Y
        // whenever locally slope-valid AND introduces zero forbidden [3..overpassMinDy-1] gaps with any 3rd route!
        for (int rIdx = 1; rIdx < routes.size(); rIdx++) {
            PlannedRoute r = routes.get(rIdx);
            int n = r.xz.size();
            boolean[] opR = protectedOverpass.get(rIdx);
            Set<Integer> rProt = protectedPins.get(rIdx);
            for (int otherR = 0; otherR < rIdx; otherR++) {
                PlannedRoute hr = routes.get(otherR);
                double snapThresh = (r.width + hr.width) * 0.5 + 1.5;
                int[] match = findClosestRouteOverlaps(r, hr, otherR, snapThresh, spatialBuckets);
                for (int k = 1; k < n - 1; k++) {
                    int hi = match[k];
                    if (hi < 0 || opR[k] || rProt.contains(k)) continue;
                    int targetY = Math.max(minAllowedY, hr.y[hi]);
                    int ady = Math.abs(r.y[k] - targetY);
                    if (ady >= 1 && ady <= 2) {
                        int oldY = r.y[k];
                        r.y[k] = targetY;
                        boolean ok = true;
                        int lo = Math.max(0, k - 30);
                        int hiIdx = Math.min(n - 1, k + 30);
                        int kx = r.xz.get(k)[0], kz = r.xz.get(k)[1];
                        if (Math.abs(r.y[k] - r.y[k - 1]) > 1 || Math.abs(r.y[k + 1] - r.y[k]) > 1) {
                            ok = false;
                        } else {
                            for (int j = lo; j <= hiIdx; j++) {
                                if (j == k) continue;
                                double d = Math.hypot(r.xz.get(j)[0] - kx, r.xz.get(j)[1] - kz);
                                if (d <= 10.0) {
                                    int maxDiff = d <= 4.0 ? 1 : maxRise;
                                    if (Math.abs(r.y[j] - targetY) > maxDiff) {
                                        ok = false;
                                        break;
                                    }
                                }
                            }
                        }
                        if (ok) {
                            int bx = kx >> 4, bz = kz >> 4;
                            for (int dx = -1; dx <= 1 && ok; dx++) {
                                for (int dz = -1; dz <= 1 && ok; dz++) {
                                    List<int[]> refs = spatialBuckets.get(packXZ(bx + dx, bz + dz));
                                    if (refs == null) continue;
                                    for (int[] ref : refs) {
                                        if (ref[0] == rIdx) continue;
                                        PlannedRoute or2 = routes.get(ref[0]);
                                        int oi = ref[1];
                                        double t3 = (r.width + or2.width) * 0.5 + 2.5;
                                        if (Math.hypot(kx - or2.xz.get(oi)[0], kz - or2.xz.get(oi)[1]) <= t3) {
                                            int dy3 = Math.abs(targetY - or2.y[oi]);
                                            if (dy3 >= 3 && dy3 < overpassMinDy) {
                                                ok = false;
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (!ok) {
                            r.y[k] = oldY;
                        }
                    }
                }
            }
        }

        // Clear and recompute crisp BIT_JUNCTION / BIT_OVERPASS / BIT_UNDERPASS flags strictly from finalized deckY
        for (PlannedRoute r : routes) {
            int n = r.xz.size();
            for (int i = 0; i < n; i++) {
                r.flags[i] &= ~(BIT_JUNCTION | BIT_OVERPASS | BIT_UNDERPASS);
            }
            for (int k = 0; k < Math.min(6, n); k++) r.flags[k] |= BIT_JUNCTION;
            for (int k = Math.max(0, n - 6); k < n; k++) r.flags[k] |= BIT_JUNCTION;
            for (int sp : r.stationPins) {
                if (sp >= 0 && sp < n) r.flags[sp] |= BIT_JUNCTION;
            }
        }

        for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
            PlannedRoute r = routes.get(rIdx);
            int n = r.xz.size();
            for (int i = 0; i < n; i++) {
                int rx = r.xz.get(i)[0];
                int rz = r.xz.get(i)[1];
                int bx = rx >> 4;
                int bz = rz >> 4;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        List<int[]> refs = spatialBuckets.get(packXZ(bx + dx, bz + dz));
                        if (refs == null) continue;
                        for (int[] ref : refs) {
                            int otherR = ref[0];
                            if (otherR <= rIdx) continue;
                            PlannedRoute hr = routes.get(otherR);
                            int hi = ref[1];
                            double d = Math.hypot(rx - hr.xz.get(hi)[0], rz - hr.xz.get(hi)[1]);
                            double juncThresh = (r.width + hr.width) * 0.5 + 2.0;
                            double overThresh = (r.width + hr.width) * 0.5 + 3.0;
                            int signedDy = r.y[i] - hr.y[hi];
                            int dy = Math.abs(signedDy);
                            if (d <= juncThresh && dy <= 2) {
                                for (int k = Math.max(0, i - 4); k <= Math.min(n - 1, i + 4); k++) {
                                    r.flags[k] |= BIT_JUNCTION;
                                }
                                for (int k = Math.max(0, hi - 4); k <= Math.min(hr.xz.size() - 1, hi + 4); k++) {
                                    hr.flags[k] |= BIT_JUNCTION;
                                }
                            } else if (d <= overThresh && dy >= overpassMinDy) {
                                PlannedRoute upper = signedDy > 0 ? r : hr;
                                PlannedRoute lower = signedDy > 0 ? hr : r;
                                int uIdx = signedDy > 0 ? i : hi;
                                int lIdx = signedDy > 0 ? hi : i;
                                for (int k = Math.max(0, uIdx - 6); k <= Math.min(upper.xz.size() - 1, uIdx + 6); k++) {
                                    upper.flags[k] |= BIT_OVERPASS | BIT_BRIDGE;
                                }
                                for (int k = Math.max(0, lIdx - 6); k <= Math.min(lower.xz.size() - 1, lIdx + 6); k++) {
                                    lower.flags[k] |= BIT_UNDERPASS | BIT_JUNCTION;
                                }
                            }
                        }
                    }
                }
            }
        }

        // Final Flag Re-Classification Pass: re-evaluate BIT_BRIDGE / BIT_TUNNEL against finalized deckY + cross-slope
        for (PlannedRoute r : routes) {
            int n = r.xz.size();
            int halfW = Math.max(2, r.width / 2);
            int bridgeThresh = cfg.roads().bridgeValleyThreshold();
            int tunnelThresh = cfg.roads().tunnelMountainThreshold();
            for (int i = 0; i < n; i++) {
                int rx = r.xz.get(i)[0];
                int rz = r.xz.get(i)[1];
                int p0x = r.xz.get(Math.max(0, i - 1))[0];
                int p0z = r.xz.get(Math.max(0, i - 1))[1];
                int p1x = r.xz.get(Math.min(n - 1, i + 1))[0];
                int p1z = r.xz.get(Math.min(n - 1, i + 1))[1];
                double tdx = p1x - p0x;
                double tdz = p1z - p0z;
                double tlen = Math.max(1e-4, Math.hypot(tdx, tdz));
                int nx = (int) Math.round((-tdz / tlen) * halfW);
                int nz = (int) Math.round((tdx / tlen) * halfW);

                TerrainGrid.ColumnSample col = grid.sample(rx, rz);
                int surf = col.surfaceY() - 1;
                int minSideSurf = Math.min(
                        grid.sample(rx + nx, rz + nz).surfaceY(),
                        grid.sample(rx - nx, rz - nz).surfaceY()
                ) - 1;

                boolean overpass = (r.flags[i] & BIT_OVERPASS) != 0;
                boolean underpass = (r.flags[i] & BIT_UNDERPASS) != 0;
                int dy = r.y[i] - surf;
                int sideDy = r.y[i] - minSideSurf;
                if (overpass || col.isWater() || dy >= bridgeThresh || (sideDy >= bridgeThresh + 2 && dy >= 4)) {
                    r.flags[i] |= BIT_BRIDGE;
                    r.flags[i] &= ~BIT_TUNNEL;
                } else if (!underpass && (surf - r.y[i]) >= tunnelThresh && r.y[i] >= cfg.minCutY() + 1) {
                    r.flags[i] |= BIT_TUNNEL;
                    r.flags[i] &= ~BIT_BRIDGE;
                } else {
                    r.flags[i] &= ~(BIT_BRIDGE | BIT_TUNNEL);
                }
            }
            cleanupShortTunnels(r.flags, 6);
            markRampSlabFlags(r.y, r.flags);
        }

        // Cross-Route Ramp-Slab Sync Pass: whenever two distinct routes' ribbons touch/overlap with |dy| == 1,
        // mark the higher point (y = Y) with BIT_RAMP_SLAB (top = Y + 0.5) so the boundary delta drops from 1.0 to <= 0.5!
        // Snapshot initial BIT_RAMP_SLAB flags so we never cascade-downgrade two touching routes (Y+0.5 next to Y-0.5)!
        boolean[][] origSlab = new boolean[routes.size()][];
        for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
            PlannedRoute r = routes.get(rIdx);
            origSlab[rIdx] = new boolean[r.xz.size()];
            for (int i = 0; i < r.xz.size(); i++) {
                origSlab[rIdx][i] = (r.flags[i] & BIT_RAMP_SLAB) != 0;
            }
        }
        for (int rIdx = 0; rIdx < routes.size(); rIdx++) {
            PlannedRoute r = routes.get(rIdx);
            int n = r.xz.size();
            Set<Integer> rProt = protectedPins.get(rIdx);
            for (int i = 0; i < n; i++) {
                if (origSlab[rIdx][i] || rProt.contains(i)) continue;
                int ry = r.y[i];
                // Do not downgrade to bottom slab if immediately adjacent to a higher y+1 point on this route
                if ((i > 0 && r.y[i - 1] > ry) || (i + 1 < n && r.y[i + 1] > ry)) continue;
                int rx = r.xz.get(i)[0];
                int rz = r.xz.get(i)[1];
                int bx = rx >> 4;
                int bz = rz >> 4;
                boolean touchesLowerFull = false;
                boolean touchesHigher = false;
                for (int dx = -1; dx <= 1 && !touchesHigher; dx++) {
                    for (int dz = -1; dz <= 1 && !touchesHigher; dz++) {
                        List<int[]> refs = spatialBuckets.get(packXZ(bx + dx, bz + dz));
                        if (refs == null) continue;
                        for (int[] ref : refs) {
                            if (ref[0] == rIdx) continue;
                            PlannedRoute hr = routes.get(ref[0]);
                            int hi = ref[1];
                            double touchDist = (r.width + hr.width) * 0.5 + 1.8;
                            if (Math.hypot(rx - hr.xz.get(hi)[0], rz - hr.xz.get(hi)[1]) > touchDist) continue;
                            if (hr.y[hi] == ry + 1) {
                                touchesHigher = true;
                                break;
                            }
                            if (hr.y[hi] == ry - 1 && !origSlab[ref[0]][hi]) {
                                touchesLowerFull = true;
                            }
                        }
                    }
                }
                if (touchesLowerFull && !touchesHigher) {
                    r.flags[i] |= BIT_RAMP_SLAB;
                }
            }
        }
    }

    private static int[] findClosestRouteOverlaps(
            PlannedRoute r, PlannedRoute hr, int targetRouteIdx, double thresh, Map<Long, List<int[]>> spatialBuckets
    ) {
        int n = r.xz.size();
        int[] matchHi = new int[n];
        java.util.Arrays.fill(matchHi, -1);
        for (int i = 0; i < n; i++) {
            int rx = r.xz.get(i)[0];
            int rz = r.xz.get(i)[1];
            int bx = rx >> 4;
            int bz = rz >> 4;
            double bestD = thresh;
            int bestHi = -1;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    List<int[]> refs = spatialBuckets.get(packXZ(bx + dx, bz + dz));
                    if (refs == null) continue;
                    for (int[] ref : refs) {
                        if (ref[0] != targetRouteIdx) continue;
                        int hi = ref[1];
                        double d = Math.hypot(rx - hr.xz.get(hi)[0], rz - hr.xz.get(hi)[1]);
                        if (d <= bestD) {
                            bestD = d;
                            bestHi = hi;
                        }
                    }
                }
            }
            matchHi[i] = bestHi;
        }
        return matchHi;
    }

    private static boolean canSafelyPin(PlannedRoute r, Set<Integer> existingPins, int idx, int targetY, int maxRise) {
        int n = r.xz.size();
        if (idx <= 0 || idx >= n - 1) return true;
        double maxGrad = Math.max(0.10, (maxRise - 0.10) / 10.0);
        int xi = r.xz.get(idx)[0];
        int zi = r.xz.get(idx)[1];
        for (int p : existingPins) {
            if (p < 0 || p >= n || p == idx) continue;
            double d = Math.hypot(xi - r.xz.get(p)[0], zi - r.xz.get(p)[1]);
            if (d * maxGrad < Math.abs(targetY - r.y[p])) {
                return false;
            }
        }
        return true;
    }

    private static boolean tryFullSpanOverpass(
            PlannedRoute r, PlannedRoute hr, int[] matchHi, int cStart, int cEnd, boolean preferUpper,
            int overpassMinDy, int minAllowedY, int maxRise, Set<Integer> pinnedOut
    ) {
        int n = r.xz.size();
        boolean[] modes = preferUpper ? new boolean[]{true, false} : new boolean[]{false, true};
        for (boolean liftAbove : modes) {
            int[] cand = r.y.clone();
            int extLo = Math.max(1, cStart - 5);
            int extHi = Math.min(n - 2, cEnd + 5);
            Set<Integer> trialPins = new HashSet<>(pinnedOut);
            trialPins.add(0);
            trialPins.add(n - 1);

            for (int k = extLo; k <= extHi; k++) {
                int refHi = matchHi[Math.max(cStart, Math.min(cEnd, k))];
                if (refHi < 0) continue;
                int target = liftAbove
                        ? Math.max(cand[k], hr.y[refHi] + overpassMinDy)
                        : Math.max(minAllowedY, Math.min(cand[k], hr.y[refHi] - overpassMinDy));
                cand[k] = target;
                double dS = Math.hypot(r.xz.get(k)[0] - r.xz.get(0)[0], r.xz.get(k)[1] - r.xz.get(0)[1]);
                double dE = Math.hypot(r.xz.get(k)[0] - r.xz.get(n - 1)[0], r.xz.get(k)[1] - r.xz.get(n - 1)[1]);
                double mg = Math.max(0.10, (maxRise - 0.15) / 10.0);
                if (dS * mg >= Math.abs(target - r.y[0]) && dE * mg >= Math.abs(target - r.y[n - 1])) {
                    trialPins.add(k);
                }
            }
            int leadSpan = 42;
            for (int k = Math.max(1, extLo - leadSpan); k < extLo; k++) {
                double t = (k - (extLo - leadSpan)) / (double) Math.max(1, leadSpan);
                cand[k] = (int) Math.round(cand[k] * (1.0 - t) + cand[extLo] * t);
            }
            for (int k = extHi + 1; k <= Math.min(n - 2, extHi + leadSpan); k++) {
                double t = ((extHi + leadSpan) - k) / (double) Math.max(1, leadSpan);
                cand[k] = (int) Math.round(cand[k] * (1.0 - t) + cand[extHi] * t);
            }

            int[] clamped = enforceMaxSlope2Per10(r.xz, cand, trialPins, minAllowedY, maxRise);
            if (!validateMaxSlopeArrays(r.xz, clamped, maxRise)) continue;

            boolean cleanSep = true;
            for (int k = Math.max(0, cStart - 2); k <= Math.min(n - 1, cEnd + 2); k++) {
                int hi = matchHi[k];
                if (hi < 0) continue;
                int sep = liftAbove ? (clamped[k] - hr.y[hi]) : (hr.y[hi] - clamped[k]);
                if (sep < overpassMinDy) {
                    cleanSep = false;
                    break;
                }
            }
            if (!cleanSep) continue;

            System.arraycopy(clamped, 0, r.y, 0, n);
            for (int k = cStart; k <= cEnd; k++) {
                if (canSafelyPin(r, pinnedOut, k, r.y[k], maxRise)) {
                    pinnedOut.add(k);
                }
            }
            return true;
        }
        return false;
    }

    private static void markProtectedSpan(
            PlannedRoute route, Set<Integer> eqPinned, Set<Integer> protectedPinSet,
            boolean[] protectedMask, int rawLo, int rawHi, int maxRise
    ) {
        int n = route.xz.size();
        int lo = Math.max(0, rawLo);
        int hi = Math.min(n - 1, rawHi);
        for (int k = lo; k <= hi; k++) {
            protectedMask[k] = true;
            if (k > 0 && k < n - 1 && canSafelyPin(route, protectedPinSet, k, route.y[k], maxRise)) {
                protectedPinSet.add(k);
                if (eqPinned != null) eqPinned.add(k);
            }
        }
    }

    private static void applyResidualNudges(
            PlannedRoute r, Map<Integer, Integer> nudges, int minAllowedY, int maxRise, Set<Integer>[] pinPool, int routeIdx
    ) {
        int n = r.xz.size();
        if (pinPool[routeIdx] == null) {
            pinPool[routeIdx] = new HashSet<>();
            pinPool[routeIdx].add(0);
            if (n > 1) pinPool[routeIdx].add(n - 1);
        }
        Set<Integer> pins = pinPool[routeIdx];
        for (Map.Entry<Integer, Integer> e : nudges.entrySet()) {
            int idx = e.getKey();
            if (idx <= 0 || idx >= n - 1 || pins.contains(idx)) continue;
            int target = Math.max(minAllowedY, e.getValue());
            r.y[idx] = target;
            if (canSafelyPin(r, pins, idx, target, maxRise)) {
                pins.add(idx);
            }
            int lo = Math.max(1, idx - 24);
            for (int k = idx - 1; k >= lo; k--) {
                if (pins.contains(k) || nudges.containsKey(k)) break;
                double t = (k - lo) / (double) Math.max(1, idx - lo);
                r.y[k] = Math.max(minAllowedY, (int) Math.round(r.y[k] * (1.0 - t) + target * t));
            }
            int hi = Math.min(n - 2, idx + 24);
            for (int k = idx + 1; k <= hi; k++) {
                if (pins.contains(k) || nudges.containsKey(k)) break;
                double t = (hi - k) / (double) Math.max(1, hi - idx);
                r.y[k] = Math.max(minAllowedY, (int) Math.round(r.y[k] * (1.0 - t) + target * t));
            }
        }
    }

    private static void equalizeClusterAndBlend(
            PlannedRoute r, PlannedRoute hr, int[] matchHi, int cStart, int cEnd,
            int minAllowedY, int maxRise, Set<Integer> pinnedOut, boolean[] protectedBlendMask
    ) {
        int n = r.xz.size();
        int[] targetY = new int[n];
        boolean[] hasTarget = new boolean[n];
        for (int k = cStart; k <= cEnd; k++) {
            int hi = matchHi[k];
            if (hi >= 0) {
                targetY[k] = Math.max(minAllowedY, hr.y[hi]);
                hasTarget[k] = true;
            }
        }
        equalizeClusterTargets(r, targetY, hasTarget, cStart, cEnd, minAllowedY, maxRise, pinnedOut, protectedBlendMask);
    }

    private static void equalizeClusterTargets(
            PlannedRoute r, int[] targetY, boolean[] hasTarget, int cStart, int cEnd,
            int minAllowedY, int maxRise, Set<Integer> pinnedOut, boolean[] protectedBlendMask
    ) {
        int n = r.xz.size();
        List<int[]> changes = new ArrayList<>(Math.max(1, cEnd - cStart + 1));
        for (int k = cStart; k <= cEnd; k++) {
            if (hasTarget[k] && k > 0 && k < n - 1 && !pinnedOut.contains(k)) {
                int target = Math.max(minAllowedY, targetY[k]);
                int prev = r.y[k];
                r.y[k] = target;
                changes.add(new int[]{k, Math.abs(target - prev)});
            }
        }
        // Pin largest corrections first so minor neighboring steps don't lock out critical mid-height corrections
        changes.sort((a, b) -> Integer.compare(b[1], a[1]));
        for (int[] ch : changes) {
            int k = ch[0];
            if (k > 0 && k < n - 1 && canSafelyPin(r, pinnedOut, k, r.y[k], maxRise)) {
                pinnedOut.add(k);
            }
        }
        if (cStart > 1) {
            int deltaL = Math.abs(r.y[cStart - 1] - r.y[cStart]);
            int rampL = Math.max(40, deltaL * 8);
            int lo = Math.max(1, cStart - rampL);
            for (int k = cStart - 1; k >= lo; k--) {
                if (pinnedOut.contains(k) || (protectedBlendMask != null && protectedBlendMask[k])) break;
                double t = (k - lo) / (double) Math.max(1, cStart - lo);
                r.y[k] = Math.max(minAllowedY, (int) Math.round(r.y[k] * (1.0 - t) + r.y[cStart] * t));
            }
        }
        if (cEnd < n - 2) {
            int deltaR = Math.abs(r.y[cEnd + 1] - r.y[cEnd]);
            int rampR = Math.max(40, deltaR * 8);
            int hiBound = Math.min(n - 2, cEnd + rampR);
            for (int k = cEnd + 1; k <= hiBound; k++) {
                if (pinnedOut.contains(k) || (protectedBlendMask != null && protectedBlendMask[k])) break;
                double t = (hiBound - k) / (double) Math.max(1, hiBound - cEnd);
                r.y[k] = Math.max(minAllowedY, (int) Math.round(r.y[k] * (1.0 - t) + r.y[cEnd] * t));
            }
        }
    }

    private static void clampRouteSlopeSafe(PlannedRoute r, Set<Integer> preferredPins, int minAllowedY, int maxRise) {
        clampRouteSlopeSafe(r, preferredPins, null, minAllowedY, maxRise);
    }

    private static void clampRouteSlopeSafe(
            PlannedRoute r, Set<Integer> preferredPins, Set<Integer> fallbackPins, int minAllowedY, int maxRise
    ) {
        int n = r.xz.size();
        if (n <= 1) return;
        int[] clamped = enforceMaxSlope2Per10(r.xz, r.y, preferredPins, minAllowedY, maxRise);
        if (!validateMaxSlopeArrays(r.xz, clamped, maxRise)) {
            // Greedily retain all slope-feasible station/junction pins instead of silently discarding them!
            Set<Integer> prunedPins = new HashSet<>(r.stationPins);
            prunedPins.add(0);
            prunedPins.add(n - 1);
            if (fallbackPins != null) {
                for (int fp : fallbackPins) {
                    if (fp > 0 && fp < n - 1 && canSafelyPin(r, prunedPins, fp, r.y[fp], maxRise)) {
                        prunedPins.add(fp);
                    }
                }
            }
            if (preferredPins != null) {
                for (int pp : preferredPins) {
                    if (pp > 0 && pp < n - 1 && !prunedPins.contains(pp) && canSafelyPin(r, prunedPins, pp, r.y[pp], maxRise)) {
                        prunedPins.add(pp);
                    }
                }
            }
            clamped = enforceMaxSlope2Per10(r.xz, r.y, prunedPins, minAllowedY, maxRise);
        }
        if (!validateMaxSlopeArrays(r.xz, clamped, maxRise)) {
            Set<Integer> endPins = new HashSet<>(r.stationPins);
            endPins.add(0);
            endPins.add(n - 1);
            clamped = enforceMaxSlope2Per10(r.xz, clamped, endPins, minAllowedY, maxRise);
        }
        if (!validateMaxSlopeArrays(r.xz, clamped, maxRise)) {
            Set<Integer> hardEndPins = new HashSet<>();
            hardEndPins.add(0);
            hardEndPins.add(n - 1);
            clamped = enforceMaxSlope2Per10(r.xz, clamped, hardEndPins, minAllowedY, maxRise);
        }
        System.arraycopy(clamped, 0, r.y, 0, n);
    }

    private static boolean validateMaxSlopeArrays(List<int[]> xz, int[] y, int maxRisePer10) {
        int n = Math.min(xz.size(), y.length);
        for (int i = 0; i < n; i++) {
            int xi = xz.get(i)[0], zi = xz.get(i)[1], yi = y[i];
            if (i + 1 < n && Math.abs(y[i + 1] - yi) > 1) {
                return false;
            }
            for (int j = i + 1; j < n && j <= i + 30; j++) {
                int xj = xz.get(j)[0], zj = xz.get(j)[1], yj = y[j];
                if (Math.hypot(xj - xi, zj - zi) <= 10.0 && Math.abs(yj - yi) > maxRisePer10) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<RoadSegmentSpec> sliceRoutesIntoSegments(
            List<PlannedRoute> routes, int hqX, int hqZ, int[] hqBoxXZ, BuildingConfig cfg, TerrainGrid grid
    ) {
        List<RoadSegmentSpec> all = new ArrayList<>();
        int immRadius = cfg.roads().initialOutboundMeters();
        for (PlannedRoute r : routes) {
            all.addAll(sliceSingleRoute(r.id, 1, r, hqX, hqZ, hqBoxXZ, immRadius, cfg, grid));
        }
        return all;
    }

    private static double distOutsideBox(int x, int z, int[] boxXZ) {
        if (boxXZ == null || boxXZ.length < 4) return Double.MAX_VALUE;
        int dx = Math.max(0, Math.max(boxXZ[0] - x, x - boxXZ[2]));
        int dz = Math.max(0, Math.max(boxXZ[1] - z, z - boxXZ[3]));
        return Math.hypot(dx, dz);
    }

    private static List<RoadSegmentSpec> sliceSingleRoute(
            String prefix, int visualTier, PlannedRoute route,
            int hqX, int hqZ, int[] hqBoxXZ, int immediateRadius,
            BuildingConfig cfg, TerrainGrid grid
    ) {
        int n = route.xz.size();
        if (n == 0) return List.of();
        int segmentLen = 48;
        int half = route.width / 2 + 2;
        List<RoadSegmentSpec> out = new ArrayList<>();
        int segIdx = 0;

        int i = 0;
        while (i < n - 1 || (i == 0 && n == 1)) {
            int splitIdx = Math.min(n - 1, i + segmentLen);
            // Avoid slicing a 48m segment seam right next to a ramp slab on a slope:
            // Tier 1: flat plateau of radius >= 2 (no ramp slab in cand-2..cand+2)
            // Tier 2: on a continuous ramp with no flat plateau, slice directly ON a BIT_RAMP_SLAB midpoint (y+0.5 is within 0.5 of BOTH sides!)
            if (splitIdx < n - 1) {
                int bestCand = splitIdx;
                int bestScore = Integer.MIN_VALUE;
                for (int off = -14; off <= 14; off++) {
                    int cand = splitIdx + off;
                    if (cand <= i + 10 || cand >= n - 4) continue;
                    int y0 = route.y[cand];
                    boolean isSlab = (route.flags[cand] & BIT_RAMP_SLAB) != 0;
                    int score;
                    if (!isSlab) {
                        int flatR = 0;
                        for (int r = 1; r <= 6; r++) {
                            if (cand - r < 0 || cand + r >= n) break;
                            if (route.y[cand - r] == y0 && route.y[cand + r] == y0
                                    && (route.flags[cand - r] & BIT_RAMP_SLAB) == 0
                                    && (route.flags[cand + r] & BIT_RAMP_SLAB) == 0) {
                                flatR = r;
                            } else {
                                break;
                            }
                        }
                        score = (flatR >= 4 ? 1400 + flatR * 80 : (flatR >= 2 ? 900 + flatR * 80 : flatR * 100)) - Math.abs(off) * 2;
                    } else {
                        // Midpoint slab: both neighbors (y0-1 full and y0 full) are within 0.5 blocks!
                        score = 650 - Math.abs(off) * 2;
                    }
                    if ((route.flags[cand] & BIT_JUNCTION) == 0) score += 20;
                    // Strongly prefer straight seams over cand-6..cand+6 so adjacent segments share collinear clip planes
                    if (cand >= 6 && cand + 6 < n) {
                        double dx1 = route.xz.get(cand)[0] - route.xz.get(cand - 6)[0];
                        double dz1 = route.xz.get(cand)[1] - route.xz.get(cand - 6)[1];
                        double dx2 = route.xz.get(cand + 6)[0] - route.xz.get(cand)[0];
                        double dz2 = route.xz.get(cand + 6)[1] - route.xz.get(cand)[1];
                        double l1 = Math.hypot(dx1, dz1), l2 = Math.hypot(dx2, dz2);
                        if (l1 > 1e-3 && l2 > 1e-3) {
                            double cos = (dx1 * dx2 + dz1 * dz2) / (l1 * l2);
                            score += (int) Math.round(cos * 350.0);
                        }
                    }
                    if (cand >= 1 && cand + 1 < n) {
                        int d1x = route.xz.get(cand)[0] - route.xz.get(cand - 1)[0];
                        int d1z = route.xz.get(cand)[1] - route.xz.get(cand - 1)[1];
                        int d2x = route.xz.get(cand + 1)[0] - route.xz.get(cand)[0];
                        int d2z = route.xz.get(cand + 1)[1] - route.xz.get(cand)[1];
                        if (d1x == d2x && d1z == d2z) {
                            score += 180;
                        }
                    }
                    if (score > bestScore) {
                        bestScore = score;
                        bestCand = cand;
                    }
                }
                splitIdx = bestCand;
            }
            int end = splitIdx + 1;
            List<int[]> packed = new ArrayList<>(end - i);
            int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            double minDist = Double.MAX_VALUE;
            double minEdgeDist = Double.MAX_VALUE;

            int startTangBits = 0;
            if (i > 0) {
                int aT = Math.max(0, i - 3);
                int bT = Math.min(n - 1, i + 3);
                startTangBits = packSeamTangent(
                        route.xz.get(bT)[0] - route.xz.get(aT)[0],
                        route.xz.get(bT)[1] - route.xz.get(aT)[1]
                );
            }
            int endTangBits = 0;
            if (splitIdx < n - 1) {
                int aT = Math.max(0, splitIdx - 3);
                int bT = Math.min(n - 1, splitIdx + 3);
                endTangBits = packSeamTangent(
                        route.xz.get(bT)[0] - route.xz.get(aT)[0],
                        route.xz.get(bT)[1] - route.xz.get(aT)[1]
                );
            }
            for (int k = i; k < end; k++) {
                int x = route.xz.get(k)[0];
                int y = route.y[k];
                int z = route.xz.get(k)[1];
                int fl = route.flags[k];
                if (k == i && i > 0) fl |= BIT_SEAM_START | startTangBits;
                if (k == end - 1 && splitIdx < n - 1) fl |= BIT_SEAM_END | endTangBits;
                packed.add(new int[]{x, y, z, fl});

                minX = Math.min(minX, x - half);
                maxX = Math.max(maxX, x + half);
                minZ = Math.min(minZ, z - half);
                maxZ = Math.max(maxZ, z + half);
                int ground = Math.max(cfg.minWritableY(), grid.sample(x, z).floorY());
                minY = Math.min(minY, Math.min(y - 1, ground));
                maxY = Math.max(maxY, y + cfg.roads().roadClearanceHeight() + 3);
                double dHq = Math.hypot(x - hqX, z - hqZ);
                minDist = Math.min(minDist, dHq);
                minEdgeDist = Math.min(minEdgeDist, hqBoxXZ != null ? distOutsideBox(x, z, hqBoxXZ) : dHq);
            }
            boolean immediate = minEdgeDist <= immediateRadius;
            out.add(new RoadSegmentSpec(
                    prefix + "_seg" + (segIdx++),
                    visualTier,
                    route.width,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minDist,
                    immediate,
                    Collections.unmodifiableList(packed)
            ));
            if (splitIdx >= n - 1) break;
            i = splitIdx;
        }
        return out;
    }

    // =========================================================================
    // STAGE 4: 2-Pass Distance-Field Ribbon Rasterization (0 Tunnel Walls in Junctions)
    // =========================================================================

    public static List<CompoundLayoutPlanner.PlannedBlock> rasterizeSegment(
            RoadSegmentSpec seg,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        List<int[]> rawPts = seg.centerlineXZ();
        if (rawPts == null || rawPts.isEmpty()) return List.of();

        int n = rawPts.size();
        int[] cx = new int[n];
        int[] cy = new int[n];
        int[] cz = new int[n];
        int[] cFlags = new int[n];
        boolean has3DY = rawPts.get(0).length >= 3;

        for (int i = 0; i < n; i++) {
            int[] p = rawPts.get(i);
            cx[i] = p[0];
            if (has3DY) {
                cy[i] = Math.max(cfg.minWritableY() + 1, p[1]);
                cz[i] = p[2];
                cFlags[i] = p.length >= 4 ? p[3] : 0;
            } else {
                cz[i] = p[1];
                TerrainGrid.ColumnSample col = grid.sample(cx[i], cz[i]);
                cy[i] = Math.max(cfg.minWritableY() + 2, col.isWater() ? col.surfaceY() + cfg.roads().bridgeClearanceAboveWater() : col.surfaceY() - 1);
                cFlags[i] = col.isWater() ? BIT_BRIDGE : 0;
            }
        }
        if (!has3DY) {
            markRampSlabFlags(cy, cFlags);
        }

        int halfW = seg.width() / 2;
        double maxRibbonDist = halfW + 0.42;
        double shoulderMaxDist = halfW + 2.42;
        int searchR = halfW + 3;
        int minClear = Math.max(5, cfg.roads().roadClearanceHeight());
        RoadTierStyle style = styleForTier(seg.roadTier());

        Map<Long, double[]> ribbon = new LinkedHashMap<>();
        // Use exact shared central seam tangent packed in BIT_SEAM_TANGENT so adjacent segments share the EXACT same clip plane!
        int startStep = Math.min(n - 1, 3);
        double startDx = ((cFlags[0] & BIT_SEAM_TANGENT) != 0)
                ? unpackSeamDx(cFlags[0])
                : (n > 1 ? cx[startStep] - cx[0] : 1.0);
        double startDz = ((cFlags[0] & BIT_SEAM_TANGENT) != 0)
                ? unpackSeamDz(cFlags[0])
                : (n > 1 ? cz[startStep] - cz[0] : 0.0);
        double startLen = Math.max(1e-4, Math.hypot(startDx, startDz));
        double startUtx = startDx / startLen;
        double startUtz = startDz / startLen;
        int endStep = Math.max(0, n - 1 - 3);
        double lastDx = ((cFlags[n - 1] & BIT_SEAM_TANGENT) != 0)
                ? unpackSeamDx(cFlags[n - 1])
                : (n > 1 ? cx[n - 1] - cx[endStep] : 1.0);
        double lastDz = ((cFlags[n - 1] & BIT_SEAM_TANGENT) != 0)
                ? unpackSeamDz(cFlags[n - 1])
                : (n > 1 ? cz[n - 1] - cz[endStep] : 0.0);
        double endLen = Math.max(1e-4, Math.hypot(lastDx, lastDz));
        double endUtx = lastDx / endLen;
        double endUtz = lastDz / endLen;
        int capClipSpan = Math.max(halfW + 6, 14);
        boolean clipSeamStart = n > 1 && (cFlags[0] & BIT_SEAM_START) != 0;
        boolean clipSeamEnd = n > 1 && (cFlags[n - 1] & BIT_SEAM_END) != 0;
        for (int i = 0; i < n; i++) {
            int x0 = cx[i], z0 = cz[i];
            int x1 = cx[Math.min(n - 1, i + 1)], z1 = cz[Math.min(n - 1, i + 1)];
            double sdx = (i < n - 1) ? (x1 - x0) : lastDx;
            double sdz = (i < n - 1) ? (z1 - z0) : lastDz;
            double slen2 = sdx * sdx + sdz * sdz;
            double slen = Math.max(1e-4, Math.sqrt(slen2));
            double utx = sdx / slen;
            double utz = sdz / slen;
            double nxU = -utz;
            double nzU = utx;

            int minX = Math.min(x0, x1) - searchR;
            int maxX = Math.max(x0, x1) + searchR;
            int minZ = Math.min(z0, z1) - searchR;
            int maxZ = Math.max(z0, z1) + searchR;

            for (int wz = minZ; wz <= maxZ; wz++) {
                for (int wx = minX; wx <= maxX; wx++) {
                    double rx = wx - x0;
                    double rz = wz - z0;
                    double along = rx * utx + rz * utz;
                    if (clipSeamStart && i <= capClipSpan
                            && Math.hypot(wx - cx[0], wz - cz[0]) <= halfW + 4.5
                            && ((wx - cx[0]) * startUtx + (wz - cz[0]) * startUtz) < -0.6) {
                        continue;
                    }
                    if (clipSeamEnd && i >= n - 1 - capClipSpan
                            && Math.hypot(wx - cx[n - 1], wz - cz[n - 1]) <= halfW + 4.5
                            && ((wx - cx[n - 1]) * endUtx + (wz - cz[n - 1]) * endUtz) > 0.6) {
                        continue;
                    }
                    if ((i == 0 && along < -0.6) || (i == n - 1 && along > 0.6)) {
                        continue;
                    }
                    double px, pz;
                    boolean onCap = false;
                    int ownerIdx = i;
                    if (i < n - 1 && slen2 > 1e-6) {
                        double tRaw = (rx * sdx + rz * sdz) / slen2;
                        if (i == 0 && tRaw < -0.15) onCap = true;
                        double t = Math.max(0.0, Math.min(1.0, tRaw));
                        px = x0 + sdx * t;
                        pz = z0 + sdz * t;
                        if (tRaw >= 0.5 && i + 1 < n) {
                            ownerIdx = i + 1;
                        }
                    } else {
                        px = x0;
                        pz = z0;
                        if ((i == 0 && along < -0.15) || (i == n - 1 && along > 0.15)) {
                            onCap = true;
                        }
                    }
                    double dist = Math.hypot(wx - px, wz - pz);
                    if (dist <= shoulderMaxDist) {
                        long k = packXZ(wx, wz);
                        double[] prev = ribbon.get(k);
                        if (prev == null || dist < prev[0]) {
                            double signedN = rx * nxU + rz * nzU;
                            ribbon.put(k, new double[]{dist, ownerIdx, signedN, onCap ? 1.0 : 0.0});
                        }
                    }
                }
            }
        }

        boolean[] suppressShoulder = new boolean[n];
        boolean[] isOverpassBent = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (i < 4 || i >= n - 4) {
                suppressShoulder[i] = true;
            }
            if ((cFlags[i] & (BIT_JUNCTION | BIT_BRIDGE | BIT_TUNNEL | BIT_UNDERPASS)) != 0) {
                for (int k = Math.max(0, i - 4); k <= Math.min(n - 1, i + 4); k++) {
                    suppressShoulder[k] = true;
                }
            }
            if ((cFlags[i] & BIT_OVERPASS) != 0) {
                for (int offset : new int[]{-2, -1, 1, 2}) {
                    int k = i + offset;
                    if (k >= 0 && k < n && (cFlags[k] & (BIT_OVERPASS | BIT_UNDERPASS | BIT_JUNCTION)) == 0) {
                        isOverpassBent[k] = true;
                    }
                }
            }
        }

        // Unified 2D 1-Lipschitz heightfield over all drivable carriageway cells in this segment:
        // topHalf = 2*y + 2 (full block at y, top = y+1.0) or 2*y + 1 (bottom slab at y, top = y+0.5).
        // Guarantees |topSurface(a) - topSurface(b)| <= 0.5 blocks across EVERY 4-adjacent drivable pair (0 curve/seam cliffs!).
        int minTopHalf = Math.max(cfg.minWritableY() + 1, cfg.minCutY()) * 2 + 1;
        int startSeamTh = Math.max(minTopHalf, cy[0] * 2 + ((cFlags[0] & BIT_RAMP_SLAB) != 0 ? 1 : 2));
        int endSeamTh = Math.max(minTopHalf, cy[n - 1] * 2 + ((cFlags[n - 1] & BIT_RAMP_SLAB) != 0 ? 1 : 2));
        Map<Long, Integer> topHalf = new LinkedHashMap<>(ribbon.size() * 2);
        Set<Long> seamPinned = new HashSet<>();
        for (Map.Entry<Long, double[]> entry : ribbon.entrySet()) {
            long xzKey = entry.getKey();
            double dist = entry.getValue()[0];
            if (dist > maxRibbonDist) continue;
            int i = (int) entry.getValue()[1];
            double signedN = entry.getValue()[2];
            boolean onEndCap = entry.getValue()[3] > 0.5;
            boolean onSegmentSeam = (i <= 1 || i >= n - 2);
            int fl = cFlags[i];
            boolean bridge = (fl & BIT_BRIDGE) != 0;
            boolean tunnel = (fl & BIT_TUNNEL) != 0 && !bridge;
            boolean junction = (fl & BIT_JUNCTION) != 0;
            boolean isStep = (fl & BIT_RAMP_SLAB) != 0;
            boolean isEdge = !onEndCap && dist >= (halfW - 0.52) && Math.abs(signedN) >= (halfW - 0.55);
            boolean isTunnelWall = !onEndCap && !onSegmentSeam && dist >= (halfW - 0.35) && Math.abs(signedN) >= (halfW - 0.45);
            if (!junction && ((bridge && isEdge) || (tunnel && isTunnelWall))) {
                continue;
            }
            int th = Math.max(minTopHalf, cy[i] * 2 + (isStep ? 1 : 2));
            int wx = unpackX(xzKey);
            int wz = unpackZ(xzKey);
            boolean pinnedHere = false;
            if (clipSeamStart && Math.hypot(wx - cx[0], wz - cz[0]) <= halfW + 1.5
                    && Math.abs((wx - cx[0]) * startUtx + (wz - cz[0]) * startUtz) <= 1.2) {
                th = startSeamTh;
                pinnedHere = true;
            } else if (clipSeamEnd && Math.hypot(wx - cx[n - 1], wz - cz[n - 1]) <= halfW + 1.5
                    && Math.abs((wx - cx[n - 1]) * endUtx + (wz - cz[n - 1]) * endUtz) <= 1.2) {
                th = endSeamTh;
                pinnedHere = true;
            }
            topHalf.put(xzKey, th);
            boolean flatStart = (i == 0)
                    || (i == 1 && n >= 2 && cy[1] == cy[0] && !isStep && (cFlags[0] & BIT_RAMP_SLAB) == 0);
            boolean flatEnd = (i == n - 1)
                    || (i == n - 2 && n >= 2 && cy[n - 2] == cy[n - 1] && !isStep && (cFlags[n - 1] & BIT_RAMP_SLAB) == 0);
            if (pinnedHere || flatStart || flatEnd) {
                seamPinned.add(xzKey);
            }
        }

        int[][] orthDirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        List<Long> drivableKeys = new ArrayList<>(topHalf.keySet());
        for (int pass = 0; pass < 64; pass++) {
            boolean allowRelaxSeam = pass >= 32;
            boolean changed = false;
            for (long k : drivableKeys) {
                int rx = unpackX(k);
                int rz = unpackZ(k);
                int cur = topHalf.get(k);
                boolean pinCur = !allowRelaxSeam && seamPinned.contains(k);
                for (int[] d : orthDirs) {
                    long nk = packXZ(rx + d[0], rz + d[1]);
                    Integer nvObj = topHalf.get(nk);
                    if (nvObj == null) continue;
                    int nv = nvObj;
                    int diff = cur - nv;
                    if (diff > 1) {
                        boolean pinN = !allowRelaxSeam && seamPinned.contains(nk);
                        if (!pinCur && !pinN) {
                            int stepDown = diff / 2;
                            int nextCur = Math.max(minTopHalf, cur - stepDown);
                            int nextN = Math.max(minTopHalf, nv + (diff - stepDown));
                            if (nextCur - nextN > 1) {
                                nextN = nextCur - 1;
                            }
                            topHalf.put(k, nextCur);
                            topHalf.put(nk, nextN);
                            cur = nextCur;
                            changed = true;
                        } else if (!pinCur) {
                            int nextCur = Math.max(minTopHalf, nv + 1);
                            topHalf.put(k, nextCur);
                            cur = nextCur;
                            changed = true;
                        } else if (!pinN) {
                            int nextN = Math.max(minTopHalf, cur - 1);
                            topHalf.put(nk, nextN);
                            changed = true;
                        }
                    }
                }
            }
            if (!changed) {
                if (!allowRelaxSeam) {
                    pass = 31;
                    continue;
                }
                break;
            }
        }

        // Pass 1: Structural base, surface, 2-block sloped shoulders, tunnel ceilings, bridge/overpass trusses & bents
        Map<Long, String> map = new LinkedHashMap<>();
        Map<Long, Integer> bridgeFenceY = new HashMap<>();
        for (Map.Entry<Long, double[]> entry : ribbon.entrySet()) {
            long xzKey = entry.getKey();
            int wx = unpackX(xzKey);
            int wz = unpackZ(xzKey);
            double dist = entry.getValue()[0];
            int i = (int) entry.getValue()[1];
            double signedN = entry.getValue()[2];
            boolean onEndCap = entry.getValue()[3] > 0.5;
            boolean onSegmentSeam = (i <= 1 || i >= n - 2);

            int y = cy[i];
            int fl = cFlags[i];
            boolean bridge = (fl & BIT_BRIDGE) != 0;
            boolean overpass = (fl & BIT_OVERPASS) != 0;
            boolean underpass = (fl & BIT_UNDERPASS) != 0;
            boolean tunnel = (fl & BIT_TUNNEL) != 0 && !bridge;
            boolean junction = (fl & BIT_JUNCTION) != 0;

            if (dist > maxRibbonDist) {
                // Smooth 2-block biome-respecting cut/fill earth shoulder on unobstructed land carriageways
                if (!suppressShoulder[i] && !tunnel && !bridge && !junction && !underpass && !onEndCap) {
                    int ring = dist <= (halfW + 1.42) ? 1 : 2;
                    TerrainGrid.ColumnSample scol = grid.sample(wx, wz);
                    int sSurf = scol.surfaceY() - 1;
                    String surfBlk = scol.safeSurfaceBlock();
                    String subBlk = scol.subSurfaceBlock();
                    if (!scol.isWater() && sSurf > y + ring && y + ring >= cfg.minCutY()) {
                        int capY = Math.max(cfg.minCutY(), y + ring);
                        if (dist > maxRibbonDist + 0.10) {
                            putBlock(map, wx, capY, wz, surfBlk, cfg);
                        }
                        for (int ry = capY + 1; ry <= sSurf + 4; ry++) {
                            putBlock(map, wx, ry, wz, "minecraft:air", cfg);
                        }
                    } else if (!scol.isWater() && sSurf < y - ring) {
                        int targetY = Math.max(cfg.minWritableY(), y - ring);
                        int fromY = Math.max(cfg.minWritableY(), sSurf);
                        for (int py = fromY; py <= targetY; py++) {
                            String mat = (py == targetY) ? (y - sSurf <= 5 ? surfBlk : "minecraft:stone_bricks") : subBlk;
                            putBlock(map, wx, py, wz, mat, cfg);
                        }
                    }
                }
                continue;
            }

            boolean isEdge = !onEndCap && dist >= (halfW - 0.52) && Math.abs(signedN) >= (halfW - 0.55);
            boolean isTunnelWall = !onEndCap && !onSegmentSeam && dist >= (halfW - 0.35) && Math.abs(signedN) >= (halfW - 0.45);
            boolean isCenterLine = !isEdge && dist <= 0.55 && style.hasCenterLine() && (i % 4 < 2);
            int hMix = (wx * 73856093 ^ wz * 19349663) & 7;

            Integer cellTh = topHalf.get(xzKey);
            boolean useSlab = cellTh != null && ((cellTh & 1) == 1);
            if (cellTh != null) {
                y = useSlab ? ((cellTh - 1) / 2) : ((cellTh - 2) / 2);
            }

            if (useSlab) {
                putBlock(map, wx, y - 1, wz, bridge ? "create:metal_girder" : "minecraft:stone_bricks", cfg);
                putBlock(map, wx, y, wz, style.slab(), cfg);
            } else {
                String surf;
                boolean overWater = bridge || grid.sample(wx, wz).isWater();
                if (bridge) {
                    surf = (isEdge && !junction)
                            ? "create:industrial_iron_block"
                            : safeBridgeSurface(isCenterLine ? style.centerLine() : style.surface());
                } else if (isEdge && !junction) {
                    surf = overWater ? safeBridgeSurface(style.curb()) : style.curb();
                } else if (isCenterLine) {
                    surf = overWater ? safeBridgeSurface(style.centerLine()) : style.centerLine();
                } else {
                    String raw = (hMix == 0) ? style.altSurface() : style.surface();
                    surf = overWater ? safeBridgeSurface(raw) : raw;
                }
                putBlock(map, wx, y, wz, surf, cfg);
            }

            if (tunnel) {
                int ceilY = y + minClear + 1;
                if (isTunnelWall && !junction) {
                    for (int wy = y; wy <= ceilY; wy++) {
                        putBlock(map, wx, wy, wz, wy == y + 3 ? "ae2:sky_stone_brick" : style.tunnelWall(), cfg);
                    }
                } else {
                    // Recessed ceiling sea lanterns every 6 blocks for bright, shader-friendly tunnels with zero interior pillars
                    String ceilMat = (dist <= 0.85 && i % 6 == 0) ? "minecraft:sea_lantern" : "ae2:sky_stone_brick";
                    putBlock(map, wx, ceilY, wz, ceilMat, cfg);
                }
                putBlock(map, wx, y - 1, wz, "minecraft:stone_bricks", cfg);
            } else if (bridge) {
                if (isEdge && !junction) {
                    putBlock(map, wx, y + 1, wz, "mcwfences:panelled_metal_fence", cfg);
                    bridgeFenceY.put(packXZ(wx, wz), y);
                    if (i % 12 == 0) {
                        putBlock(map, wx, y + 2, wz, "create:metal_girder", cfg);
                        putBlock(map, wx, y + 3, wz, "create:metal_girder", cfg);
                        if (signedN > 0) {
                            putBlock(map, wx, y + 4, wz, "minecraft:light[level=12]", cfg);
                        }
                    }
                    if (overpass) {
                        putBlock(map, wx, y - 1, wz, "create:industrial_iron_block", cfg);
                        putBlock(map, wx, y - 2, wz, "create:metal_girder", cfg);
                    } else {
                        putBlock(map, wx, y - 1, wz, "create:metal_girder", cfg);
                    }
                    if ((!overpass && i % 12 == 0) || isOverpassBent[i]) {
                        int floorY = Math.max(cfg.minWritableY(), grid.sample(wx, wz).floorY());
                        for (int py = floorY; py < y; py++) {
                            putBlock(map, wx, py, wz, "create:industrial_iron_block", cfg);
                        }
                    }
                } else {
                    // Always place underlying structural girder (fixes previous bridge && isEdge && junction && isStep fall-through!)
                    putBlock(map, wx, y - 1, wz, isOverpassBent[i] ? "create:industrial_iron_block" : "create:metal_girder", cfg);
                    if (isOverpassBent[i] && !junction) {
                        // Transverse portal bent beam + 2-block wide grounded outer legs flanking the lower road
                        putBlock(map, wx, y - 2, wz, "create:metal_girder", cfg);
                        if (Math.abs(signedN) >= halfW - 2.45) {
                            putBlock(map, wx, y - 3, wz, "create:metal_girder", cfg);
                        }
                        if (Math.abs(signedN) >= halfW - 1.55) {
                            int floorY = Math.max(cfg.minWritableY(), grid.sample(wx, wz).floorY());
                            for (int py = floorY; py < y - 1; py++) {
                                putBlock(map, wx, py, wz, (py >= y - 3 || py % 4 == 0) ? "create:industrial_iron_block" : "create:metal_girder", cfg);
                            }
                        }
                    }
                }
            } else {
                TerrainGrid.ColumnSample col = grid.sample(wx, wz);
                int surf = col.surfaceY() - 1;
                int ground = Math.max(cfg.minWritableY(), col.isWater() ? col.floorY() : surf);
                for (int py = ground; py < y; py++) {
                    putBlock(map, wx, py, wz, py == y - 1 ? style.curb() : "minecraft:stone_bricks", cfg);
                }
                if (isEdge && !junction && style.hasLights() && i % style.lightInterval() == 0) {
                    putBlock(map, wx, y + 1, wz, "create:metal_girder", cfg);
                    putBlock(map, wx, y + 2, wz, "create:metal_girder", cfg);
                    putBlock(map, wx, y + 3, wz, style.beaconAccent() ? "minecraft:sea_lantern" : "minecraft:light[level=14]", cfg);
                }
            }
        }

        // Pass 2: Enforce 7-block AIR headroom over ALL carriageways, bright wall-side tunnel lights, and open-sky tree clearance
        for (Map.Entry<Long, double[]> entry : ribbon.entrySet()) {
            long xzKey = entry.getKey();
            int wx = unpackX(xzKey);
            int wz = unpackZ(xzKey);
            double dist = entry.getValue()[0];
            if (dist > maxRibbonDist) continue;
            int i = (int) entry.getValue()[1];
            double signedN = entry.getValue()[2];
            boolean onEndCap = entry.getValue()[3] > 0.5;
            boolean onSegmentSeam = (i <= 1 || i >= n - 2);
            int y = cy[i];
            Integer cellTh = topHalf.get(xzKey);
            if (cellTh != null) {
                y = ((cellTh & 1) == 1) ? ((cellTh - 1) / 2) : ((cellTh - 2) / 2);
            }
            int fl = cFlags[i];
            boolean tunnel = (fl & BIT_TUNNEL) != 0 && (fl & BIT_BRIDGE) == 0;
            boolean bridge = (fl & BIT_BRIDGE) != 0;
            boolean underpass = (fl & BIT_UNDERPASS) != 0;
            boolean junction = (fl & BIT_JUNCTION) != 0;
            boolean isEdge = !onEndCap && dist >= (halfW - 0.52) && Math.abs(signedN) >= (halfW - 0.55);
            boolean isTunnelWall = !onEndCap && !onSegmentSeam && dist >= (halfW - 0.35) && Math.abs(signedN) >= (halfW - 0.45);

            // Preserve tunnel exterior walls, bridge edge railings/columns, and T3-T5 streetlamp posts
            boolean preserveEdgeWall = (!junction) && ((tunnel && isTunnelWall) || (bridge && isEdge)
                    || (isEdge && style.hasLights() && i % style.lightInterval() == 0));
            if (!preserveEdgeWall) {
                for (int ry = 1; ry <= minClear; ry++) {
                    putBlock(map, wx, y + ry, wz, "minecraft:air", cfg);
                }
                if (tunnel && !isTunnelWall && !junction
                        && Math.abs(signedN) >= halfW - 1.65 && Math.abs(signedN) <= halfW - 0.65 && i % 6 == 0) {
                    putBlock(map, wx, y + 4, wz, "minecraft:light[level=15]", cfg);
                }
            }
            if (!tunnel && !bridge && !underpass) {
                TerrainGrid.ColumnSample col = grid.sample(wx, wz);
                int skyTop = Math.max(y + minClear + 2, col.surfaceY() + 4);
                int startRy = (isEdge && !junction && style.hasLights() && i % style.lightInterval() == 0) ? 4 : minClear + 1;
                for (int ry = startRy; ry <= skyTop - y; ry++) {
                    putBlock(map, wx, y + ry, wz, "minecraft:air", cfg);
                }
            }
        }

        // Bridge diagonal guardrail corner bridging: ensure 45-deg staircase bridge railings are 4-connected cleanly
        if (!bridgeFenceY.isEmpty()) {
            List<Map.Entry<Long, Integer>> fenceSnapshot = new ArrayList<>(bridgeFenceY.entrySet());
            for (Map.Entry<Long, Integer> fe : fenceSnapshot) {
                int wx = unpackX(fe.getKey());
                int wz = unpackZ(fe.getKey());
                int y = fe.getValue();
                for (int dz : new int[]{1, -1}) {
                    int nx = wx + 1;
                    int nz = wz + dz;
                    Integer ny = bridgeFenceY.get(packXZ(nx, nz));
                    if (ny == null || ny != y) continue;
                    long kA = packXZ(nx, wz);
                    long kB = packXZ(wx, nz);
                    Integer fyA = bridgeFenceY.get(kA);
                    Integer fyB = bridgeFenceY.get(kB);
                    if ((fyA != null && Math.abs(fyA - y) <= 1) || (fyB != null && Math.abs(fyB - y) <= 1)) {
                        continue;
                    }
                    double dA = ribbon.containsKey(kA) ? ribbon.get(kA)[0] : halfW + 2.0;
                    double dB = ribbon.containsKey(kB) ? ribbon.get(kB)[0] : halfW + 2.0;
                    int cornerX = (dA >= dB) ? nx : wx;
                    int cornerZ = (dA >= dB) ? wz : nz;
                    double cDist = (dA >= dB) ? dA : dB;
                    if (cDist >= halfW - 1.15) {
                        long deckKey = pack3D(cornerX, y, cornerZ);
                        String existingDeck = map.get(deckKey);
                        if (existingDeck == null || "minecraft:air".equals(existingDeck)) {
                            putBlock(map, cornerX, y, cornerZ, "create:industrial_iron_block", cfg);
                        }
                        putBlock(map, cornerX, y + 1, cornerZ, "mcwfences:panelled_metal_fence", cfg);
                        bridgeFenceY.put(packXZ(cornerX, cornerZ), y);
                    }
                }
            }
        }

        List<CompoundLayoutPlanner.PlannedBlock> out = new ArrayList<>(map.size());
        for (Map.Entry<Long, String> e : map.entrySet()) {
            long k = e.getKey();
            out.add(new CompoundLayoutPlanner.PlannedBlock(unpack3DX(k), unpack3DY(k), unpack3DZ(k), e.getValue()));
        }
        out.sort(Comparator.comparingInt(CompoundLayoutPlanner.PlannedBlock::y));
        return out;
    }

    private static String safeBridgeSurface(String mat) {
        if (mat == null || "minecraft:gravel".equals(mat) || "minecraft:sand".equals(mat) || "minecraft:red_sand".equals(mat)) {
            return "minecraft:andesite";
        }
        return mat;
    }

    // =========================================================================
    // SHARED GEOMETRY, SMOOTHING & HARD <= 2:10 SLOPE HELPERS
    // =========================================================================

    public static List<Vec2d> smoothCenterline(List<Vec2d> points, double minCurveRadius) {
        if (points == null || points.size() <= 2) return points == null ? List.of() : List.copyOf(points);
        List<Vec2d> pts = new ArrayList<>(points);
        for (int iter = 0; iter < 2; iter++) {
            List<Vec2d> nxt = new ArrayList<>(pts.size() * 2);
            nxt.add(pts.get(0));
            for (int i = 0; i < pts.size() - 1; i++) {
                Vec2d a = pts.get(i);
                Vec2d b = pts.get(i + 1);
                nxt.add(new Vec2d(0.75 * a.x() + 0.25 * b.x(), 0.75 * a.z() + 0.25 * b.z()));
                nxt.add(new Vec2d(0.25 * a.x() + 0.75 * b.x(), 0.25 * a.z() + 0.75 * b.z()));
            }
            nxt.add(pts.get(pts.size() - 1));
            pts = nxt;
        }
        if (minCurveRadius > 0.0) {
            pts = enforceMinCurveRadius(pts, minCurveRadius);
        }
        return pts;
    }

    private static List<Vec2d> enforceMinCurveRadius(List<Vec2d> ptsIn, double minR) {
        List<Vec2d> pts = new ArrayList<>(ptsIn);
        if (pts.size() < 7) return pts;
        for (int pass = 0; pass < 16; pass++) {
            boolean changed = false;
            List<Vec2d> nxt = new ArrayList<>(pts);
            for (int i = 2; i < pts.size() - 2; i++) {
                Vec2d a = pts.get(Math.max(0, i - 2));
                Vec2d b = pts.get(i);
                Vec2d c = pts.get(Math.min(pts.size() - 1, i + 2));
                double r = circumradius(a, b, c);
                if (r < minR) {
                    double mx = 0.5 * (pts.get(i - 1).x() + pts.get(i + 1).x());
                    double mz = 0.5 * (pts.get(i - 1).z() + pts.get(i + 1).z());
                    double alpha = Math.min(0.85, Math.max(0.35, 1.0 - r / Math.max(1.0, minR)));
                    nxt.set(i, new Vec2d(b.x() * (1.0 - alpha) + mx * alpha, b.z() * (1.0 - alpha) + mz * alpha));
                    changed = true;
                }
            }
            pts = nxt;
            if (!changed) break;
        }
        return pts;
    }

    private static double circumradius(Vec2d a, Vec2d b, Vec2d c) {
        double ab = Math.hypot(b.x() - a.x(), b.z() - a.z());
        double bc = Math.hypot(c.x() - b.x(), c.z() - b.z());
        double ac = Math.hypot(c.x() - a.x(), c.z() - a.z());
        double area2 = Math.abs((b.x() - a.x()) * (c.z() - a.z()) - (b.z() - a.z()) * (c.x() - a.x()));
        if (area2 <= 1e-6 || ab < 1e-4 || bc < 1e-4 || ac < 1e-4) return 9999.0;
        return (ab * bc * ac) / (2.0 * area2);
    }

    public static List<int[]> densifyCenterline(List<Vec2d> curve) {
        List<int[]> out = new ArrayList<>();
        if (curve == null || curve.isEmpty()) return out;
        long lastKey = Long.MIN_VALUE;
        for (int i = 0; i < curve.size() - 1; i++) {
            Vec2d p0 = curve.get(i);
            Vec2d p1 = curve.get(i + 1);
            int steps = Math.max(1, (int) Math.ceil(Math.hypot(p1.x() - p0.x(), p1.z() - p0.z()) * 1.5));
            for (int s = 0; s <= steps; s++) {
                double t = s / (double) steps;
                int ix = (int) Math.round(p0.x() + (p1.x() - p0.x()) * t);
                int iz = (int) Math.round(p0.z() + (p1.z() - p0.z()) * t);
                long k = packXZ(ix, iz);
                if (k != lastKey) {
                    out.add(new int[]{ix, iz});
                    lastKey = k;
                }
            }
        }
        return out;
    }

    public static int[] enforceMaxSlope2Per10(
            List<int[]> xz,
            int[] rawY,
            Set<Integer> pinned,
            int minAllowedY,
            int maxRisePer10
    ) {
        int n = Math.min(xz.size(), rawY.length);
        int[] out = new int[n];
        if (n == 0) return out;
        if (n == 1) {
            out[0] = Math.max(minAllowedY, rawY[0]);
            return out;
        }

        double maxGrad = (maxRisePer10 - 0.12) / 10.0;
        double[] yf = new double[n];
        double[] segD = new double[n - 1];
        for (int i = 0; i < n; i++) yf[i] = Math.max(minAllowedY, rawY[i]);
        for (int i = 0; i < n - 1; i++) {
            segD[i] = Math.max(1.0, Math.hypot(xz.get(i + 1)[0] - xz.get(i)[0], xz.get(i + 1)[1] - xz.get(i)[1]));
        }

        for (int pass = 0; pass < 8; pass++) {
            for (int i = 1; i < n; i++) {
                if (pinned != null && pinned.contains(i)) continue;
                double lim = segD[i - 1] * maxGrad;
                if (yf[i] > yf[i - 1] + lim) yf[i] = yf[i - 1] + lim;
                if (yf[i] < yf[i - 1] - lim) yf[i] = yf[i - 1] - lim;
            }
            for (int i = n - 2; i >= 0; i--) {
                if (pinned != null && pinned.contains(i)) continue;
                double lim = segD[i] * maxGrad;
                if (yf[i] > yf[i + 1] + lim) yf[i] = yf[i + 1] + lim;
                if (yf[i] < yf[i + 1] - lim) yf[i] = yf[i + 1] - lim;
            }
        }

        for (int i = 0; i < n; i++) {
            out[i] = Math.max(minAllowedY, (int) Math.round(yf[i]));
        }

        for (int pass = 0; pass < 16; pass++) {
            boolean fixed = false;
            for (int i = 0; i < n; i++) {
                boolean pinI = pinned != null && pinned.contains(i);
                for (int j = Math.max(0, i - 30); j < i; j++) {
                    double dist = Math.hypot(xz.get(i)[0] - xz.get(j)[0], xz.get(i)[1] - xz.get(j)[1]);
                    if (dist <= 10.0) {
                        int maxDiff = dist <= 4.0 ? 1 : maxRisePer10;
                        int d = out[i] - out[j];
                        if (!pinI && Math.abs(d) > maxDiff) {
                            out[i] = d > 0 ? out[j] + maxDiff : Math.max(minAllowedY, out[j] - maxDiff);
                            fixed = true;
                        } else if (pinI && (pinned == null || !pinned.contains(j)) && Math.abs(d) > maxDiff) {
                            out[j] = d > 0 ? Math.max(minAllowedY, out[i] - maxDiff) : out[i] + maxDiff;
                            fixed = true;
                        }
                    }
                }
            }
            for (int i = n - 1; i >= 0; i--) {
                boolean pinI = pinned != null && pinned.contains(i);
                for (int j = Math.min(n - 1, i + 30); j > i; j--) {
                    double dist = Math.hypot(xz.get(j)[0] - xz.get(i)[0], xz.get(j)[1] - xz.get(i)[1]);
                    if (dist <= 10.0) {
                        int maxDiff = dist <= 4.0 ? 1 : maxRisePer10;
                        int d = out[i] - out[j];
                        if (!pinI && Math.abs(d) > maxDiff) {
                            out[i] = d > 0 ? out[j] + maxDiff : Math.max(minAllowedY, out[j] - maxDiff);
                            fixed = true;
                        } else if (pinI && (pinned == null || !pinned.contains(j)) && Math.abs(d) > maxDiff) {
                            out[j] = d > 0 ? Math.max(minAllowedY, out[i] - maxDiff) : out[i] + maxDiff;
                            fixed = true;
                        }
                    }
                }
            }
            if (!fixed) break;
        }
        // Final dedicated bi-directional adjacent relaxation pass: guarantee zero 2-block vertical steps
        for (int pass = 0; pass < 32; pass++) {
            boolean adjFixed = false;
            for (int i = 1; i < n; i++) {
                boolean pinI = pinned != null && pinned.contains(i);
                boolean pinPrev = pinned != null && pinned.contains(i - 1);
                int d = out[i] - out[i - 1];
                if (Math.abs(d) > 1) {
                    if (!pinI) {
                        out[i] = d > 0 ? out[i - 1] + 1 : Math.max(minAllowedY, out[i - 1] - 1);
                        adjFixed = true;
                    } else if (!pinPrev) {
                        out[i - 1] = d > 0 ? Math.max(minAllowedY, out[i] - 1) : out[i] + 1;
                        adjFixed = true;
                    }
                }
            }
            for (int i = n - 2; i >= 0; i--) {
                boolean pinI = pinned != null && pinned.contains(i);
                boolean pinNext = pinned != null && pinned.contains(i + 1);
                int d = out[i] - out[i + 1];
                if (Math.abs(d) > 1) {
                    if (!pinI) {
                        out[i] = d > 0 ? out[i + 1] + 1 : Math.max(minAllowedY, out[i + 1] - 1);
                        adjFixed = true;
                    } else if (!pinNext) {
                        out[i + 1] = d > 0 ? Math.max(minAllowedY, out[i] - 1) : out[i] + 1;
                        adjFixed = true;
                    }
                }
            }
            if (!adjFixed) break;
        }
        return out;
    }

    public static boolean validateMaxSlope2Per10(List<int[]> pts, int maxRisePer10) {
        if (pts == null || pts.size() <= 1) return true;
        boolean has3D = pts.get(0).length >= 3;
        if (!has3D) return true;
        int n = pts.size();
        for (int i = 0; i < n; i++) {
            int xi = pts.get(i)[0], yi = pts.get(i)[1], zi = pts.get(i)[2];
            if (i + 1 < n && Math.abs(pts.get(i + 1)[1] - yi) > 1) {
                return false;
            }
            for (int j = i + 1; j < n && j <= i + 30; j++) {
                int xj = pts.get(j)[0], yj = pts.get(j)[1], zj = pts.get(j)[2];
                double d = Math.hypot(xj - xi, zj - zi);
                if (d <= 10.0 && Math.abs(yj - yi) > maxRisePer10) {
                    return false;
                }
            }
        }
        return true;
    }

    public static void markRampSlabFlags(int[] y, int[] flags) {
        int n = Math.min(y.length, flags.length);
        for (int i = 0; i < n; i++) {
            flags[i] &= ~BIT_RAMP_SLAB;
            boolean stepUp = i > 0 && y[i] > y[i - 1];
            boolean stepDown = i + 1 < n && y[i] > y[i + 1];
            if (stepUp || stepDown) {
                flags[i] |= BIT_RAMP_SLAB;
            }
        }
    }

    private static List<Vec2d> routeAroundKeepouts(int sx, int sz, int ex, int ez, List<int[]> boxes, int pad) {
        List<Vec2d> pts = new ArrayList<>();
        pts.add(new Vec2d(sx, sz));
        if (boxes != null) {
            for (int[] b : boxes) {
                if (b.length < 4) continue;
                int minX = b[0] - pad, minZ = b[1] - pad;
                int maxX = b[2] + pad, maxZ = b[3] + pad;
                if (!segmentHitsRect(sx, sz, ex, ez, minX, minZ, maxX, maxZ)) continue;

                int margin = pad + 18;
                int[][] ccw = {
                        {b[0] - margin, b[1] - margin},
                        {b[0] - margin, b[3] + margin},
                        {b[2] + margin, b[3] + margin},
                        {b[2] + margin, b[1] - margin}
                };
                List<Vec2d> bestDetour = null;
                double bestCost = Double.MAX_VALUE;
                for (int c = 0; c < 4; c++) {
                    int cx = ccw[c][0], cz = ccw[c][1];
                    if (!segmentHitsRect(sx, sz, cx, cz, minX, minZ, maxX, maxZ)
                            && !segmentHitsRect(cx, cz, ex, ez, minX, minZ, maxX, maxZ)) {
                        double d = Math.hypot(cx - sx, cz - sz) + Math.hypot(ex - cx, ez - cz);
                        if (d < bestCost) {
                            bestCost = d;
                            bestDetour = List.of(new Vec2d(cx, cz));
                        }
                    }
                    for (int step : new int[]{1, 3}) {
                        int c2 = (c + step) & 3;
                        int c2x = ccw[c2][0], c2z = ccw[c2][1];
                        if (!segmentHitsRect(sx, sz, cx, cz, minX, minZ, maxX, maxZ)
                                && !segmentHitsRect(c2x, c2z, ex, ez, minX, minZ, maxX, maxZ)) {
                            double d = Math.hypot(cx - sx, cz - sz)
                                    + Math.hypot(c2x - cx, c2z - cz)
                                    + Math.hypot(ex - c2x, ez - c2z);
                            if (d < bestCost) {
                                bestCost = d;
                                bestDetour = List.of(new Vec2d(cx, cz), new Vec2d(c2x, c2z));
                            }
                        }
                    }
                }
                if (bestDetour != null) {
                    pts.addAll(bestDetour);
                } else {
                    int bestX = ccw[0][0], bestZ = ccw[0][1];
                    double bestD = Double.MAX_VALUE;
                    for (int[] c : ccw) {
                        double d = Math.hypot(c[0] - sx, c[1] - sz) + Math.hypot(ex - c[0], ez - c[1]);
                        if (d < bestD) { bestD = d; bestX = c[0]; bestZ = c[1]; }
                    }
                    pts.add(new Vec2d(bestX, bestZ));
                }
            }
        }
        pts.add(new Vec2d(ex, ez));
        return pts;
    }

    private static boolean segmentHitsRect(int x0, int z0, int x1, int z1, int minX, int minZ, int maxX, int maxZ) {
        double len = Math.hypot(x1 - x0, z1 - z0);
        int steps = Math.max(4, (int) Math.ceil(len / 6.0));
        for (int i = 1; i < steps; i++) {
            double t = i / (double) steps;
            int px = (int) Math.round(x0 + (x1 - x0) * t);
            int pz = (int) Math.round(z0 + (z1 - z0) * t);
            if (px >= minX && px <= maxX && pz >= minZ && pz <= maxZ) {
                return true;
            }
        }
        return false;
    }

    private static boolean pointOnThroatSegment(double px, double pz, double x0, double z0, double x1, double z1, double tol) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double len2 = dx * dx + dz * dz;
        if (len2 < 1e-4) return Math.hypot(px - x0, pz - z0) <= tol;
        double t = Math.max(0.0, Math.min(1.0, ((px - x0) * dx + (pz - z0) * dz) / len2));
        return Math.hypot(px - (x0 + dx * t), pz - (z0 + dz * t)) <= tol;
    }

    private static boolean insidePaddedKeepout(int x, int z, List<int[]> boxes, int pad) {
        if (boxes == null) return false;
        for (int[] b : boxes) {
            if (b.length >= 4 && x >= b[0] - pad && x <= b[2] + pad && z >= b[1] - pad && z <= b[3] + pad) {
                return true;
            }
        }
        return false;
    }

    private static void putBlock(Map<Long, String> map, int x, int y, int z, String spec, BuildingConfig cfg) {
        if (y < cfg.minWritableY()) return;
        if ("minecraft:air".equals(spec) && y < cfg.minCutY()) return;
        map.put(pack3D(x, y, z), spec);
    }

    private static long packXZ(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int unpackX(long k) {
        return (int) (k >> 32);
    }

    private static int unpackZ(long k) {
        return (int) k;
    }

    private static long pack3D(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    private static int unpack3DX(long k) {
        int v = (int) ((k >> 38) & 0x3FFFFFFL);
        return (v << 6) >> 6;
    }

    private static int unpack3DY(long k) {
        return (int) (k & 0xFFFL);
    }

    private static int unpack3DZ(long k) {
        int v = (int) ((k >> 12) & 0x3FFFFFFL);
        return (v << 6) >> 6;
    }
}
