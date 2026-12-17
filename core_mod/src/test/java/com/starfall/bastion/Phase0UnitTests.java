package com.starfall.bastion;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.DownedLogic;
import com.starfall.bastion.core.RulePredicates;
import com.starfall.bastion.core.SitePlanner;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.DawnSnapshot;
import com.starfall.bastion.state.DawnSnapshotRingBuffer;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.LedgerState;
import com.starfall.bastion.state.TerrainMode;
import com.starfall.bastion.util.TextNormalizer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class Phase0UnitTests {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testLedgerConservation();
        testDawnSnapshotRingBuffer();
        testSitePlannerBoundsAcrossSeeds();
        testDownedLogicFullLifecycle();
        testRulePredicatesAndConfigReload();
        testEnumsAndTextNormalizer();
        System.out.println("[UNIT_PASS] All " + passed + " Phase 0 pure-Java unit checks passed.");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Unit assertion failed: " + msg);
        }
        passed++;
    }

    private static void testLedgerConservation() {
        LedgerState ledger = new LedgerState();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        check(ledger.ensurePlayerInitialized(p1, 120L), "init p1");
        check(!ledger.ensurePlayerInitialized(p1, 999L), "idempotent init p1");
        check(ledger.ensurePlayerInitialized(p2, 120L), "init p2");
        check(ledger.totalCreditsInSystem() == 240L, "initial sum 240");

        check(!ledger.grantCredits(p1, 0L), "reject zero grant");
        check(!ledger.grantCredits(p1, -10L), "reject negative grant");
        check(ledger.grantCredits(p1, 80L), "grant p1 +80");
        check(ledger.getCredits(p1) == 200L, "p1 balance 200");

        check(!ledger.transferCredits(p1, p1, 10L), "reject self-transfer");
        check(!ledger.transferCredits(p1, p2, 500L), "reject overdraft transfer");
        check(ledger.transferCredits(p1, p2, 50L), "transfer 50 p1->p2");
        check(ledger.getCredits(p1) == 150L && ledger.getCredits(p2) == 170L, "post-transfer balances");
        check(ledger.totalCreditsInSystem() == 320L, "conservation across transfer");

        check(ledger.depositToTreasury(p1, 100L), "deposit 100 to treasury");
        check(ledger.getTeamTreasuryCredits() == 100L && ledger.getCredits(p1) == 50L, "treasury deposit check");
        check(ledger.withdrawFromTreasury(p2, 40L), "withdraw 40 from treasury");
        check(!ledger.withdrawFromTreasury(p2, 999L), "reject treasury overdraft");
        check(ledger.totalCreditsInSystem() == 320L, "conservation across treasury");

        check(!ledger.grantCredits(p1, Long.MAX_VALUE), "reject overflow");
        check(ledger.grantTechCores(5L), "grant tech cores");
        check(!ledger.spendTechCores(6L), "reject tech core overdraft");
        check(ledger.spendTechCores(2L) && ledger.getTeamTechCores() == 3L, "spend tech cores");

        Map<UUID, Long> snap = ledger.snapshotPlayerCredits();
        ledger.spendCredits(p2, 10L);
        ledger.restoreExact(snap, 60L, 3L);
        check(ledger.getCredits(p2) == 210L && ledger.getTeamTreasuryCredits() == 60L, "restoreExact check");
    }

    private static void testDawnSnapshotRingBuffer() {
        DawnSnapshotRingBuffer buf = new DawnSnapshotRingBuffer(3);
        UUID p1 = UUID.randomUUID();
        for (int day = 1; day <= 5; day++) {
            Map<UUID, Long> credits = new LinkedHashMap<>();
            credits.put(p1, 100L * day);
            Map<UUID, byte[]> nbts = new LinkedHashMap<>();
            byte[] payload = ("day" + day).getBytes(StandardCharsets.UTF_8);
            nbts.put(p1, payload);
            DawnSnapshot snap = new DawnSnapshot(day, (day - 1L) * 24000L, 1000, 1000, 50L, day, credits, nbts, List.of());
            // Mutate caller buffers to confirm defensive copy
            credits.put(p1, 999999L);
            payload[0] = 'X';
            buf.push(snap);
        }
        check(buf.size() == 3, "ring buffer capped at 3");
        check(buf.findDay(1) == null && buf.findDay(2) == null, "days 1-2 evicted");
        check(buf.findDay(3) != null && buf.latest().dayNumber() == 5, "days 3..5 retained");
        check(buf.latest().playerCredits().get(p1) == 500L, "deep copy credits isolation");
        check(new String(buf.latest().copyPlayerNbt(p1), StandardCharsets.UTF_8).equals("day5"), "deep copy bytes isolation");

        // Idempotent replace for same day
        buf.push(new DawnSnapshot(5, 96000L, 800, 1000, 99L, 5L, Map.of(p1, 777L), Map.of(), List.of()));
        check(buf.size() == 3 && buf.latest().playerCredits().get(p1) == 777L, "same-day idempotent push");

        // Late-joiner withPlayerSnapshot does not overwrite existing player's dawn state
        UUID pLate = UUID.randomUUID();
        DawnSnapshot enrolled = buf.latest().withPlayerSnapshot(pLate, 120L, "late".getBytes(StandardCharsets.UTF_8));
        check(enrolled.playerCredits().get(p1) == 777L && enrolled.playerCredits().get(pLate) == 120L, "withPlayerSnapshot preserves existing and adds late joiner");
    }

    private static void testSitePlannerBoundsAcrossSeeds() {
        long[] seeds = {20260101L, 42L, 99999L, -123456789L, 0L, 7777777L};
        for (long seed : seeds) {
            for (TerrainMode mode : TerrainMode.values()) {
                for (int nonce = 0; nonce <= 5; nonce++) {
                    SitePlanner.PlannedCoordinates c = SitePlanner.planCoordinates(seed, nonce, mode, 2200, 3000);
                    double dist = Math.hypot(c.citadelX() - c.hqX(), c.citadelZ() - c.hqZ());
                    check(dist >= 2200.0 && dist <= 3000.0, "citadel distance in [2200..3000] for seed=" + seed + " got " + dist);
                }
            }
        }
        SitePlanner.PlannedCoordinates r1 = SitePlanner.planCoordinates(20260101L, 1, TerrainMode.PLAINS, 2200, 3000);
        SitePlanner.PlannedCoordinates r2 = SitePlanner.planCoordinates(20260101L, 2, TerrainMode.PLAINS, 2200, 3000);
        check(r1.hqX() != r2.hqX() || r1.hqZ() != r2.hqZ(), "reroll changes coordinates");
        SitePlanner.PlannedCoordinates eq = SitePlanner.planCoordinates(42L, 0, TerrainMode.PLAINS, 2200, 2200);
        double eqDist = Math.hypot(eq.citadelX() - eq.hqX(), eq.citadelZ() - eq.hqZ());
        check(eqDist >= 2199.0 && eqDist <= 2201.0, "narrow lo==hi bounds clamp cleanly");
    }

    private static void testDownedLogicFullLifecycle() {
        DownedLogic logic = new DownedLogic();
        UUID w1 = UUID.randomUUID();
        UUID w2 = UUID.randomUUID();
        UUID rescuer = UUID.randomUUID();

        check(logic.enterDowned(w1, 1500, 10, 65, 10), "enter downed w1");
        check(!logic.enterDowned(w1, 1500, 10, 65, 10), "reject duplicate downed");
        check(logic.isDowned(w1), "w1 is downed");

        // Carry toggle & single-carrier invariant
        check(logic.toggleCarry(rescuer, w1), "carry w1");
        check(logic.isBeingCarried(w1), "w1 being carried");
        check(!logic.toggleCarry(w1, w2), "downed player cannot carry");
        check(logic.toggleCarry(rescuer, w1), "drop w1");
        check(!logic.isBeingCarried(w1), "w1 dropped");

        // 5-step 0-cost revive
        for (int i = 0; i < 4; i++) {
            check(!logic.advanceRevive(w1, 0.2f), "partial revive step " + i);
        }
        check(logic.advanceRevive(w1, 0.2f), "revive complete at 100%");
        check(!logic.isDowned(w1), "w1 no longer downed");

        // Self-revive injector + cooldown
        check(logic.enterDowned(w1, 1500, 0, 65, 0), "re-down w1");
        check(logic.trySelfRevive(w1, 1000L, 3600L), "self-revive succeeds");
        check(!logic.isDowned(w1), "w1 cleared after self-revive");
        check(logic.enterDowned(w1, 1500, 0, 65, 0), "re-down w1 during cooldown");
        check(!logic.trySelfRevive(w1, 2000L, 3600L), "self-revive rejected on cooldown");
        check(logic.remainingSelfReviveCooldownTicks(w1, 2000L) == 2600L, "remaining cooldown ticks");

        // Bleedout timer expiry
        check(logic.enterDowned(w2, 3, 5, 65, 5), "enter w2 3-tick bleed");
        check(logic.tickDowned(w2) == DownedLogic.TickOutcome.STILL_DOWNED, "tick 1");
        check(logic.tickDowned(w2) == DownedLogic.TickOutcome.STILL_DOWNED, "tick 2");
        check(logic.tickDowned(w2) == DownedLogic.TickOutcome.BLEEDOUT_EXPIRED, "tick 3 expires");
    }

    private static void testRulePredicatesAndConfigReload() throws Exception {
        StarfallConfig.Snapshot def = StarfallConfig.defaults();
        var rf = def.recipeFilters();
        check(RulePredicates.isRecipeBlocked("create:mechanical_press", "create:mechanical_press", rf), "create blocked");
        check(RulePredicates.isRecipeBlocked("createbigcannons:cannon", "createbigcannons:steel_cannon_barrel", rf), "cbc blocked");
        check(RulePredicates.isRecipeBlocked("superbwarfare:craft_a_10a", "superbwarfare:a_10a", rf), "a_10a jet blocked");
        check(!RulePredicates.isRecipeBlocked("superbwarfare:craft_ah_6", "superbwarfare:ah_6", rf), "ah_6 heli allowed");
        check(!RulePredicates.isRecipeBlocked("mffs:projector", "mffs:projector", rf), "mffs projector allowlisted");
        check(RulePredicates.isRecipeBlocked("mffs:other_gizmo", "mffs:other_gizmo", rf), "mffs non-allowlisted blocked");
        check(RulePredicates.isPlayerItemBlocked("createbigcannons:autocannon", rf), "player item cbc blocked");
        check(!RulePredicates.isPlayerItemBlocked("starfall_bastion:repair_hammer", rf), "repair hammer allowed");

        var sp = def.spawns();
        check(RulePredicates.shouldSuppressSpawn("minecraft:cow", "CREATURE", "NATURAL", false, false, sp), "cow natural suppressed");
        check(!RulePredicates.shouldSuppressSpawn("minecraft:cow", "CREATURE", "SPAWN_EGG", false, false, sp), "cow spawn_egg allowed");
        check(!RulePredicates.shouldSuppressSpawn("minecraft:villager", "MISC", "NATURAL", false, false, sp), "villager exempt");
        check(!RulePredicates.shouldSuppressSpawn("minecraft:zombie", "MONSTER", "NATURAL", true, false, sp), "zombie active allowed");
        check(RulePredicates.shouldSuppressSpawn("minecraft:zombie", "MONSTER", "NATURAL", true, true, sp), "zombie paused suppressed");

        Path tmpCfg = Files.createTempDirectory("starfall_cfg_test");
        try {
            var r1 = StarfallConfig.reload(tmpCfg);
            check(r1.ok(), "initial reload creates defaults");
            Path coreJson = tmpCfg.resolve("core.json");
            String modJson = Files.readString(coreJson, StandardCharsets.UTF_8).replace("1000", "1500");
            Files.writeString(coreJson, modJson, StandardCharsets.UTF_8);
            var r2 = StarfallConfig.reload(tmpCfg);
            check(r2.ok() && StarfallConfig.get().core().coreMaxHp() == 1500, "hot reload updates coreMaxHp");

            Files.writeString(coreJson, "{ malformed", StandardCharsets.UTF_8);
            var r3 = StarfallConfig.reload(tmpCfg);
            check(!r3.ok() && StarfallConfig.get().core().coreMaxHp() == 1500, "malformed JSON preserves previous snapshot");

            // Non-array type mismatch in recipe_filters.json must fail reload & keep previous filters
            Files.writeString(coreJson, Files.readString(coreJson, StandardCharsets.UTF_8).replace("{ malformed", "{}"), StandardCharsets.UTF_8);
            Path rfJson = tmpCfg.resolve("recipe_filters.json");
            String origRf = Files.readString(rfJson, StandardCharsets.UTF_8);
            Files.writeString(rfJson, "{\"blockedNamespaces\": \"create\"}", StandardCharsets.UTF_8);
            var r4 = StarfallConfig.reload(tmpCfg);
            check(!r4.ok() && StarfallConfig.get().recipeFilters().blockedNamespaces().contains("create"),
                    "type mismatch preserves previous recipe filter rules");
            Files.writeString(rfJson, "{\"allowlistedOutputRegexByNamespace\": \"bad\"}", StandardCharsets.UTF_8);
            var r5 = StarfallConfig.reload(tmpCfg);
            check(!r5.ok() && !StarfallConfig.get().recipeFilters().allowlistedOutputByNsCompiled().isEmpty(),
                    "non-object allowlist preserves previous rules");
            Files.writeString(rfJson, origRf, StandardCharsets.UTF_8);

            Path spJson = tmpCfg.resolve("spawns.json");
            String origSp = Files.readString(spJson, StandardCharsets.UTF_8);
            Files.writeString(spJson, "{\"suppressVanillaPassiveAnimals\": \"invalid\"}", StandardCharsets.UTF_8);
            var r6 = StarfallConfig.reload(tmpCfg);
            check(!r6.ok() && StarfallConfig.get().spawns().suppressVanillaPassiveAnimals(),
                    "non-boolean spawn flag preserves previous rules");
            Files.writeString(spJson, origSp, StandardCharsets.UTF_8);

            // Strict JSON number/string/positive-multiplier checks
            String origCore2 = Files.readString(coreJson, StandardCharsets.UTF_8);
            Files.writeString(coreJson, "{\"startingCredits\": \"120\"}", StandardCharsets.UTF_8);
            var r7 = StarfallConfig.reload(tmpCfg);
            check(!r7.ok() && StarfallConfig.get().core().coreMaxHp() == 1500, "stringified int rejected");

            Files.writeString(coreJson, "{\"difficulties\": {\"standard\": {\"mobHpMult\": -1.0}}}", StandardCharsets.UTF_8);
            var r8 = StarfallConfig.reload(tmpCfg);
            check(!r8.ok() && StarfallConfig.get().core().difficulties().get("standard").mobHpMult() > 0.0,
                    "negative difficulty multiplier rejected");
            Files.writeString(coreJson, origCore2, StandardCharsets.UTF_8);

            Files.writeString(rfJson, "{\"blockedNamespaces\": [123]}", StandardCharsets.UTF_8);
            var r9 = StarfallConfig.reload(tmpCfg);
            check(!r9.ok() && StarfallConfig.get().recipeFilters().blockedNamespaces().contains("create"),
                    "non-string array element rejected");

            Files.writeString(rfJson, "{\"allowlistedOutputRegexByNamespace\": {\"mffs\": 123}}", StandardCharsets.UTF_8);
            var r10 = StarfallConfig.reload(tmpCfg);
            check(!r10.ok() && !StarfallConfig.get().recipeFilters().allowlistedOutputByNsCompiled().isEmpty(),
                    "non-string allowlist value rejected");
            Files.writeString(rfJson, origRf, StandardCharsets.UTF_8);
        } finally {
            StarfallConfig.setForTest(def);
        }
    }

    private static void testEnumsAndTextNormalizer() {
        check(CampaignPhase.fromId("ACTIVE") == CampaignPhase.ACTIVE, "phase enum");
        check(DifficultyId.parseStrict("apocalypse") == DifficultyId.APOCALYPSE, "diff enum");
        check(DifficultyId.parseStrict("invalid") == null, "diff strict null");
        check(TerrainMode.parseStrict("sea") == TerrainMode.SEA, "terrain enum");
        check(TextNormalizer.normalizeTypedChar('\uFF0F', "") == '/', "fullwidth slash");
        check(TextNormalizer.normalizeInsertedText("\uFF0F\uFF53\uFF54\uFF41\uFF52\uFF46\uFF41\uFF4C\uFF4C\u3000\uFF11\uFF12", "").equals("/starfall 12"), "fullwidth command");
    }
}
