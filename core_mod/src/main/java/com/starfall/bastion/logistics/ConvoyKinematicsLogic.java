package com.starfall.bastion.logistics;

/**
 * Pure-Java 20-TPS Ackermann bicycle kinematics with RK2 midpoint integration,
 * Regulated Pure Pursuit (RPP) arc-length spline tracking, turning-circle Reeds-Shepp
 * reverse-cusp protection (zero spin-in-place), and off-chunk virtual spline advancement.
 */
public final class ConvoyKinematicsLogic {
    public static final double WHEELBASE = 2.85;
    public static final double MAX_STEER_DEG = 28.0;
    public static final double STEER_RATE_DEG_PER_TICK = 5.5;
    public static final double ACCEL_PER_TICK = 0.022;
    public static final double BRAKE_PER_TICK = 0.036;
    public static final double R_MIN = WHEELBASE / Math.tan(Math.toRadians(MAX_STEER_DEG)); // ~5.36m

    public enum TurnbackAction {
        REVERSING,
        THREE_POINT_TURN
    }

    public record VirtualStepResult(
            boolean arrived,
            double distanceMoved
    ) {}

    public record RppStepResult(
            double distanceMoved,
            double newS,
            double lateralD,
            boolean arrived,
            boolean needsCuspTurn,
            double lookX,
            double lookZ
    ) {}

    public record TrafficAgent(
            String id,
            double x,
            double z,
            double headingYaw,
            double speed,
            boolean isNarrowSpan
    ) {}

    public record TrafficAdjustment(
            double targetLateralOffsetD,
            double maxSpeed,
            boolean yielding,
            boolean passingOncoming
    ) {}

    public static final double BASELINE_RIGHT_LANE_BIAS = 0.65;
    public static final double ONCOMING_PASS_OFFSET_WIDE = 1.30;
    public static final double ONCOMING_PASS_OFFSET_HQ_MAIN = 1.15;
    public static final double ONCOMING_PASS_MAX_SPEED = 0.32;
    public static final double ONCOMING_DETECT_AHEAD = 28.0;
    public static final double ONCOMING_DETECT_BEHIND = 6.0;
    public static final double ONCOMING_LATERAL_BAND = 6.5;
    public static final double FOLLOW_STOP_DIST = 6.5;
    public static final double FOLLOW_SLOW_DIST = 12.0;
    public static final double FOLLOW_LANE_BAND = 1.8;

    private ConvoyKinematicsLogic() {}

    public static double rampLateralOffset(double current, double target, double maxStepPerTick) {
        double delta = target - current;
        if (Math.abs(delta) <= maxStepPerTick) return target;
        return current + Math.copySign(maxStepPerTick, delta);
    }

