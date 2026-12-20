package com.starfall.bastion.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.companion.CompanionConfig;
import com.starfall.bastion.companion.MerchantConfig;
import com.starfall.bastion.construction.ConstructionConfig;
import com.starfall.bastion.defense.DefenseConfig;
import com.starfall.bastion.logistics.LogisticsConfig;
import com.starfall.bastion.warfront.WarfrontConfig;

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
import java.util.regex.Pattern;

/**
 * Immutable thread-safe hot-reloadable configuration snapshot loaded from config/starfall/*.json.
 */
public final class StarfallConfig {
    public record DifficultyPreset(String label, double mobHpMult, double mobCountMult, double creditDropMult) {}

    public record CoreRules(
            int coreMaxHp,
            int dawnSnapshotKeepDays,
            int pauseDaytimeMaxTick,
            int pauseCombatRadius,
            int downedBleedoutSeconds,
            int reviveDurationSeconds,
            int selfReviveCooldownSeconds,
            float selfReviveHealHp,
            int citadelMinDistance,
            int citadelMaxDistance,
            long startingCredits,
            long startingTechCores,
            Map<String, DifficultyPreset> difficulties
    ) {}

    public record SpawnRules(
            boolean suppressVanillaPassiveAnimals,
            boolean suppressHostileMonsters,
            Set<String> blockedCategories,
            Set<String> blockedEntityTypes,
            Set<String> exemptEntityTypes,
            Set<String> exemptNamespaces,
            Set<String> allowedSpawnTypes
    ) {
        public SpawnRules(
                boolean suppressVanillaPassiveAnimals,
                Set<String> blockedCategories,
                Set<String> blockedEntityTypes,
                Set<String> exemptEntityTypes,
                Set<String> exemptNamespaces,
                Set<String> allowedSpawnTypes
        ) {
            this(suppressVanillaPassiveAnimals, false, blockedCategories, blockedEntityTypes, exemptEntityTypes, exemptNamespaces, allowedSpawnTypes);
        }
    }

    public record RecipeFilterRules(
            Set<String> blockedNamespaces,
            Map<String, Pattern> allowlistedOutputByNsCompiled,
            List<Pattern> blockedOutputCompiled,
            List<Pattern> blockedRecipeIdCompiled,
            Set<String> blockedPlayerItemNamespaces,
            List<Pattern> blockedPlayerItemCompiled
    ) {}

    public record LootRules(
            boolean clearVanillaJunkDrops,
            int baseHostileCredits,
            int eliteHostileCredits,
            double eliteTechCoreChance,
            int bossTechCoreDrop,
            Set<String> junkExactIds,
            List<String> junkIdPrefixes
    ) {}

    public record Snapshot(
            CoreRules core,
            SpawnRules spawns,
            RecipeFilterRules recipeFilters,
            LootRules loot,
            BuildingConfig buildings,
            ConstructionConfig construction,
            LogisticsConfig logistics,
            DefenseConfig defense,
            CompanionConfig companions,
            MerchantConfig merchants,
            WarfrontConfig warfront
    ) {
        public Snapshot(
                CoreRules core,
                SpawnRules spawns,
                RecipeFilterRules recipeFilters,
                LootRules loot,
                BuildingConfig buildings,
                ConstructionConfig construction,
                LogisticsConfig logistics,
                DefenseConfig defense,
                CompanionConfig companions,
                MerchantConfig merchants
        ) {
            this(core, spawns, recipeFilters, loot, buildings, construction, logistics, defense, companions, merchants, WarfrontConfig.defaults());
        }

        public Snapshot(
                CoreRules core,
                SpawnRules spawns,
                RecipeFilterRules recipeFilters,
                LootRules loot,
                BuildingConfig buildings,
                ConstructionConfig construction
        ) {
            this(core, spawns, recipeFilters, loot, buildings, construction, LogisticsConfig.defaults(), DefenseConfig.defaults(), CompanionConfig.defaults(), MerchantConfig.defaults(), WarfrontConfig.defaults());
        }

        public Snapshot(
                CoreRules core,
                SpawnRules spawns,
                RecipeFilterRules recipeFilters,
                LootRules loot,
                BuildingConfig buildings,
                ConstructionConfig construction,
                LogisticsConfig logistics
        ) {
            this(core, spawns, recipeFilters, loot, buildings, construction, logistics, DefenseConfig.defaults(), CompanionConfig.defaults(), MerchantConfig.defaults(), WarfrontConfig.defaults());
        }

        public Snapshot(
                CoreRules core,
                SpawnRules spawns,
                RecipeFilterRules recipeFilters,
                LootRules loot,
                BuildingConfig buildings,
                ConstructionConfig construction,
                LogisticsConfig logistics,
                DefenseConfig defense
        ) {
            this(core, spawns, recipeFilters, loot, buildings, construction, logistics, defense, CompanionConfig.defaults(), MerchantConfig.defaults(), WarfrontConfig.defaults());
        }
    }

