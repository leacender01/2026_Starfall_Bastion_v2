package com.starfall.bastion.warfront;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.List;
import java.util.Set;

/**
 * Phase 6 Outpost Capture/Counterattack Tug-of-War & Daytime HVT T1/T2/T3 Contracts.
 * Synchronizes ownership flips directly into StructureRegistry (extending Phase 2 corridor)
 * and Phase 3 OutpostLogisticsLogic / SupplyConvoyManager.
 */
public final class OutpostContestAndContractService {
    private static int contestTickAccum = 0;
    private static WarfrontDirectorLogic.AdjacencyResult cachedAdjacency = null;
    private static int cachedAdjRoadRev = -1;
    private static int ownerRevision = 1;

    private OutpostContestAndContractService() {}

    public static void resetRuntime() {
        contestTickAccum = 0;
        cachedAdjacency = null;
        cachedAdjRoadRev = -1;
    }

    public static WarfrontDirectorLogic.AdjacencyResult getCachedAdjacency(CampaignSavedData data) {
        int roadRev = SupplyConvoyManager.getRoadGraphRevision();
        if (cachedAdjacency == null || cachedAdjRoadRev != (roadRev * 31 + ownerRevision)) {
            cachedAdjacency = WarfrontDirectorLogic.computeFrontlineAdjacency(data.getStructureRegistry(), data.getWarfrontStore());
            cachedAdjRoadRev = roadRev * 31 + ownerRevision;
        }
        return cachedAdjacency;
    }

