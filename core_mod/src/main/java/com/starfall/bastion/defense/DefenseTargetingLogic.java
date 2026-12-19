package com.starfall.bastion.defense;

import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java targeting, ammo-reserve, MFFS HP/collapse, smart minefield, and helipad billing logic
 * for Phase 4. Shared by runtime services, future Phase 6 night/air raids, and 1-second unit tests.
 */
public final class DefenseTargetingLogic {
    public record TargetCandidate(
            String id,
            double x,
            double y,
            double z,
            double hp,
            boolean isHostile,
            boolean isFriendly,
            boolean isAirborne,
            double distanceSq
    ) {}

    public enum TaczAmmoStatus {
        OFFLINE_POWER,
        INFINITE_HQ,
        INFINITE_OUTPOST_SUPPLIED,
        STARVED_RESERVE_FIRING,
        STARVED_DEPLETED
    }

    public record MffsTickResult(int newHp, boolean collapsed, boolean physicalFieldWanted) {}

    public record MffsAbsorbResult(int absorbed, int remainingDamage, int newHp, boolean collapsedNow) {}

    public record MineTickDecision(boolean triggerDetonate, boolean startedRearm, boolean rearmedNow) {}

    public record HelipadBillingResult(
            boolean refuelFree,
            boolean repairAllowed,
            long repairCharged,
            boolean rearmAllowed,
            long rearmCharged,
            long remainingTreasury,
            boolean insufficientFunds
    ) {}

    private DefenseTargetingLogic() {}

    /**
     * Strict zero-friendly-fire unified target selector for CBC turrets, TaCZ turrets, and Phase 6 raids.
     */
    public static TargetCandidate selectBestTarget(
            List<TargetCandidate> candidates,
            DefenseStore.TurretFireMode mode,
            boolean requireAirborneOnly,
            double mountY,
            double aaMinHeightAboveMount,
            double maxRange
    ) {
        if (candidates == null || candidates.isEmpty() || maxRange <= 0.0) return null;
        double maxR2 = maxRange * maxRange;
        DefenseStore.TurretFireMode safeMode = mode == null ? DefenseStore.TurretFireMode.BALANCED : mode;

        return candidates.stream()
                .filter(c -> c != null && c.isHostile() && !c.isFriendly())
                .filter(c -> c.distanceSq() <= maxR2)
                .filter(c -> !requireAirborneOnly || c.isAirborne() || (c.y() - mountY) >= aaMinHeightAboveMount)
                .max(Comparator.comparingDouble(c -> scoreCandidate(c, safeMode, mountY, aaMinHeightAboveMount)))
                .orElse(null);
    }

    public static double scoreCandidate(
            TargetCandidate c,
            DefenseStore.TurretFireMode mode,
            double mountY,
            double aaMinHeightAboveMount
    ) {
        double distBonus = Math.max(0.0, 150.0 - Math.sqrt(Math.max(0.0, c.distanceSq())));
        double score = 100.0 + distBonus * 0.5;
        if (mode == DefenseStore.TurretFireMode.AA) {
            if (c.isAirborne() || (c.y() - mountY) >= aaMinHeightAboveMount) {
                score += 250.0;
            }
        } else if (mode == DefenseStore.TurretFireMode.AP) {
            score += Math.min(300.0, Math.max(0.0, c.hp()) * 3.0);
        }
        return score;
    }

    /**
     * Evaluates a TaCZ turret's ammo regime from HQ grid power and Phase 3 outpost isStarved() state.
     */
    public static TaczAmmoStatus evaluateTaczAmmo(
            DefenseStore.TaczTurretRecord turret,
            boolean gridPowered,
            boolean outpostStarved,
            int reserveMaxShots
    ) {
        if (turret == null || !turret.active || !gridPowered) {
            return TaczAmmoStatus.OFFLINE_POWER;
        }
        boolean isHq = turret.ownerZone == null || turret.ownerZone.isBlank() || "hq".equalsIgnoreCase(turret.ownerZone);
        if (isHq) {
            turret.lastStarvedState = false;
            return TaczAmmoStatus.INFINITE_HQ;
        }
        if (!outpostStarved) {
            if (turret.lastStarvedState || turret.starvedReserveShotsRemaining < reserveMaxShots) {
                turret.starvedReserveShotsRemaining = Math.max(1, reserveMaxShots);
            }
            turret.lastStarvedState = false;
            return TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED;
        }
        // Transition into starved state initializes reserve to configured cap if previously supplied
        if (!turret.lastStarvedState) {
            turret.starvedReserveShotsRemaining = Math.max(0, reserveMaxShots);
            turret.lastStarvedState = true;
        }
        return turret.starvedReserveShotsRemaining > 0
                ? TaczAmmoStatus.STARVED_RESERVE_FIRING
                : TaczAmmoStatus.STARVED_DEPLETED;
    }

    public static boolean consumeTaczShot(DefenseStore.TaczTurretRecord turret, TaczAmmoStatus status) {
        if (turret == null) return false;
        if (status == TaczAmmoStatus.INFINITE_HQ || status == TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED) {
            turret.shotsFired++;
            return true;
        }
        if (status == TaczAmmoStatus.STARVED_RESERVE_FIRING && turret.starvedReserveShotsRemaining > 0) {
            turret.starvedReserveShotsRemaining--;
            turret.shotsFired++;
            return true;
        }
        return false;
    }

