package com.starfall.bastion.logistics;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java Centripetal Catmull-Rom (alpha=0.5) spline with corner filleting,
 * uniform arc-length lookup table (ds=0.25m), precomputed curvature/braking velocity profile,
 * and monotonic local Frenet (s, d) projection. Zero Minecraft imports for fast unit testing.
 */
public final class ConvoySplinePath {
    public static final double STEP_S = 0.25;
    private static final double MIN_DEDUP_DIST = 1.2;
    private static final double FILLET_ANGLE_DEG = 32.0;
    private static final double MAX_FILLET_CUTBACK = 5.0;
    private static final double MAX_CURVATURE = 0.35;
    private static final double LAT_ACCEL_CAP = 0.032;
    private static final double DECEL_PASS = 0.024;
    private static final double ACCEL_PASS = 0.018;
    private static final double TERMINAL_BRAKE_DIST = 10.0;
    private static final double TERMINAL_SPEED = 0.14;

    public record Sample(
            double s,
            double x,
            double y,
            double z,
            double tangentYawDeg,
            double curvature,
            int roadTier,
            double corridorHalfWidth,
            double maxSpeed
    ) {}

    public record Projection(
            double s,
            double d,
            Sample sample,
            double distSq
    ) {}

    private final Sample[] lut;
    private final double totalLength;

    private ConvoySplinePath(Sample[] lut, double totalLength) {
        this.lut = lut;
        this.totalLength = totalLength;
    }

    public double totalLength() {
        return totalLength;
    }

    public int size() {
        return lut.length;
    }

    public boolean isEmpty() {
        return lut.length == 0;
    }

    public Sample sampleAtIndex(int idx) {
        if (lut.length == 0) {
            return new Sample(0.0, 0.0, 64.0, 0.0, 0.0, 0.0, 1, 2.25, 0.25);
        }
        return lut[Math.max(0, Math.min(lut.length - 1, idx))];
    }

    public Sample sampleAtS(double s) {
        if (lut.length == 0) {
            return new Sample(0.0, 0.0, 64.0, 0.0, 0.0, 0.0, 1, 2.25, 0.25);
        }
        if (lut.length == 1 || s <= 0.0) {
            return lut[0];
        }
        if (s >= totalLength) {
            return lut[lut.length - 1];
        }
        double fIdx = s / STEP_S;
        int i0 = (int) Math.floor(fIdx);
        if (i0 >= lut.length - 1) {
            return lut[lut.length - 1];
        }
        int i1 = i0 + 1;
        Sample a = lut[i0];
        Sample b = lut[i1];
        double segDs = b.s() - a.s();
        double t = segDs > 1e-6 ? Math.max(0.0, Math.min(1.0, (s - a.s()) / segDs)) : 0.0;
        double yawDiff = ConvoyKinematicsLogic.wrapDeg(b.tangentYawDeg() - a.tangentYawDeg());
        double yaw = ConvoyKinematicsLogic.wrapDeg(a.tangentYawDeg() + yawDiff * t);
        return new Sample(
                a.s() + segDs * t,
                a.x() + (b.x() - a.x()) * t,
                a.y() + (b.y() - a.y()) * t,
                a.z() + (b.z() - a.z()) * t,
                yaw,
                a.curvature() + (b.curvature() - a.curvature()) * t,
                t < 0.5 ? a.roadTier() : b.roadTier(),
                a.corridorHalfWidth() + (b.corridorHalfWidth() - a.corridorHalfWidth()) * t,
                a.maxSpeed() + (b.maxSpeed() - a.maxSpeed()) * t
        );
    }

