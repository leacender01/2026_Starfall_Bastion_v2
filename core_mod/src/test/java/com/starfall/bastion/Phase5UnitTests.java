package com.starfall.bastion;

import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.CompanionAndMerchantStore;
import com.starfall.bastion.companion.CompanionConfig;
import com.starfall.bastion.companion.CompanionTacticsLogic;
import com.starfall.bastion.companion.MerchantConfig;
import com.starfall.bastion.logistics.HqAStarPlanner;
import com.starfall.bastion.state.LedgerState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 1-second pure-Java unit test suite for Phase 5 companions, merchants, class rigs, and smart refill.
 */
public final class Phase5UnitTests {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Phase5UnitTest FAILED: " + msg);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testConfigsAndCaps();
        testIndependentHiringValidation();
        testAtomicMerchantBilling();
        testSmartRefillDeltaAndZeroOvercharge();
        testConvoyYieldGeometry();
        testGateTransitCenterline();
        testTargetSelectionAndZeroFriendlyFire();
        testRescuerPriorityAndCover();
        testMerchantSafeNonRoadAnchor();
        testStoreRoundTripAndDawnCodec();
        System.out.println("[Phase5UnitTests] PASS: " + passed + " assertions");
    }

    private static void testConfigsAndCaps() {
        CompanionConfig cc = CompanionConfig.defaults();
        check(cc.perPlayerCap(0) == 2, "T0 cap == 2");
        check(cc.perPlayerCap(1) == 3, "T1 cap == 3");
        check(cc.perPlayerCap(2) == 4, "T2 cap == 4");
        check(cc.perPlayerCap(3) == 5, "T3 cap == 5");
        check(cc.perPlayerCap(4) == 6, "T4 cap == 6");
        check(cc.perPlayerCap(5) == 6, "T5 cap == 6");
        check(cc.globalMaxCompanions() == 24, "global cap == 24");
        check(cc.roles().size() == 6, "6 companion roles");
        check(cc.role("rifleman").alloyCost() == 0, "basic rifleman pure credits");
        check(cc.role("sapper").alloyCost() == 0, "basic sapper pure credits");
        check(cc.role("at").alloyCost() > 0 && cc.role("at").isAntiTank(), "AT costs alloy");
        check(cc.role("medic").isMedic(), "medic flag");
        check(cc.role("marksman").isMarksman(), "marksman flag");

        MerchantConfig mc = MerchantConfig.defaults();
        check(mc.merchants().size() == 5, "5 merchants");
        check(mc.classes().size() == 6, "6 classes");
        check("starfall_bastion:rig_at".equals(mc.classRig("at").rigItemId()), "at rig id");
        check("starfall_bastion:rig_marksman".equals(mc.classRig("marksman").rigItemId()), "marksman rig id");
    }

    private static void testIndependentHiringValidation() {
        CompanionConfig cfg = CompanionConfig.defaults();
        CompanionAndMerchantStore store = new CompanionAndMerchantStore();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();

        // Fill A to T0 cap (2/2)
        for (int i = 0; i < 2; i++) {
            var r = new CompanionAndMerchantStore.CompanionRecord(store.allocateCompanionId());
            r.ownerUuid = a.toString();
            r.roleId = "rifleman";
            r.alive = true;
            store.putCompanion(r);
        }
        var aFail = CompanionTacticsLogic.validateHire(cfg, store, a, "rifleman", 0, 500, 10);
        check(!aFail.ok(), "player A blocked at 2/2");

        // Player B must still be allowed (independent cap: 0/2)
        var bOk = CompanionTacticsLogic.validateHire(cfg, store, b, "rifleman", 0, 500, 0);
        check(bOk.ok(), "player B allowed independently");

        // Alloy requirement check
        var noAlloy = CompanionTacticsLogic.validateHire(cfg, store, b, "at", 0, 500, 1);
        check(!noAlloy.ok(), "AT requires 3 alloy");

        // Global cap 24 check
        for (int i = 0; i < 22; i++) {
            var r = new CompanionAndMerchantStore.CompanionRecord(store.allocateCompanionId());
            r.ownerUuid = UUID.randomUUID().toString();
            r.roleId = "rifleman";
            r.alive = true;
            store.putCompanion(r);
        }
        var gFail = CompanionTacticsLogic.validateHire(cfg, store, b, "rifleman", 5, 500, 10);
        check(!gFail.ok(), "global 24 hard cap enforced");
    }

    private static void testAtomicMerchantBilling() {
        LedgerState ledger = new LedgerState();
        UUID p = UUID.randomUUID();
        ledger.grantCredits(p, 30L);
        ledger.grantTeamTreasuryCredits(200L);
        ledger.grantTechCores(1L);

        // Personal-only MUST refuse using treasury
        var pFail = CompanionTacticsLogic.executeMerchantBilling(ledger, p, false, 50L, 0, 0, 0L);
        check(!pFail.ok(), "personal billing refuses treasury");
        check(ledger.getCredits(p) == 30L && ledger.getTeamTreasuryCredits() == 200L, "zero partial deduction");

        // Team-split uses 30 personal + 20 treasury + 1 tech core
        var ok = CompanionTacticsLogic.executeMerchantBilling(ledger, p, true, 50L, 2, 5, 1L);
        check(ok.ok(), "team_split succeeds");
        check(ok.personalCreditsPaid() == 30L && ok.treasuryCreditsPaid() == 20L && ok.techCoresPaid() == 1L, "exact split");
        check(ledger.getCredits(p) == 0L && ledger.getTeamTreasuryCredits() == 180L && ledger.getTeamTechCores() == 0L, "balances updated");

        // Rollback restores all
        CompanionTacticsLogic.rollbackMerchantBilling(ledger, p, ok);
        check(ledger.getCredits(p) == 30L && ledger.getTeamTreasuryCredits() == 200L && ledger.getTeamTechCores() == 1L, "rollback exact");
    }

    private static void testSmartRefillDeltaAndZeroOvercharge() {
        MerchantConfig.SmartRefillConfig sr = MerchantConfig.defaults().smartRefill();
        var plan = CompanionTacticsLogic.computeSmartRefillPlan(
                sr,
                Set.of("tacz:556x45", "tacz:9mm"),
                Map.of("tacz:556x45", 50, "tacz:9mm", 128),
                4,
                2,
                5
        );
        // Should need 100 rounds of 5.56 (50 credits) + 2 armor plates (16 credits), 0 of 9mm, 0 medkits
        check(plan.lines().size() == 2, "only missing lines included");
        check(plan.totalCreditsCost() == 66L, "exact delta cost 50+16=66, got " + plan.totalCreditsCost());

        var full = CompanionTacticsLogic.computeSmartRefillPlan(
                sr, Set.of("tacz:556x45"), Map.of("tacz:556x45", 200), 10, 5, 5
        );
        check(full.isEmpty() && full.totalCreditsCost() == 0L, "zero overcharge when already full");

        // Regression R3 (MEDIUM-4): OFF_HAND reduces missing count, NOT main-inv partial-stack slot merge
        var offhandPlan = CompanionTacticsLogic.computeSmartRefillPlan(
                sr, Set.of("tacz:556x45"), Map.of("tacz:556x45", 30), 2, 0, 0,
                Map.of("tacz:556x45", 60), Map.of(), 0, 0, 64, 16
        );
        // 120 rounds of 5.56 into empty main inv = 2 slots + 2 plates (1 slot) + 2 medkits (1 slot) = 4 slots
        check(offhandPlan.requiredNewSlots() == 4, "offhand excluded from main-inv slot merge (expected 4, got " + offhandPlan.requiredNewSlots() + ")");

        // Medkit target > maxStack (20 with maxStack 16, 0 owned) must require 2 slots
        var bigMedCfg = new MerchantConfig.SmartRefillConfig(0, 0L, 20, 10L, 120, 0.5, Map.of());
        var bigMedPlan = CompanionTacticsLogic.computeSmartRefillPlan(
                bigMedCfg, Set.of(), Map.of(), 0, 0, 0, Map.of(), Map.of(), 0, 0, 64, 16
        );
        check(bigMedPlan.requiredNewSlots() == 2, "20 medkits with maxStack 16 require 2 slots, got " + bigMedPlan.requiredNewSlots());

        // Regression R4 (MEDIUM-3): 3 partial stacks of 20 5.56x45 (maxStack=60, target=150) => missing=90, headroom=120 => 0 new slots!
        var multiPartial = CompanionTacticsLogic.computeSmartRefillPlanWithHeadroom(
                sr, Set.of("tacz:556x45"), Map.of("tacz:556x45", 60), 6, 2,
                Map.of("tacz:556x45", 60), Map.of("tacz:556x45", 120), 0, 0, 64, 16
        );
        check(multiPartial.requiredNewSlots() == 0, "multi partial stacks headroom fits 90 rounds in 0 new slots, got " + multiPartial.requiredNewSlots());

        // Regression R5: OFF_HAND excluded from main-inv headroom in computeSmartRefillPlanWithHeadroom
        var offHeadroom = CompanionTacticsLogic.computeSmartRefillPlanWithHeadroom(
                sr, Set.of("tacz:556x45"), Map.of("tacz:556x45", 30), 6, 2,
                Map.of("tacz:556x45", 60), Map.of(), 0, 0, 64, 16
        );
        check(offHeadroom.requiredNewSlots() == 2, "offhand excluded from headroom => 120 rounds need 2 slots, got " + offHeadroom.requiredNewSlots());
    }

    private static void testConvoyYieldGeometry() {
        var truck = new CompanionTacticsLogic.MovingTruck(10.0, 64.0, 10.0, 1.0, 0.0, 0.4);
        var inFront = CompanionTacticsLogic.evaluateConvoyYield(16.0, 11.0, List.of(truck), 12.0, 4.0, 6.0);
        check(inFront.shouldYield(), "companion in front cone yields");
        check(inFront.targetZ() > 14.0, "yields laterally away from centerline (+Z)");

        var farAway = CompanionTacticsLogic.evaluateConvoyYield(50.0, 50.0, List.of(truck), 12.0, 4.0, 6.0);
        check(!farAway.shouldYield(), "far away companion does not yield");

        // Regression R2: parked truck (speed == 0) and overhead truck (dy > 4.0) do NOT trigger yield
        var parked = new CompanionTacticsLogic.MovingTruck(10.0, 64.0, 10.0, 1.0, 0.0, 0.0);
        var parkedRes = CompanionTacticsLogic.evaluateConvoyYield(16.0, 64.0, 11.0, List.of(parked), 12.0, 4.0, 6.0);
        check(!parkedRes.shouldYield(), "parked truck does not trigger yield");

        var overhead = new CompanionTacticsLogic.MovingTruck(10.0, 72.0, 10.0, 1.0, 0.0, 0.4);
        var overheadRes = CompanionTacticsLogic.evaluateConvoyYield(16.0, 64.0, 11.0, List.of(overhead), 12.0, 4.0, 6.0);
        check(!overheadRes.shouldYield(), "overhead truck (dy > 4.0) does not trigger yield");

        // Regression R5 (HIGH-1): Reversing truck projects yield cone BEHIND the truck (-X), not ahead (+X)
        var revTruck = new CompanionTacticsLogic.MovingTruck(10.0, 64.0, 10.0, -1.0, 0.0, 0.25);
        var behindRev = CompanionTacticsLogic.evaluateConvoyYield(4.0, 64.0, 11.0, List.of(revTruck), 12.0, 4.0, 6.0);
        var aheadRev = CompanionTacticsLogic.evaluateConvoyYield(18.0, 64.0, 11.0, List.of(revTruck), 12.0, 4.0, 6.0);
        check(behindRev.shouldYield() && !aheadRev.shouldYield(), "reversing truck yields behind rear bumper, not ahead of nose");
    }

    private static void testGateTransitCenterline() {
        StructureRegistry reg = new StructureRegistry();
        reg.setHqState(new StructureRegistry.HqCompoundState(0, 64, 0, "plains", 64, -50, -50, 50, 50, true, true, 100, 100, List.of()));
        reg.register(new StructureRegistry.StructureEntry(
                "gate_east", StructureRegistry.StructureKind.HQ_GATE, "base/gate_east_t1", "gate_east",
                1, 1, 50, 64, 0, 0, 46, 64, -4, 54, 75, 4, 46, -4, 54, 4,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        ));
        var gw = CompanionTacticsLogic.evaluateGateTransit(10.0, 5.0, 80.0, 5.0, reg);
        check(gw.needsGateTransit() && "gate_east".equals(gw.gateId()), "routes through gate_east");
        check(Math.abs(gw.z() - 0.5) <= 1.0, "aligns near gate centerline");

        var sameSide = CompanionTacticsLogic.evaluateGateTransit(10.0, 5.0, 20.0, 5.0, reg);
        check(!sameSide.needsGateTransit(), "same side does not detour");
    }

    private static void testTargetSelectionAndZeroFriendlyFire() {
        CompanionConfig cfg = CompanionConfig.defaults();
        var friendly = new CompanionTacticsLogic.TargetCandidate("f1", 10, 64, 0, 40, 40, 20, true, true, true);
        var weak = new CompanionTacticsLogic.TargetCandidate("z1", 15, 64, 0, 20, 20, 0, true, false, true);
        var heavy = new CompanionTacticsLogic.TargetCandidate("h1", 25, 64, 0, 150, 150, 12, true, false, true);
        var tooCloseAt = new CompanionTacticsLogic.TargetCandidate("c1", 4, 64, 0, 200, 200, 20, true, false, true);

        var atPick = CompanionTacticsLogic.selectCombatTarget(List.of(friendly, weak, heavy, tooCloseAt), cfg.role("at"), 0, 64, 0);
        check(atPick != null && "h1".equals(atPick.id()), "AT picks high-HP safe-dist target, skips friendly & <8m self-blast");

        var neverFriendly = CompanionTacticsLogic.selectCombatTarget(List.of(friendly), cfg.role("rifleman"), 0, 64, 0);
        check(neverFriendly == null, "never targets friendly");
    }

    private static void testRescuerPriorityAndCover() {
        CompanionConfig cfg = CompanionConfig.defaults();
        UUID owner = UUID.randomUUID();
        var downed = new CompanionTacticsLogic.DownedPlayerInfo(owner, 0, 64, 0);
        var rif = new CompanionTacticsLogic.CompanionRescuerInfo("grd_1", owner, false, 2, 64, 0);
        var med = new CompanionTacticsLogic.CompanionRescuerInfo("grd_2", owner, true, 12, 64, 0);

        var withMed = CompanionTacticsLogic.assignRescuers(List.of(downed), List.of(rif, med), cfg);
        check(withMed.size() == 1 && withMed.containsKey("grd_2") && withMed.get("grd_2").reviveSeconds() == 5,
                "medic takes priority at 5s");

        var noMed = CompanionTacticsLogic.assignRescuers(List.of(downed), List.of(rif), cfg);
        check(noMed.size() == 1 && noMed.containsKey("grd_1") && noMed.get("grd_1").reviveSeconds() == 10,
                "non-medic fallback at 10s when no medic nearby");

        // Regression R1 #9: 2 downed players with 1 medic + 1 rifleman -> BOTH get distinct assigned rescuers
        UUID owner2 = UUID.randomUUID();
        var downed2 = new CompanionTacticsLogic.DownedPlayerInfo(owner2, 1, 64, 0);
        var twoAssign = CompanionTacticsLogic.assignRescuers(List.of(downed, downed2), List.of(rif, med), cfg);
        check(twoAssign.size() == 2
                        && twoAssign.containsKey("grd_2") && twoAssign.containsKey("grd_1")
                        && owner.equals(twoAssign.get("grd_2").downedPlayerUuid())
                        && owner2.equals(twoAssign.get("grd_1").downedPlayerUuid()),
                "2 downed players receive distinct rescuers with exact downedPlayerUuid");

        // Regression R1 #7: 12g (36) and 308 (48) maxStack calculation
        check(CompanionTacticsLogic.defaultAmmoMaxStack("tacz:12g") == 36, "12g maxStack 36");
        check(CompanionTacticsLogic.defaultAmmoMaxStack("tacz:308") == 48, "308 maxStack 48");
        var sgPlan = CompanionTacticsLogic.computeSmartRefillPlan(
                MerchantConfig.defaults().smartRefill(), Set.of("tacz:12g"), Map.of(), 6, 2, 5);
        check(sgPlan.requiredNewSlots() == 2, "64 rounds of 12g (maxStack 36) requires 2 slots");

        var cOpen = new CompanionTacticsLogic.CoverCandidate(5, 64, 0, false, true, true);
        var cHalf = new CompanionTacticsLogic.CoverCandidate(6, 64, 1, true, true, true);
        var bestCover = CompanionTacticsLogic.selectBestCoverPos(List.of(cOpen, cHalf), 0, 0, 20, 0, 4, 34);
        check(bestCover != null && bestCover.hasHalfCoverTowardThreat(), "prefers half-cover spot");
    }

    private static void testMerchantSafeNonRoadAnchor() {
        var slot = new StructureRegistry.StructureEntry(
                "slot:arms_logistics", StructureRegistry.StructureKind.HQ_SLOT, "base/arms_logistics_t1", "arms_logistics",
                1, 1, 0, 64, 0, 0, 0, 64, 0, 20, 80, 16, 0, 0, 20, 16,
                StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
        );
        // Block the default south porch cell (10, 18) using exact HqAStarPlanner.packGridCell
        long blocked = HqAStarPlanner.packGridCell(10, 18);
        var anchor = CompanionTacticsLogic.computeMerchantSafeAnchor(slot, Set.of(blocked), 64);
        long chosen = HqAStarPlanner.packGridCell(anchor.x(), anchor.z());
        check(chosen != blocked, "merchant avoids blocked HQ road cell");
    }

    private static void testStoreRoundTripAndDawnCodec() throws Exception {
        CompanionAndMerchantStore s = new CompanionAndMerchantStore();
        var r = new CompanionAndMerchantStore.CompanionRecord(s.allocateCompanionId());
        r.ownerUuid = UUID.randomUUID().toString();
        r.roleId = "heavy";
        r.hp = 60.0f;
        r.ammoInMag = 42;
        s.putCompanion(r);
        var m = new CompanionAndMerchantStore.MerchantRecord("gunsmith", "arms_logistics");
        m.anchorX = 12.5;
        m.anchorY = 65.0;
        m.anchorZ = 22.5;
        s.putMerchant(m);
        var pc = s.getOrCreatePlayerClass(UUID.randomUUID());
        pc.classId = "marksman";

        byte[] raw = s.toCompressedBytes();
        CompanionAndMerchantStore s2 = new CompanionAndMerchantStore();
        s2.loadCompressedBytes(raw);
        check(s2.countAliveGlobal() == 1 && s2.getCompanion(r.id).ammoInMag == 42, "companion gzip round-trip");
        check(s2.getMerchant("gunsmith") != null && Math.abs(s2.getMerchant("gunsmith").anchorX - 12.5) < 0.01, "merchant gzip round-trip");
        check("marksman".equals(s2.getPlayerClass(UUID.fromString(pc.playerUuid)).classId), "player class gzip round-trip");

        Path tmp = Files.createTempDirectory("sf_p5_dawn");
        try {
            DawnDiffCodec.writePhase5DayBytesAndPrune(tmp, 1, raw, 2);
            DawnDiffCodec.writePhase5DayBytesAndPrune(tmp, 2, raw, 2);
            DawnDiffCodec.writePhase5DayBytesAndPrune(tmp, 3, raw, 2);
            check(DawnDiffCodec.readPhase5DayBytes(tmp, 1) == null, "day 1 pruned");
            check(DawnDiffCodec.readPhase5DayBytes(tmp, 3) != null, "day 3 retained");
        } finally {
            try (var st = Files.list(tmp)) {
                for (Path p : st.toList()) Files.deleteIfExists(p);
            }
            Files.deleteIfExists(tmp);
        }
    }
}