    /**
     * Unified bidirectional right-hand lane passing and same-direction car-following logic
     * shared by both Phase 3 supply convoys and Phase 6 warfront ground vehicles.
     * Uses Minecraft right-hand normal (-cos(yaw), -sin(yaw)) where lateralOffsetD > 0 is right side.
     */
    public static TrafficAdjustment evaluateTrafficInteraction(
            String selfId,
            double selfX,
            double selfZ,
            double selfYawDeg,
            double baseDesiredSpeed,
            int roadTier,
            boolean inHq,
            boolean selfNarrowSpan,
            double distFromStart,
            double distToEnd,
            java.util.List<TrafficAgent> others
    ) {
        double endTaper = Math.max(0.0, Math.min(1.0, Math.min(distFromStart, distToEnd) / 10.0));
        double targetLat = (!selfNarrowSpan && (roadTier >= 1 || inHq)) ? (BASELINE_RIGHT_LANE_BIAS * endTaper) : 0.0;
        double maxSpeed = baseDesiredSpeed;
        boolean yielding = false;
        boolean passingOncoming = false;

        double hRad = Math.toRadians(selfYawDeg);
        double fx = -Math.sin(hRad);
        double fz = Math.cos(hRad);
        double rx = -Math.cos(hRad);
        double rz = -Math.sin(hRad);

        if (others != null) {
            for (TrafficAgent other : others) {
                if (other == null || (selfId != null && selfId.equals(other.id()))) continue;
                double ox = other.x() - selfX;
                double oz = other.z() - selfZ;
                double dist = Math.hypot(ox, oz);
                if (dist < 0.05 || dist > ONCOMING_DETECT_AHEAD + 4.0) continue;

                double along = ox * fx + oz * fz;
                double latDiff = Math.abs(ox * rx + oz * rz);
                double oRad = Math.toRadians(other.headingYaw());
                double ofx = -Math.sin(oRad);
                double ofz = Math.cos(oRad);
                double sameDir = fx * ofx + fz * ofz;

                if (sameDir < -0.25) {
                    // Oncoming vehicle: right-hand pass (never brake to 0.0 on wide roads!)
                    if (along >= -ONCOMING_DETECT_BEHIND && along <= ONCOMING_DETECT_AHEAD && latDiff < ONCOMING_LATERAL_BAND) {
                        passingOncoming = true;
                        if (selfNarrowSpan || other.isNarrowSpan()) {
                            if (!selfNarrowSpan && other.isNarrowSpan() && along > 1.0) {
                                // Yield briefly at entrance while oncoming vehicle clears narrow 5m span
                                maxSpeed = 0.0;
                                yielding = true;
                                targetLat = Math.max(targetLat, 0.85 * endTaper);
                            } else {
                                // Already inside narrow span: pass cleanly with slight right bias, no deadlock
                                targetLat = Math.max(targetLat, 0.80 * endTaper);
                                maxSpeed = Math.min(maxSpeed, 0.24);
                            }
                        } else {
                            double passOffset = inHq ? ONCOMING_PASS_OFFSET_HQ_MAIN : ONCOMING_PASS_OFFSET_WIDE;
                            targetLat = Math.max(targetLat, passOffset * Math.max(0.35, endTaper));
                            maxSpeed = Math.min(maxSpeed, ONCOMING_PASS_MAX_SPEED);
                        }
                    }
                } else if (sameDir >= 0.25 && along > 0.5 && latDiff < FOLLOW_LANE_BAND) {
                    // Same-direction car-following speed matching
                    if (dist < FOLLOW_STOP_DIST) {
                        maxSpeed = 0.0;
                        yielding = true;
                    } else if (dist < FOLLOW_SLOW_DIST) {
                        double frac = (dist - FOLLOW_STOP_DIST) / (FOLLOW_SLOW_DIST - FOLLOW_STOP_DIST);
                        double followCap = Math.max(0.08, other.speed() + frac * Math.max(0.08, baseDesiredSpeed - other.speed()));
                        if (followCap < maxSpeed) {
                            maxSpeed = followCap;
                            yielding = followCap < baseDesiredSpeed * 0.75;
                        }
                    }
                }
            }
        }
        return new TrafficAdjustment(targetLat, Math.max(0.0, maxSpeed), yielding, passingOncoming);
    }

    public static TurnbackAction chooseTurnbackAction(double distSinceJunctionMeters, LogisticsConfig cfg) {
        double threshold = cfg != null ? cfg.convoyReverseThresholdMeters() : 28.0;
        return distSinceJunctionMeters < threshold ? TurnbackAction.REVERSING : TurnbackAction.THREE_POINT_TURN;
    }