    public record ReloadResult(boolean ok, List<String> loadedFiles, List<String> errors) {}

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile Snapshot CURRENT = defaults();

    private StarfallConfig() {}

    public static Snapshot get() {
        return CURRENT;
    }

    public static void setForTest(Snapshot snapshot) {
        if (snapshot != null) {
            CURRENT = snapshot;
        }
    }

    public static Snapshot defaults() {
        Map<String, DifficultyPreset> diffs = new LinkedHashMap<>();
        diffs.put("relaxed", new DifficultyPreset("休閒前哨 (Relaxed)", 0.75, 0.75, 1.25));
        diffs.put("standard", new DifficultyPreset("標準圍城 (Standard)", 1.0, 1.0, 1.0));
        diffs.put("nightmare", new DifficultyPreset("噩夢星蝕 (Nightmare)", 1.5, 1.35, 1.15));
        diffs.put("apocalypse", new DifficultyPreset("末日極端 (Apocalypse)", 2.2, 1.75, 1.4));

        CoreRules core = new CoreRules(
                1000, 3, 12500, 48, 75, 5, 180, 8.0f, 2200, 3000, 120L, 0L,
                Collections.unmodifiableMap(diffs)
        );
        SpawnRules spawns = new SpawnRules(
                true,
                false,
                Set.of("CREATURE", "WATER_CREATURE", "WATER_AMBIENT", "UNDERGROUND_WATER_CREATURE", "AMBIENT", "AXOLOTLS"),
                Set.of("minecraft:iron_golem", "minecraft:allay", "minecraft:snow_golem"),
                Set.of("minecraft:villager", "minecraft:wandering_trader", "easy_npc:humanoid"),
                Set.of("superbwarfare", "fcp", "tacz_turrets", "easy_npc", "starfall_bastion"),
                Set.of("COMMAND", "SPAWN_EGG", "BUCKET", "EVENT", "MOB_SUMMONED", "CONVERSION")
        );
        RecipeFilterRules rf = compileRecipeFilters(
                Set.of("create", "createbigcannons", "ritchiesprojectilelib", "bridge_maker", "ae2", "easy_npc"),
                Map.of(
                        "mffs", "^mffs:(projector|coercion_deriver|fortron_capacitor|frequency_card|blank_card|scale_module|speed_module|capacity_module|dome_module)$",
                        "oritech", "^oritech:(exo_.*|iron_plating_block|carbon_plating_block)$",
                        "celestech", "^celestech:(combat_drone|holotablet|drone_hangar|neural_visor|advanced_neural_visor|surveillance_radar|security_console|telemetry_chip_1|rocket_part)$"
                ),
                List.of(
                        "^mcwdoors:.*(japanese|paper|barn|cottage|western|mystic|nether|bamboo|tropical|swamp|whispering|four_panel|classic_door|beach_door)",
                        "^mcwdoors:wooden_portcullis$",
                        "^mcwlights:.*(framed_torch|candle_holder|chandelier|ceiling_fan_light|soul_classic_street_lamp|soul_double_street_lamp)",
                        "^superbwarfare:(a_10a|j_16|ac_130h|ju_87|kv_16|tom_6)$",
                        "^framedblocks:(framed_wrench|framed_screwdriver|framed_hammer|framed_key|framed_blueprint)$"
                ),
                List.of("^superbwarfare:.*(a_10a|j_16|ac_130h|ju_87|kv_16|tom_6)"),
                Set.of("create", "createbigcannons", "ritchiesprojectilelib", "bridge_maker"),
                List.of(
                        "^superbwarfare:(a_10a|j_16|ac_130h|ju_87|kv_16|tom_6)$",
                        "^framedblocks:(framed_wrench|framed_screwdriver|framed_hammer|framed_key|framed_blueprint)$"
                )
        );
        LootRules loot = new LootRules(
                true, 5, 25, 0.35, 2,
                Set.of("minecraft:rotten_flesh", "minecraft:bone", "minecraft:string", "minecraft:spider_eye"),
                List.of("minecraft:iron_", "minecraft:leather_", "minecraft:chainmail_", "minecraft:golden_", "minecraft:wooden_", "minecraft:stone_", "create:", "createbigcannons:", "ritchiesprojectilelib:")
        );
        return new Snapshot(core, spawns, rf, loot, BuildingConfig.defaults(), ConstructionConfig.defaults(), LogisticsConfig.defaults(), DefenseConfig.defaults(), CompanionConfig.defaults(), MerchantConfig.defaults(), WarfrontConfig.defaults());
    }