    /**
     * Projects (x, z) onto the spline LUT.
     * When prevS >= 0, searches monotonically around [prevS - backWindow, prevS + fwdWindow]
     * with a heading-flip penalty to resist jumping across hairpin folds.
     * When prevS < 0 (initial bind), searches the whole spline preferring forward-aligned segments.
     */
    public Projection projectLocal(
            double x,
            double z,
            double prevS,
            double headingYawDeg,
            double backWindow,
            double fwdWindow
    ) {
        if (lut.length == 0) {
            Sample empty = sampleAtIndex(0);
            return new Projection(0.0, 0.0, empty, 0.0);
        }
        int iStart;
        int iEnd;
        boolean initialBind = prevS < 0.0;
        if (initialBind) {
            iStart = 0;
            iEnd = lut.length - 1;
        } else {
            iStart = Math.max(0, (int) Math.floor((prevS - backWindow) / STEP_S));
            iEnd = Math.min(lut.length - 1, (int) Math.ceil((prevS + fwdWindow) / STEP_S));
        }

        double hRad = Math.toRadians(headingYawDeg);
        double hFx = -Math.sin(hRad);
        double hFz = Math.cos(hRad);

        int bestIdx = iStart;
        double bestScore = Double.MAX_VALUE;
        double bestDistSq = Double.MAX_VALUE;

        // Pass 1 (initialBind prefers forward-aligned segments within 10m; local search uses heading penalty > 90 deg)
        for (int i = iStart; i <= iEnd; i++) {
            Sample sm = lut[i];
            double dx = x - sm.x();
            double dz = z - sm.z();
            double dSq = dx * dx + dz * dz;
            double tRad = Math.toRadians(sm.tangentYawDeg());
            double tFx = -Math.sin(tRad);
            double tFz = Math.cos(tRad);
            double cosYaw = tFx * hFx + tFz * hFz;

            double score = dSq;
            if (initialBind) {
                // Penalize backward-facing matches strongly so initial s binds directly to the forward direction
                if (cosYaw <= -0.2) {
                    score += 64.0 * (1.0 - cosYaw);
                } else {
                    score += 1.5 * (1.0 - cosYaw);
                }
            } else if (cosYaw < 0.0) {
                // > 90 deg heading mismatch penalty to prevent snapping across hairpin folds
                score += 0.5 * (1.0 - cosYaw) * 16.0;
            }
            if (score < bestScore) {
                bestScore = score;
                bestDistSq = dSq;
                bestIdx = i;
            }
        }

        Sample sm = lut[bestIdx];
        double tRad = Math.toRadians(sm.tangentYawDeg());
        double rightX = -Math.cos(tRad);
        double rightZ = -Math.sin(tRad);
        double signedD = (x - sm.x()) * rightX + (z - sm.z()) * rightZ;
        return new Projection(sm.s(), signedD, sm, bestDistSq);
    }

