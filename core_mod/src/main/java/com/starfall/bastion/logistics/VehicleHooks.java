package com.starfall.bastion.logistics;

import com.atsuishio.superbwarfare.data.vehicle.subdata.VehicleType;
import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * Pure-Java runtime hooks invoked by SuperbWarfare mixins for:
 * - Suppressing vehicle inventory drops on chunk unload / virtual dematerialization
 * - Blocking heavy crate placement into aircraft containers
 * - Protecting dropped strategic crates (unlimited lifetime + invulnerable)
 * - Filtering friendly entities / convoy crew / emplacements out of vehicle crushEntities
 */
public final class VehicleHooks {
    private static volatile Consumer<Entity> vehicleDestroyCallback = null;
    private static volatile Consumer<Entity> convoyPreTickCallback = null;
    private static volatile Consumer<Entity> warfrontPreTickCallback = null;
    private static volatile IntPredicate clientCarryingCheck = id -> false;

    private VehicleHooks() {}

    public static void registerClientCarryingCheck(IntPredicate check) {
        clientCarryingCheck = check != null ? check : (id -> false);
    }

    public static boolean isPlayerCarryingCrateClient(int entityId) {
        try {
            return clientCarryingCheck.test(entityId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isConvoyCrew(Entity entity) {
        if (entity == null || entity instanceof Player) return false;
        Set<String> tags = entity.getTags();
        return tags != null && (tags.contains("starfall_convoy_crew")
                || tags.contains("starfall_convoy_driver")
                || tags.contains("starfall_convoy_loader"));
    }

    /**
     * Returns true when the Seat 0 passenger is a protected friendly NPC driver (works on BOTH client and server).
     * Covers ALL friendly EasyNPC-driven vehicles (AI convoys + future Phase 4+ escort/patrol vehicles).
     */
    public static boolean isProtectedFriendlyDriver(Entity passenger, Entity vehicle) {
        if (passenger == null || passenger instanceof Player) return false;
        if (vehicle instanceof ConvoyVehicleAccess access && access.starfall$isConvoyControlled()) {
            return true;
        }
        Set<String> tags = passenger.getTags();
        if (tags != null && (tags.contains("starfall_convoy_crew")
                || tags.contains("starfall_convoy_driver")
                || tags.contains("starfall_friendly_defender"))) {
            return true;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(passenger.getType());
        if (key != null && "easy_npc".equals(key.getNamespace())) {
            return tags == null || (!tags.contains("starfall_hostile") && !tags.contains("starfall_enemy"));
        }
        return false;
    }

    public static void registerDestroyCallback(Consumer<Entity> cb) {
        vehicleDestroyCallback = cb;
    }

    public static void registerConvoyPreTickCallback(Consumer<Entity> cb) {
        convoyPreTickCallback = cb;
    }

    public static void registerWarfrontPreTickCallback(Consumer<Entity> cb) {
        warfrontPreTickCallback = cb;
    }

    public static void onConvoyPreBaseTick(Entity vehicle) {
        if (vehicle == null) return;
        Consumer<Entity> cb = convoyPreTickCallback;
        if (cb != null) {
            try {
                cb.accept(vehicle);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void onWarfrontPreBaseTick(Entity vehicle) {
        if (vehicle == null) return;
        Consumer<Entity> cb = warfrontPreTickCallback;
        if (cb != null) {
            try {
                cb.accept(vehicle);
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean shouldSuppressInventoryDropOnRemove(Entity vehicle, Entity.RemovalReason reason) {
        if (reason == null) return false;
        return reason == Entity.RemovalReason.UNLOADED_TO_CHUNK
                || reason == Entity.RemovalReason.CHANGED_DIMENSION
                || reason == Entity.RemovalReason.UNLOADED_WITH_PLAYER
                || reason == Entity.RemovalReason.DISCARDED;
    }

    public static boolean isAircraft(Entity vehicle) {
        if (vehicle == null) return false;
        if (vehicle instanceof VehicleEntity ve) {
            VehicleType vt = ve.getVehicleType();
            if (vt == VehicleType.AIRPLANE || vt == VehicleType.HELICOPTER
                    || vt == VehicleType.DRONE || vt == VehicleType.AIRSHIP) {
                return true;
            }
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(vehicle.getType());
        return key != null && FleetPolicyLogic.isAircraftEntityId(key.toString());
    }

    public static boolean isHeavyCrateStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return key != null && FleetPolicyLogic.isHeavyCrateId(key.toString());
    }

    public static void protectSpawnedCrateDrop(ItemEntity ie) {
        if (ie == null) return;
        ItemStack st = ie.getItem();
        if (st.isEmpty()) return;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
        if (key != null && (FleetPolicyLogic.isHeavyCrateId(key.toString())
                || ("starfall_bastion".equals(key.getNamespace())
                        && (key.getPath().endsWith("_crate") || key.getPath().contains("crate") || key.getPath().contains("ration"))))) {
            ie.setUnlimitedLifetime();
            ie.setInvulnerable(true);
            ie.addTag("starfall_strategic_crate");
            if (ie.level() instanceof net.minecraft.server.level.ServerLevel sl) {
                long epoch = com.starfall.bastion.state.CampaignSavedData.get(sl.getServer().overworld()).getLogisticsRollbackEpoch();
                ie.addTag("starfall_crate_epoch_" + epoch);
            }
        }
    }

    public static void onVehicleDestroyedOrKilled(Entity vehicle) {
        if (vehicle == null) return;
        Consumer<Entity> cb = vehicleDestroyCallback;
        if (cb != null) {
            try {
                cb.accept(vehicle);
            } catch (Throwable ignored) {
            }
        }
    }

    public static List<Entity> filterCrushTargets(Entity vehicle, List<Entity> raw) {
        if (raw == null || raw.isEmpty()) return raw;
        List<Entity> filtered = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Entity e = raw.get(i);
            if (e == null) continue;
            if (e instanceof ConvoyVehicleAccess acc
                    && (acc.starfall$isConvoyControlled() || acc.starfall$isWarfrontControlled())) {
                continue;
            }
            if (e instanceof Player p) {
                MinecraftServer srv = p.getServer();
                if (srv == null || !srv.isPvpAllowed()) {
                    continue;
                }
            }
            Set<String> tags = e.getTags();
            if (tags != null && (tags.contains("starfall_convoy_crew")
                    || tags.contains("starfall_strategic_crate")
                    || tags.contains("starfall_empl_entity")
                    || tags.contains("starfall_friendly_defender"))) {
                continue;
            }
            ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
            if (key != null && "fcp".equals(key.getNamespace()) && key.getPath().startsWith("empl_")) {
                continue;
            }
            if (e instanceof LivingEntity && key != null && "easy_npc".equals(key.getNamespace())) {
                boolean targetIsEnemy = tags != null && (tags.contains("starfall_enemy") || tags.contains("starfall_hostile"));
                boolean vehicleIsEnemy = vehicle != null && vehicle.getTags().contains("starfall_enemy_vehicle");
                // Protect friendly/merchant/companion EasyNPCs always, and protect enemy EasyNPCs from enemy vehicles;
                // allow player/friendly vehicles to crush enemy EasyNPC infantry!
                if (!targetIsEnemy || vehicleIsEnemy) {
                    continue;
                }
            }
            filtered.add(e);
        }
        return filtered;
    }
}