    public static synchronized ReloadResult reload(Path starfallConfigDir) {
        List<String> loaded = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        Snapshot prev = CURRENT;
        Snapshot def = defaults();

        try {
            Files.createDirectories(starfallConfigDir);
        } catch (IOException ex) {
            errors.add("mkdir failed: " + ex.getMessage());
            return new ReloadResult(false, loaded, errors);
        }

        CoreRules core = prev.core();
        SpawnRules spawns = prev.spawns();
        RecipeFilterRules rf = prev.recipeFilters();
        LootRules loot = prev.loot();
        BuildingConfig buildings = prev.buildings();
        ConstructionConfig construction = prev.construction();
        LogisticsConfig logistics = prev.logistics();
        DefenseConfig defense = prev.defense();
        CompanionConfig companions = prev.companions();
        MerchantConfig merchants = prev.merchants();
        WarfrontConfig warfront = prev.warfront();

        try {
            Path p = starfallConfigDir.resolve("core.json");
            if (!Files.exists(p)) {
                writeDefaultCore(p, def.core());
            }
            core = parseCore(readJsonObj(p), def.core());
            loaded.add("core.json");
        } catch (Exception ex) {
            errors.add("core.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("spawns.json");
            if (!Files.exists(p)) {
                writeDefaultSpawns(p, def.spawns());
            }
            spawns = parseSpawns(readJsonObj(p), def.spawns());
            loaded.add("spawns.json");
        } catch (Exception ex) {
            errors.add("spawns.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("recipe_filters.json");
            if (!Files.exists(p)) {
                writeDefaultRecipeFilters(p, def.recipeFilters());
            }
            rf = parseRecipeFilters(readJsonObj(p));
            loaded.add("recipe_filters.json");
        } catch (Exception ex) {
            errors.add("recipe_filters.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("loot.json");
            if (!Files.exists(p)) {
                writeDefaultLoot(p, def.loot());
            }
            loot = parseLoot(readJsonObj(p), def.loot());
            loaded.add("loot.json");
        } catch (Exception ex) {
            errors.add("loot.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("buildings.json");
            buildings = BuildingConfig.loadOrCreate(p);
            loaded.add("buildings.json");
        } catch (Exception ex) {
            errors.add("buildings.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("construction.json");
            construction = ConstructionConfig.loadOrCreate(p);
            loaded.add("construction.json");
        } catch (Exception ex) {
            errors.add("construction.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("logistics.json");
            logistics = LogisticsConfig.loadOrCreate(p);
            loaded.add("logistics.json");
        } catch (Exception ex) {
            errors.add("logistics.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("defense.json");
            defense = DefenseConfig.loadOrCreate(p);
            loaded.add("defense.json");
        } catch (Exception ex) {
            errors.add("defense.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("companions.json");
            companions = CompanionConfig.loadOrCreate(p);
            loaded.add("companions.json");
        } catch (Exception ex) {
            errors.add("companions.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("merchants.json");
            merchants = MerchantConfig.loadOrCreate(p);
            loaded.add("merchants.json");
        } catch (Exception ex) {
            errors.add("merchants.json: " + ex.getMessage());
        }

        try {
            Path p = starfallConfigDir.resolve("warfront.json");
            warfront = WarfrontConfig.loadOrCreate(p);
            loaded.add("warfront.json");
        } catch (Exception ex) {
            errors.add("warfront.json: " + ex.getMessage());
        }

        if (errors.isEmpty()) {
            CURRENT = new Snapshot(core, spawns, rf, loot, buildings, construction, logistics, defense, companions, merchants, warfront);
            return new ReloadResult(true, List.copyOf(loaded), List.of());
        }
        // Keep previous snapshot intact if ANY file failed to parse/validate
        return new ReloadResult(false, List.copyOf(loaded), List.copyOf(errors));
    }

    private static JsonObject readJsonObj(Path path) throws IOException {
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object");
        }
        return el.getAsJsonObject();
    }

    private static CoreRules parseCore(JsonObject o, CoreRules fb) {
        int coreMaxHp = Math.max(100, getInt(o, "coreMaxHp", fb.coreMaxHp()));
        int keepDays = Math.max(1, Math.min(10, getInt(o, "dawnSnapshotKeepDays", fb.dawnSnapshotKeepDays())));
        int pauseMaxTick = Math.max(1000, Math.min(23000, getInt(o, "pauseDaytimeMaxTick", fb.pauseDaytimeMaxTick())));
        int pauseRad = Math.max(8, getInt(o, "pauseCombatRadius", fb.pauseCombatRadius()));
        int bleedSec = Math.max(5, getInt(o, "downedBleedoutSeconds", fb.downedBleedoutSeconds()));
        int revSec = Math.max(1, getInt(o, "reviveDurationSeconds", fb.reviveDurationSeconds()));
        int selfCd = Math.max(5, getInt(o, "selfReviveCooldownSeconds", fb.selfReviveCooldownSeconds()));
        float selfHeal = Math.max(1.0f, getFloat(o, "selfReviveHealHp", fb.selfReviveHealHp()));
        int citMin = Math.max(400, getInt(o, "citadelMinDistance", fb.citadelMinDistance()));
        int citMax = Math.max(citMin, getInt(o, "citadelMaxDistance", fb.citadelMaxDistance()));
        long startCred = Math.max(0L, getLong(o, "startingCredits", fb.startingCredits()));
        long startTech = Math.max(0L, getLong(o, "startingTechCores", fb.startingTechCores()));

        Map<String, DifficultyPreset> diffs = new LinkedHashMap<>(fb.difficulties());
        if (o.has("difficulties")) {
            if (!o.get("difficulties").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for key 'difficulties'");
            }
            JsonObject doj = o.getAsJsonObject("difficulties");
            for (String key : doj.keySet()) {
                if (!doj.get(key).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for difficulty '" + key + "'");
                }
                JsonObject p = doj.getAsJsonObject(key);
                String normKey = key.toLowerCase(Locale.ROOT);
                DifficultyPreset base = diffs.getOrDefault(normKey, new DifficultyPreset(key, 1.0, 1.0, 1.0));
                diffs.put(
                        normKey,
                        new DifficultyPreset(
                                getStr(p, "label", base.label()),
                                getPositiveDouble(p, "mobHpMult", base.mobHpMult()),
                                getPositiveDouble(p, "mobCountMult", base.mobCountMult()),
                                getPositiveDouble(p, "creditDropMult", base.creditDropMult())
                        )
                );
            }
        }
        return new CoreRules(
                coreMaxHp, keepDays, pauseMaxTick, pauseRad, bleedSec, revSec,
                selfCd, selfHeal, citMin, citMax, startCred, startTech,
                Collections.unmodifiableMap(diffs)
        );
    }

    private static SpawnRules parseSpawns(JsonObject o, SpawnRules fb) {
        boolean suppress = getBoolStrict(o, "suppressVanillaPassiveAnimals", fb.suppressVanillaPassiveAnimals());
        boolean suppressHostiles = getBoolStrict(o, "suppressHostileMonsters", fb.suppressHostileMonsters());
        Set<String> cats = readStrSet(o, "blockedCategories", true, fb.blockedCategories());
        Set<String> types = readStrSet(o, "blockedEntityTypes", false, fb.blockedEntityTypes());
        Set<String> exemptTypes = readStrSet(o, "exemptEntityTypes", false, fb.exemptEntityTypes());
        Set<String> exemptNs = readStrSet(o, "exemptNamespaces", false, fb.exemptNamespaces());
        Set<String> allowedSpawn = readStrSet(o, "allowedSpawnTypes", true, fb.allowedSpawnTypes());
        return new SpawnRules(suppress, suppressHostiles, cats, types, exemptTypes, exemptNs, allowedSpawn);
    }

    private static RecipeFilterRules parseRecipeFilters(JsonObject o) {
        Set<String> blockedNs = readStrSet(o, "blockedNamespaces", false, Set.of());
        Map<String, String> allowMap = new LinkedHashMap<>();
        if (o.has("allowlistedOutputRegexByNamespace")) {
            if (!o.get("allowlistedOutputRegexByNamespace").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for key 'allowlistedOutputRegexByNamespace'");
            }
            JsonObject ao = o.getAsJsonObject("allowlistedOutputRegexByNamespace");
            for (String k : ao.keySet()) {
                if (!ao.get(k).isJsonPrimitive() || !ao.get(k).getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("Expected regex string for allowlist '" + k + "'");
                }
                allowMap.put(k.trim().toLowerCase(Locale.ROOT), ao.get(k).getAsString());
            }
        }
        List<String> blockedOut = readStrList(o, "blockedOutputRegex");
        List<String> blockedId = readStrList(o, "blockedRecipeIdRegex");
        Set<String> blockedItemNs = readStrSet(o, "blockedPlayerItemNamespaces", false, Set.of());
        List<String> blockedItemRegex = readStrList(o, "blockedPlayerItemRegex");
        return compileRecipeFilters(blockedNs, allowMap, blockedOut, blockedId, blockedItemNs, blockedItemRegex);
    }

    public static RecipeFilterRules compileRecipeFilters(
            Set<String> blockedNamespaces,
            Map<String, String> allowlistedOutputRegexByNamespace,
            List<String> blockedOutputRegex,
            List<String> blockedRecipeIdRegex,
            Set<String> blockedPlayerItemNamespaces,
            List<String> blockedPlayerItemRegex
    ) {
        Map<String, Pattern> compiledAllow = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : allowlistedOutputRegexByNamespace.entrySet()) {
            compiledAllow.put(e.getKey().toLowerCase(Locale.ROOT), Pattern.compile(e.getValue()));
        }
        return new RecipeFilterRules(
                Set.copyOf(blockedNamespaces),
                Collections.unmodifiableMap(compiledAllow),
                compilePatterns(blockedOutputRegex),
                compilePatterns(blockedRecipeIdRegex),
                Set.copyOf(blockedPlayerItemNamespaces),
                compilePatterns(blockedPlayerItemRegex)
        );
    }

    private static LootRules parseLoot(JsonObject o, LootRules fb) {
        boolean clearJunk = getBoolStrict(o, "clearVanillaJunkDrops", fb.clearVanillaJunkDrops());
        int baseCred = Math.max(0, getInt(o, "baseHostileCredits", fb.baseHostileCredits()));
        int eliteCred = Math.max(0, getInt(o, "eliteHostileCredits", fb.eliteHostileCredits()));
        double eliteChance = Math.max(0.0, Math.min(1.0, getDouble(o, "eliteTechCoreChance", fb.eliteTechCoreChance())));
        int bossDrop = Math.max(0, getInt(o, "bossTechCoreDrop", fb.bossTechCoreDrop()));
        Set<String> exact = readStrSet(o, "junkExactIds", false, fb.junkExactIds());
        List<String> rawPrefixes = o.has("junkIdPrefixes") ? readStrList(o, "junkIdPrefixes") : fb.junkIdPrefixes();
        List<String> prefixes = rawPrefixes.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        return new LootRules(clearJunk, baseCred, eliteCred, eliteChance, bossDrop, exact, List.copyOf(prefixes));
    }

    private static List<Pattern> compilePatterns(List<String> raw) {
        List<Pattern> out = new ArrayList<>(raw.size());
        for (String s : raw) {
            if (s != null && !s.isBlank()) {
                out.add(Pattern.compile(s));
            }
        }
        return List.copyOf(out);
    }

    private static Set<String> readStrSet(JsonObject o, String key, boolean upper, Set<String> fallback) {
        if (!o.has(key)) return fallback;
        if (!o.get(key).isJsonArray()) {
            throw new IllegalArgumentException("Expected array for key '" + key + "'");
        }
        Set<String> out = new LinkedHashSet<>();
        for (JsonElement el : o.getAsJsonArray(key)) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected string element in '" + key + "'");
            }
            String v = el.getAsString().trim();
            if (!v.isEmpty()) {
                out.add(upper ? v.toUpperCase(Locale.ROOT) : v.toLowerCase(Locale.ROOT));
            }
        }
        return Set.copyOf(out);
    }

    private static List<String> readStrList(JsonObject o, String key) {
        if (!o.has(key)) return List.of();
        if (!o.get(key).isJsonArray()) {
            throw new IllegalArgumentException("Expected array for key '" + key + "'");
        }
        List<String> out = new ArrayList<>();
        for (JsonElement el : o.getAsJsonArray(key)) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Expected string element in '" + key + "'");
            }
            out.add(el.getAsString().trim());
        }
        return out;
    }

    private static boolean getBoolStrict(JsonObject o, String k, boolean fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected boolean for key '" + k + "'");
        }
        return el.getAsBoolean();
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        Number n = getJsonNumber(o, k);
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for key '" + k + "'");
        }
        return (int) d;
    }

    private static long getLong(JsonObject o, String k, long fb) {
        if (!o.has(k)) return fb;
        Number n = getJsonNumber(o, k);
        double d = n.doubleValue();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for key '" + k + "'");
        }
        return n.longValue();
    }