    public static MffsTickResult stepMffsShield(
            DefenseStore.MffsShieldState mffs,
            DefenseConfig cfg,
            boolean mffsPowered,
            int dtTicks
    ) {
        mffs.shieldMaxHp = Math.max(100, cfg.mffsMaxHp(mffs.tier));
        mffs.shieldHp = Math.max(0, Math.min(mffs.shieldMaxHp, mffs.shieldHp));
        if (!mffs.enabled || !mffsPowered) {
            mffs.fieldPhysicallyActive = false;
            return new MffsTickResult(mffs.shieldHp, mffs.collapsed, false);
        }
        if (dtTicks > 0 && mffs.shieldHp < mffs.shieldMaxHp) {
            int regenPerSec = Math.max(0, cfg.mffsRegenPerSecond(mffs.tier));
            int gain = (int) Math.round(regenPerSec * (dtTicks / 20.0));
            if (gain == 0 && regenPerSec > 0) gain = 1;
            mffs.shieldHp = Math.min(mffs.shieldMaxHp, mffs.shieldHp + gain);
        }
        int restartFloor = Math.max(1, (int) Math.ceil(mffs.shieldMaxHp * cfg.mffsRestartThresholdRatio()));
        if (mffs.collapsed && mffs.shieldHp >= restartFloor) {
            mffs.collapsed = false;
        }
        boolean wantActive = !mffs.collapsed && mffs.shieldHp > 0;
        mffs.fieldPhysicallyActive = wantActive;
        return new MffsTickResult(mffs.shieldHp, mffs.collapsed, wantActive);
    }

    public static MffsAbsorbResult absorbMffsDamage(DefenseStore.MffsShieldState mffs, int damage) {
        int dmg = Math.max(0, damage);
        if (dmg == 0 || !mffs.enabled || !mffs.fieldPhysicallyActive || mffs.collapsed || mffs.shieldHp <= 0) {
            return new MffsAbsorbResult(0, dmg, mffs.shieldHp, false);
        }
        int absorbed = Math.min(mffs.shieldHp, dmg);
        mffs.shieldHp -= absorbed;
        mffs.totalAbsorbedDamage += absorbed;
        boolean collapsedNow = false;
        if (mffs.shieldHp <= 0) {
            mffs.collapsed = true;
            mffs.fieldPhysicallyActive = false;
            collapsedNow = true;
        }
        return new MffsAbsorbResult(absorbed, dmg - absorbed, mffs.shieldHp, collapsedNow);
    }

    /**
     * HQ smart minefield state step:
     * - Armed mines detonate on hostile presence EVEN during blackout (final shot).
     * - Rearm timer ONLY ticks down and re-arms while HQ grid is online.
     */
    public static MineTickDecision stepMineNode(
            DefenseStore.MinefieldNode node,
            DefenseConfig cfg,
            boolean gridOnline,
            boolean hostileInTriggerRadius,
            int dtTicks
    ) {
        if (node.armed) {
            if (hostileInTriggerRadius) {
                node.armed = false;
                node.rearmTicksRemaining = Math.max(20, cfg.minefieldRearmSeconds() * 20);
                node.triggeredCount++;
                return new MineTickDecision(true, true, false);
            }
            return new MineTickDecision(false, false, false);
        }
        if (gridOnline && dtTicks > 0) {
            node.rearmTicksRemaining = Math.max(0, node.rearmTicksRemaining - dtTicks);
            if (node.rearmTicksRemaining == 0) {
                node.armed = true;
                return new MineTickDecision(false, false, true);
            }
        }
        return new MineTickDecision(false, false, false);
    }

    /**
     * Helipad service billing:
     * - Refuel / FE charge is ALWAYS free while powered.
     * - Repair and onboard weapon rearm deduct small credit fees from team treasury independently.
     */
    public static HelipadBillingResult computeHelipadBilling(
            boolean needsRefuel,
            boolean needsRepair,
            boolean needsRearm,
            long treasuryCredits,
            DefenseConfig cfg
    ) {
        long bal = Math.max(0L, treasuryCredits);
        boolean insufficient = false;

        boolean repairOk = false;
        long repairFee = 0L;
        if (needsRepair) {
            long cost = Math.max(0L, cfg.helipadRepairCreditsCost());
            if (bal >= cost) {
                bal -= cost;
                repairOk = true;
                repairFee = cost;
            } else {
                insufficient = true;
            }
        }

        boolean rearmOk = false;
        long rearmFee = 0L;
        if (needsRearm) {
            long cost = Math.max(0L, cfg.helipadRearmCreditsCost());
            if (bal >= cost) {
                bal -= cost;
                rearmOk = true;
                rearmFee = cost;
            } else {
                insufficient = true;
            }
        }

        return new HelipadBillingResult(needsRefuel, repairOk, repairFee, rearmOk, rearmFee, bal, insufficient);
    }
}
