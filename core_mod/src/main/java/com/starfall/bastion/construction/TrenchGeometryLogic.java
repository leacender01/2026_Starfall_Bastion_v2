package com.starfall.bastion.construction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-Java polyline trench geometry for the multi-node Tactical Sapper Shovel.
 * Produces top-to-bottom deduplicated (x, y, z) excavation cells with configurable
 * width (1..3), depth (1..3), and optional stepped entry/exit ramps.
 */
public final class TrenchGeometryLogic {
    public record TrenchVoxel(int x, int y, int z) {}

    private TrenchGeometryLogic() {}

    public static double totalPolylineLength(List<int[]> nodes) {
        if (nodes == null || nodes.size() < 2) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < nodes.size() - 1; i++) {
            int[] a = nodes.get(i);
            int[] b = nodes.get(i + 1);
            sum += Math.hypot(b[0] - a[0], b[2] - a[2]);
        }
        return sum;
    }

    public static List<TrenchVoxel> computePolylineTrench(
            List<int[]> nodes,
            int width,
            int depth,
            boolean stepped,
            int minCutY
    ) {
        return computePolylineTrench(nodes, width, depth, stepped, minCutY, 0.0f);
    }

    public static List<TrenchVoxel> computePolylineTrench(
            List<int[]> nodes,
            int width,
            int depth,
            boolean stepped,
            int minCutY,
            float fallbackYaw
    ) {
        if (nodes == null || nodes.isEmpty()) return List.of();
        int w = Math.max(1, Math.min(3, width));
        int d = Math.max(1, Math.min(3, depth));
        int hardMinY = Math.max(50, minCutY);

        record CenterCol(int x, int y, int z, boolean alongX) {}
        List<CenterCol> centerline = new ArrayList<>();

        if (nodes.size() == 1) {
            int[] p = nodes.get(0);
            boolean alongX = Math.abs(Math.sin(Math.toRadians(fallbackYaw))) > 0.707;
            centerline.add(new CenterCol(p[0], p[1], p[2], alongX));
        } else {
            for (int seg = 0; seg < nodes.size() - 1; seg++) {
                int[] a = nodes.get(seg);
                int[] b = nodes.get(seg + 1);
                List<int[]> pts = bresenhamXZ(a[0], a[2], b[0], b[2]);
                boolean alongX = Math.abs(b[0] - a[0]) >= Math.abs(b[2] - a[2]);
                int n = pts.size();
                for (int i = 0; i < n; i++) {
                    if (seg > 0 && i == 0) continue; // avoid duplicating interior junction vertex
                    double t = n <= 1 ? 0.0 : i / (double) (n - 1);
                    int iy = (int) Math.round(a[1] + (b[1] - a[1]) * t);
                    centerline.add(new CenterCol(pts.get(i)[0], iy, pts.get(i)[1], alongX));
                }
            }
        }

        int[] offsets = switch (w) {
            case 1 -> new int[]{0};
            case 2 -> new int[]{0, 1};
            default -> new int[]{-1, 0, 1};
        };

        int totalSteps = centerline.size();
        Set<Long> seen = new LinkedHashSet<>();
        List<TrenchVoxel> out = new ArrayList<>(totalSteps * w * d);

        for (int i = 0; i < totalSteps; i++) {
            CenterCol col = centerline.get(i);
            int localDepth = d;
            if (stepped && d > 1) {
                if (totalSteps >= 3) {
                    int edgeDist = Math.min(i, totalSteps - 1 - i);
                    localDepth = Math.min(d, edgeDist + 1);
                } else {
                    localDepth = Math.min(d, i + 1);
                }
            }
            for (int off : offsets) {
                int wx = col.x() + (col.alongX() ? 0 : off);
                int wz = col.z() + (col.alongX() ? off : 0);
                for (int layer = 0; layer < localDepth; layer++) {
                    int wy = col.y() - layer;
                    if (wy < hardMinY) continue;
                    long key = FieldConstructionStore.packPos(wx, wy, wz);
                    if (seen.add(key)) {
                        out.add(new TrenchVoxel(wx, wy, wz));
                    }
                }
            }
        }

        out.sort(Comparator.comparingInt(TrenchVoxel::y).reversed());
        return List.copyOf(out);
    }

    private static List<int[]> bresenhamXZ(int x0, int z0, int x1, int z1) {
        List<int[]> pts = new ArrayList<>();
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int err = dx - dz;
        int x = x0;
        int z = z0;
        while (true) {
            pts.add(new int[]{x, z});
            if (x == x1 && z == z1) break;
            int e2 = 2 * err;
            if (e2 > -dz) {
                err -= dz;
                x += sx;
            }
            if (e2 < dx) {
                err += dx;
                z += sz;
            }
        }
        return pts;
    }
}
