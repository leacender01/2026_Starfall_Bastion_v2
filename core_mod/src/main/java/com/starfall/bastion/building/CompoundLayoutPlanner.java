package com.starfall.bastion.building;

import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;

import java.util.ArrayDeque;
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
 * Pure-Java 8-step organic HQ compound planner:
 * 1. Controlled-random scatter of 7 inner core slots + 8 outer slots (T5-padded, relief-clamped).
 * 2. N/E/S/W gate positioning with 27-block straight tangent spans.
 * 3. Convex hull + node pruning (min spacing >= 38, min interior angle >= 110 deg) for corner bastions.
 * 4. Smooth filleted arc / quadratic Bezier curved curtain walls along normals.
 * 5. Wall Seal Pass: fill bastion/gate junctions, replace hollow diagonal stairs with solid armor, 2D flood-fill verification.
 * 6. Internal 2D weighted A* main artery avoiding all 15 slot footprints.
 * 7. Conditional internal spur roads to outer slots (skipped when adjacent <= 4 blocks).
 * 8. Terrain grading & abrupt depression micro-fill (plus mountain terraces/retaining walls or sea y=67 steel deck + deep pillars).
 */
public final class CompoundLayoutPlanner {
    public record PlannedSlot(
            String slotId,
            boolean inner,
            int startTier,
            int centerX,
            int baseY,
            int centerZ,
            int rotation,
            int maxPadMinX,
            int maxPadMinZ,
            int maxPadMaxX,
            int maxPadMaxZ,
            int entryX,
            int entryZ
    ) {}

    public record PlannedGate(
            String gateId,
            String direction,
            int centerX,
            int baseY,
            int centerZ,
            int rotation,
            int openMinX,
            int openMinZ,
            int openMaxX,
            int openMaxZ,
            int departX,
            int departZ,
            int tangentStartX,
            int tangentStartZ,
            int tangentEndX,
            int tangentEndZ
    ) {}

    public record PlannedBastion(
            String id,
            int centerX,
            int baseY,
            int centerZ,
            int rotation
    ) {}

    public record PlannedBlock(int x, int y, int z, String blockSpec) {}

    public record SealCheckResult(
            boolean sealed,
            int outsideVisited,
            int reachableSlots,
            int replacedHollowStairs,
            int junctionSealsAdded
    ) {}

    public record PlannedCompound(
            SiteAnchor hq,
            TerrainMode mode,
            int baseY,
            List<PlannedSlot> slots,
            List<PlannedGate> gates,
            List<PlannedBastion> bastions,
            List<int[]> hullVertices,
            List<PlannedBlock> proceduralBlocks,
            List<int[]> mainArteryCells,
            List<int[]> spurCells,
            SealCheckResult sealCheck,
            int minX,
            int minZ,
            int maxX,
            int maxZ
    ) {}

    private static final class MutableSlot {
        final String slotId;
        final boolean inner;
        final int startTier;
        final int halfX;
        final int halfZ;
        final int rotation;
        final String roadFace;
        double cx;
        double cz;
        int baseY;

        MutableSlot(String slotId, boolean inner, int startTier, int halfX, int halfZ, int rotation, String roadFace, double cx, double cz) {
            this.slotId = slotId;
            this.inner = inner;
            this.startTier = startTier;
            this.halfX = halfX;
            this.halfZ = halfZ;
            this.rotation = rotation;
            this.roadFace = roadFace;
            this.cx = cx;
            this.cz = cz;
        }
    }

    private record Vec2(double x, double z) {}

    private CompoundLayoutPlanner() {}