    /**
     * Regulated Pure Pursuit (RPP) tracking step along a continuous arc-length ConvoySplinePath.
     * Enforces Ld >= 6.0m > R_min on roads (tightening to 3.8m only during slow final docking),
     * true Pure Pursuit curvature law, slew-limited steering, curvature/heading speed regulation,
     * and RK2 midpoint Ackermann integration.
     */
    public static RppStepResult stepRppSplineTick(
            LogisticsStore.ConvoyMissionRecord m,
            ConvoySplinePath path,
            double desiredSpeed,
            double lateralOffsetD,
            boolean reverse,
            LogisticsConfig cfg
    ) {
        if (m == null || path == null || path.isEmpty()) {
            return new RppStepResult(0.0, m != null ? m.splineS : 0.0, 0.0, true, false,
                    m != null ? m.x : 0.0, m != null ? m.z : 0.0);
        }

        double totalLen = path.totalLength();
        ConvoySplinePath.Projection proj = path.projectLocal(
                m.x, m.z,
                m.splineS >= 0.0 ? m.splineS : -1.0,
                m.headingYaw,
                reverse ? 10.0 : 1.5,
                reverse ? 1.5 : 12.0
        );
        if (!reverse) {
            m.splineS = Math.max(Math.max(0.0, m.splineS), proj.s());
        } else {
            m.splineS = Math.max(0.0, Math.min(totalLen, proj.s()));
        }

        // Keep legacy wpIdx proportionally synced for HUD/telemetry compatibility
        if (!m.waypoints.isEmpty() && totalLen > 1e-4) {
            int synced = (int) Math.round((m.splineS / totalLen) * (m.waypoints.size() - 1));
            m.wpIdx = Math.max(0, Math.min(m.waypoints.size() - 1, synced));
        }

        ConvoySplinePath.Sample end = path.sampleAtS(totalLen);
        double remaining = Math.max(0.0, totalLen - m.splineS);
        double distToEnd = Math.hypot(end.x() - m.x, end.z() - m.z);
        if (!reverse && ((remaining <= 1.25 && distToEnd <= 2.4) || distToEnd <= 1.5)) {
            m.currentSpeed = 0.0;
            return new RppStepResult(0.0, m.splineS, proj.d(), true, false, end.x(), end.z());
        }

        // Speed-adaptive lookahead strictly exceeding R_min (~5.36m) on normal roads
        double speedMps = Math.abs(m.currentSpeed) * 20.0;
        double lMin = (!reverse && remaining < 9.0) ? 3.8 : 6.0;
        double ld = Math.max(lMin, Math.min(14.0, 0.48 * speedMps + 4.5));

        double targetS = reverse
                ? Math.max(0.0, m.splineS - ld)
                : Math.min(totalLen, m.splineS + ld);
        ConvoySplinePath.Sample tgt = path.sampleAtS(targetS);
        double dClamped = Math.max(-tgt.corridorHalfWidth(), Math.min(tgt.corridorHalfWidth(), lateralOffsetD));
        double tRad = Math.toRadians(tgt.tangentYawDeg());
        double lookX = tgt.x() - Math.cos(tRad) * dClamped;
        double lookZ = tgt.z() - Math.sin(tRad) * dClamped;

        double dx = lookX - m.x;
        double dz = lookZ - m.z;
        double distToTgt = Math.max(1.5, Math.hypot(dx, dz));
        double desiredYaw = Math.toDegrees(Math.atan2(-dx, dz));
        if (reverse) {
            desiredYaw = wrapDeg(desiredYaw + 180.0);
        }
        double alpha = wrapDeg(desiredYaw - m.headingYaw);

        // If target lies sharply behind us during forward transit, decelerate and request explicit Reeds-Shepp K-turn
        if (!reverse && Math.abs(alpha) > 115.0 && remaining > 4.0) {
            m.currentSpeed = Math.max(0.0, m.currentSpeed - BRAKE_PER_TICK);
            return new RppStepResult(0.0, m.splineS, proj.d(), false, true, lookX, lookZ);
        }

        // True Pure Pursuit curvature steering law
        double kappa = (2.0 * Math.sin(Math.toRadians(alpha))) / distToTgt;
        double rawSteerDeg = Math.toDegrees(Math.atan(WHEELBASE * kappa));
        double targetSteer = Math.max(-MAX_STEER_DEG, Math.min(MAX_STEER_DEG, reverse ? -rawSteerDeg : rawSteerDeg));
        double steerDelta = Math.max(-STEER_RATE_DEG_PER_TICK, Math.min(STEER_RATE_DEG_PER_TICK, targetSteer - m.steerAngleDeg));
        m.steerAngleDeg += steerDelta;

        // RPP speed regulation: profile cap + curvature scaling + heading error scaling + terminal taper
        double vReg = Math.min(desiredSpeed, proj.sample().maxSpeed());
        if (Math.abs(kappa) > 0.08) {
            vReg = Math.min(vReg, Math.max(0.14, vReg * (0.08 / Math.abs(kappa))));
        }
        if (Math.abs(alpha) > 45.0) {
            vReg = Math.min(vReg, 0.18);
        }
        if (!reverse && remaining < 6.0) {
            vReg = Math.min(vReg, Math.max(0.12, remaining * 0.05));
        }
        if (reverse) {
            double revCap = cfg != null ? cfg.convoyReverseSpeed() : 0.18;
            vReg = Math.min(vReg, revCap);
        }

        double moved = integrateRk2Ackermann(m, vReg, reverse);
        return new RppStepResult(moved, m.splineS, proj.d(), false, false, lookX, lookZ);
    }

