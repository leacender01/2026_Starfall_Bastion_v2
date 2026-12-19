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
    }
}