    private static float getFloat(JsonObject o, String k, float fb) {
        if (!o.has(k)) return fb;
        float v = getJsonNumber(o, k).floatValue();
        if (!Float.isFinite(v)) {
            throw new IllegalArgumentException("Expected finite float for key '" + k + "'");
        }
        return v;
    }

    private static double getDouble(JsonObject o, String k, double fb) {
        if (!o.has(k)) return fb;
        double v = getJsonNumber(o, k).doubleValue();
        if (!Double.isFinite(v)) {
            throw new IllegalArgumentException("Expected finite double for key '" + k + "'");
        }
        return v;
    }

    private static double getPositiveDouble(JsonObject o, String k, double fb) {
        double v = getDouble(o, k, fb);
        if (v <= 0.0) {
            throw new IllegalArgumentException("Expected positive number for key '" + k + "'");
        }
        return v;
    }

    private static Number getJsonNumber(JsonObject o, String k) {
        JsonElement el = o.get(k);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected number for key '" + k + "'");
        }
        return el.getAsNumber();
    }

    private static String getStr(JsonObject o, String k, String fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string for key '" + k + "'");
        }
        return el.getAsString();
    }

    private static void writeDefaultCore(Path p, CoreRules c) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("coreMaxHp", c.coreMaxHp());
        o.addProperty("dawnSnapshotKeepDays", c.dawnSnapshotKeepDays());
        o.addProperty("pauseDaytimeMaxTick", c.pauseDaytimeMaxTick());
        o.addProperty("pauseCombatRadius", c.pauseCombatRadius());
        o.addProperty("downedBleedoutSeconds", c.downedBleedoutSeconds());
        o.addProperty("reviveDurationSeconds", c.reviveDurationSeconds());
        o.addProperty("selfReviveCooldownSeconds", c.selfReviveCooldownSeconds());
        o.addProperty("selfReviveHealHp", c.selfReviveHealHp());
        o.addProperty("citadelMinDistance", c.citadelMinDistance());
        o.addProperty("citadelMaxDistance", c.citadelMaxDistance());
        o.addProperty("startingCredits", c.startingCredits());
        o.addProperty("startingTechCores", c.startingTechCores());
        JsonObject diffs = new JsonObject();
        for (Map.Entry<String, DifficultyPreset> e : c.difficulties().entrySet()) {
            JsonObject d = new JsonObject();
            d.addProperty("label", e.getValue().label());
            d.addProperty("mobHpMult", e.getValue().mobHpMult());
            d.addProperty("mobCountMult", e.getValue().mobCountMult());
            d.addProperty("creditDropMult", e.getValue().creditDropMult());
            diffs.add(e.getKey(), d);
        }
        o.add("difficulties", diffs);
        Files.writeString(p, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
    }

    private static void writeDefaultSpawns(Path p, SpawnRules s) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("suppressVanillaPassiveAnimals", s.suppressVanillaPassiveAnimals());
        m.put("suppressHostileMonsters", s.suppressHostileMonsters());
        m.put("blockedCategories", new ArrayList<>(s.blockedCategories()));
        m.put("blockedEntityTypes", new ArrayList<>(s.blockedEntityTypes()));
        m.put("exemptEntityTypes", new ArrayList<>(s.exemptEntityTypes()));
        m.put("exemptNamespaces", new ArrayList<>(s.exemptNamespaces()));
        m.put("allowedSpawnTypes", new ArrayList<>(s.allowedSpawnTypes()));
        Files.writeString(p, GSON.toJson(m) + "\n", StandardCharsets.UTF_8);
    }

    private static void writeDefaultRecipeFilters(Path p, RecipeFilterRules rf) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("blockedNamespaces", new ArrayList<>(rf.blockedNamespaces()));
        Map<String, String> allow = new LinkedHashMap<>();
        for (Map.Entry<String, Pattern> e : rf.allowlistedOutputByNsCompiled().entrySet()) {
            allow.put(e.getKey(), e.getValue().pattern());
        }
        m.put("allowlistedOutputRegexByNamespace", allow);
        m.put("blockedOutputRegex", rf.blockedOutputCompiled().stream().map(Pattern::pattern).toList());
        m.put("blockedRecipeIdRegex", rf.blockedRecipeIdCompiled().stream().map(Pattern::pattern).toList());
        m.put("blockedPlayerItemNamespaces", new ArrayList<>(rf.blockedPlayerItemNamespaces()));
        m.put("blockedPlayerItemRegex", rf.blockedPlayerItemCompiled().stream().map(Pattern::pattern).toList());
        Files.writeString(p, GSON.toJson(m) + "\n", StandardCharsets.UTF_8);
    }

    private static void writeDefaultLoot(Path p, LootRules l) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("clearVanillaJunkDrops", l.clearVanillaJunkDrops());
        m.put("baseHostileCredits", l.baseHostileCredits());
        m.put("eliteHostileCredits", l.eliteHostileCredits());
        m.put("eliteTechCoreChance", l.eliteTechCoreChance());
        m.put("bossTechCoreDrop", l.bossTechCoreDrop());
        m.put("junkExactIds", new ArrayList<>(l.junkExactIds()));
        m.put("junkIdPrefixes", l.junkIdPrefixes());
        Files.writeString(p, GSON.toJson(m) + "\n", StandardCharsets.UTF_8);
    }
}