    /**
     * Advances a single explicit Ackermann maneuver segment step (fixed target steer & speed) using RK2 integration.
     */
    public static double stepFixedSteerAckermannTick(
            LogisticsStore.ConvoyMissionRecord m,
            double targetSteerDeg,
            double targetSpeed,
            boolean reverse
    ) {
        double clampedSteer = Math.max(-MAX_STEER_DEG, Math.min(MAX_STEER_DEG, targetSteerDeg));
        double steerDelta = Math.max(-STEER_RATE_DEG_PER_TICK, Math.min(STEER_RATE_DEG_PER_TICK, clampedSteer - m.steerAngleDeg));
        m.steerAngleDeg += steerDelta;
        return integrateRk2Ackermann(m, Math.max(0.0, targetSpeed), reverse);
    }

    /**
     * Advances Ackermann steering & position for one server tick toward point (targetX, targetZ).
     */
    public static double stepAckermannTick(
            LogisticsStore.ConvoyMissionRecord m,
            double targetX,
            double targetZ,
            double desiredSpeed,
            boolean reverse
    ) {
        return stepAckermannTick(m, targetX, targetZ, desiredSpeed, reverse, false);
    }

    /**
     * Pure-Pursuit curvature point tracker with exact Ackermann turning-circle Reeds-Shepp
     * reverse-cusp guard (NO spin-in-place!). Targets inside the forward minimum turning circle
     * execute a physical reverse-gear cusp arc to open distance and swing the nose cleanly.
     */
    public static double stepAckermannTick(
            LogisticsStore.ConvoyMissionRecord m,
            double targetX,
            double targetZ,
            double desiredSpeed,
            boolean reverse,
            boolean finalBayDocking
    ) {
        double dx = targetX - m.x;
        double dz = targetZ - m.z;
        double dist = Math.hypot(dx, dz);
        if (dist < 0.05) {
            m.currentSpeed = 0.0;
            return 0.0;
        }
        double fwdDesiredYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double fwdAlpha = wrapDeg(fwdDesiredYaw - m.headingYaw);

        // Exact turning-circle dead-zone check (zero spin-in-place!)
        boolean cuspReverse = false;
        double effectiveTargetSteer;
        double targetSpd;

        if (!reverse && finalBayDocking) {
            double absAlpha = Math.abs(fwdAlpha);
            double side = fwdAlpha >= 0.0 ? 1.0 : -1.0; // +1 = target on right side (+yaw), -1 = target on left (-yaw)
            double hRad = Math.toRadians(m.headingYaw);
            // Right normal for fwd=(-sin, cos) with +yaw turning right is (-cos, -sin)
            double cx = m.x + (-Math.cos(hRad) * side) * R_MIN;
            double cz = m.z + (-Math.sin(hRad) * side) * R_MIN;
            double distToCircleCenter = Math.hypot(targetX - cx, targetZ - cz);
            boolean enterCusp = (absAlpha > 155.0) || (absAlpha > 35.0 && distToCircleCenter < (R_MIN + 0.6));
            boolean exitCusp = (absAlpha <= 18.0 && distToCircleCenter >= (R_MIN + 0.25)) || (absAlpha <= 10.0 && dist >= 3.2);
            boolean inCuspReverse = (m.turnPhase == -1) ? !exitCusp : enterCusp;
            if (inCuspReverse && m.turnPhase != -1) {
                m.turnPhase = -1;
                m.currentSpeed = 0.0; // clean stop before shifting into reverse
            } else if (!inCuspReverse && m.turnPhase == -1) {
                m.turnPhase = 0;
                m.currentSpeed = 0.0; // clean stop before shifting into forward
            }
            if (absAlpha > 155.0) {
                // Target directly behind: reverse straight along back tangent
                cuspReverse = true;
                double revYaw = wrapDeg(fwdDesiredYaw + 180.0);
                double revErr = wrapDeg(revYaw - m.headingYaw);
                effectiveTargetSteer = Math.max(-MAX_STEER_DEG, Math.min(MAX_STEER_DEG, -revErr * 0.6));
                targetSpd = Math.min(0.18, Math.max(0.10, dist * 0.25));
            } else if (inCuspReverse) {
                // Hold reverse cusp with hysteresis until nose aligns outside minimum turning circle (zero ping-pong!)
                cuspReverse = true;
                effectiveTargetSteer = -side * MAX_STEER_DEG;
                targetSpd = Math.min(0.20, Math.max(0.12, desiredSpeed * 0.5));
            } else {
                double effDist = Math.max(1.5, dist);
                double kappa = (2.0 * Math.sin(Math.toRadians(fwdAlpha))) / effDist;
                double rawSteer = Math.toDegrees(Math.atan(WHEELBASE * kappa));
                effectiveTargetSteer = Math.max(-MAX_STEER_DEG, Math.min(MAX_STEER_DEG, rawSteer));
                targetSpd = Math.min(desiredSpeed, Math.max(0.08, dist * 0.45));
                if (absAlpha > 35.0) targetSpd = Math.min(targetSpd, 0.20);
            }
        } else {
            double desiredYaw = reverse ? wrapDeg(fwdDesiredYaw + 180.0) : fwdDesiredYaw;
            double alpha = wrapDeg(desiredYaw - m.headingYaw);
            double effDist = Math.max(1.5, dist);
            double kappa = (2.0 * Math.sin(Math.toRadians(alpha))) / effDist;
            double rawSteer = Math.toDegrees(Math.atan(WHEELBASE * kappa));
            effectiveTargetSteer = Math.max(-MAX_STEER_DEG, Math.min(MAX_STEER_DEG, reverse ? -rawSteer : rawSteer));
            targetSpd = Math.min(desiredSpeed, Math.max(0.08, dist * 0.45));
            if (Math.abs(alpha) > 35.0) {
                targetSpd = Math.min(targetSpd, 0.22);
            }
        }

        double steerDelta = Math.max(-STEER_RATE_DEG_PER_TICK, Math.min(STEER_RATE_DEG_PER_TICK, effectiveTargetSteer - m.steerAngleDeg));
        m.steerAngleDeg += steerDelta;
        return integrateRk2Ackermann(m, targetSpd, reverse || cuspReverse);
    }

