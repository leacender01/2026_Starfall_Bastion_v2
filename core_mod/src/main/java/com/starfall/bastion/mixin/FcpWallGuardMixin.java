package com.starfall.bastion.mixin;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import frontline.combat.fcp.entity.vehicle.WallGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents FCP's WallGuard from laterally pushing Starfall kinematic convoy or warfront vehicles
 * out of their spline/road tracks on BOTH server and client.
 */
@Mixin(value = WallGuard.class, remap = false)
public abstract class FcpWallGuardMixin {
    @Inject(method = "pushOutOfWalls", at = @At("HEAD"), cancellable = true)
    private static void starfall$skipWallGuardForKinematic(VehicleEntity veh, CallbackInfo ci) {
        if (veh instanceof ConvoyVehicleAccess acc
                && (acc.starfall$isConvoyControlled() || acc.starfall$isWarfrontControlled())) {
            ci.cancel();
        }
    }
}