    public static void syncOutpostsFromRegistry(CampaignSavedData data) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    && e.kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY) continue;
            WarfrontStore.Faction kindOwner = e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    ? WarfrontStore.Faction.FRIENDLY : WarfrontStore.Faction.ENEMY;
            WarfrontStore.OutpostWarState st = ws.getOutpost(e.id());
            if (st == null) {
                ws.putOutpost(new WarfrontStore.OutpostWarState(e.id(), kindOwner, e.tier(), cfg.defaultOutpostShellIntegrityBlocks()));
            } else {
                st.tier = Math.max(1, Math.min(5, e.tier()));
            }
        }
    }

    public static void applyOutpostOwnersToRegistry(CampaignSavedData data) {
        StructureRegistry reg = data.getStructureRegistry();
        WarfrontStore ws = data.getWarfrontStore();
        LogisticsStore log = data.getLogisticsStore();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        for (WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            StructureRegistry.StructureEntry e = reg.get(st.outpostId);
            if (e == null) continue;
            boolean toFriendly = st.owner == WarfrontStore.Faction.FRIENDLY;
            StructureRegistry.StructureKind want = toFriendly
                    ? StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    : StructureRegistry.StructureKind.OUTPOST_ENEMY;
            String bp = e.blueprintId() == null ? "" : e.blueprintId();
            boolean bpMismatch = (toFriendly && bp.startsWith("outposts/enemy_"))
                    || (!toFriendly && bp.startsWith("outposts/friendly_"));
            if (e.kind() != want || bpMismatch) {
                if (bpMismatch) {
                    String nextBp = BuildingEngineManager.resolveSwappedOutpostBlueprint(bp, e.tier(), toFriendly, cat);
                    reg.register(new StructureRegistry.StructureEntry(
                            e.id(), want, nextBp, e.slotId(), e.tier(), e.targetTier(),
                            e.originX(), e.originY(), e.originZ(), e.rotation(),
                            e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ(),
                            e.padMinX(), e.padMinZ(), e.padMaxX(), e.padMaxZ(),
                            e.buildState(), e.constructionMode(), e.placedBlocks(), e.totalBlocks(),
                            e.materialized(), e.createdDay(), e.roadCenterline(), e.roadWidth()
                    ));
                } else {
                    reg.register(e.withKind(want));
                }
            }
            LogisticsStore.OutpostLogisticsState opLog = log.getOutpost(st.outpostId);
            if (opLog != null) {
                opLog.friendly = toFriendly;
            }
        }
        SupplyConvoyManager.bumpRoadGraphRevision();
    }

    public static void retrofitMismatchedOutpostBlueprintsInWorld(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data
    ) {
        if (ow == null || data == null) return;
        StructureRegistry reg = data.getStructureRegistry();
        WarfrontStore ws = data.getWarfrontStore();
        for (WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            StructureRegistry.StructureEntry e = reg.get(st.outpostId);
            if (e == null) continue;
            boolean toFriendly = st.owner == WarfrontStore.Faction.FRIENDLY;
            StructureRegistry.StructureKind want = toFriendly
                    ? StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    : StructureRegistry.StructureKind.OUTPOST_ENEMY;
            String bp = e.blueprintId() == null ? "" : e.blueprintId();
            boolean bpMismatch = (toFriendly && bp.startsWith("outposts/enemy_"))
                    || (!toFriendly && bp.startsWith("outposts/friendly_"));
            if (bpMismatch) {
                BuildingEngineManager.swapOutpostFactionBlueprint(srv, ow, data, st.outpostId, want);
            }
        }
    }

    public static void tick(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int dtTicks) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        long now = ow.getGameTime();

        // 1. Daytime HVT Contract timer & dusk auto-wind-down (zero penalty!)
        tickContract(srv, ow, data, dtTicks);

        // 2. Outpost contest & lane heat step (every 20 ticks = 1s)
        contestTickAccum += dtTicks;
        if (contestTickAccum < 20) return;
        int stepTicks = contestTickAccum;
        contestTickAccum = 0;

        WarfrontDirectorLogic.AdjacencyResult adj = getCachedAdjacency(data);
        double rad = cfg.contestRadius();

        for (WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            StructureRegistry.StructureEntry e = data.getStructureRegistry().get(st.outpostId);
            if (e == null) continue;
            double cx = (e.minX() + e.maxX()) * 0.5 + 0.5;
            double cy = e.originY() + 2.0;
            double cz = (e.minZ() + e.maxZ()) * 0.5 + 0.5;

            boolean playerNear = false;
            boolean playerSuppressesGarrison = false;
            int friendlyCount = 0;
            int enemyCount = 0;

            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                if (sp.level() != ow || (!sp.isSpectator() && !sp.isAlive())) continue;
                double pdx = sp.getX() - cx;
                double pdz = sp.getZ() - cz;
                if (pdx * pdx + pdz * pdz <= 72.0 * 72.0) {
                    playerSuppressesGarrison = true;
                }
                if (sp.isSpectator() || sp.isCreative() || DownedAndRelicManager.isPlayerDowned(srv, sp.getUUID())) continue;
                if (sp.distanceToSqr(cx, cy, cz) <= rad * rad) {
                    friendlyCount++;
                    playerNear = true;
                }
            }
            double rad2 = rad * rad;
            java.util.Set<String> countedIds = new java.util.HashSet<>();
            BlockPos centerBp = BlockPos.containing(cx, cy, cz);
            boolean centerLoaded = ow.isLoaded(centerBp);
            if (centerLoaded) {
                AABB box = new AABB(cx - rad, cy - 10, cz - rad, cx + rad, cy + 16, cz + rad);
                for (Entity ent : ow.getEntities((Entity) null, box, Entity::isAlive)) {
                    if (ent instanceof ServerPlayer) continue;
                    if (ent.getVehicle() != null) continue;
                    if (ent instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity ve && ve.isWreck()) continue;
                    double dx = ent.getX() - cx;
                    double dz = ent.getZ() - cz;
                    if (dx * dx + dz * dz > rad2) continue;
                    String uid = WarfrontSquadAiService.extractUnitId(ent);
                    WarfrontStore.SquadUnitRecord rec = uid != null ? ws.getUnit(uid) : null;
                    if (rec != null && rec.isShuttleApc) continue;
                    if (uid != null && rec != null) {
                        countedIds.add(uid);
                    }
                    if (ent.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY)
                            || CompanionAiService.isCompanionEntity(ent)) {
                        friendlyCount++;
                    } else if (ent.getTags().contains(WarfrontSquadAiService.TAG_WF_ENEMY)) {
                        enemyCount++;
                    }
                }
            }
            // Unconditionally include uncounted virtual / non-loaded warfront units (excluding shuttles, airborne & mounted riders,
            // and never-materialized standing garrisons blocked from spawning in a loaded outpost beside a player)
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || countedIds.contains(u.id) || u.isShuttleApc || u.isAirborne) continue;
                if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) continue;
                if (centerLoaded && !u.virtualized && WarfrontSquadAiService.findEntity(ow, u.entityUuid) != null) continue;
                if (centerLoaded && playerSuppressesGarrison && u.isGarrison && u.virtualized && (u.entityUuid == null || u.entityUuid.isBlank())) continue;
                if (u.y < cy - 10.0 || u.y > cy + 16.0) continue;
                double d2 = (u.x - cx) * (u.x - cx) + (u.z - cz) * (u.z - cz);
                if (d2 <= rad2) {
                    if (u.faction == WarfrontStore.Faction.FRIENDLY) friendlyCount++;
                    else enemyCount++;
                }
            }

            // Lane heat escalates where players engage; decays elsewhere
            boolean combatActive = playerNear && (enemyCount > 0 || st.owner == WarfrontStore.Faction.ENEMY);
            double nextHeat = WarfrontDirectorLogic.stepLaneHeat(st.laneHeat, combatActive, stepTicks, cfg);
            if (Math.abs(nextHeat - st.laneHeat) > 0.01) {
                st.laneHeat = nextHeat;
                data.setDirty();
            }

            boolean isBorder = adj.borderFriendly().contains(st.outpostId) || adj.borderEnemy().contains(st.outpostId);
            WarfrontDirectorLogic.ContestStepResult res = WarfrontDirectorLogic.stepOutpostContest(
                    st, friendlyCount, enemyCount, isBorder, now, stepTicks, cfg
            );
            if (res.event() == WarfrontDirectorLogic.ContestEvent.CAPTURED_BY_FRIENDLY) {
                flipOutpostOwnership(srv, ow, data, st, WarfrontStore.Faction.FRIENDLY);
            } else if (res.event() == WarfrontDirectorLogic.ContestEvent.LOST_TO_ENEMY) {
                flipOutpostOwnership(srv, ow, data, st, WarfrontStore.Faction.ENEMY);
            }
        }
    }

    public static void flipOutpostOwnership(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data,
            WarfrontStore.OutpostWarState st, WarfrontStore.Faction nextOwner
    ) {
        st.owner = nextOwner;
        st.contestProgress = 0.0;
        st.damagedBlockCount = 0;
        st.integrityRatio = 1.0;
        st.disabled = false;
        ownerRevision++;
        cachedAdjacency = null;
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry e = reg.get(st.outpostId);
        if (e != null) {
            StructureRegistry.StructureKind nextKind = nextOwner == WarfrontStore.Faction.FRIENDLY
                    ? StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    : StructureRegistry.StructureKind.OUTPOST_ENEMY;
            BuildingEngineManager.swapOutpostFactionBlueprint(srv, ow, data, st.outpostId, nextKind);
        }

        if (nextOwner == WarfrontStore.Faction.FRIENDLY) {
            OutpostLogisticsLogic.syncFromRegistry(data.getLogisticsStore(), reg, BlueprintManifest.get(), StarfallConfig.get().logistics());
            SupplyConvoyManager.bumpRoadGraphRevision();
            broadcast(srv, "§a§l[前哨奪取成功！] §f已成功光復 §e" + st.outpostId + " (T" + st.tier + ")§f！前哨工事正自動改建為我方要塞，180m 戰線走廊已前推，補給車隊與採礦排程啟動（享 5 分鐘佔領保護）。");
        } else {
            LogisticsStore.OutpostLogisticsState opLog = data.getLogisticsStore().getOutpost(st.outpostId);
            if (opLog != null) {
                opLog.friendly = false;
                opLog.padPlatformBuilt = false;
                if (ow != null) {
                    int maxSlots = StarfallConfig.get().logistics().outpostPadMaxCrates();
                    for (int i = 0; i < maxSlots; i++) {
                        int dx = (i % 3) - 1;
                        int dz = (i / 3) - 1;
                        BlockPos bp = new BlockPos(opLog.padX + dx, opLog.padY, opLog.padZ + dz);
                        if (ow.getChunkSource().getChunkNow(bp.getX() >> 4, bp.getZ() >> 4) == null) continue;
                        if (ow.getBlockState(bp).is(StarfallRegistry.RAW_ORE_CRATE.get())) {
                            ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
                        }
                    }
                }
            }
            // Safely abort outbound convoys targeting this lost outpost back toward HQ (releasing bays & recovering in-hand crate)
            for (LogisticsStore.ConvoyMissionRecord cm : data.getLogisticsStore().allConvoys()) {
                if (st.outpostId.equals(cm.targetOutpostId)
                        && !cm.returnLeg
                        && cm.state != LogisticsStore.ConvoyFsmState.IDLE_HQ) {
                    data.getLogisticsStore().releaseAllBaysForConvoy(cm.convoyId);
                    if (cm.state == LogisticsStore.ConvoyFsmState.DWELL_TRANSFER
                            || cm.state == LogisticsStore.ConvoyFsmState.QUEUED_BAY) {
                        boolean returnedToCargo = false;
                        if (cm.inHandCrate != null) {
                            if (opLog != null
                                    && com.starfall.bastion.logistics.FleetPolicyLogic.CRATE_RAW_ORE.equals(cm.inHandCrate.crateId())
                                    && opLog.padOreCrateTiers.size() < StarfallConfig.get().logistics().outpostPadMaxCrates()) {
                                opLog.padOreCrateTiers.add(0, cm.inHandCrate.tier());
                            } else {
                                cm.cargo.add(cm.inHandCrate);
                                returnedToCargo = true;
                            }
                            cm.inHandCrate = null;
                        }
                        cm.transferPhase = LogisticsStore.TransferPhase.NONE;
                        cm.transferTicks = 0;
                        cm.transferTripsDone = 0;
                        cm.transferTripsTarget = 0;
                        if (ow != null) {
                            Entity veh = (cm.vehicleUuid != null && !cm.vehicleUuid.isBlank())
                                    ? WarfrontSquadAiService.findEntity(ow, cm.vehicleUuid) : null;
                            if (returnedToCargo && veh != null && veh.isAlive()) {
                                PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, cm.cargo);
                            }
                            if (cm.loaderUuid != null && !cm.loaderUuid.isBlank()) {
                                Entity ldr = WarfrontSquadAiService.findEntity(ow, cm.loaderUuid);
                                if (ldr != null && ldr.isAlive() && veh != null && veh.isAlive() && ldr.getVehicle() != veh) {
                                    ldr.startRiding(veh, true);
                                    PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(ldr.getId(), "", 0));
                                } else if (ldr != null && ldr.isAlive() && veh == null) {
                                    PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(ldr.getId(), "", 0));
                                    ldr.discard();
                                    cm.loaderUuid = "";
                                }
                            }
                        }
                    }
                    cm.returnLeg = true;
                    SupplyConvoyManager.replanActiveMission(data, cm, StarfallConfig.get().logistics());
                }
            }
            SupplyConvoyManager.bumpRoadGraphRevision();
            broadcast(srv, "§c§l[前哨失守警報！] §f" + st.outpostId + " 遭敵軍奪回！前哨工事遭敵軍改建為敵方據點，產礦與補給派車已暫停（進行中車隊安全返航）。");
        }
        WarfrontSquadAiService.onOutpostOwnershipChanged(ow, data, st.outpostId, nextOwner);
        data.setDirty();
    }

    // --- Daytime HVT Contracts (T1 / T2 / T3, No daily total cap, Independent Per-Tier CDs) ---

    public static CoreCampaignManager.ActionResult acceptContract(ServerPlayer sp, String rawTypeOrTier) {
        if (sp == null || sp.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可接取白日 HVT 合約。");
        }
        MinecraftServer srv = sp.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            return new CoreCampaignManager.ActionResult(false, "目前階段無法接取合約。");
        }
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontDirectorLogic.ContractValidation v = WarfrontDirectorLogic.validateContractAccept(
                ws, data.getStructureRegistry(), rawTypeOrTier,
                ow.getGameTime(), ow.getDayTime(),
                data.getPhase() == CampaignPhase.PAUSED, cfg
        );
        if (!v.ok()) return new CoreCampaignManager.ActionResult(false, v.reason());

        WarfrontConfig.ContractDef def = v.def();
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return new CoreCampaignManager.ActionResult(false, "基地座標未就緒。");

        double dist = 120.0 + def.tier() * 18.0;
        int tx = hq.x() + (int) Math.round(dist);
        int tz = hq.z();
        for (int attempt = 0; attempt < 16; attempt++) {
            double ang = ow.random.nextDouble() * Math.PI * 2.0;
            int cx = hq.x() + (int) Math.round(Math.cos(ang) * dist);
            int cz = hq.z() + (int) Math.round(Math.sin(ang) * dist);
            if (data.getStructureRegistry().findContaining(cx, hq.y(), cz).isEmpty()) {
                tx = cx;
                tz = cz;
                break;
            }
        }
        int ty = (int) Math.round(WarfrontSquadAiService.resolveGroundYFromSky(ow, tx, tz, hq.y()));

        WarfrontStore.ContractState cs = ws.getContract();
        cs.active = true;
        cs.tier = def.tier();
        cs.contractType = def.contractType();
        cs.targetX = tx;
        cs.targetY = ty;
        cs.targetZ = tz;
        cs.remainingTicks = def.durationSeconds() * 20;
        cs.progress = 0;
        cs.jammerPlaced = false;
        cs.jammerPendingPlace = false;
        cs.jammerOrig0 = "";
        cs.jammerOrig1 = "";

        if ("hvt_officer".equals(def.contractType())) {
            int spawned = WarfrontSquadAiService.spawnEnemySquad(ow, data,
                    List.of("heavy", "rifleman", "rifleman", "marksman"),
                    tx, ty, tz, "", "contract_t1", false, true);
            cs.goal = Math.max(1, spawned);
        } else if ("radar_jammer_strike".equals(def.contractType())) {
            cs.jammerX = tx;
            cs.jammerY = ty;
            cs.jammerZ = tz;
            cs.jammerPendingPlace = true;
            tryPlacePendingJammer(ow, cs);
            int spawned = WarfrontSquadAiService.spawnEnemySquad(ow, data,
                    List.of("heavy", "rifleman", "marksman", "at", "breacher"),
                    tx + 2, ty, tz + 2, "", "contract_t2", false, true);
            cs.goal = Math.max(1, spawned) + 1; // always count jammer objective (deferred if unloaded)
        } else {
            // T3 armor_convoy_intercept
            String vehId = WarfrontSquadAiService.spawnEnemyVehicle(ow, data, "superbwarfare:lav_150", tx, ty + 1.0, tz, false, false, false, "contract_t3");
            int vehCount = vehId != null ? 1 : 0;
            int spawned = WarfrontSquadAiService.spawnEnemySquad(ow, data,
                    List.of("heavy", "at", "rifleman", "marksman", "rifleman"),
                    tx + 3, ty, tz, "", "contract_t3", false, true);
            cs.goal = Math.max(1, spawned + vehCount);
        }
        data.setDirty();
        broadcast(srv, String.format("§6§l[白日 HVT 合約啟動] §f%s｜座標 (%d, %d, %d)｜目標 %d｜時限 %ds（失敗/超時/入夜零懲罰）。",
                def.label(), tx, ty, tz, cs.goal, def.durationSeconds()));
        return new CoreCampaignManager.ActionResult(true, "已接取 " + def.label() + "（目標 " + tx + ", " + ty + ", " + tz + "）");
    }

    public static CoreCampaignManager.ActionResult abandonContract(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, String reason) {
        WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
        if (!cs.active) {
            return new CoreCampaignManager.ActionResult(false, "目前沒有進行中的合約。");
        }
        cleanupContractEntitiesAndBlocks(ow, data);
        cs.active = false;
        cs.contractType = "";
        cs.remainingTicks = 0;
        cs.progress = 0;
        cs.goal = 1;
        data.setDirty();
        broadcast(srv, "§7[白日合約結束（零懲罰）] §f" + reason);
        return new CoreCampaignManager.ActionResult(true, "已結束合約（零懲罰）。");
    }

    public static void onContractTargetKilled(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
        if (!cs.active) return;
        cs.progress = Math.min(cs.goal, cs.progress + 1);
        data.setDirty();
        if (cs.progress >= cs.goal) {
            completeContract(srv, ow, data);
        } else {
            broadcast(srv, "§b[HVT 合約進度] §f" + cs.progress + " / " + cs.goal);
        }
    }

    public static boolean onJammerBlockBreak(ServerLevel ow, CampaignSavedData data, BlockPos pos) {
        WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
        if (!cs.active || !cs.jammerPlaced) return false;
        if (pos.getX() == cs.jammerX && pos.getZ() == cs.jammerZ && (pos.getY() == cs.jammerY || pos.getY() == cs.jammerY + 1)) {
            restoreJammerOriginals(ow, cs);
            onContractTargetKilled(ow.getServer(), ow, data);
            return true;
        }
        return false;
    }

    private static void tryPlacePendingJammer(ServerLevel ow, WarfrontStore.ContractState cs) {
        if (!cs.jammerPendingPlace || cs.jammerPlaced) return;
        BlockPos jp = new BlockPos(cs.jammerX, cs.jammerY, cs.jammerZ);
        if (!ow.isLoaded(jp)) return;
        int gy = (int) Math.round(WarfrontSquadAiService.resolveGroundY(ow, cs.jammerX, cs.jammerZ, cs.jammerY));
        cs.jammerY = gy;
        jp = new BlockPos(cs.jammerX, gy, cs.jammerZ);
        cs.jammerOrig0 = NbtBlueprintCache.serializeBlockState(ow.getBlockState(jp));
        cs.jammerOrig1 = NbtBlueprintCache.serializeBlockState(ow.getBlockState(jp.above()));
        ow.setBlock(jp, Blocks.CRYING_OBSIDIAN.defaultBlockState(), 2);
        ow.setBlock(jp.above(), Blocks.REDSTONE_BLOCK.defaultBlockState(), 2);
        cs.jammerPlaced = true;
        cs.jammerPendingPlace = false;
    }

    private static void restoreJammerOriginals(ServerLevel ow, WarfrontStore.ContractState cs) {
        if (!cs.jammerPlaced) {
            cs.jammerPendingPlace = false;
            return;
        }
        BlockPos jp = new BlockPos(cs.jammerX, cs.jammerY, cs.jammerZ);
        if (ow.isLoaded(jp)) {
            var s0 = (cs.jammerOrig0 != null && !cs.jammerOrig0.isBlank()) ? NbtBlueprintCache.parseBlockSpec(cs.jammerOrig0) : Blocks.AIR.defaultBlockState();
            var s1 = (cs.jammerOrig1 != null && !cs.jammerOrig1.isBlank()) ? NbtBlueprintCache.parseBlockSpec(cs.jammerOrig1) : Blocks.AIR.defaultBlockState();
            ow.setBlock(jp, s0, 2);
            ow.setBlock(jp.above(), s1, 2);
        } else {
            cs.pendingJammerRestores.add(new WarfrontStore.ContractState.PendingBlockRestore(
                    cs.jammerX, cs.jammerY, cs.jammerZ, cs.jammerOrig0, cs.jammerOrig1
            ));
        }
        cs.jammerPlaced = false;
        cs.jammerPendingPlace = false;
        cs.jammerOrig0 = "";
        cs.jammerOrig1 = "";
    }

    private static boolean flushPendingJammerRestores(ServerLevel ow, WarfrontStore.ContractState cs) {
        if (cs.pendingJammerRestores == null || cs.pendingJammerRestores.isEmpty()) return false;
        boolean changed = false;
        var it = cs.pendingJammerRestores.iterator();
        while (it.hasNext()) {
            var r = it.next();
            if (r == null) { it.remove(); changed = true; continue; }
            BlockPos jp = new BlockPos(r.x, r.y, r.z);
            if (!ow.isLoaded(jp)) continue;
            var s0 = (r.orig0 != null && !r.orig0.isBlank()) ? NbtBlueprintCache.parseBlockSpec(r.orig0) : Blocks.AIR.defaultBlockState();
            var s1 = (r.orig1 != null && !r.orig1.isBlank()) ? NbtBlueprintCache.parseBlockSpec(r.orig1) : Blocks.AIR.defaultBlockState();
            ow.setBlock(jp, s0, 2);
            ow.setBlock(jp.above(), s1, 2);
            it.remove();
            changed = true;
        }
        return changed;
    }

    private static void completeContract(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
        WarfrontConfig.ContractDef def = StarfallConfig.get().warfront().contract(cs.contractType);
        long now = ow.getGameTime();
        if (def != null) {
            data.getLedger().grantTeamTreasuryCredits(def.treasuryCredits());
            data.getLedger().grantTechCores(def.techCores());
            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                data.getLedger().grantCredits(sp.getUUID(), def.personalCredits());
                if (def.tier() >= 3) {
                    Item plate = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:armor_plate"));
                    if (plate != Items.AIR) {
                        ItemStack stack = new ItemStack(plate, 4);
                        if (!sp.getInventory().add(stack) || !stack.isEmpty()) {
                            sp.drop(stack, false);
                        }
                    }
                }
            }
            cs.tierCooldownUntilGameTime.put(def.tier(), now + def.cooldownSeconds() * 20L);
            broadcast(srv, String.format("§a§l[HVT 合約完成！] §f%s 達成！獎勵：團隊金庫 +%d、在線個人 +%d、科技核心 +%d（T%d 獨立冷卻 %ds）。",
                    def.label(), def.treasuryCredits(), def.personalCredits(), def.techCores(), def.tier(), def.cooldownSeconds()));
        }
        cs.completedCount++;
        cleanupContractEntitiesAndBlocks(ow, data);
        cs.active = false;
        cs.contractType = "";
        cs.remainingTicks = 0;
        cs.progress = 0;
        cs.goal = 1;
        data.setDirty();
    }

    private static void tickContract(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int dtTicks) {
        WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
        if (flushPendingJammerRestores(ow, cs)) {
            data.setDirty();
        }
        if (!cs.active) return;
        if (cs.jammerPendingPlace) {
            tryPlacePendingJammer(ow, cs);
            if (cs.jammerPlaced) data.setDirty();
        }
        long tod = Math.floorMod(ow.getDayTime(), 24000L);
        if (tod >= 12000L) {
            abandonContract(srv, ow, data, "入夜時間已到，合約自動撤收。");
            return;
        }
        cs.remainingTicks = Math.max(0, cs.remainingTicks - dtTicks);
        if (cs.remainingTicks == 0) {
            abandonContract(srv, ow, data, "合約時限已到，目標已撤離。");
        }
    }

    public static void cleanupContractEntitiesAndBlocks(ServerLevel ow, CampaignSavedData data) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.ContractState cs = ws.getContract();
        restoreJammerOriginals(ow, cs);
        for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
            if (!u.isContractTarget) continue;
            WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
            ws.removeUnit(u.id);
            WarfrontSquadAiService.evictSquadCachesIfEmpty(ws, u.squadId);
        }
    }

    private static void broadcast(MinecraftServer srv, String msg) {
        if (srv != null) srv.getPlayerList().broadcastSystemMessage(Component.literal(msg), false);
    }
}
