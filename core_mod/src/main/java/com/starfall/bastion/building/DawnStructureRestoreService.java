package com.starfall.bastion.building;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DawnSnapshot;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Implements CoreCampaignManager.DawnRestoreHook using Blueprint + Sparse Diff persistence:
 * - Captures daily 06:00 dawn structure states + sparse block diffs under <world>/data/starfall_dawn/day_<N>.bin.
 * - Restores damaged/upgraded/added structures on core_zero via < 3ms/tick sliced scheduler.
 * - Persists pendingDawnRestoreDay so cold restart mid-rollback completes cleanly.
 */
public final class DawnStructureRestoreService {
    private static final Set<BlockPos> TRACKED_DIRTY = ConcurrentHashMap.newKeySet();
    private static final Set<BlockPos> POST_DAWN_DIRTY = ConcurrentHashMap.newKeySet();
    private static final Map<BlockPos, BlockState> POST_DAWN_ORIGINALS = new ConcurrentHashMap<>();

    private DawnStructureRestoreService() {}

    public static void registerHook() {
        CoreCampaignManager.registerDawnRestoreHook(DawnStructureRestoreService::onDawnRestore);
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        BlockState prev = event.getBlockSnapshot() != null ? event.getBlockSnapshot().getState() : Blocks.AIR.defaultBlockState();
        recordDirtyIfInsideStructure(sl, event.getPos(), prev);
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        recordDirtyIfInsideStructure(sl, event.getPos(), event.getState());
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        for (BlockPos p : event.getAffectedBlocks()) {
            recordDirtyIfInsideStructure(sl, p, sl.getBlockState(p));
        }
    }

    public static void recordDirtyPos(BlockPos pos) {
        recordDirtyPos(pos, Blocks.AIR.defaultBlockState());
    }

    public static void recordDirtyPos(BlockPos pos, BlockState originalStateAtDawn) {
        if (pos == null) return;
        BlockPos imm = pos.immutable();
        TRACKED_DIRTY.add(imm);
        POST_DAWN_DIRTY.add(imm);
        if (originalStateAtDawn != null) {
            POST_DAWN_ORIGINALS.putIfAbsent(imm, originalStateAtDawn);
        }
    }

