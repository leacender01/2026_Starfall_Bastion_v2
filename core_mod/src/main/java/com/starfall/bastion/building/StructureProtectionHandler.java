package com.starfall.bastion.building;

import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.event.level.BlockEvent;

/**
 * Enforces Charter Redline #2: system-placed Create / CBC decorative & turret blocks inside
 * registered StructureRegistry bounds cannot be broken/harvested by non-creative players.
 */
public final class StructureProtectionHandler {
    private StructureProtectionHandler() {}

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        Player player = event.getPlayer();
        if (player == null || player.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;

        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock());
        String ns = key.getNamespace();
        if (!"create".equals(ns) && !"createbigcannons".equals(ns)) return;

        BlockPos pos = event.getPos();
        CampaignSavedData data = CampaignSavedData.get(sl);
        boolean insideBuilt = false;
        for (StructureRegistry.StructureEntry hit : data.getStructureRegistry().findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (hit.materialized() || hit.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                insideBuilt = true;
                break;
            }
        }
        if (insideBuilt) {
            event.setCanceled(true);
            player.displayClientMessage(Component.literal("§c[星殞防護] §f系統建築內之軍工機構方塊受保護，禁止拆解回收。"), true);
        }
    }
}
