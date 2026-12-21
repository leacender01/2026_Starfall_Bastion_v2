package com.starfall.bastion.mixin;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.atsuishio.superbwarfare.entity.vehicle.utils.VehicleMotionUtils;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.VehicleHooks;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Predicate;

@Mixin(value = VehicleMotionUtils.class, remap = false)
public abstract class VehicleMotionUtilsMixin {
    @Unique
    private static final ThreadLocal<VehicleEntity> STARFALL_CRUSH_VEHICLE = new ThreadLocal<>();

    @Inject(method = "crushEntities", at = @At("HEAD"))
    private static void starfall$enterCrush(VehicleEntity vehicle, CallbackInfo ci) {
        STARFALL_CRUSH_VEHICLE.set(vehicle);
    }

    @Redirect(
            method = "crushEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;"
            )
    )
    private static <T extends Entity> List<T> starfall$filterFriendlyCrush(
            Level level,
            EntityTypeTest<Entity, T> typeTest,
            AABB box,
            Predicate<? super T> predicate
    ) {
        List<T> raw = level.getEntities(typeTest, box, predicate);
        if (raw == null || raw.isEmpty()) return raw;
        @SuppressWarnings("unchecked")
        List<Entity> filtered = VehicleHooks.filterCrushTargets(STARFALL_CRUSH_VEHICLE.get(), (List<Entity>) raw);
        @SuppressWarnings("unchecked")
        List<T> typed = (List<T>) filtered;
        return typed;
    }

    @Inject(method = "crushEntities", at = @At("RETURN"))
    private static void starfall$exitCrush(VehicleEntity vehicle, CallbackInfo ci) {
        STARFALL_CRUSH_VEHICLE.remove();
    }

    @Unique
    private static <T extends Entity> List<T> filterOutKinematicVehicles(List<T> raw) {
        if (raw == null || raw.isEmpty()) return raw;
        List<T> filtered = new java.util.ArrayList<>(raw.size());
        for (T ent : raw) {
            if (ent instanceof ConvoyVehicleAccess acc
                    && (acc.starfall$isConvoyControlled() || acc.starfall$isWarfrontControlled())) {
                continue;
            }
            filtered.add(ent);
        }
        return filtered;
    }

    @Redirect(
            method = "preventStacking",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;"
            )
    )
    private static <T extends Entity> List<T> starfall$skipKinematicPreventStackingTargets(
            Level level,
            EntityTypeTest<Entity, T> typeTest,
            AABB box,
            Predicate<? super T> predicate
    ) {
        return filterOutKinematicVehicles(level.getEntities(typeTest, box, predicate));
    }

    @Redirect(
            method = "supportEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;getEntities(Lnet/minecraft/world/level/entity/EntityTypeTest;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;"
            )
    )
    private static <T extends Entity> List<T> starfall$skipKinematicSupportEntitiesTargets(
            Level level,
            EntityTypeTest<Entity, T> typeTest,
            AABB box,
            Predicate<? super T> predicate
    ) {
        return filterOutKinematicVehicles(level.getEntities(typeTest, box, predicate));
    }
}