    public static PlannedCompound plan(
            SiteAnchor hq,
            TerrainMode mode,
            long worldSeed,
            BuildingConfig cfg,
            BlueprintManifest.Catalog catalog,
            TerrainGrid grid
    ) {
        TerrainMode safeMode = mode == null ? TerrainMode.PLAINS : mode;
        int hqX = hq.x();
        int hqZ = hq.z();
        int baseY = safeMode == TerrainMode.SEA
                ? Math.max(cfg.seaDeckY(), cfg.minCutY() + 2)
                : Math.max(cfg.minCutY() + 2, hq.y());

        long rng = mix64(worldSeed ^ ((long) hqX * 0x9E3779B97F4A7C15L) ^ ((long) hqZ * 0xBF58476D1CE4E5B9L));

        // === STEP 1: Controlled-random scatter of 7 inner slots + 8 outer slots ===
        List<MutableSlot> slots = scatterSlots(hqX, hqZ, baseY, safeMode, rng, cfg, catalog, grid);

        // Compute slot envelope bounding box
        int envMinX = Integer.MAX_VALUE;
        int envMinZ = Integer.MAX_VALUE;
        int envMaxX = Integer.MIN_VALUE;
        int envMaxZ = Integer.MIN_VALUE;
        for (MutableSlot s : slots) {
            envMinX = Math.min(envMinX, (int) Math.floor(s.cx) - s.halfX);
            envMinZ = Math.min(envMinZ, (int) Math.floor(s.cz) - s.halfZ);
            envMaxX = Math.max(envMaxX, (int) Math.ceil(s.cx) + s.halfX);
            envMaxZ = Math.max(envMaxZ, (int) Math.ceil(s.cz) + s.halfZ);
        }

        // === STEP 2: Locate N/E/S/W gates outside slot envelope with 27-block straight tangent ===
        int clearance = cfg.perimeterWall().wallClearance();
        int gateHalfTangent = cfg.perimeterWall().gateTangentWidth() / 2;
        int gateHalfOpen = cfg.perimeterWall().gateOpeningWidth() / 2;
        int wallMinX = envMinX - clearance;
        int wallMaxX = envMaxX + clearance;
        int wallMinZ = envMinZ - clearance;
        int wallMaxZ = envMaxZ + clearance;

        List<PlannedGate> gates = new ArrayList<>(4);
        // Gate directions ordered clockwise around HQ: North -> East -> South -> West
        gates.add(makeGate("gate_north", "north", hqX, wallMinZ, 180, baseY, safeMode, cfg, grid, gateHalfTangent, gateHalfOpen));
        gates.add(makeGate("gate_east", "east", wallMaxX, hqZ, 270, baseY, safeMode, cfg, grid, gateHalfTangent, gateHalfOpen));
        gates.add(makeGate("gate_south", "south", hqX, wallMaxZ, 0, baseY, safeMode, cfg, grid, gateHalfTangent, gateHalfOpen));
        gates.add(makeGate("gate_west", "west", wallMinX, hqZ, 90, baseY, safeMode, cfg, grid, gateHalfTangent, gateHalfOpen));

        // === STEP 3: Enclosing convex hull + vertex pruning + min interior angle >= 110 deg -> bastions ===
        List<Vec2> hullInput = new ArrayList<>();
        for (MutableSlot s : slots) {
            int pad = clearance;
            int minX = (int) Math.round(s.cx) - s.halfX - pad;
            int maxX = (int) Math.round(s.cx) + s.halfX + pad;
            int minZ = (int) Math.round(s.cz) - s.halfZ - pad;
            int maxZ = (int) Math.round(s.cz) + s.halfZ + pad;
            hullInput.add(new Vec2(minX, minZ));
            hullInput.add(new Vec2(maxX, minZ));
            hullInput.add(new Vec2(maxX, maxZ));
            hullInput.add(new Vec2(minX, maxZ));
        }
        for (PlannedGate g : gates) {
            hullInput.add(new Vec2(g.tangentStartX(), g.tangentStartZ()));
            hullInput.add(new Vec2(g.tangentEndX(), g.tangentEndZ()));
        }

        List<Vec2> rawHull = convexHull(hullInput);
        // Ensure clockwise order around (hqX, hqZ)
        List<Vec2> relaxedHull = relaxAndPrunePolygon(
                rawHull,
                hqX, hqZ,
                cfg.perimeterWall().minNodeSpacing(),
                cfg.perimeterWall().maxNodeSpacing(),
                cfg.perimeterWall().minInteriorAngleDeg()
        );

        // Build ordered perimeter anchor sequence inserting the 4 straight gate tangents on N/E/S/W faces
        List<PlannedBastion> bastions = new ArrayList<>();
        List<PerimeterArc> wallArcs = buildPerimeterArcs(relaxedHull, gates, bastions, hqX, hqZ, baseY, safeMode, cfg, grid);

        // === STEP 4 & 5: Distance-Field Curved Curtain Walls (0 Barbed Wire, 0 Bastion Interior Intrusion, Linear Half-Slab Slope) ===
        Map<Long, String> proceduralMap = new LinkedHashMap<>();
        Set<Long> wallSolidXZ = new HashSet<>();
        Set<Long> curtainWallXZ = new HashSet<>();
        Set<Long> gateBarrierXZ = new HashSet<>();
        Set<Long> bastionFootprintXZ = new HashSet<>();
        Map<Long, Integer> wallTopYMap = new HashMap<>();

        // Mark gate footprints & closed-gate barrier lines for flood-fill verification (matches solid guardhouses of gate_*_t1.nbt)
        for (PlannedGate g : gates) {
            boolean ns = "north".equals(g.direction()) || "south".equals(g.direction());
            int halfW = Math.min(12, gateHalfTangent);
            int halfD = 3;
            for (int dx = -halfW; dx <= halfW; dx++) {
                for (int dz = -halfD; dz <= halfD; dz++) {
                    int wx = g.centerX() + (ns ? dx : dz);
                    int wz = g.centerZ() + (ns ? dz : dx);
                    int distAlong = Math.abs(dx);
                    if (distAlong <= gateHalfOpen && Math.abs(dz) <= 1) {
                        gateBarrierXZ.add(packXZ(wx, wz));
                    } else if (distAlong > gateHalfOpen) {
                        wallSolidXZ.add(packXZ(wx, wz));
                        wallTopYMap.put(packXZ(wx, wz), g.baseY() + 4);
                    }
                }
            }
        }

        // Solid bastion tower walls sit at r=5..6 in corner_bastion_t1.nbt (while full octagonal foundation stays r=10 in Step 8)
        for (PlannedBastion b : bastions) {
            for (int dx = -5; dx <= 5; dx++) {
                for (int dz = -5; dz <= 5; dz++) {
                    int adx = Math.abs(dx), adz = Math.abs(dz);
                    if (adx + adz > 8) continue;
                    long k = packXZ(b.centerX() + dx, b.centerZ() + dz);
                    bastionFootprintXZ.add(k);
                    wallSolidXZ.add(k);
                    wallTopYMap.put(k, b.baseY() + 4);
                }
            }
        }

        int wallHalfThick = Math.max(1, cfg.perimeterWall().wallThickness() / 2);
        int wallHeight = cfg.perimeterWall().wallHeightT1();
        double maxWallDist = wallHalfThick + 0.48;
        int wallSearchR = wallHalfThick + 2;

        // Build unified compound-wide wall ribbon samples with linear pinned walkway slopes
        record WallSample(int x, int walkY, int z, double nx, double nz, boolean isStep, int orderIdx, int climbDx, int climbDz) {}
        List<WallSample> allWallSamples = new ArrayList<>();
        int globalOrder = 0;

        for (PerimeterArc arc : wallArcs) {
            List<Vec2> samples = sampleQuadraticSpline(arc.p0(), arc.ctrl(), arc.p1(), cfg.perimeterWall().minCurveRadius());
            List<RoadNetworkPlanner.Vec2d> v2 = new ArrayList<>(samples.size());
            for (Vec2 sp : samples) v2.add(new RoadNetworkPlanner.Vec2d(sp.x(), sp.z()));
            List<int[]> dense = RoadNetworkPlanner.densifyCenterline(v2);
            int n = dense.size();
            if (n < 2) continue;

            int[] rawY = new int[n];
            int minAllowedWallY = cfg.minWritableY() + 3;
            for (int i = 0; i < n; i++) {
                double t = i / (double) (n - 1);
                int linY = (int) Math.round(arc.y0() + (arc.y1() - arc.y0()) * t);
                if (safeMode != TerrainMode.SEA) {
                    int surfClear = grid.sample(dense.get(i)[0], dense.get(i)[1]).surfaceY() + 3;
                    if (surfClear > linY) {
                        linY = Math.min(linY + 4, surfClear);
                    }
                }
                rawY[i] = Math.max(minAllowedWallY, linY);
            }
            rawY[0] = Math.max(minAllowedWallY, arc.y0());
            rawY[n - 1] = Math.max(minAllowedWallY, arc.y1());
            Set<Integer> pinned = Set.of(0, n - 1);
            int[] walkY = RoadNetworkPlanner.enforceMaxSlope2Per10(dense, rawY, pinned, minAllowedWallY, 3);

            for (int i = 0; i < n; i++) {
                int[] p = dense.get(i);
                int[] prev = dense.get(Math.max(0, i - 1));
                int[] nxt = dense.get(Math.min(n - 1, i + 1));
                double tx = nxt[0] - prev[0];
                double tz = nxt[1] - prev[1];
                double len = Math.hypot(tx, tz);
                if (len < 1e-6) {
                    tx = 1.0; tz = 0.0; len = 1.0;
                }
                // Outward normal pointing away from HQ center
                double nx = -tz / len;
                double nz = tx / len;
                if ((p[0] - hqX) * nx + (p[1] - hqZ) * nz < 0) {
                    nx = -nx;
                    nz = -nz;
                }
                boolean isStep = (i > 0 && walkY[i] > walkY[i - 1]) || (i + 1 < n && walkY[i] > walkY[i + 1]);
                int climbDx = 0, climbDz = 0;
                if (i > 0 && walkY[i] > walkY[i - 1]) {
                    climbDx = p[0] - dense.get(i - 1)[0];
                    climbDz = p[1] - dense.get(i - 1)[1];
                } else if (i + 1 < n && walkY[i] > walkY[i + 1]) {
                    climbDx = p[0] - dense.get(i + 1)[0];
                    climbDz = p[1] - dense.get(i + 1)[1];
                } else if (i > 0 && walkY[i] < walkY[i - 1]) {
                    climbDx = dense.get(i - 1)[0] - p[0];
                    climbDz = dense.get(i - 1)[1] - p[1];
                } else if (i + 1 < n && walkY[i] < walkY[i + 1]) {
                    climbDx = dense.get(i + 1)[0] - p[0];
                    climbDz = dense.get(i + 1)[1] - p[1];
                }
                allWallSamples.add(new WallSample(p[0], walkY[i], p[1], nx, nz, isStep, globalOrder++, climbDx, climbDz));
            }
        }

        // Single-pass 2D distance-field assignment across entire perimeter wall (0 corner fighting, 0 diagonal gaps)
        Map<Long, double[]> wallRibbon = new LinkedHashMap<>(); // xz -> [minDist, sampleIdx, signedOutwardN]
        for (int i = 0; i < allWallSamples.size(); i++) {
            WallSample s = allWallSamples.get(i);
            for (int dz = -wallSearchR; dz <= wallSearchR; dz++) {
                for (int dx = -wallSearchR; dx <= wallSearchR; dx++) {
                    int wx = s.x() + dx;
                    int wz = s.z() + dz;
                    double dist = Math.hypot(dx, dz);
                    if (dist > maxWallDist) continue;
                    long xzKey = packXZ(wx, wz);
                    double[] prev = wallRibbon.get(xzKey);
                    if (prev == null || dist < prev[0]) {
                        double signedN = dx * s.nx() + dz * s.nz();
                        wallRibbon.put(xzKey, new double[]{dist, i, signedN});
                    }
                }
            }
        }

        for (Map.Entry<Long, double[]> entry : wallRibbon.entrySet()) {
            long xzKey = entry.getKey();
            int wx = unpackX(xzKey);
            int wz = unpackZ(xzKey);
            if (isInsideGateOpening(wx, wz, gates)
                    || isInsideGateInterior(wx, wz, gates)
                    || isInsideBastionInterior(wx, wz, bastions)) {
                continue;
            }
            WallSample s = allWallSamples.get((int) entry.getValue()[1]);
            double signedN = entry.getValue()[2];
            int wy = s.walkY();

            wallSolidXZ.add(xzKey);
            curtainWallXZ.add(xzKey);
            wallTopYMap.put(xzKey, wy);

            boolean outerFace = signedN >= wallHalfThick - 0.65;
            boolean innerFace = signedN <= -(wallHalfThick - 0.65);

            TerrainGrid.ColumnSample col = grid.sample(wx, wz);
            int naturalFloor = Math.max(cfg.minWritableY(), col.surfaceY() - 2);
            int footStart = safeMode == TerrainMode.SEA ? Math.max(cfg.minWritableY(), baseY - 3) : Math.min(wy - 4, naturalFloor);
            footStart = Math.max(cfg.minWritableY(), footStart);

            for (int y = footStart; y <= wy - 1; y++) {
                String mat;
                if (y <= baseY - 2) {
                    mat = "ae2:sky_stone_brick";
                } else if (y == wy - 1 || y == baseY) {
                    mat = "create:industrial_iron_block";
                } else {
                    mat = outerFace ? "create:cut_deepslate_bricks" : "chipped:bolted_light_gray_concrete";
                }
                putBlock(proceduralMap, wx, y, wz, mat, cfg);
            }

            // Clean parapet & walkway crest: ZERO barbed_wire, smooth bottom half-slabs at step transitions
            if (outerFace) {
                putBlock(proceduralMap, wx, wy, wz, "create:cut_deepslate_bricks", cfg);
                String cap = s.isStep()
                        ? "minecraft:deepslate_tile_slab[type=bottom]"
                        : ((s.orderIdx() % 2 == 0) ? "create:cut_deepslate_bricks" : "minecraft:deepslate_tile_slab[type=bottom]");
                putBlock(proceduralMap, wx, wy + 1, wz, cap, cfg);
                for (int ay = 2; ay <= 4; ay++) {
                    putBlock(proceduralMap, wx, wy + ay, wz, "minecraft:air", cfg);
                }
            } else if (innerFace) {
                putBlock(proceduralMap, wx, wy, wz, "ae2:sky_stone_brick", cfg);
                String innerCap = s.isStep() ? "minecraft:deepslate_tile_slab[type=bottom]" : "mcwfences:panelled_metal_fence";
                putBlock(proceduralMap, wx, wy + 1, wz, innerCap, cfg);
                for (int ay = 2; ay <= 4; ay++) {
                    putBlock(proceduralMap, wx, wy + ay, wz, "minecraft:air", cfg);
                }
            } else {
                if (s.isStep()) {
                    putBlock(proceduralMap, wx, wy - 1, wz, "ae2:sky_stone_brick", cfg);
                    String stairDir = Math.abs(s.climbDx()) >= Math.abs(s.climbDz())
                            ? (s.climbDx() >= 0 ? "east" : "west")
                            : (s.climbDz() >= 0 ? "south" : "north");
                    putBlock(proceduralMap, wx, wy, wz,
                            (s.climbDx() != 0 || s.climbDz() != 0)
                                    ? "minecraft:deepslate_brick_stairs[facing=" + stairDir + "]"
                                    : "minecraft:deepslate_tile_slab[type=bottom]",
                            cfg);
                } else {
                    putBlock(proceduralMap, wx, wy, wz, "factory_blocks:large_plating", cfg);
                }
                for (int ay = 1; ay <= 4; ay++) {
                    putBlock(proceduralMap, wx, wy + ay, wz, "minecraft:air", cfg);
                }
            }
        }

        // Attach backup ladders on any >=2-block vertical docking step adjacent to bastions/gates
        for (WallSample s : allWallSamples) {
            if ((s.climbDx() == 0 && s.climbDz() == 0) || s.walkY() <= cfg.minWritableY() + 2) continue;
            String faceAway = Math.abs(s.climbDx()) >= Math.abs(s.climbDz())
                    ? (s.climbDx() >= 0 ? "west" : "east")
                    : (s.climbDz() >= 0 ? "north" : "south");
            int lx = s.x() + ("east".equals(faceAway) ? 1 : ("west".equals(faceAway) ? -1 : 0));
            int lz = s.z() + ("south".equals(faceAway) ? 1 : ("north".equals(faceAway) ? -1 : 0));
            long lk = packXZ(lx, lz);
            if (!isInsideBastionInterior(lx, lz, bastions) && !isInsideGateInterior(lx, lz, gates)
                    && !isInsideGateOpening(lx, lz, gates) && wallTopYMap.containsKey(lk)) {
                int lowerY = wallTopYMap.get(lk);
                if (s.walkY() - lowerY >= 2) {
                    for (int ly = lowerY + 1; ly < s.walkY(); ly++) {
                        putBlock(proceduralMap, lx, ly, lz, "minecraft:ladder[facing=" + faceAway + "]", cfg);
                    }
                }
            }
        }

        // Step 5a: Wall Seal Pass — bridge exterior/docking gaps safely (never inside bastion/gate interiors, zero barbed wire)
        int junctionSeals = 0;
        List<Long> existingWallKeys = new ArrayList<>(wallSolidXZ);
        for (Long k : existingWallKeys) {
            int wx = unpackX(k);
            int wz = unpackZ(k);
            for (int[] d : new int[][]{{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1}}) {
                int nx = wx + d[0];
                int nz = wz + d[1];
                long nk = packXZ(nx, nz);
                int mx = wx + d[0] / 2;
                int mz = wz + d[1] / 2;
                long mk = packXZ(mx, mz);
                if (wallSolidXZ.contains(nk) && !wallSolidXZ.contains(mk)
                        && !isInsideGateOpening(mx, mz, gates)
                        && !isInsideGateInterior(mx, mz, gates)
                        && !isInsideBastionInterior(mx, mz, bastions)) {
                    int sealTopY = Math.max(wallTopYMap.getOrDefault(k, baseY + wallHeight - 1),
                            wallTopYMap.getOrDefault(nk, baseY + wallHeight - 1));
                    sealColumn(proceduralMap, wallSolidXZ, wallTopYMap, mx, mz, sealTopY, cfg, grid);
                    junctionSeals++;
                }
            }
        }

        // Compute outer compound bounds
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (Long k : wallSolidXZ) {
            minX = Math.min(minX, unpackX(k));
            minZ = Math.min(minZ, unpackZ(k));
            maxX = Math.max(maxX, unpackX(k));
            maxZ = Math.max(maxZ, unpackZ(k));
        }
        minX -= 4;
        minZ -= 4;
        maxX += 4;
        maxZ += 4;

        Set<Long> interiorXZ = new HashSet<>();
        SealCheckResult sealCheck = runFloodFillSealCheck(minX, minZ, maxX, maxZ, wallSolidXZ, gateBarrierXZ, slots, interiorXZ);
        if (!sealCheck.sealed()) {
            for (int i = 0; i < relaxedHull.size(); i++) {
                Vec2 a = relaxedHull.get(i);
                Vec2 b = relaxedHull.get((i + 1) % relaxedHull.size());
                int steps = Math.max(1, (int) Math.ceil(Math.hypot(b.x() - a.x(), b.z() - a.z())));
                for (int s = 0; s <= steps; s++) {
                    double t = s / (double) steps;
                    int wx = (int) Math.round(a.x() + (b.x() - a.x()) * t);
                    int wz = (int) Math.round(a.z() + (b.z() - a.z()) * t);
                    for (int dx = -1; dx <= 1; dx++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            int rx = wx + dx;
                            int rz = wz + dz;
                            if (!isInsideGateOpening(rx, rz, gates)
                                    && !isInsideGateInterior(rx, rz, gates)
                                    && !isInsideBastionInterior(rx, rz, bastions)) {
                                if (!wallSolidXZ.contains(packXZ(rx, rz))) {
                                    sealColumn(proceduralMap, wallSolidXZ, wallTopYMap, rx, rz, baseY + wallHeight - 1, cfg, grid);
                                    junctionSeals++;
                                }
                            }
                        }
                    }
                }
            }
            interiorXZ.clear();
            sealCheck = runFloodFillSealCheck(minX, minZ, maxX, maxZ, wallSolidXZ, gateBarrierXZ, slots, interiorXZ);
        }
        sealCheck = new SealCheckResult(
                sealCheck.sealed(),
                sealCheck.outsideVisited(),
                sealCheck.reachableSlots(),
                0,
                junctionSeals
        );

