package com.starfall.bastion.defense;

import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.VehicleHooks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.scores.Team;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One-way ally-permeable filter for friendly MFFS force fields (4 HQ gates + core mini-dome).
 * Friendly players, NPCs, supply convoys, friendly vehicles, turrets, crates, and outgoing
 * friendly projectiles pass freely with zero collision or shock damage; hostiles are blocked.
 * Includes Phase 7 enemy Citadel shield zone exclusion hook.
 */
public final class MffsAllyFilter {
    private static final List<AABB> ENEMY_CITADEL_SHIELD_ZONES = new CopyOnWriteArrayList<>();

    private MffsAllyFilter() {}

    public static void registerEnemyCitadelShieldZone(AABB bounds) {
        if (bounds != null) {
            ENEMY_CITADEL_SHIELD_ZONES.add(bounds);
        }
    }

    public static void clearEnemyCitadelShieldZones() {
        ENEMY_CITADEL_SHIELD_ZONES.clear();
    }

    public static boolean isEnemyCitadelField(BlockPos pos) {
        if (pos == null || ENEMY_CITADEL_SHIELD_ZONES.isEmpty()) return false;
        double cx = pos.getX() + 0.5;
        double cy = pos.getY() + 0.5;
        double cz = pos.getZ() + 0.5;
        for (AABB zone : ENEMY_CITADEL_SHIELD_ZONES) {
            if (zone.contains(cx, cy, cz)) {
                return true;
            }
        }
        return false;
    }

    public static boolean shouldBypassCollision(BlockGetter bg, BlockPos pos, CollisionContext ctx) {
        if (!(ctx instanceof EntityCollisionContext ecc)) {
            return false;
        }
        Entity e = ecc.getEntity();
        if (e == null) return false;
        if (isEnemyCitadelField(pos)) {
            return isExplicitEnemy(e);
        }
        return isFriendlyPassThrough(e);
    }

    public static boolean shouldCancelEntityInside(Level level, BlockPos pos, Entity entity) {
        if (entity == null) return false;
        if (isEnemyCitadelField(pos)) {
            return isExplicitEnemy(entity);
        }
        return isFriendlyPassThrough(entity);
    }

    public static boolean isExplicitEnemy(Entity e) {
        if (e == null) return false;
        Set<String> tags = e.getTags();
        if (tags != null && tags.contains("starfall_warfront_driver")) {
            return false;
        }
        if (tags != null && (tags.contains("starfall_hostile")
                || tags.contains("starfall_enemy")
                || tags.contains("starfall_enemy_proj")
                || tags.contains("starfall_enemy_turret")
                || tags.contains("starfall_enemy_vehicle")
                || tags.contains("sb_enemy_soldier")
                || tags.contains("sb_enemy_proj"))) {
            return true;
        }
        Team t = e.getTeam();
        if (t != null && ("starfall_enemies".equals(t.getName()) || "sb_enemies".equals(t.getName()))) {
            return true;
        }
        if (e instanceof Enemy) {
            return true;
        }
        return false;
    }

    public static boolean isFriendlyPassThrough(Entity e) {
        if (e == null) return false;
        if (isExplicitEnemy(e)) return false;

        if (e instanceof Player || e instanceof Villager) {
            return true;
        }
        if (e instanceof ConvoyVehicleAccess access && access.starfall$isConvoyControlled()) {
            return true;
        }
        if (VehicleHooks.isConvoyCrew(e)) {
            return true;
        }

        Team team = e.getTeam();
        if (team != null && ("starfall_allies".equals(team.getName()) || "sb_allies".equals(team.getName()))) {
            return true;
        }

        Set<String> tags = e.getTags();
        if (tags != null && (tags.contains("starfall_friendly_defender")
                || tags.contains("starfall_convoy_crew")
                || tags.contains("starfall_convoy_driver")
                || tags.contains("starfall_convoy_loader")
                || tags.contains("starfall_convoy_vehicle")
                || tags.contains("starfall_friendly_vehicle")
                || tags.contains("starfall_friendly_proj")
                || tags.contains("starfall_strategic_crate")
                || tags.contains("starfall_empl_entity"))) {
            return true;
        }

        if (e instanceof ItemEntity ie) {
            ResourceLocation itemKey = BuiltInRegistries.ITEM.getKey(ie.getItem().getItem());
            if (itemKey != null && "starfall_bastion".equals(itemKey.getNamespace())) {
                String path = itemKey.getPath();
                return path.contains("crate") || path.contains("ration");
            }
            return false;
        }

        ResourceLocation typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        String ns = typeKey == null ? "" : typeKey.getNamespace();

        if ("easy_npc".equals(ns)) {
            return true;
        }
        if ("tacz_turrets".equals(ns)) {
            return true;
        }
        if (e instanceof Projectile proj) {
            return isFriendlyProjectile(proj);
        }
        if (e instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity || "fcp".equals(ns) || "automobility".equals(ns)) {
            return true;
        }
        return false;
    }

    private static boolean isFriendlyProjectile(Projectile proj) {
        if (proj == null) return false;
        Set<String> tags = proj.getTags();
        if (tags != null && (tags.contains("starfall_enemy_proj") || tags.contains("sb_enemy_proj"))) {
            return false;
        }
        if (tags != null && (tags.contains("starfall_friendly_proj") || tags.contains("sb_allies_proj"))) {
            return true;
        }
        Entity owner = proj.getOwner();
        if (owner == null) {
            return false;
        }
        if (isExplicitEnemy(owner)) {
            return false;
        }
        return isFriendlyPassThrough(owner);
    }
}
