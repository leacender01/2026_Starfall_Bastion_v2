package com.starfall.bastion.warfront;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java hot-reloadable configuration for Phase 6 (config/starfall/warfront.json).
 */
public final class WarfrontConfig {
    public record EnemyRoleDef(
            String roleId,
            String label,
            String gunId,
            String ammoId,
            double maxHp,
            double armor,
            double moveSpeed,
            double engageRange,
            double minPreferredRange,
            int magSize,
            int reloadTicks,
            int fireIntervalTicks,
            float bulletDamage,
            float bulletSpeed,
            float spreadDeg,
            int creditsReward,
            double techCoreChance
    ) {}

    public record ContractDef(
            String contractType,
            int tier,
            String label,
            int minBaseTier,
            int cooldownSeconds,
            int durationSeconds,
            long treasuryCredits,
            long personalCredits,
            long techCores
    ) {}

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final int maxActiveFriendlySquadUnits;
    private final int maxActiveFriendlySpearheadVehicles;
    private final int maxActiveEnemyUnits;
    private final int maxActiveEnemyVehicles;
    private final int aiTickSliceStride;
    private final double materializeRadius;
    private final double dematerializeRadius;
    private final double baseProgressWeight;
    private final double daysWeight;
    private final int daysScaleCap;
    private final Map<Integer, Integer> friendlySquadCapByBarracksTier;
    private final int friendlyWaveIntervalSeconds;
    private final int spearheadChargeSeconds;
    private final long spearheadBoostCreditsCost;
    private final int spearheadBoostAlloyCost;
    private final double laneHeatGainPerPlayerCombat;
    private final double laneHeatDecayPerMinute;
    private final double laneHeatLv2Threshold;
    private final double laneHeatLv3Threshold;
    private final double nightSurgeSpawnMult;
    private final double nightSurgeArmorBonusChance;
    private final int captureHoldSeconds;
    private final int enemyRecaptureSeconds;
    private final int postCaptureGraceSeconds;
    private final double contestRadius;
    private final double integrityDisableThreshold;
    private final double integrityRecoverThreshold;
    private final int defaultOutpostShellIntegrityBlocks;
    private final int defaultHqGateIntegrityBlocks;
    private final int defaultBarracksIntegrityBlocks;
    private final int ionStormBlackoutBaseSeconds;
    private final float acidRainDamagePerPulse;
    private final int acidRainIntervalTicks;
    private final double fogDetectRangeMult;
    private final double geomagneticShieldRegenMult;
    private final int mortarFireIntervalTicks;
    private final int mortarWarningTicks;
    private final double mortarBlastRadius;
    private final float mortarDamage;
    private final float breacherChargeDamage;
    private final Map<String, Integer> bloodMoonPeriodByDifficulty;
    private final Map<String, Map<String, Integer>> weatherWeightsByDifficulty;
    private final Map<String, EnemyRoleDef> enemyRoles;
    private final Map<String, ContractDef> contracts;

