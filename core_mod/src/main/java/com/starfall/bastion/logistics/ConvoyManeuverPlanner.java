package com.starfall.bastion.logistics;

import java.util.List;

/**
 * Pure-Java explicit-cusp Reeds-Shepp maneuver planner for:
 * - Outpost bay reverse departure
 * - Historical spline-guided reversing (strictly retreats along s -> max(0, s - dist))
 * - Physically valid 3-segment Ackermann K-turn (replacing blind -186 deg rotation)
 * Every direction reversal enforces a mandatory STOP -> SHIFT_GEAR cusp pause (3 ticks, steer -> 0 deg).
 */
public final class ConvoyManeuverPlanner {
    public static final int CUSP_PAUSE_TICKS = 3;

    public record Segment(
            boolean reverse,
            double targetSteerDeg,
            double lengthMeters,
            double speed
    ) {}

    public static final class ManeuverPlan {
        public final String kind;
        public final double turnSign;
        public final List<Segment> segments;
        public int segIdx = 0;
        public double segDistMoved = 0.0;
        public int cuspPauseTicks = 0;
        public boolean active = true;

        public ManeuverPlan(String kind, double turnSign, List<Segment> segments) {
            this.kind = kind;
            this.turnSign = turnSign;
            this.segments = List.copyOf(segments);
            if (this.segments.isEmpty()) {
                this.active = false;
            }
        }

        public Segment currentSegment() {
            if (!active || segIdx < 0 || segIdx >= segments.size()) return null;
            return segments.get(segIdx);
        }

        /**
         * Steps this maneuver plan by one 20-Hz tick. Returns true if the entire plan completed.
         */
        public boolean stepTick(LogisticsStore.ConvoyMissionRecord m) {
            if (!active || segIdx >= segments.size()) {
                active = false;
                m.currentSpeed = 0.0;
                m.gearShiftTicks = 0;
                return true;
            }
            if (cuspPauseTicks > 0) {
                cuspPauseTicks--;
                m.gearShiftTicks = cuspPauseTicks;
                m.currentSpeed = Math.max(0.0, m.currentSpeed - ConvoyKinematicsLogic.BRAKE_PER_TICK);
                // Center steering gently during stop/shift pause
                if (m.steerAngleDeg > 0.0) {
                    m.steerAngleDeg = Math.max(0.0, m.steerAngleDeg - ConvoyKinematicsLogic.STEER_RATE_DEG_PER_TICK);
                } else {
                    m.steerAngleDeg = Math.min(0.0, m.steerAngleDeg + ConvoyKinematicsLogic.STEER_RATE_DEG_PER_TICK);
                }
                return false;
            }

            Segment seg = segments.get(segIdx);
            double moved = ConvoyKinematicsLogic.stepFixedSteerAckermannTick(
                    m, seg.targetSteerDeg(), seg.speed(), seg.reverse()
            );
            segDistMoved += moved;
            if (segDistMoved >= seg.lengthMeters()) {
                segIdx++;
                segDistMoved = 0.0;
                if (segIdx >= segments.size()) {
                    active = false;
                    m.currentSpeed = 0.0;
                    m.gearShiftTicks = 0;
                    return true;
                }
                Segment next = segments.get(segIdx);
                if (next.reverse() != seg.reverse()) {
                    cuspPauseTicks = CUSP_PAUSE_TICKS;
                    m.gearShiftTicks = CUSP_PAUSE_TICKS;
                    m.currentSpeed = 0.0;
                }
            }
            return false;
        }
    }

    private ConvoyManeuverPlanner() {}