    public static ConvoySplinePath fromWaypoints(List<double[]> rawWaypoints, LogisticsConfig cfg) {
        if (rawWaypoints == null || rawWaypoints.isEmpty()) {
            return new ConvoySplinePath(new Sample[0], 0.0);
        }
        // 1. Deduplicate consecutive waypoints closer than MIN_DEDUP_DIST (keep start & end)
        List<double[]> dedup = new ArrayList<>(rawWaypoints.size());
        for (int i = 0; i < rawWaypoints.size(); i++) {
            double[] raw = rawWaypoints.get(i);
            double tier = raw.length >= 4 ? raw[3] : 1.0;
            double[] pt = new double[]{raw[0], raw[1], raw[2], tier};
            if (dedup.isEmpty()) {
                dedup.add(pt);
            } else if (i == rawWaypoints.size() - 1) {
                double[] prev = dedup.get(dedup.size() - 1);
                if (Math.hypot(pt[0] - prev[0], pt[2] - prev[2]) < 0.15 && dedup.size() >= 2) {
                    dedup.set(dedup.size() - 1, pt);
                } else {
                    dedup.add(pt);
                }
            } else {
                double[] prev = dedup.get(dedup.size() - 1);
                if (Math.hypot(pt[0] - prev[0], pt[2] - prev[2]) >= MIN_DEDUP_DIST) {
                    dedup.add(pt);
                }
            }
        }

        if (dedup.size() < 2) {
            double[] p = dedup.get(0);
            int tier = (int) Math.round(p[3]);
            double cw = tier == 0 ? 1.30 : 2.25;
            double vBase = baseSpeedForTier(cfg, tier);
            return new ConvoySplinePath(new Sample[]{
                    new Sample(0.0, p[0], p[1], p[2], 0.0, 0.0, tier, cw, Math.min(vBase, TERMINAL_SPEED))
            }, 0.0);
        }

        // 2. Quadratic Bezier corner filleting for corners sharper than FILLET_ANGLE_DEG
        List<double[]> ctrl = filletCorners(dedup);

        // 3. Centripetal Catmull-Rom (alpha=0.5) dense evaluation
        List<double[]> dense = new ArrayList<>();
        int n = ctrl.size();
        for (int i = 0; i < n - 1; i++) {
            double[] p1 = ctrl.get(i);
            double[] p2 = ctrl.get(i + 1);
            double[] p0 = i > 0 ? ctrl.get(i - 1) : extrapolate(p1, p2);
            double[] p3 = (i + 2 < n) ? ctrl.get(i + 2) : extrapolate(p2, p1);
            double spanLen = Math.hypot(p2[0] - p1[0], p2[2] - p1[2]);
            int subSteps = Math.max(2, (int) Math.ceil(spanLen / 0.25));
            int tier = (int) Math.round(p1[3]);
            int startK = (i == 0) ? 0 : 1;
            for (int k = startK; k <= subSteps; k++) {
                double u = k / (double) subSteps;
                double[] ev = evalCentripetalCatmullRom(p0, p1, p2, p3, u);
                dense.add(new double[]{ev[0], ev[1], ev[2], tier});
            }
        }

        if (dense.size() < 2) {
            dense = ctrl;
        }

        // 4. Resample to uniform arc-length LUT at STEP_S = 0.25m
        double[] cumS = new double[dense.size()];
        for (int i = 1; i < dense.size(); i++) {
            double[] a = dense.get(i - 1);
            double[] b = dense.get(i);
            cumS[i] = cumS[i - 1] + Math.hypot(b[0] - a[0], b[2] - a[2]);
        }
        double totalLen = cumS[cumS.length - 1];
        if (totalLen < 0.05) {
            double[] a = dense.get(0);
            double[] b = dense.get(dense.size() - 1);
            double yaw = ConvoyKinematicsLogic.wrapDeg(Math.toDegrees(Math.atan2(-(b[0] - a[0]), b[2] - a[2])));
            int tier = (int) Math.round(a[3]);
            double cw = tier == 0 ? 1.30 : 2.25;
            return new ConvoySplinePath(new Sample[]{
                    new Sample(0.0, a[0], a[1], a[2], yaw, 0.0, tier, cw, TERMINAL_SPEED)
            }, 0.0);
        }

        int count = Math.max(2, (int) Math.floor(totalLen / STEP_S) + 1);
        double[] sx = new double[count];
        double[] sy = new double[count];
        double[] sz = new double[count];
        double[] ss = new double[count];
        int[] sTier = new int[count];

        int srcIdx = 0;
        for (int i = 0; i < count; i++) {
            double targetS = (i == count - 1) ? totalLen : (i * STEP_S);
            while (srcIdx < cumS.length - 2 && cumS[srcIdx + 1] < targetS) {
                srcIdx++;
            }
            double d0 = cumS[srcIdx];
            double d1 = cumS[srcIdx + 1];
            double t = (d1 - d0) > 1e-6 ? Math.max(0.0, Math.min(1.0, (targetS - d0) / (d1 - d0))) : 0.0;
            double[] a = dense.get(srcIdx);
            double[] b = dense.get(srcIdx + 1);
            ss[i] = targetS;
            sx[i] = a[0] + (b[0] - a[0]) * t;
            sy[i] = a[1] + (b[1] - a[1]) * t;
            sz[i] = a[2] + (b[2] - a[2]) * t;
            sTier[i] = (int) Math.round(t < 0.5 ? a[3] : b[3]);
        }

        // 5. Compute tangent yaw & smoothed central-difference signed curvature (+/- 2 samples = 1.0m window)
        double[] yawArr = new double[count];
        for (int i = 0; i < count; i++) {
            int ia = Math.max(0, i - 1);
            int ib = Math.min(count - 1, i + 1);
            double tx = sx[ib] - sx[ia];
            double tz = sz[ib] - sz[ia];
            if (Math.hypot(tx, tz) < 1e-6) {
                yawArr[i] = i > 0 ? yawArr[i - 1] : 0.0;
            } else {
                yawArr[i] = ConvoyKinematicsLogic.wrapDeg(Math.toDegrees(Math.atan2(-tx, tz)));
            }
        }

        double[] curvArr = new double[count];
        for (int i = 0; i < count; i++) {
            int ia = Math.max(0, i - 2);
            int ib = Math.min(count - 1, i + 2);
            double ds = ss[ib] - ss[ia];
            if (ds > 1e-4) {
                double dYawRad = Math.toRadians(ConvoyKinematicsLogic.wrapDeg(yawArr[ib] - yawArr[ia]));
                double k = dYawRad / ds;
                curvArr[i] = Math.max(-MAX_CURVATURE, Math.min(MAX_CURVATURE, k));
            }
        }

        // 6. Three-pass velocity profile: base/straightaway boost/curvature/smooth uphill grade/terminal -> backward decel -> forward accel
        double[] vMax = new double[count];
        for (int i = 0; i < count; i++) {
            double vRawBase = baseSpeedForTier(cfg, sTier[i]);
            double vBase = vRawBase;
            double absCurv = Math.abs(curvArr[i]);
            // Smoothed signed uphill grade over +/- 4 samples (2.0m window)
            int ia = Math.max(0, i - 4);
            int ib = Math.min(count - 1, i + 4);
            double ds = ss[ib] - ss[ia];
            double upGrade = ds > 0.2 ? Math.max(0.0, (sy[ib] - sy[ia]) / ds) : 0.0;
            // Smooth straightaway cruise surge on flat external roads (+58% at zero curvature/grade)
            if (sTier[i] >= 1 && absCurv < 0.025 && upGrade < 0.035) {
                double curvFactor = 1.0 - (absCurv / 0.025);
                double gradeFactor = 1.0 - (upGrade / 0.035);
                vBase = vRawBase * (1.0 + 0.58 * curvFactor * gradeFactor);
            }
            double vCurv = Math.sqrt(LAT_ACCEL_CAP / Math.max(absCurv, 1e-4));
            vCurv = Math.max(0.15, vCurv);
            double v = Math.min(vBase, vCurv);
            // Continuous progressive uphill deceleration computed from unboosted base speed (C0 at upGrade=0.035)
            if (upGrade >= 0.035) {
                double effGrade = upGrade - 0.035;
                double vGrade = vRawBase / (1.0 + 3.5 * Math.pow(effGrade, 1.15));
                v = Math.min(v, Math.max(0.16, vGrade));
            }
            double rem = totalLen - ss[i];
            if (rem < TERMINAL_BRAKE_DIST) {
                double frac = Math.max(0.0, rem / TERMINAL_BRAKE_DIST);
                double vTerm = TERMINAL_SPEED + (vBase - TERMINAL_SPEED) * frac;
                v = Math.min(v, vTerm);
            }
            vMax[i] = Math.max(0.12, v);
        }
        // Backward braking pass
        for (int i = count - 2; i >= 0; i--) {
            double ds = Math.max(0.01, ss[i + 1] - ss[i]);
            double vLim = Math.sqrt(vMax[i + 1] * vMax[i + 1] + 2.0 * DECEL_PASS * ds);
            vMax[i] = Math.min(vMax[i], vLim);
        }
        // Forward acceleration pass (starting from current capped speed at s=0)
        for (int i = 1; i < count; i++) {
            double ds = Math.max(0.01, ss[i] - ss[i - 1]);
            double vLim = Math.sqrt(vMax[i - 1] * vMax[i - 1] + 2.0 * ACCEL_PASS * ds);
            vMax[i] = Math.min(vMax[i], vLim);
        }

        Sample[] out = new Sample[count];
        for (int i = 0; i < count; i++) {
            double cw = (sTier[i] == 0) ? 1.30 : 2.25;
            out[i] = new Sample(ss[i], sx[i], sy[i], sz[i], yawArr[i], curvArr[i], sTier[i], cw, vMax[i]);
        }
        return new ConvoySplinePath(out, totalLen);
    }

