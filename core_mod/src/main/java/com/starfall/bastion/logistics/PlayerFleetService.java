package com.starfall.bastion.logistics;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.common.extensions.IEntityExtension;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 3 team-shared player vehicle fleet cap (scaled by HQ airpad_radar tier),
 * combat cooldown tracking, out-of-combat empty-vehicle tow (rejects if loaded with heavy crates),
 * and unattended road-blocker auto-tow (safely dropping cargo roadside before towing).
 */
public final class PlayerFleetService {
    private static final String NBT_FLEET_TRACKED = "starfall_fleet_tracked";
    private static final Map<UUID, Float> LAST_VEHICLE_HP = new ConcurrentHashMap<>();
    private static int tickCounter = 0;

    private PlayerFleetService() {}

    public static void initCallbacks() {
        VehicleHooks.registerDestroyCallback(PlayerFleetService::onVehicleDestroyed);
    }

    public static int getTeamFleetCap(CampaignSavedData data) {
        if (data == null) return 3;
        StructureRegistry.StructureEntry airpad = data.getStructureRegistry().findBySlot("airpad_radar");
        int tier = airpad != null ? airpad.tier() : 0;
        return FleetPolicyLogic.getTeamPlayerFleetCap(tier, StarfallConfig.get().logistics());
    }

    public static boolean isPlayerFleetVehicleCandidate(Entity entity) {
        if (entity == null) return false;
        if (SupplyConvoyManager.isConvoyVehicle(entity)) return false;
        if (entity.getTags().contains("starfall_convoy_unit")
                || entity.getTags().contains("starfall_empl_entity")
                || entity.getTags().contains("starfall_warfront_vehicle")
                || entity.getTags().contains("starfall_warfront_unit")
                || entity.getTags().contains("starfall_enemy_vehicle")) {
            return false;
        }
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        if (key == null) return false;
        return FleetPolicyLogic.isPlayerFleetCandidateEntity(entity instanceof VehicleEntity, key.toString());
    }

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Entity e = event.getEntity();
        if (!isPlayerFleetVehicleCandidate(e)) return;
        if (e instanceof VehicleEntity ve && ve.isWreck()) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        LogisticsStore store = data.getLogisticsStore();
        UUID vu = e.getUUID();
        if (store.getFleetVehicle(vu) != null) {
            LogisticsStore.PlayerFleetVehicleRecord rec = store.getFleetVehicle(vu);
            rec.lastX = e.getX();
            rec.lastY = e.getY();
            rec.lastZ = e.getZ();
            // Reconcile truck cargo if this vehicle was in an unloaded chunk during a core_zero dawn rollback
            long bedEpoch = ((IEntityExtension) e).getPersistentData().getLong(PhysicalCargoCarryService.NBT_BED_EPOCH);
            if (bedEpoch != data.getLogisticsRollbackEpoch()) {
                if (e instanceof VehicleEntity ve) {
                    for (int i = 0; i < ve.getContainerSize(); i++) {
                        if (VehicleHooks.isHeavyCrateStack(ve.getItem(i))) {
                            ve.setItem(i, ItemStack.EMPTY);
                        }
                    }
                }
                PhysicalCargoCarryService.setTruckBedCrates(sl, data, e, rec.bedCrates);
            }
            if (e instanceof VehicleEntity ve) {
                LAST_VEHICLE_HP.put(vu, ve.getHealth());
            }
            return;
        }
        // Discard stale post-dawn vehicle loading later from an unloaded chunk after core_zero rollback
        if (((IEntityExtension) e).getPersistentData().getBoolean(NBT_FLEET_TRACKED)) {
            e.discard();
            event.setCanceled(true);
            return;
        }

