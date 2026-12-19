package com.starfall.bastion.logistics;

import com.starfall.bastion.building.StructureRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Pure-Java 2D obstacle-clearance A* planner inside the HQ compound using StructureRegistry bounds.
 * Ensures convoy trucks smoothly navigate around all HQ_SLOT buildings and pass straight through
 * HQ_GATE throat corridors without colliding with walls or bastions.
 */
public final class HqAStarPlanner {
    public record AStarResult(
            boolean found,
            List<double[]> waypoints
    ) {}

    private static final int GRID_STEP = 2; // 2m lattice for fast < 0.2ms pathing

    private HqAStarPlanner() {}

    public static AStarResult planInsideHq(
            StructureRegistry reg,
            double startX,
            double startZ,
            double goalX,
            double goalZ,
            double defaultY
    ) {
        return planInsideHq(reg, startX, startZ, goalX, goalZ, defaultY, defaultY);
    }

    public static AStarResult planInsideHq(
            StructureRegistry reg,
            double startX,
            double startZ,
            double goalX,
            double goalZ,
            double startY,
            double goalY
    ) {
        return planInsideHq(reg, startX, startZ, goalX, goalZ, startY, goalY, Set.of());
    }

    public static long packGridCell(double x, double z) {
        int gx = (int) Math.round(x / GRID_STEP) * GRID_STEP;
        int gz = (int) Math.round(z / GRID_STEP) * GRID_STEP;
        return pack(gx, gz);
    }

    public static AStarResult planInsideHq(
            StructureRegistry reg,
            double startX,
            double startZ,
            double goalX,
            double goalZ,
            double startY,
            double goalY,
            Set<Long> dynamicBlockedCells
    ) {
        return planInsideHq(reg, startX, startZ, goalX, goalZ, startY, goalY, dynamicBlockedCells, Set.of());
    }