    private static List<double[]> filletCorners(List<double[]> pts) {
        if (pts.size() <= 2) return pts;
        List<double[]> out = new ArrayList<>(pts.size() * 2);
        out.add(pts.get(0));
        double cosThresh = Math.cos(Math.toRadians(FILLET_ANGLE_DEG));
        for (int i = 1; i < pts.size() - 1; i++) {
            double[] a = pts.get(i - 1);
            double[] b = pts.get(i);
            double[] c = pts.get(i + 1);
            double v1x = b[0] - a[0], v1z = b[2] - a[2];
            double v2x = c[0] - b[0], v2z = c[2] - b[2];
            double l1 = Math.hypot(v1x, v1z);
            double l2 = Math.hypot(v2x, v2z);
            if (l1 > 1.2 && l2 > 1.2) {
                double cosAng = (v1x * v2x + v1z * v2z) / (l1 * l2);
                if (cosAng < cosThresh) {
                    double cut = Math.min(MAX_FILLET_CUTBACK, 0.42 * Math.min(l1, l2));
                    double ax = b[0] - (v1x / l1) * cut;
                    double ay = b[1] - (b[1] - a[1]) * (cut / l1);
                    double az = b[2] - (v1z / l1) * cut;
                    double cx = b[0] + (v2x / l2) * cut;
                    double cy = b[1] + (c[1] - b[1]) * (cut / l2);
                    double cz = b[2] + (v2z / l2) * cut;
                    // 3-point quadratic Bezier fillet: t = 0.0, 0.5, 1.0
                    double mx = 0.25 * ax + 0.5 * b[0] + 0.25 * cx;
                    double my = 0.25 * ay + 0.5 * b[1] + 0.25 * cy;
                    double mz = 0.25 * az + 0.5 * b[2] + 0.25 * cz;
                    out.add(new double[]{ax, ay, az, b[3]});
                    out.add(new double[]{mx, my, mz, b[3]});
                    out.add(new double[]{cx, cy, cz, b[3]});
                    continue;
                }
            }
            out.add(b);
        }
        out.add(pts.get(pts.size() - 1));
        return out;
    }

