package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.living.FinalizeSpawnEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Thread-safe natural & global spawn controller:
 * - Blocks vanilla passive animal spawns globally (config/starfall/spawns.json)
 * - Optionally suppresses all hostile monsters globally during test/build or AI replacement (suppressHostileMonsters / /starfall debug mobs)
 * - Blocks structure-embedded hostile monsters via EntityJoinLevelEvent (bypassing FinalizeSpawnEvent)
 * - Preserves villagers, EasyNPC, vehicles/turrets, and exempt namespaces
 * - Blocks natural hostile spawns while campaign is STAGING, READY, or PAUSED
 */
public final class SpawnSuppressionHandler {
    private static final Set<String> TACTICAL_EXEMPT_NAMESPACES = Set.of(
            "easy_npc", "superbwarfare", "fcp", "tacz_turrets", "createbigcannons"
    );
    private static volatile Boolean runtimeHostileOverride = null;

    private SpawnSuppressionHandler() {}

    public static Boolean getRuntimeHostileOverride() {
        return runtimeHostileOverride;
    }

    public static boolean isSuppressingHostileMonsters() {
        Boolean ov = runtimeHostileOverride;
        return ov != null ? ov : StarfallConfig.get().spawns().suppressHostileMonsters();
    }

    public static void setRuntimeHostileOverride(Boolean suppressHostiles) {
        runtimeHostileOverride = suppressHostiles;
    }

    public static int purgeHostileMobs(ServerLevel sl) {
        if (sl == null) return 0;
        StarfallConfig.SpawnRules rules = StarfallConfig.get().spawns();
        List<Entity> toDiscard = new ArrayList<>();
        for (Entity ent : sl.getAllEntities()) {
            if (!ent.isAlive() || !CoreCampaignManager.isHostileEntity(ent)) continue;
            ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType());
            String eid = key == null ? "" : key.toString().toLowerCase(Locale.ROOT);
            int colon = eid.indexOf(':');
            String ns = colon > 0 ? eid.substring(0, colon) : "";
            if (rules.exemptEntityTypes().contains(eid) || rules.exemptNamespaces().contains(ns)) {
                continue;
            }
            toDiscard.add(ent);
        }
        for (Entity e : toDiscard) {
            e.discard();
        }
        return toDiscard.size();
    }

    public static void onServerStarted(ServerStartedEvent event) {
        runtimeHostileOverride = null;
        if (isSuppressingHostileMonsters()) {
            purgeHostileMobs(event.getServer().overworld());
        }
    }

    public static void onFinalizeSpawn(FinalizeSpawnEvent event) {
        Mob mob = event.getEntity();
        if (mob == null) return;

        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType());
        String entityId = key == null ? "" : key.toString();
        String categoryName = mob.getType().getCategory().name();
        String spawnTypeName = event.getSpawnType() == null ? "" : event.getSpawnType().name();
        boolean isHostile = CoreCampaignManager.isHostileEntity(mob);
        boolean frozenHostiles = CoreCampaignManager.isOverworldHostileFrozen(mob.level());

        if (RulePredicates.shouldSuppressSpawn(
                entityId,
                categoryName,
                spawnTypeName,
                isHostile,
                frozenHostiles,
                runtimeHostileOverride,
                StarfallConfig.get().spawns()
        )) {
            event.setSpawnCancelled(true);
        }
    }

    /**
     * Blocks structure-embedded hostile monsters (e.g. NBT template spawns) that bypass FinalizeSpawnEvent.
     */
    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        if (!(event.getEntity() instanceof Mob mob)) return;
        Set<String> tags = mob.getTags();
        if (tags.contains("starfall_warfront_unit")
                || tags.contains("starfall_companion")
                || tags.contains("starfall_merchant")
                || tags.contains("starfall_convoy_crew")
                || tags.contains("starfall_allowed_mob")) {
            return;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType());
        if (key == null) return;
        if (TACTICAL_EXEMPT_NAMESPACES.contains(key.getNamespace())) return;
        if (!CoreCampaignManager.isHostileEntity(mob)) return;
        boolean frozenHostiles = CoreCampaignManager.isOverworldHostileFrozen(sl);
        if (!isSuppressingHostileMonsters() && !frozenHostiles) return;

        if (RulePredicates.shouldSuppressSpawn(
                key.toString(),
                mob.getType().getCategory().name(),
                "STRUCTURE",
                true,
                frozenHostiles,
                runtimeHostileOverride,
                StarfallConfig.get().spawns()
        )) {
            mob.discard();
            event.setCanceled(true);
        }
    }
}