        int cap = getTeamFleetCap(data);
        if (store.countFleetVehicles() >= cap) {
            // Re-check if any tracked vehicle is actually dead/gone before rejecting
            pruneMissingFleetEntries(sl, data);
            if (store.countFleetVehicles() >= cap) {
                event.setCanceled(true);
                ServerPlayer nearest = findNearestPlayer(sl, e.getX(), e.getY(), e.getZ(), 12.0);
                if (nearest != null) {
                    nearest.displayClientMessage(Component.literal(String.format(
                            "§c[全隊車隊上限] §f全隊載具已達上限 %d/%d 輛（升級「載具機庫停機坪」可擴充上限），請先拖吊或回收舊車！",
                            store.countFleetVehicles(), cap
                    )), false);
                }
                return;
            }
        }

        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        LogisticsStore.PlayerFleetVehicleRecord rec = new LogisticsStore.PlayerFleetVehicleRecord(vu);
        rec.entityType = key != null ? key.toString() : "unknown";
        ServerPlayer nearest = findNearestPlayer(sl, e.getX(), e.getY(), e.getZ(), 10.0);
        if (nearest != null) {
            rec.ownerUuid = nearest.getUUID();
            rec.ownerName = nearest.getScoreboardName();
        }
        rec.lastX = e.getX();
        rec.lastY = e.getY();
        rec.lastZ = e.getZ();
        rec.lastCombatGameTime = sl.getGameTime() - 1000L;
        rec.createdDay = Math.max(1, data.getDayNumber());
        ((IEntityExtension) e).getPersistentData().putBoolean(NBT_FLEET_TRACKED, true);
        if (e instanceof VehicleEntity ve) {
            LAST_VEHICLE_HP.put(vu, ve.getHealth());
        }
        store.putFleetVehicle(rec);
        data.setDirty();
    }

    public static void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Entity e = event.getEntity();
        Entity.RemovalReason reason = e.getRemovalReason();
        if (reason == null
                || reason == Entity.RemovalReason.UNLOADED_TO_CHUNK
                || reason == Entity.RemovalReason.CHANGED_DIMENSION
                || reason == Entity.RemovalReason.UNLOADED_WITH_PLAYER) {
            return;
        }
        LAST_VEHICLE_HP.remove(e.getUUID());
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getLogisticsStore().removeFleetVehicle(e.getUUID()) != null) {
            data.recordPostDawnDestroyedFleet(e.getUUID());
            data.setDirty();
        }
    }

    public static void onVehicleDestroyed(Entity vehicle) {
        if (vehicle == null || vehicle.level().isClientSide()) return;
        if (!(vehicle.level() instanceof ServerLevel sl)) return;
        ServerLevel ow = sl.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (SupplyConvoyManager.handleVehicleEntityDestroyedIfConvoy(ow, data, vehicle)) {
            return;
        }
        if (com.starfall.bastion.warfront.WarfrontManager.handleWarfrontVehicleDestroyed(vehicle)) {
            return;
        }
        LAST_VEHICLE_HP.remove(vehicle.getUUID());
        List<ItemStack> toDrop = new ArrayList<>(PhysicalCargoCarryService.drainVehicleBedCratesAsItemStacks(ow, data, vehicle));
        if (vehicle instanceof VehicleEntity ve) {
            for (int i = 0; i < ve.getContainerSize(); i++) {
                ItemStack st = ve.getItem(i);
                if (VehicleHooks.isHeavyCrateStack(st)) {
                    toDrop.add(st.copy());
                    ve.setItem(i, ItemStack.EMPTY);
                }
            }
        }
        for (ItemStack st : toDrop) {
            ItemEntity ie = new ItemEntity(ow, vehicle.getX(), vehicle.getY() + 0.5, vehicle.getZ(), st);
            VehicleHooks.protectSpawnedCrateDrop(ie);
            ow.addFreshEntity(ie);
        }
        if (data.getLogisticsStore().removeFleetVehicle(vehicle.getUUID()) != null) {
            data.recordPostDawnDestroyedFleet(vehicle.getUUID());
            data.setDirty();
        }
    }

    public static void onEntityMount(EntityMountEvent event) {
        if (!event.isMounting()) return;
        if (!(event.getEntityMounting() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl)) return;
        Entity veh = event.getEntityBeingMounted();
        if (!isPlayerFleetVehicleCandidate(veh)) return;
        CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
        LogisticsStore.PlayerFleetVehicleRecord rec = data.getLogisticsStore().getFleetVehicle(veh.getUUID());
        if (rec != null && rec.ownerUuid == null) {
            rec.ownerUuid = sp.getUUID();
            rec.ownerName = sp.getScoreboardName();
            data.setDirty();
        }
        if (rec != null) {
            rec.roadIdleTicks = 0;
        }
    }

    public static void onCombatDamage(LivingDamageEvent.Pre event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl)) return;
        if (sp.isPassenger() && isPlayerFleetVehicleCandidate(sp.getVehicle())) {
            markVehicleCombat(sl.getServer().overworld(), sp.getVehicle());
        }
    }

    public static void onAttackVehicleEntity(AttackEntityEvent event) {
        Entity target = event.getTarget();
        if (!(target.level() instanceof ServerLevel sl) || target.level().isClientSide()) return;
        if (isPlayerFleetVehicleCandidate(target)) {
            markVehicleCombat(sl.getServer().overworld(), target);
        }
    }

    public static void markVehicleCombat(ServerLevel ow, Entity vehicle) {
        if (ow == null || vehicle == null) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore.PlayerFleetVehicleRecord rec = data.getLogisticsStore().getFleetVehicle(vehicle.getUUID());
        if (rec != null) {
            rec.lastCombatGameTime = ow.getGameTime();
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING) return;

        tickCounter++;
        if (tickCounter < 20) return;
        tickCounter = 0;

        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        int idleThresholdTicks = cfg.fleetRoadIdleAutoTowSeconds() * 20;

        for (LogisticsStore.PlayerFleetVehicleRecord rec : store.allFleetVehicles()) {
            Entity ent = ow.getEntity(rec.vehicleUuid);
            if (ent == null) continue;
            if (!ent.isAlive() || (ent instanceof VehicleEntity ve && ve.isWreck())) {
                onVehicleDestroyed(ent);
                continue;
            }
            if (ent instanceof VehicleEntity ve) {
                float curHp = ve.getHealth();
                Float prevHp = LAST_VEHICLE_HP.put(ent.getUUID(), curHp);
                if (prevHp != null && curHp < prevHp - 0.1f) {
                    rec.lastCombatGameTime = ow.getGameTime();
                }
            }
            rec.lastX = ent.getX();
            rec.lastY = ent.getY();
            rec.lastZ = ent.getZ();

            if (!ent.getPassengers().isEmpty() || ent.getDeltaMovement().horizontalDistanceSqr() > 0.0025) {
                rec.roadIdleTicks = 0;
                continue;
            }
            if (isOnConvoyRoad(data.getStructureRegistry(), ent.getX(), ent.getZ())) {
                rec.roadIdleTicks += 20;
                if (rec.roadIdleTicks >= idleThresholdTicks) {
                    autoTowRoadBlocker(ow, data, ent, rec, "佔用戰備幹道逾時自動拖吊");
                }
            } else {
                rec.roadIdleTicks = 0;
            }
        }
    }

    public static CoreCampaignManager.ActionResult towVehicleByCommand(
            ServerLevel ow, ServerPlayer caller, String targetSelector
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();

        Entity targetEnt = null;
        LogisticsStore.PlayerFleetVehicleRecord targetRec = null;

        if (targetSelector == null || targetSelector.isBlank() || "nearest".equalsIgnoreCase(targetSelector)) {
            double bestDist = Double.MAX_VALUE;
            for (LogisticsStore.PlayerFleetVehicleRecord rec : store.allFleetVehicles()) {
                Entity ent = ow.getEntity(rec.vehicleUuid);
                if (ent == null || !ent.isAlive()) continue;
                double d = caller != null ? ent.distanceToSqr(caller) : 0.0;
                if (d < bestDist) {
                    bestDist = d;
                    targetEnt = ent;
                    targetRec = rec;
                }
            }
        } else {
            for (LogisticsStore.PlayerFleetVehicleRecord rec : store.allFleetVehicles()) {
                if (rec.vehicleUuid.toString().startsWith(targetSelector)) {
                    targetRec = rec;
                    targetEnt = ow.getEntity(rec.vehicleUuid);
                    break;
                }
            }
        }

        if (targetRec == null || targetEnt == null || !targetEnt.isAlive()
                || (targetEnt instanceof VehicleEntity wreckVe && wreckVe.isWreck())) {
            return new CoreCampaignManager.ActionResult(false, "找不到可拖吊的完好己方載具（殘骸或尚未載入載具無法拖吊）。");
        }
        if (targetEnt instanceof VehicleEntity ve) {
            float curHp = ve.getHealth();
            Float prevHp = LAST_VEHICLE_HP.put(targetEnt.getUUID(), curHp);
            if (prevHp != null && curHp < prevHp - 0.1f) {
                targetRec.lastCombatGameTime = ow.getGameTime();
            }
        }

        int heavyCount = PhysicalCargoCarryService.getVehicleTotalHeavyCrateCount(data, targetEnt);
        FleetPolicyLogic.TowValidationResult check = FleetPolicyLogic.validateTowRequest(
                !targetEnt.getPassengers().isEmpty(),
                ow.getGameTime(),
                targetRec.lastCombatGameTime,
                heavyCount,
                cfg
        );
        if (!check.allowed()) {
            return new CoreCampaignManager.ActionResult(false, check.reason());
        }

        BlockPos park = resolveHqAirpadParkingPos(ow, data, targetRec.towedCount);
        targetEnt.teleportTo(park.getX() + 0.5, park.getY() + 0.5, park.getZ() + 0.5);
        targetEnt.setDeltaMovement(0.0, 0.0, 0.0);
        targetEnt.fallDistance = 0.0f;
        targetRec.lastX = park.getX() + 0.5;
        targetRec.lastY = park.getY() + 0.5;
        targetRec.lastZ = park.getZ() + 0.5;
        targetRec.roadIdleTicks = 0;
        targetRec.towedCount++;
        data.setDirty();

        return new CoreCampaignManager.ActionResult(true, String.format(
                "已將空載具 [%s] 安全拖回主基地機庫停機坪 (%d, %d, %d)。",
                targetRec.entityType, park.getX(), park.getY(), park.getZ()
        ));
    }

    public static void autoTowRoadBlocker(
            ServerLevel ow,
            CampaignSavedData data,
            Entity vehicle,
            LogisticsStore.PlayerFleetVehicleRecord rec,
            String reason
    ) {
        if (vehicle == null || !vehicle.isAlive()) return;
        // Safely drop any loaded heavy crates roadside (NEVER teleport cargo with auto-tow!)
        List<ItemStack> dropped = new ArrayList<>(PhysicalCargoCarryService.drainVehicleBedCratesAsItemStacks(ow, data, vehicle));
        if (vehicle instanceof VehicleEntity ve) {
            for (int i = 0; i < ve.getContainerSize(); i++) {
                ItemStack st = ve.getItem(i);
                if (VehicleHooks.isHeavyCrateStack(st)) {
                    dropped.add(st.copy());
                    ve.setItem(i, ItemStack.EMPTY);
                }
            }
        }
        for (ItemStack st : dropped) {
            ItemEntity ie = new ItemEntity(ow, vehicle.getX() + 1.5, vehicle.getY() + 0.4, vehicle.getZ() + 1.5, st);
            VehicleHooks.protectSpawnedCrateDrop(ie);
            ow.addFreshEntity(ie);
        }

        BlockPos park = resolveHqAirpadParkingPos(ow, data, rec != null ? rec.towedCount : 0);
        vehicle.teleportTo(park.getX() + 0.5, park.getY() + 0.5, park.getZ() + 0.5);
        vehicle.setDeltaMovement(0.0, 0.0, 0.0);
        vehicle.fallDistance = 0.0f;
        if (rec != null) {
            rec.lastX = park.getX() + 0.5;
            rec.lastY = park.getY() + 0.5;
            rec.lastZ = park.getZ() + 0.5;
            rec.roadIdleTicks = 0;
            rec.towedCount++;
        }
        data.setDirty();
        CoreCampaignManager.broadcast(ow.getServer(), String.format(
                "§e[道路違停拖吊] §f空載具已由主幹道拖回機庫（%s%s）。",
                reason,
                dropped.isEmpty() ? "" : ("；車上 " + dropped.size() + " 個貨箱已原地安全保護卸下")
        ));
    }

    private static BlockPos resolveHqAirpadParkingPos(ServerLevel ow, CampaignSavedData data, int offsetIdx) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry airpad = reg.findBySlot("airpad_radar");
        if (airpad != null) {
            int baseX = (airpad.minX() + airpad.maxX()) / 2 + ((offsetIdx % 3) - 1) * 5;
            int baseZ = (airpad.minZ() + airpad.maxZ()) / 2 + ((offsetIdx / 3) % 2) * 5;
            var td = com.starfall.bastion.building.BlueprintManifest.get().templates().get(airpad.blueprintId());
            int deckY = airpad.originY() + (td != null ? td.groundY() : 0) + 1;
            ow.getChunk(baseX >> 4, baseZ >> 4);
            return new BlockPos(baseX, deckY, baseZ);
        }
        int baseX;
        int baseZ;
        int baseY;
        if (data.getHqAnchor() != null) {
            baseX = data.getHqAnchor().x() + 8 + (offsetIdx % 3) * 4;
            baseZ = data.getHqAnchor().z() + 8;
            baseY = data.getHqAnchor().y();
        } else {
            baseX = 0;
            baseZ = 0;
            baseY = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 0);
        }
        ow.getChunk(baseX >> 4, baseZ >> 4);
        int surf = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, baseX, baseZ);
        return new BlockPos(baseX, Math.max(baseY, surf), baseZ);
    }

    private static boolean isOnConvoyRoad(StructureRegistry reg, double x, double z) {
        if (reg == null) return false;
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() != StructureRegistry.StructureKind.ROAD_SEGMENT
                    && e.kind() != StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                continue;
            }
            if (!e.materialized() && e.buildState() != StructureRegistry.BuildState.COMPLETED) continue;
            if (!e.containsXZ((int) Math.floor(x), (int) Math.floor(z))) continue;
            if (e.roadCenterline() == null) continue;
            double halfW = Math.max(2.0, e.roadWidth() * 0.5 + 1.0);
            for (int[] pt : e.roadCenterline()) {
                if (Math.hypot(x - (pt[0] + 0.5), z - (pt[2] + 0.5)) <= halfW) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void pruneMissingFleetEntries(ServerLevel ow, CampaignSavedData data) {
        LogisticsStore store = data.getLogisticsStore();
        Set<UUID> loadedSet = new HashSet<>();
        for (Entity e : ow.getAllEntities()) {
            if (e.isAlive()) loadedSet.add(e.getUUID());
        }
        List<UUID> removeIds = new ArrayList<>();
        for (LogisticsStore.PlayerFleetVehicleRecord rec : store.allFleetVehicles()) {
            int cx = ((int) Math.floor(rec.lastX)) >> 4;
            int cz = ((int) Math.floor(rec.lastZ)) >> 4;
            if (ow.areEntitiesLoaded(net.minecraft.world.level.ChunkPos.asLong(cx, cz)) && !loadedSet.contains(rec.vehicleUuid)) {
                removeIds.add(rec.vehicleUuid);
            }
        }
        for (UUID id : removeIds) {
            store.removeFleetVehicle(id);
        }
    }

    private static ServerPlayer findNearestPlayer(ServerLevel level, double x, double y, double z, double maxDist) {
        ServerPlayer best = null;
        double bestSq = maxDist * maxDist;
        for (ServerPlayer sp : level.getServer().getPlayerList().getPlayers()) {
            if (sp.level() != level) continue;
            double dSq = sp.distanceToSqr(x, y, z);
            if (dSq <= bestSq) {
                bestSq = dSq;
                best = sp;
            }
        }
        return best;
    }
}