    public static void seedFromSavedData(ServerLevel ow, CampaignSavedData data) {
        TRACKED_DIRTY.clear();
        POST_DAWN_DIRTY.clear();
        POST_DAWN_ORIGINALS.clear();
        if (ow == null || data == null) return;
        for (long packed : data.getTrackedStructureDirtyCoords()) {
            TRACKED_DIRTY.add(BlockPos.of(packed));
        }
        for (Map.Entry<Long, String> e : data.getPostDawnDirtyOriginals().entrySet()) {
            BlockPos pos = BlockPos.of(e.getKey());
            TRACKED_DIRTY.add(pos);
            POST_DAWN_DIRTY.add(pos);
            POST_DAWN_ORIGINALS.putIfAbsent(pos, NbtBlueprintCache.parseBlockSpec(e.getValue()));
        }
        DawnSnapshot latestSnap = data.getDawnSnapshots().latest();
        int latestDay = latestSnap != null ? latestSnap.dayNumber() : data.getDayNumber();
        if (latestDay > 0) {
            try {
                DawnDiffCodec.DawnStructureDiffFile diffFile = DawnDiffCodec.readDayFile(getDawnDir(ow.getServer()), latestDay);
                if (diffFile != null) {
                    for (DawnDiffCodec.BlockDiffEntry d : diffFile.sparseDiffs()) {
                        BlockPos pos = new BlockPos(d.x(), d.y(), d.z());
                        TRACKED_DIRTY.add(pos);
                        data.addTrackedStructureDirtyCoord(pos.asLong());
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static void recordDirtyIfInsideStructure(ServerLevel ow, BlockPos pos, BlockState prevState) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (!data.getStructureRegistry().findContaining(pos.getX(), pos.getY(), pos.getZ()).isEmpty()) {
            recordDirtyPos(pos, prevState);
            data.addTrackedStructureDirtyCoord(pos.asLong());
            if (data.getPhase() == CampaignPhase.ACTIVE || data.getPhase() == CampaignPhase.PAUSED) {
                data.putPostDawnDirtyOriginal(pos.asLong(), NbtBlueprintCache.serializeBlockState(prevState));
            }
            data.setDirty();
        }
    }

    public static Path getDawnDir(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("starfall_dawn");
    }

    public static void captureDawn(ServerLevel overworld, CampaignSavedData data, int dayNumber) {
        BuildingEngineManager.ensureBlueprintsLoaded();
        BuildingConfig cfg = StarfallConfig.get().buildings();
        StructureRegistry reg = data.getStructureRegistry();
        TerrainGrid grid = BuildingEngineManager.createBackgroundTerrainGrid(overworld);

        List<DawnDiffCodec.SlotDawnState> states = new ArrayList<>();
        Map<BlockPos, BlockState> baselineByPos = new HashMap<>();

        for (StructureRegistry.StructureEntry e : reg.all()) {
            states.add(new DawnDiffCodec.SlotDawnState(
                    e.id(), e.blueprintId(), e.tier(),
                    e.originX(), e.originY(), e.originZ(),
                    e.minX(), e.minY(), e.minZ(),
                    e.maxX(), e.maxY(), e.maxZ(),
                    e.totalBlocks(), e.materialized()
            ));
            if (!e.materialized()) continue;
            List<ChunkSectionBatchWriter.BlockEdit> edits = expandBaselineForEntry(overworld, reg, e, cfg, grid);
            for (ChunkSectionBatchWriter.BlockEdit ed : edits) {
                baselineByPos.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
            }
        }

        // Collect sparse diffs at baseline cells AND any tracked dirty coordinates inside materialized entries
        Map<BlockPos, String> diffMap = new LinkedHashMap<>();
        for (Map.Entry<BlockPos, BlockState> be : baselineByPos.entrySet()) {
            BlockPos p = be.getKey();
            if (p.getY() < cfg.minWritableY()) continue;
            if (!overworld.isLoaded(p)) continue;
            BlockState actual = overworld.getBlockState(p);
            if (!actual.equals(be.getValue())) {
                diffMap.put(p, NbtBlueprintCache.serializeBlockState(actual));
            }
        }
        for (BlockPos dp : TRACKED_DIRTY) {
            if (dp.getY() < cfg.minWritableY()) continue;
            if (!overworld.isLoaded(dp)) continue;
            if (reg.findContaining(dp.getX(), dp.getY(), dp.getZ()).isEmpty()) continue;
            BlockState expected = baselineByPos.getOrDefault(dp, Blocks.AIR.defaultBlockState());
            BlockState actual = overworld.getBlockState(dp);
            if (!actual.equals(expected)) {
                diffMap.put(dp, NbtBlueprintCache.serializeBlockState(actual));
            }
        }

        List<DawnDiffCodec.BlockDiffEntry> diffs = new ArrayList<>(diffMap.size());
        for (Map.Entry<BlockPos, String> e : diffMap.entrySet()) {
            BlockPos p = e.getKey();
            diffs.add(new DawnDiffCodec.BlockDiffEntry(p.getX(), p.getY(), p.getZ(), e.getValue()));
        }

        try {
            int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
            DawnDiffCodec.writeDayFileAndPrune(
                    getDawnDir(overworld.getServer()),
                    new DawnDiffCodec.DawnStructureDiffFile(dayNumber, states, diffs),
                    keepDays
            );
        } catch (Exception ignored) {
        }
        List<Long> persistedTracked = new ArrayList<>();
        for (BlockPos dp : TRACKED_DIRTY) {
            if (!reg.findContaining(dp.getX(), dp.getY(), dp.getZ()).isEmpty()) {
                persistedTracked.add(dp.asLong());
            }
        }
        data.setTrackedStructureDirtyCoords(persistedTracked);
        data.clearPostDawnDirtyOriginals();
        data.setDirty();

        POST_DAWN_DIRTY.clear();
        POST_DAWN_ORIGINALS.clear();
    }

    public static void onDawnRestore(MinecraftServer server, DawnSnapshot snapshot) {
        if (server == null || snapshot == null) return;
        ServerLevel ow = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        data.setPendingDawnRestoreDay(snapshot.dayNumber());
        executeRestoreForDay(server, ow, data, snapshot.dayNumber(), true);
    }

    public static void resumePendingRestore(MinecraftServer server, CampaignSavedData data) {
        int day = data.getPendingDawnRestoreDay();
        if (day <= 0) return;
        executeRestoreForDay(server, server.overworld(), data, day, false);
    }

    private static void executeRestoreForDay(
            MinecraftServer server, ServerLevel ow, CampaignSavedData data, int dayNumber, boolean freshTrigger
    ) {
        BuildingEngineManager.ensureBlueprintsLoaded();
        BuildingConfig cfg = StarfallConfig.get().buildings();
        StructureRegistry reg = data.getStructureRegistry();
        TerrainGrid grid = BuildingEngineManager.createBackgroundTerrainGrid(ow);
        TerrainMode terrainMode = reg.getHqState() != null
                ? reg.getHqState().terrainMode()
                : TerrainMode.PLAINS;

        DawnDiffCodec.DawnStructureDiffFile diffFile = null;
        try {
            diffFile = DawnDiffCodec.readDayFile(getDawnDir(server), dayNumber);
        } catch (Exception ignored) {
        }

        DawnDiffCodec.PendingRestoreRecord pendingRec = null;
        if (!freshTrigger) {
            try {
                pendingRec = DawnDiffCodec.readPendingRestore(getDawnDir(server));
            } catch (Exception ignored) {
            }
        }

        List<ChunkSectionBatchWriter.BlockEdit> restoreEdits = new ArrayList<>();
        Set<String> entriesNeedingRestamp = new java.util.LinkedHashSet<>();
        List<int[]> changedPadsXZ = new ArrayList<>();
        List<int[]> removedBoxes = new ArrayList<>();
        List<DawnDiffCodec.BlockDiffEntry> postDawnOrigList = new ArrayList<>();

        if (pendingRec != null && pendingRec.dayNumber() == dayNumber) {
            entriesNeedingRestamp.addAll(pendingRec.dirtyStructureIds());
            changedPadsXZ.addAll(pendingRec.changedPadsXZ());
            removedBoxes.addAll(pendingRec.removedBoxes());
            postDawnOrigList.addAll(pendingRec.postDawnOriginals());

            for (int[] box : removedBoxes) {
                if (box.length < 6) continue;
                int minY = Math.max(cfg.minCutY(), box[1]);
                for (int y = minY; y <= box[4]; y++) {
                    for (int z = box[2]; z <= box[5]; z++) {
                        for (int x = box[0]; x <= box[3]; x++) {
                            restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                        }
                    }
                }
            }
            for (int[] pad : changedPadsXZ) {
                if (pad.length < 4) continue;
                int pMinX = pad[0] + 1;
                int pMinZ = pad[1] + 1;
                int pMaxX = pad[2] - 1;
                int pMaxZ = pad[3] - 1;
                int floorY = reg.getHqState() != null ? reg.getHqState().baseY() - 1 : cfg.minCutY();
                for (StructureRegistry.StructureEntry e : reg.all()) {
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                            && e.padMinX() == pMinX && e.padMinZ() == pMinZ) {
                        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(e.blueprintId());
                        floorY = e.originY() + (def != null ? def.groundY() : 0);
                        break;
                    }
                }
                int subLow = Math.max(cfg.minWritableY(), floorY - 16);
                appendSubfloorRestoration(restoreEdits, pMinX, pMinZ, pMaxX, pMaxZ, subLow, floorY, cfg, terrainMode);
            }
        } else {
            // 1. Collect structures created AFTER dawn dayNumber before mutating registry
            List<StructureRegistry.StructureEntry> removedPostDawn = reg.removeStructuresCreatedAfterDay(dayNumber);
            for (StructureRegistry.StructureEntry rem : removedPostDawn) {
                if (!rem.materialized()) continue;
                int minY = Math.max(cfg.minCutY(), rem.minY());
                removedBoxes.add(new int[]{rem.minX(), minY, rem.minZ(), rem.maxX(), rem.maxY(), rem.maxZ()});
                for (int y = minY; y <= rem.maxY(); y++) {
                    for (int z = rem.minZ(); z <= rem.maxZ(); z++) {
                        for (int x = rem.minX(); x <= rem.maxX(); x++) {
                            restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                        }
                    }
                }
            }

            // 2. Compare against dawn baseline, compute pad clearing/subfloor fills, persist pendingRec BEFORE mutating reg
            List<StructureRegistry.StructureEntry> toRestore = new ArrayList<>();
            if (diffFile != null) {
                Map<String, DawnDiffCodec.SlotDawnState> dawnStates = new LinkedHashMap<>();
                for (DawnDiffCodec.SlotDawnState st : diffFile.structureStates()) {
                    dawnStates.put(st.id(), st);
                }
                for (DawnDiffCodec.SlotDawnState st : dawnStates.values()) {
                    StructureRegistry.StructureEntry cur = reg.get(st.id());
                    if (cur == null) continue;
                    boolean inFlightPostDawnStream = !st.materialized()
                            && cur.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION;
                    boolean changed = !cur.blueprintId().equals(st.blueprintId())
                            || cur.tier() != st.tier()
                            || cur.originX() != st.originX()
                            || cur.originY() != st.originY()
                            || cur.originZ() != st.originZ()
                            || cur.materialized() != st.materialized()
                            || inFlightPostDawnStream;
                    if (changed && (st.materialized() || cur.materialized() || inFlightPostDawnStream)) {
                        entriesNeedingRestamp.add(cur.id());
                    }
                    if (changed && cur.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                        changedPadsXZ.add(new int[]{cur.padMinX() - 1, cur.padMinZ() - 1, cur.padMaxX() + 1, cur.padMaxZ() + 1});
                        BlueprintManifest.TemplateDef curDef = BlueprintManifest.get().templates().get(cur.blueprintId());
                        int curGroundY = curDef != null ? curDef.groundY() : 0;
                        int floorY = cur.originY() + curGroundY;
                        int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                        int clearToY = Math.max(cur.maxY(), st.maxY());
                        removedBoxes.add(new int[]{cur.padMinX(), clearFromY, cur.padMinZ(), cur.padMaxX(), clearToY, cur.padMaxZ()});
                        for (int y = clearFromY; y <= clearToY; y++) {
                            for (int z = cur.padMinZ(); z <= cur.padMaxZ(); z++) {
                                for (int x = cur.padMinX(); x <= cur.padMaxX(); x++) {
                                    restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                                }
                            }
                        }
                        int subLow = Math.max(cfg.minWritableY(), Math.min(cur.minY(), floorY - 2));
                        appendSubfloorRestoration(restoreEdits, cur.padMinX(), cur.padMinZ(), cur.padMaxX(), cur.padMaxZ(), subLow, floorY, cfg, terrainMode);
                    }
                    toRestore.add(cur.withRestoredDawnBounds(
                            st.blueprintId(), st.tier(),
                            st.originX(), st.originY(), st.originZ(),
                            st.minX(), st.minY(), st.minZ(),
                            st.maxX(), st.maxY(), st.maxZ(),
                            st.totalBlocks(), st.materialized()
                    ));
                }
            }
            for (BlockPos postPos : POST_DAWN_DIRTY) {
                for (StructureRegistry.StructureEntry hit : reg.findContaining(postPos.getX(), postPos.getY(), postPos.getZ())) {
                    entriesNeedingRestamp.add(hit.id());
                }
                BlockState orig = POST_DAWN_ORIGINALS.getOrDefault(postPos, Blocks.AIR.defaultBlockState());
                postDawnOrigList.add(new DawnDiffCodec.BlockDiffEntry(
                        postPos.getX(), postPos.getY(), postPos.getZ(), NbtBlueprintCache.serializeBlockState(orig)
                ));
            }
            try {
                DawnDiffCodec.writePendingRestore(
                        getDawnDir(server),
                        new DawnDiffCodec.PendingRestoreRecord(
                                dayNumber,
                                new ArrayList<>(entriesNeedingRestamp),
                                changedPadsXZ,
                                removedBoxes,
                                postDawnOrigList
                        )
                );
            } catch (Exception ignored) {
            }
            for (StructureRegistry.StructureEntry restoredEntry : toRestore) {
                reg.register(restoredEntry);
            }
        }

        // Cancel stale queued jobs & progressive caches for entries being rolled back
        BuildingEngineManager.clearProgressiveSlots();
        for (String id : entriesNeedingRestamp) {
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, id);
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.STREAM_BUILD, id);
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.HQ_BUILD, id);
        }

        // 3. Collect clearing of post-dawn streamed structures first, then re-stamp dirty/changed dawn structures
        Map<BlockPos, BlockState> targetMap = new LinkedHashMap<>();
        for (ChunkSectionBatchWriter.BlockEdit pre : restoreEdits) {
            targetMap.put(new BlockPos(pre.x(), pre.y(), pre.z()), pre.state());
        }
        // Pass 3B: clear blocks of PLANNED structures (createdDay <= dawn) that were streamed post-dawn (materialized -> false)
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized() && entriesNeedingRestamp.contains(e.id())) {
                for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid)) {
                    if (ed.y() < cfg.minCutY()) continue;
                    BlockState revertState = (!ed.state().isAir() && ed.y() <= 62 && grid.sample(ed.x(), ed.z()).isWater())
                            ? Blocks.WATER.defaultBlockState()
                            : Blocks.AIR.defaultBlockState();
                    targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), revertState);
                }
            }
        }
        // Pass 3C: re-stamp dirty/changed dawn-existing structures
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized()) continue;
            if (!entriesNeedingRestamp.contains(e.id()) && !(e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER && !changedPadsXZ.isEmpty())) {
                continue;
            }
            if (e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER) {
                for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid)) {
                    if (isNearPostDawnDirtyOrPad(ed.x(), ed.z(), changedPadsXZ, postDawnOrigList)) {
                        targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
                    }
                }
            } else {
                for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid)) {
                    targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
                }
            }
        }
        for (DawnDiffCodec.BlockDiffEntry postOrig : postDawnOrigList) {
            BlockPos postPos = new BlockPos(postOrig.x(), postOrig.y(), postOrig.z());
            if (!targetMap.containsKey(postPos)) {
                BlockState orig = NbtBlueprintCache.parseBlockSpec(postOrig.blockStateSpec());
                if (orig.isAir() && postPos.getY() < cfg.minCutY()) continue;
                if (postPos.getY() >= cfg.minWritableY()) {
                    targetMap.put(postPos, orig);
                }
            }
        }
        if (diffFile != null) {
            for (DawnDiffCodec.BlockDiffEntry d : diffFile.sparseDiffs()) {
                if (d.y() < cfg.minWritableY()) continue;
                BlockState st = NbtBlueprintCache.parseBlockSpec(d.blockStateSpec());
                if (st.isAir() && d.y() < cfg.minCutY()) continue;
                targetMap.put(new BlockPos(d.x(), d.y(), d.z()), st);
            }
        }

        List<ChunkSectionBatchWriter.BlockEdit> finalEdits = new ArrayList<>(targetMap.size());
        for (Map.Entry<BlockPos, BlockState> e : targetMap.entrySet()) {
            BlockPos p = e.getKey();
            finalEdits.add(new ChunkSectionBatchWriter.BlockEdit(p.getX(), p.getY(), p.getZ(), e.getValue()));
        }
        finalEdits.sort(Comparator
                .comparingInt((ChunkSectionBatchWriter.BlockEdit e) -> e.x() >> 4)
                .thenComparingInt(e -> e.z() >> 4)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));

        BuildingEngineManager.getScheduler().enqueue(new SlicedBuildScheduler.BuildJob(
                "dawn_restore_day_" + dayNumber,
                SlicedBuildScheduler.JobCategory.DAWN_RESTORE,
                "dawn_restore",
                finalEdits,
                () -> {
                    SiteAnchor hq = data.getHqAnchor();
                    if (hq != null) {
                        BuildingEngineManager.ensureBastionCoreBlock(ow, hq);
                    }
                    POST_DAWN_DIRTY.clear();
                    POST_DAWN_ORIGINALS.clear();
                    data.clearPostDawnDirtyOriginals();
                    data.setPendingDawnRestoreDay(0);
                    try {
                        DawnDiffCodec.deletePendingRestore(getDawnDir(server));
                    } catch (Exception ignored) {
                    }
                    data.setDirty();
                }
        ));
        data.setDirty();
    }

    private static void appendSubfloorRestoration(
            List<ChunkSectionBatchWriter.BlockEdit> edits,
            int minX,
            int minZ,
            int maxX,
            int maxZ,
            int subLowY,
            int floorY,
            BuildingConfig cfg,
            TerrainMode mode
    ) {
        int low = Math.max(cfg.minWritableY(), subLowY);
        for (int y = low; y <= floorY; y++) {
            BlockState fill;
            if (mode == TerrainMode.SEA) {
                if (y == floorY || y == floorY - 1) {
                    fill = Blocks.STONE_BRICKS.defaultBlockState();
                } else if (y <= 62) {
                    fill = Blocks.WATER.defaultBlockState();
                } else {
                    fill = Blocks.AIR.defaultBlockState();
                }
            } else {
                fill = Blocks.STONE_BRICKS.defaultBlockState();
            }
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    edits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, fill));
                }
            }
        }
    }

    private static List<ChunkSectionBatchWriter.BlockEdit> expandBaselineForEntry(
            ServerLevel ow,
            StructureRegistry reg,
            StructureRegistry.StructureEntry e,
            BuildingConfig cfg,
            TerrainGrid grid
    ) {
        if (e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER) {
            StructureRegistry.HqCompoundState hqs = reg.getHqState();
            if (hqs == null) return List.of();
            CompoundLayoutPlanner.PlannedCompound comp = CompoundLayoutPlanner.plan(
                    new SiteAnchor(hqs.hqX(), hqs.hqY(), hqs.hqZ()),
                    hqs.terrainMode(),
                    ow.getSeed(),
                    cfg,
                    BlueprintManifest.get(),
                    grid
            );
            return NbtBlueprintCache.expandProceduralBlocks(comp.proceduralBlocks(), cfg);
        }
        if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT) {
            RoadNetworkPlanner.RoadSegmentSpec spec = new RoadNetworkPlanner.RoadSegmentSpec(
                    e.id(), e.tier(), e.roadWidth(), e.minX(), e.minY(), e.minZ(), e.maxX(), e.maxY(), e.maxZ(),
                    0.0, true, e.roadCenterline()
            );
            return NbtBlueprintCache.expandProceduralBlocks(RoadNetworkPlanner.rasterizeSegment(spec, cfg, grid), cfg);
        }
        if (BuildingEngineManager.isExternalFoundationKind(e.kind())) {
            return BuildingEngineManager.buildExternalWithFoundationEdits(e, cfg, grid);
        }
        return NbtBlueprintCache.expandTemplateToEdits(e.blueprintId(), e.originX(), e.originY(), e.originZ(), e.rotation(), cfg);
    }

    private static boolean isNearPostDawnDirtyOrPad(
            int x, int z, List<int[]> changedPadsXZ, List<DawnDiffCodec.BlockDiffEntry> postDawnOrigList
    ) {
        for (int[] pad : changedPadsXZ) {
            if (x >= pad[0] && x <= pad[2] && z >= pad[1] && z <= pad[3]) {
                return true;
            }
        }
        for (BlockPos p : POST_DAWN_DIRTY) {
            if (Math.abs(p.getX() - x) <= 2 && Math.abs(p.getZ() - z) <= 2) {
                return true;
            }
        }
        for (DawnDiffCodec.BlockDiffEntry p : postDawnOrigList) {
            if (Math.abs(p.x() - x) <= 2 && Math.abs(p.z() - z) <= 2) {
                return true;
            }
        }
        return false;
    }
}
