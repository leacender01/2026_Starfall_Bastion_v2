package com.starfall.bastion.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.hud.minimap.waypoint.WaypointTeleport;
import xaero.hud.minimap.world.MinimapWorld;

@Mixin(value = WaypointTeleport.class, remap = false)
public abstract class XaeroWaypointTeleportMixin {

    @Inject(method = "canTeleport", at = @At("HEAD"), cancellable = true)
    private void starfall$disableWaypointTeleport(boolean checked, MinimapWorld world, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }

    @Inject(method = "isWorldTeleportable", at = @At("HEAD"), cancellable = true)
    private void starfall$disableWorldTeleport(MinimapWorld world, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
