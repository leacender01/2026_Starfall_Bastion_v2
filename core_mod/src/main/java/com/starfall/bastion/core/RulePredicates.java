package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure-Java deterministic rule predicates for recipes, player banned items, entity spawns, and junk loot.
 */
public final class RulePredicates {
    private RulePredicates() {}

    public static boolean isRecipeBlocked(
            String recipeId,
            String outputItemId,
            StarfallConfig.RecipeFilterRules rules
    ) {
        if (rules == null) return false;
        String rid = normalize(recipeId);
        String outId = normalize(outputItemId);

        for (Pattern p : rules.blockedRecipeIdCompiled()) {
            if (!rid.isEmpty() && p.matcher(rid).find()) {
                return true;
            }
        }
        if (outId.isEmpty()) return false;

        String outNs = namespaceOf(outId);
        if (rules.blockedNamespaces().contains(outNs)) {
            return true;
        }
        Pattern allowPat = rules.allowlistedOutputByNsCompiled().get(outNs);
        if (allowPat != null && !allowPat.matcher(outId).matches()) {
            return true;
        }
        for (Pattern p : rules.blockedOutputCompiled()) {
            if (p.matcher(outId).find()) {
                return true;
            }
        }
        return false;
    }

    public static boolean isPlayerItemBlocked(String itemId, StarfallConfig.RecipeFilterRules rules) {
        if (rules == null || itemId == null || itemId.isEmpty()) return false;
        String norm = normalize(itemId);
        String ns = namespaceOf(norm);
        if (rules.blockedPlayerItemNamespaces().contains(ns)) {
            return true;
        }
        for (Pattern p : rules.blockedPlayerItemCompiled()) {
            if (p.matcher(norm).find()) {
                return true;
            }
        }
        return false;
    }

    public static boolean shouldSuppressSpawn(
            String entityId,
            String categoryName,
            String spawnTypeName,
            boolean isHostileMonster,
            boolean campaignFrozenForHostiles,
            StarfallConfig.SpawnRules rules
    ) {
        return shouldSuppressSpawn(entityId, categoryName, spawnTypeName, isHostileMonster, campaignFrozenForHostiles, null, rules);
    }

    public static boolean shouldSuppressSpawn(
            String entityId,
            String categoryName,
            String spawnTypeName,
            boolean isHostileMonster,
            boolean campaignFrozenForHostiles,
            Boolean suppressAllHostilesOverride,
            StarfallConfig.SpawnRules rules
    ) {
        if (rules == null) return false;
        String eid = normalize(entityId);
        String ns = namespaceOf(eid);
        String cat = categoryName == null ? "" : categoryName.trim().toUpperCase(Locale.ROOT);
        String st = spawnTypeName == null ? "" : spawnTypeName.trim().toUpperCase(Locale.ROOT);

        if (rules.exemptEntityTypes().contains(eid) || rules.exemptNamespaces().contains(ns)) {
            return false;
        }

        boolean suppressAllHostiles = suppressAllHostilesOverride != null
                ? suppressAllHostilesOverride
                : rules.suppressHostileMonsters();
        if (suppressAllHostiles && isHostileMonster) {
            return true;
        }

        // Intentional spawns (commands, spawn eggs, summon, conversion) are never suppressed by passive rules
        boolean intentional = rules.allowedSpawnTypes().contains(st);

        if (campaignFrozenForHostiles && isHostileMonster && !intentional) {
            return true;
        }

        if (!rules.suppressVanillaPassiveAnimals() || intentional) {
            return false;
        }

        if (rules.blockedEntityTypes().contains(eid)) {
            return true;
        }
        return rules.blockedCategories().contains(cat);
    }

    public static boolean isJunkDrop(String itemId, StarfallConfig.LootRules rules) {
        if (rules == null || !rules.clearVanillaJunkDrops() || itemId == null) return false;
        String norm = normalize(itemId);
        if (rules.junkExactIds().contains(norm)) return true;
        List<String> prefixes = rules.junkIdPrefixes();
        for (String prefix : prefixes) {
            if (norm.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String namespaceOf(String rl) {
        int idx = rl.indexOf(':');
        return idx > 0 ? rl.substring(0, idx) : "minecraft";
    }
}
