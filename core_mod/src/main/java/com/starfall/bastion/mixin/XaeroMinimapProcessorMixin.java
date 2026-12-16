package com.starfall.bastion.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.common.minimap.MinimapProcessor;

@Mixin(value = MinimapProcessor.class, remap = false)
public abstract class XaeroMinimapProcessorMixin {

    @Inject(method = "isCaveModeDisplayed", at = @At("HEAD"), cancellable = true)
    private void starfall$disableCaveMode(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
