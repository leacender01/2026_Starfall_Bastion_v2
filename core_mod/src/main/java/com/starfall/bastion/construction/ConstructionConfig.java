package com.starfall.bastion.construction;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java configuration for Phase 2 fast construction, 180m corridor enforcement,
 * Builder/Repair Hammer, Sapper tools, and Heavy Sapper Crates.
 * Backed by config/starfall/construction.json and hot-reloaded atomically via /starfall reload.
 */
public record ConstructionConfig(
        int corridorHalfWidth,
        int corridorWarnMargin,
        int corridorRoadChainTolerance,
        int outdoorNormalMaxLiftAboveSurface,
        int outdoorFortFrameMaxLiftAboveSurface,
        Set<String> outsideCorridorExemptBlocks,
        Set<String> outsideCorridorExemptNamespaces,
        HammerConfig hammer,
        SapperToolsConfig sapperTools,
        Map<String, HeavyCrateConfig> heavyCrates,
        Map<Integer, SlotCostConfig> slotUpgradeCosts
) {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public record LineWallStyle(
            String id,
            String label,
            boolean progressive,
            int height,
            String primaryBlock,
            String capBlock,
            int creditsPerMeter,
            int alloyPerNBlocks,
            int alloyBlocksInterval
    ) {}

    public record MineSpurConfig(
            int maxLength,
            int width,
            int creditsPerMeter,
            int alloyPerSegment,
            String surfaceBlock,
            String edgeBlock
    ) {}

    public record MineSpurStyle(
            String id,
            String label,
            int width,
            String surfaceBlock,
            String centerBlock,
            String edgeBlock,
            String railingBlock,
            String subBaseBlock,
            int creditsPerMeter,
            int alloyPerSegment
    ) {}

    public record HammerConfig(
            int progressiveBlockBudgetPerStrike,
            double foxholeProgressiveSpeedMultiplier,
            double coopBonusPerExtraPlayer,
            double coopMaxMultiplier,
            int salvageHoldTicks,
            int salvageGraceSeconds,
            double salvagePostGraceRatio,
            int ghostRepairCreditsPerBatch,
            int ghostRepairBlocksPerClick,
            int ghostRepairRadius,
            int vehicleFlipHoldTicks,
            double vehicleFlipMaxDist,
            int vehicleRepairCredits,
            int vehicleHeavyRepairAlloy,
            int lineWallMaxLength,
            Map<String, LineWallStyle> lineWallStyles,
            MineSpurConfig mineSpur,
            Map<String, MineSpurStyle> mineSpurStyles
    ) {}

    public record SapperToolsConfig(
            int trenchMaxDepthBelowSurface,
            int craterFillCreditsPerUse,
            int axeMaxBlocksPerSwing
    ) {}

    public record HeavyCrateConfig(
            String crateId,
            String label,
            String blueprintId,
            boolean progressive,
            boolean corridorRequired,
            int creditsCost,
            int alloyCost,
            int maxCap,
            String entityType,
            double entityOffsetY,
            int resupplyCredits,
            String resupplyAmmoItem,
            int resupplyAmmoCount,
            String initialAmmoItem,
            int initialAmmoCount
    ) {
        public HeavyCrateConfig(
                String crateId, String label, String blueprintId, boolean progressive, boolean corridorRequired,
                int creditsCost, int alloyCost, int maxCap, String entityType, double entityOffsetY,
                int resupplyCredits, String resupplyAmmoItem, int resupplyAmmoCount
        ) {
            this(crateId, label, blueprintId, progressive, corridorRequired, creditsCost, alloyCost, maxCap,
                    entityType, entityOffsetY, resupplyCredits, resupplyAmmoItem, resupplyAmmoCount, "", 0);
        }
    }

    public record SlotCostConfig(
            long credits,
            int alloy,
            long techCores
    ) {}

    public static ConstructionConfig defaults() {
        Map<String, LineWallStyle> styles = new LinkedHashMap<>();
        styles.put("sandbag_wall", new LineWallStyle(
                "sandbag_wall", "戰地沙包掩體牆", true, 2,
                "fcp:hesco_sand", "superbwarfare:sandbag", 3, 0, 0
        ));
        styles.put("barbed_wire", new LineWallStyle(
                "barbed_wire", "防步兵鐵絲網阻絕帶", true, 1,
                "superbwarfare:barbed_wire", "superbwarfare:barbed_wire", 2, 0, 0
        ));
        styles.put("steel_bastion_wall", new LineWallStyle(
                "steel_bastion_wall", "重裝鋼板防壁", true, 3,
                "oritech:iron_plating_block", "factory_blocks:large_plating", 6, 1, 4
        ));

        Map<String, MineSpurStyle> roadStyles = new LinkedHashMap<>();
        roadStyles.put("gravel_spur_3w", new MineSpurStyle(
                "gravel_spur_3w", "3 寬野戰碎石支路", 3,
                "minecraft:coarse_dirt", "minecraft:gravel", "minecraft:andesite", "", "minecraft:cobblestone",
                2, 0
        ));
        roadStyles.put("asphalt_road_3w", new MineSpurStyle(
                "asphalt_road_3w", "3 寬軍用深板岩標準路", 3,
                "minecraft:polished_deepslate", "minecraft:polished_deepslate", "minecraft:deepslate_bricks", "", "minecraft:stone_bricks",
                3, 0
        ));
        roadStyles.put("convoy_highway_5w", new MineSpurStyle(
                "convoy_highway_5w", "5 寬雙向車隊大道", 5,
                "minecraft:polished_blackstone", "minecraft:smooth_stone", "minecraft:polished_deepslate", "", "minecraft:stone_bricks",
                5, 1
        ));
        roadStyles.put("tactical_bridge_3w", new MineSpurStyle(
                "tactical_bridge_3w", "3 寬鋼板戰術橋", 3,
                "oritech:iron_plating_block", "factory_blocks:large_plating", "minecraft:polished_deepslate", "mcwfences:panelled_metal_fence", "minecraft:deepslate_bricks",
                6, 1
        ));

        Map<String, HeavyCrateConfig> crates = new LinkedHashMap<>();
        crates.put("foxhole_crate", new HeavyCrateConfig(
                "foxhole_crate", "散兵坑工兵貨箱", "json/field_foxhole",
                true, false, 0, 0, 0, "", 1.05, 0, "", 0
        ));
        crates.put("bunker_crate", new HeavyCrateConfig(
                "bunker_crate", "鋼板掩體堡壘貨箱", "json/field_fort_bunker",
                true, true, 30, 0, 0, "", 1.05, 0, "", 0
        ));
        crates.put("fort_frame", new HeavyCrateConfig(
                "fort_frame", "未完工施工框架", "json/field_fort_bunker",
                true, true, 30, 0, 0, "", 1.05, 0, "", 0
        ));
        crates.put("mg_emplacement", new HeavyCrateConfig(
                "mg_emplacement", "重機槍陣地貨箱", "json/field_mg_pit",
                true, true, 0, 0, 8, "fcp:empl_m2", 2.05, 15, "superbwarfare:heavy_ammo", 64, "", 0
        ));
        crates.put("field_artillery", new HeavyCrateConfig(
                "field_artillery", "野戰火砲陣地貨箱", "json/field_artillery_pit",
                true, true, 0, 0, 4, "fcp:empl_zis3", 1.05, 30, "superbwarfare:large_shell_he", 8, "superbwarfare:large_shell_he", 4
        ));

        Map<Integer, SlotCostConfig> slotCosts = new LinkedHashMap<>();
        slotCosts.put(1, new SlotCostConfig(150L, 4, 0L));
        slotCosts.put(2, new SlotCostConfig(350L, 10, 1L));
        slotCosts.put(3, new SlotCostConfig(700L, 20, 2L));
        slotCosts.put(4, new SlotCostConfig(1200L, 36, 4L));
        slotCosts.put(5, new SlotCostConfig(2000L, 60, 6L));

        return new ConstructionConfig(
                180,
                25,
                32,
                4,
                8,
                Set.of("starfall_bastion:foxhole_crate", "starfall_bastion:timed_c4"),
                Set.of("superbwarfare", "fcp", "automobility"),
                new HammerConfig(
                        12, 3.0, 0.5, 2.5,
                        40, 60, 0.75,
                        2, 8, 8,
                        60, 6.0, 15, 1,
                        48,
                        Collections.unmodifiableMap(styles),
                        new MineSpurConfig(96, 3, 2, 0, "minecraft:polished_deepslate", "minecraft:deepslate_bricks"),
                        Collections.unmodifiableMap(roadStyles)
                ),
                new SapperToolsConfig(3, 5, 48),
                Collections.unmodifiableMap(crates),
                Collections.unmodifiableMap(slotCosts)
        );
    }

    public static ConstructionConfig loadOrCreate(Path filePath) throws IOException {
        ConstructionConfig def = defaults();
        if (!Files.exists(filePath)) {
            if (filePath.getParent() != null) {
                Files.createDirectories(filePath.getParent());
            }
            Files.writeString(filePath, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(filePath, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("construction.json must be a JSON object");
        }
        return parse(el.getAsJsonObject());
    }

    public static ConstructionConfig parse(JsonObject o) {
        ConstructionConfig fb = defaults();
        int corridorHalf = Math.max(32, getInt(o, "corridorHalfWidth", fb.corridorHalfWidth()));
        int warnMargin = Math.max(5, Math.min(corridorHalf - 1, getInt(o, "corridorWarnMargin", fb.corridorWarnMargin())));
        int chainTol = Math.max(4, getInt(o, "corridorRoadChainTolerance", fb.corridorRoadChainTolerance()));
        int normLift = Math.max(1, getInt(o, "outdoorNormalMaxLiftAboveSurface", fb.outdoorNormalMaxLiftAboveSurface()));
        int fortLift = Math.max(normLift, getInt(o, "outdoorFortFrameMaxLiftAboveSurface", fb.outdoorFortFrameMaxLiftAboveSurface()));

        Set<String> exemptBlocks = readStrSet(o, "outsideCorridorExemptBlocks", fb.outsideCorridorExemptBlocks());
        Set<String> exemptNs = readStrSet(o, "outsideCorridorExemptNamespaces", fb.outsideCorridorExemptNamespaces());

        HammerConfig hm = fb.hammer();
        if (o.has("hammer")) {
            if (!o.get("hammer").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'hammer'");
            }
            JsonObject ho = o.getAsJsonObject("hammer");
            Map<String, LineWallStyle> styles = new LinkedHashMap<>(hm.lineWallStyles());
            if (ho.has("lineWallStyles")) {
                if (!ho.get("lineWallStyles").isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for 'hammer.lineWallStyles'");
                }
                JsonObject so = ho.getAsJsonObject("lineWallStyles");
                styles.clear();
                for (String k : so.keySet()) {
                    if (!so.get(k).isJsonObject()) {
                        throw new IllegalArgumentException("Expected object for style '" + k + "'");
                    }
                    JsonObject st = so.getAsJsonObject(k);
                    String normId = k.trim().toLowerCase(Locale.ROOT);
                    LineWallStyle base = fb.hammer().lineWallStyles().getOrDefault(
                            normId,
                            new LineWallStyle(normId, normId, false, 2, "fcp:hesco_sand", "superbwarfare:sandbag", 3, 0, 0)
                    );
                    styles.put(normId, new LineWallStyle(
                            normId,
                            getStr(st, "label", base.label()),
                            getBool(st, "progressive", base.progressive()),
                            Math.max(1, Math.min(6, getInt(st, "height", base.height()))),
                            getStr(st, "primaryBlock", base.primaryBlock()),
                            getStr(st, "capBlock", base.capBlock()),
                            Math.max(0, getInt(st, "creditsPerMeter", base.creditsPerMeter())),
                            Math.max(0, getInt(st, "alloyPerNBlocks", base.alloyPerNBlocks())),
                            Math.max(0, getInt(st, "alloyBlocksInterval", base.alloyBlocksInterval()))
                    ));
                }
                if (styles.isEmpty()) {
                    throw new IllegalArgumentException("hammer.lineWallStyles must not be empty");
                }
            }

            MineSpurConfig spur = hm.mineSpur();
            if (ho.has("mineSpur")) {
                if (!ho.get("mineSpur").isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for 'hammer.mineSpur'");
                }
                JsonObject ms = ho.getAsJsonObject("mineSpur");
                spur = new MineSpurConfig(
                        Math.max(4, Math.min(256, getInt(ms, "maxLength", spur.maxLength()))),
                        Math.max(1, Math.min(7, getInt(ms, "width", spur.width()))),
                        Math.max(0, getInt(ms, "creditsPerMeter", spur.creditsPerMeter())),
                        Math.max(0, getInt(ms, "alloyPerSegment", spur.alloyPerSegment())),
                        getStr(ms, "surfaceBlock", spur.surfaceBlock()),
                        getStr(ms, "edgeBlock", spur.edgeBlock())
                );
            }

            Map<String, MineSpurStyle> roadStyles = new LinkedHashMap<>(hm.mineSpurStyles());
            if (ho.has("mineSpurStyles")) {
                if (!ho.get("mineSpurStyles").isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for 'hammer.mineSpurStyles'");
                }
                JsonObject rso = ho.getAsJsonObject("mineSpurStyles");
                roadStyles.clear();
                for (String k : rso.keySet()) {
                    if (!rso.get(k).isJsonObject()) {
                        throw new IllegalArgumentException("Expected object for road style '" + k + "'");
                    }
                    JsonObject st = rso.getAsJsonObject(k);
                    String normId = k.trim().toLowerCase(Locale.ROOT);
                    MineSpurStyle base = fb.hammer().mineSpurStyles().getOrDefault(
                            normId,
                            new MineSpurStyle(
                                    normId, normId, 3,
                                    "minecraft:polished_deepslate", "minecraft:polished_deepslate",
                                    "minecraft:deepslate_bricks", "", "minecraft:stone_bricks",
                                    3, 0
                            )
                    );
                    roadStyles.put(normId, new MineSpurStyle(
                            normId,
                            getStr(st, "label", base.label()),
                            Math.max(1, Math.min(7, getInt(st, "width", base.width()))),
                            getStr(st, "surfaceBlock", base.surfaceBlock()),
                            getStr(st, "centerBlock", base.centerBlock()),
                            getStr(st, "edgeBlock", base.edgeBlock()),
                            getStr(st, "railingBlock", base.railingBlock()),
                            getStr(st, "subBaseBlock", base.subBaseBlock()),
                            Math.max(0, getInt(st, "creditsPerMeter", base.creditsPerMeter())),
                            Math.max(0, getInt(st, "alloyPerSegment", base.alloyPerSegment()))
                    ));
                }
                if (roadStyles.isEmpty()) {
                    throw new IllegalArgumentException("hammer.mineSpurStyles must not be empty");
                }
            }

            hm = new HammerConfig(
                    Math.max(1, getInt(ho, "progressiveBlockBudgetPerStrike", hm.progressiveBlockBudgetPerStrike())),
                    Math.max(1.0, Math.min(10.0, getDouble(ho, "foxholeProgressiveSpeedMultiplier", hm.foxholeProgressiveSpeedMultiplier()))),
                    Math.max(0.0, getDouble(ho, "coopBonusPerExtraPlayer", hm.coopBonusPerExtraPlayer())),
                    Math.max(1.0, getDouble(ho, "coopMaxMultiplier", hm.coopMaxMultiplier())),
                    Math.max(10, getInt(ho, "salvageHoldTicks", hm.salvageHoldTicks())),
                    Math.max(0, getInt(ho, "salvageGraceSeconds", hm.salvageGraceSeconds())),
                    Math.max(0.0, Math.min(1.0, getDouble(ho, "salvagePostGraceRatio", hm.salvagePostGraceRatio()))),
                    Math.max(0, getInt(ho, "ghostRepairCreditsPerBatch", hm.ghostRepairCreditsPerBatch())),
                    Math.max(1, getInt(ho, "ghostRepairBlocksPerClick", hm.ghostRepairBlocksPerClick())),
                    Math.max(2, Math.min(24, getInt(ho, "ghostRepairRadius", hm.ghostRepairRadius()))),
                    Math.max(20, getInt(ho, "vehicleFlipHoldTicks", hm.vehicleFlipHoldTicks())),
                    Math.max(2.0, Math.min(16.0, getDouble(ho, "vehicleFlipMaxDist", hm.vehicleFlipMaxDist()))),
                    Math.max(0, getInt(ho, "vehicleRepairCredits", hm.vehicleRepairCredits())),
                    Math.max(0, getInt(ho, "vehicleHeavyRepairAlloy", hm.vehicleHeavyRepairAlloy())),
                    Math.max(4, Math.min(128, getInt(ho, "lineWallMaxLength", hm.lineWallMaxLength()))),
                    Collections.unmodifiableMap(styles),
                    spur,
                    Collections.unmodifiableMap(roadStyles)
            );
        }

        SapperToolsConfig sapper = fb.sapperTools();
        if (o.has("sapperTools")) {
            if (!o.get("sapperTools").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'sapperTools'");
            }
            JsonObject st = o.getAsJsonObject("sapperTools");
            sapper = new SapperToolsConfig(
                    Math.max(1, Math.min(6, getInt(st, "trenchMaxDepthBelowSurface", sapper.trenchMaxDepthBelowSurface()))),
                    Math.max(0, getInt(st, "craterFillCreditsPerUse", sapper.craterFillCreditsPerUse())),
                    Math.max(1, Math.min(128, getInt(st, "axeMaxBlocksPerSwing", sapper.axeMaxBlocksPerSwing())))
            );
        }

        Map<String, HeavyCrateConfig> crates = new LinkedHashMap<>(fb.heavyCrates());
        if (o.has("heavyCrates")) {
            if (!o.get("heavyCrates").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'heavyCrates'");
            }
            JsonObject co = o.getAsJsonObject("heavyCrates");
            for (String k : co.keySet()) {
                if (!co.get(k).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for heavyCrate '" + k + "'");
                }
                JsonObject c = co.getAsJsonObject(k);
                String normId = k.trim().toLowerCase(Locale.ROOT);
                HeavyCrateConfig base = crates.getOrDefault(normId, new HeavyCrateConfig(
                        normId, normId, "json/field_foxhole", false, true, 0, 0, 0, "", 1.05, 0, "", 0
                ));
                crates.put(normId, new HeavyCrateConfig(
                        normId,
                        getStr(c, "label", base.label()),
                        getStr(c, "blueprintId", base.blueprintId()),
                        getBool(c, "progressive", base.progressive()),
                        getBool(c, "corridorRequired", base.corridorRequired()),
                        Math.max(0, getInt(c, "creditsCost", base.creditsCost())),
                        Math.max(0, getInt(c, "alloyCost", base.alloyCost())),
                        Math.max(0, getInt(c, "maxCap", base.maxCap())),
                        getStr(c, "entityType", base.entityType()),
                        getDouble(c, "entityOffsetY", base.entityOffsetY()),
                        Math.max(0, getInt(c, "resupplyCredits", base.resupplyCredits())),
                        getStr(c, "resupplyAmmoItem", base.resupplyAmmoItem()),
                        Math.max(0, getInt(c, "resupplyAmmoCount", base.resupplyAmmoCount())),
                        getStr(c, "initialAmmoItem", base.initialAmmoItem()),
                        Math.max(0, getInt(c, "initialAmmoCount", base.initialAmmoCount()))
                ));
            }
        }

        Map<Integer, SlotCostConfig> slotCosts = new LinkedHashMap<>(fb.slotUpgradeCosts());
        if (o.has("slotUpgradeCosts")) {
            if (!o.get("slotUpgradeCosts").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'slotUpgradeCosts'");
            }
            JsonObject sco = o.getAsJsonObject("slotUpgradeCosts");
            for (String k : sco.keySet()) {
                int tier;
                try {
                    tier = Integer.parseInt(k.trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Invalid slotUpgradeCosts tier key: " + k);
                }
                if (!sco.get(k).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for slotUpgradeCosts[" + k + "]");
                }
                JsonObject sc = sco.getAsJsonObject(k);
                SlotCostConfig base = slotCosts.getOrDefault(tier, new SlotCostConfig(0L, 0, 0L));
                slotCosts.put(tier, new SlotCostConfig(
                        Math.max(0L, getLong(sc, "credits", base.credits())),
                        Math.max(0, getInt(sc, "alloy", base.alloy())),
                        Math.max(0L, getLong(sc, "techCores", base.techCores()))
                ));
            }
        }

        return new ConstructionConfig(
                corridorHalf,
                warnMargin,
                chainTol,
                normLift,
                fortLift,
                exemptBlocks,
                exemptNs,
                hm,
                sapper,
                Collections.unmodifiableMap(crates),
                Collections.unmodifiableMap(slotCosts)
        );
    }

    public static String toPrettyJson(ConstructionConfig c) {
        return GSON.toJson(c);
    }

    public LineWallStyle firstWallStyle() {
        return hammer.lineWallStyles().values().stream().findFirst().orElse(null);
    }

    public LineWallStyle findWallStyle(String id) {
        if (id == null) return firstWallStyle();
        LineWallStyle s = hammer.lineWallStyles().get(id.toLowerCase(Locale.ROOT));
        return s != null ? s : firstWallStyle();
    }

    public List<String> wallStyleIds() {
        return List.copyOf(hammer.lineWallStyles().keySet());
    }

    public MineSpurStyle firstRoadStyle() {
        return hammer.mineSpurStyles().values().stream().findFirst().orElse(null);
    }

    public MineSpurStyle findRoadStyle(String id) {
        if (id == null) return firstRoadStyle();
        MineSpurStyle s = hammer.mineSpurStyles().get(id.toLowerCase(Locale.ROOT));
        return s != null ? s : firstRoadStyle();
    }

    public List<String> roadStyleIds() {
        return List.copyOf(hammer.mineSpurStyles().keySet());
    }

    public HeavyCrateConfig findCrate(String cratePath) {
        if (cratePath == null) return null;
        String key = cratePath.contains(":") ? cratePath.substring(cratePath.indexOf(':') + 1) : cratePath;
        return heavyCrates.get(key.toLowerCase(Locale.ROOT));
    }

    public SlotCostConfig slotCostForTier(int targetTier) {
        return slotUpgradeCosts.getOrDefault(targetTier, new SlotCostConfig(0L, 0, 0L));
    }

    private static Set<String> readStrSet(JsonObject o, String key, Set<String> fallback) {
        if (!o.has(key)) return fallback;
        if (!o.get(key).isJsonArray()) {
            throw new IllegalArgumentException("Expected array for key '" + key + "'");
        }
        Set<String> out = new LinkedHashSet<>();
        JsonArray arr = o.getAsJsonArray(key);
        for (JsonElement el : arr) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected string in '" + key + "'");
            }
            String s = el.getAsString().trim().toLowerCase(Locale.ROOT);
            if (!s.isEmpty()) out.add(s);
        }
        return Set.copyOf(out);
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

    private static long getLong(JsonObject o, String k, long fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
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
