package com.starfall.bastion.companion;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.construction.ConstructionLedgerLogic;
import com.starfall.bastion.logistics.HqAStarPlanner;
import com.starfall.bastion.state.LedgerState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-Java decision, conservation-enforced billing, smart refill, convoy yielding,
 * HQ gate centerline alignment, cover scoring, rescuer selection, and safe merchant anchoring
 * for Phase 5. Zero Minecraft imports.
 */
public final class CompanionTacticsLogic {
    public record HireValidationResult(boolean ok, String reason, long creditsCost, int alloyCost, int ownerCount, int ownerCap, int globalCount, int globalCap) {}

    public record BillingResult(
            boolean ok,
            String reason,
            boolean teamSplit,
            long personalCreditsPaid,
            long treasuryCreditsPaid,
            int alloyPaid,
            long techCoresPaid
    ) {
        public ConstructionLedgerLogic.CreditSplitPlan asCreditPlan() {
            return new ConstructionLedgerLogic.CreditSplitPlan(ok, personalCreditsPaid, treasuryCreditsPaid, 0L);
        }
    }

    public record RefillLine(String kind, String itemId, String ammoId, int missingCount, long creditsCost) {}

    public record SmartRefillPlan(
            List<RefillLine> lines,
            long totalCreditsCost,
            int requiredNewSlots
    ) {
        public boolean isEmpty() {
            return lines.isEmpty() || totalCreditsCost <= 0L;
        }
    }

    public record MovingTruck(double x, double y, double z, double dirX, double dirZ, double speed) {}

    public record YieldDecision(boolean shouldYield, double targetX, double targetZ, double lateralOffset) {}

    public record GateWaypoint(boolean needsGateTransit, String gateId, double x, double y, double z) {}

    public record TargetCandidate(
            String id,
            double x,
            double y,
            double z,
            double hp,
            double maxHp,
            double armor,
            boolean isHostile,
            boolean isFriendly,
            boolean hasLineOfSight
    ) {}

    public record DownedPlayerInfo(UUID uuid, double x, double y, double z) {}

    public record CompanionRescuerInfo(String companionId, UUID ownerUuid, boolean isMedic, double x, double y, double z) {}

    public record RescueAssignment(String companionId, UUID downedPlayerUuid, int reviveSeconds, float healTargetRatio, float nonMedicHealHp, boolean isMedic) {}

    public record SafeAnchor(int x, int y, int z, float yaw) {}

    private CompanionTacticsLogic() {}

    // --- 1. Companion Hiring Validation (Independent Per-Player Cap + Personal-Only Billing) ---

