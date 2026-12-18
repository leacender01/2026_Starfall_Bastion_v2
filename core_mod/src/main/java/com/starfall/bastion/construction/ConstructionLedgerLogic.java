package com.starfall.bastion.construction;

import com.starfall.bastion.state.LedgerState;

import java.util.UUID;

/**
 * Pure-Java conservation-enforced ledger math for Phase 2 construction, repairs, and salvage.
 * Guarantees:
 * - Personal credits spent first; remainder auto-drawn from team treasury only if combined total suffices.
 * - Repair spending NEVER inflates a site's refundable PaidCost.
 * - Any salvage refund is strictly bounded by PaidCost (zero resource dupe exploit).
 */
public final class ConstructionLedgerLogic {
    public record PaidCost(long credits, int alloy, long techCores, String crateItemId, long treasuryCredits) {
        public static final PaidCost ZERO = new PaidCost(0L, 0, 0L, "", 0L);

        public PaidCost(long credits, int alloy, long techCores, String crateItemId) {
            this(credits, alloy, techCores, crateItemId, 0L);
        }
    }

    public record CreditSplitPlan(boolean affordable, long fromPersonal, long fromTreasury, long shortfall) {}

    public record RefundResult(long credits, int alloy, String crateItemId, boolean fullGrace, long treasuryCredits) {
        public RefundResult(long credits, int alloy, String crateItemId, boolean fullGrace) {
            this(credits, alloy, crateItemId, fullGrace, 0L);
        }
    }

    private ConstructionLedgerLogic() {}

    public static CreditSplitPlan planCreditSplit(long personalBalance, long treasuryBalance, long requiredCredits) {
        if (requiredCredits <= 0L) {
            return new CreditSplitPlan(true, 0L, 0L, 0L);
        }
        long p = Math.max(0L, personalBalance);
        long t = Math.max(0L, treasuryBalance);
        long total = p > Long.MAX_VALUE - t ? Long.MAX_VALUE : p + t;
        if (total < requiredCredits) {
            return new CreditSplitPlan(false, 0L, 0L, requiredCredits - total);
        }
        long fromPersonal = Math.min(p, requiredCredits);
        long fromTreasury = requiredCredits - fromPersonal;
        return new CreditSplitPlan(true, fromPersonal, fromTreasury, 0L);
    }

    public static boolean executeCreditSplit(LedgerState ledger, UUID playerUuid, long requiredCredits) {
        CreditSplitPlan executed = executeCreditSplitDetailed(ledger, playerUuid, requiredCredits);
        return executed != null;
    }

    public static CreditSplitPlan executeCreditSplitDetailed(LedgerState ledger, UUID playerUuid, long requiredCredits) {
        if (requiredCredits <= 0L) return new CreditSplitPlan(true, 0L, 0L, 0L);
        if (ledger == null || playerUuid == null) return null;
        CreditSplitPlan plan = planCreditSplit(ledger.getCredits(playerUuid), ledger.getTeamTreasuryCredits(), requiredCredits);
        if (!plan.affordable()) return null;

        // Atomic two-source deduction: validate both before mutating
        if (plan.fromPersonal() > 0L && !ledger.spendCredits(playerUuid, plan.fromPersonal())) {
            return null;
        }
        if (plan.fromTreasury() > 0L) {
            if (!withdrawTreasuryDirect(ledger, playerUuid, plan.fromTreasury())) {
                if (plan.fromPersonal() > 0L) {
                    ledger.grantCredits(playerUuid, plan.fromPersonal());
                }
                return null;
            }
        }
        return plan;
    }

    public static void rollbackCreditSplit(LedgerState ledger, UUID playerUuid, CreditSplitPlan plan) {
        if (ledger == null || plan == null) return;
        if (plan.fromPersonal() > 0L && playerUuid != null) {
            ledger.grantCredits(playerUuid, plan.fromPersonal());
        }
        if (plan.fromTreasury() > 0L) {
            ledger.grantTeamTreasuryCredits(plan.fromTreasury());
        }
    }

    private static boolean withdrawTreasuryDirect(LedgerState ledger, UUID playerUuid, long amount) {
        if (amount <= 0L) return true;
        if (ledger.getTeamTreasuryCredits() < amount) return false;
        if (!ledger.withdrawFromTreasury(playerUuid, amount)) return false;
        return ledger.spendCredits(playerUuid, amount);
    }

    public static RefundResult computeSalvageRefund(
            PaidCost paid,
            boolean completed,
            double integrityRatio,
            long elapsedSecondsSinceComplete,
            ConstructionConfig cfg
    ) {
        if (paid == null) {
            return new RefundResult(0L, 0, "", false);
        }
        double clampedIntegrity = Math.max(0.0, Math.min(1.0, Double.isFinite(integrityRatio) ? integrityRatio : 0.0));
        int graceSec = cfg != null ? cfg.hammer().salvageGraceSeconds() : 60;
        double postRatio = cfg != null ? cfg.hammer().salvagePostGraceRatio() : 0.75;

        long totalPaid = Math.max(0L, paid.credits());
        long treasPaid = Math.min(totalPaid, Math.max(0L, paid.treasuryCredits()));
        long personalPaid = totalPaid - treasPaid;

        boolean withinGrace = (clampedIntegrity >= 0.999)
                && (!completed || (elapsedSecondsSinceComplete >= 0L && elapsedSecondsSinceComplete <= graceSec));
        if (withinGrace) {
            return new RefundResult(
                    personalPaid,
                    Math.max(0, paid.alloy()),
                    paid.crateItemId() == null ? "" : paid.crateItemId(),
                    true,
                    treasPaid
            );
        }

        double mult = Math.max(0.0, Math.min(1.0, clampedIntegrity * postRatio));
        long refTotal = Math.min(totalPaid, (long) Math.floor(totalPaid * mult));
        long refTreasury = Math.min(treasPaid, (long) Math.floor(treasPaid * mult));
        long refPersonal = Math.max(0L, refTotal - refTreasury);
        int refAlloy = Math.min(Math.max(0, paid.alloy()), (int) Math.floor(Math.max(0, paid.alloy()) * mult));
        // Heavy crate item is returned intact only if >= 75% integrity; otherwise return 0 crate (no infinite crate dupe)
        String crateRet = (paid.crateItemId() != null && !paid.crateItemId().isBlank() && clampedIntegrity >= 0.75)
                ? paid.crateItemId()
                : "";
        return new RefundResult(refPersonal, refAlloy, crateRet, false, refTreasury);
    }

    public static int computeAlloyCost(int blockCount, ConstructionConfig.LineWallStyle style) {
        if (style == null || style.alloyPerNBlocks() <= 0 || style.alloyBlocksInterval() <= 0 || blockCount <= 0) {
            return 0;
        }
        return (blockCount / style.alloyBlocksInterval()) * style.alloyPerNBlocks();
    }
}
