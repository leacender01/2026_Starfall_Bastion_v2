package com.starfall.bastion.logistics;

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
 * Pure-Java configuration for Phase 3 frontline outpost ore generation, HQ refining,
 * bidirectional upkeep crates, physical carry, team fleet cap, and Supply Convoy engine.
 * Backed by config/starfall/logistics.json and hot-reloaded atomically via /starfall reload.
 */
public record LogisticsConfig(
        int outpostProductionIntervalSeconds,
        int outpostPadMaxCrates,
        Map<Integer, Integer> rawOreAlloyYieldByTier,
        int outpostUpkeepMaxSeconds,
        int outpostUpkeepCrateRestoreSeconds,
        Map<Integer, Double> outpostUpkeepDrainMultByTier,
        Map<Integer, Integer> hqRefinerySecondsByTier,
        int upkeepCratePrepAlloyCost,
        int upkeepCratePrepCreditsCost,
        int hqUpkeepBufferTarget,
        Map<Integer, Integer> convoyPoolCapByLogisticsTier,
        int convoyStartingCount,
        int convoyTruckCapacity,
        Map<Integer, Double> convoySpeedByRoadTier,
        double convoyHqSpeed,
        double convoyReverseSpeed,
        double convoyReverseThresholdMeters,
        double convoyMaterializeRadius,
        double convoyDematerializeRadius,
        Map<Integer, Integer> teamPlayerFleetCapByAirpadTier,
        int fleetTowOutOfCombatSeconds,
        int fleetRoadIdleAutoTowSeconds,
        int heavyCarrySlownessAmplifier
) {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static LogisticsConfig defaults() {
        Map<Integer, Integer> yieldMap = new LinkedHashMap<>();
        yieldMap.put(1, 4);
        yieldMap.put(2, 8);
        yieldMap.put(3, 12);
        yieldMap.put(4, 18);
        yieldMap.put(5, 25);

        Map<Integer, Double> drainMap = new LinkedHashMap<>();
        drainMap.put(1, 1.0);
        drainMap.put(2, 1.1);
        drainMap.put(3, 1.25);
        drainMap.put(4, 1.4);
        drainMap.put(5, 1.6);

        Map<Integer, Integer> refMap = new LinkedHashMap<>();
        refMap.put(0, 30);
        refMap.put(1, 27);
        refMap.put(2, 24);
        refMap.put(3, 21);
        refMap.put(4, 18);
        refMap.put(5, 15);

        Map<Integer, Integer> poolMap = new LinkedHashMap<>();
        poolMap.put(0, 2);
        poolMap.put(1, 4);
        poolMap.put(2, 6);
        poolMap.put(3, 9);
        poolMap.put(4, 12);
        poolMap.put(5, 16);

        Map<Integer, Double> speedMap = new LinkedHashMap<>();
        speedMap.put(0, 0.30);
        speedMap.put(1, 0.45);
        speedMap.put(2, 0.52);
        speedMap.put(3, 0.60);
        speedMap.put(4, 0.68);
        speedMap.put(5, 0.75);

        Map<Integer, Integer> fleetMap = new LinkedHashMap<>();
        fleetMap.put(0, 3);
        fleetMap.put(1, 4);
        fleetMap.put(2, 5);
        fleetMap.put(3, 6);
        fleetMap.put(4, 7);
        fleetMap.put(5, 8);

        return new LogisticsConfig(
                150,
                6,
                Collections.unmodifiableMap(yieldMap),
                1200,
                1200,
                Collections.unmodifiableMap(drainMap),
                Collections.unmodifiableMap(refMap),
                1,
                10,
                8,
                Collections.unmodifiableMap(poolMap),
                2,
                4,
                Collections.unmodifiableMap(speedMap),
                0.26,
                0.18,
                28.0,
                128.0,
                152.0,
                Collections.unmodifiableMap(fleetMap),
                20,
                900,
                1
        );
    }

    public static LogisticsConfig loadOrCreate(Path path) throws IOException {
        LogisticsConfig def = defaults();
        if (!Files.exists(path)) {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
            Files.writeString(path, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in logistics.json");
        }
        return parse(el.getAsJsonObject());
    }

    public static LogisticsConfig parse(JsonObject o) {
        LogisticsConfig fb = defaults();
        int prodInterval = Math.max(5, getInt(o, "outpostProductionIntervalSeconds", fb.outpostProductionIntervalSeconds()));
        int maxPad = Math.max(1, Math.min(16, getInt(o, "outpostPadMaxCrates", fb.outpostPadMaxCrates())));
        Map<Integer, Integer> yieldMap = parseIntMap(o, "rawOreAlloyYieldByTier", fb.rawOreAlloyYieldByTier(), 1, 1000);
        int upkeepMax = Math.max(30, getInt(o, "outpostUpkeepMaxSeconds", fb.outpostUpkeepMaxSeconds()));
        int upkeepRestore = Math.max(30, getInt(o, "outpostUpkeepCrateRestoreSeconds", fb.outpostUpkeepCrateRestoreSeconds()));
        Map<Integer, Double> drainMap = parseDoubleMap(o, "outpostUpkeepDrainMultByTier", fb.outpostUpkeepDrainMultByTier(), 0.1, 20.0);
        Map<Integer, Integer> refMap = parseIntMap(o, "hqRefinerySecondsByTier", fb.hqRefinerySecondsByTier(), 1, 600);
        int prepAlloy = Math.max(0, getInt(o, "upkeepCratePrepAlloyCost", fb.upkeepCratePrepAlloyCost()));
        int prepCredits = Math.max(0, getInt(o, "upkeepCratePrepCreditsCost", fb.upkeepCratePrepCreditsCost()));
        int bufferTarget = Math.max(1, Math.min(64, getInt(o, "hqUpkeepBufferTarget", fb.hqUpkeepBufferTarget())));
        Map<Integer, Integer> poolMap = parseIntMap(o, "convoyPoolCapByLogisticsTier", fb.convoyPoolCapByLogisticsTier(), 1, 32);
        int startCount = Math.max(1, Math.min(16, getInt(o, "convoyStartingCount", fb.convoyStartingCount())));
        int cap = Math.max(1, Math.min(8, getInt(o, "convoyTruckCapacity", fb.convoyTruckCapacity())));
        Map<Integer, Double> speedMap = parseDoubleMap(o, "convoySpeedByRoadTier", fb.convoySpeedByRoadTier(), 0.10, 2.0);
        double hqSpd = Math.max(0.10, Math.min(1.5, getDouble(o, "convoyHqSpeed", fb.convoyHqSpeed())));
        double revSpd = Math.max(0.08, Math.min(1.0, getDouble(o, "convoyReverseSpeed", fb.convoyReverseSpeed())));
        double revThresh = Math.max(6.0, Math.min(120.0, getDouble(o, "convoyReverseThresholdMeters", fb.convoyReverseThresholdMeters())));
        double matRad = Math.max(32.0, getDouble(o, "convoyMaterializeRadius", fb.convoyMaterializeRadius()));
        double dematRad = Math.max(matRad + 8.0, getDouble(o, "convoyDematerializeRadius", fb.convoyDematerializeRadius()));
        Map<Integer, Integer> fleetMap = parseIntMap(o, "teamPlayerFleetCapByAirpadTier", fb.teamPlayerFleetCapByAirpadTier(), 1, 64);
        int towCombat = Math.max(1, getInt(o, "fleetTowOutOfCombatSeconds", fb.fleetTowOutOfCombatSeconds()));
        int roadIdle = Math.max(10, getInt(o, "fleetRoadIdleAutoTowSeconds", fb.fleetRoadIdleAutoTowSeconds()));
        int slowAmp = Math.max(0, Math.min(5, getInt(o, "heavyCarrySlownessAmplifier", fb.heavyCarrySlownessAmplifier())));

        return new LogisticsConfig(
                prodInterval, maxPad, yieldMap, upkeepMax, upkeepRestore, drainMap,
                refMap, prepAlloy, prepCredits, bufferTarget, poolMap, startCount, cap,
                speedMap, hqSpd, revSpd, revThresh, matRad, dematRad,
                fleetMap, towCombat, roadIdle, slowAmp
        );
    }

    public static String toPrettyJson(LogisticsConfig c) {
        return GSON.toJson(c);
    }

    public int alloyYieldForTier(int tier) {
        int clamped = Math.max(1, Math.min(5, tier));
        return rawOreAlloyYieldByTier.getOrDefault(clamped, clamped * 4);
    }

    public double upkeepDrainMultForTier(int tier) {
        int clamped = Math.max(1, Math.min(5, tier));
        return outpostUpkeepDrainMultByTier.getOrDefault(clamped, 1.0);
    }

    public int refinerySecondsForLogisticsTier(int tier) {
        int clamped = Math.max(0, Math.min(5, tier));
        return hqRefinerySecondsByTier.getOrDefault(clamped, 30);
    }

    public int convoyPoolCapForLogisticsTier(int tier) {
        int clamped = Math.max(0, Math.min(5, tier));
        return convoyPoolCapByLogisticsTier.getOrDefault(clamped, 2);
    }

    public double convoySpeedForRoadTier(int roadTier) {
        int clamped = Math.max(0, Math.min(5, roadTier));
        return convoySpeedByRoadTier.getOrDefault(clamped, 0.45);
    }

    public int teamPlayerFleetCapForAirpadTier(int airpadTier) {
        int clamped = Math.max(0, Math.min(5, airpadTier));
        return teamPlayerFleetCapByAirpadTier.getOrDefault(clamped, 3);
    }

    private static Map<Integer, Integer> parseIntMap(
            JsonObject o, String key, Map<Integer, Integer> fallback, int minVal, int maxVal
    ) {
        if (!o.has(key)) return fallback;
        if (!o.get(key).isJsonObject()) {
            throw new IllegalArgumentException("Expected object for '" + key + "'");
        }
        Map<Integer, Integer> out = new LinkedHashMap<>(fallback);
        JsonObject sub = o.getAsJsonObject(key);
        for (String k : sub.keySet()) {
            int tier = parseTierKey(k, key);
            int val = Math.max(minVal, Math.min(maxVal, getInt(sub, k, out.getOrDefault(tier, minVal))));
            out.put(tier, val);
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<Integer, Double> parseDoubleMap(
            JsonObject o, String key, Map<Integer, Double> fallback, double minVal, double maxVal
    ) {
        if (!o.has(key)) return fallback;
        if (!o.get(key).isJsonObject()) {
            throw new IllegalArgumentException("Expected object for '" + key + "'");
        }
        Map<Integer, Double> out = new LinkedHashMap<>(fallback);
        JsonObject sub = o.getAsJsonObject(key);
        for (String k : sub.keySet()) {
            int tier = parseTierKey(k, key);
            double val = Math.max(minVal, Math.min(maxVal, getDouble(sub, k, out.getOrDefault(tier, minVal))));
            out.put(tier, val);
        }
        return Collections.unmodifiableMap(out);
    }

    private static int parseTierKey(String k, String mapName) {
        try {
            return Integer.parseInt(k.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid tier key '" + k + "' in '" + mapName + "'");
        }
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        return (int) d;
    }

    private static double getDouble(JsonObject o, String k, double fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected number for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Expected finite number for '" + k + "'");
        }
        return d;
    }
}
