package com.starfall.bastion.mixin;

import com.starfall.bastion.client.StarfallClientPrefs;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import vazkii.neat.HealthBarRenderer;

@Mixin(value = HealthBarRenderer.class, remap = false)
public abstract class NeatHealthBarRendererMixin {

    @Inject(method = "shouldShowPlate", at = @At("HEAD"), cancellable = true)
    private static void starfall$enforceLosAndFactionFilter(
            LivingEntity entity,
            Entity camera,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!StarfallClientPrefs.shouldAllowNeatPlate(entity, camera)) {
            cir.setReturnValue(false);
        }
    }
}