    /**
     * Plans a bay reverse departure that backs out 7.0-9.5m toward (exitX, exitZ)
     * while swinging the truck nose toward exitYawDeg, finishing with a 3-tick cusp stop.
     */
    public static ManeuverPlan planBayReverseDeparture(
            double truckX, double truckZ, double truckYawDeg,
            double exitX, double exitZ, double exitYawDeg,
            double revSpeed
    ) {
        double spd = Math.max(0.12, Math.min(0.22, revSpeed));
        double yawDiff = ConvoyKinematicsLogic.wrapDeg(exitYawDeg - truckYawDeg);
        // To turn nose by sign(yawDiff) while reversing, steer wheel has opposite sign
        double revSteer = Math.abs(yawDiff) < 12.0
                ? 0.0
                : (yawDiff > 0.0 ? -ConvoyKinematicsLogic.MAX_STEER_DEG : ConvoyKinematicsLogic.MAX_STEER_DEG);

        double distToExit = Math.hypot(exitX - truckX, exitZ - truckZ);
        double backLen = Math.max(7.0, Math.min(9.5, distToExit * 0.85));
        // Split gently if yaw change needed is modest so we don't overswing
        double maxArcForYaw = Math.toRadians(Math.min(110.0, Math.abs(yawDiff))) * ConvoyKinematicsLogic.R_MIN;
        if (revSteer != 0.0 && maxArcForYaw < backLen - 1.5) {
            return new ManeuverPlan("bay_reverse", Math.signum(yawDiff), List.of(
                    new Segment(true, revSteer, Math.max(2.0, maxArcForYaw), spd),
                    new Segment(true, 0.0, Math.max(1.5, backLen - maxArcForYaw), spd)
            ));
        }
        return new ManeuverPlan("bay_reverse", Math.signum(yawDiff), List.of(
                new Segment(true, revSteer, backLen, spd)
        ));
    }

    /**
     * Plans a historical spline retreat strictly moving backward from curS to max(0, curS - distMeters).
     * Never uses forward waypoints (eliminates RC4-c return-leg REVERSING bug!).
     */
    public static ManeuverPlan planHistoricalReverse(
            ConvoySplinePath path,
            double curS,
            double distMeters,
            double revSpeed
    ) {
        double spd = Math.max(0.12, Math.min(0.22, revSpeed));
        double len = Math.max(2.5, Math.min(12.0, distMeters));
        if (path == null || path.isEmpty() || curS <= 0.5) {
            return new ManeuverPlan("hist_reverse", 0.0, List.of(
                    new Segment(true, 0.0, len, spd)
            ));
        }
        double targetS = Math.max(0.0, curS - len);
        double actualLen = Math.max(2.0, curS - targetS);
        // Gentle average curvature steer so backing follows curved roads naturally
        double midS = 0.5 * (curS + targetS);
        double kappa = path.sampleAtS(midS).curvature();
        double revSteer = -Math.toDegrees(Math.atan(ConvoyKinematicsLogic.WHEELBASE * kappa));
        revSteer = Math.max(-ConvoyKinematicsLogic.MAX_STEER_DEG, Math.min(ConvoyKinematicsLogic.MAX_STEER_DEG, revSteer));
        return new ManeuverPlan("hist_reverse", Math.signum(revSteer), List.of(
                new Segment(true, revSteer, actualLen, spd)
        ));
    }

    /**
     * Plans a physically valid 3-segment Ackermann Reeds-Shepp K-turn with 3-tick STOP -> SHIFT cusps.
     * Each segment respects WHEELBASE=2.85 and MAX_STEER_DEG=28.0 (R_min ~5.36m).
     */
    public static ManeuverPlan planThreePointKTurn(
            double startYawDeg,
            double desiredYawDeg,
            double turnSign,
            double revSpeed
    ) {
        double sign = turnSign < 0.0 ? -1.0 : 1.0;
        double spd = Math.max(0.12, Math.min(0.20, revSpeed));
        double totalYawDeg = Math.abs(ConvoyKinematicsLogic.wrapDeg(desiredYawDeg - startYawDeg));
        if (totalYawDeg < 60.0) {
            totalYawDeg = 180.0; // Default full turnaround when requested explicitly
        }
        double seg0Yaw = Math.min(55.0, totalYawDeg * 0.32);
        double seg1Yaw = Math.min(65.0, totalYawDeg * 0.38);
        double seg2Yaw = Math.max(30.0, totalYawDeg - seg0Yaw - seg1Yaw);

        double len0 = Math.max(2.8, Math.toRadians(seg0Yaw) * ConvoyKinematicsLogic.R_MIN);
        double len1 = Math.max(3.2, Math.toRadians(seg1Yaw) * ConvoyKinematicsLogic.R_MIN);
        double len2 = Math.max(2.5, Math.toRadians(seg2Yaw) * ConvoyKinematicsLogic.R_MIN);

        double steerFwd = ConvoyKinematicsLogic.MAX_STEER_DEG * sign;
        double steerRev = -steerFwd;
        return new ManeuverPlan("k_turn", sign, List.of(
                new Segment(false, steerFwd, len0, spd),
                new Segment(true, steerRev, len1, spd),
                new Segment(false, steerFwd, len2, spd)
        ));
    }
}
