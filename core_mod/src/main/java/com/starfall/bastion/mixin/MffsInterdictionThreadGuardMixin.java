package com.starfall.bastion.mixin;

import dev.su5ed.mffs.api.security.InterdictionMatrix;
import dev.su5ed.mffs.util.Fortron;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = Fortron.class, remap = false)
public abstract class MffsInterdictionThreadGuardMixin {
    @Inject(
            method = "getNearestInterdictionMatrix(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)Ldev/su5ed/mffs/api/security/InterdictionMatrix;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void starfall$offThreadNoMatrix(Level level, BlockPos pos, CallbackInfoReturnable<InterdictionMatrix> cir) {
        if (level == null || level.isClientSide()) return;
        MinecraftServer srv = level.getServer();
        if (srv != null && !srv.isSameThread()) {
            cir.setReturnValue(null);
        }
    }
}