    private static double integrateRk2Ackermann(
            LogisticsStore.ConvoyMissionRecord m,
            double targetSpd,
            boolean reverse
    ) {
        if (m.currentSpeed < targetSpd) {
            m.currentSpeed = Math.min(targetSpd, m.currentSpeed + ACCEL_PER_TICK);
        } else {
            m.currentSpeed = Math.max(targetSpd, m.currentSpeed - BRAKE_PER_TICK);
        }

        double signedMove = reverse ? -m.currentSpeed : m.currentSpeed;
        double steerRad = Math.toRadians(m.steerAngleDeg);
        double dYawRad = (signedMove / WHEELBASE) * Math.tan(steerRad);
        double midYawRad = Math.toRadians(m.headingYaw) + 0.5 * dYawRad;
        m.x += -Math.sin(midYawRad) * signedMove;
        m.z += Math.cos(midYawRad) * signedMove;
        m.headingYaw = wrapDeg(m.headingYaw + Math.toDegrees(dYawRad));
        m.distSinceJunction += Math.abs(signedMove);
        return Math.abs(signedMove);
    }

    /**
     * Pure-Pursuit lookahead point selector with overshoot-plane advancement (retained for compatibility).
     */
    public static double[] pickLookaheadAndAdvance(LogisticsStore.ConvoyMissionRecord m, double lookaheadDist) {
        if (m == null || m.waypoints.isEmpty()) {
            return null;
        }
        while (m.wpIdx < m.waypoints.size() - 1) {
            double[] cur = m.waypoints.get(m.wpIdx);
            double dist = Math.hypot(cur[0] - m.x, cur[2] - m.z);
            boolean passedPlane = false;
            if (m.wpIdx > 0 && dist <= 6.5) {
                double[] prev = m.waypoints.get(m.wpIdx - 1);
                double sx = cur[0] - prev[0];
                double sz = cur[2] - prev[2];
                double px = m.x - cur[0];
                double pz = m.z - cur[2];
                if (sx * sx + sz * sz > 1e-4 && (sx * px + sz * pz) >= -0.25) {
                    passedPlane = true;
                }
            }
            if (dist <= 3.0 || passedPlane) {
                m.wpIdx++;
            } else {
                break;
            }
        }
        if (m.wpIdx >= m.waypoints.size()) {
            m.wpIdx = m.waypoints.size() - 1;
        }
        double[] target = m.waypoints.get(m.wpIdx);
        double accum = Math.hypot(target[0] - m.x, target[2] - m.z);
        if (accum >= lookaheadDist || m.wpIdx >= m.waypoints.size() - 1) {
            return new double[]{target[0], target[1], target[2], target.length >= 4 ? target[3] : 1.0};
        }
        double prevX = target[0];
        double prevY = target[1];
        double prevZ = target[2];
        double tier = target.length >= 4 ? target[3] : 1.0;
        for (int i = m.wpIdx + 1; i < m.waypoints.size(); i++) {
            double[] nxt = m.waypoints.get(i);
            double segLen = Math.hypot(nxt[0] - prevX, nxt[2] - prevZ);
            if (accum + segLen >= lookaheadDist && segLen > 1e-4) {
                double t = Math.max(0.0, Math.min(1.0, (lookaheadDist - accum) / segLen));
                return new double[]{
                        prevX + (nxt[0] - prevX) * t,
                        prevY + (nxt[1] - prevY) * t,
                        prevZ + (nxt[2] - prevZ) * t,
                        tier
                };
            }
            accum += segLen;
            prevX = nxt[0];
            prevY = nxt[1];
            prevZ = nxt[2];
            if (nxt.length >= 4) tier = nxt[3];
        }
        return new double[]{prevX, prevY, prevZ, tier};
    }

