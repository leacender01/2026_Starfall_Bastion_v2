package com.starfall.bastion.construction;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.state.SiteAnchor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java 180m dynamic frontline corridor & outdoor height-lock evaluator (Scheme A: strict friendly-connected network).
 */
public final class FrontlineCorridorLogic {
    public record BoxXZ(int minX, int minZ, int maxX, int maxZ) {
        public boolean contains(double x, double z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
    }

    public record CorridorEvaluation(
            boolean hasAnchors,
            boolean insideCorridor,
            boolean insideFriendlyBaseBounds,
            double distanceToNearestAnchor,
            double nearestAnchorX,
            double nearestAnchorZ,
            int corridorHalfWidth
    ) {}

    public record HeightCheckResult(boolean allowed, int maxAllowedY, String reason) {}

    public record RoadColumn(
            int x,
            int z,
            int deckY,
            int ownerIdx,
            double perpDist,
            boolean isEdge,
            boolean nearEnds
    ) {}

    private FrontlineCorridorLogic() {}

    public static CorridorEvaluation evaluate(
            StructureRegistry reg,
            SiteAnchor fallbackHq,
            double x,
            double z,
            ConstructionConfig cfg
    ) {
        int halfWidth = cfg != null ? cfg.corridorHalfWidth() : 180;
        int chainTol = cfg != null ? cfg.corridorRoadChainTolerance() : 32;
        if (reg == null) {
            if (fallbackHq == null) {
                return new CorridorEvaluation(false, false, false, Double.MAX_VALUE, x, z, halfWidth);
            }
            double d = Math.hypot(x - (fallbackHq.x() + 0.5), z - (fallbackHq.z() + 0.5));
            return new CorridorEvaluation(true, d <= halfWidth, d <= 28.0, d, fallbackHq.x() + 0.5, fallbackHq.z() + 0.5, halfWidth);
        }

        List<BoxXZ> baseBoxes = new ArrayList<>();
        List<BoxXZ> friendlyBoxes = new ArrayList<>();
        List<String> friendlyBoxGroups = new ArrayList<>();
        List<BoxXZ> hostileBoxes = new ArrayList<>();
        List<List<int[]>> friendlyPolylines = new ArrayList<>();
        Map<String, List<StructureRegistry.StructureEntry>> roadRoutes = new LinkedHashMap<>();
        Map<String, List<StructureRegistry.StructureEntry>> allRoadRoutes = new LinkedHashMap<>();

        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs != null) {
            BoxXZ hqBox = new BoxXZ(hqs.minX(), hqs.minZ(), hqs.maxX(), hqs.maxZ());
            baseBoxes.add(hqBox);
            friendlyBoxes.add(hqBox);
            friendlyBoxGroups.add("HQ");
        } else if (fallbackHq != null) {
            BoxXZ hqBox = new BoxXZ(fallbackHq.x() - 26, fallbackHq.z() - 26, fallbackHq.x() + 26, fallbackHq.z() + 26);
            baseBoxes.add(hqBox);
            friendlyBoxes.add(hqBox);
            friendlyBoxGroups.add("HQ");
        }

        for (StructureRegistry.StructureEntry e : reg.all()) {
            switch (e.kind()) {
                case HQ_SLOT, HQ_GATE, HQ_BASTION, HQ_PERIMETER, SEA_HARBOR -> {
                    BoxXZ b = new BoxXZ(e.minX(), e.minZ(), e.maxX(), e.maxZ());
                    baseBoxes.add(b);
                    friendlyBoxes.add(b);
                    friendlyBoxGroups.add("HQ");
                }
                case OUTPOST_FRIENDLY -> {
                    if (e.materialized() || e.buildState() == StructureRegistry.BuildState.COMPLETED) {
                        BoxXZ b = new BoxXZ(e.minX(), e.minZ(), e.maxX(), e.maxZ());
                        baseBoxes.add(b);
                        friendlyBoxes.add(b);
                        friendlyBoxGroups.add(e.id());
                    }
                }
                case OUTPOST_ENEMY, CITADEL_SHELL -> hostileBoxes.add(new BoxXZ(e.minX(), e.minZ(), e.maxX(), e.maxZ()));
                case MINE_SPUR_ROAD -> {
                    if (e.materialized() || e.buildState() == StructureRegistry.BuildState.COMPLETED) {
                        if (e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
                            friendlyPolylines.add(e.roadCenterline());
                        } else {
                            friendlyBoxes.add(new BoxXZ(e.minX(), e.minZ(), e.maxX(), e.maxZ()));
                            friendlyBoxGroups.add(e.id());
                        }
                    }
                }
                case ROAD_SEGMENT -> {
                    if (e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
                        String prefix = stripSegSuffix(e.id());
                        allRoadRoutes.computeIfAbsent(prefix, k -> new ArrayList<>()).add(e);
                        if (e.materialized() || e.buildState() == StructureRegistry.BuildState.COMPLETED) {
                            roadRoutes.computeIfAbsent(prefix, k -> new ArrayList<>()).add(e);
                        }
                    }
                }
                default -> {}
            }
        }

