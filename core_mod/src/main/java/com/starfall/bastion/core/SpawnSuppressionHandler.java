package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.neoforged.neoforge.event.entity.living.FinalizeSpawnEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe natural & global spawn controller:
 * - Blocks vanilla passive animal spawns globally (config/starfall/spawns.json)
 * - Optionally suppresses all hostile monsters globally during test/build or AI replacement (suppressHostileMonsters / /starfall debug mobs)
 * - Preserves villagers, EasyNPC, vehicles/turrets, and exempt namespaces
 * - Blocks natural hostile spawns while campaign is STAGING, READY, or PAUSED
 */
public final class SpawnSuppressionHandler {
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
}