    /**
     * Off-chunk pure-Java virtual transit along the exact same ConvoySplinePath arc-length LUT
     * and velocity profile used in physical mode (1:1 virtual-to-physical handoff parity).
     */
    public static VirtualStepResult advanceVirtualAlongSpline(
            LogisticsStore.ConvoyMissionRecord m,
            ConvoySplinePath path,
            LogisticsConfig cfg,
            int ticks
    ) {
        if (m == null || path == null || path.isEmpty()) {
            return new VirtualStepResult(true, 0.0);
        }
        double totalLen = path.totalLength();
        if (m.splineS >= totalLen - 0.1) {
            ConvoySplinePath.Sample end = path.sampleAtS(totalLen);
            m.x = end.x();
            m.y = end.y();
            m.z = end.z();
            m.headingYaw = end.tangentYawDeg();
            m.currentSpeed = 0.0;
            m.steerAngleDeg = 0.0;
            return new VirtualStepResult(true, 0.0);
        }

        double totalMoved = 0.0;
        for (int t = 0; t < Math.max(1, ticks); t++) {
            ConvoySplinePath.Sample cur = path.sampleAtS(m.splineS);
            double spd = cur.maxSpeed();
            if (cfg != null && cur.roadTier() == 0) {
                spd = Math.min(spd, cfg.convoyHqSpeed());
            } else if (cfg != null) {
                spd = Math.min(spd, 1.60 * cfg.convoySpeedForRoadTier(cur.roadTier()));
            }
            spd = Math.max(0.10, spd);
            double nextS = Math.min(totalLen, m.splineS + spd);
            double moved = nextS - m.splineS;
            m.splineS = nextS;
            totalMoved += moved;
            m.distSinceJunction += moved;

            ConvoySplinePath.Sample nxt = path.sampleAtS(nextS);
            m.x = nxt.x();
            m.y = nxt.y();
            m.z = nxt.z();
            m.headingYaw = nxt.tangentYawDeg();
            m.currentSpeed = spd;
            m.steerAngleDeg = Math.toDegrees(Math.atan(WHEELBASE * nxt.curvature()));
            if (!m.waypoints.isEmpty() && totalLen > 1e-4) {
                m.wpIdx = Math.max(0, Math.min(m.waypoints.size() - 1,
                        (int) Math.round((m.splineS / totalLen) * (m.waypoints.size() - 1))));
            }
            if (m.splineS >= totalLen - 0.05) {
                m.currentSpeed = 0.0;
                m.steerAngleDeg = 0.0;
                return new VirtualStepResult(true, totalMoved);
            }
        }
        return new VirtualStepResult(m.splineS >= totalLen - 0.05, totalMoved);
    }