        if (friendlyBoxes.isEmpty() && friendlyPolylines.isEmpty()) {
            return new CorridorEvaluation(false, false, false, Double.MAX_VALUE, x, z, halfWidth);
        }

        // Identify materialized contiguous route runs whose endpoints connect distinct friendly anchors
        // and whose full planned route never touches hostile bases.
        double hostileGuard = Math.max(48.0, chainTol + 16.0);
        double friendlyLinkTol = Math.max(48.0, chainTol + 24.0);
        Set<String> hostileRoutePrefixes = new HashSet<>();
        for (Map.Entry<String, List<StructureRegistry.StructureEntry>> re : allRoadRoutes.entrySet()) {
            for (StructureRegistry.StructureEntry seg : re.getValue()) {
                List<int[]> pts = seg.roadCenterline();
                if (pts.isEmpty()) continue;
                int[] sf = pts.get(0);
                int[] sl = pts.get(pts.size() - 1);
                if (isNearAnyBox(sf[0], sf[2], hostileBoxes, hostileGuard)
                        || isNearAnyBox(sl[0], sl[2], hostileBoxes, hostileGuard)) {
                    hostileRoutePrefixes.add(re.getKey());
                    break;
                }
            }
        }

        Map<String, List<int[]>> candidateRoutes = new LinkedHashMap<>();
        for (Map.Entry<String, List<StructureRegistry.StructureEntry>> re : roadRoutes.entrySet()) {
            if (hostileRoutePrefixes.contains(re.getKey())) continue;
            List<StructureRegistry.StructureEntry> segs = new ArrayList<>(re.getValue());
            segs.sort(Comparator.comparingInt(s -> extractSegIndex(s.id())));
            // Split into contiguous consecutive runs so unmaterialized middle gaps are never bridged across a chord
            int runIdx = 0;
            List<int[]> currentRun = new ArrayList<>();
            int prevSegNum = Integer.MIN_VALUE;
            int[] prevEndPt = null;
            for (StructureRegistry.StructureEntry s : segs) {
                List<int[]> cl = s.roadCenterline();
                if (cl.isEmpty()) continue;
                int curSegNum = extractSegIndex(s.id());
                int[] curStartPt = cl.get(0);
                boolean contiguous = prevEndPt != null
                        && curSegNum == prevSegNum + 1
                        && Math.hypot(curStartPt[0] - prevEndPt[0], curStartPt[2] - prevEndPt[2]) <= Math.max(24.0, chainTol);
                if (!currentRun.isEmpty() && !contiguous) {
                    candidateRoutes.put(re.getKey() + "#" + (runIdx++), currentRun);
                    currentRun = new ArrayList<>();
                }
                currentRun.addAll(cl);
                prevSegNum = curSegNum;
                prevEndPt = cl.get(cl.size() - 1);
            }
            if (!currentRun.isEmpty()) {
                candidateRoutes.put(re.getKey() + "#" + runIdx, currentRun);
            }
        }

        // Iterative fixed-point: include contiguous runs connecting TWO DISTINCT friendly anchors (or bridging via existing friendly route)
        Set<String> acceptedRoutes = new HashSet<>();
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            for (Map.Entry<String, List<int[]>> ce : candidateRoutes.entrySet()) {
                if (acceptedRoutes.contains(ce.getKey())) continue;
                List<int[]> pts = ce.getValue();
                int[] first = pts.get(0);
                int[] last = pts.get(pts.size() - 1);
                int firstBox = findNearestBoxIndex(first[0], first[2], friendlyBoxes, friendlyLinkTol);
                int lastBox = findNearestBoxIndex(last[0], last[2], friendlyBoxes, friendlyLinkTol);
                String firstGroup = firstBox >= 0 ? friendlyBoxGroups.get(firstBox) : null;
                String lastGroup = lastBox >= 0 ? friendlyBoxGroups.get(lastBox) : null;
                int firstPolyIdx = findNearestPolylineIndex(first[0], first[2], friendlyPolylines, friendlyLinkTol);
                int lastPolyIdx = findNearestPolylineIndex(last[0], last[2], friendlyPolylines, friendlyLinkTol);
                boolean firstLinked = (firstBox >= 0) || (firstPolyIdx >= 0);
                boolean lastLinked = (lastBox >= 0) || (lastPolyIdx >= 0);
                if (!firstLinked || !lastLinked) continue;
                // Reject single-anchor 48m stubs whose both ends only lie near the same anchor group (e.g. HQ compound sub-boxes) or same polyline
                if (firstGroup != null && firstGroup.equals(lastGroup)) {
                    continue;
                }
                if (firstGroup == null && lastGroup == null && firstPolyIdx >= 0 && firstPolyIdx == lastPolyIdx) {
                    continue;
                }
                acceptedRoutes.add(ce.getKey());
                friendlyPolylines.add(pts);
                progressed = true;
            }
        }

