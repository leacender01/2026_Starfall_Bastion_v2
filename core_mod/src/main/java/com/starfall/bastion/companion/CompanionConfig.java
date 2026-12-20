package com.starfall.bastion.companion;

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
 * Pure-Java hot-reloadable configuration for Phase 5 single-soldier companion guards
 * (`config/starfall/companions.json`).
 */
public record CompanionConfig(
        Map<Integer, Integer> perPlayerCapByBarracksTier,
        int globalMaxCompanions,
        int recallCooldownSeconds,
        double followTeleportDistance,
        double followStandOffMin,
        double followStandOffMax,
        int coverSearchRadius,
        double convoyYieldForwardMeters,
        double convoyYieldLateralMeters,
        double convoyYieldProximityMeters,
        int medicReviveSeconds,
        float medicReviveHealRatio,
        int nonMedicReviveSeconds,
        float nonMedicReviveHealHp,
        int medicAuraHealIntervalTicks,
        float medicAuraHealAmount,
        double medicAuraHealRadius,
        int sapperRepairIntervalTicks,
        double sapperRepairRadius,
        float sapperRepairHp,
        double rescueDetectRadius,
        int aiTickSliceStride,
        Map<String, RoleDef> roles
) {
    public record RoleDef(
            String roleId,
            String label,
            String gunId,
            String ammoId,
            long creditsCost,
            int alloyCost,
            int minBarracksTier,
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
            double splashRadius,
            float splashDamage,
            double armorPriorityWeight,
            boolean canAutoRepair,
            boolean isMedic,
            boolean isAntiTank,
            boolean isMarksman
    ) {}

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static CompanionConfig defaults() {
        Map<Integer, Integer> caps = new LinkedHashMap<>();
        caps.put(0, 2);
        caps.put(1, 3);
        caps.put(2, 4);
        caps.put(3, 5);
        caps.put(4, 6);
        caps.put(5, 6);

        Map<String, RoleDef> roles = new LinkedHashMap<>();
        roles.put("rifleman", new RoleDef(
                "rifleman", "步槍兵 (Rifleman)", "tacz:m4a1", "tacz:556x45",
                40L, 0, 0, 40.0, 8.0, 0.31, 34.0, 6.0,
                30, 46, 6, 6.5f, 3.4f, 2.2f, 0.0, 0.0f, 1.0,
                false, false, false, false
        ));
        roles.put("sapper", new RoleDef(
                "sapper", "工兵 (Sapper)", "tacz:spas_12", "tacz:12g",
                45L, 0, 0, 44.0, 10.0, 0.31, 18.0, 2.5,
                6, 58, 18, 10.5f, 2.6f, 4.5f, 0.0, 0.0f, 0.8,
                true, false, false, false
        ));
        roles.put("heavy", new RoleDef(
                "heavy", "重裝火力 (Heavy)", "tacz:m249", "tacz:556x45",
                85L, 2, 0, 72.0, 16.0, 0.27, 36.0, 8.0,
                75, 84, 4, 5.5f, 3.5f, 3.0f, 0.0, 0.0f, 1.1,
                false, false, false, false
        ));
        roles.put("medic", new RoleDef(
                "medic", "醫療兵 (Medic)", "tacz:ump45", "tacz:45acp",
                75L, 1, 0, 38.0, 8.0, 0.34, 26.0, 6.0,
                25, 44, 6, 5.0f, 3.0f, 2.6f, 0.0, 0.0f, 0.9,
                false, true, false, false
        ));
        roles.put("marksman", new RoleDef(
                "marksman", "精準射手 (Marksman)", "tacz:m700", "tacz:308",
                80L, 2, 0, 36.0, 6.0, 0.31, 52.0, 16.0,
                5, 64, 26, 18.0f, 4.4f, 0.6f, 0.0, 0.0f, 1.3,
                false, false, false, true
        ));
        roles.put("at", new RoleDef(
                "at", "反裝甲兵 (AT)", "tacz:rpg7", "tacz:rpg_rocket",
                110L, 3, 0, 48.0, 12.0, 0.28, 42.0, 12.0,
                1, 90, 40, 24.0f, 2.4f, 1.2f, 4.5, 20.0f, 3.5,
                false, false, true, false
        ));

        return new CompanionConfig(
                Collections.unmodifiableMap(caps),
                24, 15, 48.0, 2.8, 6.5, 8,
                12.0, 4.0, 6.0,
                5, 0.5f, 10, 6.0f,
                80, 2.5f, 12.0,
                60, 8.0, 4.0f,
                40.0, 2,
                Collections.unmodifiableMap(roles)
        );
    }

    public int perPlayerCap(int barracksTier) {
        int t = Math.max(0, Math.min(5, barracksTier));
        Integer direct = perPlayerCapByBarracksTier.get(t);
        if (direct != null) return Math.max(1, direct);
        for (int k = t; k >= 0; k--) {
            Integer v = perPlayerCapByBarracksTier.get(k);
            if (v != null) return Math.max(1, v);
        }
        return 2;
    }

    public RoleDef role(String roleId) {
        if (roleId == null) return null;
        return roles.get(roleId.trim().toLowerCase(Locale.ROOT));
    }

    public static CompanionConfig loadOrCreate(Path file) throws IOException {
        CompanionConfig def = defaults();
        if (!Files.exists(file)) {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in companions.json");
        }
        return parse(el.getAsJsonObject(), def);
    }

    public static CompanionConfig parse(JsonObject o, CompanionConfig fb) {
        Map<Integer, Integer> caps = readTierIntMap(o, "perPlayerCapByBarracksTier", fb.perPlayerCapByBarracksTier());
        int globalMax = Math.max(1, Math.min(64, getInt(o, "globalMaxCompanions", fb.globalMaxCompanions())));
        int recallCd = Math.max(0, getInt(o, "recallCooldownSeconds", fb.recallCooldownSeconds()));
        double tpDist = Math.max(12.0, getDouble(o, "followTeleportDistance", fb.followTeleportDistance()));
        double standMin = Math.max(1.5, getDouble(o, "followStandOffMin", fb.followStandOffMin()));
        double standMax = Math.max(standMin + 0.5, getDouble(o, "followStandOffMax", fb.followStandOffMax()));
        int coverRad = Math.max(3, Math.min(16, getInt(o, "coverSearchRadius", fb.coverSearchRadius())));
        double yFwd = Math.max(4.0, getDouble(o, "convoyYieldForwardMeters", fb.convoyYieldForwardMeters()));
        double yLat = Math.max(2.0, getDouble(o, "convoyYieldLateralMeters", fb.convoyYieldLateralMeters()));
        double yProx = Math.max(2.0, getDouble(o, "convoyYieldProximityMeters", fb.convoyYieldProximityMeters()));
        int medRevSec = Math.max(1, getInt(o, "medicReviveSeconds", fb.medicReviveSeconds()));
        float medRevRatio = Math.max(0.1f, Math.min(1.0f, (float) getDouble(o, "medicReviveHealRatio", fb.medicReviveHealRatio())));
        int nonMedRevSec = Math.max(1, getInt(o, "nonMedicReviveSeconds", fb.nonMedicReviveSeconds()));
        float nonMedRevHp = Math.max(1.0f, (float) getDouble(o, "nonMedicReviveHealHp", fb.nonMedicReviveHealHp()));
        int auraInt = Math.max(20, getInt(o, "medicAuraHealIntervalTicks", fb.medicAuraHealIntervalTicks()));
        float auraHp = Math.max(0.5f, (float) getDouble(o, "medicAuraHealAmount", fb.medicAuraHealAmount()));
        double auraRad = Math.max(2.0, getDouble(o, "medicAuraHealRadius", fb.medicAuraHealRadius()));
        int repInt = Math.max(20, getInt(o, "sapperRepairIntervalTicks", fb.sapperRepairIntervalTicks()));
        double repRad = Math.max(2.0, getDouble(o, "sapperRepairRadius", fb.sapperRepairRadius()));
        float repHp = Math.max(0.5f, (float) getDouble(o, "sapperRepairHp", fb.sapperRepairHp()));
        double rescueRad = Math.max(8.0, getDouble(o, "rescueDetectRadius", fb.rescueDetectRadius()));
        int stride = Math.max(1, Math.min(10, getInt(o, "aiTickSliceStride", fb.aiTickSliceStride())));

        Map<String, RoleDef> parsedRoles = new LinkedHashMap<>();
        if (o.has("roles")) {
            if (!o.get("roles").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'roles'");
            }
            JsonObject ro = o.getAsJsonObject("roles");
            for (String key : ro.keySet()) {
                if (!ro.get(key).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for role '" + key + "'");
                }
                String norm = key.trim().toLowerCase(Locale.ROOT);
                RoleDef base = fb.roles().getOrDefault(norm,
                        fb.roles().getOrDefault("rifleman", defaults().roles().get("rifleman")));
                JsonObject r = ro.getAsJsonObject(key);
                parsedRoles.put(norm, new RoleDef(
                        norm,
                        getStr(r, "label", base.label()),
                        getStr(r, "gunId", base.gunId()),
                        getStr(r, "ammoId", base.ammoId()),
                        Math.max(0L, getLong(r, "creditsCost", base.creditsCost())),
                        Math.max(0, getInt(r, "alloyCost", base.alloyCost())),
                        Math.max(0, Math.min(5, getInt(r, "minBarracksTier", base.minBarracksTier()))),
                        Math.max(10.0, getDouble(r, "maxHp", base.maxHp())),
                        Math.max(0.0, getDouble(r, "armor", base.armor())),
                        Math.max(0.15, Math.min(0.6, getDouble(r, "moveSpeed", base.moveSpeed()))),
                        Math.max(6.0, getDouble(r, "engageRange", base.engageRange())),
                        Math.max(0.0, getDouble(r, "minPreferredRange", base.minPreferredRange())),
                        Math.max(1, getInt(r, "magSize", base.magSize())),
                        Math.max(5, getInt(r, "reloadTicks", base.reloadTicks())),
                        Math.max(2, getInt(r, "fireIntervalTicks", base.fireIntervalTicks())),
                        Math.max(1.0f, (float) getDouble(r, "bulletDamage", base.bulletDamage())),
                        Math.max(0.5f, (float) getDouble(r, "bulletSpeed", base.bulletSpeed())),
                        Math.max(0.0f, (float) getDouble(r, "spreadDeg", base.spreadDeg())),
                        Math.max(0.0, getDouble(r, "splashRadius", base.splashRadius())),
                        Math.max(0.0f, (float) getDouble(r, "splashDamage", base.splashDamage())),
                        Math.max(0.1, getDouble(r, "armorPriorityWeight", base.armorPriorityWeight())),
                        getBool(r, "canAutoRepair", base.canAutoRepair()),
                        getBool(r, "isMedic", base.isMedic()),
                        getBool(r, "isAntiTank", base.isAntiTank()),
                        getBool(r, "isMarksman", base.isMarksman())
                ));
            }
        } else {
            parsedRoles.putAll(fb.roles());
        }

        if (parsedRoles.isEmpty()) {
            throw new IllegalArgumentException("companions.json 'roles' cannot be empty");
        }

        return new CompanionConfig(
                Collections.unmodifiableMap(caps),
                globalMax, recallCd, tpDist, standMin, standMax, coverRad,
                yFwd, yLat, yProx,
                medRevSec, medRevRatio, nonMedRevSec, nonMedRevHp,
                auraInt, auraHp, auraRad,
                repInt, repRad, repHp,
                rescueRad, stride,
                Collections.unmodifiableMap(parsedRoles)
        );
    }

    public static String toPrettyJson(CompanionConfig c) {
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Integer> caps = new LinkedHashMap<>();
        c.perPlayerCapByBarracksTier().forEach((k, v) -> caps.put(String.valueOf(k), v));
        root.put("perPlayerCapByBarracksTier", caps);
        root.put("globalMaxCompanions", c.globalMaxCompanions());
        root.put("recallCooldownSeconds", c.recallCooldownSeconds());
        root.put("followTeleportDistance", c.followTeleportDistance());
        root.put("followStandOffMin", c.followStandOffMin());
        root.put("followStandOffMax", c.followStandOffMax());
        root.put("coverSearchRadius", c.coverSearchRadius());
        root.put("convoyYieldForwardMeters", c.convoyYieldForwardMeters());
        root.put("convoyYieldLateralMeters", c.convoyYieldLateralMeters());
        root.put("convoyYieldProximityMeters", c.convoyYieldProximityMeters());
        root.put("medicReviveSeconds", c.medicReviveSeconds());
        root.put("medicReviveHealRatio", c.medicReviveHealRatio());
        root.put("nonMedicReviveSeconds", c.nonMedicReviveSeconds());
        root.put("nonMedicReviveHealHp", c.nonMedicReviveHealHp());
        root.put("medicAuraHealIntervalTicks", c.medicAuraHealIntervalTicks());
        root.put("medicAuraHealAmount", c.medicAuraHealAmount());
        root.put("medicAuraHealRadius", c.medicAuraHealRadius());
        root.put("sapperRepairIntervalTicks", c.sapperRepairIntervalTicks());
        root.put("sapperRepairRadius", c.sapperRepairRadius());
        root.put("sapperRepairHp", c.sapperRepairHp());
        root.put("rescueDetectRadius", c.rescueDetectRadius());
        root.put("aiTickSliceStride", c.aiTickSliceStride());
        Map<String, Object> roleMap = new LinkedHashMap<>();
        for (Map.Entry<String, RoleDef> e : c.roles().entrySet()) {
            RoleDef r = e.getValue();
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("label", r.label());
            rm.put("gunId", r.gunId());
            rm.put("ammoId", r.ammoId());
            rm.put("creditsCost", r.creditsCost());
            rm.put("alloyCost", r.alloyCost());
            rm.put("minBarracksTier", r.minBarracksTier());
            rm.put("maxHp", r.maxHp());
            rm.put("armor", r.armor());
            rm.put("moveSpeed", r.moveSpeed());
            rm.put("engageRange", r.engageRange());
            rm.put("minPreferredRange", r.minPreferredRange());
            rm.put("magSize", r.magSize());
            rm.put("reloadTicks", r.reloadTicks());
            rm.put("fireIntervalTicks", r.fireIntervalTicks());
            rm.put("bulletDamage", r.bulletDamage());
            rm.put("bulletSpeed", r.bulletSpeed());
            rm.put("spreadDeg", r.spreadDeg());
            rm.put("splashRadius", r.splashRadius());
            rm.put("splashDamage", r.splashDamage());
            rm.put("armorPriorityWeight", r.armorPriorityWeight());
            rm.put("canAutoRepair", r.canAutoRepair());
            rm.put("isMedic", r.isMedic());
            rm.put("isAntiTank", r.isAntiTank());
            rm.put("isMarksman", r.isMarksman());
            roleMap.put(e.getKey(), rm);
        }
        root.put("roles", roleMap);
        return GSON.toJson(root);
    }

    private static Map<Integer, Integer> readTierIntMap(JsonObject o, String key, Map<Integer, Integer> fb) {
        if (!o.has(key)) return fb;
        if (!o.get(key).isJsonObject()) {
            throw new IllegalArgumentException("Expected object for '" + key + "'");
        }
        Map<Integer, Integer> out = new LinkedHashMap<>(fb);
        JsonObject mo = o.getAsJsonObject(key);
        for (String k : mo.keySet()) {
            int tier = Integer.parseInt(k.trim());
            out.put(tier, Math.max(1, getInt(mo, k, out.getOrDefault(tier, 2))));
        }
        return out;
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected exact integer for '" + k + "'");
        }
        return (int) d;
    }

    private static long getLong(JsonObject o, String k, long fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected exact integer for '" + k + "'");
        }
        return el.getAsLong();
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

    private static boolean getBool(JsonObject o, String k, boolean fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected boolean for '" + k + "'");
        }
        return el.getAsBoolean();
    }

    private static String getStr(JsonObject o, String k, String fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string for '" + k + "'");
        }
        return el.getAsString();
    }
}