        // Convert slots to immutable PlannedSlot list
        List<PlannedSlot> plannedSlots = new ArrayList<>(slots.size());
        int slotRoadClear = cfg.roads().internalRoadSlotClearance();
        int mainHalfW = cfg.roads().internalMainWidth() / 2;
        int spurHalfW = cfg.roads().internalSpurWidth() / 2;
        int astarSlotPad = slotRoadClear + mainHalfW + 1;
        int entryOffset = astarSlotPad + 1;
        for (MutableSlot ms : slots) {
            int scx = (int) Math.round(ms.cx);
            int scz = (int) Math.round(ms.cz);
            int[] entry = computeEntryPoint(scx, scz, ms.halfX, ms.halfZ, ms.roadFace, ms.rotation, entryOffset);
            plannedSlots.add(new PlannedSlot(
                    ms.slotId, ms.inner, ms.startTier, scx, ms.baseY, scz, ms.rotation,
                    scx - ms.halfX, scz - ms.halfZ, scx + ms.halfX, scz + ms.halfZ,
                    entry[0], entry[1]
            ));
        }

        // === STEP 6 & 7: Clean Trunk Skeleton + Single-Spur Internal Roads via 2D Ribbon + <=1:5 Half-Slabs ===
        Set<Long> blockedForRoad = buildSlotBlockSetWithEntranceAprons(plannedSlots, astarSlotPad);
        Set<Long> physicalSlotMask = new HashSet<>();
        for (PlannedSlot ps : plannedSlots) {
            for (int x = ps.maxPadMinX() - 1; x <= ps.maxPadMaxX() + 1; x++) {
                for (int z = ps.maxPadMinZ() - 1; z <= ps.maxPadMaxZ() + 1; z++) {
                    physicalSlotMask.add(packXZ(x, z));
                }
            }
        }
        Set<Long> mainArterySet = new HashSet<>();
        List<int[]> mainArteryCells = new ArrayList<>();
        Set<Long> spurSet = new HashSet<>();
        List<int[]> spurCells = new ArrayList<>();

        List<InternalRibbonRun> internalRuns = new ArrayList<>();
        List<int[]> trunkNodes = new ArrayList<>(); // [x, y, z]

        PlannedSlot hubSlot = plannedSlots.get(0);
        int hubX = hubSlot.entryX();
        int hubZ = hubSlot.entryZ();
        int hubY = Math.max(cfg.minWritableY() + 2, hubSlot.baseY() - 1);
        int minRoadY = Math.max(cfg.minWritableY() + 1, cfg.minCutY());
        int maxRise = cfg.roads().maxSlopeRisePer10Blocks();

        // Trunk lines ONLY from command_hub entrance plaza to the 4 gate interior thresholds
        Set<Long> trunkHintCells = new HashSet<>();
        for (PlannedGate g : gates) {
            int inX = g.centerX() + ("east".equals(g.direction()) ? -9 : ("west".equals(g.direction()) ? 9 : 0));
            int inZ = g.centerZ() + ("south".equals(g.direction()) ? -9 : ("north".equals(g.direction()) ? 9 : 0));
            int gateY = Math.max(minRoadY, g.baseY() - 1);
            List<int[]> raw = astar2D(hubX, hubZ, inX, inZ, minX, minZ, maxX, maxZ, blockedForRoad, physicalSlotMask, wallSolidXZ, trunkHintCells);
            InternalRibbonRun run = smoothAndProfileInternalRoad(raw, hubY, gateY, mainHalfW, true, minRoadY, maxRise, safeMode, baseY, cfg, grid);
            if (run != null) {
                internalRuns.add(run);
                for (int i = 0; i < run.xz().size(); i++) {
                    int[] pt = run.xz().get(i);
                    trunkHintCells.add(packXZ(pt[0], pt[1]));
                    trunkNodes.add(new int[]{pt[0], run.y()[i], pt[1]});
                }
            }
        }
        if (trunkNodes.isEmpty()) {
            trunkNodes.add(new int[]{hubX, hubY, hubZ});
        }