    private static double[] extrapolate(double[] anchor, double[] next) {
        return new double[]{
                2.0 * anchor[0] - next[0],
                2.0 * anchor[1] - next[1],
                2.0 * anchor[2] - next[2],
                anchor[3]
        };
    }

    /**
     * Evaluates a single Centripetal Catmull-Rom (alpha=0.5) span between p1 and p2 for u in [0, 1].
     */
    private static double[] evalCentripetalCatmullRom(
            double[] p0, double[] p1, double[] p2, double[] p3, double u
    ) {
        double t0 = 0.0;
        double t1 = t0 + knotDelta(p0, p1);
        double t2 = t1 + knotDelta(p1, p2);
        double t3 = t2 + knotDelta(p2, p3);
        double t = t1 + u * (t2 - t1);

        double[] a1 = interp(p0, p1, t0, t1, t);
        double[] a2 = interp(p1, p2, t1, t2, t);
        double[] a3 = interp(p2, p3, t2, t3, t);
        double[] b1 = interp(a1, a2, t0, t2, t);
        double[] b2 = interp(a2, a3, t1, t3, t);
        return interp(b1, b2, t1, t2, t);
    }

    private static double knotDelta(double[] a, double[] b) {
        double d = Math.hypot(b[0] - a[0], b[2] - a[2]);
        return Math.max(1e-3, Math.sqrt(d));
    }

    private static double[] interp(double[] a, double[] b, double ta, double tb, double t) {
        double denom = tb - ta;
        if (Math.abs(denom) < 1e-6) {
            return new double[]{a[0], a[1], a[2]};
        }
        double wa = (tb - t) / denom;
        double wb = (t - ta) / denom;
        return new double[]{
                wa * a[0] + wb * b[0],
                wa * a[1] + wb * b[1],
                wa * a[2] + wb * b[2]
        };
    }

    private static double baseSpeedForTier(LogisticsConfig cfg, int tier) {
        if (cfg == null) {
            return tier == 0 ? 0.30 : 0.45;
        }
        return tier == 0 ? cfg.convoyHqSpeed() : cfg.convoySpeedForRoadTier(tier);
    }
}
