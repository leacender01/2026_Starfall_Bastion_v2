package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Mob;
import net.neoforged.neoforge.event.entity.living.FinalizeSpawnEvent;

/**
 * Thread-safe natural spawn controller:
 * - Blocks vanilla passive animal spawns globally (config/starfall/spawns.json)
 * - Preserves villagers, EasyNPC, vehicles/turrets, and command/egg spawns
 * - Blocks natural hostile spawns while campaign is STAGING, READY, or PAUSED
 */
public final class SpawnSuppressionHandler {
    private SpawnSuppressionHandler() {}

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
                StarfallConfig.get().spawns()
        )) {
            event.setSpawnCancelled(true);
        }
    }
}