        // Single shortest graded path from each slot's rotated pad face -> entry -> nearest trunk point (0 cliff drops)
        for (int i = 0; i < plannedSlots.size(); i++) {
            PlannedSlot ps = plannedSlots.get(i);
            int slotY = Math.max(minRoadY, ps.baseY() - 1);
            int padCx = Math.max(ps.maxPadMinX(), Math.min(ps.maxPadMaxX(), ps.entryX()));
            int padCz = Math.max(ps.maxPadMinZ(), Math.min(ps.maxPadMaxZ(), ps.entryZ()));
            if (i == 0) {
                List<int[]> apron = List.of(new int[]{padCx, padCz}, new int[]{ps.entryX(), ps.entryZ()});
                InternalRibbonRun apronRun = smoothAndProfileInternalRoad(apron, slotY, hubY, spurHalfW, true, minRoadY, maxRise, safeMode, baseY, cfg, grid);
                if (apronRun != null) internalRuns.add(apronRun);
                continue;
            }

            int[] nearest = findNearestCell3D(ps.entryX(), ps.entryZ(), trunkNodes);
            if (nearest == null) continue;
            double dist = Math.hypot(nearest[0] - ps.entryX(), nearest[2] - ps.entryZ());
            int halfW = ps.inner() ? mainHalfW : spurHalfW;
            if (dist <= cfg.roads().spurSkipDistance()) {
                List<int[]> unifiedShort = List.of(
                        new int[]{padCx, padCz},
                        new int[]{ps.entryX(), ps.entryZ()},
                        new int[]{nearest[0], nearest[2]}
                );
                InternalRibbonRun directRun = smoothAndProfileInternalRoad(unifiedShort, slotY, nearest[1], halfW, ps.inner(), minRoadY, maxRise, safeMode, baseY, cfg, grid);
                if (directRun != null) internalRuns.add(directRun);
                continue;
            }
            List<int[]> raw = astar2D(ps.entryX(), ps.entryZ(), nearest[0], nearest[2], minX, minZ, maxX, maxZ, blockedForRoad, physicalSlotMask, wallSolidXZ, trunkHintCells);
            List<int[]> unified = new ArrayList<>(raw.size() + 1);
            unified.add(new int[]{padCx, padCz});
            unified.addAll(raw);
            InternalRibbonRun spurRun = smoothAndProfileInternalRoad(unified, slotY, nearest[1], halfW, ps.inner(), minRoadY, maxRise, safeMode, baseY, cfg, grid);
            if (spurRun != null) {
                internalRuns.add(spurRun);
            }
        }

        // === STEP 8a: Solid Foundations for Slots, Gates & Bastions BEFORE road ribbon so foundations never clip roads ===
        applyStep8PadsAndFoundations(
                safeMode, plannedSlots, gates, bastions, curtainWallXZ,
                proceduralMap, cfg, grid
        );

        // Single-pass 2D distance-field rasterization across ALL internal road runs (0 pad-eating, 0 diagonal holes)
        emitInternalRoadsRibbon(
                internalRuns, mainArterySet, mainArteryCells, spurSet, spurCells,
                proceduralMap, baseY, safeMode, cfg, grid, physicalSlotMask
        );

        // === STEP 8b: Interior Micro-Terrain Grading (strictly outside slots, walls & internal roads) ===
        applyStep8InteriorGrading(
                safeMode, baseY, plannedSlots, wallSolidXZ, interiorXZ, mainArterySet, spurSet,
                proceduralMap, cfg, grid
        );

        // Sort procedural blocks bottom-up by Y for clean progressive aesthetics
        List<PlannedBlock> sortedBlocks = new ArrayList<>(proceduralMap.size());
        for (Map.Entry<Long, String> e : proceduralMap.entrySet()) {
            long k = e.getKey();
            int bx = unpack3DX(k);
            int by = unpack3DY(k);
            int bz = unpack3DZ(k);
            sortedBlocks.add(new PlannedBlock(bx, by, bz, e.getValue()));
        }
        sortedBlocks.sort(Comparator.comparingInt(PlannedBlock::y).thenComparingInt(PlannedBlock::z).thenComparingInt(PlannedBlock::x));

        List<int[]> hullOut = new ArrayList<>(relaxedHull.size());
        for (Vec2 v : relaxedHull) {
            hullOut.add(new int[]{(int) Math.round(v.x()), (int) Math.round(v.z())});
        }

