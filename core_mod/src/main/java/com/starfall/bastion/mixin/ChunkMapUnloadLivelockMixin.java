package com.starfall.bastion.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.Queue;
import java.util.function.BooleanSupplier;

/**
 * Prevents vanilla ChunkMap.processUnloads(() -> true) during server shutdown from livelocking when
 * a ChunkHolder in unloadQueue repeatedly re-enqueues itself via CompletableFuture.whenComplete while
 * generationRefCount > 0, allowing stopServer() to advance waitUntilNextTick() and release chunk refs.
 */
@Mixin(value = ChunkMap.class, remap = false)
public abstract class ChunkMapUnloadLivelockMixin {

    @Shadow
    @Final
    private LongSet toDrop;

    @Shadow
    @Final
    private Queue<Runnable> unloadQueue;

    @ModifyVariable(method = "processUnloads(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"), argsOnly = true)
    private BooleanSupplier starfall$boundUnloadDrainBudget(BooleanSupplier hasMoreTime) {
        int budget = Math.max(4096, this.toDrop.size() * 2 + this.unloadQueue.size() + 256);
        final int[] remaining = new int[]{budget};
        return () -> remaining[0]-- > 0 && hasMoreTime.getAsBoolean();
    }
}
