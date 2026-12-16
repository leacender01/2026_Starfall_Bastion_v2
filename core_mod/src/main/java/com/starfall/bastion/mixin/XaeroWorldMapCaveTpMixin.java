package com.starfall.bastion.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xaero.map.gui.GuiCaveModeOptions;
import xaero.map.gui.GuiMap;

@Mixin(value = GuiCaveModeOptions.class, remap = false)
public abstract class XaeroWorldMapCaveTpMixin {

    @Inject(method = "isEnabled", at = @At("HEAD"), cancellable = true)
    private void starfall$disableWorldMapCaveOption(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }

    @Inject(method = "toggle", at = @At("HEAD"), cancellable = true)
    private void starfall$blockWorldMapCaveToggle(GuiMap screen, CallbackInfo ci) {
        ci.cancel();
    }
}