    public static HireValidationResult validateHire(
            CompanionConfig cfg,
            CompanionAndMerchantStore store,
            UUID ownerUuid,
            String roleId,
            int barracksTier,
            long personalCredits,
            int inventoryAlloy
    ) {
        if (cfg == null || store == null || ownerUuid == null) {
            return new HireValidationResult(false, "系統狀態無效", 0, 0, 0, 0, 0, 0);
        }
        CompanionConfig.RoleDef role = cfg.role(roleId);
        if (role == null) {
            return new HireValidationResult(false, "未知兵種：" + roleId, 0, 0, 0, 0, 0, 0);
        }
        int ownerCount = store.countAliveByOwner(ownerUuid);
        int ownerCap = cfg.perPlayerCap(barracksTier);
        int globalCount = store.countAliveGlobal();
        int globalCap = cfg.globalMaxCompanions();

        if (barracksTier < role.minBarracksTier()) {
            return new HireValidationResult(false, "需要兵營 T" + role.minBarracksTier() + " 以上才能招募 " + role.label(),
                    role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
        }
        if (ownerCount >= ownerCap) {
            return new HireValidationResult(false, "個人小隊已達上限 (" + ownerCount + "/" + ownerCap + ")，升級兵營可擴編",
                    role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
        }
        if (globalCount >= globalCap) {
            return new HireValidationResult(false, "全服隨從總數已達 20-TPS 硬上限 (" + globalCount + "/" + globalCap + ")",
                    role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
        }
        if (personalCredits < role.creditsCost()) {
            return new HireValidationResult(false, "個人信用幣不足（招募隨從僅扣個人帳戶）：需要 " + role.creditsCost() + "，持有 " + personalCredits,
                    role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
        }
        if (inventoryAlloy < role.alloyCost()) {
            return new HireValidationResult(false, "背包精煉合金錠不足：需要 " + role.alloyCost() + "，持有 " + inventoryAlloy,
                    role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
        }
        return new HireValidationResult(true, "ok", role.creditsCost(), role.alloyCost(), ownerCount, ownerCap, globalCount, globalCap);
    }

    // --- 2. Atomic Three-Resource Merchant Billing (personal vs team_split) ---

    public static BillingResult executeMerchantBilling(
            LedgerState ledger,
            UUID playerUuid,
            boolean teamSplit,
            long creditsCost,
            int alloyCost,
            int inventoryAlloyAvailable,
            long techCoresCost
    ) {
        if (ledger == null || playerUuid == null) {
            return new BillingResult(false, "帳本無效", teamSplit, 0, 0, 0, 0);
        }
        long cCost = Math.max(0L, creditsCost);
        int aCost = Math.max(0, alloyCost);
        long tCost = Math.max(0L, techCoresCost);

        if (inventoryAlloyAvailable < aCost) {
            return new BillingResult(false, "背包精煉合金錠不足（需要 " + aCost + "，持有 " + inventoryAlloyAvailable + "）",
                    teamSplit, 0, 0, 0, 0);
        }
        if (ledger.getTeamTechCores() < tCost) {
            return new BillingResult(false, "團隊科技核心不足（需要 " + tCost + "，持有 " + ledger.getTeamTechCores() + "）",
                    teamSplit, 0, 0, 0, 0);
        }

        long paidPersonal = 0L;
        long paidTreasury = 0L;
        if (cCost > 0L) {
            if (teamSplit) {
                ConstructionLedgerLogic.CreditSplitPlan plan = ConstructionLedgerLogic.executeCreditSplitDetailed(ledger, playerUuid, cCost);
                if (plan == null) {
                    long p = ledger.getCredits(playerUuid);
                    long t = ledger.getTeamTreasuryCredits();
                    return new BillingResult(false, "信用幣不足（個人 " + p + " + 公庫 " + t + " < 需要 " + cCost + "）",
                            true, 0, 0, 0, 0);
                }
                paidPersonal = plan.fromPersonal();
                paidTreasury = plan.fromTreasury();
            } else {
                long p = ledger.getCredits(playerUuid);
                if (p < cCost || !ledger.spendCredits(playerUuid, cCost)) {
                    return new BillingResult(false, "個人信用幣不足（本項目僅扣個人帳戶）：需要 " + cCost + "，持有 " + p,
                            false, 0, 0, 0, 0);
                }
                paidPersonal = cCost;
            }
        }

        if (tCost > 0L && !ledger.spendTechCores(tCost)) {
            ConstructionLedgerLogic.rollbackCreditSplit(ledger, playerUuid,
                    new ConstructionLedgerLogic.CreditSplitPlan(true, paidPersonal, paidTreasury, 0L));
            return new BillingResult(false, "團隊科技核心扣款失敗", teamSplit, 0, 0, 0, 0);
        }

        return new BillingResult(true, "ok", teamSplit, paidPersonal, paidTreasury, aCost, tCost);
    }

    public static void rollbackMerchantBilling(LedgerState ledger, UUID playerUuid, BillingResult billed) {
        if (ledger == null || billed == null || !billed.ok()) return;
        ConstructionLedgerLogic.rollbackCreditSplit(ledger, playerUuid, billed.asCreditPlan());
        if (billed.techCoresPaid() > 0L) {
            ledger.grantTechCores(billed.techCoresPaid());
        }
    }

    // --- 3. Smart Ammo / Plate / Medkit Delta Refill (Personal Credits Only) ---

    public static int defaultAmmoMaxStack(String ammoId) {
        if (ammoId == null) return 60;
        return switch (ammoId.trim().toLowerCase(Locale.ROOT)) {
            case "tacz:rpg_rocket" -> 6;
            case "tacz:12g" -> 36;
            case "tacz:308" -> 48;
            default -> 60;
        };
    }

    public static SmartRefillPlan computeSmartRefillPlan(
            MerchantConfig.SmartRefillConfig cfg,
            Set<String> detectedGunAmmoIds,
            Map<String, Integer> ownedAmmoCounts,
            int ownedArmorPlates,
            int ownedMedkits,
            int freeInventorySlots
    ) {
        return computeSmartRefillPlan(cfg, detectedGunAmmoIds, ownedAmmoCounts, ownedArmorPlates, ownedMedkits, freeInventorySlots, Map.of());
    }

    public static SmartRefillPlan computeSmartRefillPlan(
            MerchantConfig.SmartRefillConfig cfg,
            Set<String> detectedGunAmmoIds,
            Map<String, Integer> ownedAmmoCounts,
            int ownedArmorPlates,
            int ownedMedkits,
            int freeInventorySlots,
            Map<String, Integer> ammoMaxStacks
    ) {
        return computeSmartRefillPlan(
                cfg, detectedGunAmmoIds, ownedAmmoCounts, ownedArmorPlates, ownedMedkits,
                freeInventorySlots, ammoMaxStacks, ownedAmmoCounts, ownedArmorPlates, ownedMedkits, 64, 16
        );
    }

    public static SmartRefillPlan computeSmartRefillPlan(
            MerchantConfig.SmartRefillConfig cfg,
            Set<String> detectedGunAmmoIds,
            Map<String, Integer> ownedAmmoCounts,
            int ownedArmorPlates,
            int ownedMedkits,
            int freeInventorySlots,
            Map<String, Integer> ammoMaxStacks,
            Map<String, Integer> mainInvAmmoCounts,
            int mainInvArmorPlates,
            int mainInvMedkits,
            int armorPlateMaxStack,
            int medkitMaxStack
    ) {
        if (cfg == null) return new SmartRefillPlan(List.of(), 0L, 0);
        List<RefillLine> lines = new ArrayList<>();
        long total = 0L;
        int slotsNeeded = 0;

        if (detectedGunAmmoIds != null) {
            List<String> sorted = detectedGunAmmoIds.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .distinct()
                    .sorted()
                    .toList();
            for (String ammoId : sorted) {
                MerchantConfig.CaliberRefillRule rule = cfg.ruleFor(ammoId);
                int have = ownedAmmoCounts == null ? 0 : Math.max(0, ownedAmmoCounts.getOrDefault(ammoId, 0));
                int haveMain = mainInvAmmoCounts == null ? 0 : Math.max(0, mainInvAmmoCounts.getOrDefault(ammoId, 0));
                int missing = Math.max(0, rule.targetRounds() - have);
                if (missing > 0) {
                    long cost = Math.max(1L, Math.round(Math.ceil(missing * rule.creditsPerRound())));
                    if (rule.creditsPerRound() <= 0.0) cost = 0L;
                    lines.add(new RefillLine("ammo", "tacz:ammo", ammoId, missing, cost));
                    total += cost;
                    int maxStack = (ammoMaxStacks != null && ammoMaxStacks.containsKey(ammoId))
                            ? Math.max(1, ammoMaxStacks.get(ammoId))
                            : defaultAmmoMaxStack(ammoId);
                    slotsNeeded += calcSlotsNeeded(haveMain, missing, maxStack);
                }
            }
        }

        int missingPlates = Math.max(0, cfg.armorPlateTargetCount() - Math.max(0, ownedArmorPlates));
        if (missingPlates > 0) {
            long cost = missingPlates * Math.max(0L, cfg.armorPlateCreditsEach());
            lines.add(new RefillLine("plate", "superbwarfare:armor_plate", "", missingPlates, cost));
            total += cost;
            slotsNeeded += calcSlotsNeeded(Math.max(0, mainInvArmorPlates), missingPlates, Math.max(1, armorPlateMaxStack));
        }

        int missingMeds = Math.max(0, cfg.medkitTargetCount() - Math.max(0, ownedMedkits));
        if (missingMeds > 0) {
            long cost = missingMeds * Math.max(0L, cfg.medkitCreditsEach());
            lines.add(new RefillLine("medkit", "superbwarfare:medical_kit", "", missingMeds, cost));
            total += cost;
            slotsNeeded += calcSlotsNeeded(Math.max(0, mainInvMedkits), missingMeds, Math.max(1, medkitMaxStack));
        }

        int effectiveSlots = Math.max(0, slotsNeeded);
        if (freeInventorySlots < 0) effectiveSlots = 0;
        return new SmartRefillPlan(List.copyOf(lines), total, effectiveSlots);
    }

    /**
     * Exact per-slot mergeable headroom overload (fixes multi-partial-stack false rejections in smart refill).
     */
    public static SmartRefillPlan computeSmartRefillPlanWithHeadroom(
            MerchantConfig.SmartRefillConfig cfg,
            Set<String> detectedGunAmmoIds,
            Map<String, Integer> ownedAmmoCounts,
            int ownedArmorPlates,
            int ownedMedkits,
            Map<String, Integer> ammoMaxStacks,
            Map<String, Integer> mainInvAmmoHeadroom,
            int mainInvPlateHeadroom,
            int mainInvMedkitHeadroom,
            int armorPlateMaxStack,
            int medkitMaxStack
    ) {
        if (cfg == null) return new SmartRefillPlan(List.of(), 0L, 0);
        List<RefillLine> lines = new ArrayList<>();
        long total = 0L;
        int slotsNeeded = 0;

        if (detectedGunAmmoIds != null) {
            List<String> sorted = detectedGunAmmoIds.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(s -> s.trim().toLowerCase(Locale.ROOT))
                    .distinct()
                    .sorted()
                    .toList();
            for (String ammoId : sorted) {
                MerchantConfig.CaliberRefillRule rule = cfg.ruleFor(ammoId);
                int have = ownedAmmoCounts == null ? 0 : Math.max(0, ownedAmmoCounts.getOrDefault(ammoId, 0));
                int missing = Math.max(0, rule.targetRounds() - have);
                if (missing > 0) {
                    long cost = Math.max(1L, Math.round(Math.ceil(missing * rule.creditsPerRound())));
                    if (rule.creditsPerRound() <= 0.0) cost = 0L;
                    lines.add(new RefillLine("ammo", "tacz:ammo", ammoId, missing, cost));
                    total += cost;
                    int maxStack = (ammoMaxStacks != null && ammoMaxStacks.containsKey(ammoId))
                            ? Math.max(1, ammoMaxStacks.get(ammoId))
                            : defaultAmmoMaxStack(ammoId);
                    int headroom = mainInvAmmoHeadroom == null ? 0 : Math.max(0, mainInvAmmoHeadroom.getOrDefault(ammoId, 0));
                    int overflow = Math.max(0, missing - headroom);
                    slotsNeeded += overflow == 0 ? 0 : (overflow + maxStack - 1) / maxStack;
                }
            }
        }

        int missingPlates = Math.max(0, cfg.armorPlateTargetCount() - Math.max(0, ownedArmorPlates));
        if (missingPlates > 0) {
            long cost = missingPlates * Math.max(0L, cfg.armorPlateCreditsEach());
            lines.add(new RefillLine("plate", "superbwarfare:armor_plate", "", missingPlates, cost));
            total += cost;
            int ms = Math.max(1, armorPlateMaxStack);
            int overflow = Math.max(0, missingPlates - Math.max(0, mainInvPlateHeadroom));
            slotsNeeded += overflow == 0 ? 0 : (overflow + ms - 1) / ms;
        }

        int missingMeds = Math.max(0, cfg.medkitTargetCount() - Math.max(0, ownedMedkits));
        if (missingMeds > 0) {
            long cost = missingMeds * Math.max(0L, cfg.medkitCreditsEach());
            lines.add(new RefillLine("medkit", "superbwarfare:medical_kit", "", missingMeds, cost));
            total += cost;
            int ms = Math.max(1, medkitMaxStack);
            int overflow = Math.max(0, missingMeds - Math.max(0, mainInvMedkitHeadroom));
            slotsNeeded += overflow == 0 ? 0 : (overflow + ms - 1) / ms;
        }

        return new SmartRefillPlan(List.copyOf(lines), total, Math.max(0, slotsNeeded));
    }

    private static int calcSlotsNeeded(int haveMain, int missing, int maxStack) {
        if (missing <= 0) return 0;
        int ms = Math.max(1, maxStack);
        if (haveMain <= 0) {
            return (missing + ms - 1) / ms;
        }
        int partialRem = (ms - (haveMain % ms)) % ms;
        int overflow = Math.max(0, missing - partialRem);
        return (overflow + ms - 1) / ms;
    }

    // --- 4. Supply Convoy Yielding (Avoid Blocking Phase 3 Convoy Trucks) ---

    public static YieldDecision evaluateConvoyYield(
            double compX,
            double compZ,
            List<MovingTruck> trucks,
            double forwardMeters,
            double lateralMeters,
            double proximityMeters
    ) {
        return evaluateConvoyYield(compX, Double.NaN, compZ, trucks, forwardMeters, lateralMeters, proximityMeters);
    }

    public static YieldDecision evaluateConvoyYield(
            double compX,
            double compY,
            double compZ,
            List<MovingTruck> trucks,
            double forwardMeters,
            double lateralMeters,
            double proximityMeters
    ) {
        if (trucks == null || trucks.isEmpty()) {
            return new YieldDecision(false, compX, compZ, 0.0);
        }
        MovingTruck closestDanger = null;
        double bestDistSq = Double.MAX_VALUE;
        double chosenSide = 1.0;
        double chosenLatOffset = 0.0;

        for (MovingTruck t : trucks) {
            if (t == null) continue;
            // Ignore parked trucks and trucks on different decks / overhead bridges
            if (t.speed() < 0.02) continue;
            if (Double.isFinite(compY) && Math.abs(t.y() - compY) > 4.0) continue;
            double dx = compX - t.x();
            double dz = compZ - t.z();
            double distSq = dx * dx + dz * dz;

            double len = Math.hypot(t.dirX(), t.dirZ());
            double fx = len > 1e-4 ? t.dirX() / len : 1.0;
            double fz = len > 1e-4 ? t.dirZ() / len : 0.0;
            // Right-hand perpendicular vector
            double rx = -fz;
            double rz = fx;

            double forwardProj = dx * fx + dz * fz;
            double lateralProj = dx * rx + dz * rz;
            boolean inForwardCone = forwardProj >= -2.5 && forwardProj <= forwardMeters
                    && Math.abs(lateralProj) <= lateralMeters;
            boolean tooClose = distSq <= proximityMeters * proximityMeters;

            if ((inForwardCone || tooClose) && distSq < bestDistSq) {
                bestDistSq = distSq;
                closestDanger = t;
                chosenSide = lateralProj >= 0.0 ? 1.0 : -1.0;
                chosenLatOffset = lateralMeters + 1.5 - Math.abs(lateralProj);
                if (chosenLatOffset < 2.5) chosenLatOffset = 2.5;
            }
        }

        if (closestDanger == null) {
            return new YieldDecision(false, compX, compZ, 0.0);
        }
        double len = Math.hypot(closestDanger.dirX(), closestDanger.dirZ());
        double fx = len > 1e-4 ? closestDanger.dirX() / len : 1.0;
        double fz = len > 1e-4 ? closestDanger.dirZ() / len : 0.0;
        double rx = -fz;
        double rz = fx;
        double tx = compX + rx * chosenSide * chosenLatOffset;
        double tz = compZ + rz * chosenSide * chosenLatOffset;
        return new YieldDecision(true, tx, tz, chosenSide * chosenLatOffset);
    }

    // --- 5. HQ 4-Gate Centerline Transit (Prevent Wall/MFFS Corner Snagging) ---

    public static GateWaypoint evaluateGateTransit(
            double compX,
            double compZ,
            double goalX,
            double goalZ,
            StructureRegistry reg
    ) {
        if (reg == null) return new GateWaypoint(false, "", goalX, 0.0, goalZ);
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) return new GateWaypoint(false, "", goalX, 0.0, goalZ);

        boolean compInside = compX >= hqs.minX() + 2 && compX <= hqs.maxX() - 2
                && compZ >= hqs.minZ() + 2 && compZ <= hqs.maxZ() - 2;
        boolean goalInside = goalX >= hqs.minX() + 2 && goalX <= hqs.maxX() - 2
                && goalZ >= hqs.minZ() + 2 && goalZ <= hqs.maxZ() - 2;

        if (compInside == goalInside) {
            return new GateWaypoint(false, "", goalX, 0.0, goalZ);
        }

        List<StructureRegistry.StructureEntry> gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE);
        if (gates.isEmpty()) {
            return new GateWaypoint(false, "", goalX, 0.0, goalZ);
        }

        StructureRegistry.StructureEntry bestGate = null;
        double bestCost = Double.MAX_VALUE;
        for (StructureRegistry.StructureEntry g : gates) {
            double gx = (g.minX() + g.maxX() + 1) * 0.5;
            double gz = (g.minZ() + g.maxZ() + 1) * 0.5;
            double cost = Math.hypot(compX - gx, compZ - gz) + Math.hypot(goalX - gx, goalZ - gz);
            if (cost < bestCost) {
                bestCost = cost;
                bestGate = g;
            }
        }
        if (bestGate == null) return new GateWaypoint(false, "", goalX, 0.0, goalZ);

        double gx = (bestGate.minX() + bestGate.maxX() + 1) * 0.5;
        double gz = (bestGate.minZ() + bestGate.maxZ() + 1) * 0.5;
        double gy = bestGate.minY() + 1.0;

        // Determine outward normal from HQ center to gate so we steer cleanly straight through the tunnel
        double ox = gx - hqs.hqX();
        double oz = gz - hqs.hqZ();
        double oLen = Math.hypot(ox, oz);
        if (oLen > 1e-4) {
            ox /= oLen;
            oz /= oLen;
        }
        double distToGateCenter = Math.hypot(compX - gx, compZ - gz);
        if (distToGateCenter > 3.5) {
            return new GateWaypoint(true, bestGate.id(), gx, gy, gz);
        }
        // Already inside gate span: push outward (or inward) cleanly along gate axis
        double pushDir = compInside ? 1.0 : -1.0;
        return new GateWaypoint(true, bestGate.id(), gx + ox * pushDir * 8.0, gy, gz + oz * pushDir * 8.0);
    }

    // --- 6. Target Selection & Role Priority (Strict Zero Friendly Fire) ---

    public static TargetCandidate selectCombatTarget(
            List<TargetCandidate> candidates,
            CompanionConfig.RoleDef role,
            double selfX,
            double selfY,
            double selfZ
    ) {
        if (candidates == null || candidates.isEmpty() || role == null) return null;
        double maxR2 = role.engageRange() * role.engageRange();
        double minAtSafe2 = role.isAntiTank() ? 64.0 : 0.0; // >=8m anti-self-blast safety for RPG

        return candidates.stream()
                .filter(c -> c != null && c.isHostile() && !c.isFriendly() && c.hasLineOfSight())
                .filter(c -> {
                    double dx = c.x() - selfX;
                    double dy = c.y() - selfY;
                    double dz = c.z() - selfZ;
                    double d2 = dx * dx + dy * dy + dz * dz;
                    return d2 <= maxR2 && d2 >= minAtSafe2;
                })
                .max(Comparator.comparingDouble(c -> scoreTarget(c, role, selfX, selfY, selfZ)))
                .orElse(null);
    }

    private static double scoreTarget(TargetCandidate c, CompanionConfig.RoleDef role, double sx, double sy, double sz) {
        double dist = Math.sqrt(Math.pow(c.x() - sx, 2) + Math.pow(c.y() - sy, 2) + Math.pow(c.z() - sz, 2));
        double score = 100.0;
        if (role.isAntiTank()) {
            score += (c.maxHp() * 1.5 + c.armor() * 4.0) * role.armorPriorityWeight();
            score -= dist * 0.4;
        } else if (role.isMarksman()) {
            score += c.maxHp() * 0.8 + dist * 1.1;
            if (dist < role.minPreferredRange()) score -= 60.0;
        } else {
            score += (role.engageRange() - dist) * 2.0 + c.armor() * role.armorPriorityWeight();
        }
        return score;
    }

    // --- 7. Downed Player Rescue Assignment (Medic 5s Priority, Non-Medic 10s Fallback) ---

    public static Map<String, RescueAssignment> assignRescuers(
            List<DownedPlayerInfo> downedPlayers,
            List<CompanionRescuerInfo> companions,
            CompanionConfig cfg
    ) {
        Map<String, RescueAssignment> out = new LinkedHashMap<>();
        if (downedPlayers == null || downedPlayers.isEmpty() || companions == null || companions.isEmpty() || cfg == null) {
            return out;
        }
        double maxR2 = cfg.rescueDetectRadius() * cfg.rescueDetectRadius();
        java.util.Set<String> assignedCompanions = new java.util.HashSet<>();
        for (DownedPlayerInfo dp : downedPlayers) {
            if (dp == null) continue;
            // First try unassigned medics within detect radius
            CompanionRescuerInfo bestMedic = null;
            double bestMedD2 = maxR2;
            CompanionRescuerInfo bestOther = null;
            double bestOtherD2 = maxR2;
            for (CompanionRescuerInfo c : companions) {
                if (c == null || assignedCompanions.contains(c.companionId())) continue;
                double d2 = sqDist(dp.x(), dp.y(), dp.z(), c.x(), c.y(), c.z());
                if (d2 > maxR2) continue;
                // Strong owner affinity bias
                double eff = (dp.uuid() != null && dp.uuid().equals(c.ownerUuid())) ? d2 * 0.7 : d2;
                if (c.isMedic()) {
                    if (eff < bestMedD2 || bestMedic == null) {
                        bestMedD2 = eff;
                        bestMedic = c;
                    }
                } else {
                    if (eff < bestOtherD2 || bestOther == null) {
                        bestOtherD2 = eff;
                        bestOther = c;
                    }
                }
            }
            if (bestMedic != null) {
                assignedCompanions.add(bestMedic.companionId());
                out.put(bestMedic.companionId(), new RescueAssignment(
                        bestMedic.companionId(),
                        dp.uuid(),
                        cfg.medicReviveSeconds(),
                        cfg.medicReviveHealRatio(),
                        cfg.nonMedicReviveHealHp(),
                        true
                ));
            } else if (bestOther != null) {
                assignedCompanions.add(bestOther.companionId());
                out.put(bestOther.companionId(), new RescueAssignment(
                        bestOther.companionId(),
                        dp.uuid(),
                        cfg.nonMedicReviveSeconds(),
                        0.0f,
                        cfg.nonMedicReviveHealHp(),
                        false
                ));
            }
        }
        return out;
    }

    // --- 8. Cover Position Scoring (Pure Geometry) ---

    public record CoverCandidate(int x, int y, int z, boolean hasHalfCoverTowardThreat, boolean solidFloor, boolean headroomClear) {}

    public static CoverCandidate selectBestCoverPos(
            List<CoverCandidate> candidates,
            double selfX, double selfZ,
            double threatX, double threatZ,
            double minPrefRange, double maxRange
    ) {
        if (candidates == null || candidates.isEmpty()) return null;
        CoverCandidate best = null;
        double bestScore = -1e9;
        for (CoverCandidate c : candidates) {
            if (c == null || !c.solidFloor() || !c.headroomClear()) continue;
            double dThreat = Math.hypot(c.x() + 0.5 - threatX, c.z() + 0.5 - threatZ);
            if (dThreat > maxRange) continue;
            double dSelf = Math.hypot(c.x() + 0.5 - selfX, c.z() + 0.5 - selfZ);
            double score = 0.0;
            if (c.hasHalfCoverTowardThreat()) score += 120.0;
            if (dThreat >= minPrefRange) score += 25.0;
            else score -= (minPrefRange - dThreat) * 5.0;
            score -= dSelf * 2.5;
            if (score > bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return best;
    }

    // --- 9. Safe Merchant Anchor Strictly Outside HQ Internal Roads ---

    public static SafeAnchor computeMerchantSafeAnchor(
            StructureRegistry.StructureEntry slot,
            Set<Long> blockedRoadCells2m,
            int fallbackBaseY
    ) {
        return computeMerchantSafeAnchor(slot, blockedRoadCells2m, fallbackBaseY, null, 0);
    }

    public static SafeAnchor computeMerchantSafeAnchor(
            StructureRegistry.StructureEntry slot,
            Set<Long> blockedRoadCells2m,
            int fallbackBaseY,
            StructureRegistry reg,
            int templateGroundY
    ) {
        if (slot == null) return new SafeAnchor(0, fallbackBaseY, 0, 0.0f);
        int cx = (slot.minX() + slot.maxX()) / 2;
        int cz = (slot.minZ() + slot.maxZ()) / 2;
        int y = slot.originY() > 0 ? slot.originY() + Math.max(0, templateGroundY) + 1 : fallbackBaseY;
        int[][] candidates = {
                {cx, slot.maxZ() + 2, 0},
                {cx + 4, slot.maxZ() + 2, 0},
                {cx - 4, slot.maxZ() + 2, 0},
                {cx, slot.minZ() - 2, 180},
                {cx + 4, slot.minZ() - 2, 180},
                {cx - 4, slot.minZ() - 2, 180},
                {slot.maxX() + 2, cz, -90},
                {slot.minX() - 2, cz, 90},
                {cx, slot.maxZ() + 5, 0},
                {cx, slot.minZ() - 5, 180},
                {slot.maxX() + 5, cz, -90},
                {slot.minX() - 5, cz, 90}
        };
        for (int[] cand : candidates) {
            if (isValidMerchantXZ(cand[0], cand[1], slot.id(), blockedRoadCells2m, reg)) {
                return new SafeAnchor(cand[0], y, cand[1], (float) cand[2]);
            }
        }
        for (int r = 6; r <= 18; r += 2) {
            int[][] ring = {
                    {slot.maxX() + r, cz, -90}, {slot.minX() - r, cz, 90},
                    {cx, slot.maxZ() + r, 0}, {cx, slot.minZ() - r, 180}
            };
            for (int[] cand : ring) {
                if (isValidMerchantXZ(cand[0], cand[1], slot.id(), blockedRoadCells2m, reg)) {
                    return new SafeAnchor(cand[0], y, cand[1], (float) cand[2]);
                }
            }
        }
        return new SafeAnchor(cx, y, slot.maxZ() + 2, 0.0f);
    }

    private static boolean isValidMerchantXZ(int x, int z, String selfSlotId, Set<Long> blockedRoadCells2m, StructureRegistry reg) {
        if (isNearBlockedRoadCell(x, z, blockedRoadCells2m)) return false;
        if (reg == null) return true;
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs != null) {
            if (x < hqs.minX() + 3 || x > hqs.maxX() - 3 || z < hqs.minZ() + 3 || z > hqs.maxZ() - 3) {
                return false;
            }
        }
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.id().equals(selfSlotId)) continue;
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT || e.kind() == StructureRegistry.StructureKind.HQ_BASTION) {
                if (e.containsXZ(x, z)) return false;
            }
        }
        return true;
    }

    private static boolean isNearBlockedRoadCell(int x, int z, Set<Long> blockedRoadCells2m) {
        if (blockedRoadCells2m == null || blockedRoadCells2m.isEmpty()) return false;
        // Match HqAStarPlanner.packGridCell(x, z) exact 2m even-world-coordinate packing
        for (int dx = -2; dx <= 2; dx += 2) {
            for (int dz = -2; dz <= 2; dz += 2) {
                long k = HqAStarPlanner.packGridCell(x + dx, z + dz);
                if (blockedRoadCells2m.contains(k)) return true;
            }
        }
        return false;
    }

    private static double sqDist(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = ax - bx, dy = ay - by, dz = az - bz;
        return dx * dx + dy * dy + dz * dz;
    }
}
