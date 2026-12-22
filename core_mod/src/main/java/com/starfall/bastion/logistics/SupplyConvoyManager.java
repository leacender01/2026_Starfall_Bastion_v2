package com.starfall.bastion.logistics;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.network.S2CVehicleCargoPayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Phase 3 Pure-Java Supply Convoy Engine:
 * - Smart Pool dispatch (up to 12-16 convoys scaled by ae2_logistics_center tier)
 * - Off-chunk zero-entity virtual transit <-> seamless physical materialization near players
 * - HQ 2D obstacle-clearance A* + N/E/S/W gate transit
 * - Live road graph merging ROAD_SEGMENT + completed MINE_SPUR_ROAD + Dijkstra damaged-road detour
 * - Smart short-distance REVERSING (<28m) vs flat THREE_POINT_TURN + HALTED_SOS recovery
 * - Outpost exterior bay parking queue (QUEUED_BAY), NPC loader dismount & 2-arm carry choreography,
 *   3D truck bed [0..4] cargo visuals, and Seat 2 player HMG reservation.
 */
public final class SupplyConvoyManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallConvoy");
    private static final String TAG_CONVOY_UNIT = "starfall_convoy_unit";
    private static final String TAG_CONVOY_CREW = "starfall_convoy_crew";
    private static final String TAG_CONVOY_DRIVER = "starfall_convoy_driver";
    private static final String TAG_CONVOY_LOADER = "starfall_convoy_loader";
    private static final String TAG_CONVOY_ID_PREFIX = "starfall_convoy_id_";

    private static final Function<Entity, Integer> CONVOY_SEAT_OVERRIDE = ent -> {
        if (ent == null) return 2;
        if (ent.getTags().contains(TAG_CONVOY_DRIVER)) return 0;
        if (ent.getTags().contains(TAG_CONVOY_LOADER)) return 1;
        return 2;
    };

    private static final Map<UUID, String> VEHICLE_TO_CONVOY = new ConcurrentHashMap<>();
    private static final Map<String, Integer> CONVOY_PLANNED_REV = new ConcurrentHashMap<>();
    private static final Map<String, double[]> CONVOY_LAST_OBSTACLE_XZ = new ConcurrentHashMap<>();
    private static final Map<String, ConvoySplinePath> CONVOY_SPLINE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ConvoyManeuverPlanner.ManeuverPlan> CONVOY_MANEUVER_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Map<Long, Long>> CONVOY_HQ_DYNAMIC_BLOCKS = new ConcurrentHashMap<>();
    private static final Map<String, Double> CONVOY_LATERAL_OFFSET = new ConcurrentHashMap<>();
    private static final int OBSTRUCTION_DEBOUNCE_TICKS = 8;
    private static final double MAX_LATERAL_STEP_PER_TICK = 0.08;

    private enum ObstructionResult {
        CLEAR,
        DEBOUNCING,
        BLOCKED
    }
    private static final Set<String> PENDING_MATERIALIZED_OUTPOSTS = ConcurrentHashMap.newKeySet();
    private static final long HQ_DISPATCH_COOLDOWN_TICKS = 160L; // 8s stagger between departures
    private static final Set<String> ROAD_SURFACE_PATHS = Set.of(
            "cobblestone", "andesite", "coarse_dirt", "gravel",
            "polished_deepslate", "stone_bricks", "deepslate_tile_slab",
            "sky_stone_brick", "metal_girder", "industrial_iron_block"
    );
    private static long lastHqDispatchGameTime = -9999L;
    public record RoadGraphSnapshot(int rev, ConvoyRoadGraph graph, StructureRegistry regSnap) {}

    private static volatile int roadGraphRevision = 1;
    private static final Object GRAPH_PUBLISH_LOCK = new Object();
    private static volatile RoadGraphSnapshot cachedGraphSnap = null;
    private static int graphEpoch = 1;
    private static boolean asyncGraphInFlight = false;
    private static final java.util.concurrent.ExecutorService ASYNC_GRAPH_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Starfall-RoadGraphBuilder");
                t.setDaemon(true);
                return t;
            });
    private static int economyTickCounter = 0;
    private static int haltedRetryCounter = 0;
    private static double lastTickMs = 0.0;

    static {
        VehicleHooks.registerConvoyPreTickCallback(SupplyConvoyManager::onConvoyVehiclePreBaseTick);
        ASYNC_GRAPH_EXEC.execute(() -> {});
    }

    private SupplyConvoyManager() {}

    static void invalidateConvoySpline(String convoyId) {
        if (convoyId != null) {
            CONVOY_SPLINE_CACHE.remove(convoyId);
            CONVOY_MANEUVER_CACHE.remove(convoyId);
            CONVOY_LATERAL_OFFSET.remove(convoyId);
        }
    }

    private static ConvoySplinePath getOrBuildSpline(LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg) {
        if (m == null || m.waypoints.isEmpty()) return null;
        ConvoySplinePath existing = CONVOY_SPLINE_CACHE.get(m.convoyId);
        if (existing != null && !existing.isEmpty()) {
            return existing;
        }
        ConvoySplinePath built = ConvoySplinePath.fromWaypoints(m.waypoints, cfg);
        CONVOY_SPLINE_CACHE.put(m.convoyId, built);
        return built;
    }

    private static Set<Long> getActiveHqBlockedCells(String convoyId) {
        Map<Long, Long> map = CONVOY_HQ_DYNAMIC_BLOCKS.get(convoyId);
        if (map == null || map.isEmpty()) return Set.of();
        long nowMs = System.currentTimeMillis();
        map.entrySet().removeIf(en -> en.getValue() <= nowMs);
        return map.isEmpty() ? Set.of() : new HashSet<>(map.keySet());
    }

    private static void markConvoyControlled(Entity veh, boolean controlled) {
        if (veh instanceof ConvoyVehicleAccess access) {
            access.starfall$setConvoyControlled(controlled);
        }
    }

    private static void onConvoyVehiclePreBaseTick(Entity veh) {
        if (veh == null || !(veh.level() instanceof ServerLevel ow)) return;
        if (ow != ow.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() != CampaignPhase.ACTIVE || data.getPendingDawnRestoreDay() > 0) return;

        String cid = VEHICLE_TO_CONVOY.get(veh.getUUID());
        LogisticsStore store = data.getLogisticsStore();
        LogisticsStore.ConvoyMissionRecord m = cid != null ? store.getConvoy(cid) : store.findConvoyByVehicleUuid(veh.getUUID().toString());
        if (m == null || m.virtualMode || m.manualPaused) return;
        if (m.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) return;

        long gt = ow.getGameTime();
        if (m.lastPhysicalStepTick == gt) return;
        m.lastPhysicalStepTick = gt;

        StructureRegistry.StructureEntry logSlot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        int logTier = logSlot != null ? logSlot.tier() : 0;
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        stepPhysicalConvoy(ow, data, m, logTier, cfg);
    }

    public static void bumpRoadGraphRevision() {
        roadGraphRevision++;
    }

    public static int getRoadGraphRevision() {
        return roadGraphRevision;
    }

    public static double getLastTickMs() {
        return lastTickMs;
    }

    public static void onConfigReloaded() {
        bumpRoadGraphRevision();
    }

    public static boolean isConvoyVehicle(Entity entity) {
        if (entity == null) return false;
        return VEHICLE_TO_CONVOY.containsKey(entity.getUUID()) || entity.getTags().contains(TAG_CONVOY_UNIT);
    }

    public static boolean isConvoyCrew(Entity entity) {
        return entity != null && entity.getTags().contains(TAG_CONVOY_CREW);
    }

    public static boolean isRoadGraphCacheReady() {
        RoadGraphSnapshot s = cachedGraphSnap;
        return s != null && s.rev() == roadGraphRevision;
    }

    public static int getCachedRoadGraphRevision() {
        RoadGraphSnapshot s = cachedGraphSnap;
        return s != null ? s.rev() : -1;
    }

    public static StructureRegistry getCachedRoadGraphRegistrySnapshot() {
        RoadGraphSnapshot s = cachedGraphSnap;
        return s != null ? s.regSnap() : null;
    }

    private static StructureRegistry snapshotStructureRegistry(StructureRegistry src) {
        StructureRegistry snap = new StructureRegistry();
        if (src != null) {
            snap.setHqState(src.getHqState());
            for (StructureRegistry.StructureEntry e : src.all()) {
                snap.register(e);
            }
        }
        return snap;
    }

    /**
     * Non-blocking atomic road-graph snapshot getter for high-frequency tick callers (Warfront AI / vehicles).
     * Guarantees graph, rev, and regSnap are always published and read atomically via a single immutable record.
     */
    public static RoadGraphSnapshot getAvailableOrScheduleAsyncRoadGraphSnapshot(CampaignSavedData data) {
        int rev = roadGraphRevision;
        RoadGraphSnapshot cur = cachedGraphSnap;
        if (cur != null && cur.rev() == rev) {
            return cur;
        }
        if (data != null) {
            final int epoch;
            synchronized (GRAPH_PUBLISH_LOCK) {
                if (asyncGraphInFlight) {
                    return cachedGraphSnap;
                }
                asyncGraphInFlight = true;
                epoch = graphEpoch;
            }
            try {
                final StructureRegistry regSnap = snapshotStructureRegistry(data.getStructureRegistry());
                final LogisticsStore logSnap = new LogisticsStore();
                LogisticsStore.HqLogisticsState srcHq = data.getLogisticsStore().getHq();
                LogisticsStore.HqLogisticsState dstHq = logSnap.getHq();
                dstHq.dockBayX = srcHq.dockBayX;
                dstHq.dockBayY = srcHq.dockBayY;
                dstHq.dockBayZ = srcHq.dockBayZ;
                for (LogisticsStore.OutpostLogisticsState op : data.getLogisticsStore().allOutposts()) {
                    LogisticsStore.OutpostLogisticsState cp = logSnap.getOrCreateOutpost(op.outpostId);
                    cp.tier = op.tier;
                    cp.friendly = op.friendly;
                    cp.bayX = op.bayX;
                    cp.bayY = op.bayY;
                    cp.bayZ = op.bayZ;
                    cp.approachX = op.approachX;
                    cp.approachZ = op.approachZ;
                    cp.roadJoinX = op.roadJoinX;
                    cp.roadJoinZ = op.roadJoinZ;
                }
                final Set<String> damagedIds = data.getFieldConstructionStore().collectDamagedStructureIds();
                ASYNC_GRAPH_EXEC.execute(() -> {
                    try {
                        ConvoyRoadGraph built = ConvoyRoadGraph.build(regSnap, null, logSnap);
                        for (String id : damagedIds) {
                            built.markStructureIdDamaged(id);
                        }
                        synchronized (GRAPH_PUBLISH_LOCK) {
                            if (graphEpoch == epoch && (cachedGraphSnap == null || cachedGraphSnap.rev() < rev)) {
                                cachedGraphSnap = new RoadGraphSnapshot(rev, built, regSnap);
                            }
                        }
                    } catch (Throwable t) {
                        LOGGER.warn("[StarfallConvoy] Async road graph build failed: {}", t.toString());
                    } finally {
                        synchronized (GRAPH_PUBLISH_LOCK) {
                            if (graphEpoch == epoch) {
                                asyncGraphInFlight = false;
                            }
                        }
                    }
                });
            } catch (Throwable t) {
                synchronized (GRAPH_PUBLISH_LOCK) {
                    if (graphEpoch == epoch) {
                        asyncGraphInFlight = false;
                    }
                }
                LOGGER.warn("[StarfallConvoy] Failed scheduling async road graph build: {}", t.toString());
            }
        }
        return cachedGraphSnap;
    }

    public static ConvoyRoadGraph getAvailableOrScheduleAsyncRoadGraph(CampaignSavedData data) {
        RoadGraphSnapshot s = getAvailableOrScheduleAsyncRoadGraphSnapshot(data);
        return s != null ? s.graph() : null;
    }

    public static ConvoyRoadGraph getRoadGraph(CampaignSavedData data) {
        int rev = roadGraphRevision;
        RoadGraphSnapshot cur = cachedGraphSnap;
        if (cur != null && cur.rev() == rev) {
            return cur.graph();
        }
        StructureRegistry regSnap = snapshotStructureRegistry(data.getStructureRegistry());
        ConvoyRoadGraph built = ConvoyRoadGraph.build(
                data.getStructureRegistry(),
                data.getFieldConstructionStore(),
                data.getLogisticsStore()
        );
        synchronized (GRAPH_PUBLISH_LOCK) {
            if (cachedGraphSnap == null || cachedGraphSnap.rev() <= rev) {
                cachedGraphSnap = new RoadGraphSnapshot(rev, built, regSnap);
            }
            return cachedGraphSnap.graph();
        }
    }

    public static void onServerStarted(ServerStartedEvent event) {
        VEHICLE_TO_CONVOY.clear();
        CONVOY_PLANNED_REV.clear();
        CONVOY_SPLINE_CACHE.clear();
        CONVOY_MANEUVER_CACHE.clear();
        CONVOY_HQ_DYNAMIC_BLOCKS.clear();
        CONVOY_LATERAL_OFFSET.clear();
        PENDING_MATERIALIZED_OUTPOSTS.clear();
        lastHqDispatchGameTime = -9999L;
        synchronized (GRAPH_PUBLISH_LOCK) {
            graphEpoch++;
            asyncGraphInFlight = false;
            cachedGraphSnap = null;
        }
        economyTickCounter = 0;
        PlayerFleetService.initCallbacks();
        VehicleHooks.registerConvoyPreTickCallback(SupplyConvoyManager::onConvoyVehiclePreBaseTick);

        ServerLevel ow = event.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        OutpostLogisticsLogic.syncFromRegistry(store, data.getStructureRegistry(), BlueprintManifest.get(), StarfallConfig.get().logistics());

        // Re-bind already-loaded convoy entities by UUID / tag without duplicating
        rebindLoadedEntities(ow, store);
        bumpRoadGraphRevision();
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        VEHICLE_TO_CONVOY.clear();
        CONVOY_PLANNED_REV.clear();
        CONVOY_SPLINE_CACHE.clear();
        CONVOY_MANEUVER_CACHE.clear();
        CONVOY_HQ_DYNAMIC_BLOCKS.clear();
        CONVOY_LATERAL_OFFSET.clear();
        PENDING_MATERIALIZED_OUTPOSTS.clear();
        lastHqDispatchGameTime = -9999L;
        synchronized (GRAPH_PUBLISH_LOCK) {
            graphEpoch++;
            asyncGraphInFlight = false;
            cachedGraphSnap = null;
        }
    }

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Entity e = event.getEntity();
        if (e.getTags().contains(TAG_CONVOY_UNIT)) {
            if (e instanceof VehicleEntity ve) {
                ve.setEntityIndexOverride(CONVOY_SEAT_OVERRIDE);
            }
            String cid = extractConvoyTagId(e);
            if (cid != null) {
                CampaignSavedData data = CampaignSavedData.get(sl);
                LogisticsStore.ConvoyMissionRecord m = data.getLogisticsStore().getConvoy(cid);
                if (m == null || m.virtualMode) {
                    // Orphaned / virtual-recalled entity from chunk reload -> discard cleanly
                    e.discard();
                    return;
                }
                if (m.vehicleUuid.isBlank() || m.vehicleUuid.equals(e.getUUID().toString())) {
                    m.vehicleUuid = e.getUUID().toString();
                    VEHICLE_TO_CONVOY.put(e.getUUID(), cid);
                    m.virtualMode = false;
                    markConvoyControlled(e, true);
                    PhysicalCargoCarryService.setTruckBedCrates(sl, data, e, m.cargo);
                } else {
                    Entity existing = sl.getEntity(UUID.fromString(m.vehicleUuid));
                    if (existing != null && existing.isAlive() && existing != e) {
                        e.discard();
                    } else {
                        m.vehicleUuid = e.getUUID().toString();
                        VEHICLE_TO_CONVOY.put(e.getUUID(), cid);
                        markConvoyControlled(e, true);
                        PhysicalCargoCarryService.setTruckBedCrates(sl, data, e, m.cargo);
                    }
                }
            }
        } else if (e.getTags().contains(TAG_CONVOY_CREW)) {
            String cid = extractConvoyTagId(e);
            CampaignSavedData data = CampaignSavedData.get(sl);
            LogisticsStore.ConvoyMissionRecord m = cid != null ? data.getLogisticsStore().getConvoy(cid) : null;
            String uid = e.getUUID().toString();
            if (m == null || m.virtualMode || (!uid.equals(m.driverUuid) && !uid.equals(m.loaderUuid))) {
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(e.getId(), "", 0));
                e.stopRiding();
                e.discard();
            } else if (e instanceof Mob cMob) {
                com.starfall.bastion.companion.NpcCombatNormalizer.applyImmortalService(cMob);
            }
        } else if (e instanceof ItemEntity ie && ie.getTags().contains("starfall_strategic_crate")) {
            long epoch = CampaignSavedData.get(sl).getLogisticsRollbackEpoch();
            if (!ie.getTags().contains("starfall_crate_epoch_" + epoch)) {
                ie.discard();
            }
        }
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        checkRoadOrHqDirty(CampaignSavedData.get(sl), event.getPos());
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        checkRoadOrHqDirty(CampaignSavedData.get(sl), event.getPos());
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        LogisticsStore store = data.getLogisticsStore();
        boolean dirty = false;
        boolean graphBumped = false;
        for (BlockPos p : event.getAffectedBlocks()) {
            BlockState st = sl.getBlockState(p);
            ResourceLocation bk = BuiltInRegistries.BLOCK.getKey(st.getBlock());
            String crateId = bk != null ? bk.toString() : "";
            if (FleetPolicyLogic.isCarryableCrateId(crateId)) {
                int tier = 1;
                if (sl.getBlockEntity(p) instanceof RawOreCrateBlockEntity oreBe) {
                    tier = oreBe.getOreTier();
                }
                PhysicalCargoCarryService.consumeMatchingOutpostPadCrateIfAtPad(store, p, crateId, tier);
                store.removeGroundCrate(LogisticsStore.packPos(p.getX(), p.getY(), p.getZ()));
                dirty = true;
            }
            if (!graphBumped && checkRoadOrHqDirty(data, p)) {
                graphBumped = true;
            }
        }
        if (dirty) data.setDirty();
    }

    private static boolean checkRoadOrHqDirty(CampaignSavedData data, BlockPos pos) {
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT
                    || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                    || e.kind() == StructureRegistry.StructureKind.HQ_INTERNAL_ROAD
                    || e.kind() == StructureRegistry.StructureKind.HQ_GATE
                    || e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                bumpRoadGraphRevision();
                return true;
            }
        }
        // Also invalidate graph if block mutated near an outpost approach bay/link
        for (LogisticsStore.OutpostLogisticsState op : data.getLogisticsStore().allOutposts()) {
            if (Math.hypot(pos.getX() + 0.5 - op.bayX, pos.getZ() + 0.5 - op.bayZ) <= 28.0) {
                bumpRoadGraphRevision();
                return true;
            }
        }
        return false;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        long t0 = System.nanoTime();
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() != CampaignPhase.ACTIVE || data.getPendingDawnRestoreDay() > 0) {
            lastTickMs = (System.nanoTime() - t0) / 1_000_000.0;
            return;
        }

        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry logSlot = reg.findBySlot("ae2_logistics_center");
        int logTier = logSlot != null ? logSlot.tier() : 0;

        // 1. 1-second economy, outpost pad block sync, and Smart Pool dispatch
        economyTickCounter++;
        if (economyTickCounter >= 20) {
            economyTickCounter = 0;
            if (OutpostLogisticsLogic.syncFromRegistry(store, reg, BlueprintManifest.get(), cfg)) {
                bumpRoadGraphRevision();
            }
            for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
                op.disabledByDamage = data.getWarfrontStore().isOutpostDisabled(op.outpostId);
            }
            int refined = OutpostLogisticsLogic.stepEconomy(
                    store, logTier, cfg, 1.0,
                    amt -> data.getLedger().spendTeamTreasuryCredits(amt)
            );
            if (refined > 0 || !store.allOutposts().isEmpty() || !store.getHq().refineryQueue.isEmpty()) {
                data.setDirty();
            }

            for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
                syncOutpostPadBlocks(ow, data, op);
            }
            syncHqUpkeepPadBlocks(ow, data);

            ensureStartingConvoySlots(store, logTier, cfg);
            dispatchIdleConvoys(ow, data, store, cfg);

            // Periodic recovery check for HALTED_SOS convoys ONLY when a 60s tempBlockedEdge actually expired (never reset every 5s)
            haltedRetryCounter++;
            if (haltedRetryCounter >= 5) {
                haltedRetryCounter = 0;
                long nowGt = ow.getGameTime();
                for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
                    if (m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS && !m.manualPaused) {
                        boolean expiredAny = m.tempBlockedEdges.entrySet().removeIf(en -> nowGt - en.getValue() >= 1200L);
                        if (expiredAny) {
                            tryResumeHaltedConvoy(ow, data, m, cfg, false);
                        }
                    }
                }
            }
        }

        // 2. Step every convoy (virtual vs physical seamless switching within < 1.5ms budget)
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();
        for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
            if (m.manualPaused) continue;
            if (m.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) {
                if (!m.virtualMode) {
                    dematerializeConvoy(ow, data, m);
                }
                continue;
            }

            boolean shouldPhys = shouldConvoyBePhysical(ow, m, players, cfg);
            if (shouldPhys && m.virtualMode) {
                materializeConvoy(ow, data, m);
            } else if (!shouldPhys && !m.virtualMode) {
                dematerializeConvoy(ow, data, m);
            }

            if (m.virtualMode) {
                stepVirtualConvoy(ow, data, m, logTier, cfg);
            } else if (m.lastPhysicalStepTick != ow.getGameTime()) {
                m.lastPhysicalStepTick = ow.getGameTime();
                stepPhysicalConvoy(ow, data, m, logTier, cfg);
            }
        }

        lastTickMs = (System.nanoTime() - t0) / 1_000_000.0;
    }

    private static void ensureStartingConvoySlots(LogisticsStore store, int logTier, LogisticsConfig cfg) {
        int cap = cfg.convoyPoolCapForLogisticsTier(logTier);
        int target = Math.min(cap, Math.max(cfg.convoyStartingCount(), store.getHq().unlockedConvoys));
        store.getHq().unlockedConvoys = target;
        while (store.allConvoys().size() < target) {
            String cid = store.allocateConvoyId();
            LogisticsStore.ConvoyMissionRecord rec = new LogisticsStore.ConvoyMissionRecord(cid);
            rec.x = store.getHq().dockBayX;
            rec.y = store.getHq().dockBayY;
            rec.z = store.getHq().dockBayZ;
            rec.headingYaw = store.getHq().dockYaw;
            rec.state = LogisticsStore.ConvoyFsmState.IDLE_HQ;
            rec.virtualMode = true;
            store.putConvoy(rec);
        }
    }

    private static void dispatchIdleConvoys(
            ServerLevel ow, CampaignSavedData data, LogisticsStore store, LogisticsConfig cfg
    ) {
        long gt = ow.getGameTime();
        if (gt - lastHqDispatchGameTime < HQ_DISPATCH_COOLDOWN_TICKS) {
            return;
        }
        LogisticsStore.HqLogisticsState hq = store.getHq();
        for (LogisticsStore.ConvoyMissionRecord active : store.allConvoys()) {
            if (active.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) continue;
            if (Math.hypot(active.x - hq.dockBayX, active.z - hq.dockBayZ) < 14.0) {
                return;
            }
        }
        for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
            if (m.state != LogisticsStore.ConvoyFsmState.IDLE_HQ || m.manualPaused) continue;
            OutpostLogisticsLogic.DispatchDecision dec = OutpostLogisticsLogic.selectBestDispatchOutpost(store, cfg);
            if (dec == null) break;
            var res = startConvoyMissionToOutpost(ow, data, m, dec.outpostId(), dec.loadUpkeepCrate(), cfg);
            if (res.ok()) {
                lastHqDispatchGameTime = gt;
                break; // At most 1 convoy dispatched per call
            }
        }
    }

    public static CoreCampaignManager.ActionResult startConvoyMissionToOutpost(
            ServerLevel ow,
            CampaignSavedData data,
            LogisticsStore.ConvoyMissionRecord m,
            String outpostId,
            boolean loadUpkeepCrate,
            LogisticsConfig cfg
    ) {
        LogisticsStore store = data.getLogisticsStore();
        LogisticsStore.OutpostLogisticsState op = store.getOutpost(outpostId);
        if (op == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到前哨站：" + outpostId);
        }
        m.targetOutpostId = outpostId;
        m.returnLeg = false;
        m.cargo.clear();
        m.tempBlockedEdges.clear();
        m.transferTripsDone = 0;
        m.transferTripsTarget = 0;
        m.transferTicks = 0;
        m.transferPhase = LogisticsStore.TransferPhase.NONE;
        m.blockedReason = "";
        m.inHandCrate = null;
        m.x = store.getHq().dockBayX;
        m.y = store.getHq().dockBayY;
        m.z = store.getHq().dockBayZ;
        m.headingYaw = store.getHq().dockYaw;
        m.currentSpeed = 0.0;
        m.createdDay = Math.max(1, data.getDayNumber());

        if (loadUpkeepCrate && store.getHq().upkeepCrateStock > 0) {
            store.getHq().upkeepCrateStock--;
            m.cargo.add(new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_UPKEEP, 1, 0, "hq"));
        }

        boolean routed = planRouteForMission(data, m, m.x, m.z, op.bayX, op.bayZ, true, cfg);
        if (!routed) {
            // Refund reserved upkeep crate if road completely unreachable
            if (!m.cargo.isEmpty()) {
                store.getHq().upkeepCrateStock += m.cargo.size();
                m.cargo.clear();
            }
            m.state = LogisticsStore.ConvoyFsmState.HALTED_SOS;
            m.blockedReason = "無法規劃通往 " + outpostId + " 的可行路網（請修復道路或鋪設礦脈支路）";
            data.setDirty();
            return new CoreCampaignManager.ActionResult(false, m.blockedReason);
        }

        m.state = LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT;
        ConvoySplinePath startSpline = CONVOY_SPLINE_CACHE.get(m.convoyId);
        if (startSpline != null && !startSpline.isEmpty()) {
            m.headingYaw = startSpline.sampleAtS(0.0).tangentYawDeg();
        }
        if (!m.virtualMode && !m.vehicleUuid.isBlank()) {
            Entity veh = resolveEntity(ow, m.vehicleUuid);
            if (veh != null && veh.isAlive()) {
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
            } else {
                m.vehicleUuid = "";
                m.virtualMode = true;
            }
        }
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "已指派 " + m.convoyId + " 前往 " + outpostId);
    }

    private record HqLegPlan(boolean reachable, List<double[]> waypoints, List<String> edgeKeys, double cost) {}

    private static HqLegPlan planHqInteriorLeg(
            StructureRegistry reg,
            ConvoyRoadGraph graph,
            double fromX, double fromZ, double fromY,
            double toX, double toZ, double toY,
            Set<String> tempBlockedEdges,
            Set<Long> dynHqBlocks,
            LogisticsConfig cfg,
            double[] aheadObstacleXZ
    ) {
        // Primary: 100% persisted HQ_INTERNAL_ROAD graph (zero chunk-loading dependency!)
        if (graph.hasHqInternalRoads()) {
            ConvoyRoadGraph.RouteResult hqRr = graph.findHqInternalRoute(fromX, fromZ, toX, toZ, tempBlockedEdges, cfg, aheadObstacleXZ);
            if (hqRr.reachable() && !hqRr.waypoints().isEmpty()) {
                List<double[]> wps = new ArrayList<>(hqRr.waypoints().size() + 2);
                double[] first = hqRr.waypoints().get(0);
                if (Math.hypot(first[0] - fromX, first[2] - fromZ) > 1.5) {
                    wps.add(new double[]{fromX, fromY, fromZ, 0.0});
                }
                for (double[] pt : hqRr.waypoints()) {
                    wps.add(new double[]{pt[0], pt[1], pt[2], 0.0});
                }
                double[] last = wps.get(wps.size() - 1);
                if (Math.hypot(last[0] - toX, last[2] - toZ) > 1.5) {
                    wps.add(new double[]{toX, toY, toZ, 0.0});
                }
                return new HqLegPlan(true, wps, hqRr.edgeKeys(), hqRr.totalCost());
            }
        }
        // Fallback: off-road recovery or legacy/synthetic registry without HQ_INTERNAL_ROAD entries
        Set<Long> preferred = graph.collectHqRoadCells2m();
        HqAStarPlanner.AStarResult astar = HqAStarPlanner.planInsideHq(reg, fromX, fromZ, toX, toZ, fromY, toY, dynHqBlocks, preferred);
        if (!astar.found() || astar.waypoints().isEmpty()) {
            return new HqLegPlan(false, List.of(), List.of(), Double.MAX_VALUE);
        }
        List<double[]> wps = new ArrayList<>(astar.waypoints().size());
        double dist = 0.0;
        for (int i = 0; i < astar.waypoints().size(); i++) {
            double[] pt = astar.waypoints().get(i);
            wps.add(new double[]{pt[0], pt[1], pt[2], 0.0});
            if (i > 0) {
                double[] prev = astar.waypoints().get(i - 1);
                dist += Math.hypot(pt[0] - prev[0], pt[2] - prev[2]);
            }
        }
        double hqSpd = cfg != null ? Math.max(0.15, cfg.convoyHqSpeed()) : 0.35;
        return new HqLegPlan(true, wps, List.of(), (dist / hqSpd) * 1.15);
    }

    public static boolean planRouteForMission(
            CampaignSavedData data,
            LogisticsStore.ConvoyMissionRecord m,
            double fromX,
            double fromZ,
            double toX,
            double toZ,
            boolean startingInsideHq,
            LogisticsConfig cfg
    ) {
        StructureRegistry reg = data.getStructureRegistry();
        ConvoyRoadGraph graph = getRoadGraph(data);
        m.waypoints.clear();
        m.roadEdgeKeys.clear();
        m.wpIdx = 0;
        m.splineS = 0.0;
        m.gearShiftTicks = 0;
        m.currentEdgeIdx = -1;
        CONVOY_SPLINE_CACHE.remove(m.convoyId);
        CONVOY_MANEUVER_CACHE.remove(m.convoyId);
        Set<Long> dynHqBlocks = getActiveHqBlockedCells(m.convoyId);

        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        boolean startInHq = startingInsideHq || isInsideHqBounds(reg, fromX, fromZ);
        boolean endInHq = isInsideHqBounds(reg, toX, toZ);

        if (startInHq && endInHq) {
            double goalY = data.getLogisticsStore().getHq().dockBayY;
            double[] hqObsAvoid = CONVOY_LAST_OBSTACLE_XZ.get(m.convoyId);
            HqLegPlan leg = planHqInteriorLeg(reg, graph, fromX, fromZ, m.y, toX, toZ, goalY, m.tempBlockedEdges.keySet(), dynHqBlocks, cfg, hqObsAvoid);
            if (!leg.reachable() || leg.waypoints().isEmpty()) {
                CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
                return false;
            }
            m.waypoints.addAll(leg.waypoints());
            m.roadEdgeKeys.addAll(leg.edgeKeys());
            bindInitialSpline(m, cfg);
            CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
            m.replanCount++;
            return !m.waypoints.isEmpty();
        }

        List<StructureRegistry.StructureEntry> gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE);
        if (gates.isEmpty() || hqs == null) {
            ConvoyRoadGraph.RouteResult rr = (!endInHq && m.targetOutpostId != null && !m.targetOutpostId.isBlank())
                    ? graph.findRouteToOutpost(fromX, fromZ, m.targetOutpostId, m.tempBlockedEdges.keySet(), cfg, 96.0, null)
                    : graph.findRoute(fromX, fromZ, toX, toZ, m.tempBlockedEdges.keySet(), cfg);
            if (!rr.reachable() && !endInHq) {
                rr = graph.findRoute(fromX, fromZ, toX, toZ, m.tempBlockedEdges.keySet(), cfg);
            }
            CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
            if (!rr.reachable()) return false;
            m.waypoints.addAll(rr.waypoints());
            if (m.waypoints.isEmpty() || Math.hypot(m.waypoints.get(m.waypoints.size() - 1)[0] - toX, m.waypoints.get(m.waypoints.size() - 1)[2] - toZ) > 1.0) {
                m.waypoints.add(new double[]{toX, m.y, toZ, 1.0});
            }
            m.roadEdgeKeys.addAll(rr.edgeKeys());
            bindInitialSpline(m, cfg);
            return true;
        }

        // Evaluate HQ-interior + exterior TOTAL route cost across ALL 4 HQ_GATEs with full multi-gate fallback
        ConvoyRoadGraph.RouteResult bestRoad = null;
        HqLegPlan bestHqLeg = null;
        StructureRegistry.StructureEntry bestGate = null;
        double bestTotalCost = Double.MAX_VALUE;
        double[] obsAvoid = startInHq ? null : CONVOY_LAST_OBSTACLE_XZ.get(m.convoyId);
        double dockGoalY = data.getLogisticsStore().getHq().dockBayY;

        for (StructureRegistry.StructureEntry gate : gates) {
            double gx = (gate.minX() + gate.maxX()) * 0.5 + 0.5;
            double gz = (gate.minZ() + gate.maxZ()) * 0.5 + 0.5;
            double gy = gate.originY() + 1.0;
            if (graph.findNearestNode(gx, gz, 36.0) == null) continue;
            double rStartX = startInHq ? gx : fromX;
            double rStartZ = startInHq ? gz : fromZ;
            double rGoalX = endInHq ? gx : toX;
            double rGoalZ = endInHq ? gz : toZ;
            ConvoyRoadGraph.RouteResult rr;
            if (!endInHq && m.targetOutpostId != null && !m.targetOutpostId.isBlank()) {
                rr = graph.findRouteToOutpost(
                        rStartX, rStartZ, m.targetOutpostId,
                        m.tempBlockedEdges.keySet(), cfg,
                        startInHq ? 36.0 : 96.0, obsAvoid
                );
                if (!rr.reachable()) {
                    rr = graph.findRoute(
                            rStartX, rStartZ, rGoalX, rGoalZ,
                            m.tempBlockedEdges.keySet(), cfg,
                            startInHq ? 36.0 : 96.0, obsAvoid
                    );
                }
            } else {
                rr = graph.findRoute(
                        rStartX, rStartZ, rGoalX, rGoalZ,
                        m.tempBlockedEdges.keySet(), cfg,
                        startInHq ? 36.0 : 96.0, obsAvoid
                );
            }
            if (!rr.reachable()) continue;

            HqLegPlan hqLeg = null;
            double hqCost = 0.0;
            if (startInHq) {
                double[] hqObsAvoid = CONVOY_LAST_OBSTACLE_XZ.get(m.convoyId);
                hqLeg = planHqInteriorLeg(reg, graph, fromX, fromZ, m.y, gx, gz, gy, m.tempBlockedEdges.keySet(), dynHqBlocks, cfg, hqObsAvoid);
                if (!hqLeg.reachable() || hqLeg.waypoints().isEmpty()) continue;
                hqCost = hqLeg.cost();
            } else if (endInHq) {
                hqLeg = planHqInteriorLeg(reg, graph, gx, gz, gy, toX, toZ, dockGoalY, m.tempBlockedEdges.keySet(), dynHqBlocks, cfg, null);
                if (!hqLeg.reachable() || hqLeg.waypoints().isEmpty()) continue;
                hqCost = hqLeg.cost();
            }

            double totalCost = hqCost + rr.totalCost();
            if (totalCost < bestTotalCost) {
                bestTotalCost = totalCost;
                bestRoad = rr;
                bestHqLeg = hqLeg;
                bestGate = gate;
            }
        }

        if (bestRoad == null || bestGate == null) {
            CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
            return false;
        }

        m.exitGateDir = bestGate.id();

        if (startInHq && bestHqLeg != null) {
            m.waypoints.addAll(bestHqLeg.waypoints());
            m.roadEdgeKeys.addAll(bestHqLeg.edgeKeys());
        }
        for (double[] pt : bestRoad.waypoints()) {
            if (!m.waypoints.isEmpty()) {
                double[] prev = m.waypoints.get(m.waypoints.size() - 1);
                if (Math.hypot(prev[0] - pt[0], prev[2] - pt[2]) < 1.5) continue;
            }
            m.waypoints.add(pt);
        }
        if (endInHq && bestHqLeg != null) {
            for (double[] pt : bestHqLeg.waypoints()) {
                if (!m.waypoints.isEmpty()) {
                    double[] prev = m.waypoints.get(m.waypoints.size() - 1);
                    if (Math.hypot(prev[0] - pt[0], prev[2] - pt[2]) < 1.5) continue;
                }
                m.waypoints.add(pt);
            }
            m.roadEdgeKeys.addAll(bestHqLeg.edgeKeys());
        } else if (!endInHq) {
            double endY = !bestRoad.waypoints().isEmpty()
                    ? bestRoad.waypoints().get(bestRoad.waypoints().size() - 1)[1]
                    : m.y;
            LogisticsStore.OutpostLogisticsState targetOp = data.getLogisticsStore().getOutpost(m.targetOutpostId);
            if (targetOp != null && targetOp.bayY > 0) {
                endY = targetOp.bayY;
            }
            if (m.waypoints.isEmpty() || Math.hypot(m.waypoints.get(m.waypoints.size() - 1)[0] - toX, m.waypoints.get(m.waypoints.size() - 1)[2] - toZ) > 1.0) {
                m.waypoints.add(new double[]{toX, endY, toZ, 1.0});
            }
        }

        m.roadEdgeKeys.addAll(bestRoad.edgeKeys());
        bindInitialSpline(m, cfg);
        CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
        m.replanCount++;
        return !m.waypoints.isEmpty();
    }

    private static void bindInitialSpline(LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg) {
        if (m.waypoints.isEmpty()) return;
        ConvoySplinePath spline = ConvoySplinePath.fromWaypoints(m.waypoints, cfg);
        CONVOY_SPLINE_CACHE.put(m.convoyId, spline);
        ConvoySplinePath.Projection proj = spline.projectLocal(m.x, m.z, -1.0, m.headingYaw, 0.0, 0.0);
        m.splineS = Math.max(0.0, proj.s());
        if (spline.totalLength() > 1e-4) {
            m.wpIdx = Math.max(0, Math.min(m.waypoints.size() - 1,
                    (int) Math.round((m.splineS / spline.totalLength()) * (m.waypoints.size() - 1))));
        }
    }

    private static boolean shouldConvoyBePhysical(
            ServerLevel ow, LogisticsStore.ConvoyMissionRecord m, List<ServerPlayer> players, LogisticsConfig cfg
    ) {
        // Keep physical if a player is riding Seat 2
        if (!m.vehicleUuid.isBlank()) {
            try {
                Entity veh = ow.getEntity(UUID.fromString(m.vehicleUuid));
                if (veh != null && veh.isAlive()) {
                    for (Entity p : veh.getPassengers()) {
                        if (p instanceof Player) return true;
                    }
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        double radius = m.virtualMode ? cfg.convoyMaterializeRadius() : cfg.convoyDematerializeRadius();
        double rSq = radius * radius;
        boolean playerNear = false;
        for (ServerPlayer sp : players) {
            if (sp.level() != ow) continue;
            double dx = sp.getX() - m.x;
            double dz = sp.getZ() - m.z;
            if (dx * dx + dz * dz <= rSq) {
                playerNear = true;
                break;
            }
        }
        if (!playerNear) return false;
        return ow.areEntitiesLoaded(ChunkPos.asLong(((int) Math.floor(m.x)) >> 4, ((int) Math.floor(m.z)) >> 4));
    }

    public static void materializeConvoy(ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m) {
        String idTag = TAG_CONVOY_ID_PREFIX + m.convoyId;
        Entity veh = null;
        Entity driver = null;
        Entity loader = null;
        List<Entity> duplicates = new ArrayList<>();

        for (Entity cand : ow.getAllEntities()) {
            if (!cand.isAlive() || !cand.getTags().contains(idTag)) continue;
            if (cand.getTags().contains(TAG_CONVOY_UNIT)) {
                if (veh == null && !(cand instanceof VehicleEntity ve && ve.isWreck())) {
                    veh = cand;
                } else {
                    duplicates.add(cand);
                }
            } else if (cand.getTags().contains(TAG_CONVOY_DRIVER)) {
                if (driver == null) driver = cand;
                else duplicates.add(cand);
            } else if (cand.getTags().contains(TAG_CONVOY_LOADER)) {
                if (loader == null) loader = cand;
                else duplicates.add(cand);
            }
        }
        for (Entity dup : duplicates) {
            for (Entity p : new ArrayList<>(dup.getPassengers())) {
                if (!(p instanceof Player)) {
                    p.stopRiding();
                    p.discard();
                }
            }
            dup.discard();
        }

        if (veh == null) {
            BlockPos spPos = BlockPos.containing(m.x, m.y, m.z);
            if (!ow.areEntitiesLoaded(ChunkPos.asLong(spPos.getX() >> 4, spPos.getZ() >> 4))) {
                return;
            }
            double spawnY = resolveVehicleSupportY(ow, m.x, m.z, m.headingYaw, m.y);
            m.y = spawnY;
            EntityType<?> vtype = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:sodayo_pick_up_hmg"));
            if (vtype == EntityType.PIG) {
                vtype = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:truck"));
            }
            veh = vtype.create(ow, null, BlockPos.containing(m.x, spawnY, m.z), MobSpawnType.EVENT, true, false);
            if (veh == null) return;
            veh.moveTo(m.x, spawnY, m.z, (float) m.headingYaw, 0.0f);
            veh.setNoGravity(true);
            markConvoyControlled(veh, true);
            veh.setOnGround(true);
            veh.fallDistance = 0.0f;
            veh.addTag(TAG_CONVOY_UNIT);
            veh.addTag(idTag);
            veh.addTag("starfall_friendly_defender");
            if (veh instanceof VehicleEntity ve) {
                ve.setEntityIndexOverride(CONVOY_SEAT_OVERRIDE);
            }
            if (veh instanceof Mob vm) {
                vm.setPersistenceRequired();
            }
            // Mark active physical identity BEFORE addFreshEntity so onEntityJoinLevel does not self-discard!
            m.vehicleUuid = veh.getUUID().toString();
            m.virtualMode = false;
            VEHICLE_TO_CONVOY.put(veh.getUUID(), m.convoyId);
            if (!ow.addFreshEntity(veh)) {
                m.vehicleUuid = "";
                m.virtualMode = true;
                VEHICLE_TO_CONVOY.remove(veh.getUUID());
                return;
            }
        } else {
            m.vehicleUuid = veh.getUUID().toString();
            m.virtualMode = false;
            VEHICLE_TO_CONVOY.put(veh.getUUID(), m.convoyId);
        }
        if (veh instanceof VehicleEntity ve) {
            ve.setEntityIndexOverride(CONVOY_SEAT_OVERRIDE);
        }
        markConvoyControlled(veh, true);
        ensureCrewMounted(ow, m, veh, driver, loader, m.state != LogisticsStore.ConvoyFsmState.DWELL_TRANSFER);
        PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
    }

    public static void dematerializeConvoy(ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m) {
        dematerializeConvoy(ow, data, m, false);
    }

    public static void dematerializeConvoy(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, boolean forceEvenWithPlayer
    ) {
        if (!m.vehicleUuid.isBlank()) {
            try {
                Entity veh = ow.getEntity(UUID.fromString(m.vehicleUuid));
                if (veh != null && veh.isAlive()) {
                    if (!forceEvenWithPlayer) {
                        for (Entity p : new ArrayList<>(veh.getPassengers())) {
                            if (p instanceof Player) return; // Never despawn under a riding player during routine virtual toggle
                        }
                    }
                    m.x = veh.getX();
                    m.y = veh.getY();
                    m.z = veh.getZ();
                    m.headingYaw = veh.getYRot();
                    for (Entity p : new ArrayList<>(veh.getPassengers())) {
                        p.stopRiding();
                        if (!(p instanceof Player)) {
                            p.discard();
                        }
                    }
                    VEHICLE_TO_CONVOY.remove(veh.getUUID());
                    veh.discard();
                } else if (veh != null) {
                    VEHICLE_TO_CONVOY.remove(veh.getUUID());
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        discardCrewEntity(ow, m.driverUuid);
        discardCrewEntity(ow, m.loaderUuid);
        m.vehicleUuid = "";
        m.driverUuid = "";
        m.loaderUuid = "";
        m.virtualMode = true;
        if (m.state == LogisticsStore.ConvoyFsmState.DWELL_TRANSFER && m.inHandCrate != null) {
            if (!m.returnLeg && FleetPolicyLogic.CRATE_RAW_ORE.equals(m.inHandCrate.crateId())) {
                LogisticsStore.OutpostLogisticsState op = data.getLogisticsStore().getOutpost(m.targetOutpostId);
                if (op != null && op.padOreCrateTiers.size() < StarfallConfig.get().logistics().outpostPadMaxCrates()) {
                    op.padOreCrateTiers.add(0, m.inHandCrate.tier());
                    syncOutpostPadBlocks(ow, data, op);
                } else {
                    m.cargo.add(m.inHandCrate);
                }
            } else {
                m.cargo.add(m.inHandCrate);
            }
            m.inHandCrate = null;
            m.transferPhase = LogisticsStore.TransferPhase.NONE;
        }
    }

    private static void discardCrewEntity(ServerLevel ow, String uuidStr) {
        if (uuidStr == null || uuidStr.isBlank()) return;
        try {
            Entity ent = ow.getEntity(UUID.fromString(uuidStr));
            if (ent != null && ent.isAlive()) {
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(ent.getId(), "", 0));
                ent.stopRiding();
                ent.discard();
            }
        } catch (IllegalArgumentException ignored) {
        }
    }

    private static void ensureCrewMounted(
            ServerLevel ow,
            LogisticsStore.ConvoyMissionRecord m,
            Entity veh,
            Entity existingDriver,
            Entity existingLoader,
            boolean mountLoader
    ) {
        Entity driver = existingDriver != null ? existingDriver : resolveEntity(ow, m.driverUuid);
        if (driver == null || !driver.isAlive()) {
            driver = spawnCrewNpc(ow, m, TAG_CONVOY_DRIVER, veh.getX(), veh.getY(), veh.getZ(), "補給車隊駕駛員");
        }
        if (driver != null) {
            m.driverUuid = driver.getUUID().toString();
            if (driver.getVehicle() != veh) {
                driver.startRiding(veh, true);
            }
        }

        Entity loader = existingLoader != null ? existingLoader : resolveEntity(ow, m.loaderUuid);
        if (loader == null || !loader.isAlive()) {
            loader = spawnCrewNpc(ow, m, TAG_CONVOY_LOADER, veh.getX(), veh.getY(), veh.getZ(), "補給車隊押運員");
        }
        if (loader != null) {
            m.loaderUuid = loader.getUUID().toString();
            if (mountLoader && loader.getVehicle() != veh) {
                loader.startRiding(veh, true);
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
            }
        }
    }

    private static Entity spawnCrewNpc(
            ServerLevel ow, LogisticsStore.ConvoyMissionRecord m, String roleTag, double x, double y, double z, String customName
    ) {
        EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
        if (npcType == EntityType.PIG) {
            npcType = EntityType.VILLAGER;
        }
        Entity npc = npcType.create(ow, null, BlockPos.containing(x, y, z), MobSpawnType.EVENT, true, false);
        if (npc == null) return null;
        npc.moveTo(x, y, z, 0.0f, 0.0f);
        npc.setInvulnerable(true);
        npc.setCustomName(net.minecraft.network.chat.Component.literal(customName));
        npc.addTag(TAG_CONVOY_CREW);
        npc.addTag(roleTag);
        npc.addTag(TAG_CONVOY_ID_PREFIX + m.convoyId);
        npc.addTag("starfall_friendly_defender");
        if (npc instanceof Mob mob) {
            mob.setNoAi(true);
            mob.setPersistenceRequired();
            com.starfall.bastion.companion.NpcCombatNormalizer.applyImmortalService(mob);
        }
        // Assign UUID BEFORE addFreshEntity so onEntityJoinLevel does not self-discard newly spawned crew
        boolean isDriver = TAG_CONVOY_DRIVER.equals(roleTag);
        if (isDriver) {
            m.driverUuid = npc.getUUID().toString();
        } else {
            m.loaderUuid = npc.getUUID().toString();
        }
        if (!ow.addFreshEntity(npc)) {
            if (isDriver) m.driverUuid = "";
            else m.loaderUuid = "";
            return null;
        }
        return npc;
    }

    private static void stepVirtualConvoy(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, int logTier, LogisticsConfig cfg
    ) {
        LogisticsStore store = data.getLogisticsStore();
        if (m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS) {
            if (CONVOY_PLANNED_REV.getOrDefault(m.convoyId, -1) != roadGraphRevision) {
                tryResumeHaltedConvoy(ow, data, m, cfg, true);
            }
            return;
        }
        if (m.state == LogisticsStore.ConvoyFsmState.QUEUED_BAY) {
            String bayKey = m.returnLeg ? "hq_dock" : ("outpost:" + m.targetOutpostId);
            if (store.tryReserveBay(bayKey, m.convoyId)) {
                double[] targetBay = getStationBayCoords(store, m);
                if (Math.hypot(targetBay[0] - m.x, targetBay[2] - m.z) <= 2.5) {
                    m.state = LogisticsStore.ConvoyFsmState.DWELL_TRANSFER;
                    m.transferTicks = 0;
                } else {
                    m.state = m.returnLeg ? LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN : LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
                }
            }
            return;
        }
        if (m.state == LogisticsStore.ConvoyFsmState.DWELL_TRANSFER) {
            m.transferTicks++;
            if (m.transferTicks >= 60) {
                completeStationTransfer(ow, data, m, logTier, cfg);
            }
            return;
        }

        // Virtual transit along shared arc-length ConvoySplinePath (1:1 parity with physical mode)
        if (m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT
                || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_ROAD
                || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN) {
            if (CONVOY_PLANNED_REV.getOrDefault(m.convoyId, -1) != roadGraphRevision) {
                replanActiveMissionIfNeeded(data, m, cfg);
                if (m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS) return;
            }
            String bayKey = m.returnLeg ? "hq_dock" : ("outpost:" + m.targetOutpostId);
            double[] targetBay = getStationBayCoords(store, m);
            String owner = store.getBayOwner(bayKey);
            if (owner != null && !owner.equals(m.convoyId) && Math.hypot(targetBay[0] - m.x, targetBay[2] - m.z) <= 15.0) {
                m.state = LogisticsStore.ConvoyFsmState.QUEUED_BAY;
                m.currentSpeed = 0.0;
                data.setDirty();
                return;
            }
            ConvoySplinePath spline = getOrBuildSpline(m, cfg);
            ConvoyKinematicsLogic.VirtualStepResult res = spline != null
                    ? ConvoyKinematicsLogic.advanceVirtualAlongSpline(m, spline, cfg, 1)
                    : ConvoyKinematicsLogic.advanceVirtualAlongWaypoints(m, cfg, 1);
            if (!m.returnLeg && m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT && !isInsideHqBounds(data.getStructureRegistry(), m.x, m.z)) {
                m.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
            }
            if (res.arrived()) {
                onArrivedAtStation(ow, data, m);
            }
        }
    }

    static void stepPhysicalConvoy(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, int logTier, LogisticsConfig cfg
    ) {
        Entity veh = resolveEntity(ow, m.vehicleUuid);
        if (veh == null || !veh.isAlive()) {
            m.virtualMode = true;
            materializeConvoy(ow, data, m);
            return;
        }
        if (veh instanceof VehicleEntity ve && ve.isWreck()) {
            handleConvoyVehicleDestroyed(ow, data, m);
            return;
        }
        // Defensive crew-mount invariant: ALWAYS keep driver NPC seated in Seat 0 (and loader in Seat 1 outside DWELL_TRANSFER)
        {
            boolean mountLoaderNow = m.state != LogisticsStore.ConvoyFsmState.DWELL_TRANSFER;
            Entity drv = resolveEntity(ow, m.driverUuid);
            Entity ldr = resolveEntity(ow, m.loaderUuid);
            boolean needDriver = drv == null || !drv.isAlive() || drv.getVehicle() != veh;
            boolean needLoader = mountLoaderNow && (ldr == null || !ldr.isAlive() || ldr.getVehicle() != veh);
            if (needDriver || needLoader) {
                ensureCrewMounted(ow, m, veh, drv, ldr, mountLoaderNow);
            }
        }

        if (m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS) {
            m.currentSpeed = 0.0;
            m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
            applyKinematicsToEntity(ow, veh, m, false);
            if (CONVOY_PLANNED_REV.getOrDefault(m.convoyId, -1) != roadGraphRevision) {
                tryResumeHaltedConvoy(ow, data, m, cfg, true);
            }
            return;
        }

        if (m.state == LogisticsStore.ConvoyFsmState.QUEUED_BAY) {
            m.currentSpeed = 0.0;
            double[] targetBay = getStationBayCoords(data.getLogisticsStore(), m);
            m.headingYaw = targetBay[3];
            m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
            applyKinematicsToEntity(ow, veh, m, false);
            String bayKey = m.returnLeg ? "hq_dock" : ("outpost:" + m.targetOutpostId);
            if (data.getLogisticsStore().tryReserveBay(bayKey, m.convoyId)) {
                if (Math.hypot(targetBay[0] - m.x, targetBay[2] - m.z) <= 2.5) {
                    m.state = LogisticsStore.ConvoyFsmState.DWELL_TRANSFER;
                    m.transferTicks = 0;
                    m.transferPhase = LogisticsStore.TransferPhase.DISMOUNTING;
                } else {
                    m.state = m.returnLeg ? LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN : LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
                }
                data.setDirty();
            }
            return;
        }

        if (m.state == LogisticsStore.ConvoyFsmState.DWELL_TRANSFER) {
            stepPhysicalTransferChoreography(ow, data, m, veh, logTier, cfg);
            return;
        }

        if (CONVOY_PLANNED_REV.getOrDefault(m.convoyId, -1) != roadGraphRevision) {
            replanActiveMissionIfNeeded(data, m, cfg);
            if (m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS) return;
        }

        if (m.state == LogisticsStore.ConvoyFsmState.REVERSING) {
            stepReversingManeuver(ow, data, m, veh, cfg);
            return;
        }
        if (m.state == LogisticsStore.ConvoyFsmState.THREE_POINT_TURN) {
            stepThreePointTurnManeuver(ow, data, m, veh, cfg);
            return;
        }

        ConvoySplinePath spline = getOrBuildSpline(m, cfg);
        if (spline == null || spline.isEmpty() || m.waypoints.isEmpty()) {
            onArrivedAtStation(ow, data, m);
            return;
        }

        // Queue cleanly on roadside shoulder before entering occupied bay
        String bayKey = m.returnLeg ? "hq_dock" : ("outpost:" + m.targetOutpostId);
        double[] targetBay = getStationBayCoords(data.getLogisticsStore(), m);
        String bayOwner = data.getLogisticsStore().getBayOwner(bayKey);
        if (bayOwner != null && !bayOwner.equals(m.convoyId)
                && Math.hypot(targetBay[0] - m.x, targetBay[2] - m.z) <= 15.0) {
            m.state = LogisticsStore.ConvoyFsmState.QUEUED_BAY;
            m.currentSpeed = 0.0;
            m.headingYaw = targetBay[3];
            applyKinematicsToEntity(ow, veh, m, false);
            data.setDirty();
            return;
        }

        ConvoySplinePath.Sample curSample = spline.sampleAtS(m.splineS);
        boolean onUnbuiltRoad = isPointOnUnbuiltRoadSegment(data.getStructureRegistry(), m.x, m.z);

        // Check corridor-aware debounced physical wall/pit/entity blockers ahead
        ObstructionResult obsRes = checkPhysicalObstructionAhead(ow, data, m, veh, spline, curSample, cfg);
        if (obsRes == ObstructionResult.BLOCKED) {
            m.currentSpeed = Math.max(0.0, m.currentSpeed - ConvoyKinematicsLogic.BRAKE_PER_TICK);
            if (!onUnbuiltRoad) {
                m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
            }
            applyKinematicsToEntity(ow, veh, m, false);
            return;
        }

        boolean inHqNow = isInsideHqBounds(data.getStructureRegistry(), m.x, m.z);
        double desiredSpeed = inHqNow ? cfg.convoyHqSpeed() : curSample.maxSpeed();
        if (obsRes == ObstructionResult.DEBOUNCING) {
            // Keep steering smoothly through curves while debouncing transient curb/obstacle hits
            desiredSpeed *= 0.5;
        }

        // Unified bidirectional right-hand passing & same-direction car-following across ALL ground kinematic vehicles
        boolean selfNarrow = isPointOnNarrowRoadSpan(data.getStructureRegistry(), m.x, m.z);
        List<ConvoyKinematicsLogic.TrafficAgent> agents = collectGroundTrafficAgents(data);
        double distFromStart = Math.max(0.0, m.splineS);
        double distToEnd = Math.max(0.0, spline.totalLength() - m.splineS);
        ConvoyKinematicsLogic.TrafficAdjustment traffic = ConvoyKinematicsLogic.evaluateTrafficInteraction(
                "convoy:" + m.convoyId, m.x, m.z, m.headingYaw, desiredSpeed,
                curSample.roadTier(), inHqNow, selfNarrow, distFromStart, distToEnd, agents
        );
        desiredSpeed = traffic.maxSpeed();
        double prevLat = CONVOY_LATERAL_OFFSET.getOrDefault(m.convoyId, 0.0);
        double nextLat = ConvoyKinematicsLogic.rampLateralOffset(prevLat, traffic.targetLateralOffsetD(), MAX_LATERAL_STEP_PER_TICK);
        CONVOY_LATERAL_OFFSET.put(m.convoyId, nextLat);

        // Preserve bay-queue spacing and non-oncoming close anti-stacking tie-breaker
        double hRad = Math.toRadians(m.headingYaw);
        double hFx = -Math.sin(hRad);
        double hFz = Math.cos(hRad);
        for (LogisticsStore.ConvoyMissionRecord other : data.getLogisticsStore().allConvoys()) {
            if (other == m || other.virtualMode || other.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) continue;
            double ox = other.x - m.x;
            double oz = other.z - m.z;
            double dist = Math.hypot(ox, oz);
            double ohRad = Math.toRadians(other.headingYaw);
            double sameDir = hFx * (-Math.sin(ohRad)) + hFz * Math.cos(ohRad);
            if (!traffic.passingOncoming() && sameDir >= -0.20 && dist < 3.8 && m.convoyId.compareTo(other.convoyId) > 0) {
                desiredSpeed = 0.0;
                continue;
            }
            if (m.returnLeg && other.returnLeg && other.state == LogisticsStore.ConvoyFsmState.QUEUED_BAY && dist < 7.5) {
                desiredSpeed = 0.0;
            }
        }

        ConvoyKinematicsLogic.RppStepResult rpp = ConvoyKinematicsLogic.stepRppSplineTick(m, spline, desiredSpeed, nextLat, false, cfg);
        if (rpp.distanceMoved() > 0.01) {
            m.turnbackResetDist += rpp.distanceMoved();
            if (m.turnbackResetDist >= 10.0) {
                m.consecutiveTurnbacks = 0;
                m.turnbackResetDist = 0.0;
            }
        }
        if (rpp.needsCuspTurn()) {
            ConvoySplinePath.Sample ahead = spline.sampleAtS(Math.min(spline.totalLength(), m.splineS + 6.0));
            double desiredYaw = Math.toDegrees(Math.atan2(-(ahead.x() - m.x), ahead.z() - m.z));
            double sign = ConvoyKinematicsLogic.wrapDeg(desiredYaw - m.headingYaw) >= 0.0 ? 1.0 : -1.0;
            m.resumeState = m.state;
            m.state = LogisticsStore.ConvoyFsmState.THREE_POINT_TURN;
            m.threePointCount++;
            CONVOY_MANEUVER_CACHE.put(m.convoyId, ConvoyManeuverPlanner.planThreePointKTurn(m.headingYaw, desiredYaw, sign, cfg.convoyReverseSpeed()));
            applyKinematicsToEntity(ow, veh, m, false);
            return;
        }

        double supportY = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
        if (onUnbuiltRoad) {
            // Smoothly follow spline design Y over unbuilt Day 1 streaming road segments (never sink into raw terrain!)
            double designY = spline.sampleAtS(m.splineS).y();
            m.y = m.y + 0.35 * (designY - m.y);
        } else {
            m.y = supportY;
        }
        applyKinematicsToEntity(ow, veh, m, false);

        if (rpp.arrived()) {
            onArrivedAtStation(ow, data, m);
        } else if (!m.returnLeg && m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT
                && !isInsideHqBounds(data.getStructureRegistry(), m.x, m.z)) {
            m.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
            m.distSinceJunction = 0.0;
        }
    }

    public static boolean isPointOnUnbuiltRoad(StructureRegistry reg, double x, double z) {
        return isPointOnUnbuiltRoadSegment(reg, x, z);
    }

    /**
     * Resolves a safe exterior staging coordinate along the HQ internal road network near a facility slot
     * (never inside an HQ_SLOT / HQ_BASTION solid building footprint).
     */
    public static double[] resolveSafeHqRoadStaging(
            CampaignSavedData data,
            StructureRegistry.StructureEntry slotOrNull,
            double fallbackX,
            double fallbackY,
            double fallbackZ
    ) {
        return resolveSafeHqRoadStaging(data, slotOrNull, fallbackX, fallbackY, fallbackZ, true);
    }

    public static double[] resolveSafeHqRoadStaging(
            CampaignSavedData data,
            StructureRegistry.StructureEntry slotOrNull,
            double fallbackX,
            double fallbackY,
            double fallbackZ,
            boolean allowSyncGraphBuild
    ) {
        StructureRegistry reg = data != null ? data.getStructureRegistry() : null;
        double cx = slotOrNull != null ? (slotOrNull.minX() + slotOrNull.maxX()) * 0.5 + 0.5 : fallbackX;
        double cz = slotOrNull != null ? (slotOrNull.minZ() + slotOrNull.maxZ()) * 0.5 + 0.5 : fallbackZ;
        double cy = slotOrNull != null ? (slotOrNull.originY() + 1.0) : fallbackY;
        if (data != null && reg != null) {
            ConvoyRoadGraph graph = allowSyncGraphBuild ? getRoadGraph(data) : getAvailableOrScheduleAsyncRoadGraph(data);
            if (graph != null) {
                String nodeId = graph.findNearestHqNode(cx, cz, 56.0);
                if (nodeId != null) {
                    ConvoyRoadGraph.RoadNode rn = graph.nodes().get(nodeId);
                    if (rn != null) {
                        return new double[]{rn.x(), rn.y(), rn.z()};
                    }
                }
            }
            if (slotOrNull != null) {
                var safe = com.starfall.bastion.companion.CompanionTacticsLogic.computeMerchantSafeAnchor(
                        slotOrNull, graph != null ? graph.collectHqRoadCells2m() : Set.of(), (int) Math.floor(cy), reg, 0
                );
                return new double[]{safe.x() + 0.5, safe.y(), safe.z() + 0.5};
            }
        }
        return new double[]{cx, cy, cz};
    }

    /**
     * Plans a road-aligned tactical ground route for Phase 6 squads and vehicles:
     * - HQ internal road graph -> optimal 4-gate tunnel -> exterior gate-clear point (10m outside)
     * - Connected ROAD_SEGMENT / MINE_SPUR_ROAD network via Dijkstra
     * - Densified ~10-12m waypoints + safe final approach skirting solid building/outpost keepouts
     */
    public static List<double[]> planGroundTacticalRoute(
            CampaignSavedData data,
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ
    ) {
        return planGroundTacticalRoute(data, fromX, fromY, fromZ, toX, toY, toZ, true);
    }

    public static List<double[]> planGroundTacticalRoute(
            CampaignSavedData data,
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ,
            boolean allowSyncGraphBuild
    ) {
        if (data == null) {
            return List.of(new double[]{toX, toY, toZ});
        }
        ConvoyRoadGraph graph = allowSyncGraphBuild ? getRoadGraph(data) : getAvailableOrScheduleAsyncRoadGraph(data);
        if (graph == null) {
            return List.of();
        }
        return planGroundTacticalRouteOnSnapshot(
                data.getStructureRegistry(), graph, StarfallConfig.get().logistics(),
                fromX, fromY, fromZ, toX, toY, toZ
        );
    }

    /**
     * Stateless snapshot-safe ground tactical router (safe to call from background worker threads).
     */
    public static List<double[]> planGroundTacticalRouteOnSnapshot(
            StructureRegistry reg,
            ConvoyRoadGraph graph,
            LogisticsConfig cfg,
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ
    ) {
        List<double[]> out = new ArrayList<>();
        if (reg == null || graph == null) {
            return List.of();
        }
        StructureRegistry.HqCompoundState hqs = reg.getHqState();

        boolean startInHq = isInsideHqBounds(reg, fromX, fromZ);
        boolean endInHq = isInsideHqBounds(reg, toX, toZ);
        if (startInHq && endInHq && Math.hypot(toX - fromX, toZ - fromZ) <= 22.0) {
            return List.of(new double[]{toX, toY, toZ});
        }
        List<double[]> raw = new ArrayList<>();

        if (startInHq && endInHq) {
            HqLegPlan leg = planHqInteriorLeg(reg, graph, fromX, fromZ, fromY, toX, toZ, toY, Set.of(), Set.of(), cfg, null);
            if (leg.reachable() && !leg.waypoints().isEmpty()) {
                for (double[] p : leg.waypoints()) raw.add(new double[]{p[0], p[1], p[2]});
            }
        } else if (!startInHq && !endInHq) {
            ConvoyRoadGraph.RouteResult rr = graph.findRoute(fromX, fromZ, toX, toZ, Set.of(), cfg, 110.0, null);
            if (rr.reachable() && !rr.waypoints().isEmpty()) {
                for (double[] p : rr.waypoints()) raw.add(new double[]{p[0], p[1], p[2]});
            }
        } else {
            List<StructureRegistry.StructureEntry> gates = new ArrayList<>(reg.listByKind(StructureRegistry.StructureKind.HQ_GATE));
            final double fx = fromX, fz = fromZ, tx = toX, tz = toZ;
            gates.sort(java.util.Comparator.comparingDouble(g -> {
                double gx = (g.minX() + g.maxX()) * 0.5 + 0.5;
                double gz = (g.minZ() + g.maxZ()) * 0.5 + 0.5;
                return Math.hypot(fx - gx, fz - gz) + Math.hypot(tx - gx, tz - gz);
            }));
            double bestTotal = Double.MAX_VALUE;
            List<double[]> bestRaw = null;
            int tested = 0;
            for (StructureRegistry.StructureEntry gate : gates) {
                if (tested >= 2 && bestRaw != null) break;
                double gx = (gate.minX() + gate.maxX()) * 0.5 + 0.5;
                double gz = (gate.minZ() + gate.maxZ()) * 0.5 + 0.5;
                double gy = gate.originY() + 1.0;
                if (graph.findNearestNode(gx, gz, 40.0) == null) continue;
                tested++;
                double ox = gx - (hqs != null ? hqs.hqX() : gx);
                double oz = gz - (hqs != null ? hqs.hqZ() : gz);
                double oLen = Math.hypot(ox, oz);
                double outX = gx + (oLen > 1e-4 ? (ox / oLen) * 10.0 : 0.0);
                double outZ = gz + (oLen > 1e-4 ? (oz / oLen) * 10.0 : 10.0);

                ConvoyRoadGraph.RouteResult extRr;
                HqLegPlan hqLeg;
                if (startInHq) {
                    hqLeg = planHqInteriorLeg(reg, graph, fromX, fromZ, fromY, gx, gz, gy, Set.of(), Set.of(), cfg, null);
                    extRr = graph.findRoute(outX, outZ, toX, toZ, Set.of(), cfg, 110.0, null);
                } else {
                    extRr = graph.findRoute(fromX, fromZ, outX, outZ, Set.of(), cfg, 110.0, null);
                    hqLeg = planHqInteriorLeg(reg, graph, gx, gz, gy, toX, toZ, toY, Set.of(), Set.of(), cfg, null);
                }
                if (!hqLeg.reachable() || hqLeg.waypoints().isEmpty()) continue;
                double extDist = Math.hypot((startInHq ? toX : fromX) - outX, (startInHq ? toZ : fromZ) - outZ);
                if (!extRr.reachable() && extDist > 35.0) continue;
                double extCost = extRr.reachable() ? extRr.totalCost() : extDist * 2.4;
                double total = hqLeg.cost() + extCost;
                if (total < bestTotal) {
                    bestTotal = total;
                    List<double[]> merged = new ArrayList<>();
                    if (startInHq) {
                        for (double[] p : hqLeg.waypoints()) merged.add(new double[]{p[0], p[1], p[2]});
                        merged.add(new double[]{gx, gy, gz});
                        merged.add(new double[]{outX, gy, outZ});
                        if (extRr.reachable()) {
                            for (double[] p : extRr.waypoints()) merged.add(new double[]{p[0], p[1], p[2]});
                        }
                    } else {
                        if (extRr.reachable()) {
                            for (double[] p : extRr.waypoints()) merged.add(new double[]{p[0], p[1], p[2]});
                        }
                        merged.add(new double[]{outX, gy, outZ});
                        merged.add(new double[]{gx, gy, gz});
                        for (double[] p : hqLeg.waypoints()) merged.add(new double[]{p[0], p[1], p[2]});
                    }
                    bestRaw = merged;
                }
            }
            if (bestRaw != null) raw.addAll(bestRaw);
        }

        // Return empty when no road-graph route exists so callers hold instead of wall-clipping
        if (raw.isEmpty()) {
            return List.of();
        }
        double[] last = raw.get(raw.size() - 1);
        if (Math.hypot(last[0] - toX, last[2] - toZ) > 2.5) {
            raw.add(new double[]{toX, toY, toZ});
        }

        // Densify segments to ~11m max step and skirt solid outpost/HQ building keepouts
        List<int[]> keepouts = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                keepouts.add(OutpostLogisticsLogic.innerFortressKeepoutBox(e));
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    || e.kind() == StructureRegistry.StructureKind.HQ_BASTION) {
                keepouts.add(new int[]{e.minX() - 1, e.minZ() - 1, e.maxX() + 1, e.maxZ() + 1});
            }
        }

        double[] cursor = new double[]{fromX, fromY, fromZ};
        for (int i = 0; i < raw.size(); i++) {
            double[] cur = raw.get(i);
            double dist = Math.hypot(cur[0] - cursor[0], cur[2] - cursor[2]);
            if (dist < 1.5) continue;
            if (!appendKeepoutSafeSegment(out, cursor, cur, keepouts, 11.0, 0)) {
                return List.of();
            }
            cursor = cur;
        }
        if (out.isEmpty()) {
            return Math.hypot(toX - fromX, toZ - fromZ) <= 1.5 ? List.of(new double[]{toX, toY, toZ}) : List.of();
        }
        com.starfall.bastion.warfront.WarfrontDirectorLogic.trimLeadingBackwardWaypoint(out, fromX, fromZ);
        return out;
    }

    private static boolean pointInsideAnyKeepout(double x, double z, List<int[]> keepouts) {
        if (keepouts == null) return false;
        for (int[] k : keepouts) {
            if (k.length >= 4 && x >= k[0] && x <= k[2] && z >= k[1] && z <= k[3]) return true;
        }
        return false;
    }

    private static boolean segmentHitsAnyOtherKeepout(double ax, double az, double bx, double bz, List<int[]> keepouts) {
        if (keepouts == null || keepouts.isEmpty()) return false;
        for (int[] box : keepouts) {
            if (box.length < 4) continue;
            boolean startInside = ax >= box[0] && ax <= box[2] && az >= box[1] && az <= box[3];
            boolean endInside = bx >= box[0] && bx <= box[2] && bz >= box[1] && bz <= box[3];
            if (startInside || endInside) continue;
            if (ConvoyRoadGraph.segmentHitsAnyKeepout(ax, az, bx, bz, List.of(box))) return true;
        }
        return false;
    }

    private static boolean appendKeepoutSafeSegment(
            List<double[]> out, double[] prev, double[] cur, List<int[]> keepouts, double maxStep, int depth
    ) {
        if (keepouts != null && !keepouts.isEmpty()) {
            int[] blockingBox = null;
            for (int[] box : keepouts) {
                if (box.length < 4) continue;
                boolean startInside = prev[0] >= box[0] && prev[0] <= box[2] && prev[2] >= box[1] && prev[2] <= box[3];
                boolean endInside = cur[0] >= box[0] && cur[0] <= box[2] && cur[2] >= box[1] && cur[2] <= box[3];
                if (startInside || endInside) continue;
                if (ConvoyRoadGraph.segmentHitsAnyKeepout(prev[0], prev[2], cur[0], cur[2], List.of(box))) {
                    blockingBox = box;
                    break;
                }
            }
            if (blockingBox != null) {
                if (depth >= 2) {
                    return false;
                }
                int[] box = blockingBox;
                double pad = 3.0;
                double[][] corners = new double[][]{
                        {box[0] - pad, 0.5 * (prev[1] + cur[1]), box[1] - pad},
                        {box[2] + pad, 0.5 * (prev[1] + cur[1]), box[1] - pad},
                        {box[0] - pad, 0.5 * (prev[1] + cur[1]), box[3] + pad},
                        {box[2] + pad, 0.5 * (prev[1] + cur[1]), box[3] + pad}
                };
                double[] bestCorner = null;
                double bestLen = Double.MAX_VALUE;
                for (double[] c : corners) {
                    if (pointInsideAnyKeepout(c[0], c[2], keepouts)) continue;
                    if (segmentHitsAnyOtherKeepout(prev[0], prev[2], c[0], c[2], keepouts)) continue;
                    if (segmentHitsAnyOtherKeepout(c[0], c[2], cur[0], cur[2], keepouts)) continue;
                    double l = Math.hypot(c[0] - prev[0], c[2] - prev[2]) + Math.hypot(cur[0] - c[0], cur[2] - c[2]);
                    if (l < bestLen) {
                        bestLen = l;
                        bestCorner = c;
                    }
                }
                if (bestCorner != null) {
                    return appendKeepoutSafeSegment(out, prev, bestCorner, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafeSegment(out, bestCorner, cur, keepouts, maxStep, depth + 1);
                }
                // Opposite-side crossing: route via the shorter all-keepout-clear 2-corner perimeter chain
                double[][] chainA = new double[][]{corners[0], corners[1]};
                double[][] chainB = new double[][]{corners[2], corners[3]};
                double[][] chainC = new double[][]{corners[0], corners[2]};
                double[][] chainD = new double[][]{corners[1], corners[3]};
                double[][][] chains = new double[][][]{chainA, chainB, chainC, chainD};
                double[] bestC1 = null;
                double[] bestC2 = null;
                double bestChain = Double.MAX_VALUE;
                for (double[][] ch : chains) {
                    double[] a = ch[0], b = ch[1];
                    for (int flip = 0; flip < 2; flip++) {
                        double[] p1 = flip == 0 ? a : b;
                        double[] p2 = flip == 0 ? b : a;
                        if (pointInsideAnyKeepout(p1[0], p1[2], keepouts) || pointInsideAnyKeepout(p2[0], p2[2], keepouts)) continue;
                        if (segmentHitsAnyOtherKeepout(prev[0], prev[2], p1[0], p1[2], keepouts)) continue;
                        if (segmentHitsAnyOtherKeepout(p1[0], p1[2], p2[0], p2[2], keepouts)) continue;
                        if (segmentHitsAnyOtherKeepout(p2[0], p2[2], cur[0], cur[2], keepouts)) continue;
                        double l = Math.hypot(p1[0] - prev[0], p1[2] - prev[2])
                                + Math.hypot(p2[0] - p1[0], p2[2] - p1[2])
                                + Math.hypot(cur[0] - p2[0], cur[2] - p2[2]);
                        if (l < bestChain) {
                            bestChain = l;
                            bestC1 = p1;
                            bestC2 = p2;
                        }
                    }
                }
                if (bestC1 != null) {
                    return appendKeepoutSafeSegment(out, prev, bestC1, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafeSegment(out, bestC1, bestC2, keepouts, maxStep, depth + 1)
                            && appendKeepoutSafeSegment(out, bestC2, cur, keepouts, maxStep, depth + 1);
                }
                return false;
            }
        }
        appendDensifiedSegment(out, prev, cur, maxStep);
        return true;
    }

    private static void appendDensifiedSegment(List<double[]> out, double[] from, double[] to, double maxStep) {
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        double dist = Math.hypot(dx, dz);
        int steps = Math.max(1, (int) Math.ceil(dist / maxStep));
        for (int s = 1; s <= steps; s++) {
            double t = (double) s / (double) steps;
            out.add(new double[]{from[0] + dx * t, from[1] + dy * t, from[2] + dz * t});
        }
    }

    private static boolean isPointOnUnbuiltRoadSegment(StructureRegistry reg, double x, double z) {
        if (reg == null) return false;
        int ix = net.minecraft.util.Mth.floor(x);
        int iz = net.minecraft.util.Mth.floor(z);
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() != StructureRegistry.StructureKind.ROAD_SEGMENT) continue;
            if (e.buildState() == StructureRegistry.BuildState.COMPLETED && e.materialized()) continue;
            if (ix < e.minX() - 2 || ix > e.maxX() + 2 || iz < e.minZ() - 2 || iz > e.maxZ() + 2) continue;
            List<int[]> pts = e.roadCenterline();
            if (pts == null || pts.isEmpty()) return true;
            double halfW = Math.max(2.5, e.roadWidth() * 0.5 + 2.0);
            double maxD2 = halfW * halfW;
            for (int i = 0; i < pts.size(); i++) {
                int[] a = pts.get(i);
                if (a.length < 3) continue;
                if (i + 1 < pts.size()) {
                    int[] b = pts.get(i + 1);
                    if (b.length >= 3) {
                        double dx = b[0] - a[0];
                        double dz = b[2] - a[2];
                        double len2 = dx * dx + dz * dz;
                        double t = len2 < 1e-4 ? 0.0 : Math.max(0.0, Math.min(1.0, ((x - a[0]) * dx + (z - a[2]) * dz) / len2));
                        double px = a[0] + dx * t;
                        double pz = a[2] + dz * t;
                        if ((x - px) * (x - px) + (z - pz) * (z - pz) <= maxD2) return true;
                        continue;
                    }
                }
                if ((x - a[0]) * (x - a[0]) + (z - a[2]) * (z - a[2]) <= maxD2) return true;
            }
        }
        return false;
    }

    public static boolean isPointOnNarrowRoadSpan(StructureRegistry reg, double x, double z) {
        if (reg == null) return false;
        int ix = net.minecraft.util.Mth.floor(x);
        int iz = net.minecraft.util.Mth.floor(z);
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() != StructureRegistry.StructureKind.ROAD_SEGMENT
                    && e.kind() != StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                continue;
            }
            int w = e.roadWidth();
            boolean isNarrow = (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) || (w > 0 && w <= 5);
            if (!isNarrow) continue;
            if (ix < e.minX() - 3 || ix > e.maxX() + 3 || iz < e.minZ() - 3 || iz > e.maxZ() + 3) continue;
            List<int[]> pts = e.roadCenterline();
            if (pts == null || pts.isEmpty()) return true;
            double halfW = Math.max(2.5, (w > 0 ? w : 5) * 0.5 + 1.5);
            double maxD2 = halfW * halfW;
            for (int i = 0; i < pts.size(); i++) {
                int[] a = pts.get(i);
                if (a.length < 3) continue;
                if (i + 1 < pts.size()) {
                    int[] b = pts.get(i + 1);
                    if (b.length >= 3) {
                        double dx = b[0] - a[0];
                        double dz = b[2] - a[2];
                        double len2 = dx * dx + dz * dz;
                        double t = len2 < 1e-4 ? 0.0 : Math.max(0.0, Math.min(1.0, ((x - a[0]) * dx + (z - a[2]) * dz) / len2));
                        double px = a[0] + dx * t;
                        double pz = a[2] + dz * t;
                        if ((x - px) * (x - px) + (z - pz) * (z - pz) <= maxD2) return true;
                        continue;
                    }
                }
                if ((x - a[0]) * (x - a[0]) + (z - a[2]) * (z - a[2]) <= maxD2) return true;
            }
        }
        return false;
    }

    public static List<ConvoyKinematicsLogic.TrafficAgent> collectGroundTrafficAgents(CampaignSavedData data) {
        if (data == null) return List.of();
        StructureRegistry reg = data.getStructureRegistry();
        List<ConvoyKinematicsLogic.TrafficAgent> out = new ArrayList<>();
        for (LogisticsStore.ConvoyMissionRecord c : data.getLogisticsStore().allConvoys()) {
            if (c.virtualMode || c.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) continue;
            out.add(new ConvoyKinematicsLogic.TrafficAgent(
                    "convoy:" + c.convoyId, c.x, c.z, c.headingYaw, Math.abs(c.currentSpeed),
                    isPointOnNarrowRoadSpan(reg, c.x, c.z)
            ));
        }
        for (var u : data.getWarfrontStore().allUnits()) {
            if (!u.alive || !u.isVehicle || u.isAirborne || u.isNaval || u.virtualized) continue;
            double spd = com.starfall.bastion.warfront.WarfrontSquadAiService.getGroundVehicleSpeed(u.id);
            out.add(new ConvoyKinematicsLogic.TrafficAgent(
                    "wf:" + u.id, u.x, u.z, u.headingYaw, Math.abs(spd),
                    isPointOnNarrowRoadSpan(reg, u.x, u.z)
            ));
        }
        return out;
    }

    private static ObstructionResult checkPhysicalObstructionAhead(
            ServerLevel ow,
            CampaignSavedData data,
            LogisticsStore.ConvoyMissionRecord m,
            Entity veh,
            ConvoySplinePath spline,
            ConvoySplinePath.Sample curSample,
            LogisticsConfig cfg
    ) {
        double rad = Math.toRadians(m.headingYaw);
        double fwdX = -Math.sin(rad);
        double fwdZ = Math.cos(rad);
        double rightX = -fwdZ;
        double rightZ = fwdX;
        double ax = m.x + fwdX * 3.2;
        double az = m.z + fwdZ * 3.2;

        // 1. Check unattended player vehicle blocker on road (ignore kinematic convoy/warfront vehicles!)
        AABB box = new AABB(ax - 1.6, m.y - 1.0, az - 1.6, ax + 1.6, m.y + 2.5, az + 1.6);
        for (Entity other : ow.getEntities(veh, box)) {
            if (other == veh || veh.hasPassenger(other) || other.getVehicle() == veh || isConvoyCrew(other) || other instanceof ItemEntity) continue;
            if (other instanceof ConvoyVehicleAccess acc
                    && (acc.starfall$isConvoyControlled() || acc.starfall$isWarfrontControlled())) {
                continue;
            }
            if (PlayerFleetService.isPlayerFleetVehicleCandidate(other)) {
                m.blockedTicks++;
                veh.setDeltaMovement(0.0, 0.0, 0.0);
                if (m.blockedTicks >= 100 && other.getPassengers().isEmpty()) {
                    var rec = data.getLogisticsStore().getFleetVehicle(other.getUUID());
                    PlayerFleetService.autoTowRoadBlocker(ow, data, other, rec, "阻塞補給車隊通行");
                    m.blockedTicks = 0;
                }
                return ObstructionResult.BLOCKED;
            }
            if (other instanceof Player) {
                veh.setDeltaMovement(0.0, 0.0, 0.0);
                return ObstructionResult.BLOCKED;
            }
        }

        // 2. Corridor-aware, heading-aligned, debounced 3-ray solid wall / deep pit guard
        boolean inHq = isInsideHqBounds(data.getStructureRegistry(), ax, az);
        double probeDist = 2.6;
        double[] offsets = {-0.85, 0.0, 0.85};
        double hitX = Double.NaN;
        double hitZ = Double.NaN;
        boolean hitDeepPit = false;

        for (double lat : offsets) {
            double px = m.x + fwdX * probeDist + rightX * lat;
            double pz = m.z + fwdZ * probeDist + rightZ * lat;
            // Exempt unbuilt Day 1 streaming road segments (do not blacklist design roads!)
            if (isPointOnUnbuiltRoadSegment(data.getStructureRegistry(), px, pz)) {
                continue;
            }
            // Ignore roadside railings/lamps strictly outside the legal Frenet corridor
            if (spline != null && !spline.isEmpty()) {
                ConvoySplinePath.Projection pProj = spline.projectLocal(px, pz, m.splineS, m.headingYaw, 2.0, 6.0);
                if (Math.abs(pProj.d()) > pProj.sample().corridorHalfWidth() + 0.35) {
                    continue;
                }
            }
            int bx = net.minecraft.util.Mth.floor(px);
            int bz = net.minecraft.util.Mth.floor(pz);
            if (!ow.areEntitiesLoaded(ChunkPos.asLong(bx >> 4, bz >> 4))) continue;

            double surfY = scanColumnSupportY(ow, bx, bz, m.y);
            boolean deepPit = surfY < m.y - 2.2;
            boolean tooHighStep = surfY > m.y + 1.15;
            boolean wallBlock = false;
            if (!deepPit && !tooHighStep) {
                int headBase = net.minecraft.util.Mth.floor(Math.max(m.y, surfY) + 0.5);
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos hp = new BlockPos(bx, headBase + dy, bz);
                    BlockState bs = ow.getBlockState(hp);
                    if (!bs.isAir() && !bs.canBeReplaced() && !bs.liquid() && !isFriendlyForceField(bs, hp)) {
                        var shape = bs.getCollisionShape(ow, hp);
                        if (!shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) > 0.65) {
                            wallBlock = true;
                            break;
                        }
                    }
                }
            }
            if (deepPit || tooHighStep || wallBlock) {
                hitX = px;
                hitZ = pz;
                hitDeepPit = deepPit;
                break;
            }
        }

        if (!Double.isNaN(hitX)) {
            m.blockedTicks++;
            if (m.blockedTicks < OBSTRUCTION_DEBOUNCE_TICKS) {
                // Debounce >= 8 ticks while allowing caller to keep steering smoothly at tapered speed
                return ObstructionResult.DEBOUNCING;
            }
            m.blockedTicks = 0;
            if (inHq) {
                long cell = HqAStarPlanner.packGridCell(hitX, hitZ);
                CONVOY_HQ_DYNAMIC_BLOCKS
                        .computeIfAbsent(m.convoyId, k -> new ConcurrentHashMap<>())
                        .put(cell, System.currentTimeMillis() + 30_000L); // 30s TTL dynamic obstacle memory
                CONVOY_LAST_OBSTACLE_XZ.put(m.convoyId, new double[]{hitX, hitZ});
                ConvoyRoadGraph.RoadEdge hqEdge = getRoadGraph(data).findClosestHqEdge(hitX, hitZ, 6.0);
                if (hqEdge != null && ConvoyRoadGraph.isHqInternalEdgeKey(hqEdge.edgeKey())) {
                    m.tempBlockedEdges.put(hqEdge.edgeKey(), ow.getGameTime());
                }
                if (spline != null && m.splineS > 2.5 && m.consecutiveTurnbacks < 2) {
                    m.consecutiveTurnbacks++;
                    m.turnbackResetDist = 0.0;
                    m.resumeState = m.state;
                    m.state = LogisticsStore.ConvoyFsmState.REVERSING;
                    m.reverseCount++;
                    m.currentSpeed = 0.0;
                    m.gearShiftTicks = ConvoyManeuverPlanner.CUSP_PAUSE_TICKS;
                    CONVOY_MANEUVER_CACHE.put(m.convoyId,
                            ConvoyManeuverPlanner.planHistoricalReverse(spline, m.splineS, 4.5, cfg.convoyReverseSpeed()));
                    data.setDirty();
                } else {
                    replanActiveMission(data, m, cfg);
                }
                return ObstructionResult.BLOCKED;
            }
            ConvoyRoadGraph.RoadEdge curEdge = getRoadGraph(data).findClosestEdge(hitX, hitZ, 12.0);
            if (curEdge != null) {
                m.tempBlockedEdges.put(curEdge.edgeKey(), ow.getGameTime());
            }
            // Check whether ANY alternate detour route exists BEFORE reversing down a dead-end road!
            if (m.consecutiveTurnbacks >= 2 || !hasAlternateDetourRoute(data, m, cfg)) {
                m.currentSpeed = 0.0;
                m.state = LogisticsStore.ConvoyFsmState.HALTED_SOS;
                m.blockedReason = hitDeepPit
                        ? "前方道路斷裂損毀（無替代繞道，等待工兵搶修）"
                        : "前方道路受阻且無替代繞道，等待工兵搶修";
                LOGGER.warn("[StarfallConvoy] {} halted in place (no detour, turnbacks={}): {}",
                        m.convoyId, m.consecutiveTurnbacks, m.blockedReason);
                data.setDirty();
                return ObstructionResult.BLOCKED;
            }
            m.consecutiveTurnbacks++;
            m.turnbackResetDist = 0.0;
            CONVOY_LAST_OBSTACLE_XZ.put(m.convoyId, new double[]{hitX, hitZ});
            triggerTurnbackOrDetour(ow, data, m, cfg, hitDeepPit ? "前方道路斷裂損毀" : "前方道路出現牆體／障礙物");
            return ObstructionResult.BLOCKED;
        }

        m.blockedTicks = 0;
        return ObstructionResult.CLEAR;
    }

    private static boolean hasAlternateDetourRoute(
            CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg
    ) {
        ConvoyRoadGraph graph = getRoadGraph(data);
        StructureRegistry reg = data.getStructureRegistry();
        if (m.returnLeg) {
            List<StructureRegistry.StructureEntry> gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE);
            for (StructureRegistry.StructureEntry gate : gates) {
                double gx = (gate.minX() + gate.maxX()) * 0.5 + 0.5;
                double gz = (gate.minZ() + gate.maxZ()) * 0.5 + 0.5;
                if (graph.findNearestNode(gx, gz, 36.0) == null) continue;
                var rr = graph.findRoute(m.x, m.z, gx, gz, m.tempBlockedEdges.keySet(), cfg, 96.0, null);
                if (rr.reachable()) return true;
            }
            var hq = data.getLogisticsStore().getHq();
            return graph.findRoute(m.x, m.z, hq.dockBayX, hq.dockBayZ, m.tempBlockedEdges.keySet(), cfg).reachable();
        }
        if (m.targetOutpostId != null && !m.targetOutpostId.isBlank()) {
            var rr = graph.findRouteToOutpost(m.x, m.z, m.targetOutpostId, m.tempBlockedEdges.keySet(), cfg, 96.0, null);
            if (rr.reachable()) return true;
            var op = data.getLogisticsStore().getOutpost(m.targetOutpostId);
            if (op != null) {
                return graph.findRoute(m.x, m.z, op.bayX, op.bayZ, m.tempBlockedEdges.keySet(), cfg).reachable();
            }
        }
        return false;
    }

    private static boolean isFriendlyForceField(BlockState bs, BlockPos pos) {
        return com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(bs)
                && !com.starfall.bastion.defense.MffsAllyFilter.isEnemyCitadelField(pos);
    }

    public static boolean isConvoyClearThroughPos(ServerLevel ow, CampaignSavedData data, double x, double y, double z, double headingYaw) {
        return hasHullClearanceForManeuver(ow, data, x, y, z, headingYaw);
    }

    private static boolean hasHullClearanceForManeuver(ServerLevel ow, CampaignSavedData data, double x, double y, double z, double headingYaw) {
        if (isPointOnUnbuiltRoadSegment(data.getStructureRegistry(), x, z)) return true;
        double rad = Math.toRadians(headingYaw);
        double fx = -Math.sin(rad);
        double fz = Math.cos(rad);
        double rx = -fz;
        double rz = fx;
        double[][] pts = {
                {x + fx * 1.6, z + fz * 1.6},
                {x - fx * 1.6, z - fz * 1.6},
                {x + rx * 0.9, z + rz * 0.9},
                {x - rx * 0.9, z - rz * 0.9}
        };
        for (double[] p : pts) {
            int bx = net.minecraft.util.Mth.floor(p[0]);
            int bz = net.minecraft.util.Mth.floor(p[1]);
            if (!ow.areEntitiesLoaded(ChunkPos.asLong(bx >> 4, bz >> 4))) continue;
            double sy = scanColumnSupportY(ow, bx, bz, y);
            if (sy < y - 2.4 || sy > y + 1.25) return false;
            int headBase = net.minecraft.util.Mth.floor(Math.max(y, sy) + 0.5);
            BlockPos hp = new BlockPos(bx, headBase, bz);
            BlockState bs = ow.getBlockState(hp);
            if (!bs.isAir() && !bs.canBeReplaced() && !bs.liquid() && !isFriendlyForceField(bs, hp)) {
                var shape = bs.getCollisionShape(ow, hp);
                if (!shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) > 0.70) {
                    return false;
                }
            }
        }
        return true;
    }

    public static void triggerTurnbackOrDetour(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg, String reason
    ) {
        ConvoyKinematicsLogic.TurnbackAction act = ConvoyKinematicsLogic.chooseTurnbackAction(m.distSinceJunction, cfg);
        m.resumeState = m.state;
        m.blockedReason = reason;
        m.currentSpeed = 0.0;
        m.gearShiftTicks = ConvoyManeuverPlanner.CUSP_PAUSE_TICKS;
        ConvoySplinePath spline = getOrBuildSpline(m, cfg);
        if (act == ConvoyKinematicsLogic.TurnbackAction.REVERSING) {
            m.state = LogisticsStore.ConvoyFsmState.REVERSING;
            m.reverseCount++;
            m.turnLegDist = 0.0;
            CONVOY_MANEUVER_CACHE.put(m.convoyId,
                    ConvoyManeuverPlanner.planHistoricalReverse(spline, m.splineS, 6.5, cfg.convoyReverseSpeed()));
        } else {
            m.state = LogisticsStore.ConvoyFsmState.THREE_POINT_TURN;
            m.threePointCount++;
            m.turnPhase = 0;
            m.turnStartYaw = m.headingYaw;
            m.turnAccumDeg = 0.0;
            m.turnLegDist = 0.0;
            double desiredYaw = ConvoyKinematicsLogic.wrapDeg(m.headingYaw + 180.0);
            CONVOY_MANEUVER_CACHE.put(m.convoyId,
                    ConvoyManeuverPlanner.planThreePointKTurn(m.headingYaw, desiredYaw, 1.0, cfg.convoyReverseSpeed()));
        }
        data.setDirty();
    }

    private static void stepReversingManeuver(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, Entity veh, LogisticsConfig cfg
    ) {
        ConvoyManeuverPlanner.ManeuverPlan plan = CONVOY_MANEUVER_CACHE.get(m.convoyId);
        if (plan == null || !plan.active) {
            ConvoySplinePath spline = getOrBuildSpline(m, cfg);
            plan = ConvoyManeuverPlanner.planHistoricalReverse(spline, m.splineS, 6.5, cfg.convoyReverseSpeed());
            CONVOY_MANEUVER_CACHE.put(m.convoyId, plan);
        }
        double prevX = m.x, prevZ = m.z, prevYaw = m.headingYaw;
        boolean done = plan.stepTick(m);
        if (!hasHullClearanceForManeuver(ow, data, m.x, m.y, m.z, m.headingYaw)) {
            // Stop cleanly on blocked reverse and replan / SOS rather than clipping into wall
            m.x = prevX;
            m.z = prevZ;
            m.headingYaw = prevYaw;
            m.currentSpeed = 0.0;
            CONVOY_MANEUVER_CACHE.remove(m.convoyId);
            if (m.resumeState == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN && m.splineS < 2.0) {
                m.state = LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN;
                data.setDirty();
            } else {
                replanActiveMission(data, m, cfg);
            }
            return;
        }
        ConvoySplinePath spline = getOrBuildSpline(m, cfg);
        if (spline != null && !spline.isEmpty()) {
            m.splineS = spline.projectLocal(m.x, m.z, m.splineS, m.headingYaw, 10.0, 2.0).s();
        }
        m.turnLegDist = plan.segDistMoved;
        m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
        applyKinematicsToEntity(ow, veh, m, true);
        if (done) {
            CONVOY_MANEUVER_CACHE.remove(m.convoyId);
            if ("bay_reverse".equals(plan.kind)) {
                m.state = LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN;
                if (spline != null && !spline.isEmpty()) {
                    m.splineS = Math.max(0.0, spline.projectLocal(m.x, m.z, -1.0, m.headingYaw, 0.0, 0.0).s());
                }
                data.setDirty();
            } else {
                replanActiveMission(data, m, cfg);
            }
        }
    }

    private static void stepThreePointTurnManeuver(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, Entity veh, LogisticsConfig cfg
    ) {
        ConvoyManeuverPlanner.ManeuverPlan plan = CONVOY_MANEUVER_CACHE.get(m.convoyId);
        if (plan == null || !plan.active) {
            double desiredYaw = ConvoyKinematicsLogic.wrapDeg(m.turnStartYaw + 180.0);
            plan = ConvoyManeuverPlanner.planThreePointKTurn(m.headingYaw, desiredYaw, 1.0, cfg.convoyReverseSpeed());
            CONVOY_MANEUVER_CACHE.put(m.convoyId, plan);
        }
        double prevX = m.x, prevZ = m.z, prevYaw = m.headingYaw;
        ConvoyManeuverPlanner.Segment seg = plan.currentSegment();
        boolean isRev = seg != null && seg.reverse();
        boolean done = plan.stepTick(m);
        if (!hasHullClearanceForManeuver(ow, data, m.x, m.y, m.z, m.headingYaw)) {
            m.x = prevX;
            m.z = prevZ;
            m.headingYaw = prevYaw;
            m.currentSpeed = 0.0;
            if (plan.turnSign > 0.0) {
                // Retry opposite K-turn side once before aborting to historical reverse / SOS
                double desiredYaw = ConvoyKinematicsLogic.wrapDeg(m.turnStartYaw + 180.0);
                CONVOY_MANEUVER_CACHE.put(m.convoyId,
                        ConvoyManeuverPlanner.planThreePointKTurn(m.headingYaw, desiredYaw, -1.0, cfg.convoyReverseSpeed()));
                return;
            }
            CONVOY_MANEUVER_CACHE.remove(m.convoyId);
            ConvoySplinePath spline = getOrBuildSpline(m, cfg);
            if (spline != null && m.splineS > 4.0) {
                m.state = LogisticsStore.ConvoyFsmState.REVERSING;
                m.reverseCount++;
                CONVOY_MANEUVER_CACHE.put(m.convoyId,
                        ConvoyManeuverPlanner.planHistoricalReverse(spline, m.splineS, 6.5, cfg.convoyReverseSpeed()));
            } else {
                m.state = LogisticsStore.ConvoyFsmState.HALTED_SOS;
                m.blockedReason = "窄橋／護欄限制無法執行三點掉頭，等待工兵搶修";
            }
            data.setDirty();
            return;
        }
        m.turnPhase = plan.segIdx;
        m.turnLegDist = plan.segDistMoved;
        m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
        applyKinematicsToEntity(ow, veh, m, isRev);
        if (done) {
            CONVOY_MANEUVER_CACHE.remove(m.convoyId);
            replanActiveMission(data, m, cfg);
        }
    }

    /**
     * Checks whether any remaining edge on this convoy's route is actually damaged/blocked
     * before triggering a mid-transit forward-splice replan (prevents needless revision churn).
     */
    private static void replanActiveMissionIfNeeded(CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg) {
        if (m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT
                || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_ROAD
                || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN) {
            ConvoyRoadGraph g = getRoadGraph(data);
            Set<String> damaged = g.damagedEdgeKeys();
            boolean anyBroken = false;
            for (String ek : m.roadEdgeKeys) {
                if (damaged.contains(ek) || m.tempBlockedEdges.containsKey(ek)) {
                    anyBroken = true;
                    break;
                }
            }
            if (!anyBroken && !m.waypoints.isEmpty()) {
                CONVOY_PLANNED_REV.put(m.convoyId, roadGraphRevision);
                return;
            }
        }
        replanActiveMission(data, m, cfg);
    }

    public static void replanActiveMission(CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg) {
        LogisticsStore store = data.getLogisticsStore();
        double goalX = m.returnLeg ? store.getHq().dockBayX : m.x;
        double goalZ = m.returnLeg ? store.getHq().dockBayZ : m.z;
        if (!m.returnLeg) {
            LogisticsStore.OutpostLogisticsState op = store.getOutpost(m.targetOutpostId);
            if (op != null) {
                goalX = op.bayX;
                goalZ = op.bayZ;
            }
        }
        // Forward-splice anchor ONLY on unobstructed exterior roads (NEVER inside HQ or after an obstacle!)
        double fromX = m.x;
        double fromZ = m.z;
        ConvoySplinePath curSpline = CONVOY_SPLINE_CACHE.get(m.convoyId);
        boolean inHqNow = isInsideHqBounds(data.getStructureRegistry(), m.x, m.z);
        boolean canForwardSplice = !inHqNow
                && curSpline != null && !curSpline.isEmpty()
                && (m.state == LogisticsStore.ConvoyFsmState.TRANSIT_ROAD || m.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN)
                && m.blockedTicks == 0
                && !CONVOY_LAST_OBSTACLE_XZ.containsKey(m.convoyId)
                && getActiveHqBlockedCells(m.convoyId).isEmpty();
        if (canForwardSplice && curSpline.totalLength() - m.splineS > 12.0) {
            ConvoySplinePath.Sample fwd = curSpline.sampleAtS(m.splineS + 8.0);
            fromX = fwd.x();
            fromZ = fwd.z();
        }
        boolean wasHalted = m.state == LogisticsStore.ConvoyFsmState.HALTED_SOS;
        boolean ok = planRouteForMission(data, m, fromX, fromZ, goalX, goalZ, false, cfg);
        if (!ok && canForwardSplice) {
            ok = planRouteForMission(data, m, m.x, m.z, goalX, goalZ, false, cfg);
        }
        CONVOY_LAST_OBSTACLE_XZ.remove(m.convoyId);
        if (ok) {
            m.state = m.returnLeg
                    ? LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN
                    : (isInsideHqBounds(data.getStructureRegistry(), m.x, m.z)
                            ? LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT
                            : LogisticsStore.ConvoyFsmState.TRANSIT_ROAD);
            m.blockedReason = "";
            data.setDirty();
        } else if (!wasHalted) {
            m.state = LogisticsStore.ConvoyFsmState.HALTED_SOS;
            m.blockedReason = "往 " + m.targetOutpostId + " 道路全線中斷，車隊緊急停車等待工兵搶修";
            LOGGER.warn("[StarfallConvoy] {} entered HALTED_SOS: {}", m.convoyId, m.blockedReason);
            data.setDirty();
        }
    }

    private static void tryResumeHaltedConvoy(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, LogisticsConfig cfg, boolean graphMutated
    ) {
        if (graphMutated) {
            m.tempBlockedEdges.clear();
        }
        replanActiveMission(data, m, cfg);
        if (m.state != LogisticsStore.ConvoyFsmState.HALTED_SOS) {
            CoreCampaignManager.broadcast(ow.getServer(), "§a[車隊復行] §f" + m.convoyId + " 偵測道路已修復／連通，恢復往 " + m.targetOutpostId + " 行駛。");
        }
    }

    private static void onArrivedAtStation(ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m) {
        LogisticsStore store = data.getLogisticsStore();
        String bayKey = m.returnLeg ? "hq_dock" : ("outpost:" + m.targetOutpostId);
        if (store.tryReserveBay(bayKey, m.convoyId)) {
            m.state = LogisticsStore.ConvoyFsmState.DWELL_TRANSFER;
            m.transferTicks = 0;
            m.transferPhase = LogisticsStore.TransferPhase.DISMOUNTING;
        } else {
            m.state = LogisticsStore.ConvoyFsmState.QUEUED_BAY;
        }
        data.setDirty();
    }

    private static void stepPhysicalTransferChoreography(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, Entity veh, int logTier, LogisticsConfig cfg
    ) {
        LogisticsStore store = data.getLogisticsStore();
        double[] targetBay = getStationBayCoords(store, m);
        // Lock truck cleanly aligned in bay with zero drift/jitter
        m.currentSpeed = 0.0;
        m.x = targetBay[0];
        m.z = targetBay[2];
        m.headingYaw = targetBay[3];
        m.y = stepSmoothSupportY(ow, m.x, m.z, m.headingYaw, m.y);
        applyKinematicsToEntity(ow, veh, m, false);

        ensureCrewMounted(ow, m, veh, null, null, false);
        Entity loader = resolveEntity(ow, m.loaderUuid);
        m.transferTicks++;

        LogisticsStore.OutpostLogisticsState op = m.returnLeg ? null : store.getOutpost(m.targetOutpostId);
        double padX = m.returnLeg ? (store.getHq().dockPadX + 0.5) : (op != null ? op.padX + 0.5 : m.x + 3.5);
        double padZ = m.returnLeg ? (store.getHq().dockPadZ + 0.5) : (op != null ? op.padZ + 0.5 : m.z + 3.5);
        // Pin loader NPC strictly at terrace floor level (never standing on top of the truck hood!)
        double terraceY = m.returnLeg ? store.getHq().dockPadY : (op != null ? op.padY : m.y);
        double padY = terraceY;

        // Dismount strictly perpendicular 2.4m off the pad-facing side of the truck (outside 1.25m half-width OBB)
        double hRad = Math.toRadians(m.headingYaw);
        double rightX = Math.cos(hRad);
        double rightZ = Math.sin(hRad);
        double toPadDot = rightX * (padX - veh.getX()) + rightZ * (padZ - veh.getZ());
        double sideSign = toPadDot >= 0.0 ? 1.0 : -1.0;
        double sideX = veh.getX() + rightX * sideSign * 2.4;
        double sideZ = veh.getZ() + rightZ * sideSign * 2.4;
        double sideY = terraceY;

        if (loader == null || !loader.isAlive()) {
            if (m.transferTicks >= 40) {
                completeStationTransfer(ow, data, m, logTier, cfg);
            }
            return;
        }

        // Determine if there is another crate trip to run right now
        if (m.transferPhase == LogisticsStore.TransferPhase.DISMOUNTING || m.transferPhase == LogisticsStore.TransferPhase.NONE) {
            if (loader.isPassenger()) {
                loader.stopRiding();
                loader.setPos(sideX, sideY, sideZ);
            }
            m.transferTicks = 0;
            startNextTransferTrip(ow, data, m, veh, loader, op, cfg);
            return;
        }

        switch (m.transferPhase) {
            case WALK_TO_PICKUP -> {
                double walkSpd = m.inHandCrate != null ? 0.065 : 0.095;
                moveNpcToward(loader, padX, padY, padZ, walkSpd);
                if (Math.hypot(padX - loader.getX(), padZ - loader.getZ()) <= 1.25 || m.transferTicks >= 160) {
                    m.transferTicks = 0;
                    if (!m.transferIsLoad && m.inHandCrate != null) {
                        // Finished unloading 1 crate onto pad/dock!
                        settleDeliveredInHandCrate(ow, data, m, op, logTier, cfg);
                        PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
                        m.inHandCrate = null;
                        m.transferTripsDone++;
                        m.transferPhase = LogisticsStore.TransferPhase.PICKUP_PAUSE;
                    } else if (m.transferIsLoad && op != null && !op.padOreCrateTiers.isEmpty() && m.cargo.size() < cfg.convoyTruckCapacity()) {
                        // Picked up 1 raw ore crate from outpost pad (block vanishes immediately!)
                        int tier = op.padOreCrateTiers.remove(0);
                        int yield = cfg.alloyYieldForTier(tier);
                        m.inHandCrate = new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, tier, yield, op.outpostId);
                        syncOutpostPadBlocks(ow, data, op);
                        PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), m.inHandCrate.crateId(), m.inHandCrate.tier()));
                        m.transferPhase = LogisticsStore.TransferPhase.WALK_TO_DROP;
                        data.setDirty();
                    } else {
                        // Nothing left to pick up -> head back & remount
                        PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
                        m.transferPhase = LogisticsStore.TransferPhase.WALK_TO_DROP;
                    }
                }
            }
            case PICKUP_PAUSE -> {
                if (m.transferTicks >= 18) {
                    m.transferTicks = 0;
                    startNextTransferTrip(ow, data, m, veh, loader, op, cfg);
                }
            }
            case WALK_TO_DROP -> {
                double walkSpd = m.inHandCrate != null ? 0.065 : 0.095;
                moveNpcToward(loader, sideX, sideY, sideZ, walkSpd);
                if (Math.hypot(sideX - loader.getX(), sideZ - loader.getZ()) <= 1.35 || m.transferTicks >= 160) {
                    m.transferTicks = 0;
                    if (m.transferIsLoad && m.inHandCrate != null) {
                        // Placed 1 crate into truck bed (3D bed grows 0->1->2->3->4!)
                        m.cargo.add(m.inHandCrate);
                        m.inHandCrate = null;
                        m.transferTripsDone++;
                        PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
                        PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
                        m.transferPhase = LogisticsStore.TransferPhase.PICKUP_PAUSE;
                        data.setDirty();
                    } else {
                        startNextTransferTrip(ow, data, m, veh, loader, op, cfg);
                    }
                }
            }
            case DROP_PAUSE -> {
                moveNpcToward(loader, sideX, sideY, sideZ, 0.095);
                if (Math.hypot(sideX - loader.getX(), sideZ - loader.getZ()) <= 1.35 || m.transferTicks >= 120) {
                    m.transferPhase = LogisticsStore.TransferPhase.REMOUNTING;
                    m.transferTicks = 0;
                }
            }
            case REMOUNTING -> {
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
                if (loader.getVehicle() != veh) {
                    loader.startRiding(veh, true);
                }
                completeStationTransfer(ow, data, m, logTier, cfg);
            }
            default -> {}
        }
    }

    private static void startNextTransferTrip(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, Entity veh, Entity loader,
            LogisticsStore.OutpostLogisticsState op, LogisticsConfig cfg
    ) {
        if (!m.returnLeg) {
            // At outpost: 1) unload any upkeep crates first, 2) load up to truck capacity of raw ore crates
            for (int i = 0; i < m.cargo.size(); i++) {
                if (FleetPolicyLogic.CRATE_UPKEEP.equals(m.cargo.get(i).crateId())) {
                    m.inHandCrate = m.cargo.remove(i);
                    m.transferIsLoad = false;
                    m.transferPhase = LogisticsStore.TransferPhase.WALK_TO_PICKUP;
                    PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
                    PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), m.inHandCrate.crateId(), m.inHandCrate.tier()));
                    data.setDirty();
                    return;
                }
            }
            if (op != null && !op.padOreCrateTiers.isEmpty() && m.cargo.size() < cfg.convoyTruckCapacity()) {
                m.transferIsLoad = true;
                m.transferPhase = LogisticsStore.TransferPhase.WALK_TO_PICKUP;
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
                return;
            }
        } else {
            // At HQ: unload all cargo crates 1-by-1 onto dock pad -> refinery queue / upkeep stock
            if (!m.cargo.isEmpty()) {
                m.inHandCrate = m.cargo.remove(0);
                m.transferIsLoad = false;
                m.transferPhase = LogisticsStore.TransferPhase.WALK_TO_PICKUP;
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
                PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), m.inHandCrate.crateId(), m.inHandCrate.tier()));
                data.setDirty();
                return;
            }
        }
        // All trips complete -> walk back to cab & remount Seat 1
        m.transferPhase = LogisticsStore.TransferPhase.DROP_PAUSE;
        PacketDistributor.sendToAllPlayers(new S2CCarryStatePayload(loader.getId(), "", 0));
    }

    private static void settleDeliveredInHandCrate(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m,
            LogisticsStore.OutpostLogisticsState op, int logTier, LogisticsConfig cfg
    ) {
        LogisticsStore.CargoItem ci = m.inHandCrate;
        if (ci == null) return;
        LogisticsStore store = data.getLogisticsStore();
        if (!m.returnLeg) {
            if (op != null && FleetPolicyLogic.CRATE_UPKEEP.equals(ci.crateId())) {
                OutpostLogisticsLogic.deliverUpkeepToOutpost(store, op.outpostId, cfg);
            }
        } else {
            if (FleetPolicyLogic.CRATE_RAW_ORE.equals(ci.crateId())) {
                OutpostLogisticsLogic.enqueueRawOreRefining(store, ci.tier(), ci.alloyYield(), logTier, cfg);
            } else if (FleetPolicyLogic.CRATE_UPKEEP.equals(ci.crateId())) {
                store.getHq().upkeepCrateStock++;
            }
        }
        data.setDirty();
    }

    private static void completeStationTransfer(
            ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m, int logTier, LogisticsConfig cfg
    ) {
        LogisticsStore store = data.getLogisticsStore();
        m.transferPhase = LogisticsStore.TransferPhase.NONE;
        m.transferTicks = 0;

        if (m.inHandCrate != null) {
            LogisticsStore.OutpostLogisticsState curOp = m.returnLeg ? null : store.getOutpost(m.targetOutpostId);
            settleDeliveredInHandCrate(ow, data, m, curOp, logTier, cfg);
            m.inHandCrate = null;
        }

        if (!m.returnLeg) {
            store.releaseBay("outpost:" + m.targetOutpostId, m.convoyId);
            LogisticsStore.OutpostLogisticsState op = store.getOutpost(m.targetOutpostId);
            if (op != null) {
                // Virtual-mode fallback transfers remaining crates cleanly (physical mode already transferred 1-by-1!)
                if (m.virtualMode) {
                    for (LogisticsStore.CargoItem ci : m.cargo) {
                        if (FleetPolicyLogic.CRATE_UPKEEP.equals(ci.crateId())) {
                            OutpostLogisticsLogic.deliverUpkeepToOutpost(store, op.outpostId, cfg);
                        }
                    }
                    m.cargo.clear();
                    int cap = cfg.convoyTruckCapacity();
                    while (m.cargo.size() < cap && !op.padOreCrateTiers.isEmpty()) {
                        int tier = op.padOreCrateTiers.remove(0);
                        int yield = cfg.alloyYieldForTier(tier);
                        m.cargo.add(new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, tier, yield, op.outpostId));
                    }
                }
                syncOutpostPadBlocks(ow, data, op);
            }

            if (!m.virtualMode && !m.vehicleUuid.isBlank()) {
                Entity veh = resolveEntity(ow, m.vehicleUuid);
                if (veh != null) {
                    PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
                }
            }

            // Depart on return leg back to HQ dock bay using Reeds-Shepp bay reverse departure if exit is behind truck
            m.returnLeg = true;
            double hqX = store.getHq().dockBayX;
            double hqZ = store.getHq().dockBayZ;
            if (planRouteForMission(data, m, m.x, m.z, hqX, hqZ, false, cfg)) {
                ConvoySplinePath retSpline = getOrBuildSpline(m, cfg);
                double exitX = m.waypoints.size() > 1 ? m.waypoints.get(1)[0] : m.waypoints.get(0)[0];
                double exitZ = m.waypoints.size() > 1 ? m.waypoints.get(1)[2] : m.waypoints.get(0)[2];
                double exitYaw = Math.toDegrees(Math.atan2(-(exitX - m.x), exitZ - m.z));
                if (retSpline != null && retSpline.totalLength() > 6.0) {
                    ConvoySplinePath.Sample exS = retSpline.sampleAtS(Math.min(retSpline.totalLength(), 10.0));
                    exitX = exS.x();
                    exitZ = exS.z();
                    exitYaw = exS.tangentYawDeg();
                }
                if (!m.virtualMode && Math.abs(ConvoyKinematicsLogic.wrapDeg(exitYaw - m.headingYaw)) > 100.0) {
                    m.state = LogisticsStore.ConvoyFsmState.REVERSING;
                    m.resumeState = LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN;
                    m.turnLegDist = 0.0;
                    m.currentSpeed = 0.0;
                    m.gearShiftTicks = ConvoyManeuverPlanner.CUSP_PAUSE_TICKS;
                    CONVOY_MANEUVER_CACHE.put(m.convoyId, ConvoyManeuverPlanner.planBayReverseDeparture(
                            m.x, m.z, m.headingYaw, exitX, exitZ, exitYaw, cfg.convoyReverseSpeed()
                    ));
                } else {
                    m.state = LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN;
                }
            } else {
                m.state = LogisticsStore.ConvoyFsmState.HALTED_SOS;
                m.blockedReason = "回程往主基地道路中斷，等待搶修";
            }
        } else {
            store.releaseBay("hq_dock", m.convoyId);
            for (LogisticsStore.CargoItem ci : m.cargo) {
                if (FleetPolicyLogic.CRATE_RAW_ORE.equals(ci.crateId())) {
                    OutpostLogisticsLogic.enqueueRawOreRefining(store, ci.tier(), ci.alloyYield(), logTier, cfg);
                } else if (FleetPolicyLogic.CRATE_UPKEEP.equals(ci.crateId())) {
                    store.getHq().upkeepCrateStock++;
                }
            }
            m.cargo.clear();
            if (!m.virtualMode && !m.vehicleUuid.isBlank()) {
                Entity veh = resolveEntity(ow, m.vehicleUuid);
                if (veh != null) {
                    PhysicalCargoCarryService.setTruckBedCrates(ow, data, veh, m.cargo);
                }
            }
            m.returnLeg = false;
            m.targetOutpostId = "";
            m.x = store.getHq().dockBayX;
            m.y = store.getHq().dockBayY;
            m.z = store.getHq().dockBayZ;
            m.headingYaw = store.getHq().dockYaw;
            m.state = LogisticsStore.ConvoyFsmState.IDLE_HQ;
        }
        data.setDirty();
    }

    public static boolean handleVehicleEntityDestroyedIfConvoy(ServerLevel ow, CampaignSavedData data, Entity vehicle) {
        if (vehicle == null || data == null) return false;
        String cid = VEHICLE_TO_CONVOY.get(vehicle.getUUID());
        LogisticsStore.ConvoyMissionRecord m = cid != null
                ? data.getLogisticsStore().getConvoy(cid)
                : data.getLogisticsStore().findConvoyByVehicleUuid(vehicle.getUUID().toString());
        if (m == null && !vehicle.getTags().contains(TAG_CONVOY_UNIT)) {
            return false;
        }
        if (m != null) {
            handleConvoyVehicleDestroyed(ow, data, m);
        }
        return true;
    }

    private static void handleConvoyVehicleDestroyed(ServerLevel ow, CampaignSavedData data, LogisticsStore.ConvoyMissionRecord m) {
        if (m.virtualMode && m.vehicleUuid.isBlank()) {
            return; // Idempotent guard if called from both destroy() and remove(KILLED)
        }
        for (LogisticsStore.CargoItem ci : m.cargo) {
            ItemEntity ie = new ItemEntity(
                    ow, m.x, m.y + 0.5, m.z,
                    PhysicalCargoCarryService.createCrateItemStack(ci.crateId(), ci.tier(), ci.alloyYield(), ci.sourceOutpostId())
            );
            VehicleHooks.protectSpawnedCrateDrop(ie);
            ow.addFreshEntity(ie);
        }
        m.cargo.clear();
        dematerializeConvoy(ow, data, m, true);
        data.getLogisticsStore().releaseAllBaysForConvoy(m.convoyId);
        m.state = LogisticsStore.ConvoyFsmState.IDLE_HQ;
        m.targetOutpostId = "";
        data.setDirty();
    }

    public static void onFriendlyOutpostMaterialized(String outpostId) {
        if (outpostId != null && !outpostId.isBlank()) {
            PENDING_MATERIALIZED_OUTPOSTS.add(outpostId);
        }
    }

    public static void syncOutpostPadBlocks(ServerLevel ow, CampaignSavedData data, LogisticsStore.OutpostLogisticsState op) {
        if (ow == null || op == null) return;
        if (ow.getChunkSource().getChunkNow(op.padX >> 4, op.padZ >> 4) == null) return;

        StructureRegistry.StructureEntry outpostEntry = data != null ? data.getStructureRegistry().get(op.outpostId) : null;
        boolean justMaterialized = PENDING_MATERIALIZED_OUTPOSTS.remove(op.outpostId);
        // Lazily retrofit existing saves with the 7.3-wide flat circular perimeter ring road + 45-deg grading
        if (!op.ringRoadBuilt && outpostEntry != null && outpostEntry.materialized()) {
            int rcx = (outpostEntry.padMinX() + outpostEntry.padMaxX()) / 2;
            int rcz = (outpostEntry.padMinZ() + outpostEntry.padMaxZ()) / 2;
            boolean ringChunksLoaded = ow.getChunkSource().getChunkNow((rcx - 36) >> 4, rcz >> 4) != null
                    && ow.getChunkSource().getChunkNow((rcx + 36) >> 4, rcz >> 4) != null
                    && ow.getChunkSource().getChunkNow(rcx >> 4, (rcz - 36) >> 4) != null
                    && ow.getChunkSource().getChunkNow(rcx >> 4, (rcz + 36) >> 4) != null;
            if (ringChunksLoaded) {
                ensureOutpostPerimeterRingInWorld(ow, outpostEntry, op.padY - 1);
                op.ringRoadBuilt = true;
                op.padPlatformBuilt = false; // Re-stamp yellow/black 3x3 pad cleanly on top of new ring road!
                if (data != null) data.setDirty();
            }
        }
        if (!op.padPlatformBuilt || justMaterialized) {
            // Pin terrace strictly flush with outpost driveway deck floorY (NEVER drop down into lake/cliff!)
            int surfY = op.padY - 1;
            op.bayY = surfY + 1.0;
            buildOutpostCornerTerrace(ow, op, outpostEntry, surfY);
            op.padPlatformBuilt = true;
            if (data != null) data.setDirty();
        }

        int maxSlots = StarfallConfig.get().logistics().outpostPadMaxCrates();
        int count = Math.min(maxSlots, op.padOreCrateTiers.size());
        for (int i = 0; i < maxSlots; i++) {
            int dx = (i % 3) - 1;
            int dz = (i / 3) - 1;
            BlockPos bp = new BlockPos(op.padX + dx, op.padY, op.padZ + dz);
            if (ow.getChunkSource().getChunkNow(bp.getX() >> 4, bp.getZ() >> 4) == null) continue;
            BlockState cur = ow.getBlockState(bp);
            if (i < count) {
                int tier = op.padOreCrateTiers.get(i);
                int yield = StarfallConfig.get().logistics().alloyYieldForTier(tier);
                if (!cur.is(StarfallRegistry.RAW_ORE_CRATE.get())) {
                    if (!cur.isAir() && !cur.canBeReplaced()) continue; // Do not overwrite outpost masonry
                    ow.setBlock(bp, StarfallRegistry.RAW_ORE_CRATE.get().defaultBlockState(), 3);
                }
                if (ow.getBlockEntity(bp) instanceof RawOreCrateBlockEntity oreBe) {
                    if (oreBe.getOreTier() != tier || !op.outpostId.equals(oreBe.getSourceOutpostId())) {
                        oreBe.configure(tier, yield, op.outpostId);
                    }
                }
            } else if (cur.is(StarfallRegistry.RAW_ORE_CRATE.get())) {
                ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
            }
        }
    }

    public static void syncHqUpkeepPadBlocks(ServerLevel ow, CampaignSavedData data) {
        if (ow == null || data == null) return;
        LogisticsStore.HqLogisticsState hq = data.getLogisticsStore().getHq();
        if (hq.dockPadX == 0 && hq.dockPadZ == 0) return;
        if (ow.getChunkSource().getChunkNow(hq.dockPadX >> 4, hq.dockPadZ >> 4) == null) return;

        StructureRegistry.StructureEntry logSlot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        if (!hq.turnaroundBuilt) {
            // Turnaround plaza is now integrated directly into CompoundLayoutPlanner's unified road heightfield (zero post-hoc road bulldozing!)
            hq.turnaroundBuilt = true;
            data.setDirty();
        }
        if (!hq.padPlatformBuilt) {
            int surfY = hq.dockPadY - 1;
            hq.dockBayY = surfY + 1.0;
            buildLeveledCargoPadAndShoulder(ow, hq.dockPadX, surfY, hq.dockPadZ,
                    (int) Math.floor(hq.dockBayX), (int) Math.floor(hq.dockBayZ), logSlot);
            hq.padPlatformBuilt = true;
            data.setDirty();
        }

        int maxSlots = 6;
        int showCount = Math.min(maxSlots, Math.max(0, hq.upkeepCrateStock));
        for (int i = 0; i < maxSlots; i++) {
            int dx = (i % 3) - 1;
            int dz = (i / 3) - 1;
            BlockPos bp = new BlockPos(hq.dockPadX + dx, hq.dockPadY, hq.dockPadZ + dz);
            if (ow.getChunkSource().getChunkNow(bp.getX() >> 4, bp.getZ() >> 4) == null) continue;
            BlockState cur = ow.getBlockState(bp);
            if (i < showCount) {
                if (!cur.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                    if (!cur.isAir() && !cur.canBeReplaced()) continue;
                    ow.setBlock(bp, StarfallRegistry.UPKEEP_SUPPLY_CRATE.get().defaultBlockState(), 3);
                }
            } else if (cur.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
            }
        }
    }

    private static int resolveNaturalSolidSurfaceY(ServerLevel ow, int bx, int bz, int fallbackY) {
        int top = Math.min(ow.getMaxBuildHeight() - 4, ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz) + 1);
        int floorLimit = Math.max(StarfallConfig.get().buildings().minCutY() + 1, ow.getMinBuildHeight() + 2);
        for (int y = top; y >= floorLimit; y--) {
            BlockPos p = new BlockPos(bx, y, bz);
            BlockState bs = ow.getBlockState(p);
            if (bs.isAir() || bs.canBeReplaced() || bs.liquid() || isFriendlyForceField(bs, p)) continue;
            if (bs.is(StarfallRegistry.RAW_ORE_CRATE.get()) || bs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) continue;
            if (!bs.getCollisionShape(ow, p).isEmpty()) {
                return y;
            }
        }
        return Math.max(floorLimit, fallbackY);
    }

    private static void buildLeveledCargoPadAndShoulder(
            ServerLevel ow, int padX, int surfY, int padZ, int bayX, int bayZ,
            StructureRegistry.StructureEntry protectedStruct
    ) {
        BlockState padCenter = Blocks.POLISHED_DEEPSLATE.defaultBlockState();
        BlockState padYellow = Blocks.YELLOW_CONCRETE.defaultBlockState();
        BlockState padBlack = Blocks.BLACK_CONCRETE.defaultBlockState();
        BlockState bayDeck = Blocks.GRAY_CONCRETE.defaultBlockState();
        BlockState fillBase = Blocks.DEEPSLATE.defaultBlockState();

        // 1. Leveled 3x3 industrial cargo pad with hazard corners + clear 3-high headroom
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = padX + dx;
                int z = padZ + dz;
                if (protectedStruct != null && protectedStruct.containsXZ(x, z)) continue;
                if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                boolean corner = Math.abs(dx) == 1 && Math.abs(dz) == 1;
                boolean edge = Math.abs(dx) == 1 || Math.abs(dz) == 1;
                BlockState deck = corner ? padYellow : (edge ? padBlack : padCenter);
                ow.setBlock(new BlockPos(x, surfY, z), deck, 3);
                for (int fy = surfY - 1; fy >= Math.max(48, surfY - 3); fy--) {
                    BlockPos fp = new BlockPos(x, fy, z);
                    BlockState fs = ow.getBlockState(fp);
                    if (fs.isAir() || fs.canBeReplaced() || fs.liquid()) {
                        ow.setBlock(fp, fillBase, 3);
                    } else {
                        break;
                    }
                }
                for (int cy = surfY + 1; cy <= surfY + 3; cy++) {
                    BlockPos cp = new BlockPos(x, cy, z);
                    BlockState cs = ow.getBlockState(cp);
                    if (!cs.isAir() && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get()) && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                        ow.setBlock(cp, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }

        // 2. Flatten 5x5 roadside bay shoulder so trucks park flat beside the road
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int x = bayX + dx;
                int z = bayZ + dz;
                if (Math.abs(x - padX) <= 1 && Math.abs(z - padZ) <= 1) continue;
                if (protectedStruct != null && protectedStruct.containsXZ(x, z)) continue;
                if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                BlockPos bp = new BlockPos(x, surfY, z);
                BlockState cur = ow.getBlockState(bp);
                if (cur.isAir() || cur.canBeReplaced() || cur.liquid()) {
                    ow.setBlock(bp, bayDeck, 3);
                    for (int fy = surfY - 1; fy >= Math.max(48, surfY - 2); fy--) {
                        BlockPos fp = new BlockPos(x, fy, z);
                        BlockState fs = ow.getBlockState(fp);
                        if (fs.isAir() || fs.canBeReplaced() || fs.liquid()) {
                            ow.setBlock(fp, fillBase, 3);
                        } else {
                            break;
                        }
                    }
                }
                for (int cy = surfY + 1; cy <= surfY + 3; cy++) {
                    BlockPos cp = new BlockPos(x, cy, z);
                    BlockState cs = ow.getBlockState(cp);
                    if (!cs.isAir() && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get()) && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                        ow.setBlock(cp, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }
    }

    private static void ensureOutpostPerimeterRingInWorld(
            ServerLevel ow, StructureRegistry.StructureEntry e, int surfY
    ) {
        int cx = (e.padMinX() + e.padMaxX()) / 2;
        int cz = (e.padMinZ() + e.padMaxZ()) / 2;
        double baseR = Math.max(e.padMaxX() - e.padMinX(), e.padMaxZ() - e.padMinZ()) * 0.5;
        double ringInnerR = Math.max(12.0, baseR + 0.2);
        double ringOuterR = baseR + 7.5;
        double taperOuterR = ringOuterR + 6.0;
        int rCeil = (int) Math.ceil(taperOuterR);
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(e);

        var bcfg = StarfallConfig.get().buildings();
        int minWY = Math.max(49, bcfg.minWritableY());
        int minCY = Math.max(50, bcfg.minCutY());
        BlockState deckMain = Blocks.POLISHED_DEEPSLATE.defaultBlockState();
        BlockState stoneBrick = Blocks.STONE_BRICKS.defaultBlockState();
        BlockState deepslateBrick = Blocks.DEEPSLATE_BRICKS.defaultBlockState();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();
        boolean anySolidPlaced = false;
        int dMinX = Integer.MAX_VALUE, dMinY = Integer.MAX_VALUE, dMinZ = Integer.MAX_VALUE;
        int dMaxX = Integer.MIN_VALUE, dMaxY = Integer.MIN_VALUE, dMaxZ = Integer.MIN_VALUE;

        for (int x = cx - rCeil; x <= cx + rCeil; x++) {
            for (int z = cz - rCeil; z <= cz + rCeil; z++) {
                if (x >= keep[0] && x <= keep[2] && z >= keep[1] && z <= keep[3]) continue;
                double dist = Math.hypot(x - cx, z - cz);
                if (dist < ringInnerR || dist > taperOuterR) continue;
                if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;

                if (dist <= ringOuterR) {
                    BlockPos topPos = new BlockPos(x, surfY, z);
                    BlockState curTop = ow.getBlockState(topPos);
                    if (!curTop.is(StarfallRegistry.RAW_ORE_CRATE.get())
                            && !curTop.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())
                            && !(curTop.getBlock() instanceof net.minecraft.world.level.block.SlabBlock)) {
                        boolean rim = dist >= ringOuterR - 1.0;
                        if (rim && curTop.isAir() && isRoadSurfaceBlock(ow.getBlockState(topPos.below()))) {
                            ow.setBlock(topPos, Blocks.STONE_BRICK_SLAB.defaultBlockState(), 3);
                        } else {
                            ow.setBlock(topPos, rim ? stoneBrick : deckMain, 3);
                        }
                        anySolidPlaced = true;
                        if (x < dMinX) dMinX = x; if (x > dMaxX) dMaxX = x;
                        if (surfY < dMinY) dMinY = surfY; if (surfY > dMaxY) dMaxY = surfY;
                        if (z < dMinZ) dMinZ = z; if (z > dMaxZ) dMaxZ = z;
                    }
                    int floorLimit = Math.max(minWY, surfY - 24);
                    for (int fy = surfY - 1; fy >= floorLimit; fy--) {
                        BlockPos fp = new BlockPos(x, fy, z);
                        BlockState fs = ow.getBlockState(fp);
                        if (fs.isAir() || fs.canBeReplaced() || fs.liquid()) {
                            ow.setBlock(fp, (dist >= ringOuterR - 1.0 && fy <= surfY - 3) ? deepslateBrick : stoneBrick, 3);
                            anySolidPlaced = true;
                            if (x < dMinX) dMinX = x; if (x > dMaxX) dMaxX = x;
                            if (fy < dMinY) dMinY = fy; if (fy > dMaxY) dMaxY = fy;
                            if (z < dMinZ) dMinZ = z; if (z > dMaxZ) dMaxZ = z;
                        } else {
                            break;
                        }
                    }
                    int hm = Math.min(ow.getMaxBuildHeight() - 4, ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) + 3);
                    int clearTop = Math.max(surfY + 8, hm);
                    for (int cy = Math.max(minCY, surfY + 1); cy <= clearTop; cy++) {
                        BlockPos cp = new BlockPos(x, cy, z);
                        BlockState cs = ow.getBlockState(cp);
                        if (!cs.isAir()
                                && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get())
                                && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                            ow.setBlock(cp, air, 3);
                        }
                    }
                } else {
                    // Never grade or overwrite cardinal N/E/S/W incoming roads with grass ridges
                    if (Math.abs(x - cx) <= 6 || Math.abs(z - cz) <= 6) continue;
                    int step = Math.max(1, (int) Math.ceil(dist - ringOuterR));
                    int hmSurf = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                    int downY = surfY - step;
                    int upY = surfY + step;
                    if (downY > hmSurf && downY >= minWY) {
                        BlockPos curB = new BlockPos(x, Math.max(minWY, hmSurf), z);
                        BlockState curBs = ow.getBlockState(curB);
                        if (!curBs.liquid() && !isRoadSurfaceBlock(curBs)) {
                            for (int fy = Math.max(minWY, hmSurf); fy < downY; fy++) {
                                BlockPos fp = new BlockPos(x, fy, z);
                                if (!isRoadSurfaceBlock(ow.getBlockState(fp))) {
                                    ow.setBlock(fp, stoneBrick, 3);
                                    anySolidPlaced = true;
                                    if (x < dMinX) dMinX = x; if (x > dMaxX) dMaxX = x;
                                    if (fy < dMinY) dMinY = fy; if (fy > dMaxY) dMaxY = fy;
                                    if (z < dMinZ) dMinZ = z; if (z > dMaxZ) dMaxZ = z;
                                }
                            }
                            BlockPos tp = new BlockPos(x, downY, z);
                            if (!isRoadSurfaceBlock(ow.getBlockState(tp))) {
                                ow.setBlock(tp, step == 1 ? stoneBrick : grass, 3);
                                anySolidPlaced = true;
                                if (x < dMinX) dMinX = x; if (x > dMaxX) dMaxX = x;
                                if (downY < dMinY) dMinY = downY; if (downY > dMaxY) dMaxY = downY;
                                if (z < dMinZ) dMinZ = z; if (z > dMaxZ) dMaxZ = z;
                            }
                        }
                    } else if (hmSurf > upY + 1) {
                        BlockPos hmPos = new BlockPos(x, Math.max(minWY, hmSurf - 1), z);
                        if (isRoadSurfaceBlock(ow.getBlockState(hmPos))) continue;
                        if (upY >= minWY) {
                            BlockPos tp = new BlockPos(x, upY, z);
                            if (!isRoadSurfaceBlock(ow.getBlockState(tp))) {
                                ow.setBlock(tp, grass, 3);
                                anySolidPlaced = true;
                                if (x < dMinX) dMinX = x; if (x > dMaxX) dMaxX = x;
                                if (upY < dMinY) dMinY = upY; if (upY > dMaxY) dMaxY = upY;
                                if (z < dMinZ) dMinZ = z; if (z > dMaxZ) dMaxZ = z;
                            }
                        }
                        for (int cy = Math.max(minCY, upY + 1); cy <= Math.min(ow.getMaxBuildHeight() - 4, hmSurf + 3); cy++) {
                            BlockPos cp = new BlockPos(x, cy, z);
                            BlockState cs = ow.getBlockState(cp);
                            if (!cs.isAir()
                                    && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get())
                                    && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())
                                    && !isRoadSurfaceBlock(cs)) {
                                ow.setBlock(cp, air, 3);
                            }
                        }
                    }
                }
            }
        }
        if (anySolidPlaced) {
            com.starfall.bastion.building.ChunkSectionBatchWriter.liftBuriedEntitiesInBox(ow, dMinX, dMinY, dMinZ, dMaxX, dMaxY, dMaxZ);
        }
    }

    private static void buildOutpostCornerTerrace(
            ServerLevel ow, LogisticsStore.OutpostLogisticsState op,
            StructureRegistry.StructureEntry outpostEntry, int surfY
    ) {
        BlockState deckMain = Blocks.POLISHED_DEEPSLATE.defaultBlockState();
        BlockState padYellow = Blocks.YELLOW_CONCRETE.defaultBlockState();
        BlockState padBlack = Blocks.BLACK_CONCRETE.defaultBlockState();
        BlockState retainWall = Blocks.STONE_BRICKS.defaultBlockState();
        BlockState retainBase = Blocks.DEEPSLATE_BRICKS.defaultBlockState();
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(outpostEntry);

        int bx = net.minecraft.util.Mth.floor(op.bayX);
        int bz = net.minecraft.util.Mth.floor(op.bayZ);
        int px = op.padX;
        int pz = op.padZ;

        // Compact architectural terrace tightly enclosing bay + 3x3 pad inside the red-box corner pocket
        int minX = Math.min(bx - 2, px - 1);
        int maxX = Math.max(bx + 2, px + 1);
        int minZ = Math.min(bz - 2, pz - 1);
        int maxZ = Math.max(bz + 2, pz + 1);
        int floorLimit = Math.max(StarfallConfig.get().buildings().minCutY() + 1, surfY - 24);
        boolean anyTerraceSolid = false;
        int tMinX = Integer.MAX_VALUE, tMinY = Integer.MAX_VALUE, tMinZ = Integer.MAX_VALUE;
        int tMaxX = Integer.MIN_VALUE, tMaxY = Integer.MIN_VALUE, tMaxZ = Integer.MIN_VALUE;

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (outpostEntry != null && x >= keep[0] && x <= keep[2] && z >= keep[1] && z <= keep[3]) continue;
                if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;

                boolean onPad = Math.abs(x - px) <= 1 && Math.abs(z - pz) <= 1;
                BlockState top;
                if (onPad) {
                    boolean corner = Math.abs(x - px) == 1 && Math.abs(z - pz) == 1;
                    boolean edge = Math.abs(x - px) == 1 || Math.abs(z - pz) == 1;
                    top = corner ? padYellow : (edge ? padBlack : deckMain);
                } else {
                    top = deckMain;
                }
                ow.setBlock(new BlockPos(x, surfY, z), top, 3);
                anyTerraceSolid = true;
                if (x < tMinX) tMinX = x; if (x > tMaxX) tMaxX = x;
                if (surfY < tMinY) tMinY = surfY; if (surfY > tMaxY) tMaxY = surfY;
                if (z < tMinZ) tMinZ = z; if (z > tMaxZ) tMaxZ = z;

                // Clear grass, snow, low curbs, lanterns, and leaves above terrace deck (never remove crates)
                for (int cy = surfY + 1; cy <= surfY + 3; cy++) {
                    BlockPos cp = new BlockPos(x, cy, z);
                    BlockState cs = ow.getBlockState(cp);
                    if (!cs.isAir() && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get()) && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                        ow.setBlock(cp, Blocks.AIR.defaultBlockState(), 3);
                    }
                }

                // Matching stone-brick retaining wall around terrace perimeter & interior piers down to solid ground/lakebed
                boolean rim = (x == minX || x == maxX || z == minZ || z == maxZ);
                boolean pier = ((x - minX) % 3 == 0 && (z - minZ) % 3 == 0);
                if (rim || pier) {
                    for (int fy = surfY - 1; fy >= floorLimit; fy--) {
                        BlockPos fp = new BlockPos(x, fy, z);
                        BlockState fs = ow.getBlockState(fp);
                        if (fs.isAir() || fs.canBeReplaced() || fs.liquid()) {
                            ow.setBlock(fp, fy <= surfY - 4 ? retainBase : retainWall, 3);
                        } else {
                            break;
                        }
                    }
                }
            }
        }

        // Flush driveway-to-bay apron ramp (clears the curb/lantern between driveway lat=3..5 and terrace bay)
        double rdx = op.bayX - op.roadJoinX;
        double rdz = op.bayZ - op.roadJoinZ;
        double rlen = Math.hypot(rdx, rdz);
        if (rlen >= 0.5) {
            double ux = rdx / rlen;
            double uz = rdz / rlen;
            double ppx = -uz;
            double ppz = ux;
            int steps = (int) Math.ceil(rlen);
            for (int s = 0; s <= steps; s++) {
                double sx = op.roadJoinX + ux * s;
                double sz = op.roadJoinZ + uz * s;
                for (int w = -2; w <= 2; w++) {
                    int x = net.minecraft.util.Mth.floor(sx + ppx * w);
                    int z = net.minecraft.util.Mth.floor(sz + ppz * w);
                    if (outpostEntry != null && x >= keep[0] && x <= keep[2] && z >= keep[1] && z <= keep[3]) continue;
                    if (Math.abs(x - px) <= 1 && Math.abs(z - pz) <= 1) continue;
                    if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                    ow.setBlock(new BlockPos(x, surfY, z), deckMain, 3);
                    anyTerraceSolid = true;
                    if (x < tMinX) tMinX = x; if (x > tMaxX) tMaxX = x;
                    if (surfY < tMinY) tMinY = surfY; if (surfY > tMaxY) tMaxY = surfY;
                    if (z < tMinZ) tMinZ = z; if (z > tMaxZ) tMaxZ = z;
                    for (int cy = surfY + 1; cy <= surfY + 3; cy++) {
                        BlockPos cp = new BlockPos(x, cy, z);
                        BlockState cs = ow.getBlockState(cp);
                        if (!cs.isAir() && !cs.is(StarfallRegistry.RAW_ORE_CRATE.get()) && !cs.is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                            ow.setBlock(cp, Blocks.AIR.defaultBlockState(), 3);
                        }
                    }
                    if (Math.abs(w) == 2 || s == 0) {
                        for (int fy = surfY - 1; fy >= floorLimit; fy--) {
                            BlockPos fp = new BlockPos(x, fy, z);
                            BlockState fs = ow.getBlockState(fp);
                            if (fs.isAir() || fs.canBeReplaced() || fs.liquid()) {
                                ow.setBlock(fp, fy <= surfY - 4 ? retainBase : retainWall, 3);
                            } else {
                                break;
                            }
                        }
                    }
                }
            }
        }
        if (anyTerraceSolid) {
            com.starfall.bastion.building.ChunkSectionBatchWriter.liftBuriedEntitiesInBox(ow, tMinX, tMinY, tMinZ, tMaxX, tMaxY, tMaxZ);
        }
    }

    // ---------------------------------------------------------------------
    // Dawn Snapshot & Rollback (Zero Duplication Guarantee)
    // ---------------------------------------------------------------------

    public static void captureDawn(ServerLevel ow, CampaignSavedData data, int dayNumber) {
        data.clearPostDawnDestroyedFleet();
        try {
            int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
            DawnDiffCodec.writeLogisticsDayBytesAndPrune(
                    DawnStructureRestoreService.getDawnDir(ow.getServer()),
                    dayNumber,
                    data.getLogisticsStore().toCompressedBytes(),
                    keepDays
            );
        } catch (Exception ignored) {
        }
    }

    public static void restoreDawn(MinecraftServer server, ServerLevel ow, CampaignSavedData data, int dayNumber) {
        LogisticsStore curStore = data.getLogisticsStore();

        // 1. Clear all active physical convoy vehicles & crews (forceEvenWithPlayer=true during dawn rollback)
        for (LogisticsStore.ConvoyMissionRecord m : curStore.allConvoys()) {
            if (!m.virtualMode || !m.vehicleUuid.isBlank()) {
                dematerializeConvoy(ow, data, m, true);
            }
        }
        VEHICLE_TO_CONVOY.clear();

        // Capture pre-rollback known positions BEFORE overwriting curStore with 06:00 snapshot
        Map<UUID, double[]> preRollbackFleetCoords = new HashMap<>();
        for (LogisticsStore.PlayerFleetVehicleRecord fv : curStore.allFleetVehicles()) {
            preRollbackFleetCoords.put(fv.vehicleUuid, new double[]{fv.lastX, fv.lastZ});
        }

        // 2. Remove all current logistics ground crates from world & discard dropped strategic ItemEntities
        for (LogisticsStore.GroundCrateRecord gc : curStore.allGroundCrates()) {
            BlockPos pos = new BlockPos(gc.x(), gc.y(), gc.z());
            ow.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            BlockState st = ow.getBlockState(pos);
            ResourceLocation bk = BuiltInRegistries.BLOCK.getKey(st.getBlock());
            if (bk != null && FleetPolicyLogic.isCarryableCrateId(bk.toString())) {
                ow.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        for (LogisticsStore.OutpostLogisticsState op : curStore.allOutposts()) {
            int maxSlots = StarfallConfig.get().logistics().outpostPadMaxCrates();
            for (int i = 0; i < maxSlots; i++) {
                BlockPos bp = new BlockPos(op.padX + ((i % 3) - 1), op.padY, op.padZ + ((i / 3) - 1));
                ow.getChunk(bp.getX() >> 4, bp.getZ() >> 4);
                if (ow.getBlockState(bp).is(StarfallRegistry.RAW_ORE_CRATE.get())) {
                    ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
        LogisticsStore.HqLogisticsState curHq = curStore.getHq();
        for (int i = 0; i < 6; i++) {
            BlockPos bp = new BlockPos(curHq.dockPadX + ((i % 3) - 1), curHq.dockPadY, curHq.dockPadZ + ((i / 3) - 1));
            ow.getChunk(bp.getX() >> 4, bp.getZ() >> 4);
            if (ow.getBlockState(bp).is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        for (Entity e : ow.getAllEntities()) {
            if (e instanceof ItemEntity ie && ie.getTags().contains("starfall_strategic_crate")) {
                ie.discard();
            } else if (e.getTags().contains(TAG_CONVOY_UNIT) || e.getTags().contains(TAG_CONVOY_CREW)) {
                e.discard();
            }
        }

        // 3. Advance monotonic rollback epoch & load exact 06:00 LogisticsStore snapshot
        data.bumpLogisticsRollbackEpoch();
        try {
            byte[] snapBytes = DawnDiffCodec.readLogisticsDayBytes(DawnStructureRestoreService.getDawnDir(server), dayNumber);
            if (snapBytes != null && snapBytes.length > 0) {
                curStore.loadCompressedBytes(snapBytes);
            }
        } catch (Exception ignored) {
        }

        // 4. Reconcile surviving player fleet vehicles & cargo with 06:00 snapshot (zero duplication!)
        List<Entity> loadedEntities = new ArrayList<>();
        for (Entity x : ow.getAllEntities()) loadedEntities.add(x);
        for (Entity e : loadedEntities) {
            if (!PlayerFleetService.isPlayerFleetVehicleCandidate(e)) continue;
            LogisticsStore.PlayerFleetVehicleRecord dawnRec = curStore.getFleetVehicle(e.getUUID());
            if (dawnRec == null) {
                // Spawned post-dawn -> discard cleanly
                for (Entity pass : new ArrayList<>(e.getPassengers())) {
                    pass.stopRiding();
                }
                e.discard();
            } else {
                // Existed at dawn -> restore exact 06:00 bed crates and strip any post-dawn heavy crates from container slots
                if (e instanceof VehicleEntity ve) {
                    for (int i = 0; i < ve.getContainerSize(); i++) {
                        if (VehicleHooks.isHeavyCrateStack(ve.getItem(i))) {
                            ve.setItem(i, net.minecraft.world.item.ItemStack.EMPTY);
                        }
                    }
                }
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, e, dawnRec.bedCrates);
            }
        }

        // 4b. Prune fleet vehicles destroyed post-dawn or missing in pre-rollback entity-loaded chunks (keep moved unloaded survivors!)
        for (UUID deadId : data.consumePostDawnDestroyedFleet()) {
            curStore.removeFleetVehicle(deadId);
        }
        for (LogisticsStore.PlayerFleetVehicleRecord fv : new ArrayList<>(curStore.allFleetVehicles())) {
            double[] preCoords = preRollbackFleetCoords.get(fv.vehicleUuid);
            if (preCoords == null) {
                curStore.removeFleetVehicle(fv.vehicleUuid);
                continue;
            }
            int cx = ((int) Math.floor(preCoords[0])) >> 4;
            int cz = ((int) Math.floor(preCoords[1])) >> 4;
            if (!ow.areEntitiesLoaded(ChunkPos.asLong(cx, cz))) {
                // Keep moved/unloaded survivor AND retain preRollbackCoords so subsequent core_zero checks still see the unloaded chunk
                fv.lastX = preCoords[0];
                fv.lastZ = preCoords[1];
                continue;
            }
            Entity existing = ow.getEntity(fv.vehicleUuid);
            if (existing == null || !existing.isAlive() || (existing instanceof VehicleEntity ve && ve.isWreck())) {
                curStore.removeFleetVehicle(fv.vehicleUuid);
            }
        }

        // 5. Re-stamp 06:00 ground crates & outpost pad blocks (loading full dynamic pad chunk span) and sync carry states
        for (LogisticsStore.GroundCrateRecord gc : curStore.allGroundCrates()) {
            BlockPos pos = new BlockPos(gc.x(), gc.y(), gc.z());
            ow.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            PhysicalCargoCarryService.placeCrateBlockInWorld(
                    ow, data, pos, gc.crateId(), gc.tier(), gc.alloyYield(), gc.sourceOutpostId(), gc.createdDay()
            );
        }
        int padMaxSlots = StarfallConfig.get().logistics().outpostPadMaxCrates();
        int padMaxDz = Math.max(0, ((padMaxSlots - 1) / 3) - 1);
        for (LogisticsStore.OutpostLogisticsState op : curStore.allOutposts()) {
            for (int dx = -1; dx <= 1; dx += 2) {
                for (int dz = -1; dz <= padMaxDz; dz += Math.max(1, padMaxDz + 1)) {
                    ow.getChunk((op.padX + dx) >> 4, (op.padZ + dz) >> 4);
                }
            }
            ow.getChunk(op.padX >> 4, op.padZ >> 4);
            syncOutpostPadBlocks(ow, data, op);
        }
        LogisticsStore.HqLogisticsState restoredHq = curStore.getHq();
        for (int dx = -1; dx <= 1; dx += 2) {
            for (int dz = -1; dz <= 1; dz += 2) {
                ow.getChunk((restoredHq.dockPadX + dx) >> 4, (restoredHq.dockPadZ + dz) >> 4);
            }
        }
        ow.getChunk(restoredHq.dockPadX >> 4, restoredHq.dockPadZ >> 4);
        syncHqUpkeepPadBlocks(ow, data);
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            var carry = curStore.getCarriedCrate(sp.getUUID());
            PhysicalCargoCarryService.syncPlayerCarryToClients(sp, carry);
        }
        CONVOY_LAST_OBSTACLE_XZ.clear();
        CONVOY_SPLINE_CACHE.clear();
        CONVOY_MANEUVER_CACHE.clear();
        CONVOY_HQ_DYNAMIC_BLOCKS.clear();
        CONVOY_LATERAL_OFFSET.clear();
        PENDING_MATERIALIZED_OUTPOSTS.clear();
        lastHqDispatchGameTime = -9999L;
        bumpRoadGraphRevision();
        data.setDirty();
    }

    private static boolean isRoadSurfaceBlock(BlockState bs) {
        if (bs == null || bs.isAir()) return false;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(bs.getBlock());
        return key != null && ROAD_SURFACE_PATHS.contains(key.getPath());
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static void rebindLoadedEntities(ServerLevel ow, LogisticsStore store) {
        Map<String, List<Entity>> byTag = new HashMap<>();
        for (Entity e : ow.getAllEntities()) {
            if (!e.isAlive()) continue;
            if (e.getTags().contains(TAG_CONVOY_UNIT) || e.getTags().contains(TAG_CONVOY_CREW)) {
                String cid = extractConvoyTagId(e);
                if (cid != null) {
                    byTag.computeIfAbsent(cid, k -> new ArrayList<>()).add(e);
                }
            }
        }
        for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
            List<Entity> group = byTag.getOrDefault(m.convoyId, List.of());
            Entity veh = null;
            Entity drv = null;
            Entity ldr = null;
            for (Entity e : group) {
                if (e.getTags().contains(TAG_CONVOY_UNIT) && veh == null) {
                    veh = e;
                } else if (e.getTags().contains(TAG_CONVOY_DRIVER) && drv == null) {
                    drv = e;
                } else if (e.getTags().contains(TAG_CONVOY_LOADER) && ldr == null) {
                    ldr = e;
                } else {
                    e.discard();
                }
            }
            if (veh != null && m.state != LogisticsStore.ConvoyFsmState.IDLE_HQ) {
                m.vehicleUuid = veh.getUUID().toString();
                m.virtualMode = false;
                VEHICLE_TO_CONVOY.put(veh.getUUID(), m.convoyId);
                if (veh instanceof VehicleEntity ve) {
                    ve.setEntityIndexOverride(CONVOY_SEAT_OVERRIDE);
                }
                markConvoyControlled(veh, true);
                ensureCrewMounted(ow, m, veh, drv, ldr, m.state != LogisticsStore.ConvoyFsmState.DWELL_TRANSFER);
                PhysicalCargoCarryService.setTruckBedCrates(ow, CampaignSavedData.get(ow), veh, m.cargo);
            } else {
                if (veh != null) veh.discard();
                if (drv != null) drv.discard();
                if (ldr != null) ldr.discard();
                m.vehicleUuid = "";
                m.driverUuid = "";
                m.loaderUuid = "";
                m.virtualMode = true;
            }
        }
    }

    private static void applyKinematicsToEntity(ServerLevel ow, Entity veh, LogisticsStore.ConvoyMissionRecord m, boolean reverse) {
        veh.setNoGravity(true);
        markConvoyControlled(veh, true);
        m.reversing = reverse && Math.abs(m.currentSpeed) > 0.01;
        veh.setPos(m.x, m.y, m.z);
        veh.setYRot((float) m.headingYaw);
        float targetPitch = 0.0f;
        if (Math.abs(m.currentSpeed) > 0.02) {
            double rad = Math.toRadians(m.headingYaw);
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double rx = -fwdZ;
            double rz = fwdX;
            double flY = scanColumnSupportY(ow, net.minecraft.util.Mth.floor(m.x + fwdX * 1.15 - rx * 0.70), net.minecraft.util.Mth.floor(m.z + fwdZ * 1.15 - rz * 0.70), m.y);
            double frY = scanColumnSupportY(ow, net.minecraft.util.Mth.floor(m.x + fwdX * 1.15 + rx * 0.70), net.minecraft.util.Mth.floor(m.z + fwdZ * 1.15 + rz * 0.70), m.y);
            double rlY = scanColumnSupportY(ow, net.minecraft.util.Mth.floor(m.x - fwdX * 1.15 - rx * 0.70), net.minecraft.util.Mth.floor(m.z - fwdZ * 1.15 - rz * 0.70), m.y);
            double rrY = scanColumnSupportY(ow, net.minecraft.util.Mth.floor(m.x - fwdX * 1.15 + rx * 0.70), net.minecraft.util.Mth.floor(m.z - fwdZ * 1.15 + rz * 0.70), m.y);
            double frontY = 0.5 * (flY + frY);
            double rearY = 0.5 * (rlY + rrY);
            // Only tilt on gentle continuous ramps (never wheelie on ledges/curbs!) + correct SuperbWarfare pitch sign
            if (Math.abs(frontY - rearY) <= 0.85 && Math.abs(frontY - m.y) <= 1.2 && Math.abs(rearY - m.y) <= 1.2) {
                targetPitch = (float) Math.max(-7.0, Math.min(7.0, Math.toDegrees(Math.atan2(frontY - rearY, 2.3))));
            }
            float prev = veh.getXRot();
            veh.setXRot(prev + 0.25f * (targetPitch - prev));
        } else {
            // Parked / queued / halted: always 100% flat!
            veh.setXRot(0.0f);
        }
        veh.setDeltaMovement(0.0, 0.0, 0.0);
        veh.setOnGround(true);
        veh.fallDistance = 0.0f;
        if (veh instanceof VehicleEntity ve) {
            if (Math.abs(m.currentSpeed) > 0.01) {
                float wheelDelta = (float) ((reverse ? -m.currentSpeed : m.currentSpeed) * 0.42);
                ve.setLeftWheelRot(ve.getLeftWheelRot() + wheelDelta);
                ve.setRightWheelRot(ve.getRightWheelRot() + wheelDelta);
            }
            ve.setRudderRot((float) (m.steerAngleDeg / 28.0));
        }
    }

    private static void moveNpcToward(Entity npc, double tx, double ty, double tz, double speed) {
        double dx = tx - npc.getX();
        double dz = tz - npc.getZ();
        double dist = Math.hypot(dx, dz);
        if (dist <= 0.05) {
            npc.setPos(npc.getX(), ty, npc.getZ());
            return;
        }
        double step = Math.min(speed, dist);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        npc.setPos(npc.getX() + (dx / dist) * step, ty, npc.getZ() + (dz / dist) * step);
        npc.setYRot(yaw);
        npc.setYHeadRot(yaw);
    }

    public static double stepSmoothSupportY(ServerLevel ow, double x, double z, double headingYaw, double curY) {
        double target = resolveVehicleSupportY(ow, x, z, headingYaw, curY);
        if (Math.abs(target - curY) > 2.5) {
            return target;
        }
        if (target > curY) {
            // Smooth climb <= 0.16 blocks/tick (< 0.20 so FCP VehicleGroundContactMixin.fcp$easeStep never triggers)
            return curY + Math.min(0.16, target - curY);
        }
        return Math.max(target, curY - 0.35);
    }

    public static double resolveVehicleSupportY(ServerLevel ow, double x, double z, double headingYaw, double refY) {
        double rad = Math.toRadians(headingYaw);
        double fx = -Math.sin(rad);
        double fz = Math.cos(rad);
        double rx = -fz;
        double rz = fx;
        double[][] samples = {
                {x, z},
                {x + fx * 1.15 - rx * 0.70, z + fz * 1.15 - rz * 0.70},
                {x + fx * 1.15 + rx * 0.70, z + fz * 1.15 + rz * 0.70},
                {x - fx * 1.15 - rx * 0.70, z - fz * 1.15 - rz * 0.70},
                {x - fx * 1.15 + rx * 0.70, z - fz * 1.15 + rz * 0.70}
        };
        double best = Double.NaN;
        for (double[] s : samples) {
            int bx = net.minecraft.util.Mth.floor(s[0]);
            int bz = net.minecraft.util.Mth.floor(s[1]);
            if (!ow.areEntitiesLoaded(ChunkPos.asLong(bx >> 4, bz >> 4))) continue;
            double sy = scanColumnSupportY(ow, bx, bz, refY, refY + 1.5);
            if (sy >= refY - 2.5 && sy <= refY + 1.5) {
                if (Double.isNaN(best) || sy > best) {
                    best = sy;
                }
            }
        }
        return Double.isNaN(best) ? refY : best;
    }

    public static double scanColumnSupportY(ServerLevel ow, int bx, int bz, double refY) {
        return scanColumnSupportY(ow, bx, bz, refY, Double.POSITIVE_INFINITY);
    }

    private static double scanColumnSupportY(ServerLevel ow, int bx, int bz, double refY, double maxTopY) {
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(bx >> 4, bz >> 4))) {
            return refY;
        }
        int startY = Math.min(ow.getMaxBuildHeight() - 3, net.minecraft.util.Mth.floor(refY) + 3);
        int endY = Math.max(48, net.minecraft.util.Mth.floor(refY) - 5);
        for (int y = startY; y >= endY; y--) {
            BlockPos p = new BlockPos(bx, y, bz);
            BlockState bs = ow.getBlockState(p);
            if (bs.isAir() || bs.liquid() || isFriendlyForceField(bs, p)) continue;
            var shape = bs.getCollisionShape(ow, p);
            if (shape.isEmpty()) continue;
            double top = y + shape.max(net.minecraft.core.Direction.Axis.Y);
            if (top > maxTopY) continue;
            // Require clear 2-block headroom above support top (avoids landing on roofs/gates)
            if (hasCeilingClearance(ow, bx, y + 1, bz)) {
                return top;
            }
        }
        // Fallback once to heightmap if outside local window (deepened to skip 6-block MFFS gate curtains)
        int hm = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz);
        for (int y = hm; y >= Math.max(48, hm - 10); y--) {
            BlockPos p = new BlockPos(bx, y, bz);
            BlockState bs = ow.getBlockState(p);
            if (bs.isAir() || bs.liquid() || isFriendlyForceField(bs, p)) continue;
            var shape = bs.getCollisionShape(ow, p);
            if (!shape.isEmpty()) {
                return y + shape.max(net.minecraft.core.Direction.Axis.Y);
            }
        }
        return refY;
    }

    private static boolean hasCeilingClearance(ServerLevel ow, int bx, int startY, int bz) {
        for (int dy = 0; dy <= 1; dy++) {
            BlockPos cp = new BlockPos(bx, startY + dy, bz);
            BlockState cs = ow.getBlockState(cp);
            if (cs.isAir() || cs.canBeReplaced() || cs.liquid() || isFriendlyForceField(cs, cp)) continue;
            var shape = cs.getCollisionShape(ow, cp);
            if (!shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) > 0.25) {
                return false;
            }
        }
        return true;
    }

    private static double[] getStationBayCoords(LogisticsStore store, LogisticsStore.ConvoyMissionRecord m) {
        if (m.returnLeg) {
            LogisticsStore.HqLogisticsState hq = store.getHq();
            return new double[]{hq.dockBayX, hq.dockBayY, hq.dockBayZ, hq.dockYaw};
        }
        LogisticsStore.OutpostLogisticsState op = store.getOutpost(m.targetOutpostId);
        if (op != null) {
            return new double[]{op.bayX, op.bayY, op.bayZ, op.bayYaw};
        }
        return new double[]{m.x, m.y, m.z, m.headingYaw};
    }

    public static boolean isInsideHqBounds(StructureRegistry reg, double x, double z) {
        StructureRegistry.HqCompoundState hqs = reg != null ? reg.getHqState() : null;
        if (hqs == null) return false;
        if (x < hqs.minX() || x > hqs.maxX() || z < hqs.minZ() || z > hqs.maxZ()) return false;
        List<int[]> hull = hqs.hullVertices();
        if (hull != null && hull.size() >= 3) {
            return com.starfall.bastion.warfront.WarfrontDirectorLogic.pointInPolygonXZ(x, z, hull);
        }
        return true;
    }

    private static Entity resolveEntity(ServerLevel ow, String uuidStr) {
        if (uuidStr == null || uuidStr.isBlank()) return null;
        try {
            return ow.getEntity(UUID.fromString(uuidStr));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String extractConvoyTagId(Entity e) {
        for (String tag : e.getTags()) {
            if (tag.startsWith(TAG_CONVOY_ID_PREFIX)) {
                return tag.substring(TAG_CONVOY_ID_PREFIX.length());
            }
        }
        return null;
    }
}
