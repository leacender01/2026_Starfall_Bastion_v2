package com.starfall.bastion.building;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.ConstructionConfig;
import com.starfall.bastion.construction.ConstructionLedgerLogic;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.construction.HeavyCrateDeploymentService;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runtime coordinator for background terrain/layout planning, sliced < 3ms/tick construction,
 * proximity-based seamless world streaming, and slot upgrades (Phase 1 instant + Phase 2 progressive hook).
 */
public final class BuildingEngineManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallBuilding");
    private static final SlicedBuildScheduler SCHEDULER = new SlicedBuildScheduler();
    private static final Map<String, List<ChunkSectionBatchWriter.BlockEdit>> PROGRESSIVE_PENDING = new ConcurrentHashMap<>();
    private static final AtomicLong PLAN_GENERATION = new AtomicLong(0L);
    private static volatile ExecutorService BG_PLANNER = newPlannerExecutor();
    private static int streamTickCounter = 0;

    private BuildingEngineManager() {}

    private static ExecutorService newPlannerExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Starfall-LayoutPlanner");
            t.setDaemon(true);
            return t;
        });
    }

    public static SlicedBuildScheduler getScheduler() {
        return SCHEDULER;
    }

    public static void ensureBlueprintsLoaded() {
        if (NbtBlueprintCache.isEmpty() || BlueprintManifest.get().blueprintsRoot() == null) {
            Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
            NbtBlueprintCache.reload(cfgDir);
        }
    }

    public static TerrainGrid createBackgroundTerrainGrid(ServerLevel level) {
        ChunkGenerator gen = level.getChunkSource().getGenerator();
        RandomState rs = level.getChunkSource().randomState();
        int seaLevel = gen.getSeaLevel();
        int minBuild = level.getMinBuildHeight();
        Map<Long, TerrainGrid.ColumnSample> cache = new ConcurrentHashMap<>();
        return (x, z) -> {
            // 2x2 lattice snap halves hillside slope error vs 4x4 while staying thread-safe and fast
            int sx = x & ~1;
            int sz = z & ~1;
            long key = (((long) sx) << 32) | (sz & 0xFFFFFFFFL);
            return cache.computeIfAbsent(key, k -> {
                int oceanFloor = Math.max(minBuild + 1, gen.getBaseHeight(sx, sz, Heightmap.Types.OCEAN_FLOOR_WG, level, rs));
                boolean isWater = oceanFloor < seaLevel;
                int surfY = isWater ? seaLevel : oceanFloor;
                String surfBlock = "minecraft:grass_block";
                if (!isWater) {
                    try {
                        var biomeHolder = gen.getBiomeSource().getNoiseBiome(sx >> 2, surfY >> 2, sz >> 2, rs.sampler());
                        var bKeyOpt = biomeHolder.unwrapKey();
                        if (bKeyOpt.isPresent()) {
                            String bPath = bKeyOpt.get().location().getPath();
                            if (bPath.contains("badlands") || bPath.contains("mesa")) {
                                surfBlock = "minecraft:red_sand";
                            } else if (bPath.contains("desert") || bPath.contains("beach")) {
                                surfBlock = "minecraft:sand";
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return new TerrainGrid.ColumnSample(surfY, isWater, oceanFloor, surfBlock);
            });
        };
    }

    public static void onServerStarted(ServerStartedEvent event) {
        SCHEDULER.clear();
        PROGRESSIVE_PENDING.clear();
        streamTickCounter = 0;
        if (BG_PLANNER.isShutdown()) {
            BG_PLANNER = newPlannerExecutor();
        }
        ensureBlueprintsLoaded();

        MinecraftServer server = event.getServer();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        BuildingConfig cfg = StarfallConfig.get().buildings();

        DawnStructureRestoreService.seedFromSavedData(ow, data);

        // Resume interrupted DawnRestore first if server stopped mid-rollback
        if (data.getPendingDawnRestoreDay() > 0) {
            DawnStructureRestoreService.resumePendingRestore(server, data);
        }

        // Resume interrupted initial async planning OR HQ build after cold restart (NEVER during STAGING or pending DAWN_RESTORE)
        StructureRegistry.HqCompoundState hqState = reg.getHqState();
        if (data.getPendingDawnRestoreDay() > 0) {
            // Wait for DAWN_RESTORE to finish; WarfrontManager.restoreDawn handles post-restore outpost sync.
        } else if (shouldResumeInitialPlanning(data.getPhase(), hqState, data.getHqAnchor(), data.getCitadelAnchor())) {
            beginInitialCampaignBuild(server, data);
        } else if (hqState != null && !hqState.hqBuildComplete()) {
            enqueuePendingFromRegistry(server, ow, data, cfg, true);
        } else {
            // Also resume any interrupted INSTANT_SLICED slot or road upgrades WITH proper clearing
            for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
                if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                        && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION
                        && e.constructionMode() == StructureRegistry.ConstructionMode.INSTANT_SLICED) {
                    List<ChunkSectionBatchWriter.BlockEdit> edits = rebuildSlotEdits(e, cfg);
                    reg.register(e.withProgress(0, Math.max(1, edits.size()), StructureRegistry.BuildState.UNDER_CONSTRUCTION, false, e.tier()));
                    SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                            "resume_upgrade_" + e.slotId() + "_t" + e.targetTier(),
                            SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                            e.id(),
                            edits,
                            () -> {
                                StructureEntryMarkComplete(reg, e.id());
                                if ("command_hub".equals(e.slotId()) && reg.getHqState() != null) {
                                    var hqs = reg.getHqState();
                                    ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
                                }
                                data.setDirty();
                            }
                    ));
                } else if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT
                        && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                    RoadNetworkPlanner.RoadSegmentSpec spec = new RoadNetworkPlanner.RoadSegmentSpec(
                            e.id(), e.targetTier(), e.roadWidth(), e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ(),
                            0.0, true, e.roadCenterline()
                    );
                    List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandProceduralBlocks(
                            RoadNetworkPlanner.rasterizeSegment(spec, cfg, createBackgroundTerrainGrid(ow)), cfg
                    );
                    SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                            "resume_road_upgrade_" + e.id(),
                            SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                            e.id(),
                            edits,
                            () -> {
                                StructureEntryMarkComplete(reg, e.id());
                                data.setDirty();
                            }
                    ));
                } else if ((e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)
                        && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                    List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>();
                    int floorY = Math.max(cfg.minWritableY(), e.originY());
                    int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                    int clearToY = e.maxY();
                    var airState = Blocks.AIR.defaultBlockState();
                    for (int y = clearFromY; y <= clearToY; y++) {
                        for (int z = e.minZ(); z <= e.maxZ(); z++) {
                            for (int x = e.minX(); x <= e.maxX(); x++) {
                                edits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, airState));
                            }
                        }
                    }
                    edits.addAll(buildExternalWithFoundationEdits(e, cfg, createBackgroundTerrainGrid(ow)));
                    edits.sort(java.util.Comparator
                            .comparingInt((ChunkSectionBatchWriter.BlockEdit ed) -> ed.x() >> 4)
                            .thenComparingInt(ed -> ed.z() >> 4)
                            .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));
                    reg.register(e.withProgress(0, Math.max(1, edits.size()),
                            StructureRegistry.BuildState.UNDER_CONSTRUCTION, false, e.tier()));
                    SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                            "resume_outpost_" + e.id(),
                            SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                            e.id(),
                            edits,
                            () -> {
                                StructureEntryMarkComplete(reg, e.id());
                                data.setDirty();
                            }
                    ));
                }
            }
        }
    }

    public static boolean shouldResumeInitialPlanning(
            CampaignPhase phase,
            StructureRegistry.HqCompoundState hqState,
            SiteAnchor hq,
            CitadelAnchor citadel
    ) {
        return phase != null && phase != CampaignPhase.STAGING
                && hqState == null && hq != null && citadel != null;
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        PLAN_GENERATION.incrementAndGet();
        SCHEDULER.clear();
        PROGRESSIVE_PENDING.clear();
        BG_PLANNER.shutdownNow();
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        BuildingConfig cfg = StarfallConfig.get().buildings();

        SCHEDULER.tick(ow, data, cfg);

        streamTickCounter++;
        if (streamTickCounter >= 20) {
            streamTickCounter = 0;
            streamNearbyPlannedStructures(server, ow, data, cfg);
        }
    }

    public static void beginInitialCampaignBuild(MinecraftServer server, CampaignSavedData data) {
        ensureBlueprintsLoaded();
        ServerLevel ow = server.overworld();
        SiteAnchor hq = data.getHqAnchor();
        CitadelAnchor citadel = data.getCitadelAnchor();
        if (hq == null || citadel == null) return;

        TerrainMode mode = data.getTerrainMode();
        long seed = ow.getSeed();
        BuildingConfig cfg = StarfallConfig.get().buildings();
        BlueprintManifest.Catalog catalog = BlueprintManifest.get();
        TerrainGrid bgGrid = createBackgroundTerrainGrid(ow);
        long genToken = PLAN_GENERATION.incrementAndGet();

        SCHEDULER.clear();
        if (BG_PLANNER.isShutdown()) {
            BG_PLANNER = newPlannerExecutor();
        }

        BG_PLANNER.submit(() -> {
            try {
                long t0 = System.currentTimeMillis();
                WorldLayoutPlanner.PlannedWorld world = WorldLayoutPlanner.planWorld(hq, citadel, mode, seed, cfg, catalog, bgGrid);
                LOGGER.info("[StarfallBuilding] Background planWorld ({}) finished in {}ms (externals={}, roadSegs={})",
                        mode.id(), System.currentTimeMillis() - t0, world.externalStructures().size(), world.roadSegments().size());
                server.execute(() -> {
                    try {
                        if (PLAN_GENERATION.get() != genToken) return;
                        registerAndEnqueuePlannedWorld(server, ow, data, world, cfg, catalog, bgGrid);
                    } catch (Throwable ex) {
                        LOGGER.error("[StarfallBuilding] Failed registering planned world on main thread", ex);
                    }
                });
            } catch (Throwable ex) {
                LOGGER.error("[StarfallBuilding] Background planWorld failed for mode=" + mode, ex);
            }
        });
    }

    private static void registerAndEnqueuePlannedWorld(
            MinecraftServer server,
            ServerLevel ow,
            CampaignSavedData data,
            WorldLayoutPlanner.PlannedWorld world,
            BuildingConfig cfg,
            BlueprintManifest.Catalog catalog,
            TerrainGrid grid
    ) {
        StructureRegistry reg = data.getStructureRegistry();
        reg.clear();

        CompoundLayoutPlanner.PlannedCompound hqc = world.hqCompound();
        int day = Math.max(0, data.getDayNumber());

        // Pre-sort procedural HQ blocks by chunk distance from HQ center so each tick touches minimal chunks (<3ms)
        List<ChunkSectionBatchWriter.BlockEdit> procEdits = NbtBlueprintCache.expandProceduralBlocks(hqc.proceduralBlocks(), cfg);
        int hqCx = hqc.hq().x() >> 4;
        int hqCz = hqc.hq().z() >> 4;
        procEdits = new ArrayList<>(procEdits);
        procEdits.sort(Comparator
                .comparingInt((ChunkSectionBatchWriter.BlockEdit e) -> {
                    int dx = (e.x() >> 4) - hqCx;
                    int dz = (e.z() >> 4) - hqCz;
                    return dx * dx + dz * dz;
                })
                .thenComparingInt(e -> e.x() >> 4)
                .thenComparingInt(e -> e.z() >> 4)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));

        int totalHqBlocks = procEdits.size();
        int maxProcY = hqc.baseY() + cfg.perimeterWall().wallHeightT1() + 2;
        for (ChunkSectionBatchWriter.BlockEdit pe : procEdits) {
            if (pe.y() > maxProcY) {
                maxProcY = pe.y();
            }
        }

        // Register perimeter entry
        reg.register(new StructureRegistry.StructureEntry(
                "hq_perimeter",
                StructureRegistry.StructureKind.HQ_PERIMETER,
                "procedural/hq_perimeter",
                "",
                1, 1,
                hqc.minX(), cfg.minWritableY(), hqc.minZ(), 0,
                hqc.minX(), cfg.minWritableY(), hqc.minZ(),
                hqc.maxX(), maxProcY, hqc.maxZ(),
                hqc.minX(), hqc.minZ(), hqc.maxX(), hqc.maxZ(),
                StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                StructureRegistry.ConstructionMode.INSTANT_SLICED,
                0, Math.max(1, procEdits.size()), false, day, List.of(), 0
        ));

        // Persist HQ interior trunks & slot spurs directly in StructureRegistry for 100% chunk-independent ConvoyRoadGraph routing
        for (CompoundLayoutPlanner.PlannedInternalRoad hqr : hqc.internalRoads()) {
            List<int[]> cl = hqr.centerline3D();
            if (cl == null || cl.size() < 2) continue;
            int rMinX = Integer.MAX_VALUE, rMinY = Integer.MAX_VALUE, rMinZ = Integer.MAX_VALUE;
            int rMaxX = Integer.MIN_VALUE, rMaxY = Integer.MIN_VALUE, rMaxZ = Integer.MIN_VALUE;
            int hw = Math.max(2, hqr.width() / 2);
            for (int[] pt : cl) {
                rMinX = Math.min(rMinX, pt[0] - hw);
                rMaxX = Math.max(rMaxX, pt[0] + hw);
                rMinY = Math.min(rMinY, pt[1]);
                rMaxY = Math.max(rMaxY, pt[1] + 6);
                rMinZ = Math.min(rMinZ, pt[2] - hw);
                rMaxZ = Math.max(rMaxZ, pt[2] + hw);
            }
            reg.register(new StructureRegistry.StructureEntry(
                    "hq_road:" + hqr.id(),
                    StructureRegistry.StructureKind.HQ_INTERNAL_ROAD,
                    hqr.isMain() ? "hq_road/main" : "hq_road/spur",
                    hqr.slotId() != null ? hqr.slotId() : "",
                    hqr.isMain() ? 2 : 1,
                    hqr.isMain() ? 2 : 1,
                    rMinX, Math.max(cfg.minWritableY(), rMinY), rMinZ, 0,
                    rMinX, Math.max(cfg.minWritableY(), rMinY), rMinZ,
                    rMaxX, rMaxY, rMaxZ,
                    rMinX, rMinZ, rMaxX, rMaxZ,
                    StructureRegistry.BuildState.COMPLETED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    cl.size(), cl.size(), true, day, cl, hqr.width()
            ));
        }

        // Enqueue HQ procedural perimeter/roads/grading first
        SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                "hq_perimeter_job",
                SlicedBuildScheduler.JobCategory.HQ_BUILD,
                "hq_perimeter",
                procEdits,
                () -> {
                    StructureEntryMarkComplete(reg, "hq_perimeter");
                    data.setDirty();
                }
        ));

        // Register & enqueue all 15 HQ slots
        for (CompoundLayoutPlanner.PlannedSlot slot : hqc.slots()) {
            BlueprintManifest.SlotDef sd = catalog.findSlot(slot.slotId());
            String tplId = sd != null ? sd.resolveTemplateForTier(slot.startTier()) : "base/command_hub_t0";
            BlueprintManifest.TemplateDef td = catalog.templates().get(tplId);
            int sx = td != null ? td.sizeX() : 21;
            int sy = td != null ? td.sizeY() : 12;
            int sz = td != null ? td.sizeZ() : 21;
            int gy = td != null ? td.groundY() : 0;

            Rotation rot = NbtBlueprintCache.toRotation(slot.rotation());
            int rotSx = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? sz : sx;
            int rotSz = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? sx : sz;
            int ox = slot.centerX() - rotSx / 2;
            int oz = slot.centerZ() - rotSz / 2;
            int oy = (slot.baseY() - 1) - gy;

            List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandTemplateToEdits(tplId, ox, oy, oz, slot.rotation(), cfg);
            totalHqBlocks += edits.size();

            String id = "slot:" + slot.slotId();
            reg.register(new StructureRegistry.StructureEntry(
                    id,
                    StructureRegistry.StructureKind.HQ_SLOT,
                    tplId,
                    slot.slotId(),
                    slot.startTier(), slot.startTier(),
                    ox, oy, oz, slot.rotation(),
                    Math.min(ox, slot.maxPadMinX()), Math.max(cfg.minWritableY(), oy), Math.min(oz, slot.maxPadMinZ()),
                    Math.max(ox + rotSx - 1, slot.maxPadMaxX()), oy + sy + 12, Math.max(oz + rotSz - 1, slot.maxPadMaxZ()),
                    slot.maxPadMinX(), slot.maxPadMinZ(), slot.maxPadMaxX(), slot.maxPadMaxZ(),
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, Math.max(1, edits.size()), false, day, List.of(), 0
            ));

            SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                    "job_" + id,
                    SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    id,
                    edits,
                    () -> {
                        StructureEntryMarkComplete(reg, id);
                        if ("command_hub".equals(slot.slotId())) {
                            ensureBastionCoreBlock(ow, hqc.hq());
                        }
                        data.setDirty();
                    }
            ));
        }

        // Register & enqueue 4 gates
        for (CompoundLayoutPlanner.PlannedGate g : hqc.gates()) {
            String tplId = "base/" + g.gateId() + "_t1";
            BlueprintManifest.TemplateDef td = catalog.templates().get(tplId);
            int sx = td != null ? td.sizeX() : 27;
            int sy = td != null ? td.sizeY() : 12;
            int sz = td != null ? td.sizeZ() : 17;
            int gy = td != null ? td.groundY() : 0;
            int ox = g.centerX() - sx / 2;
            int oz = g.centerZ() - sz / 2;
            int oy = (g.baseY() - 1) - gy;

            List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandTemplateToEdits(tplId, ox, oy, oz, 0, cfg);
            totalHqBlocks += edits.size();

            String id = "gate:" + g.gateId();
            reg.register(new StructureRegistry.StructureEntry(
                    id,
                    StructureRegistry.StructureKind.HQ_GATE,
                    tplId,
                    "",
                    1, 1,
                    ox, oy, oz, 0,
                    ox, Math.max(cfg.minWritableY(), oy), oz,
                    ox + sx - 1, oy + sy - 1, oz + sz - 1,
                    ox, oz, ox + sx - 1, oz + sz - 1,
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, Math.max(1, edits.size()), false, day, List.of(), 0
            ));

            SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                    "job_" + id,
                    SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    id,
                    edits,
                    () -> {
                        StructureEntryMarkComplete(reg, id);
                        data.setDirty();
                    }
            ));
        }

        // Register & enqueue corner bastions
        for (CompoundLayoutPlanner.PlannedBastion b : hqc.bastions()) {
            String tplId = "base/corner_bastion_t1";
            BlueprintManifest.TemplateDef td = catalog.templates().get(tplId);
            int sx = td != null ? td.sizeX() : 21;
            int sy = td != null ? td.sizeY() : 11;
            int sz = td != null ? td.sizeZ() : 21;
            int gy = td != null ? td.groundY() : 0;
            int ox = b.centerX() - sx / 2;
            int oz = b.centerZ() - sz / 2;
            int oy = (b.baseY() - 1) - gy;

            List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandTemplateToEdits(tplId, ox, oy, oz, b.rotation(), cfg);
            totalHqBlocks += edits.size();

            String id = "bastion:" + b.id();
            reg.register(new StructureRegistry.StructureEntry(
                    id,
                    StructureRegistry.StructureKind.HQ_BASTION,
                    tplId,
                    "",
                    1, 1,
                    ox, oy, oz, b.rotation(),
                    ox, Math.max(cfg.minWritableY(), oy), oz,
                    ox + sx - 1, oy + sy - 1, oz + sz - 1,
                    ox, oz, ox + sx - 1, oz + sz - 1,
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, Math.max(1, edits.size()), false, day, List.of(), 0
            ));

            SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                    "job_" + id,
                    SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    id,
                    edits,
                    () -> {
                        StructureEntryMarkComplete(reg, id);
                        data.setDirty();
                    }
            ));
        }

        // Register external structures (sea harbors, outposts, Citadel shell, POIs)
        for (WorldLayoutPlanner.WorldBlueprintPlacement p : world.externalStructures()) {
            StructureRegistry.StructureKind kind = StructureRegistry.StructureKind.valueOf(p.kind());
            int minY = Math.max(cfg.minWritableY(), p.originY());
            int maxY = p.originY() + p.sizeY() - 1;
            int extTier = resolveExternalBlueprintTier(catalog, p.blueprintId());
            List<ChunkSectionBatchWriter.BlockEdit> edits = p.immediateMaterialize()
                    ? NbtBlueprintCache.expandTemplateToEdits(p.blueprintId(), p.originX(), p.originY(), p.originZ(), p.rotation(), cfg)
                    : List.of();
            if (p.immediateMaterialize()) {
                totalHqBlocks += edits.size();
            }

            reg.register(new StructureRegistry.StructureEntry(
                    p.id(),
                    kind,
                    p.blueprintId(),
                    "",
                    extTier, extTier,
                    p.originX(), p.originY(), p.originZ(), p.rotation(),
                    p.originX(), minY, p.originZ(),
                    p.originX() + p.sizeX() - 1, maxY, p.originZ() + p.sizeZ() - 1,
                    p.originX(), p.originZ(), p.originX() + p.sizeX() - 1, p.originZ() + p.sizeZ() - 1,
                    p.immediateMaterialize() ? StructureRegistry.BuildState.UNDER_CONSTRUCTION : StructureRegistry.BuildState.PLANNED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, Math.max(1, edits.size()), false, day, List.of(), 0
            ));

            if (p.immediateMaterialize()) {
                SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                        "job_" + p.id(),
                        SlicedBuildScheduler.JobCategory.HQ_BUILD,
                        p.id(),
                        edits,
                        () -> {
                            StructureEntryMarkComplete(reg, p.id());
                            data.setDirty();
                        }
                ));
            }
        }

        // Register road segments starting at visual T1 (upgradable T1..T5 on preserved 9w/7w roadbeds)
        for (RoadNetworkPlanner.RoadSegmentSpec seg : world.roadSegments()) {
            List<ChunkSectionBatchWriter.BlockEdit> edits = seg.immediateMaterialize()
                    ? NbtBlueprintCache.expandProceduralBlocks(RoadNetworkPlanner.rasterizeSegment(seg, cfg, grid), cfg)
                    : List.of();
            if (seg.immediateMaterialize()) {
                totalHqBlocks += edits.size();
            }

            reg.register(new StructureRegistry.StructureEntry(
                    seg.id(),
                    StructureRegistry.StructureKind.ROAD_SEGMENT,
                    "road/tier_" + seg.roadTier(),
                    "",
                    seg.roadTier(), seg.roadTier(),
                    seg.minX(), seg.minY(), seg.minZ(), 0,
                    seg.minX(), Math.max(cfg.minWritableY(), seg.minY()), seg.minZ(),
                    seg.maxX(), seg.maxY(), seg.maxZ(),
                    seg.minX(), seg.minZ(), seg.maxX(), seg.maxZ(),
                    seg.immediateMaterialize() ? StructureRegistry.BuildState.UNDER_CONSTRUCTION : StructureRegistry.BuildState.PLANNED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, Math.max(1, edits.size()), false, day, seg.centerlineXZ(), seg.width()
            ));

            if (seg.immediateMaterialize()) {
                SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                        "job_" + seg.id(),
                        SlicedBuildScheduler.JobCategory.HQ_BUILD,
                        seg.id(),
                        edits,
                        () -> {
                            StructureEntryMarkComplete(reg, seg.id());
                            data.setDirty();
                        }
                ));
            }
        }

        reg.setHqState(new StructureRegistry.HqCompoundState(
                hqc.hq().x(), hqc.hq().y(), hqc.hq().z(),
                hqc.mode().id(), hqc.baseY(),
                hqc.minX(), hqc.minZ(), hqc.maxX(), hqc.maxZ(),
                hqc.sealCheck().sealed(),
                false,
                0,
                Math.max(1, totalHqBlocks),
                hqc.hullVertices()
        ));

        // Finalize marker job ensuring HQ completes cleanly even if trailing jobs were small
        SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                "hq_finalize_marker",
                SlicedBuildScheduler.JobCategory.HQ_BUILD,
                "hq_finalize",
                List.of(new ChunkSectionBatchWriter.BlockEdit(hqc.hq().x(), hqc.hq().y(), hqc.hq().z(), StarfallRegistry.BASTION_CORE.get().defaultBlockState())),
                () -> {
                    ensureBastionCoreBlock(ow, hqc.hq());
                    StructureRegistry.HqCompoundState cur = reg.getHqState();
                    if (cur != null) {
                        reg.setHqState(cur.withProgress(cur.totalHqBlocks(), cur.totalHqBlocks(), true));
                    }
                    data.setDirty();
                    CoreCampaignManager.broadcast(server, String.format(
                            "§a[基地落成] §f%s 曲線多邊形要塞、7核心槽(T0)、8外槽(T1)與出城主幹道已施工完畢！右鍵核心或輸入 §e/starfall core start §f啟動 Day 1。",
                            hqc.mode().zhLabel()
                    ));
                }
        ));

        data.setDirty();
    }

    private static void enqueuePendingFromRegistry(
            MinecraftServer server, ServerLevel ow, CampaignSavedData data, BuildingConfig cfg, boolean hqOnly
    ) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) return;

        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.materialized()) continue;
            if (isPlayerOrProgressiveEntry(e)) continue;
            if (hqOnly && (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                    || e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                    || e.kind() == StructureRegistry.StructureKind.POI)) {
                continue;
            }
            if (hqOnly && e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT
                    && e.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                continue;
            }
            enqueueSingleEntry(server, ow, data, e, SlicedBuildScheduler.JobCategory.HQ_BUILD, cfg);
        }

        if (hqOnly) {
            SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                    "hq_resume_finalize",
                    SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    "hq_finalize",
                    List.of(new ChunkSectionBatchWriter.BlockEdit(hqs.hqX(), hqs.hqY(), hqs.hqZ(), StarfallRegistry.BASTION_CORE.get().defaultBlockState())),
                    () -> {
                        ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
                        StructureRegistry.HqCompoundState cur = reg.getHqState();
                        if (cur != null) {
                            reg.setHqState(cur.withProgress(cur.totalHqBlocks(), cur.totalHqBlocks(), true));
                        }
                        data.setDirty();
                    }
            ));
        }
    }

    public static boolean isPlayerOrProgressiveEntry(StructureRegistry.StructureEntry e) {
        if (e == null) return true;
        return e.constructionMode() == StructureRegistry.ConstructionMode.PROGRESSIVE_SITE
                || e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                || e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD;
    }

    private static void streamNearbyPlannedStructures(
            MinecraftServer server, ServerLevel ow, CampaignSavedData data, BuildingConfig cfg
    ) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) return;
        List<double[]> positions = new ArrayList<>(players.size());
        for (ServerPlayer sp : players) {
            positions.add(new double[]{sp.getX(), sp.getZ()});
        }
        streamNearbyPlannedStructuresForPositions(server, ow, data, cfg, positions);
    }

    public static void streamNearbyPlannedStructuresForPositions(
            MinecraftServer server, ServerLevel ow, CampaignSavedData data, BuildingConfig cfg, List<double[]> playerPositions
    ) {
        if (playerPositions == null || playerPositions.isEmpty()) return;

        StructureRegistry reg = data.getStructureRegistry();
        double streamRadius = cfg.roads().streamRadiusChunks() * 16.0;
        TerrainGrid grid = null;

        for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
            if (e.materialized()) continue;
            if (isPlayerOrProgressiveEntry(e)) continue;
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    || e.kind() == StructureRegistry.StructureKind.HQ_GATE
                    || e.kind() == StructureRegistry.StructureKind.HQ_BASTION
                    || e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER
                    || e.kind() == StructureRegistry.StructureKind.HQ_INTERNAL_ROAD) {
                continue;
            }
            if (SCHEDULER.isQueuedOrActive(e.id())) continue;

            double cx = (e.minX() + e.maxX()) * 0.5;
            double cz = (e.minZ() + e.maxZ()) * 0.5;
            boolean near = false;
            for (double[] pos : playerPositions) {
                if (pos.length >= 2 && Math.hypot(pos[0] - cx, pos[1] - cz) <= streamRadius) {
                    near = true;
                    break;
                }
            }
            if (!near) continue;

            if (grid == null) {
                grid = createBackgroundTerrainGrid(ow);
            }
            enqueueSingleEntryWithGrid(server, ow, data, e, SlicedBuildScheduler.JobCategory.STREAM_BUILD, cfg, grid);
        }
    }

    public static void enqueueSingleEntry(
            MinecraftServer server,
            ServerLevel ow,
            CampaignSavedData data,
            StructureRegistry.StructureEntry e,
            SlicedBuildScheduler.JobCategory category,
            BuildingConfig cfg
    ) {
        enqueueSingleEntryWithGrid(server, ow, data, e, category, cfg, createBackgroundTerrainGrid(ow));
    }

    private static void enqueueSingleEntryWithGrid(
            MinecraftServer server,
            ServerLevel ow,
            CampaignSavedData data,
            StructureRegistry.StructureEntry e,
            SlicedBuildScheduler.JobCategory category,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        if (isPlayerOrProgressiveEntry(e)) return;
        StructureRegistry reg = data.getStructureRegistry();
        List<ChunkSectionBatchWriter.BlockEdit> edits;

        if (e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER) {
            StructureRegistry.HqCompoundState hqs = reg.getHqState();
            if (hqs == null) return;
            CompoundLayoutPlanner.PlannedCompound comp = CompoundLayoutPlanner.plan(
                    new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()),
                    hqs.terrainMode(),
                    ow.getSeed(),
                    cfg,
                    BlueprintManifest.get(),
                    grid
            );
            edits = NbtBlueprintCache.expandProceduralBlocks(comp.proceduralBlocks(), cfg);
        } else if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT) {
            int roadTier = e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION ? e.targetTier() : e.tier();
            RoadNetworkPlanner.RoadSegmentSpec spec = new RoadNetworkPlanner.RoadSegmentSpec(
                    e.id(), roadTier, e.roadWidth(), e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ(),
                    0.0, true, e.roadCenterline()
            );
            edits = NbtBlueprintCache.expandProceduralBlocks(RoadNetworkPlanner.rasterizeSegment(spec, cfg, grid), cfg);
        } else if (isExternalFoundationKind(e.kind())) {
            edits = buildExternalWithFoundationEdits(e, cfg, grid);
        } else {
            edits = NbtBlueprintCache.expandTemplateToEdits(e.blueprintId(), e.originX(), e.originY(), e.originZ(), e.rotation(), cfg);
        }

        reg.register(e.withProgress(0, Math.max(1, edits.size()), StructureRegistry.BuildState.UNDER_CONSTRUCTION, false, e.tier()));
        SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                "job_" + e.id(),
                category,
                e.id(),
                edits,
                () -> {
                    StructureEntryMarkComplete(reg, e.id());
                    if ("slot:command_hub".equals(e.id()) && reg.getHqState() != null) {
                        var hqs = reg.getHqState();
                        ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
                    }
                    data.setDirty();
                }
        ));
    }

        private static void StructureEntryMarkComplete(StructureRegistry reg, String id) {
        StructureRegistry.StructureEntry cur = reg.get(id);
        if (cur != null) {
            reg.register(cur.withProgress(cur.totalBlocks(), cur.totalBlocks(), StructureRegistry.BuildState.COMPLETED, true, cur.targetTier()));
            // Only true topology additions (MINE_SPUR_ROAD / HQ_SLOT) invalidate the convoy road graph;
            // ROAD_SEGMENT and OUTPOST_FRIENDLY topologies are registered on Day 1 to avoid mid-transit replan storms.
            if (cur.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                    || cur.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                SupplyConvoyManager.bumpRoadGraphRevision();
            }
            if (cur.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                SupplyConvoyManager.onFriendlyOutpostMaterialized(id);
            }
        }
    }

    public static String resolveSwappedOutpostBlueprint(
            String currentBlueprintId, int tier, boolean toFriendly, BlueprintManifest.Catalog catalog
    ) {
        java.util.Set<String> avail = (catalog != null && catalog.templates() != null)
                ? catalog.templates().keySet() : null;
        return com.starfall.bastion.warfront.WarfrontDirectorLogic.resolveSwappedOutpostBlueprint(
                currentBlueprintId, tier, toFriendly, avail
        );
    }

    public static boolean swapOutpostFactionBlueprint(
            MinecraftServer server,
            ServerLevel ow,
            CampaignSavedData data,
            String outpostId,
            StructureRegistry.StructureKind nextKind
    ) {
        if (data == null || outpostId == null || outpostId.isBlank()) return false;
        if (nextKind != StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                && nextKind != StructureRegistry.StructureKind.OUTPOST_ENEMY) {
            return false;
        }
        ensureBlueprintsLoaded();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry cur = reg.get(outpostId);
        if (cur == null) return false;

        boolean toFriendly = (nextKind == StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
        int tier = Math.max(1, Math.min(5, cur.tier()));
        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        String nextBp = resolveSwappedOutpostBlueprint(cur.blueprintId(), tier, toFriendly, cat);
        BlueprintManifest.TemplateDef nextTd = cat.templates().get(nextBp);
        int sy = nextTd != null ? nextTd.sizeY() : Math.max(14, cur.maxY() - cur.originY() + 1);
        int nextMaxY = Math.max(cur.maxY(), cur.originY() + sy - 1);

        SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, cur.id());
        SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.HQ_BUILD, cur.id());
        SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.STREAM_BUILD, cur.id());
        data.getFieldConstructionStore().clearGhostsForStructure(cur.id());

        boolean shouldRebuildNow = ow != null && (cur.materialized()
                || cur.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION);
        if (shouldRebuildNow) {
            BuildingConfig cfg = StarfallConfig.get().buildings();
            StructureRegistry.StructureEntry rebuilding = new StructureRegistry.StructureEntry(
                    cur.id(), nextKind, nextBp, cur.slotId(), tier, tier,
                    cur.originX(), cur.originY(), cur.originZ(), cur.rotation(),
                    cur.minX(), cur.minY(), cur.minZ(),
                    cur.maxX(), nextMaxY, cur.maxZ(),
                    cur.padMinX(), cur.padMinZ(), cur.padMaxX(), cur.padMaxZ(),
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, 1, false, cur.createdDay(), cur.roadCenterline(), cur.roadWidth()
            );
            List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>();
            int floorY = Math.max(cfg.minWritableY(), cur.originY());
            int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
            int clearToY = Math.max(cur.maxY(), cur.originY() + sy + 1);
            var airState = Blocks.AIR.defaultBlockState();
            for (int y = clearFromY; y <= clearToY; y++) {
                for (int z = cur.minZ(); z <= cur.maxZ(); z++) {
                    for (int x = cur.minX(); x <= cur.maxX(); x++) {
                        edits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, airState));
                    }
                }
            }
            edits.addAll(buildExternalWithFoundationEdits(
                    rebuilding, cfg, createBackgroundTerrainGrid(ow)
            ));
            edits.sort(java.util.Comparator
                    .comparingInt((ChunkSectionBatchWriter.BlockEdit ed) -> ed.x() >> 4)
                    .thenComparingInt(ed -> ed.z() >> 4)
                    .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));
            reg.register(rebuilding.withProgress(0, Math.max(1, edits.size()),
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION, false, tier));
            SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                    "swap_outpost_" + cur.id(),
                    SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                    cur.id(),
                    edits,
                    () -> {
                        StructureEntryMarkComplete(reg, cur.id());
                        data.setDirty();
                    }
            ));
        } else {
            reg.register(new StructureRegistry.StructureEntry(
                    cur.id(), nextKind, nextBp, cur.slotId(), tier, tier,
                    cur.originX(), cur.originY(), cur.originZ(), cur.rotation(),
                    cur.minX(), cur.minY(), cur.minZ(),
                    cur.maxX(), nextMaxY, cur.maxZ(),
                    cur.padMinX(), cur.padMinZ(), cur.padMaxX(), cur.padMaxZ(),
                    StructureRegistry.BuildState.PLANNED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    0, cur.totalBlocks(), false, cur.createdDay(), cur.roadCenterline(), cur.roadWidth()
            ));
        }
        data.setDirty();
        return true;
    }

    public static int resolveExternalBlueprintTier(BlueprintManifest.Catalog catalog, String blueprintId) {
        if (catalog != null && blueprintId != null) {
            BlueprintManifest.TemplateDef td = catalog.templates().get(blueprintId);
            if (td != null && td.tier() >= 1 && td.tier() <= 5) {
                return td.tier();
            }
        }
        return parseBlueprintTier(blueprintId);
    }

    public static int parseBlueprintTier(String blueprintId) {
        if (blueprintId == null || blueprintId.isBlank()) return 1;
        int idx = blueprintId.lastIndexOf("_t");
        if (idx >= 0 && idx + 2 < blueprintId.length()) {
            char c = blueprintId.charAt(idx + 2);
            if (c >= '1' && c <= '5') {
                return c - '0';
            }
        }
        return 1;
    }

    public static boolean isExternalFoundationKind(StructureRegistry.StructureKind kind) {
        return kind == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                || kind == StructureRegistry.StructureKind.OUTPOST_ENEMY
                || kind == StructureRegistry.StructureKind.CITADEL_SHELL
                || kind == StructureRegistry.StructureKind.POI;
    }

    public static List<ChunkSectionBatchWriter.BlockEdit> buildExternalWithFoundationEdits(
            StructureRegistry.StructureEntry e, BuildingConfig cfg, TerrainGrid grid
    ) {
        List<ChunkSectionBatchWriter.BlockEdit> tplEdits = NbtBlueprintCache.expandTemplateToEdits(
                e.blueprintId(), e.originX(), e.originY(), e.originZ(), e.rotation(), cfg
        );
        BlueprintManifest.TemplateDef td = BlueprintManifest.get().templates().get(e.blueprintId());
        int groundY = td != null ? td.groundY() : 0;
        boolean hasBasement = groundY > 0;
        int floorY = Math.max(cfg.minWritableY(), e.originY() + groundY);
        int subBaseY = Math.max(cfg.minWritableY(), e.originY());

        // Extract real bottom-layer non-air silhouette XZ mask (so circular/star outposts keep circular foundations, ZERO square slabs)
        java.util.Set<Long> solidMaskXZ = new java.util.HashSet<>();
        for (ChunkSectionBatchWriter.BlockEdit ed : tplEdits) {
            if (!ed.state().isAir() && !ed.state().is(Blocks.LIGHT) && ed.y() <= floorY + 2) {
                solidMaskXZ.add(encodeXZ(ed.x(), ed.z()));
            }
        }
        if (solidMaskXZ.isEmpty()) {
            for (int x = e.padMinX(); x <= e.padMaxX(); x++) {
                for (int z = e.padMinZ(); z <= e.padMaxZ(); z++) {
                    solidMaskXZ.add(encodeXZ(x, z));
                }
            }
        }

        int waterCols = 0;
        for (long k : solidMaskXZ) {
            if (grid.sample(decodeX(k), decodeZ(k)).isWater()) {
                waterCols++;
            }
        }
        boolean waterSite = waterCols >= Math.max(1, solidMaskXZ.size() * 0.35);

        Map<Long, ChunkSectionBatchWriter.BlockEdit> dedup = new LinkedHashMap<>();
        var air = Blocks.AIR.defaultBlockState();
        var stoneBrick = Blocks.STONE_BRICKS.defaultBlockState();
        var deepslate = NbtBlueprintCache.parseBlockSpec("create:cut_deepslate_bricks");
        var skyBrick = NbtBlueprintCache.parseBlockSpec("ae2:sky_stone_brick");
        var ironBlock = NbtBlueprintCache.parseBlockSpec("create:industrial_iron_block");
        var plating = NbtBlueprintCache.parseBlockSpec("factory_blocks:large_plating");
        var grassBlock = Blocks.GRASS_BLOCK.defaultBlockState();

        int centerX = (e.padMinX() + e.padMaxX()) / 2;
        int centerZ = (e.padMinZ() + e.padMaxZ()) / 2;
        int reachPad = waterSite ? 3 : 2;
        if (!hasBasement) {
            for (int x = e.padMinX() - reachPad; x <= e.padMaxX() + reachPad; x++) {
                for (int z = e.padMinZ() - reachPad; z <= e.padMaxZ() + reachPad; z++) {
                    boolean cardinalApproach = (Math.abs(x - centerX) <= 3 || Math.abs(z - centerZ) <= 3);
                    if (cardinalApproach && (waterSite || grid.sample(x, z).isWater())) {
                        solidMaskXZ.add(encodeXZ(x, z));
                    }
                }
            }
        }

        // Flush floorY threshold apron between any "road" socket NBT face and the exterior road approach endpoint
        java.util.Set<Long> apronMaskXZ = new java.util.HashSet<>();
        int apronSockWX = centerX;
        int apronSockWZ = centerZ;
        BlueprintManifest.SocketDef roadSock = WorldLayoutPlanner.findRoadSocket(td);
        if (roadSock != null && td != null) {
            int rotDeg = Math.round(e.rotation());
            boolean swapped = Math.floorMod(rotDeg, 180) == 90;
            int rotSx = swapped ? td.sizeZ() : td.sizeX();
            int rotSz = swapped ? td.sizeX() : td.sizeZ();
            int[] rXZ = WorldLayoutPlanner.rotateLocalXZ(roadSock.posX(), roadSock.posZ(), td.sizeX(), td.sizeZ(), rotDeg);
            int[] dir = WorldLayoutPlanner.rotatedFaceVec(roadSock.face(), rotDeg);
            apronSockWX = e.originX() + rXZ[0];
            apronSockWZ = e.originZ() + rXZ[1];
            int ax = dir[0] > 0 ? e.originX() + rotSx : (dir[0] < 0 ? e.originX() - 1 : apronSockWX);
            int az = dir[1] > 0 ? e.originZ() + rotSz : (dir[1] < 0 ? e.originZ() - 1 : apronSockWZ);
            int stepsForward = Math.max(0, (ax - apronSockWX) * dir[0] + (az - apronSockWZ) * dir[1]);
            int halfRoad = Math.max(2, (roadSock.width() + 1) / 2);
            for (int s = 0; s <= stepsForward; s++) {
                for (int lat = -halfRoad; lat <= halfRoad; lat++) {
                    int px = apronSockWX + dir[0] * s + (-dir[1]) * lat;
                    int pz = apronSockWZ + dir[1] * s + dir[0] * lat;
                    long pk = encodeXZ(px, pz);
                    if (!solidMaskXZ.contains(pk)) {
                        apronMaskXZ.add(pk);
                    }
                }
            }
        }

        int scanPad = waterSite ? 1 : 3;
        boolean addOutpostRing = !hasBasement && (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY);
        double baseR = Math.max(e.padMaxX() - e.padMinX(), e.padMaxZ() - e.padMinZ()) * 0.5;
        double ringOuterR = baseR + 7.5; // 31.5m for 49x49 outposts (diagonal corner 33.94m stays outside deck!)
        double taperOuterR = ringOuterR + 6.0; // 37.5m for 49x49 outposts (smooth 45-deg cutback/fill)
        var polishedDeepslate = Blocks.POLISHED_DEEPSLATE.defaultBlockState();

        int minScanX = Math.min(e.padMinX() - reachPad, e.padMinX() - scanPad);
        int maxScanX = Math.max(e.padMaxX() + reachPad, e.padMaxX() + scanPad);
        int minScanZ = Math.min(e.padMinZ() - reachPad, e.padMinZ() - scanPad);
        int maxScanZ = Math.max(e.padMaxZ() + reachPad, e.padMaxZ() + scanPad);
        if (addOutpostRing) {
            int rCeil = (int) Math.ceil(taperOuterR);
            minScanX = Math.min(minScanX, centerX - rCeil);
            maxScanX = Math.max(maxScanX, centerX + rCeil);
            minScanZ = Math.min(minScanZ, centerZ - rCeil);
            maxScanZ = Math.max(maxScanZ, centerZ + rCeil);
        }
        for (long ak : apronMaskXZ) {
            int ax = decodeX(ak);
            int az = decodeZ(ak);
            if (ax < minScanX) minScanX = ax;
            if (ax > maxScanX) maxScanX = ax;
            if (az < minScanZ) minScanZ = az;
            if (az > maxScanZ) maxScanZ = az;
        }
        for (int x = minScanX; x <= maxScanX; x++) {
            for (int z = minScanZ; z <= maxScanZ; z++) {
                long colKey = encodeXZ(x, z);
                boolean inside = solidMaskXZ.contains(colKey);
                boolean onRoadApron = !inside && apronMaskXZ.contains(colKey);
                double distCenter = Math.hypot(x - centerX, z - centerZ);
                boolean onOutpostRing = addOutpostRing && !inside && !onRoadApron && distCenter <= ringOuterR;
                boolean onOutpostTaper = addOutpostRing && !inside && !onRoadApron && !onOutpostRing && distCenter <= taperOuterR;
                int minRingDist = (inside || onRoadApron || onOutpostRing) ? 0 : 99;
                if (!inside && !onRoadApron && !onOutpostRing && !onOutpostTaper) {
                    for (int r = 1; r <= scanPad && minRingDist > r; r++) {
                        for (int dz = -r; dz <= r && minRingDist > r; dz++) {
                            for (int dx = -r; dx <= r; dx++) {
                                if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
                                if (solidMaskXZ.contains(encodeXZ(x + dx, z + dz))) {
                                    minRingDist = r;
                                    break;
                                }
                            }
                        }
                    }
                }
                if (!onRoadApron && !onOutpostRing && !onOutpostTaper && minRingDist > scanPad) continue;

                TerrainGrid.ColumnSample col = grid.sample(x, z);
                boolean isWaterCol = waterSite || col.isWater();
                boolean rim = inside && (!solidMaskXZ.contains(encodeXZ(x + 1, z))
                        || !solidMaskXZ.contains(encodeXZ(x - 1, z))
                        || !solidMaskXZ.contains(encodeXZ(x, z + 1))
                        || !solidMaskXZ.contains(encodeXZ(x, z - 1)));

                if (inside) {
                    if (isWaterCol && hasBasement) {
                        // Watertight submerged caisson hull for underwater/edge basement POIs (zero floor erasure)
                        dedup.put(BlockPos.asLong(x, subBaseY, z), new ChunkSectionBatchWriter.BlockEdit(x, subBaseY, z, ironBlock));
                        int hullBottom = Math.max(cfg.minWritableY(), subBaseY - 1);
                        dedup.put(BlockPos.asLong(x, hullBottom, z), new ChunkSectionBatchWriter.BlockEdit(x, hullBottom, z, plating));
                        if ((Math.floorMod(x, 6) == 0 && Math.floorMod(z, 6) == 0)
                                || (rim && (Math.floorMod(x + z, 7) == 0))) {
                            int seabed = Math.max(cfg.minWritableY(), col.floorY());
                            for (int py = seabed; py < hullBottom; py++) {
                                dedup.put(BlockPos.asLong(x, py, z), new ChunkSectionBatchWriter.BlockEdit(x, py, z, ironBlock));
                            }
                        }
                        if (rim) {
                            for (int py = subBaseY + 1; py <= floorY; py++) {
                                dedup.put(BlockPos.asLong(x, py, z), new ChunkSectionBatchWriter.BlockEdit(x, py, z, ironBlock));
                            }
                        }
                    } else if (isWaterCol) {
                        // Circular masked steel deck + spaced vertical steel piers down to seabed (>= 49)
                        dedup.put(BlockPos.asLong(x, floorY, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY, z, rim ? ironBlock : skyBrick));
                        dedup.put(BlockPos.asLong(x, floorY - 1, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY - 1, z, rim ? ironBlock : plating));
                        if ((Math.floorMod(x, 6) == 0 && Math.floorMod(z, 6) == 0)
                                || (rim && (Math.floorMod(x + z, 7) == 0))) {
                            int seabed = Math.max(cfg.minWritableY(), col.floorY());
                            for (int py = seabed; py < floorY - 1; py++) {
                                dedup.put(BlockPos.asLong(x, py, z), new ChunkSectionBatchWriter.BlockEdit(x, py, z, ironBlock));
                            }
                        }
                    } else if (hasBasement) {
                        int groundRef = col.surfaceY() - 2;
                        int fillLow = Math.max(cfg.minWritableY(), Math.min(groundRef, subBaseY - 2));
                        for (int y = fillLow; y <= subBaseY; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(
                                    x, y, z, (rim && subBaseY - groundRef >= 2) ? deepslate : stoneBrick
                            ));
                        }
                    } else {
                        int groundRef = col.surfaceY() - 2;
                        int fillLow = Math.max(cfg.minWritableY(), Math.min(groundRef, floorY - 2));
                        for (int y = fillLow; y < floorY; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(
                                    x, y, z, (rim && floorY - groundRef >= 2) ? deepslate : stoneBrick
                            ));
                        }
                        dedup.put(BlockPos.asLong(x, floorY, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY, z, skyBrick));
                    }
                    int clearStart = (hasBasement && (!isWaterCol || !rim))
                            ? Math.max(cfg.minCutY(), subBaseY + 1)
                            : Math.max(cfg.minCutY(), floorY + 1);
                    int tplHeight = td != null ? Math.max(14, td.sizeY() + 2) : 16;
                    int clearTop = Math.max(col.surfaceY() + 3, floorY + tplHeight);
                    for (int y = clearStart; y <= clearTop; y++) {
                        dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                    }
                } else if (onRoadApron) {
                    if (isWaterCol) {
                        dedup.put(BlockPos.asLong(x, floorY, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY, z, stoneBrick));
                        dedup.put(BlockPos.asLong(x, Math.max(cfg.minWritableY(), floorY - 1), z), new ChunkSectionBatchWriter.BlockEdit(
                                x, Math.max(cfg.minWritableY(), floorY - 1), z, plating));
                        if (Math.floorMod(x + z, 3) == 0 || Math.abs(x - apronSockWX) <= 1 || Math.abs(z - apronSockWZ) <= 1) {
                            int seabed = Math.max(cfg.minWritableY(), col.floorY());
                            for (int py = seabed; py < floorY - 1; py++) {
                                dedup.put(BlockPos.asLong(x, py, z), new ChunkSectionBatchWriter.BlockEdit(x, py, z, ironBlock));
                            }
                        }
                    } else {
                        int fillLow = Math.max(cfg.minWritableY(), Math.min(col.surfaceY() - 2, floorY - 3));
                        for (int y = fillLow; y <= floorY; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, stoneBrick));
                        }
                    }
                    int clearTop = Math.max(col.surfaceY() + 3, floorY + 7);
                    for (int y = Math.max(cfg.minCutY(), floorY + 1); y <= clearTop; y++) {
                        dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                    }
                } else if (onOutpostRing) {
                    if (isWaterCol) {
                        dedup.put(BlockPos.asLong(x, floorY, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY, z, stoneBrick));
                        dedup.put(BlockPos.asLong(x, Math.max(cfg.minWritableY(), floorY - 1), z), new ChunkSectionBatchWriter.BlockEdit(
                                x, Math.max(cfg.minWritableY(), floorY - 1), z, plating));
                        boolean outerRim = distCenter >= ringOuterR - 1.0;
                        if ((Math.floorMod(x, 5) == 0 && Math.floorMod(z, 5) == 0)
                                || (outerRim && Math.floorMod(x + z, 4) == 0)) {
                            int seabed = Math.max(cfg.minWritableY(), col.floorY());
                            for (int py = seabed; py < floorY - 1; py++) {
                                dedup.put(BlockPos.asLong(x, py, z), new ChunkSectionBatchWriter.BlockEdit(x, py, z, ironBlock));
                            }
                        }
                        int clearTop = floorY + 7;
                        for (int y = Math.max(cfg.minCutY(), floorY + 1); y <= clearTop; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                        }
                    } else {
                        boolean outerRim = distCenter >= ringOuterR - 1.0;
                        dedup.put(BlockPos.asLong(x, floorY, z), new ChunkSectionBatchWriter.BlockEdit(x, floorY, z, outerRim ? stoneBrick : polishedDeepslate));
                        int fillLow = Math.max(cfg.minWritableY(), Math.min(col.surfaceY() - 2, floorY - 3));
                        for (int y = fillLow; y < floorY; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, outerRim ? deepslate : stoneBrick));
                        }
                        int clearTop = Math.max(col.surfaceY() + 4, floorY + 8);
                        for (int y = Math.max(cfg.minCutY(), floorY + 1); y <= clearTop; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                        }
                    }
                } else if (onOutpostTaper) {
                    boolean onCardinalRoadEntrance = Math.abs(x - centerX) <= 8 || Math.abs(z - centerZ) <= 8;
                    if (!isWaterCol && !onCardinalRoadEntrance) {
                        int step = Math.max(1, (int) Math.ceil(distCenter - ringOuterR));
                        int surf = col.surfaceY() - 1;
                        int downY = floorY - step;
                        int upY = floorY + step;
                        if (downY > surf && downY >= cfg.minWritableY()) {
                            for (int y = Math.max(cfg.minWritableY(), surf); y < downY; y++) {
                                dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, stoneBrick));
                            }
                            dedup.put(BlockPos.asLong(x, downY, z), new ChunkSectionBatchWriter.BlockEdit(x, downY, z, step == 1 ? stoneBrick : grassBlock));
                        } else if (col.surfaceY() > upY + 1) {
                            if (upY >= cfg.minWritableY()) {
                                dedup.put(BlockPos.asLong(x, upY, z), new ChunkSectionBatchWriter.BlockEdit(x, upY, z, grassBlock));
                            }
                            int cutFrom = Math.max(cfg.minCutY(), upY + 1);
                            for (int y = cutFrom; y <= col.surfaceY() + 3; y++) {
                                dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                            }
                        }
                    }
                } else if (!isWaterCol) {
                    // Organic stepped skirt around dry-land silhouette (no harsh sheer box cliffs)
                    int stepY = Math.max(cfg.minWritableY(), floorY - minRingDist);
                    int surf = col.surfaceY() - 1;
                    if (stepY > surf) {
                        for (int y = Math.max(cfg.minWritableY(), surf); y <= stepY; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(
                                    x, y, z, y == stepY ? (minRingDist >= 2 ? grassBlock : stoneBrick) : stoneBrick
                            ));
                        }
                    } else if (surf > stepY + 2) {
                        int cutFrom = Math.max(cfg.minCutY(), stepY + 2);
                        for (int y = cutFrom; y <= surf + 3; y++) {
                            dedup.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, air));
                        }
                    }
                }
            }
        }
        // Stamp structure template directly over masked & grounded silhouette
        for (ChunkSectionBatchWriter.BlockEdit ed : tplEdits) {
            dedup.put(BlockPos.asLong(ed.x(), ed.y(), ed.z()), ed);
        }
        List<ChunkSectionBatchWriter.BlockEdit> out = new ArrayList<>(dedup.values());
        out.sort(Comparator
                .comparingInt((ChunkSectionBatchWriter.BlockEdit ed) -> ed.x() >> 4)
                .thenComparingInt(ed -> ed.z() >> 4)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));
        return out;
    }

    private static long encodeXZ(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int decodeX(long k) {
        return (int) (k >> 32);
    }

    private static int decodeZ(long k) {
        return (int) k;
    }

    public static CoreCampaignManager.ActionResult upgradeTarget(
            MinecraftServer server,
            String target,
            int targetTier,
            StructureRegistry.ConstructionMode mode
    ) {
        if ("roads".equalsIgnoreCase(target)) {
            return upgradeRoads(server, null, targetTier);
        }
        ServerLevel ow = server.overworld();
        StructureRegistry reg = CampaignSavedData.get(ow).getStructureRegistry();
        StructureRegistry.StructureEntry e = reg.get(target);
        if (e != null && e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT) {
            return upgradeRoads(server, e.id(), targetTier);
        }
        return upgradeSlot(server, target, targetTier, mode);
    }

    private static CoreCampaignManager.ActionResult upgradeRoads(
            MinecraftServer server,
            String singleRoadId,
            int targetTier
    ) {
        if (targetTier < 1 || targetTier > 5) {
            return new CoreCampaignManager.ActionResult(false, "道路造型階級須介於 1..5");
        }
        ensureBlueprintsLoaded();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        BuildingConfig cfg = StarfallConfig.get().buildings();
        TerrainGrid grid = createBackgroundTerrainGrid(ow);

        int upgradedMat = 0;
        int upgradedPlan = 0;
        String nextBp = "road/tier_" + targetTier;
        for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT))) {
            if (singleRoadId != null && !singleRoadId.equals(e.id())) continue;
            boolean inFlightNonMat = !e.materialized() && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION;
            SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, e.id());
            SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.HQ_BUILD, e.id());
            SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.STREAM_BUILD, e.id());
            if (e.materialized() || inFlightNonMat) {
                RoadNetworkPlanner.RoadSegmentSpec spec = new RoadNetworkPlanner.RoadSegmentSpec(
                        e.id(), targetTier, e.roadWidth(), e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ(),
                        0.0, true, e.roadCenterline()
                );
                List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandProceduralBlocks(
                        RoadNetworkPlanner.rasterizeSegment(spec, cfg, grid), cfg
                );
                reg.register(e.withBlueprintAndState(
                        nextBp, e.tier(), targetTier, e.originY(), e.minY(), e.maxY(),
                        StructureRegistry.BuildState.UNDER_CONSTRUCTION, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                        0, Math.max(1, edits.size()), e.materialized()
                ));
                SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                        "road_upgrade_" + e.id() + "_t" + targetTier,
                        SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                        e.id(),
                        edits,
                        () -> {
                            StructureEntryMarkComplete(reg, e.id());
                            data.setDirty();
                        }
                ));
                upgradedMat++;
            } else {
                reg.register(e.withBlueprintAndState(
                        nextBp, targetTier, targetTier, e.originY(), e.minY(), e.maxY(),
                        e.buildState(), e.constructionMode(),
                        e.placedBlocks(), e.totalBlocks(), false
                ));
                upgradedPlan++;
            }
        }
        if (upgradedMat == 0 && upgradedPlan == 0) {
            return new CoreCampaignManager.ActionResult(false, "找不到可升級的道路段落：" + (singleRoadId == null ? "roads" : singleRoadId));
        }
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已將道路 [%s] 升級至 T%d（即時重繪 %d 段，待流式預設 %d 段）。",
                singleRoadId == null ? "roads" : singleRoadId, targetTier, upgradedMat, upgradedPlan
        ));
    }

    public static CoreCampaignManager.ActionResult upgradeSlot(
            MinecraftServer server,
            String rawSlotId,
            int targetTier,
            StructureRegistry.ConstructionMode mode
    ) {
        final String slotId = (rawSlotId != null && rawSlotId.startsWith("slot:"))
                ? rawSlotId.substring(5)
                : rawSlotId;
        ensureBlueprintsLoaded();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry cur = reg.findBySlot(slotId);
        if (cur == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到基地槽位：" + slotId);
        }

        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        BlueprintManifest.SlotDef sd = cat.findSlot(slotId);
        if (sd == null) {
            return new CoreCampaignManager.ActionResult(false, "藍圖清單未定義槽位：" + slotId);
        }
        if (targetTier < sd.startTier() || targetTier > sd.maxTier()) {
            return new CoreCampaignManager.ActionResult(false, "槽位 " + slotId + " 階級須介於 " + sd.startTier() + ".." + sd.maxTier());
        }
        String nextTplId = sd.resolveTemplateForTier(targetTier);
        BlueprintManifest.TemplateDef nextDef = nextTplId != null ? cat.templates().get(nextTplId) : null;
        if (nextDef == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到目標階級藍圖：" + nextTplId);
        }

        BlueprintManifest.TemplateDef curDef = cat.templates().get(cur.blueprintId());
        int curGroundY = curDef != null ? curDef.groundY() : 0;
        int floorY = cur.originY() + curGroundY; // Exact world ground-deck Y invariant across T0..T5!
        int newOriginY = floorY - nextDef.groundY();

        BuildingConfig cfg = StarfallConfig.get().buildings();
        Rotation rot = NbtBlueprintCache.toRotation(cur.rotation());
        int rotSx = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? nextDef.sizeZ() : nextDef.sizeX();
        int rotSz = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? nextDef.sizeX() : nextDef.sizeZ();
        int slotCenterX = (cur.padMinX() + cur.padMaxX()) / 2;
        int slotCenterZ = (cur.padMinZ() + cur.padMaxZ()) / 2;
        int newOx = slotCenterX - rotSx / 2;
        int newOz = slotCenterZ - rotSz / 2;

        // Clear existing volume inside pad above minCutY=50 before stamping new tier
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>();
        int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
        int clearToY = Math.max(cur.maxY(), newOriginY + nextDef.sizeY() + 2);
        for (int y = clearFromY; y <= clearToY; y++) {
            for (int z = cur.padMinZ(); z <= cur.padMaxZ(); z++) {
                for (int x = cur.padMinX(); x <= cur.padMaxX(); x++) {
                    edits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                }
            }
        }
        edits.addAll(NbtBlueprintCache.expandTemplateToEdits(nextTplId, newOx, newOriginY, newOz, cur.rotation(), cfg));

        int newMinY = Math.max(cfg.minWritableY(), newOriginY);
        int newMaxY = newOriginY + nextDef.sizeY() - 1;
        StructureRegistry.StructureEntry updated = new StructureRegistry.StructureEntry(
                cur.id(), cur.kind(), nextTplId, cur.slotId(),
                cur.tier(), targetTier,
                newOx, newOriginY, newOz, cur.rotation(),
                Math.min(newOx, cur.padMinX()), newMinY, Math.min(newOz, cur.padMinZ()),
                Math.max(newOx + rotSx - 1, cur.padMaxX()), Math.max(cur.maxY(), newMaxY), Math.max(newOz + rotSz - 1, cur.padMaxZ()),
                cur.padMinX(), cur.padMinZ(), cur.padMaxX(), cur.padMaxZ(),
                StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                mode == null ? StructureRegistry.ConstructionMode.INSTANT_SLICED : mode,
                0, Math.max(1, edits.size()), false, cur.createdDay(), List.of(), 0
        );
        reg.register(updated);
        data.setDirty();

        SCHEDULER.cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, cur.id());
        if (mode == StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            PROGRESSIVE_PENDING.put(slotId, edits);
            return new CoreCampaignManager.ActionResult(true, String.format(
                    "槽位 %s 已進入漸進工地模式 (T%d -> T%d，共 %d 方塊待敲擊施工)。",
                    slotId, cur.tier(), targetTier, edits.size()
            ));
        }

        PROGRESSIVE_PENDING.remove(slotId);
        SCHEDULER.enqueue(new SlicedBuildScheduler.BuildJob(
                "upgrade_" + slotId + "_t" + targetTier,
                SlicedBuildScheduler.JobCategory.SLOT_UPGRADE,
                cur.id(),
                edits,
                () -> {
                    StructureEntryMarkComplete(reg, cur.id());
                    if ("command_hub".equals(slotId) && reg.getHqState() != null) {
                        var hqs = reg.getHqState();
                        ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
                    }
                    data.setDirty();
                }
        ));
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已排程槽位 %s 升級至 T%d (%s，%d 方塊分幀施工中)。",
                slotId, targetTier, nextTplId, edits.size()
        ));
    }

    public static void clearProgressiveSlots() {
        PROGRESSIVE_PENDING.clear();
    }

    /**
     * Phase 2 Builder/Repair Hammer entry point: advances a PROGRESSIVE_SITE slot by up to blockBudget blocks.
     */
    public static CoreCampaignManager.ActionResult advanceSlotConstruction(MinecraftServer server, String slotId, int blockBudget) {
        ensureBlueprintsLoaded();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry cur = reg.findBySlot(slotId);
        if (cur == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到槽位：" + slotId);
        }
        if (cur.buildState() == StructureRegistry.BuildState.COMPLETED) {
            PROGRESSIVE_PENDING.remove(slotId);
            return new CoreCampaignManager.ActionResult(true, "槽位 " + slotId + " 已完工。");
        }
        BuildingConfig cfg = StarfallConfig.get().buildings();
        List<ChunkSectionBatchWriter.BlockEdit> pending = PROGRESSIVE_PENDING.get(slotId);
        if (pending == null
                && cur.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION
                && cur.constructionMode() == StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            pending = rebuildSlotEdits(cur, cfg);
            PROGRESSIVE_PENDING.put(slotId, pending);
        }
        if (pending == null || cur.placedBlocks() >= pending.size()) {
            PROGRESSIVE_PENDING.remove(slotId);
            reg.advanceSlotProgress(slotId, cur.totalBlocks());
            data.setDirty();
            return new CoreCampaignManager.ActionResult(true, "槽位 " + slotId + " 已完工。");
        }

        int wrote = ChunkSectionBatchWriter.applyBatch(ow, pending, cur.placedBlocks(), Math.max(1, blockBudget), Long.MAX_VALUE, cfg);
        StructureRegistry.StructureEntry next = reg.advanceSlotProgress(slotId, wrote);
        if (next != null && next.buildState() == StructureRegistry.BuildState.COMPLETED) {
            PROGRESSIVE_PENDING.remove(slotId);
            if ("command_hub".equals(slotId) && reg.getHqState() != null) {
                var hqs = reg.getHqState();
                ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
            }
        }
        data.setDirty();
        int pct = next == null ? 100 : (int) Math.round(next.progressRatio() * 100.0);
        return new CoreCampaignManager.ActionResult(true, "槽位 " + slotId + " 施工推進 +" + wrote + " (" + pct + "%)");
    }

    /**
     * Phase 2 player-facing progressive slot upgrade with strict 3-resource ledger checks.
     */
    public static CoreCampaignManager.ActionResult beginProgressiveSlotUpgrade(
            MinecraftServer server,
            ServerPlayer player,
            String rawSlotId,
            int targetTier
    ) {
        if (player == null) {
            return new CoreCampaignManager.ActionResult(false, "需由玩家操作以核對背包精煉合金與帳本。");
        }
        final String slotId = (rawSlotId != null && rawSlotId.startsWith("slot:")) ? rawSlotId.substring(5) : rawSlotId;
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.StructureEntry cur = data.getStructureRegistry().findBySlot(slotId);
        if (cur == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到基地槽位：" + slotId);
        }
        if (cur.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
            return new CoreCampaignManager.ActionResult(false, "槽位 " + slotId + " 正在施工中，請使用建築槌繼續敲擊。");
        }
        if (targetTier <= cur.tier()) {
            return new CoreCampaignManager.ActionResult(false, "目標階級 T" + targetTier + " 須高於目前階級 T" + cur.tier() + "。");
        }
        ensureBlueprintsLoaded();
        BlueprintManifest.Catalog cat = BlueprintManifest.get();
        BlueprintManifest.SlotDef sd = cat.findSlot(slotId);
        if (sd == null) {
            return new CoreCampaignManager.ActionResult(false, "藍圖清單未定義槽位：" + slotId);
        }
        if (targetTier < sd.startTier() || targetTier > sd.maxTier()) {
            return new CoreCampaignManager.ActionResult(false, "槽位 " + slotId + " 階級須介於 " + sd.startTier() + ".." + sd.maxTier());
        }
        String nextTplId = sd.resolveTemplateForTier(targetTier);
        BlueprintManifest.TemplateDef nextDef = nextTplId != null ? cat.templates().get(nextTplId) : null;
        if (nextDef == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到目標階級藍圖：" + nextTplId);
        }
        ConstructionConfig.SlotCostConfig cost = StarfallConfig.get().construction().slotCostForTier(targetTier);
        if (!player.isCreative()) {
            var split = ConstructionLedgerLogic.planCreditSplit(
                    data.getLedger().getCredits(player.getUUID()),
                    data.getLedger().getTeamTreasuryCredits(),
                    cost.credits()
            );
            if (!split.affordable()) {
                return new CoreCampaignManager.ActionResult(false, "信用幣不足（需 " + cost.credits() + "，缺 " + split.shortfall() + "）。");
            }
            if (data.getLedger().getTeamTechCores() < cost.techCores()) {
                return new CoreCampaignManager.ActionResult(false, "團隊科技核心不足（需 " + cost.techCores() + "）。");
            }
            int alloyHave = countPlayerAlloy(player);
            if (alloyHave < cost.alloy()) {
                return new CoreCampaignManager.ActionResult(false, "背包實體精煉合金錠不足（需 " + cost.alloy() + "，持有 " + alloyHave + "）。");
            }
            ConstructionLedgerLogic.CreditSplitPlan creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(
                    data.getLedger(), player.getUUID(), cost.credits()
            );
            if (creditPlan == null) {
                return new CoreCampaignManager.ActionResult(false, "信用幣扣款失敗。");
            }
            if (cost.techCores() > 0 && !data.getLedger().spendTechCores(cost.techCores())) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player.getUUID(), creditPlan);
                return new CoreCampaignManager.ActionResult(false, "科技核心扣款失敗。");
            }
            if (cost.alloy() > 0 && !consumePlayerAlloy(player, cost.alloy())) {
                if (cost.techCores() > 0) data.getLedger().grantTechCores(cost.techCores());
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player.getUUID(), creditPlan);
                return new CoreCampaignManager.ActionResult(false, "精煉合金錠扣除失敗。");
            }
            data.setDirty();
        }
        return upgradeSlot(server, slotId, targetTier, StructureRegistry.ConstructionMode.PROGRESSIVE_SITE);
    }

    /**
     * Phase 2 Builder Hammer entry point: advances a field PROGRESSIVE_SITE (fort_frame / heavy wall).
     */
    public static CoreCampaignManager.ActionResult advanceFieldProgressiveSite(
            ServerLevel ow,
            CampaignSavedData data,
            String structureId,
            int blockBudget
    ) {
        return advanceFieldProgressiveSite(ow, data, structureId, blockBudget, null);
    }

    public static CoreCampaignManager.ActionResult advanceFieldProgressiveSite(
            ServerLevel ow,
            CampaignSavedData data,
            String structureId,
            int blockBudget,
            ServerPlayer striker
    ) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry cur = reg.get(structureId);
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.FieldSiteRecord site = store.getSite(structureId);
        if (cur == null || site == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到野外工地：" + structureId);
        }
        if (cur.buildState() == StructureRegistry.BuildState.COMPLETED) {
            return new CoreCampaignManager.ActionResult(true, "工事 " + structureId + " 已完工。");
        }
        BuildingConfig cfg = StarfallConfig.get().buildings();
        List<FieldConstructionStore.SavedBlock> planned = site.plannedBlocks();
        if (planned.isEmpty() || cur.placedBlocks() >= planned.size()) {
            StructureRegistry.StructureEntry doneEntry = reg.advanceEntryProgress(structureId, Math.max(1, cur.totalBlocks()));
            FieldConstructionStore.FieldSiteRecord doneSite = site.withCompletedTime(ow.getGameTime());
            store.putSite(doneSite);
            store.clearGhostsForStructure(structureId);
            if (doneEntry != null) {
                HeavyCrateDeploymentService.clearSiteMarkers(ow, doneEntry, doneSite, cfg);
                if ("PLAYER_EMPLACEMENT".equals(doneSite.kindName())) {
                    HeavyCrateDeploymentService.spawnBoundEmplacementOnCompletion(ow, data, doneSite, striker);
                }
            }
            data.setDirty();
            return new CoreCampaignManager.ActionResult(true, "工事 " + structureId + " 已完工！");
        }

        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(planned.size());
        for (FieldConstructionStore.SavedBlock sb : planned) {
            edits.add(new ChunkSectionBatchWriter.BlockEdit(sb.x(), sb.y(), sb.z(), NbtBlueprintCache.parseBlockSpec(sb.blockSpec())));
        }
        int wrote = ChunkSectionBatchWriter.applyBatch(ow, edits, cur.placedBlocks(), Math.max(1, blockBudget), Long.MAX_VALUE, cfg);
        StructureRegistry.StructureEntry next = reg.advanceEntryProgress(structureId, wrote);
        if (next != null && next.buildState() == StructureRegistry.BuildState.COMPLETED) {
            FieldConstructionStore.FieldSiteRecord doneSite = site.withCompletedTime(ow.getGameTime());
            store.putSite(doneSite);
            store.clearGhostsForStructure(structureId);
            HeavyCrateDeploymentService.clearSiteMarkers(ow, next, doneSite, cfg);
            if ("PLAYER_EMPLACEMENT".equals(doneSite.kindName())) {
                HeavyCrateDeploymentService.spawnBoundEmplacementOnCompletion(ow, data, doneSite, striker);
            }
            if (next.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                SupplyConvoyManager.bumpRoadGraphRevision();
            }
        }
        data.setDirty();
        int pct = next == null ? 100 : (int) Math.round(next.progressRatio() * 100.0);
        return new CoreCampaignManager.ActionResult(true, "工事推進 +" + wrote + " (" + pct + "%)");
    }

    public static int countPlayerAlloy(ServerPlayer player) {
        if (player == null) return 0;
        var item = StarfallRegistry.REFINED_ALLOY_INGOT.get();
        int sum = 0;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            var st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) {
                sum += st.getCount();
            }
        }
        return sum;
    }

    public static boolean consumePlayerAlloy(ServerPlayer player, int amount) {
        if (amount <= 0) return true;
        if (countPlayerAlloy(player) < amount) return false;
        var item = StarfallRegistry.REFINED_ALLOY_INGOT.get();
        int rem = amount;
        for (int i = 0; i < player.getInventory().getContainerSize() && rem > 0; i++) {
            var st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) {
                int take = Math.min(rem, st.getCount());
                st.shrink(take);
                rem -= take;
            }
        }
        player.getInventory().setChanged();
        return rem == 0;
    }

    public static List<ChunkSectionBatchWriter.BlockEdit> rebuildSlotEdits(
            StructureRegistry.StructureEntry cur, BuildingConfig cfg
    ) {
        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(cur.blueprintId());
        int groundY = def != null ? def.groundY() : 0;
        int sizeY = def != null ? def.sizeY() : Math.max(1, cur.maxY() - cur.originY() + 1);
        int floorY = cur.originY() + groundY;
        int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
        int clearToY = Math.max(cur.maxY(), cur.originY() + sizeY + 2);
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>();
        for (int y = clearFromY; y <= clearToY; y++) {
            for (int z = cur.padMinZ(); z <= cur.padMaxZ(); z++) {
                for (int x = cur.padMinX(); x <= cur.padMaxX(); x++) {
                    edits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                }
            }
        }
        edits.addAll(NbtBlueprintCache.expandTemplateToEdits(
                cur.blueprintId(), cur.originX(), cur.originY(), cur.originZ(), cur.rotation(), cfg
        ));
        return edits;
    }

    public static CoreCampaignManager.ActionResult materialize(MinecraftServer server, String target) {
        ensureBlueprintsLoaded();
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        BuildingConfig cfg = StarfallConfig.get().buildings();
        TerrainGrid grid = createBackgroundTerrainGrid(ow);

        int enqueued = 0;
        String resolvedTargetId = null;
        if ("all".equalsIgnoreCase(target)) {
            for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
                if (!e.materialized() && !isPlayerOrProgressiveEntry(e) && !SCHEDULER.isQueuedOrActive(e.id())) {
                    enqueueSingleEntryWithGrid(server, ow, data, e, SlicedBuildScheduler.JobCategory.STREAM_BUILD, cfg, grid);
                    enqueued++;
                }
            }
        } else if ("hq".equalsIgnoreCase(target)) {
            // Drain currently queued HQ jobs synchronously
        } else if ("roads".equalsIgnoreCase(target)) {
            for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT))) {
                if (!e.materialized() && !SCHEDULER.isQueuedOrActive(e.id())) {
                    enqueueSingleEntryWithGrid(server, ow, data, e, SlicedBuildScheduler.JobCategory.STREAM_BUILD, cfg, grid);
                    enqueued++;
                }
            }
        } else {
            StructureRegistry.StructureEntry e = reg.get(target);
            if (e == null) e = reg.findBySlot(target);
            if (e == null) {
                return new CoreCampaignManager.ActionResult(false, "找不到結構 ID：" + target);
            }
            resolvedTargetId = e.id();
            if (!e.materialized() && !SCHEDULER.isQueuedOrActive(e.id())) {
                enqueueSingleEntryWithGrid(server, ow, data, e, SlicedBuildScheduler.JobCategory.STREAM_BUILD, cfg, grid);
                enqueued++;
            }
        }
        final String targetStructId = resolvedTargetId;
        int drained = SCHEDULER.drainMatchingImmediate(ow, data, cfg, job -> {
            if ("all".equalsIgnoreCase(target)) return true;
            if ("hq".equalsIgnoreCase(target)) return job.category == SlicedBuildScheduler.JobCategory.HQ_BUILD;
            if ("roads".equalsIgnoreCase(target)) return job.structureId != null && job.structureId.startsWith("road_");
            return targetStructId != null && targetStructId.equals(job.structureId);
        });
        if (reg.getHqState() != null) {
            var hqs = reg.getHqState();
            ensureBastionCoreBlock(ow, new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()));
            if (!hqs.hqBuildComplete() && ("all".equalsIgnoreCase(target) || "hq".equalsIgnoreCase(target))) {
                reg.setHqState(hqs.withProgress(hqs.totalHqBlocks(), hqs.totalHqBlocks(), true));
            }
        }
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已實體化 [%s]（新排入 %d 項結構，寫入 %d 方塊）。", target, enqueued, drained
        ));
    }

    public static void ensureBastionCoreBlock(ServerLevel level, SiteAnchor hq) {
        if (level == null || hq == null) return;
        BlockPos corePos = new BlockPos(hq.x(), hq.y(), hq.z());
        level.getChunk(hq.x() >> 4, hq.z() >> 4);
        if (!level.getBlockState(corePos).is(StarfallRegistry.BASTION_CORE.get())) {
            level.setBlock(corePos, StarfallRegistry.BASTION_CORE.get().defaultBlockState(), 3);
        }
        BlockPos above1 = corePos.above();
        BlockPos above2 = above1.above();
        if (!level.getBlockState(above1).isAir()) level.setBlock(above1, Blocks.AIR.defaultBlockState(), 3);
        if (!level.getBlockState(above2).isAir()) level.setBlock(above2, Blocks.AIR.defaultBlockState(), 3);
    }
}