    /**
     * Legacy off-chunk pure-Java virtual transit along raw waypoints (retained for unit test compatibility).
     */
    public static VirtualStepResult advanceVirtualAlongWaypoints(
            LogisticsStore.ConvoyMissionRecord m,
            LogisticsConfig cfg,
            int ticks
    ) {
        if (m == null || m.waypoints.isEmpty() || m.wpIdx >= m.waypoints.size()) {
            return new VirtualStepResult(true, 0.0);
        }
        double totalMoved = 0.0;
        for (int t = 0; t < Math.max(1, ticks); t++) {
            if (m.wpIdx >= m.waypoints.size()) {
                return new VirtualStepResult(true, totalMoved);
            }
            double[] wp = m.waypoints.get(m.wpIdx);
            int tier = wp.length >= 4 ? (int) Math.round(wp[3]) : 1;
            double spd = (m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN)
                    ? cfg.convoyHqSpeed()
                    : cfg.convoySpeedForRoadTier(tier);

            double dx = wp[0] - m.x;
            double dz = wp[2] - m.z;
            double dist = Math.hypot(dx, dz);
            if (dist <= Math.max(0.75, spd)) {
                m.x = wp[0];
                m.y = wp[1];
                m.z = wp[2];
                totalMoved += dist;
                m.distSinceJunction += dist;
                m.wpIdx++;
                if (m.wpIdx >= m.waypoints.size()) {
                    m.currentSpeed = 0.0;
                    return new VirtualStepResult(true, totalMoved);
                }
            } else {
                double ux = dx / dist;
                double uz = dz / dist;
                m.x += ux * spd;
                m.z += uz * spd;
                m.y = wp[1];
                m.headingYaw = wrapDeg(Math.toDegrees(Math.atan2(-ux, uz)));
                m.currentSpeed = spd;
                m.steerAngleDeg = 0.0;
                totalMoved += spd;
                m.distSinceJunction += spd;
            }
        }
        return new VirtualStepResult(m.wpIdx >= m.waypoints.size(), totalMoved);
    }

    public static double wrapDeg(double deg) {
        double d = deg % 360.0;
        if (d > 180.0) d -= 360.0;
        if (d < -180.0) d += 360.0;
        return d;
    }
}
