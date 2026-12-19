package com.starfall.bastion.defense;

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
import java.util.Map;

/**
 * Pure-Java configuration for Phase 4 Base Power Grid, Backup Batteries, CBC/TaCZ turrets,
 * MFFS 4-gate + core mini-dome shields, HQ smart minefields, B1 AE2 storage, and helipad service.
 * Backed by config/starfall/defense.json and hot-reloaded atomically via /starfall reload.
 */
public record DefenseConfig(
        Map<Integer, Integer> reactorSupplyKwByTier,
        int substationBonusKw,
        Map<Integer, Double> batteryCapacityKwSecByTier,
        Map<Integer, Double> batteryChargeRateKwByTier,
        Map<Integer, Integer> autoRecoverySecondsByTier,
        int batteryStabilizeSeconds,
        int batteryStabilizeCreditsCost,
        int coreBaseLoadKw,
        Map<Integer, Integer> mffsLoadKwByTier,
        int cbcTurretLoadKw,
        int taczTurretLoadKw,
        Map<Integer, Integer> ae2LoadKwByTier,
        int helipadLoadKw,
        int radarLoadKw,
        Map<Integer, Integer> cbcMaxCountByTier,
        Map<Integer, Double> cbcRangeByTier,
        Map<Integer, Double> cbcDamageByTier,
        int cbcFireIntervalTicks,
        double cbcAaMinHeightAboveMount,
        Map<Integer, Integer> taczMaxHqCountByTier,
        Map<Integer, Integer> taczMaxPerOutpostByTier,
        int taczStarvedReserveShots,
        String taczDefaultGunId,
        double taczRange,
        Map<Integer, Integer> mffsMaxHpByTier,
        Map<Integer, Integer> mffsRegenPerSecondByTier,
        double mffsRestartThresholdRatio,
        int mffsCoreDomeRadius,
        int mffsEmergencyRechargeCreditsCost,
        int minefieldPerGateNodes,
        int minefieldGateOutwardOffset,
        double minefieldTriggerRadius,
        double minefieldBlastRadius,
        double minefieldDamage,
        int minefieldRearmSeconds,
        Map<Integer, String> ae2CellTierItemsByLogisticsTier,
        Map<Integer, Integer> ae2CellCountByLogisticsTier,
        int helipadServiceIntervalTicks,
        double helipadRepairHpPerCycle,
        double helipadRepairRatioPerCycle,
        int helipadRepairCreditsCost,
        int helipadRearmCreditsCost,
        double helipadServiceRadius
) {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static DefenseConfig defaults() {
        return new DefenseConfig(
                tierIntMap(120, 300, 600, 1200, 2500, 5000),
                100,
                tierDoubleMap(6000.0, 18000.0, 45000.0, 108000.0, 240000.0, 480000.0),
                tierDoubleMap(40.0, 80.0, 150.0, 300.0, 600.0, 1200.0),
                tierIntMap(85, 73, 61, 49, 37, 25),
                120,
                15,
                20,
                tierIntMap(0, 45, 80, 140, 220, 350),
                35,
                18,
                tierIntMap(20, 40, 75, 120, 180, 260),
                45,
                30,
                tierIntMap(0, 2, 4, 6, 8, 8),
                tierDoubleMap(0.0, 64.0, 78.0, 92.0, 108.0, 124.0),
                tierDoubleMap(0.0, 14.0, 20.0, 28.0, 36.0, 48.0),
                20,
                4.0,
                tierIntMap(2, 4, 6, 8, 12, 16),
                tierIntMap1To5(2, 3, 4, 5, 6),
                30,
                "tacz:m249",
                48.0,
                tierIntMap1To5(2000, 4000, 7000, 11000, 15000),
                tierIntMap1To5(50, 80, 120, 175, 250),
                0.25,
                18,
                50,
                3,
                6,
                2.8,
                4.5,
                22.0,
                30,
                tierStringMap(
                        "ae2:item_storage_cell_1k",
                        "ae2:item_storage_cell_4k",
                        "ae2:item_storage_cell_16k",
                        "ae2:item_storage_cell_64k",
                        "ae2:item_storage_cell_256k",
                        "ae2:item_storage_cell_256k"
                ),
                tierIntMap(1, 2, 4, 6, 8, 10),
                40,
                12.0,
                0.15,
                10,
                15,
                18.0
        );
    }

    private static Map<Integer, Integer> tierIntMap(int t0, int t1, int t2, int t3, int t4, int t5) {
        Map<Integer, Integer> m = new LinkedHashMap<>();
        m.put(0, t0);
        m.put(1, t1);
        m.put(2, t2);
        m.put(3, t3);
        m.put(4, t4);
        m.put(5, t5);
        return Collections.unmodifiableMap(m);
    }

    private static Map<Integer, Integer> tierIntMap1To5(int t1, int t2, int t3, int t4, int t5) {
        Map<Integer, Integer> m = new LinkedHashMap<>();
        m.put(1, t1);
        m.put(2, t2);
        m.put(3, t3);
        m.put(4, t4);
        m.put(5, t5);
        return Collections.unmodifiableMap(m);
    }

    private static Map<Integer, Double> tierDoubleMap(double t0, double t1, double t2, double t3, double t4, double t5) {
        Map<Integer, Double> m = new LinkedHashMap<>();
        m.put(0, t0);
        m.put(1, t1);
        m.put(2, t2);
        m.put(3, t3);
        m.put(4, t4);
        m.put(5, t5);
        return Collections.unmodifiableMap(m);
    }

    private static Map<Integer, String> tierStringMap(String t0, String t1, String t2, String t3, String t4, String t5) {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(0, t0);
        m.put(1, t1);
        m.put(2, t2);
        m.put(3, t3);
        m.put(4, t4);
        m.put(5, t5);
        return Collections.unmodifiableMap(m);
    }

    public int reactorSupplyKw(int tier, boolean substationOnline) {
        int base = lookupInt(reactorSupplyKwByTier, tier, 0, 5, 120);
        return substationOnline ? base + Math.max(0, substationBonusKw) : base;
    }

    public double batteryCapacityKwSec(int tier) {
        return lookupDouble(batteryCapacityKwSecByTier, tier, 0, 5, 6000.0);
    }

    public double batteryChargeRateKw(int tier) {
        return lookupDouble(batteryChargeRateKwByTier, tier, 0, 5, 40.0);
    }

    public int autoRecoverySeconds(int tier) {
        return lookupInt(autoRecoverySecondsByTier, tier, 0, 5, 85);
    }

    public int mffsLoadKw(int tier) {
        return lookupInt(mffsLoadKwByTier, tier, 0, 5, 0);
    }

    public int ae2LoadKw(int tier) {
        return lookupInt(ae2LoadKwByTier, tier, 0, 5, 20);
    }

    public int cbcMaxCount(int tier) {
        return lookupInt(cbcMaxCountByTier, tier, 0, 5, 0);
    }

    public double cbcRange(int tier) {
        return lookupDouble(cbcRangeByTier, tier, 0, 5, 64.0);
    }

    public double cbcDamage(int tier) {
        return lookupDouble(cbcDamageByTier, tier, 0, 5, 14.0);
    }

    public int taczMaxHqCount(int tier) {
        return lookupInt(taczMaxHqCountByTier, tier, 0, 5, 2);
    }

    public int taczMaxPerOutpost(int tier) {
        return lookupInt(taczMaxPerOutpostByTier, tier, 1, 5, 2);
    }

    public int mffsMaxHp(int tier) {
        return lookupInt(mffsMaxHpByTier, tier, 1, 5, 2000);
    }

    public int mffsRegenPerSecond(int tier) {
        return lookupInt(mffsRegenPerSecondByTier, tier, 1, 5, 50);
    }

    public String ae2CellItemForTier(int tier) {
        int clamped = Math.max(0, Math.min(5, tier));
        String v = ae2CellTierItemsByLogisticsTier.get(clamped);
        return (v == null || v.isBlank()) ? "ae2:item_storage_cell_1k" : v;
    }

    public int ae2CellCountForTier(int tier) {
        return lookupInt(ae2CellCountByLogisticsTier, tier, 0, 5, 1);
    }

    private static int lookupInt(Map<Integer, Integer> map, int tier, int minT, int maxT, int fb) {
        int clamped = Math.max(minT, Math.min(maxT, tier));
        Integer exact = map.get(clamped);
        if (exact != null) return exact;
        for (int t = clamped; t >= minT; t--) {
            Integer prev = map.get(t);
            if (prev != null) return prev;
        }
        return fb;
    }

    private static double lookupDouble(Map<Integer, Double> map, int tier, int minT, int maxT, double fb) {
        int clamped = Math.max(minT, Math.min(maxT, tier));
        Double exact = map.get(clamped);
        if (exact != null) return exact;
        for (int t = clamped; t >= minT; t--) {
            Double prev = map.get(t);
            if (prev != null) return prev;
        }
        return fb;
    }

    public static DefenseConfig loadOrCreate(Path path) throws IOException {
        DefenseConfig def = defaults();
        if (!Files.exists(path)) {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
            Files.writeString(path, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in defense.json");
        }
        return parse(el.getAsJsonObject());
    }

    public static DefenseConfig parse(JsonObject o) {
        DefenseConfig fb = defaults();
        return new DefenseConfig(
                parseIntMap(o, "reactorSupplyKwByTier", fb.reactorSupplyKwByTier(), 0, 100000),
                Math.max(0, getInt(o, "substationBonusKw", fb.substationBonusKw())),
                parseDoubleMap(o, "batteryCapacityKwSecByTier", fb.batteryCapacityKwSecByTier(), 0.0, 10_000_000.0),
                parseDoubleMap(o, "batteryChargeRateKwByTier", fb.batteryChargeRateKwByTier(), 0.0, 100_000.0),
                parseIntMap(o, "autoRecoverySecondsByTier", fb.autoRecoverySecondsByTier(), 5, 600),
                Math.max(5, getInt(o, "batteryStabilizeSeconds", fb.batteryStabilizeSeconds())),
                Math.max(0, getInt(o, "batteryStabilizeCreditsCost", fb.batteryStabilizeCreditsCost())),
                Math.max(0, getInt(o, "coreBaseLoadKw", fb.coreBaseLoadKw())),
                parseIntMap(o, "mffsLoadKwByTier", fb.mffsLoadKwByTier(), 0, 50000),
                Math.max(0, getInt(o, "cbcTurretLoadKw", fb.cbcTurretLoadKw())),
                Math.max(0, getInt(o, "taczTurretLoadKw", fb.taczTurretLoadKw())),
                parseIntMap(o, "ae2LoadKwByTier", fb.ae2LoadKwByTier(), 0, 50000),
                Math.max(0, getInt(o, "helipadLoadKw", fb.helipadLoadKw())),
                Math.max(0, getInt(o, "radarLoadKw", fb.radarLoadKw())),
                parseIntMap(o, "cbcMaxCountByTier", fb.cbcMaxCountByTier(), 0, 32),
                parseDoubleMap(o, "cbcRangeByTier", fb.cbcRangeByTier(), 0.0, 256.0),
                parseDoubleMap(o, "cbcDamageByTier", fb.cbcDamageByTier(), 0.0, 1000.0),
                Math.max(4, getInt(o, "cbcFireIntervalTicks", fb.cbcFireIntervalTicks())),
                Math.max(0.5, getDouble(o, "cbcAaMinHeightAboveMount", fb.cbcAaMinHeightAboveMount())),
                parseIntMap(o, "taczMaxHqCountByTier", fb.taczMaxHqCountByTier(), 0, 64),
                parseIntMap(o, "taczMaxPerOutpostByTier", fb.taczMaxPerOutpostByTier(), 0, 32),
                Math.max(1, Math.min(500, getInt(o, "taczStarvedReserveShots", fb.taczStarvedReserveShots()))),
                getStr(o, "taczDefaultGunId", fb.taczDefaultGunId()),
                Math.max(8.0, Math.min(128.0, getDouble(o, "taczRange", fb.taczRange()))),
                parseIntMap(o, "mffsMaxHpByTier", fb.mffsMaxHpByTier(), 100, 1_000_000),
                parseIntMap(o, "mffsRegenPerSecondByTier", fb.mffsRegenPerSecondByTier(), 0, 100_000),
                Math.max(0.05, Math.min(1.0, getDouble(o, "mffsRestartThresholdRatio", fb.mffsRestartThresholdRatio()))),
                Math.max(6, Math.min(36, getInt(o, "mffsCoreDomeRadius", fb.mffsCoreDomeRadius()))),
                Math.max(0, getInt(o, "mffsEmergencyRechargeCreditsCost", fb.mffsEmergencyRechargeCreditsCost())),
                Math.max(1, Math.min(9, getInt(o, "minefieldPerGateNodes", fb.minefieldPerGateNodes()))),
                Math.max(3, Math.min(20, getInt(o, "minefieldGateOutwardOffset", fb.minefieldGateOutwardOffset()))),
                Math.max(1.0, Math.min(12.0, getDouble(o, "minefieldTriggerRadius", fb.minefieldTriggerRadius()))),
                Math.max(1.0, Math.min(16.0, getDouble(o, "minefieldBlastRadius", fb.minefieldBlastRadius()))),
                Math.max(1.0, Math.min(500.0, getDouble(o, "minefieldDamage", fb.minefieldDamage()))),
                Math.max(2, Math.min(600, getInt(o, "minefieldRearmSeconds", fb.minefieldRearmSeconds()))),
                parseStringMap(o, "ae2CellTierItemsByLogisticsTier", fb.ae2CellTierItemsByLogisticsTier()),
                parseIntMap(o, "ae2CellCountByLogisticsTier", fb.ae2CellCountByLogisticsTier(), 0, 20),
                Math.max(10, Math.min(400, getInt(o, "helipadServiceIntervalTicks", fb.helipadServiceIntervalTicks()))),
                Math.max(0.0, getDouble(o, "helipadRepairHpPerCycle", fb.helipadRepairHpPerCycle())),
                Math.max(0.0, Math.min(1.0, getDouble(o, "helipadRepairRatioPerCycle", fb.helipadRepairRatioPerCycle()))),
                Math.max(0, getInt(o, "helipadRepairCreditsCost", fb.helipadRepairCreditsCost())),
                Math.max(0, getInt(o, "helipadRearmCreditsCost", fb.helipadRearmCreditsCost())),
                Math.max(4.0, Math.min(48.0, getDouble(o, "helipadServiceRadius", fb.helipadServiceRadius())))
        );
    }

    public static String toPrettyJson(DefenseConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reactorSupplyKwByTier", stringifyKeys(c.reactorSupplyKwByTier()));
        m.put("substationBonusKw", c.substationBonusKw());
        m.put("batteryCapacityKwSecByTier", stringifyKeys(c.batteryCapacityKwSecByTier()));
        m.put("batteryChargeRateKwByTier", stringifyKeys(c.batteryChargeRateKwByTier()));
        m.put("autoRecoverySecondsByTier", stringifyKeys(c.autoRecoverySecondsByTier()));
        m.put("batteryStabilizeSeconds", c.batteryStabilizeSeconds());
        m.put("batteryStabilizeCreditsCost", c.batteryStabilizeCreditsCost());
        m.put("coreBaseLoadKw", c.coreBaseLoadKw());
        m.put("mffsLoadKwByTier", stringifyKeys(c.mffsLoadKwByTier()));
        m.put("cbcTurretLoadKw", c.cbcTurretLoadKw());
        m.put("taczTurretLoadKw", c.taczTurretLoadKw());
        m.put("ae2LoadKwByTier", stringifyKeys(c.ae2LoadKwByTier()));
        m.put("helipadLoadKw", c.helipadLoadKw());
        m.put("radarLoadKw", c.radarLoadKw());
        m.put("cbcMaxCountByTier", stringifyKeys(c.cbcMaxCountByTier()));
        m.put("cbcRangeByTier", stringifyKeys(c.cbcRangeByTier()));
        m.put("cbcDamageByTier", stringifyKeys(c.cbcDamageByTier()));
        m.put("cbcFireIntervalTicks", c.cbcFireIntervalTicks());
        m.put("cbcAaMinHeightAboveMount", c.cbcAaMinHeightAboveMount());
        m.put("taczMaxHqCountByTier", stringifyKeys(c.taczMaxHqCountByTier()));
        m.put("taczMaxPerOutpostByTier", stringifyKeys(c.taczMaxPerOutpostByTier()));
        m.put("taczStarvedReserveShots", c.taczStarvedReserveShots());
        m.put("taczDefaultGunId", c.taczDefaultGunId());
        m.put("taczRange", c.taczRange());
        m.put("mffsMaxHpByTier", stringifyKeys(c.mffsMaxHpByTier()));
        m.put("mffsRegenPerSecondByTier", stringifyKeys(c.mffsRegenPerSecondByTier()));
        m.put("mffsRestartThresholdRatio", c.mffsRestartThresholdRatio());
        m.put("mffsCoreDomeRadius", c.mffsCoreDomeRadius());
        m.put("mffsEmergencyRechargeCreditsCost", c.mffsEmergencyRechargeCreditsCost());
        m.put("minefieldPerGateNodes", c.minefieldPerGateNodes());
        m.put("minefieldGateOutwardOffset", c.minefieldGateOutwardOffset());
        m.put("minefieldTriggerRadius", c.minefieldTriggerRadius());
        m.put("minefieldBlastRadius", c.minefieldBlastRadius());
        m.put("minefieldDamage", c.minefieldDamage());
        m.put("minefieldRearmSeconds", c.minefieldRearmSeconds());
        m.put("ae2CellTierItemsByLogisticsTier", stringifyKeys(c.ae2CellTierItemsByLogisticsTier()));
        m.put("ae2CellCountByLogisticsTier", stringifyKeys(c.ae2CellCountByLogisticsTier()));
        m.put("helipadServiceIntervalTicks", c.helipadServiceIntervalTicks());
        m.put("helipadRepairHpPerCycle", c.helipadRepairHpPerCycle());
        m.put("helipadRepairRatioPerCycle", c.helipadRepairRatioPerCycle());
        m.put("helipadRepairCreditsCost", c.helipadRepairCreditsCost());
        m.put("helipadRearmCreditsCost", c.helipadRearmCreditsCost());
        m.put("helipadServiceRadius", c.helipadServiceRadius());
        return GSON.toJson(m);
    }

    private static <V> Map<String, V> stringifyKeys(Map<Integer, V> in) {
        Map<String, V> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, V> e : in.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static Map<Integer, Integer> parseIntMap(JsonObject o, String key, Map<Integer, Integer> fb, int minV, int maxV) {
        if (!o.has(key)) return fb;
        if (!o.get(key).isJsonObject()) throw new IllegalArgumentException("Expected object for " + key);
        Map<Integer, Integer> out = new LinkedHashMap<>(fb);
        JsonObject jo = o.getAsJsonObject(key);
        for (String k : jo.keySet()) {
            int tier = Integer.parseInt(k.trim());
            int v = getInt(jo, k, fb.getOrDefault(tier, minV));
            out.put(tier, Math.max(minV, Math.min(maxV, v)));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<Integer, Double> parseDoubleMap(JsonObject o, String key, Map<Integer, Double> fb, double minV, double maxV) {
        if (!o.has(key)) return fb;
        if (!o.get(key).isJsonObject()) throw new IllegalArgumentException("Expected object for " + key);
        Map<Integer, Double> out = new LinkedHashMap<>(fb);
        JsonObject jo = o.getAsJsonObject(key);
        for (String k : jo.keySet()) {
            int tier = Integer.parseInt(k.trim());
            double v = getDouble(jo, k, fb.getOrDefault(tier, minV));
            out.put(tier, Math.max(minV, Math.min(maxV, v)));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<Integer, String> parseStringMap(JsonObject o, String key, Map<Integer, String> fb) {
        if (!o.has(key)) return fb;
        if (!o.get(key).isJsonObject()) throw new IllegalArgumentException("Expected object for " + key);
        Map<Integer, String> out = new LinkedHashMap<>(fb);
        JsonObject jo = o.getAsJsonObject(key);
        for (String k : jo.keySet()) {
            int tier = Integer.parseInt(k.trim());
            out.put(tier, getStr(jo, k, fb.getOrDefault(tier, "")));
        }
        return Collections.unmodifiableMap(out);
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for " + k);
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for " + k);
        }
        return (int) d;
    }

    private static double getDouble(JsonObject o, String k, double fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected number for " + k);
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Expected finite number for " + k);
        }
        return d;
    }

    private static String getStr(JsonObject o, String k, String fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string for " + k);
        }
        return el.getAsString();
    }
}