        boolean insideBase = false;
        for (BoxXZ b : baseBoxes) {
            if (b.contains(x, z)) {
                insideBase = true;
                break;
            }
        }

        double bestDist = Double.MAX_VALUE;
        double bestX = x;
        double bestZ = z;

        for (BoxXZ b : friendlyBoxes) {
            double cx = clamp(x, b.minX(), b.maxX());
            double cz = clamp(z, b.minZ(), b.maxZ());
            double d = Math.hypot(x - cx, z - cz);
            if (d < bestDist) {
                bestDist = d;
                bestX = cx;
                bestZ = cz;
            }
        }

        for (List<int[]> poly : friendlyPolylines) {
            if (poly.size() == 1) {
                int[] p = poly.get(0);
                double d = Math.hypot(x - (p[0] + 0.5), z - (p[2] + 0.5));
                if (d < bestDist) {
                    bestDist = d;
                    bestX = p[0] + 0.5;
                    bestZ = p[2] + 0.5;
                }
                continue;
            }
            for (int i = 0; i < poly.size() - 1; i++) {
                int[] a = poly.get(i);
                int[] b = poly.get(i + 1);
                double[] closest = closestPointOnSegmentXZ(x, z, a[0] + 0.5, a[2] + 0.5, b[0] + 0.5, b[2] + 0.5);
                double d = Math.hypot(x - closest[0], z - closest[1]);
                if (d < bestDist) {
                    bestDist = d;
                    bestX = closest[0];
                    bestZ = closest[1];
                }
            }
        }