    public WarfrontConfig(
            int maxActiveFriendlySquadUnits,
            int maxActiveFriendlySpearheadVehicles,
            int maxActiveEnemyUnits,
            int maxActiveEnemyVehicles,
            int aiTickSliceStride,
            double materializeRadius,
            double dematerializeRadius,
            double baseProgressWeight,
            double daysWeight,
            int daysScaleCap,
            Map<Integer, Integer> friendlySquadCapByBarracksTier,
            int friendlyWaveIntervalSeconds,
            int spearheadChargeSeconds,
            long spearheadBoostCreditsCost,
            int spearheadBoostAlloyCost,
            double laneHeatGainPerPlayerCombat,
            double laneHeatDecayPerMinute,
            double laneHeatLv2Threshold,
            double laneHeatLv3Threshold,
            double nightSurgeSpawnMult,
            double nightSurgeArmorBonusChance,
            int captureHoldSeconds,
            int enemyRecaptureSeconds,
            int postCaptureGraceSeconds,
            double contestRadius,
            double integrityDisableThreshold,
            double integrityRecoverThreshold,
            int defaultOutpostShellIntegrityBlocks,
            int defaultHqGateIntegrityBlocks,
            int defaultBarracksIntegrityBlocks,
            int ionStormBlackoutBaseSeconds,
            float acidRainDamagePerPulse,
            int acidRainIntervalTicks,
            double fogDetectRangeMult,
            double geomagneticShieldRegenMult,
            int mortarFireIntervalTicks,
            int mortarWarningTicks,
            double mortarBlastRadius,
            float mortarDamage,
            float breacherChargeDamage,
            Map<String, Integer> bloodMoonPeriodByDifficulty,
            Map<String, Map<String, Integer>> weatherWeightsByDifficulty,
            Map<String, EnemyRoleDef> enemyRoles,
            Map<String, ContractDef> contracts
    ) {
        this.maxActiveFriendlySquadUnits = Math.max(4, Math.min(32, maxActiveFriendlySquadUnits));
        this.maxActiveFriendlySpearheadVehicles = Math.max(0, Math.min(4, maxActiveFriendlySpearheadVehicles));
        this.maxActiveEnemyUnits = Math.max(4, Math.min(48, maxActiveEnemyUnits));
        this.maxActiveEnemyVehicles = Math.max(0, Math.min(8, maxActiveEnemyVehicles));
        this.aiTickSliceStride = Math.max(1, Math.min(6, aiTickSliceStride));
        this.materializeRadius = Math.max(48.0, materializeRadius);
        this.dematerializeRadius = Math.max(this.materializeRadius + 16.0, dematerializeRadius);
        double wSum = Math.max(0.01, baseProgressWeight + daysWeight);
        this.baseProgressWeight = Math.max(0.0, baseProgressWeight / wSum);
        this.daysWeight = Math.max(0.0, daysWeight / wSum);
        this.daysScaleCap = Math.max(5, daysScaleCap);
        this.friendlySquadCapByBarracksTier = Collections.unmodifiableMap(new LinkedHashMap<>(friendlySquadCapByBarracksTier));
        this.friendlyWaveIntervalSeconds = Math.max(15, friendlyWaveIntervalSeconds);
        this.spearheadChargeSeconds = Math.max(30, spearheadChargeSeconds);
        this.spearheadBoostCreditsCost = Math.max(0L, spearheadBoostCreditsCost);
        this.spearheadBoostAlloyCost = Math.max(0, spearheadBoostAlloyCost);
        this.laneHeatGainPerPlayerCombat = Math.max(1.0, laneHeatGainPerPlayerCombat);
        this.laneHeatDecayPerMinute = Math.max(0.5, laneHeatDecayPerMinute);
        this.laneHeatLv2Threshold = Math.max(10.0, laneHeatLv2Threshold);
        this.laneHeatLv3Threshold = Math.max(this.laneHeatLv2Threshold + 10.0, laneHeatLv3Threshold);
        this.nightSurgeSpawnMult = Math.max(1.0, Math.min(3.0, nightSurgeSpawnMult));
        this.nightSurgeArmorBonusChance = Math.max(0.0, Math.min(1.0, nightSurgeArmorBonusChance));
        this.captureHoldSeconds = Math.max(5, captureHoldSeconds);
        this.enemyRecaptureSeconds = Math.max(5, enemyRecaptureSeconds);
        this.postCaptureGraceSeconds = Math.max(0, postCaptureGraceSeconds);
        this.contestRadius = Math.max(10.0, contestRadius);
        this.integrityDisableThreshold = Math.max(0.1, Math.min(0.7, integrityDisableThreshold));
        this.integrityRecoverThreshold = Math.max(this.integrityDisableThreshold + 0.1, Math.min(1.0, integrityRecoverThreshold));
        this.defaultOutpostShellIntegrityBlocks = Math.max(8, defaultOutpostShellIntegrityBlocks);
        this.defaultHqGateIntegrityBlocks = Math.max(8, defaultHqGateIntegrityBlocks);
        this.defaultBarracksIntegrityBlocks = Math.max(8, defaultBarracksIntegrityBlocks);
        this.ionStormBlackoutBaseSeconds = Math.max(10, ionStormBlackoutBaseSeconds);
        this.acidRainDamagePerPulse = Math.max(0.5f, acidRainDamagePerPulse);
        this.acidRainIntervalTicks = Math.max(20, acidRainIntervalTicks);
        this.fogDetectRangeMult = Math.max(0.25, Math.min(1.0, fogDetectRangeMult));
        this.geomagneticShieldRegenMult = Math.max(0.1, Math.min(1.0, geomagneticShieldRegenMult));
        this.mortarFireIntervalTicks = Math.max(40, mortarFireIntervalTicks);
        this.mortarWarningTicks = Math.max(20, mortarWarningTicks);
        this.mortarBlastRadius = Math.max(1.5, Math.min(7.0, mortarBlastRadius));
        this.mortarDamage = Math.max(2.0f, mortarDamage);
        this.breacherChargeDamage = Math.max(4.0f, breacherChargeDamage);
        this.bloodMoonPeriodByDifficulty = Collections.unmodifiableMap(new LinkedHashMap<>(bloodMoonPeriodByDifficulty));
        Map<String, Map<String, Integer>> wc = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Integer>> e : weatherWeightsByDifficulty.entrySet()) {
            wc.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(e.getValue())));
        }
        this.weatherWeightsByDifficulty = Collections.unmodifiableMap(wc);
        this.enemyRoles = Collections.unmodifiableMap(new LinkedHashMap<>(enemyRoles));
        this.contracts = Collections.unmodifiableMap(new LinkedHashMap<>(contracts));
    }

    public int maxActiveFriendlySquadUnits() { return maxActiveFriendlySquadUnits; }
    public int maxActiveFriendlySpearheadVehicles() { return maxActiveFriendlySpearheadVehicles; }
    public int maxActiveEnemyUnits() { return maxActiveEnemyUnits; }
    public int maxActiveEnemyVehicles() { return maxActiveEnemyVehicles; }
    public int aiTickSliceStride() { return aiTickSliceStride; }
    public double materializeRadius() { return materializeRadius; }
    public double dematerializeRadius() { return dematerializeRadius; }
    public double baseProgressWeight() { return baseProgressWeight; }
    public double daysWeight() { return daysWeight; }
    public int daysScaleCap() { return daysScaleCap; }
    public Map<Integer, Integer> friendlySquadCapByBarracksTier() { return friendlySquadCapByBarracksTier; }
    public int friendlyWaveIntervalSeconds() { return friendlyWaveIntervalSeconds; }
    public int spearheadChargeSeconds() { return spearheadChargeSeconds; }
    public long spearheadBoostCreditsCost() { return spearheadBoostCreditsCost; }
    public int spearheadBoostAlloyCost() { return spearheadBoostAlloyCost; }
    public double laneHeatGainPerPlayerCombat() { return laneHeatGainPerPlayerCombat; }
    public double laneHeatDecayPerMinute() { return laneHeatDecayPerMinute; }
    public double laneHeatLv2Threshold() { return laneHeatLv2Threshold; }
    public double laneHeatLv3Threshold() { return laneHeatLv3Threshold; }
    public double nightSurgeSpawnMult() { return nightSurgeSpawnMult; }
    public double nightSurgeArmorBonusChance() { return nightSurgeArmorBonusChance; }
    public int captureHoldSeconds() { return captureHoldSeconds; }
    public int enemyRecaptureSeconds() { return enemyRecaptureSeconds; }
    public int postCaptureGraceSeconds() { return postCaptureGraceSeconds; }
    public double contestRadius() { return contestRadius; }
    public double integrityDisableThreshold() { return integrityDisableThreshold; }
    public double integrityRecoverThreshold() { return integrityRecoverThreshold; }
    public int defaultOutpostShellIntegrityBlocks() { return defaultOutpostShellIntegrityBlocks; }
    public int defaultHqGateIntegrityBlocks() { return defaultHqGateIntegrityBlocks; }
    public int defaultBarracksIntegrityBlocks() { return defaultBarracksIntegrityBlocks; }
    public int ionStormBlackoutBaseSeconds() { return ionStormBlackoutBaseSeconds; }
    public float acidRainDamagePerPulse() { return acidRainDamagePerPulse; }
    public int acidRainIntervalTicks() { return acidRainIntervalTicks; }
    public double fogDetectRangeMult() { return fogDetectRangeMult; }
    public double geomagneticShieldRegenMult() { return geomagneticShieldRegenMult; }
    public int mortarFireIntervalTicks() { return mortarFireIntervalTicks; }
    public int mortarWarningTicks() { return mortarWarningTicks; }
    public double mortarBlastRadius() { return mortarBlastRadius; }
    public float mortarDamage() { return mortarDamage; }
    public float breacherChargeDamage() { return breacherChargeDamage; }
    public Map<String, Integer> bloodMoonPeriodByDifficulty() { return bloodMoonPeriodByDifficulty; }
    public Map<String, Map<String, Integer>> weatherWeightsByDifficulty() { return weatherWeightsByDifficulty; }
    public Map<String, EnemyRoleDef> enemyRoles() { return enemyRoles; }
    public Map<String, ContractDef> contracts() { return contracts; }

    public int friendlySquadCap(int barracksTier) {
        int t = Math.max(0, Math.min(5, barracksTier));
        return Math.max(1, friendlySquadCapByBarracksTier.getOrDefault(t, 1));
    }

    public int bloodMoonPeriodDays(String diffId) {
        String key = diffId == null ? "standard" : diffId.trim().toLowerCase(Locale.ROOT);
        return Math.max(2, bloodMoonPeriodByDifficulty.getOrDefault(key, 5));
    }

    public Map<String, Integer> weatherWeights(String diffId) {
        String key = diffId == null ? "standard" : diffId.trim().toLowerCase(Locale.ROOT);
        return weatherWeightsByDifficulty.getOrDefault(key, Map.of("calm", 100));
    }

    public EnemyRoleDef enemyRole(String roleId) {
        if (roleId == null) return enemyRoles.get("rifleman");
        return enemyRoles.getOrDefault(roleId.trim().toLowerCase(Locale.ROOT), enemyRoles.get("rifleman"));
    }

    public ContractDef contract(String contractType) {
        if (contractType == null) return null;
        return contracts.get(contractType.trim().toLowerCase(Locale.ROOT));
    }

    public ContractDef contractByTier(int tier) {
        for (ContractDef c : contracts.values()) {
            if (c.tier() == tier) return c;
        }
        return null;
    }

    public static WarfrontConfig defaults() {
        Map<Integer, Integer> sqCap = new LinkedHashMap<>();
        sqCap.put(0, 2); sqCap.put(1, 2); sqCap.put(2, 3);
        sqCap.put(3, 3); sqCap.put(4, 4); sqCap.put(5, 4);

        Map<String, Integer> bm = new LinkedHashMap<>();
        bm.put("relaxed", 7); bm.put("standard", 5); bm.put("nightmare", 4); bm.put("apocalypse", 3);

        Map<String, Map<String, Integer>> ww = new LinkedHashMap<>();
        ww.put("relaxed", Map.of("calm", 100));
        Map<String, Integer> std = new LinkedHashMap<>();
        std.put("calm", 45); std.put("dense_fog", 30); std.put("ion_storm", 25);
        ww.put("standard", std);
        Map<String, Integer> nm = new LinkedHashMap<>();
        nm.put("calm", 25); nm.put("dense_fog", 20); nm.put("ion_storm", 25); nm.put("geomagnetic_interference", 20); nm.put("acid_storm", 10);
        ww.put("nightmare", nm);
        Map<String, Integer> ap = new LinkedHashMap<>();
        ap.put("calm", 10); ap.put("dense_fog", 15); ap.put("ion_storm", 25); ap.put("geomagnetic_interference", 20); ap.put("acid_storm", 30);
        ww.put("apocalypse", ap);

        Map<String, EnemyRoleDef> roles = new LinkedHashMap<>();
        roles.put("rifleman", new EnemyRoleDef("rifleman", "敵軍步槍兵", "tacz:ak47", "tacz:762x39", 32.0, 4.0, 0.28, 34.0, 7.0, 30, 52, 9, 4.5f, 3.0f, 3.6f, 6, 0.0));
        roles.put("heavy", new EnemyRoleDef("heavy", "敵軍重機槍手", "tacz:rpk", "tacz:762x39", 56.0, 10.0, 0.24, 36.0, 9.0, 45, 80, 7, 4.8f, 3.1f, 4.2f, 14, 0.08));
        roles.put("marksman", new EnemyRoleDef("marksman", "敵軍狙擊手", "tacz:m700", "tacz:308", 28.0, 3.0, 0.27, 50.0, 18.0, 5, 70, 32, 11.0f, 4.0f, 1.4f, 12, 0.06));
        roles.put("at", new EnemyRoleDef("at", "敵軍反裝甲兵", "tacz:rpg7", "tacz:rpg_rocket", 40.0, 8.0, 0.25, 40.0, 14.0, 1, 100, 45, 16.0f, 2.1f, 2.0f, 18, 0.12));
        roles.put("breacher", new EnemyRoleDef("breacher", "敵軍破障工兵", "tacz:spas_12", "tacz:12g", 42.0, 6.0, 0.31, 16.0, 2.0, 6, 60, 20, 7.5f, 2.4f, 5.0f, 15, 0.10));
        roles.put("mortar", new EnemyRoleDef("mortar", "敵軍迫擊砲手", "tacz:ump45", "tacz:45acp", 36.0, 5.0, 0.23, 82.0, 38.0, 20, 60, 16, 4.0f, 2.8f, 4.0f, 20, 0.18));

        Map<String, ContractDef> cts = new LinkedHashMap<>();
        cts.put("hvt_officer", new ContractDef("hvt_officer", 1, "T1 敵軍戰術指揮官斬首", 0, 300, 240, 120, 60, 1));
        cts.put("radar_jammer_strike", new ContractDef("radar_jammer_strike", 2, "T2 電子干擾雷達站爆破", 2, 420, 260, 220, 100, 2));
        cts.put("armor_convoy_intercept", new ContractDef("armor_convoy_intercept", 3, "T3 敵軍裝甲運輸隊攔截", 3, 600, 300, 340, 160, 3));

        return new WarfrontConfig(
                16, 2, 24, 4, 2, 128.0, 152.0,
                0.8, 0.2, 20,
                sqCap, 45, 240, 90, 2,
                12.0, 8.0, 35.0, 70.0,
                1.65, 0.35,
                15, 45, 300, 24.0,
                0.50, 0.75, 40, 36, 36,
                45, 1.5f, 40, 0.5, 0.45,
                120, 40, 4.0, 14.0f, 18.0f,
                bm, ww, roles, cts
        );
    }

    public static WarfrontConfig loadOrCreate(Path path) throws IOException {
        if (!Files.isRegularFile(path)) {
            WarfrontConfig def = defaults();
            Files.createDirectories(path.getParent());
            Files.writeString(path, toPrettyJson(def), StandardCharsets.UTF_8);
            return def;
        }
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static WarfrontConfig parse(String json) {
        WarfrontConfig def = defaults();
        JsonObject o = JsonParser.parseString(json).getAsJsonObject();

        Map<Integer, Integer> sqCap = new LinkedHashMap<>(def.friendlySquadCapByBarracksTier);
        if (o.has("friendlySquadCapByBarracksTier") && o.get("friendlySquadCapByBarracksTier").isJsonObject()) {
            sqCap.clear();
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("friendlySquadCapByBarracksTier").entrySet()) {
                try { sqCap.put(Integer.parseInt(e.getKey()), e.getValue().getAsInt()); } catch (NumberFormatException ignored) {}
            }
            if (sqCap.isEmpty()) sqCap.putAll(def.friendlySquadCapByBarracksTier);
        }

        Map<String, Integer> bm = new LinkedHashMap<>(def.bloodMoonPeriodByDifficulty);
        if (o.has("bloodMoonPeriodByDifficulty") && o.get("bloodMoonPeriodByDifficulty").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("bloodMoonPeriodByDifficulty").entrySet()) {
                bm.put(e.getKey().trim().toLowerCase(Locale.ROOT), e.getValue().getAsInt());
            }
        }

        Map<String, Map<String, Integer>> ww = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Integer>> e : def.weatherWeightsByDifficulty.entrySet()) {
            ww.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        }
        if (o.has("weatherWeightsByDifficulty") && o.get("weatherWeightsByDifficulty").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("weatherWeightsByDifficulty").entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                Map<String, Integer> wm = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> we : e.getValue().getAsJsonObject().entrySet()) {
                    wm.put(we.getKey().trim().toLowerCase(Locale.ROOT), Math.max(0, we.getValue().getAsInt()));
                }
                if (!wm.isEmpty()) ww.put(e.getKey().trim().toLowerCase(Locale.ROOT), wm);
            }
        }

        Map<String, EnemyRoleDef> roles = new LinkedHashMap<>(def.enemyRoles);
        if (o.has("enemyRoles") && o.get("enemyRoles").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("enemyRoles").entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                String id = e.getKey().trim().toLowerCase(Locale.ROOT);
                JsonObject ro = e.getValue().getAsJsonObject();
                EnemyRoleDef d = def.enemyRoles.getOrDefault(id, def.enemyRoles.get("rifleman"));
                roles.put(id, new EnemyRoleDef(
                        id,
                        getStr(ro, "label", d.label()),
                        getStr(ro, "gunId", d.gunId()),
                        getStr(ro, "ammoId", d.ammoId()),
                        getDbl(ro, "maxHp", d.maxHp()),
                        getDbl(ro, "armor", d.armor()),
                        getDbl(ro, "moveSpeed", d.moveSpeed()),
                        getDbl(ro, "engageRange", d.engageRange()),
                        getDbl(ro, "minPreferredRange", d.minPreferredRange()),
                        getInt(ro, "magSize", d.magSize()),
                        getInt(ro, "reloadTicks", d.reloadTicks()),
                        getInt(ro, "fireIntervalTicks", d.fireIntervalTicks()),
                        (float) getDbl(ro, "bulletDamage", d.bulletDamage()),
                        (float) getDbl(ro, "bulletSpeed", d.bulletSpeed()),
                        (float) getDbl(ro, "spreadDeg", d.spreadDeg()),
                        getInt(ro, "creditsReward", d.creditsReward()),
                        getDbl(ro, "techCoreChance", d.techCoreChance())
                ));
            }
        }

        Map<String, ContractDef> cts = new LinkedHashMap<>(def.contracts);
        if (o.has("contracts") && o.get("contracts").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("contracts").entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                String id = e.getKey().trim().toLowerCase(Locale.ROOT);
                JsonObject co = e.getValue().getAsJsonObject();
                ContractDef d = def.contracts.getOrDefault(id, def.contracts.get("hvt_officer"));
                cts.put(id, new ContractDef(
                        id,
                        getInt(co, "tier", d.tier()),
                        getStr(co, "label", d.label()),
                        getInt(co, "minBaseTier", d.minBaseTier()),
                        getInt(co, "cooldownSeconds", d.cooldownSeconds()),
                        getInt(co, "durationSeconds", d.durationSeconds()),
                        getLng(co, "treasuryCredits", d.treasuryCredits()),
                        getLng(co, "personalCredits", d.personalCredits()),
                        getLng(co, "techCores", d.techCores())
                ));
            }
        }

        return new WarfrontConfig(
                getInt(o, "maxActiveFriendlySquadUnits", def.maxActiveFriendlySquadUnits),
                getInt(o, "maxActiveFriendlySpearheadVehicles", def.maxActiveFriendlySpearheadVehicles),
                getInt(o, "maxActiveEnemyUnits", def.maxActiveEnemyUnits),
                getInt(o, "maxActiveEnemyVehicles", def.maxActiveEnemyVehicles),
                getInt(o, "aiTickSliceStride", def.aiTickSliceStride),
                getDbl(o, "materializeRadius", def.materializeRadius),
                getDbl(o, "dematerializeRadius", def.dematerializeRadius),
                getDbl(o, "baseProgressWeight", def.baseProgressWeight),
                getDbl(o, "daysWeight", def.daysWeight),
                getInt(o, "daysScaleCap", def.daysScaleCap),
                sqCap,
                getInt(o, "friendlyWaveIntervalSeconds", def.friendlyWaveIntervalSeconds),
                getInt(o, "spearheadChargeSeconds", def.spearheadChargeSeconds),
                getLng(o, "spearheadBoostCreditsCost", def.spearheadBoostCreditsCost),
                getInt(o, "spearheadBoostAlloyCost", def.spearheadBoostAlloyCost),
                getDbl(o, "laneHeatGainPerPlayerCombat", def.laneHeatGainPerPlayerCombat),
                getDbl(o, "laneHeatDecayPerMinute", def.laneHeatDecayPerMinute),
                getDbl(o, "laneHeatLv2Threshold", def.laneHeatLv2Threshold),
                getDbl(o, "laneHeatLv3Threshold", def.laneHeatLv3Threshold),
                getDbl(o, "nightSurgeSpawnMult", def.nightSurgeSpawnMult),
                getDbl(o, "nightSurgeArmorBonusChance", def.nightSurgeArmorBonusChance),
                getInt(o, "captureHoldSeconds", def.captureHoldSeconds),
                getInt(o, "enemyRecaptureSeconds", def.enemyRecaptureSeconds),
                getInt(o, "postCaptureGraceSeconds", def.postCaptureGraceSeconds),
                getDbl(o, "contestRadius", def.contestRadius),
                getDbl(o, "integrityDisableThreshold", def.integrityDisableThreshold),
                getDbl(o, "integrityRecoverThreshold", def.integrityRecoverThreshold),
                getInt(o, "defaultOutpostShellIntegrityBlocks", def.defaultOutpostShellIntegrityBlocks),
                getInt(o, "defaultHqGateIntegrityBlocks", def.defaultHqGateIntegrityBlocks),
                getInt(o, "defaultBarracksIntegrityBlocks", def.defaultBarracksIntegrityBlocks),
                getInt(o, "ionStormBlackoutBaseSeconds", def.ionStormBlackoutBaseSeconds),
                (float) getDbl(o, "acidRainDamagePerPulse", def.acidRainDamagePerPulse),
                getInt(o, "acidRainIntervalTicks", def.acidRainIntervalTicks),
                getDbl(o, "fogDetectRangeMult", def.fogDetectRangeMult),
                getDbl(o, "geomagneticShieldRegenMult", def.geomagneticShieldRegenMult),
                getInt(o, "mortarFireIntervalTicks", def.mortarFireIntervalTicks),
                getInt(o, "mortarWarningTicks", def.mortarWarningTicks),
                getDbl(o, "mortarBlastRadius", def.mortarBlastRadius),
                (float) getDbl(o, "mortarDamage", def.mortarDamage),
                (float) getDbl(o, "breacherChargeDamage", def.breacherChargeDamage),
                bm, ww, roles, cts
        );
    }

    public static String toPrettyJson(WarfrontConfig c) {
        JsonObject o = new JsonObject();
        o.addProperty("maxActiveFriendlySquadUnits", c.maxActiveFriendlySquadUnits);
        o.addProperty("maxActiveFriendlySpearheadVehicles", c.maxActiveFriendlySpearheadVehicles);
        o.addProperty("maxActiveEnemyUnits", c.maxActiveEnemyUnits);
        o.addProperty("maxActiveEnemyVehicles", c.maxActiveEnemyVehicles);
        o.addProperty("aiTickSliceStride", c.aiTickSliceStride);
        o.addProperty("materializeRadius", c.materializeRadius);
        o.addProperty("dematerializeRadius", c.dematerializeRadius);
        o.addProperty("baseProgressWeight", c.baseProgressWeight);
        o.addProperty("daysWeight", c.daysWeight);
        o.addProperty("daysScaleCap", c.daysScaleCap);
        JsonObject sq = new JsonObject();
        for (Map.Entry<Integer, Integer> e : c.friendlySquadCapByBarracksTier.entrySet()) sq.addProperty(String.valueOf(e.getKey()), e.getValue());
        o.add("friendlySquadCapByBarracksTier", sq);
        o.addProperty("friendlyWaveIntervalSeconds", c.friendlyWaveIntervalSeconds);
        o.addProperty("spearheadChargeSeconds", c.spearheadChargeSeconds);
        o.addProperty("spearheadBoostCreditsCost", c.spearheadBoostCreditsCost);
        o.addProperty("spearheadBoostAlloyCost", c.spearheadBoostAlloyCost);
        o.addProperty("laneHeatGainPerPlayerCombat", c.laneHeatGainPerPlayerCombat);
        o.addProperty("laneHeatDecayPerMinute", c.laneHeatDecayPerMinute);
        o.addProperty("laneHeatLv2Threshold", c.laneHeatLv2Threshold);
        o.addProperty("laneHeatLv3Threshold", c.laneHeatLv3Threshold);
        o.addProperty("nightSurgeSpawnMult", c.nightSurgeSpawnMult);
        o.addProperty("nightSurgeArmorBonusChance", c.nightSurgeArmorBonusChance);
        o.addProperty("captureHoldSeconds", c.captureHoldSeconds);
        o.addProperty("enemyRecaptureSeconds", c.enemyRecaptureSeconds);
        o.addProperty("postCaptureGraceSeconds", c.postCaptureGraceSeconds);
        o.addProperty("contestRadius", c.contestRadius);
        o.addProperty("integrityDisableThreshold", c.integrityDisableThreshold);
        o.addProperty("integrityRecoverThreshold", c.integrityRecoverThreshold);
        o.addProperty("defaultOutpostShellIntegrityBlocks", c.defaultOutpostShellIntegrityBlocks);
        o.addProperty("defaultHqGateIntegrityBlocks", c.defaultHqGateIntegrityBlocks);
        o.addProperty("defaultBarracksIntegrityBlocks", c.defaultBarracksIntegrityBlocks);
        o.addProperty("ionStormBlackoutBaseSeconds", c.ionStormBlackoutBaseSeconds);
        o.addProperty("acidRainDamagePerPulse", c.acidRainDamagePerPulse);
        o.addProperty("acidRainIntervalTicks", c.acidRainIntervalTicks);
        o.addProperty("fogDetectRangeMult", c.fogDetectRangeMult);
        o.addProperty("geomagneticShieldRegenMult", c.geomagneticShieldRegenMult);
        o.addProperty("mortarFireIntervalTicks", c.mortarFireIntervalTicks);
        o.addProperty("mortarWarningTicks", c.mortarWarningTicks);
        o.addProperty("mortarBlastRadius", c.mortarBlastRadius);
        o.addProperty("mortarDamage", c.mortarDamage);
        o.addProperty("breacherChargeDamage", c.breacherChargeDamage);

        JsonObject bm = new JsonObject();
        for (Map.Entry<String, Integer> e : c.bloodMoonPeriodByDifficulty.entrySet()) bm.addProperty(e.getKey(), e.getValue());
        o.add("bloodMoonPeriodByDifficulty", bm);

        JsonObject ww = new JsonObject();
        for (Map.Entry<String, Map<String, Integer>> e : c.weatherWeightsByDifficulty.entrySet()) {
            JsonObject m = new JsonObject();
            for (Map.Entry<String, Integer> we : e.getValue().entrySet()) m.addProperty(we.getKey(), we.getValue());
            ww.add(e.getKey(), m);
        }
        o.add("weatherWeightsByDifficulty", ww);

        JsonObject ro = new JsonObject();
        for (EnemyRoleDef r : c.enemyRoles.values()) {
            JsonObject item = new JsonObject();
            item.addProperty("label", r.label());
            item.addProperty("gunId", r.gunId());
            item.addProperty("ammoId", r.ammoId());
            item.addProperty("maxHp", r.maxHp());
            item.addProperty("armor", r.armor());
            item.addProperty("moveSpeed", r.moveSpeed());
            item.addProperty("engageRange", r.engageRange());
            item.addProperty("minPreferredRange", r.minPreferredRange());
            item.addProperty("magSize", r.magSize());
            item.addProperty("reloadTicks", r.reloadTicks());
            item.addProperty("fireIntervalTicks", r.fireIntervalTicks());
            item.addProperty("bulletDamage", r.bulletDamage());
            item.addProperty("bulletSpeed", r.bulletSpeed());
            item.addProperty("spreadDeg", r.spreadDeg());
            item.addProperty("creditsReward", r.creditsReward());
            item.addProperty("techCoreChance", r.techCoreChance());
            ro.add(r.roleId(), item);
        }
        o.add("enemyRoles", ro);

        JsonObject ct = new JsonObject();
        for (ContractDef d : c.contracts.values()) {
            JsonObject item = new JsonObject();
            item.addProperty("tier", d.tier());
            item.addProperty("label", d.label());
            item.addProperty("minBaseTier", d.minBaseTier());
            item.addProperty("cooldownSeconds", d.cooldownSeconds());
            item.addProperty("durationSeconds", d.durationSeconds());
            item.addProperty("treasuryCredits", d.treasuryCredits());
            item.addProperty("personalCredits", d.personalCredits());
            item.addProperty("techCores", d.techCores());
            ct.add(d.contractType(), item);
        }
        o.add("contracts", ct);
        return GSON.toJson(o);
    }

    private static int getInt(JsonObject o, String k, int def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
    }

    private static long getLng(JsonObject o, String k, long def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : def;
    }

    private static double getDbl(JsonObject o, String k, double def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsDouble() : def;
    }

    private static String getStr(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }
}