    public static AStarResult planInsideHq(
            StructureRegistry reg,
            double startX,
            double startZ,
            double goalX,
            double goalZ,
            double startY,
            double goalY,
            Set<Long> dynamicBlockedCells,
            Set<Long> preferredRoadCells
    ) {
        if (reg == null || reg.getHqState() == null) {
            return new AStarResult(true, List.of(
                    new double[]{startX, startY, startZ},
                    new double[]{goalX, goalY, goalZ}
            ));
        }

        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        int pad = 24;
        int minX = Math.min(hqs.minX(), (int) Math.floor(Math.min(startX, goalX))) - pad;
        int maxX = Math.max(hqs.maxX(), (int) Math.ceil(Math.max(startX, goalX))) + pad;
        int minZ = Math.min(hqs.minZ(), (int) Math.floor(Math.min(startZ, goalZ))) - pad;
        int maxZ = Math.max(hqs.maxZ(), (int) Math.ceil(Math.max(startZ, goalZ))) + pad;
        if ((minX & 1) != 0) minX--;
        if ((minZ & 1) != 0) minZ--;
        double sY = startY > 0.0 ? startY : (hqs.baseY() > 0 ? hqs.baseY() : 65.0);
        double gY = goalY > 0.0 ? goalY : sY;

        List<int[]> blockedBoxes = new ArrayList<>();
        List<int[]> gateOpenings = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                // Keep 2-block outer buffer for 2.5m-wide truck clearance
                blockedBoxes.add(new int[]{e.minX() - 2, e.minZ() - 2, e.maxX() + 2, e.maxZ() + 2});
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_BASTION) {
                blockedBoxes.add(new int[]{e.minX() - 3, e.minZ() - 3, e.maxX() + 3, e.maxZ() + 3});
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_GATE) {
                // Gate opening throat aligned to passable axis (never clip gate side towers)
                int gcx = (e.minX() + e.maxX()) / 2;
                int gcz = (e.minZ() + e.maxZ()) / 2;
                boolean ewWall = (e.maxX() - e.minX()) >= (e.maxZ() - e.minZ());
                if (ewWall) {
                    gateOpenings.add(new int[]{gcx - 4, gcz - 9, gcx + 4, gcz + 9});
                } else {
                    gateOpenings.add(new int[]{gcx - 9, gcz - 4, gcx + 9, gcz + 4});
                }
            }
        }

        int sx = snap(startX, minX);
        int sz = snap(startZ, minZ);
        int gx = snap(goalX, minX);
        int gz = snap(goalZ, minZ);

        // Exempt only immediate 2m radius around start/goal (never carve 12x12 shortcuts through walls)
        Set<Long> exemptCells = new HashSet<>();
        addRadiusExempt(exemptCells, sx, sz, 2);
        addRadiusExempt(exemptCells, gx, gz, 2);

        record Node(int x, int z, double g, double f) {}
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<Long, Double> bestG = new HashMap<>();
        Map<Long, Long> cameFrom = new HashMap<>();

        long startKey = pack(sx, sz);
        long goalKey = pack(gx, gz);
        bestG.put(startKey, 0.0);
        open.add(new Node(sx, sz, 0.0, Math.hypot(gx - sx, gz - sz)));

        int[][] dirs = {
                {GRID_STEP, 0}, {-GRID_STEP, 0}, {0, GRID_STEP}, {0, -GRID_STEP},
                {GRID_STEP, GRID_STEP}, {GRID_STEP, -GRID_STEP}, {-GRID_STEP, GRID_STEP}, {-GRID_STEP, -GRID_STEP}
        };

        int iter = 0;
        boolean found = false;
        while (!open.isEmpty() && iter++ < 36000) {
            Node cur = open.poll();
            long ck = pack(cur.x(), cur.z());
            if (ck == goalKey) {
                found = true;
                break;
            }
            if (cur.g() > bestG.getOrDefault(ck, Double.MAX_VALUE) + 1e-6) continue;

            for (int[] d : dirs) {
                int nx = cur.x() + d[0];
                int nz = cur.z() + d[1];
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                long nk = pack(nx, nz);
                if (!exemptCells.contains(nk)
                        && (isBlocked(nx, nz, hqs, blockedBoxes, gateOpenings)
                        || (dynamicBlockedCells != null && dynamicBlockedCells.contains(nk)))) {
                    continue;
                }
                double stepCost = Math.hypot(d[0], d[1]);
                if (preferredRoadCells != null && !preferredRoadCells.isEmpty()) {
                    double distStart = Math.hypot(nx - sx, nz - sz);
                    double distGoal = Math.hypot(nx - gx, nz - gz);
                    if (distStart > 10.0 && distGoal > 10.0 && !preferredRoadCells.contains(nk)) {
                        stepCost *= 3.0;
                    }
                }
                double ng = cur.g() + stepCost;
                if (ng < bestG.getOrDefault(nk, Double.MAX_VALUE)) {
                    bestG.put(nk, ng);
                    cameFrom.put(nk, ck);
                    open.add(new Node(nx, nz, ng, ng + Math.hypot(gx - nx, gz - nz)));
                }
            }
        }

        if (!found) {
            if (preferredRoadCells != null && !preferredRoadCells.isEmpty()) {
                return planInsideHq(reg, startX, startZ, goalX, goalZ, startY, goalY, dynamicBlockedCells, Set.of());
            }
            // Never return a wall-piercing straight fallback line
            return new AStarResult(false, List.of());
        }

        List<double[]> raw = new ArrayList<>();
        long cur = goalKey;
        while (true) {
            raw.add(new double[]{unpackX(cur) + 0.5, sY, unpackZ(cur) + 0.5});
            if (cur == startKey) break;
            Long prev = cameFrom.get(cur);
            if (prev == null) break;
            cur = prev;
        }
        Collections.reverse(raw);
        if (!raw.isEmpty()) {
            int lastIdx = Math.max(1, raw.size() - 1);
            for (int i = 0; i < raw.size(); i++) {
                raw.get(i)[1] = sY + (gY - sY) * (i / (double) lastIdx);
            }
            raw.set(0, new double[]{startX, sY, startZ});
            raw.set(raw.size() - 1, new double[]{goalX, gY, goalZ});
        }
        return new AStarResult(true, simplifyCollinear(raw));
    }

    private static boolean isBlocked(
            int x, int z,
            StructureRegistry.HqCompoundState hqs,
            List<int[]> blockedBoxes,
            List<int[]> gateOpenings
    ) {
        for (int[] go : gateOpenings) {
            if (x >= go[0] && x <= go[2] && z >= go[1] && z <= go[3]) {
                return false;
            }
        }
        for (int[] b : blockedBoxes) {
            if (x >= b[0] && x <= b[2] && z >= b[1] && z <= b[3]) {
                return true;
            }
        }
        // Check perimeter wall ring: actual curtain walls bow OUTWARD from hullVertices,
        // so strictly-interior points NEVER hit walls; block only points outside the convex hull polygon (except gate openings)!
        if (hqs != null && hqs.hullVertices() != null && hqs.hullVertices().size() >= 3) {
            if (isOutsideConvexHull(x, z, hqs.hullVertices(), hqs.hqX(), hqs.hqZ(), 1.5)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOutsideConvexHull(double px, double pz, List<int[]> verts, int hqX, int hqZ, double margin) {
        int n = verts.size();
        for (int i = 0; i < n; i++) {
            int[] a = verts.get(i);
            int[] b = verts.get((i + 1) % n);
            double ex = b[0] - a[0];
            double ez = b[1] - a[1];
            double len = Math.hypot(ex, ez);
            if (len < 1e-4) continue;
            // Signed perpendicular distance: determine which side HQ center is on
            double hqSide = ex * (hqZ - a[1]) - ez * (hqX - a[0]);
            double ptSide = ex * (pz - a[1]) - ez * (px - a[0]);
            double signedDistOut = ((hqSide >= 0.0) ? -ptSide : ptSide) / len;
            if (signedDistOut > margin) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether a world XZ point intersects any solid HQ_SLOT, HQ_BASTION, HQ perimeter wall (outside gates),
     * or field OUTPOST_* structure footprint.
     */
    public static boolean isPointInsideAnyStructureObstacle(StructureRegistry reg, double x, double z) {
        if (reg == null) return false;
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.HQ_GATE) {
                int gcx = (e.minX() + e.maxX()) / 2;
                int gcz = (e.minZ() + e.maxZ()) / 2;
                boolean ewWall = (e.maxX() - e.minX()) >= (e.maxZ() - e.minZ());
                if (ewWall) {
                    if (x >= gcx - 4 && x <= gcx + 4 && z >= gcz - 9 && z <= gcz + 9) return false;
                } else {
                    if (x >= gcx - 9 && x <= gcx + 9 && z >= gcz - 4 && z <= gcz + 4) return false;
                }
            }
        }
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    || e.kind() == StructureRegistry.StructureKind.HQ_BASTION
                    || e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                    || e.kind() == StructureRegistry.StructureKind.POI) {
                if (x >= e.minX() && x <= e.maxX() && z >= e.minZ() && z <= e.maxZ()) {
                    return true;
                }
            } else if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                int[] box = OutpostLogisticsLogic.innerFortressKeepoutBox(e);
                if (x >= box[0] && x <= box[2] && z >= box[1] && z <= box[3]) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<double[]> simplifyCollinear(List<double[]> pts) {
        if (pts.size() <= 2) return pts;
        List<double[]> out = new ArrayList<>();
        out.add(pts.get(0));
        for (int i = 1; i < pts.size() - 1; i++) {
            double[] a = out.get(out.size() - 1);
            double[] b = pts.get(i);
            double[] c = pts.get(i + 1);
            double abx = b[0] - a[0], abz = b[2] - a[2];
            double bcx = c[0] - b[0], bcz = c[2] - b[2];
            double cross = Math.abs(abx * bcz - abz * bcx);
            double len = Math.hypot(abx, abz) * Math.hypot(bcx, bcz);
            if (len < 1e-6 || cross / len > 0.05 || Math.hypot(abx, abz) >= 12.0) {
                out.add(b);
            }
        }
        out.add(pts.get(pts.size() - 1));
        return out;
    }

    private static void addRadiusExempt(Set<Long> set, int cx, int cz, int radius) {
        for (int dx = -radius; dx <= radius; dx += GRID_STEP) {
            for (int dz = -radius; dz <= radius; dz += GRID_STEP) {
                set.add(pack(cx + dx, cz + dz));
            }
        }
    }

    private static int snap(double v, int origin) {
        int rel = (int) Math.round((v - origin) / GRID_STEP) * GRID_STEP;
        return origin + rel;
    }

    private static long pack(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int unpackX(long k) {
        return (int) (k >> 32);
    }

    private static int unpackZ(long k) {
        return (int) k;
    }

    private static double distPointToSeg(double px, double pz, double ax, double az, double bx, double bz) {
        double vx = bx - ax, vz = bz - az;
        double lenSq = vx * vx + vz * vz;
        if (lenSq <= 1e-9) return Math.hypot(px - ax, pz - az);
        double t = Math.max(0.0, Math.min(1.0, ((px - ax) * vx + (pz - az) * vz) / lenSq));
        return Math.hypot(px - (ax + t * vx), pz - (az + t * vz));
    }
}
