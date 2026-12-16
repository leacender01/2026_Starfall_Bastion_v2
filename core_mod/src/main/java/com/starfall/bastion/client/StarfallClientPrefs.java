package com.starfall.bastion.client;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Client-side LOS filter for Neat Health Bars.
 */
public final class StarfallClientPrefs {
    public static volatile boolean showEnemyBarsOnlyOnLos = true;

    private StarfallClientPrefs() {}

    public static boolean isFriendlyClientEntity(Entity entity) {
        if (entity == null) return false;
        if (entity instanceof Player) return true;
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        return key != null && "tacz_turrets".equals(key.getNamespace());
    }

    public static boolean shouldAllowNeatPlate(LivingEntity target, Entity camera) {
        if (target == null || camera == null) return false;
        if (isFriendlyClientEntity(target)) return true;
        if (!showEnemyBarsOnlyOnLos) return true;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return false;

        if (target.distanceToSqr(camera) > 48.0 * 48.0) return false;
        Vec3 eye = camera.getEyePosition();
        Vec3 targetEye = target.getEyePosition();
        HitResult blockHit = level.clip(new ClipContext(
                eye, targetEye, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, camera
        ));
        if (blockHit.getType() != HitResult.Type.MISS) {
            return false;
        }
        if (target.hurtTime > 0) return true;
        Vec3 look = camera.getLookAngle().normalize();
        Vec3 dir = targetEye.subtract(eye).normalize();
        return look.dot(dir) >= 0.935;
    }
}