        return new PlannedCompound(
                hq, safeMode, baseY,
                Collections.unmodifiableList(plannedSlots),
                Collections.unmodifiableList(gates),
                Collections.unmodifiableList(bastions),
                Collections.unmodifiableList(hullOut),
                Collections.unmodifiableList(sortedBlocks),
                Collections.unmodifiableList(mainArteryCells),
                Collections.unmodifiableList(spurCells),
                sealCheck,
                minX, minZ, maxX, maxZ
        );
    }

    private static List<MutableSlot> scatterSlots(
            int hqX, int hqZ, int baseY, TerrainMode mode, long rng,
            BuildingConfig cfg, BlueprintManifest.Catalog catalog, TerrainGrid grid
    ) {
        List<MutableSlot> slots = new ArrayList<>(15);
        int margin = cfg.hqScatter().slotMargin();

        // 0: command_hub anchored directly on HQ center so bastion_core lands at exact hqAnchor
        BlueprintManifest.SlotDef hubDef = catalog.innerSlots().get("command_hub");
        int hubHx = (hubDef != null ? hubDef.maxFootprintX() : 45) / 2 + 1;
        int hubHz = (hubDef != null ? hubDef.maxFootprintZ() : 39) / 2 + 1;
        MutableSlot hub = new MutableSlot("command_hub", true, 0, hubHx, hubHz, 0, "south", hqX, hqZ);
        hub.baseY = baseY;
        slots.add(hub);

        // Remaining 6 inner core slots: seed-shuffled order + wider organic angular/radial scatter around command_hub
        List<String> innerIds = new ArrayList<>(catalog.innerSlots().keySet());
        innerIds.remove("command_hub");
        for (int i = innerIds.size() - 1; i > 0; i--) {
            rng = mix64(rng);
            int j = (int) Math.floorMod(rng, i + 1);
            String tmp = innerIds.get(i);
            innerIds.set(i, innerIds.get(j));
            innerIds.set(j, tmp);
        }
        double baseRot = nextUnitDouble(rng) * Math.PI * 2.0;
        for (int i = 0; i < innerIds.size(); i++) {
            String id = innerIds.get(i);
            BlueprintManifest.SlotDef def = catalog.innerSlots().get(id);
            rng = mix64(rng);
            double sectorAng = baseRot + (Math.PI * 2.0 * i) / innerIds.size() + (nextUnitDouble(rng) - 0.5) * 1.04;
            rng = mix64(rng);
            double rad = cfg.hqScatter().coreRadiusMin() + nextUnitDouble(rng) * (cfg.hqScatter().coreRadiusMax() - cfg.hqScatter().coreRadiusMin());
            rng = mix64(rng);
            int rotQuarterOffset = nextUnitDouble(rng) < 0.35 ? 1 : 0;
            int rot = (((int) Math.round(((Math.toDegrees(sectorAng) + 180.0) % 360.0) / 90.0) + rotQuarterOffset) * 90) % 360;
            boolean swapped = (rot == 90 || rot == 270);
            int hx = (swapped ? def.maxFootprintZ() : def.maxFootprintX()) / 2 + 1;
            int hz = (swapped ? def.maxFootprintX() : def.maxFootprintZ()) / 2 + 1;
            slots.add(new MutableSlot(id, true, def.startTier(), hx, hz, rot, def.roadFace(),
                    hqX + Math.cos(sectorAng) * rad, hqZ + Math.sin(sectorAng) * rad));
        }

        // 8 outer slots: seed-shuffled order + wider organic angular/radial scatter in outer band
        List<String> outerIds = new ArrayList<>(catalog.outerSlots().keySet());
        for (int i = outerIds.size() - 1; i > 0; i--) {
            rng = mix64(rng);
            int j = (int) Math.floorMod(rng, i + 1);
            String tmp = outerIds.get(i);
            outerIds.set(i, outerIds.get(j));
            outerIds.set(j, tmp);
        }
        rng = mix64(rng);
        double outerRot = nextUnitDouble(rng) * Math.PI * 2.0;
        for (int i = 0; i < outerIds.size(); i++) {
            String id = outerIds.get(i);
            BlueprintManifest.SlotDef def = catalog.outerSlots().get(id);
            rng = mix64(rng);
            double sectorAng = outerRot + (Math.PI * 2.0 * i) / outerIds.size() + (nextUnitDouble(rng) - 0.5) * 0.84;
            rng = mix64(rng);
            double rad = cfg.hqScatter().outerRadiusMin() + nextUnitDouble(rng) * (cfg.hqScatter().outerRadiusMax() - cfg.hqScatter().outerRadiusMin());
            rng = mix64(rng);
            int rotQuarterOffset = nextUnitDouble(rng) < 0.35 ? 1 : 0;
            int rot = (((int) Math.round(((Math.toDegrees(sectorAng) + 180.0) % 360.0) / 90.0) + rotQuarterOffset) * 90) % 360;
            boolean swapped = (rot == 90 || rot == 270);
            int hx = (swapped ? def.maxFootprintZ() : def.maxFootprintX()) / 2 + 1;
            int hz = (swapped ? def.maxFootprintX() : def.maxFootprintZ()) / 2 + 1;
            slots.add(new MutableSlot(id, false, def.startTier(), hx, hz, rot, def.roadFace(),
                    hqX + Math.cos(sectorAng) * rad, hqZ + Math.sin(sectorAng) * rad));
        }

        // Iterative AABB separation guaranteeing 0 overlaps & strict >= slotMargin spacing across rotated T5 footprints
        for (int iter = 0; iter < 240; iter++) {
            boolean moved = false;
            for (int i = 0; i < slots.size(); i++) {
                for (int j = i + 1; j < slots.size(); j++) {
                    MutableSlot a = slots.get(i);
                    MutableSlot b = slots.get(j);
                    double reqX = a.halfX + b.halfX + margin + 2.0;
                    double reqZ = a.halfZ + b.halfZ + margin + 2.0;
                    double dx = b.cx - a.cx;
                    double dz = b.cz - a.cz;
                    double ovX = reqX - Math.abs(dx);
                    double ovZ = reqZ - Math.abs(dz);
                    if (ovX > 0.0 && ovZ > 0.0) {
                        moved = true;
                        double pushX = 0.0;
                        double pushZ = 0.0;
                        if (ovX < ovZ) {
                            pushX = (dx >= 0 ? 1.0 : -1.0) * (ovX + 1.0);
                        } else {
                            pushZ = (dz >= 0 ? 1.0 : -1.0) * (ovZ + 1.0);
                        }
                        if (i == 0) {
                            // Keep command_hub fixed at hqAnchor
                            b.cx += pushX;
                            b.cz += pushZ;
                        } else {
                            a.cx -= pushX * 0.5;
                            a.cz -= pushZ * 0.5;
                            b.cx += pushX * 0.5;
                            b.cz += pushZ * 0.5;
                        }
                    }
                }
            }
            if (!moved) break;
        }

        // Assign terrain-clamped baseY per slot
        int maxDelta = mode == TerrainMode.MOUNTAIN ? cfg.hqScatter().maxMountainSlotDeltaY() : cfg.hqScatter().maxPlainsSlotDeltaY();
        for (int i = 1; i < slots.size(); i++) {
            MutableSlot s = slots.get(i);
            if (mode == TerrainMode.SEA) {
                s.baseY = baseY;
            } else {
                int sy = grid.sample((int) Math.round(s.cx), (int) Math.round(s.cz)).surfaceY();
                int clamped = Math.max(baseY - maxDelta, Math.min(baseY + maxDelta, sy));
                s.baseY = Math.max(cfg.minCutY() + 2, clamped);
            }
        }
        return slots;
    }

    private static PlannedGate makeGate(
            String id, String dir, int cx, int cz, int rot, int baseY, TerrainMode mode,
            BuildingConfig cfg, TerrainGrid grid, int halfTangent, int halfOpen
    ) {
        int gy = mode == TerrainMode.SEA ? baseY : Math.max(cfg.minCutY() + 2, Math.max(baseY - 3, Math.min(baseY + 3, grid.sample(cx, cz).surfaceY())));
        boolean ns = "north".equals(dir) || "south".equals(dir);
        int tsx = ns ? cx - halfTangent : cx;
        int tsz = ns ? cz : cz - halfTangent;
        int tex = ns ? cx + halfTangent : cx;
        int tez = ns ? cz : cz + halfTangent;

        int oMinX = ns ? cx - halfOpen : cx - 8;
        int oMaxX = ns ? cx + halfOpen : cx + 8;
        int oMinZ = ns ? cz - 8 : cz - halfOpen;
        int oMaxZ = ns ? cz + 8 : cz + halfOpen;

        int depX = cx + ("east".equals(dir) ? 14 : ("west".equals(dir) ? -14 : 0));
        int depZ = cz + ("south".equals(dir) ? 14 : ("north".equals(dir) ? -14 : 0));

        return new PlannedGate(id, dir, cx, gy, cz, rot, oMinX, oMinZ, oMaxX, oMaxZ, depX, depZ, tsx, tsz, tex, tez);
    }

    private static List<Vec2> convexHull(List<Vec2> pts) {
        List<Vec2> sorted = new ArrayList<>(pts);
        sorted.sort(Comparator.comparingDouble(Vec2::x).thenComparingDouble(Vec2::z));
        List<Vec2> lower = new ArrayList<>();
        for (Vec2 p : sorted) {
            while (lower.size() >= 2 && cross(lower.get(lower.size() - 2), lower.get(lower.size() - 1), p) <= 0) {
                lower.remove(lower.size() - 1);
            }
            lower.add(p);
        }
        List<Vec2> upper = new ArrayList<>();
        for (int i = sorted.size() - 1; i >= 0; i--) {
            Vec2 p = sorted.get(i);
            while (upper.size() >= 2 && cross(upper.get(upper.size() - 2), upper.get(upper.size() - 1), p) <= 0) {
                upper.remove(upper.size() - 1);
            }
            upper.add(p);
        }
        lower.remove(lower.size() - 1);
        upper.remove(upper.size() - 1);
        lower.addAll(upper);
        return lower;
    }

    private static double cross(Vec2 o, Vec2 a, Vec2 b) {
        return (a.x() - o.x()) * (b.z() - o.z()) - (a.z() - o.z()) * (b.x() - o.x());
    }

    private static List<Vec2> relaxAndPrunePolygon(
            List<Vec2> hull, int hqX, int hqZ, int minSpacing, int maxSpacing, double minInteriorDeg
    ) {
        List<Vec2> pts = new ArrayList<>(hull);
        // 1. Prune vertices closer than minSpacing
        boolean changed = true;
        while (changed && pts.size() > 6) {
            changed = false;
            for (int i = 0; i < pts.size(); i++) {
                Vec2 a = pts.get(i);
                Vec2 b = pts.get((i + 1) % pts.size());
                if (Math.hypot(b.x() - a.x(), b.z() - a.z()) < minSpacing) {
                    pts.set(i, new Vec2((a.x() + b.x()) * 0.5, (a.z() + b.z()) * 0.5));
                    pts.remove((i + 1) % pts.size());
                    changed = true;
                    break;
                }
            }
        }
        // 2. Smooth out sharp interior angles (< minInteriorDeg) by outward chamfer
        for (int pass = 0; pass < 4; pass++) {
            List<Vec2> next = new ArrayList<>();
            int n = pts.size();
            for (int i = 0; i < n; i++) {
                Vec2 prev = pts.get((i - 1 + n) % n);
                Vec2 cur = pts.get(i);
                Vec2 nxt = pts.get((i + 1) % n);
                double ang = interiorAngleDeg(prev, cur, nxt);
                if (ang < minInteriorDeg && n >= 4) {
                    // Bevel sharp corner outward slightly to preserve enclosure while widening angle
                    Vec2 p1 = new Vec2(cur.x() * 0.72 + prev.x() * 0.28, cur.z() * 0.72 + prev.z() * 0.28);
                    Vec2 p2 = new Vec2(cur.x() * 0.72 + nxt.x() * 0.28, cur.z() * 0.72 + nxt.z() * 0.28);
                    p1 = pushOutward(p1, hqX, hqZ, 6.0);
                    p2 = pushOutward(p2, hqX, hqZ, 6.0);
                    if (Math.hypot(p2.x() - p1.x(), p2.z() - p1.z()) >= minSpacing * 0.55) {
                        next.add(p1);
                        next.add(p2);
                    } else {
                        next.add(pushOutward(new Vec2((p1.x() + p2.x()) * 0.5, (p1.z() + p2.z()) * 0.5), hqX, hqZ, 4.0));
                    }
                } else {
                    next.add(cur);
                }
            }
            pts = next;
        }
        // 3. Re-enforce minSpacing after beveling
        for (int i = 0; i < pts.size() && pts.size() > 6; i++) {
            Vec2 a = pts.get(i);
            Vec2 b = pts.get((i + 1) % pts.size());
            if (Math.hypot(b.x() - a.x(), b.z() - a.z()) < minSpacing) {
                pts.set(i, new Vec2((a.x() + b.x()) * 0.5, (a.z() + b.z()) * 0.5));
                pts.remove((i + 1) % pts.size());
                i = Math.max(-1, i - 1);
            }
        }
        // Sort clockwise by polar angle around HQ
        pts.sort(Comparator.comparingDouble(p -> Math.atan2(p.z() - hqZ, p.x() - hqX)));
        return pts;
    }

    private static Vec2 pushOutward(Vec2 p, int hqX, int hqZ, double amount) {
        double dx = p.x() - hqX;
        double dz = p.z() - hqZ;
        double d = Math.hypot(dx, dz);
        if (d < 1e-4) return p;
        return new Vec2(p.x() + (dx / d) * amount, p.z() + (dz / d) * amount);
    }

    private static double interiorAngleDeg(Vec2 a, Vec2 b, Vec2 c) {
        double v1x = a.x() - b.x();
        double v1z = a.z() - b.z();
        double v2x = c.x() - b.x();
        double v2z = c.z() - b.z();
        double d1 = Math.hypot(v1x, v1z);
        double d2 = Math.hypot(v2x, v2z);
        if (d1 < 1e-6 || d2 < 1e-6) return 180.0;
        double cos = Math.max(-1.0, Math.min(1.0, (v1x * v2x + v1z * v2z) / (d1 * d2)));
        return Math.toDegrees(Math.acos(cos));
    }

    private record PerimeterArc(Vec2 p0, int y0, Vec2 ctrl, Vec2 p1, int y1) {}

    private static List<PerimeterArc> buildPerimeterArcs(
            List<Vec2> hull,
            List<PlannedGate> gates,
            List<PlannedBastion> bastionsOut,
            int hqX,
            int hqZ,
            int baseY,
            TerrainMode mode,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        record NodeAnchor(boolean isGate, PlannedGate gate, Vec2 pos, double angle, int walkwayY) {}
        int wallDeckRel = 4; // Matches corner_bastion_t1 (+4 turret deck) and gate_*_t1 (+4 wing parapet)

        List<NodeAnchor> anchors = new ArrayList<>();
        for (PlannedGate g : gates) {
            double ang = Math.atan2(g.centerZ() - hqZ, g.centerX() - hqX);
            anchors.add(new NodeAnchor(true, g, new Vec2(g.centerX(), g.centerZ()), ang, g.baseY() + wallDeckRel));
        }

        int bIdx = 0;
        int minSep = cfg.perimeterWall().minNodeSpacing();
        List<Vec2> acceptedBastionPts = new ArrayList<>();
        for (Vec2 hv : hull) {
            boolean tooClose = false;
            for (PlannedGate g : gates) {
                if (Math.hypot(hv.x() - g.centerX(), hv.z() - g.centerZ()) < minSep) {
                    tooClose = true;
                    break;
                }
            }
            for (Vec2 prevB : acceptedBastionPts) {
                if (Math.hypot(hv.x() - prevB.x(), hv.z() - prevB.z()) < minSep) {
                    tooClose = true;
                    break;
                }
            }
            if (tooClose) continue;
            acceptedBastionPts.add(hv);
            int bx = (int) Math.round(hv.x());
            int bz = (int) Math.round(hv.z());
            int by = mode == TerrainMode.SEA ? baseY : Math.max(cfg.minCutY() + 2, Math.max(baseY - 4, Math.min(baseY + 4, grid.sample(bx, bz).surfaceY())));
            double ang = Math.atan2(bz - hqZ, bx - hqX);
            int rot = ((int) Math.round(((Math.toDegrees(ang) + 270.0) % 360.0) / 90.0) * 90) % 360;
            bastionsOut.add(new PlannedBastion("bastion_" + (bIdx++), bx, by, bz, rot));
            anchors.add(new NodeAnchor(false, null, new Vec2(bx, bz), ang, by + wallDeckRel));
        }

        anchors.sort(Comparator.comparingDouble(NodeAnchor::angle));

        List<PerimeterArc> arcs = new ArrayList<>();
        int n = anchors.size();
        for (int i = 0; i < n; i++) {
            NodeAnchor cur = anchors.get(i);
            NodeAnchor nxt = anchors.get((i + 1) % n);

            Vec2 start = cur.isGate() ? gateExitEndpoint(cur.gate(), true, hqX, hqZ, nxt.pos()) : cur.pos();
            Vec2 end = nxt.isGate() ? gateExitEndpoint(nxt.gate(), false, hqX, hqZ, cur.pos()) : nxt.pos();

            Vec2 mid = new Vec2((start.x() + end.x()) * 0.5, (start.z() + end.z()) * 0.5);
            double span = Math.hypot(end.x() - start.x(), end.z() - start.z());
            double bow = Math.min(18.0, Math.max(3.0, span * 0.14));
            Vec2 ctrl = pushOutward(mid, hqX, hqZ, bow);
            arcs.add(new PerimeterArc(start, cur.walkwayY(), ctrl, end, nxt.walkwayY()));
        }
        return arcs;
    }

    private static Vec2 gateExitEndpoint(PlannedGate g, boolean outgoing, int hqX, int hqZ, Vec2 neighbor) {
        Vec2 e1 = new Vec2(g.tangentStartX(), g.tangentStartZ());
        Vec2 e2 = new Vec2(g.tangentEndX(), g.tangentEndZ());
        double d1 = Math.hypot(neighbor.x() - e1.x(), neighbor.z() - e1.z());
        double d2 = Math.hypot(neighbor.x() - e2.x(), neighbor.z() - e2.z());
        return d1 <= d2 ? e1 : e2;
    }

    private static List<Vec2> sampleQuadraticSpline(Vec2 p0, Vec2 p1, Vec2 p2, double minCurveRadius) {
        double chord = Math.hypot(p2.x() - p0.x(), p2.z() - p0.z());
        int steps = Math.max(12, (int) Math.ceil(chord * 2.2));
        List<Vec2> out = new ArrayList<>(steps + 1);
        for (int i = 0; i <= steps; i++) {
            double t = i / (double) steps;
            double omt = 1.0 - t;
            double x = omt * omt * p0.x() + 2.0 * omt * t * p1.x() + t * t * p2.x();
            double z = omt * omt * p0.z() + 2.0 * omt * t * p1.z() + t * t * p2.z();
            out.add(new Vec2(x, z));
        }
        return out;
    }

    private static boolean isInsideGateOpening(int x, int z, List<PlannedGate> gates) {
        for (PlannedGate g : gates) {
            if (x >= g.openMinX() && x <= g.openMaxX() && z >= g.openMinZ() && z <= g.openMaxZ()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInsideBastionInterior(int x, int z, List<PlannedBastion> bastions) {
        for (PlannedBastion b : bastions) {
            int dx = Math.abs(x - b.centerX());
            int dz = Math.abs(z - b.centerZ());
            if (dx <= 4 && dz <= 4 && (dx + dz) <= 6) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInsideGateInterior(int x, int z, List<PlannedGate> gates) {
        for (PlannedGate g : gates) {
            boolean ns = "north".equals(g.direction()) || "south".equals(g.direction());
            int dx = Math.abs(x - g.centerX());
            int dz = Math.abs(z - g.centerZ());
            if (ns ? (dx <= 10 && dz <= 3) : (dz <= 10 && dx <= 3)) {
                return true;
            }
        }
        return false;
    }

    private static void sealColumn(
            Map<Long, String> map,
            Set<Long> wallSolidXZ,
            Map<Long, Integer> wallTopYMap,
            int wx, int wz, int topY,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        long k = packXZ(wx, wz);
        wallSolidXZ.add(k);
        wallTopYMap.put(k, topY);
        int naturalFloor = Math.max(cfg.minWritableY(), grid.sample(wx, wz).surfaceY() - 2);
        int footStart = Math.max(cfg.minWritableY(), Math.min(topY - 6, naturalFloor));
        for (int y = footStart; y <= topY - 4; y++) {
            putBlock(map, wx, y, wz, "ae2:sky_stone_brick", cfg);
        }
        for (int y = Math.max(cfg.minWritableY(), topY - 3); y <= topY; y++) {
            putBlock(map, wx, y, wz, "create:cut_deepslate_bricks", cfg);
        }
        putBlock(map, wx, topY + 1, wz, "minecraft:deepslate_tile_slab[type=bottom]", cfg);
    }

    private static SealCheckResult runFloodFillSealCheck(
            int minX, int minZ, int maxX, int maxZ,
            Set<Long> wallSolidXZ, Set<Long> gateBarrierXZ, List<MutableSlot> slots,
            Set<Long> interiorOut
    ) {
        int bMinX = minX - 2;
        int bMinZ = minZ - 2;
        int bMaxX = maxX + 2;
        int bMaxZ = maxZ + 2;
        int width = bMaxX - bMinX + 1;
        int height = bMaxZ - bMinZ + 1;
        boolean[] visited = new boolean[width * height];

        ArrayDeque<Integer> q = new ArrayDeque<>();
        visited[0] = true;
        q.add(0);
        int visitedCount = 0;

        while (!q.isEmpty()) {
            int idx = q.poll();
            visitedCount++;
            int gx = idx % width;
            int gz = idx / width;
            int wx = bMinX + gx;
            int wz = bMinZ + gz;

            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : dirs) {
                int ngx = gx + d[0];
                int ngz = gz + d[1];
                if (ngx < 0 || ngx >= width || ngz < 0 || ngz >= height) continue;
                int nIdx = ngz * width + ngx;
                if (visited[nIdx]) continue;
                long nKey = packXZ(wx + d[0], wz + d[1]);
                if (wallSolidXZ.contains(nKey) || gateBarrierXZ.contains(nKey)) continue;
                visited[nIdx] = true;
                q.add(nIdx);
            }
        }

        if (interiorOut != null) {
            for (int gz = 0; gz < height; gz++) {
                int wz = bMinZ + gz;
                int row = gz * width;
                for (int gx = 0; gx < width; gx++) {
                    if (!visited[row + gx]) {
                        int wx = bMinX + gx;
                        long k = packXZ(wx, wz);
                        if (!wallSolidXZ.contains(k)) {
                            interiorOut.add(k);
                        }
                    }
                }
            }
        }

        int reachableSlots = 0;
        for (MutableSlot s : slots) {
            int sx = (int) Math.round(s.cx) - bMinX;
            int sz = (int) Math.round(s.cz) - bMinZ;
            if (sx >= 0 && sx < width && sz >= 0 && sz < height && visited[sz * width + sx]) {
                reachableSlots++;
            }
        }
        return new SealCheckResult(reachableSlots == 0, visitedCount, reachableSlots, 0, 0);
    }

    private static Set<Long> buildSlotBlockSetWithEntranceAprons(List<PlannedSlot> slots, int pad) {
        Set<Long> set = new HashSet<>();
        for (PlannedSlot s : slots) {
            for (int x = s.maxPadMinX() - pad; x <= s.maxPadMaxX() + pad; x++) {
                for (int z = s.maxPadMinZ() - pad; z <= s.maxPadMaxZ() + pad; z++) {
                    set.add(packXZ(x, z));
                }
            }
        }
        // Carve straight entrance apron strictly outside the slot pad up to slot.entryX/Z
        for (PlannedSlot s : slots) {
            int cx = Math.max(s.maxPadMinX(), Math.min(s.maxPadMaxX(), s.entryX()));
            int cz = Math.max(s.maxPadMinZ(), Math.min(s.maxPadMaxZ(), s.entryZ()));
            int x0 = Math.min(cx, s.entryX());
            int x1 = Math.max(cx, s.entryX());
            int z0 = Math.min(cz, s.entryZ());
            int z1 = Math.max(cz, s.entryZ());
            boolean horiz = Math.abs(s.entryX() - cx) > Math.abs(s.entryZ() - cz);
            for (int x = x0 - (horiz ? 0 : 3); x <= x1 + (horiz ? 0 : 3); x++) {
                for (int z = z0 - (horiz ? 3 : 0); z <= z1 + (horiz ? 3 : 0); z++) {
                    if (x < s.maxPadMinX() || x > s.maxPadMaxX() || z < s.maxPadMinZ() || z > s.maxPadMaxZ()) {
                        set.remove(packXZ(x, z));
                    }
                }
            }
        }
        return set;
    }

    private static List<int[]> astar2D(
            int sx, int sz, int tx, int tz,
            int minX, int minZ, int maxX, int maxZ,
            Set<Long> blockedSlots, Set<Long> physicalSlotMask, Set<Long> wallSolid, Set<Long> existingRoad
    ) {
        record Node(int x, int z, double g, double f) {}
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<Long, Long> parent = new HashMap<>();
        Map<Long, Double> gScore = new HashMap<>();

        long startKey = packXZ(sx, sz);
        gScore.put(startKey, 0.0);
        open.add(new Node(sx, sz, 0.0, Math.hypot(tx - sx, tz - sz)));

        int[][] dirs = {{1, 0, 10}, {-1, 0, 10}, {0, 1, 10}, {0, -1, 10}, {1, 1, 14}, {1, -1, 14}, {-1, 1, 14}, {-1, -1, 14}};
        int expansions = 0;
        long bestFallbackKey = startKey;
        double bestFallbackDist = Double.MAX_VALUE;

        while (!open.isEmpty() && expansions < 65000) {
            Node cur = open.poll();
            expansions++;
            long curKey = packXZ(cur.x(), cur.z());
            double hCur = Math.hypot(tx - cur.x(), tz - cur.z());
            if (hCur < bestFallbackDist) {
                bestFallbackDist = hCur;
                bestFallbackKey = curKey;
            }
            if (cur.x() == tx && cur.z() == tz) {
                return reconstruct(parent, curKey);
            }
            if (cur.g() > gScore.getOrDefault(curKey, Double.MAX_VALUE)) continue;

            for (int[] d : dirs) {
                int nx = cur.x() + d[0];
                int nz = cur.z() + d[1];
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                long nk = packXZ(nx, nz);
                if (physicalSlotMask.contains(nk)) continue;
                boolean nearGoal = Math.hypot(nx - tx, nz - tz) <= 2.0;
                boolean nearStart = Math.hypot(nx - sx, nz - sz) <= 2.0;
                if (!nearGoal && !nearStart && blockedSlots.contains(nk)) continue;
                if (!nearGoal && wallSolid.contains(nk)) continue;

                double baseCost = d[2] * 0.1;
                double stepCost = existingRoad.contains(nk) ? baseCost * 0.35 : baseCost;
                double ng = cur.g() + stepCost;
                if (ng < gScore.getOrDefault(nk, Double.MAX_VALUE)) {
                    gScore.put(nk, ng);
                    parent.put(nk, curKey);
                    open.add(new Node(nx, nz, ng, ng + Math.hypot(tx - nx, tz - nz)));
                }
            }
        }
        return reconstruct(parent, bestFallbackKey);
    }

    private static List<int[]> reconstruct(Map<Long, Long> parent, long endKey) {
        List<int[]> out = new ArrayList<>();
        Long cur = endKey;
        while (cur != null) {
            out.add(new int[]{unpackX(cur), unpackZ(cur)});
            cur = parent.get(cur);
        }
        Collections.reverse(out);
        return out;
    }

    private record InternalRibbonRun(List<int[]> xz, int[] y, boolean[] isStep, int halfW, boolean isMain) {}

    private static InternalRibbonRun smoothAndProfileInternalRoad(
            List<int[]> rawPath, int startY, int endY, int halfW, boolean isMain,
            int minRoadY, int maxRise, TerrainMode mode, int baseY, BuildingConfig cfg, TerrainGrid grid
    ) {
        if (rawPath == null || rawPath.isEmpty()) return null;
        List<RoadNetworkPlanner.Vec2d> v2 = new ArrayList<>(rawPath.size());
        // Downsample 1-block A* grid steps (~6 blocks) before Chaikin smoothing so jagged Manhattan steps turn into smooth curves
        for (int i = 0; i < rawPath.size(); i++) {
            if (i == 0 || i == rawPath.size() - 1 || i % 6 == 0) {
                v2.add(new RoadNetworkPlanner.Vec2d(rawPath.get(i)[0], rawPath.get(i)[1]));
            }
        }
        List<RoadNetworkPlanner.Vec2d> smoothed = v2.size() <= 2 ? v2 : RoadNetworkPlanner.smoothCenterline(v2, 8.0);
        List<int[]> dense = RoadNetworkPlanner.densifyCenterline(smoothed);
        int n = dense.size();
        if (n < 2) return null;

        int[] rawY = new int[n];
        for (int i = 0; i < n; i++) {
            if (mode == TerrainMode.SEA) {
                rawY[i] = Math.max(minRoadY, baseY - 1);
            } else {
                int sy = grid.sample(dense.get(i)[0], dense.get(i)[1]).surfaceY() - 1;
                rawY[i] = Math.max(minRoadY, Math.max(baseY - 4, Math.min(baseY + 4, sy)));
            }
        }
        rawY[0] = Math.max(minRoadY, startY);
        rawY[n - 1] = Math.max(minRoadY, endY);
        int[] y = RoadNetworkPlanner.enforceMaxSlope2Per10(dense, rawY, Set.of(0, n - 1), minRoadY, maxRise);
        boolean[] isStep = new boolean[n];
        for (int i = 0; i < n; i++) {
            isStep[i] = (i > 0 && y[i] > y[i - 1]) || (i + 1 < n && y[i] > y[i + 1]);
        }
        return new InternalRibbonRun(dense, y, isStep, halfW, isMain);
    }

    private static void emitInternalRoadsRibbon(
            List<InternalRibbonRun> runs,
            Set<Long> mainSet, List<int[]> mainCells,
            Set<Long> spurSet, List<int[]> spurCells,
            Map<Long, String> map, int baseY, TerrainMode mode,
            BuildingConfig cfg, TerrainGrid grid, Set<Long> blockedSlots
    ) {
        if (runs == null || runs.isEmpty()) return;
        Map<Long, double[]> ribbon = new LinkedHashMap<>(); // xz -> [bestScore, runIdx, ptIdx, isMain]
        for (int rIdx = 0; rIdx < runs.size(); rIdx++) {
            InternalRibbonRun run = runs.get(rIdx);
            List<int[]> pts = run.xz();
            int halfW = run.halfW();
            double maxD = halfW + 0.42;
            int searchR = halfW + 2;
            int n = pts.size();
            for (int i = 0; i < n; i++) {
                int x0 = pts.get(i)[0], z0 = pts.get(i)[1];
                int x1 = pts.get(Math.min(n - 1, i + 1))[0], z1 = pts.get(Math.min(n - 1, i + 1))[1];
                double sdx = x1 - x0, sdz = z1 - z0;
                double slen2 = sdx * sdx + sdz * sdz;
                for (int wz = Math.min(z0, z1) - searchR; wz <= Math.max(z0, z1) + searchR; wz++) {
                    for (int wx = Math.min(x0, x1) - searchR; wx <= Math.max(x0, x1) + searchR; wx++) {
                        long k = packXZ(wx, wz);
                        if (blockedSlots.contains(k)) continue;
                        double rx = wx - x0, rz = wz - z0;
                        double px = x0, pz = z0;
                        if (slen2 > 1e-6) {
                            double t = Math.max(0.0, Math.min(1.0, (rx * sdx + rz * sdz) / slen2));
                            px += sdx * t;
                            pz += sdz * t;
                        }
                        double d = Math.hypot(wx - px, wz - pz);
                        if (d <= maxD) {
                            // Favor trunk main artery slightly over spurs at intersections so main trunk elevation wins cleanly
                            double score = d - (run.isMain() ? 0.2 : 0.0);
                            double[] prev = ribbon.get(k);
                            if (prev == null || score < prev[0]) {
                                ribbon.put(k, new double[]{score, rIdx, i, d});
                            }
                        }
                    }
                }
            }
        }

        int clearH = Math.max(5, cfg.roads().roadClearanceHeight());
        for (Map.Entry<Long, double[]> e : ribbon.entrySet()) {
            long k = e.getKey();
            int rx = unpackX(k);
            int rz = unpackZ(k);
            InternalRibbonRun run = runs.get((int) e.getValue()[1]);
            int idx = (int) e.getValue()[2];
            double dist = e.getValue()[3];

            if (run.isMain()) {
                if (mainSet.add(k)) mainCells.add(new int[]{rx, rz});
            } else {
                if (spurSet.add(k)) spurCells.add(new int[]{rx, rz});
            }

            int ry = run.y()[idx];
            boolean isEdge = dist >= (run.halfW() - 0.52);
            boolean isStep = run.isStep()[idx];

            if (isStep) {
                putBlock(map, rx, ry - 1, rz, isEdge ? "ae2:sky_stone_brick" : "minecraft:stone_bricks", cfg);
                putBlock(map, rx, ry, rz, "minecraft:deepslate_tile_slab[type=bottom]", cfg);
            } else {
                putBlock(map, rx, ry, rz, isEdge ? "ae2:sky_stone_brick" : "minecraft:polished_deepslate", cfg);
            }
            for (int cy = 1; cy <= clearH; cy++) {
                putBlock(map, rx, ry + cy, rz, "minecraft:air", cfg);
            }
            if (mode == TerrainMode.SEA) {
                putBlock(map, rx, ry - 1, rz, "factory_blocks:large_plating", cfg);
            } else {
                TerrainGrid.ColumnSample col = grid.sample(rx, rz);
                int ground = Math.max(cfg.minWritableY(), col.surfaceY() - 1);
                for (int py = ground; py < ry; py++) {
                    putBlock(map, rx, py, rz, py == ry - 1 ? "ae2:sky_stone_brick" : "minecraft:stone_bricks", cfg);
                }
            }
        }
    }

    private static int[] findNearestCell3D(int x, int z, List<int[]> cells) {
        int[] best = null;
        double bestD = Double.MAX_VALUE;
        for (int[] c : cells) {
            double d = Math.hypot(c[0] - x, c[2] - z);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best;
    }

    private static void applyStep8PadsAndFoundations(
            TerrainMode mode,
            List<PlannedSlot> slots, List<PlannedGate> gates, List<PlannedBastion> bastions,
            Set<Long> dockedWallXZ,
            Map<Long, String> map, BuildingConfig cfg, TerrainGrid grid
    ) {
        // 1. Clear above ground & build solid foundations (+ mountain retaining walls) for ALL 15 HQ slots
        for (PlannedSlot s : slots) {
            int padMinX = s.maxPadMinX() - 1;
            int padMaxX = s.maxPadMaxX() + 1;
            int padMinZ = s.maxPadMinZ() - 1;
            int padMaxZ = s.maxPadMaxZ() + 1;
            int floorY = Math.max(cfg.minWritableY(), s.baseY() - 1);
            stampPadFoundationRect(mode, padMinX, padMinZ, padMaxX, padMaxZ, floorY, dockedWallXZ, map, cfg, grid);
        }

        // 2. Clear & ground ALL 4 HQ gates (27x17 or 17x27) + outbound approach aprons (±9..±14) so zero gaps to roads/harbors
        for (PlannedGate g : gates) {
            boolean ns = "north".equals(g.direction()) || "south".equals(g.direction());
            int hx = ns ? 13 : 8;
            int hz = ns ? 8 : 13;
            int floorY = Math.max(cfg.minWritableY(), g.baseY() - 1);
            stampPadFoundationRect(mode, g.centerX() - hx, g.centerZ() - hz, g.centerX() + hx, g.centerZ() + hz, floorY, dockedWallXZ, map, cfg, grid);

            int ux = "east".equals(g.direction()) ? 1 : ("west".equals(g.direction()) ? -1 : 0);
            int uz = "south".equals(g.direction()) ? 1 : ("north".equals(g.direction()) ? -1 : 0);
            for (int step = 9; step <= 14; step++) {
                for (int lat = -4; lat <= 4; lat++) {
                    int ax = g.centerX() + ux * step + (uz != 0 ? lat : 0);
                    int az = g.centerZ() + uz * step + (ux != 0 ? lat : 0);
                    boolean isCurb = Math.abs(lat) == 4;
                    TerrainGrid.ColumnSample col = grid.sample(ax, az);
                    if (mode == TerrainMode.SEA) {
                        putBlock(map, ax, floorY, az, isCurb ? "create:industrial_iron_block" : "factory_blocks:large_plating", cfg);
                        putBlock(map, ax, floorY - 1, az, "create:metal_girder", cfg);
                        if (isCurb && (step == 10 || step == 14)) {
                            int seabed = Math.max(cfg.minWritableY(), col.floorY());
                            for (int py = seabed; py < floorY - 1; py++) {
                                putBlock(map, ax, py, az, "create:industrial_iron_block", cfg);
                            }
                        }
                    } else {
                        putBlock(map, ax, floorY, az, isCurb ? "create:cut_deepslate_bricks" : "minecraft:cobblestone", cfg);
                        int fillBottom = Math.max(cfg.minWritableY(), Math.min(col.surfaceY() - 2, floorY - 3));
                        for (int py = fillBottom; py < floorY; py++) {
                            putBlock(map, ax, py, az, "minecraft:stone_bricks", cfg);
                        }
                    }
                    for (int ry = 1; ry <= 7; ry++) {
                        putBlock(map, ax, floorY + ry, az, "minecraft:air", cfg);
                    }
                }
            }
        }

        // 3. Clear & ground ALL corner bastions (21x21 octagonal r=10, chamfer=14) so zero bastion corners float
        for (PlannedBastion b : bastions) {
            int floorY = Math.max(cfg.minWritableY(), b.baseY() - 1);
            for (int x = b.centerX() - 10; x <= b.centerX() + 10; x++) {
                for (int z = b.centerZ() - 10; z <= b.centerZ() + 10; z++) {
                    int adx = Math.abs(x - b.centerX());
                    int adz = Math.abs(z - b.centerZ());
                    if (adx + adz > 14) continue;
                    boolean border = adx == 10 || adz == 10 || adx + adz == 14;
                    stampFoundationColumn(mode, x, z, floorY, border, !dockedWallXZ.contains(packXZ(x, z)), map, cfg, grid);
                }
            }
        }
    }

    private static void applyStep8InteriorGrading(
            TerrainMode mode, int baseY,
            List<PlannedSlot> slots,
            Set<Long> wallSolidXZ, Set<Long> interiorXZ, Set<Long> mainArtery, Set<Long> spurs,
            Map<Long, String> map, BuildingConfig cfg, TerrainGrid grid
    ) {

        // 4. Exact interior terrain grading (strictly inside perimeter flood-fill interiorXZ)
        int pillarStep = cfg.seaPillarSpacing();

        for (Long k : interiorXZ) {
            int x = unpackX(k);
            int z = unpackZ(k);
            if (wallSolidXZ.contains(k) || mainArtery.contains(k) || spurs.contains(k)) continue;
            if (isInsideAnySlot(x, z, slots)) continue;

            if (mode == TerrainMode.SEA) {
                int deckY = baseY - 1;
                boolean girder = (Math.floorMod(x, 6) == 0 || Math.floorMod(z, 6) == 0);
                putBlock(map, x, deckY, z, girder ? "create:industrial_iron_block" : "factory_blocks:large_plating", cfg);
                if (Math.floorMod(x, pillarStep) == 0 && Math.floorMod(z, pillarStep) == 0) {
                    int seabed = Math.max(cfg.minWritableY(), grid.sample(x, z).floorY());
                    for (int py = seabed; py < deckY; py++) {
                        putBlock(map, x, py, z, "create:industrial_iron_block", cfg);
                    }
                }
            } else {
                // Preserve gentle micro-contours; fill abrupt depressions (>= fillDepressionThreshold) & shallow water
                TerrainGrid.ColumnSample col = grid.sample(x, z);
                int actualY = col.surfaceY();
                int sum = actualY
                        + grid.sample(x + 4, z).surfaceY()
                        + grid.sample(x - 4, z).surfaceY()
                        + grid.sample(x, z + 4).surfaceY()
                        + grid.sample(x, z - 4).surfaceY();
                int smoothY = Math.max(cfg.minWritableY() + 2, Math.min(baseY + 4, sum / 5));
                if (col.isWater() || smoothY - actualY >= cfg.perimeterWall().fillDepressionThreshold()) {
                    int fromY = Math.max(cfg.minWritableY(), col.isWater() ? col.floorY() : actualY);
                    for (int fy = fromY; fy < smoothY; fy++) {
                        putBlock(map, x, fy, z, fy == smoothY - 1 ? "minecraft:grass_block" : "minecraft:dirt", cfg);
                    }
                }
            }
        }
    }

    private static boolean isInsideAnySlot(int x, int z, List<PlannedSlot> slots) {
        for (PlannedSlot s : slots) {
            if (x >= s.maxPadMinX() - 1 && x <= s.maxPadMaxX() + 1 && z >= s.maxPadMinZ() - 1 && z <= s.maxPadMaxZ() + 1) {
                return true;
            }
        }
        return false;
    }

    private static void stampPadFoundationRect(
            TerrainMode mode, int minX, int minZ, int maxX, int maxZ, int floorY,
            Set<Long> dockedWallXZ, Map<Long, String> map, BuildingConfig cfg, TerrainGrid grid
    ) {
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                boolean border = x == minX || x == maxX || z == minZ || z == maxZ;
                boolean clearAbove = !dockedWallXZ.contains(packXZ(x, z));
                stampFoundationColumn(mode, x, z, floorY, border, clearAbove, map, cfg, grid);
            }
        }
    }

    private static void stampFoundationColumn(
            TerrainMode mode, int x, int z, int floorY, boolean border, boolean clearAbove,
            Map<Long, String> map, BuildingConfig cfg, TerrainGrid grid
    ) {
        if (clearAbove) {
            putBlock(map, x, floorY, z, border ? "create:industrial_iron_block" : "ae2:sky_stone_brick", cfg);
        }
        TerrainGrid.ColumnSample col = grid.sample(x, z);
        if (mode == TerrainMode.SEA) {
            putBlock(map, x, floorY - 1, z, "factory_blocks:large_plating", cfg);
            if (border && (Math.floorMod(x, 6) == 0 || Math.floorMod(z, 6) == 0)) {
                int seabed = Math.max(cfg.minWritableY(), col.floorY());
                for (int py = seabed; py < floorY - 1; py++) {
                    putBlock(map, x, py, z, "create:industrial_iron_block", cfg);
                }
            }
            if (clearAbove) {
                for (int y = Math.max(cfg.minCutY(), floorY + 1); y <= floorY + 8; y++) {
                    putBlock(map, x, y, z, "minecraft:air", cfg);
                }
            }
        } else {
            int groundRef = col.isWater() ? col.floorY() : (col.surfaceY() - 2);
            int fillBottom = Math.max(cfg.minWritableY(), Math.min(groundRef, floorY - 3));
            for (int y = fillBottom; y < floorY; y++) {
                putBlock(map, x, y, z, border && (floorY - groundRef >= 2) ? "create:cut_deepslate_bricks" : "minecraft:stone_bricks", cfg);
            }
            if (clearAbove) {
                for (int y = Math.max(cfg.minCutY(), floorY + 1); y <= Math.max(col.surfaceY() + 3, floorY + 10); y++) {
                    putBlock(map, x, y, z, "minecraft:air", cfg);
                }
            }
        }
    }

    private static int[] computeEntryPoint(int cx, int cz, int halfX, int halfZ, String roadFace, int rotationDeg, int offset) {
        int baseDir = switch (roadFace == null ? "south" : roadFace.toLowerCase()) {
            case "north" -> 0;
            case "east" -> 1;
            case "west" -> 3;
            default -> 2;
        };
        int steps = Math.floorMod(Math.round(rotationDeg / 90.0f), 4);
        int rotatedDir = (baseDir + steps) & 3;
        return switch (rotatedDir) {
            case 0 -> new int[]{cx, cz - halfZ - offset};
            case 1 -> new int[]{cx + halfX + offset, cz};
            case 3 -> new int[]{cx - halfX - offset, cz};
            default -> new int[]{cx, cz + halfZ + offset};
        };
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

    // 22-bit signed X/Z + 12-bit Y (valid for +-2M blocks and Y in [-2048..2047])
    private static long pack3D(int x, int y, int z) {
        long lx = ((long) x + 2_097_152L) & 0x3FFFFFL;
        long lz = ((long) z + 2_097_152L) & 0x3FFFFFL;
        long ly = ((long) y + 2048L) & 0xFFFL;
        return (lx << 34) | (lz << 12) | ly;
    }

    private static int unpack3DX(long k) {
        return (int) ((k >>> 34) & 0x3FFFFFL) - 2_097_152;
    }

    private static int unpack3DZ(long k) {
        return (int) ((k >>> 12) & 0x3FFFFFL) - 2_097_152;
    }

    private static int unpack3DY(long k) {
        return (int) (k & 0xFFFL) - 2048;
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
