package com.starfall.bastion.client;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.logistics.VehicleHooks;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.nio.file.Files;
import java.nio.file.Path;

public final class StarfallClientSetup {
    private StarfallClientSetup() {}

    public static void initClient(IEventBus modBus) {
        try {
            Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
            if (Files.isDirectory(cfgDir)) {
                NbtBlueprintCache.reload(cfgDir);
            }
        } catch (Throwable ignored) {
        }
        StarfallImeGuardClient.init();
        HammerInputHandler.init(modBus);
        ConstructionHologramRenderer.init();
        LogisticsCarryAndCargoRenderer.init();
        VehicleHooks.registerClientCarryingCheck(entityId -> {
            var carry = StarfallLogisticsClientState.getCarry(entityId);
            return carry != null && carry.active();
        });
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut ev) -> {
            StarfallDownedClientState.clear();
            StarfallConstructionClientState.clear();
            StarfallLogisticsClientState.clear();
        });
        // Hide vanilla food bar (hunger disabled; air bar automatically shifts down 10px cleanly)
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.client.event.RenderGuiLayerEvent.Pre ev) -> {
            if (net.neoforged.neoforge.client.gui.VanillaGuiLayers.FOOD_LEVEL.equals(ev.getName())) {
                ev.setCanceled(true);
            }
        });
        // Realistic modern military faction tracer coloring (client-side: TaCZ does not sync PersistentData!)
        // Enemy (Russian green tracer) vs Friendly AI (NATO warm gold tracer)
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.EntityJoinLevelEvent ev) -> {
            if (!ev.getLevel().isClientSide()) return;
            if (!(ev.getEntity() instanceof com.tacz.guns.entity.EntityKineticBullet bullet)) return;
            net.minecraft.world.entity.Entity owner = bullet.getOwner();
            if (owner == null || owner instanceof net.minecraft.world.entity.player.Player) return;
            var team = ev.getLevel().getScoreboard().getPlayersTeam(owner.getScoreboardName());
            String tn = team != null ? team.getName() : "";
            if ("starfall_enemies".equals(tn) || owner.getTags().contains("starfall_enemy")) {
                bullet.getPersistentData().putIntArray("tacz:tracer_override", new int[]{75, 255, 110, 255});
            } else if ("starfall_allies".equals(tn) || owner.getTags().contains("starfall_friendly_defender")) {
                bullet.getPersistentData().putIntArray("tacz:tracer_override", new int[]{255, 210, 95, 255});
            }
        });
    }
}
