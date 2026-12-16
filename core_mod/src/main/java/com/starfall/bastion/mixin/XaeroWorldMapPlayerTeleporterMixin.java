package com.starfall.bastion.mixin;

import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xaero.map.radar.tracker.PlayerTeleporter;
import xaero.map.radar.tracker.PlayerTrackerMapElement;
import xaero.map.world.MapWorld;

@Mixin(value = PlayerTeleporter.class, remap = false)
public abstract class XaeroWorldMapPlayerTeleporterMixin {

    @Inject(method = "teleport", at = @At("HEAD"), cancellable = true)
    private void starfall$disableWorldMapTeleport(Screen screen, MapWorld mapWorld, String name, int x, int y, int z, CallbackInfo ci) {
        ci.cancel();
    }

    @Inject(method = "teleportToPlayer", at = @At("HEAD"), cancellable = true)
    private void starfall$disableWorldMapPlayerTeleport(Screen screen, MapWorld mapWorld, PlayerTrackerMapElement<?> element, CallbackInfo ci) {
        ci.cancel();
    }
}
