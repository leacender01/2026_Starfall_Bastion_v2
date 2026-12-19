package com.starfall.bastion.mixin;

import com.starfall.bastion.defense.MffsAllyFilter;
import dev.su5ed.mffs.block.ForceFieldBlockImpl;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = ForceFieldBlockImpl.class, remap = false)
public abstract class MffsForceFieldBlockImplMixin {

    @Inject(method = "getCollisionShape", at = @At("HEAD"), cancellable = true, remap = false)
    private void starfall$bypassCollisionShape(
            BlockState state, BlockGetter level, BlockPos pos, CollisionContext context,
            CallbackInfoReturnable<VoxelShape> cir
    ) {
        if (!Boolean.TRUE.equals(ForceFieldBlockImpl.EXPLOSION_COLLISION.get())
                && MffsAllyFilter.shouldBypassCollision(level, pos, context)) {
            cir.setReturnValue(Shapes.empty());
        }
    }

    @Inject(method = "getShape", at = @At("HEAD"), cancellable = true, remap = false)
    private void starfall$bypassShape(
            BlockState state, BlockGetter level, BlockPos pos, CollisionContext context,
            CallbackInfoReturnable<VoxelShape> cir
    ) {
        if (MffsAllyFilter.shouldBypassCollision(level, pos, context)) {
            cir.setReturnValue(Shapes.empty());
        }
    }

    @Inject(method = "getVisualShape", at = @At("HEAD"), cancellable = true, remap = false)
    private void starfall$bypassVisualShape(
            BlockState state, BlockGetter level, BlockPos pos, CollisionContext context,
            CallbackInfoReturnable<VoxelShape> cir
    ) {
        if (MffsAllyFilter.shouldBypassCollision(level, pos, context)) {
            cir.setReturnValue(Shapes.empty());
        }
    }

    @Inject(method = "entityInside", at = @At("HEAD"), cancellable = true, remap = false)
    private void starfall$cancelFriendlyShock(
            BlockState state, Level level, BlockPos pos, Entity entity,
            CallbackInfo ci
    ) {
        if (MffsAllyFilter.shouldCancelEntityInside(level, pos, entity)) {
            ci.cancel();
        }
    }
}