        return new CorridorEvaluation(
                true,
                bestDist <= halfWidth,
                insideBase,
                bestDist,
                bestX,
                bestZ,
                halfWidth
        );
    }

    public static HeightCheckResult checkOutdoorHeight(
            boolean insideFriendlyBaseBounds,
            int placeY,
            int localSurfaceY,
            boolean isFortFrame,
            ConstructionConfig cfg
    ) {
        if (insideFriendlyBaseBounds) {
            return new HeightCheckResult(true, Integer.MAX_VALUE, "ok_base");
        }
        int normLift = cfg != null ? cfg.outdoorNormalMaxLiftAboveSurface() : 4;
        int fortLift = cfg != null ? cfg.outdoorFortFrameMaxLiftAboveSurface() : 8;
        int maxLift = isFortFrame ? fortLift : normLift;
        int maxAllowedY = localSurfaceY + maxLift;
        if (placeY >= maxAllowedY) {
            return new HeightCheckResult(
                    false,
                    maxAllowedY,
                    "野外高度鎖：當地地表上方達 " + maxLift + " 格禁止架設（最高 Y=" + (maxAllowedY - 1) + "）"
            );
        }
        return new HeightCheckResult(true, maxAllowedY, "ok_outdoor");
    }

    public static boolean isExemptOutsideCorridor(String blockOrItemId, ConstructionConfig cfg) {
        if (blockOrItemId == null || blockOrItemId.isBlank()) return false;
        String norm = blockOrItemId.trim().toLowerCase(Locale.ROOT);
        if (cfg != null) {
            if (cfg.outsideCorridorExemptBlocks().contains(norm)) return true;
        } else {
            if ("starfall_bastion:foxhole_crate".equals(norm) || "starfall_bastion:timed_c4".equals(norm)) return true;
        }
        if (!norm.startsWith("starfall_bastion:")) {
            return false;
        }
        return norm.contains("tactical_beacon")
                || norm.contains("support_beacon")
                || norm.contains("airdrop_beacon")
                || norm.contains("artillery_beacon");
    }

    public static boolean isVehicleExemptNamespace(String entityOrItemId, ConstructionConfig cfg) {
        if (entityOrItemId == null || entityOrItemId.isBlank()) return false;
        String norm = entityOrItemId.trim().toLowerCase(Locale.ROOT);
        int colon = norm.indexOf(':');
        String ns = colon > 0 ? norm.substring(0, colon) : "";
        if (cfg != null) {
            return cfg.outsideCorridorExemptNamespaces().contains(ns);
        }
        return "superbwarfare".equals(ns) || "fcp".equals(ns) || "automobility".equals(ns);
    }

    public static double[] closestPointOnSegmentXZ(double px, double pz, double ax, double az, double bx, double bz) {
        double vx = bx - ax;
        double vz = bz - az;
        double lenSq = vx * vx + vz * vz;
        if (lenSq <= 1e-9) return new double[]{ax, az};
        double t = ((px - ax) * vx + (pz - az) * vz) / lenSq;
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        return new double[]{ax + t * vx, az + t * vz};
    }

    /**
     * Resolves every unique (x, z) road column once using continuous segment projection onto A->B
     * so sloped/diagonal roads never overwrite earlier deck blocks with adjacent step sub-base/air.
     */
    public static List<RoadColumn> computeRoadColumns(
            List<int[]> centerline,
            int halfW,
            int ax,
            int az,
            int bx,
            int bz
    ) {
        if (centerline == null || centerline.isEmpty()) {
            return List.of();
        }
        int hw = Math.max(1, halfW);
        double innerThreshold = Math.max(0.45, hw - 0.35);
        double segDx = bx - ax;
        double segDz = bz - az;
        double segLenSq = segDx * segDx + segDz * segDz;
        int n = centerline.size();

        Map<Long, int[]> uniqueCols = new LinkedHashMap<>(n * (hw * 2 + 1) * 2);
        for (int[] pt : centerline) {
            int cx = pt[0];
            int cz = pt[2];
            for (int dx = -hw; dx <= hw; dx++) {
                for (int dz = -hw; dz <= hw; dz++) {
                    int wx = cx + dx;
                    int wz = cz + dz;
                    long key = (((long) wx) << 32) ^ (wz & 0xFFFFFFFFL);
                    uniqueCols.putIfAbsent(key, new int[]{wx, wz});
                }
            }
        }

        List<RoadColumn> cols = new ArrayList<>(uniqueCols.size());
        for (int[] xz : uniqueCols.values()) {
            int wx = xz[0];
            int wz = xz[1];
            double t = segLenSq <= 1e-9
                    ? 0.0
                    : clamp(((wx - ax) * segDx + (wz - az) * segDz) / segLenSq, 0.0, 1.0);
            int ownerIdx = Math.max(0, Math.min(n - 1, (int) Math.round(t * (n - 1))));
            int deckY = centerline.get(ownerIdx)[1];
            double[] cp = closestPointOnSegmentXZ(wx, wz, ax, az, bx, bz);
            double perpDist = Math.hypot(wx - cp[0], wz - cp[1]);
            boolean isEdge = perpDist >= innerThreshold;
            boolean nearEnds = (ownerIdx <= 1 || ownerIdx >= n - 2);
            cols.add(new RoadColumn(wx, wz, deckY, ownerIdx, perpDist, isEdge, nearEnds));
        }
        return cols;
    }

    /**
     * Resolves the authoritative road deck Y at (x, z) matching computeRoadColumns owner indexing.
     */
    public static int resolveRoadColumnDeckY(List<int[]> centerline, int x, int z) {
        if (centerline == null || centerline.isEmpty()) {
            return 0;
        }
        int n = centerline.size();
        if (n == 1) {
            return centerline.get(0)[1];
        }
        int[] first = centerline.get(0);
        int[] last = centerline.get(n - 1);
        double segDx = last[0] - first[0];
        double segDz = last[2] - first[2];
        double segLenSq = segDx * segDx + segDz * segDz;
        double t = segLenSq <= 1e-9
                ? 0.0
                : clamp(((x - first[0]) * segDx + (z - first[2]) * segDz) / segLenSq, 0.0, 1.0);
        int ownerIdx = Math.max(0, Math.min(n - 1, (int) Math.round(t * (n - 1))));
        return centerline.get(ownerIdx)[1];
    }

    private static boolean isNearAnyBox(double x, double z, List<BoxXZ> boxes, double tol) {
        return findNearestBoxIndex(x, z, boxes, tol) >= 0;
    }

    private static int findNearestBoxIndex(double x, double z, List<BoxXZ> boxes, double tol) {
        int bestIdx = -1;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < boxes.size(); i++) {
            BoxXZ b = boxes.get(i);
            double cx = clamp(x, b.minX(), b.maxX());
            double cz = clamp(z, b.minZ(), b.maxZ());
            double d = Math.hypot(x - cx, z - cz);
            if (d <= tol && d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static int findNearestPolylineIndex(double x, double z, List<List<int[]>> polys, double tol) {
        int bestIdx = -1;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < polys.size(); i++) {
            for (int[] p : polys.get(i)) {
                double d = Math.hypot(x - p[0], z - p[2]);
                if (d <= tol && d < bestDist) {
                    bestDist = d;
                    bestIdx = i;
                }
            }
        }
        return bestIdx;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static String stripSegSuffix(String id) {
        if (id == null) return "";
        int idx = id.lastIndexOf("_seg");
        return idx > 0 ? id.substring(0, idx) : id;
    }

    private static int extractSegIndex(String id) {
        if (id == null) return 0;
        int idx = id.lastIndexOf("_seg");
        if (idx < 0) return 0;
        try {
            return Integer.parseInt(id.substring(idx + 4));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
