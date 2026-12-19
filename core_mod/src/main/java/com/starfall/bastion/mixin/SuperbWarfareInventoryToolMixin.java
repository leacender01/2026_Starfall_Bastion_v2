package com.starfall.bastion.mixin;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.atsuishio.superbwarfare.tools.InventoryTool;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = InventoryTool.class, remap = false)
public abstract class SuperbWarfareInventoryToolMixin {

    @Inject(
            method = "hasCreativeAmmoBox(Lnet/minecraft/world/entity/Entity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void starfall$infiniteBackupAmmoForConvoyEntity(
            Entity entity, CallbackInfoReturnable<Boolean> cir
    ) {
        if (entity instanceof ConvoyVehicleAccess access && access.starfall$isConvoyControlled()) {
            cir.setReturnValue(true);
        }
    }

    @Inject(
            method = "hasCreativeAmmoBoxForVehicle(Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void starfall$infiniteBackupAmmoForConvoyVehicle(
            VehicleEntity vehicle, CallbackInfoReturnable<Boolean> cir
    ) {
        if (vehicle instanceof ConvoyVehicleAccess access && access.starfall$isConvoyControlled()) {
            cir.setReturnValue(true);
        }
    }
}
