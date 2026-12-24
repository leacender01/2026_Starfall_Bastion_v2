package com.starfall.bastion.building;

import com.starfall.bastion.companion.CompanionAndMerchantManager;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.warfront.WarfrontManager;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.construction.HeavyCrateDeploymentService;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.defense.DefenseManager;
import com.starfall.bastion.defense.MffsShieldService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DawnSnapshot;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
    private static final Map<String, Map<Long, String>> BASELINE_POS_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<Long, String>> eldest) {
                    return size() > 64;
                }
            }
    );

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
        BASELINE_POS_CACHE.clear();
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
        if (MffsShieldService.isForceFieldBlock(prevState) || MffsShieldService.isForceFieldBlock(ow.getBlockState(pos))) {
            return;
        }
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
        List<DawnDiffCodec.EmplacementDawnSnapshot> dawnEmpls = new ArrayList<>();
        Map<BlockPos, BlockState> baselineByPos = new HashMap<>();
        FieldConstructionStore fieldStore = data.getFieldConstructionStore();

        for (FieldConstructionStore.FieldSiteRecord site : new ArrayList<>(fieldStore.allSites())) {
            if (site.createdDay() > dayNumber) continue;
            if (StructureRegistry.StructureKind.PLAYER_EMPLACEMENT.name().equals(site.kindName())) {
                long chunkKey = ChunkPos.asLong(((int) Math.floor(site.entityX())) >> 4, ((int) Math.floor(site.entityZ())) >> 4);
                if (!overworld.areEntitiesLoaded(chunkKey) && site.entityAliveAtDawn()
                        && site.linkedEntityUuid() != null && !site.linkedEntityUuid().isBlank()) {
                    // Entity section is unloaded at dawn: preserve existing UUID binding & emit snapshot instead of wiping!
                    dawnEmpls.add(new DawnDiffCodec.EmplacementDawnSnapshot(
                            site.structureId(), site.linkedEntityType(),
                            site.entityX(), site.entityY(), site.entityZ(),
                            HeavyCrateDeploymentService.blueprintRotationToEntityYaw(site.facingDeg()), -1.0f, -1.0f
                    ));
                    continue;
                }
                Entity ent = HeavyCrateDeploymentService.findBoundEmplacementEntity(overworld, site);
                boolean alive = ent != null && ent.isAlive();
                float[] hm = alive ? HeavyCrateDeploymentService.getEntityHealthAndMax(ent) : new float[]{0.0f, 40.0f};
                float hp = hm[0];
                float maxHp = hm[1];
                if (alive) {
                    fieldStore.putSite(site.withEntityBinding(
                            ent.getUUID().toString(), site.linkedEntityType(),
                            ent.getX(), ent.getY(), ent.getZ(), true
                    ));
                    dawnEmpls.add(new DawnDiffCodec.EmplacementDawnSnapshot(
                            site.structureId(), site.linkedEntityType(),
                            ent.getX(), ent.getY(), ent.getZ(),
                            ent.getYRot(), hp, maxHp
                    ));
                } else {
                    fieldStore.putSite(site.withEntityBinding(
                            "", site.linkedEntityType(), site.entityX(), site.entityY(), site.entityZ(), false
                    ));
                }
            }
        }

        for (StructureRegistry.StructureEntry e : reg.all()) {
            states.add(new DawnDiffCodec.SlotDawnState(
                    e.id(), e.blueprintId(), e.tier(),
                    e.originX(), e.originY(), e.originZ(),
                    e.minX(), e.minY(), e.minZ(),
                    e.maxX(), e.maxY(), e.maxZ(),
                    e.totalBlocks(), e.materialized(),
                    e.targetTier(), e.buildState().name(), e.constructionMode().name(), e.placedBlocks()
            ));
            if (!e.materialized()) continue;
            List<ChunkSectionBatchWriter.BlockEdit> edits = expandBaselineForEntry(overworld, reg, e, cfg, grid, fieldStore);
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
            if (com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(actual)) continue;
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
            if (com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(actual)) continue;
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
                    new DawnDiffCodec.DawnStructureDiffFile(dayNumber, states, diffs, dawnEmpls),
                    keepDays
            );
            DawnDiffCodec.writeFieldDayBytesAndPrune(
                    getDawnDir(overworld.getServer()),
                    dayNumber,
                    fieldStore.toCompressedBytes(),
                    keepDays
            );
            SupplyConvoyManager.captureDawn(overworld, data, dayNumber);
            DefenseManager.captureDawn(overworld, data, dayNumber);
            CompanionAndMerchantManager.captureDawn(overworld, data, dayNumber);
            WarfrontManager.captureDawn(overworld, data, dayNumber);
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

    private static BlockState clearBlockState(TerrainGrid grid, int x, int y, int z) {
        return (y <= 62 && grid.sample(x, z).isWater())
                ? Blocks.WATER.defaultBlockState()
                : Blocks.AIR.defaultBlockState();
    }

    private static boolean isInsideAnyBox(List<int[]> boxes, int x, int y, int z) {
        for (int[] rb : boxes) {
            if (rb.length >= 6 && x >= rb[0] && x <= rb[3] && y >= rb[1] && y <= rb[4] && z >= rb[2] && z <= rb[5]) {
                return true;
            }
        }
        return false;
    }

    private static void enforceDawnRegistryAndFieldRollback(
            ServerLevel ow, CampaignSavedData data, StructureRegistry reg, int dayNumber,
            DawnDiffCodec.DawnStructureDiffFile diffFile, FieldConstructionStore dawnFieldStore,
            boolean discardEmplacementsAndClearBoxes
    ) {
        FieldConstructionStore curFieldStore = data.getFieldConstructionStore();
        List<String> postDawnFieldIds = new ArrayList<>();
        for (FieldConstructionStore.FieldSiteRecord site : new ArrayList<>(curFieldStore.allSites())) {
            boolean isPostDawn = site.createdDay() > dayNumber
                    || (dawnFieldStore != null && dawnFieldStore.getSite(site.structureId()) == null);
            if (isPostDawn) {
                postDawnFieldIds.add(site.structureId());
                if (discardEmplacementsAndClearBoxes) {
                    HeavyCrateDeploymentService.discardEmplacementEntities(
                            ow, site.structureId(), site.linkedEntityUuid(),
                            site.entityX(), site.entityY(), site.entityZ()
                    );
                }
            } else if (discardEmplacementsAndClearBoxes && dawnFieldStore != null) {
                FieldConstructionStore.FieldSiteRecord dawnSite = dawnFieldStore.getSite(site.structureId());
                if (dawnSite != null && "PLAYER_EMPLACEMENT".equals(dawnSite.kindName()) && !dawnSite.entityAliveAtDawn()) {
                    HeavyCrateDeploymentService.discardEmplacementEntities(
                            ow, site.structureId(), site.linkedEntityUuid(),
                            site.entityX(), site.entityY(), site.entityZ()
                    );
                }
            }
        }
        List<StructureRegistry.StructureEntry> removedPostDawn = new ArrayList<>(reg.removeStructuresCreatedAfterDay(dayNumber));
        for (String pfId : postDawnFieldIds) {
            StructureRegistry.StructureEntry pfEntry = reg.get(pfId);
            if (pfEntry != null) {
                reg.remove(pfId);
                removedPostDawn.add(pfEntry);
            }
        }
        if (discardEmplacementsAndClearBoxes) {
            for (StructureRegistry.StructureEntry rem : removedPostDawn) {
                if (!rem.materialized() && rem.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION) continue;
                var remBox = HeavyCrateDeploymentService.findAmmoBoxInSite(ow, rem);
                if (remBox != null) {
                    remBox.clearAllItems();
                }
            }
        }
        if (dawnFieldStore != null) {
            curFieldStore.loadCompressedBytes(dawnFieldStore.toCompressedBytes());
        } else {
            curFieldStore.removeSitesCreatedAfterDay(dayNumber);
            curFieldStore.removeGhostsDamagedAfterDay(dayNumber);
        }
        if (diffFile != null) {
            for (DawnDiffCodec.SlotDawnState st : diffFile.structureStates()) {
                StructureRegistry.StructureEntry cur = reg.get(st.id());
                if (cur == null) {
                    FieldConstructionStore.FieldSiteRecord dawnSite = curFieldStore.getSite(st.id());
                    if (dawnSite != null) {
                        StructureRegistry.StructureKind sk = StructureRegistry.StructureKind.valueOf(dawnSite.kindName());
                        StructureRegistry.BuildState bs = parseBuildState(st.buildStateName(), st.materialized());
                        StructureRegistry.ConstructionMode cm = parseConstructionMode(st.constructionModeName());
                        reg.register(new StructureRegistry.StructureEntry(
                                st.id(), sk, st.blueprintId(), "",
                                st.tier(), st.targetTier(),
                                st.originX(), st.originY(), st.originZ(), dawnSite.facingDeg(),
                                st.minX(), st.minY(), st.minZ(), st.maxX(), st.maxY(), st.maxZ(),
                                st.minX(), st.minZ(), st.maxX(), st.maxZ(),
                                bs, cm, st.placedBlocks(), st.totalBlocks(), st.materialized(),
                                dawnSite.createdDay(),
                                dawnSite.roadCenterline() != null ? dawnSite.roadCenterline() : List.of(),
                                dawnSite.roadWidth()
                        ));
                    }
                    continue;
                }
                StructureRegistry.StructureEntry restoredEntry = cur.withDawnProgressiveState(
                        st.blueprintId(), st.tier(), st.targetTier(),
                        st.originX(), st.originY(), st.originZ(),
                        st.minX(), st.minY(), st.minZ(),
                        st.maxX(), st.maxY(), st.maxZ(),
                        parseBuildState(st.buildStateName(), st.materialized()),
                        parseConstructionMode(st.constructionModeName()),
                        st.placedBlocks(), st.totalBlocks(), st.materialized()
                );
                if ((cur.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        || cur.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)
                        && st.blueprintId() != null) {
                    if (st.blueprintId().startsWith("outposts/friendly_")) {
                        restoredEntry = restoredEntry.withKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
                    } else if (st.blueprintId().startsWith("outposts/enemy_")) {
                        restoredEntry = restoredEntry.withKind(StructureRegistry.StructureKind.OUTPOST_ENEMY);
                    }
                }
                reg.register(restoredEntry);
            }
        }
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

        FieldConstructionStore dawnFieldStore = null;
        try {
            byte[] fieldBytes = DawnDiffCodec.readFieldDayBytes(getDawnDir(server), dayNumber);
            if (fieldBytes != null && fieldBytes.length > 0) {
                dawnFieldStore = new FieldConstructionStore();
                dawnFieldStore.loadCompressedBytes(fieldBytes);
            }
        } catch (Exception ignored) {
        }

        List<ChunkSectionBatchWriter.BlockEdit> restoreEdits = new ArrayList<>();
        Set<String> entriesNeedingRestamp = new java.util.LinkedHashSet<>();
        List<int[]> changedPadsXZ = new ArrayList<>();
        List<int[]> removedBoxes = new ArrayList<>();
        List<DawnDiffCodec.BlockDiffEntry> postDawnOrigList = new ArrayList<>();

        if (pendingRec != null && pendingRec.dayNumber() == dayNumber) {
            // Capture post-dawn basement subLow BEFORE reverting reg so deep basement upgrades are always refilled
            Map<Long, Integer> preRevertSubLowByPad = new HashMap<>();
            for (int[] pad : pendingRec.changedPadsXZ()) {
                if (pad.length < 4) continue;
                int pMinX = pad[0] + 1;
                int pMinZ = pad[1] + 1;
                for (StructureRegistry.StructureEntry e : reg.all()) {
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                            && e.padMinX() == pMinX && e.padMinZ() == pMinZ) {
                        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(e.blueprintId());
                        int fY = e.originY() + (def != null ? def.groundY() : 0);
                        int preSub = Math.max(cfg.minWritableY(), Math.min(e.minY(), fY - 2));
                        preRevertSubLowByPad.put(BlockPos.asLong(pMinX, 0, pMinZ), preSub);
                        break;
                    }
                }
            }
            // Idempotently enforce registry & FieldConstructionStore rollback even if crash happened mid-restore
            enforceDawnRegistryAndFieldRollback(ow, data, reg, dayNumber, diffFile, dawnFieldStore, true);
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
                            restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, clearBlockState(grid, x, y, z)));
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
                int subLow = Math.max(cfg.minWritableY(), floorY - 2);
                for (StructureRegistry.StructureEntry e : reg.all()) {
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                            && e.padMinX() == pMinX && e.padMinZ() == pMinZ) {
                        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(e.blueprintId());
                        floorY = e.originY() + (def != null ? def.groundY() : 0);
                        subLow = Math.max(cfg.minWritableY(), Math.min(e.minY(), floorY - 2));
                        break;
                    }
                }
                Integer preSub = preRevertSubLowByPad.get(BlockPos.asLong(pMinX, 0, pMinZ));
                if (preSub != null) {
                    subLow = Math.min(subLow, preSub);
                }
                if (pad.length >= 6 && pad[4] != Integer.MIN_VALUE && pad[5] != Integer.MIN_VALUE) {
                    // Use exact persisted post-dawn subLow & floorY even after CampaignSavedData flushed reverted reg
                    subLow = Math.min(subLow, Math.max(cfg.minWritableY(), pad[4]));
                    floorY = Math.max(floorY, pad[5]);
                }
                appendSubfloorRestoration(restoreEdits, pMinX, pMinZ, pMaxX, pMaxZ, subLow, floorY, cfg, terrainMode);
            }
        } else {
            // 1. Collect structures & field sites created AFTER dawn dayNumber (including same-day post-dawn) before mutating registry
            FieldConstructionStore curFieldStore = data.getFieldConstructionStore();
            List<int[]> upperClearBoxes = new ArrayList<>();
            List<int[]> subfloorProtectBoxes = new ArrayList<>();
            List<DawnDiffCodec.BlockDiffEntry> removedSiteClearList = new ArrayList<>();
            // Clear active trench construction frame markers before restoring dawn field store
            for (FieldConstructionStore.ActiveTrenchJob tj : curFieldStore.allActiveTrenches()) {
                if (tj.markerBlocks == null) continue;
                for (int[] mp : tj.markerBlocks) {
                    if (mp.length >= 3 && mp[1] >= cfg.minCutY()) {
                        BlockPos mPos = new BlockPos(mp[0], mp[1], mp[2]);
                        if (ow.getBlockState(mPos).is(StarfallRegistry.FORT_FRAME.get())) {
                            BlockState clr = clearBlockState(grid, mp[0], mp[1], mp[2]);
                            restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(mp[0], mp[1], mp[2], clr));
                            removedSiteClearList.add(new DawnDiffCodec.BlockDiffEntry(mp[0], mp[1], mp[2], NbtBlueprintCache.serializeBlockState(clr)));
                        }
                    }
                }
            }
            List<String> postDawnFieldIds = new ArrayList<>();
            Map<String, FieldConstructionStore.FieldSiteRecord> removedFieldSites = new LinkedHashMap<>();
            Set<Long> removedFieldSiteKeys = new HashSet<>();
            List<DawnDiffCodec.BlockDiffEntry> removedSiteOrigList = new ArrayList<>();
            for (FieldConstructionStore.FieldSiteRecord site : new ArrayList<>(curFieldStore.allSites())) {
                boolean isPostDawn = site.createdDay() > dayNumber
                        || (dawnFieldStore != null && dawnFieldStore.getSite(site.structureId()) == null);
                if (isPostDawn) {
                    postDawnFieldIds.add(site.structureId());
                    removedFieldSites.put(site.structureId(), site);
                    HeavyCrateDeploymentService.discardEmplacementEntities(
                            ow, site.structureId(), site.linkedEntityUuid(),
                            site.entityX(), site.entityY(), site.entityZ()
                    );
                    for (FieldConstructionStore.SavedBlock pb : site.plannedBlocks()) {
                        removedFieldSiteKeys.add(BlockPos.asLong(pb.x(), pb.y(), pb.z()));
                        if (pb.y() >= cfg.minCutY()) {
                            BlockState clr = (pb.y() <= 62 && grid.sample(pb.x(), pb.z()).isWater())
                                    ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
                            removedSiteClearList.add(new DawnDiffCodec.BlockDiffEntry(
                                    pb.x(), pb.y(), pb.z(), NbtBlueprintCache.serializeBlockState(clr)));
                        }
                    }
                    for (FieldConstructionStore.SavedBlock sb : site.originalTerrainBlocks()) {
                        removedFieldSiteKeys.add(BlockPos.asLong(sb.x(), sb.y(), sb.z()));
                        if (sb.y() >= cfg.minWritableY()) {
                            removedSiteOrigList.add(new DawnDiffCodec.BlockDiffEntry(sb.x(), sb.y(), sb.z(), sb.blockSpec()));
                        }
                    }
                } else if (dawnFieldStore != null) {
                    FieldConstructionStore.FieldSiteRecord dawnSite = dawnFieldStore.getSite(site.structureId());
                    if (dawnSite != null && "PLAYER_EMPLACEMENT".equals(dawnSite.kindName()) && !dawnSite.entityAliveAtDawn()) {
                        HeavyCrateDeploymentService.discardEmplacementEntities(
                                ow, site.structureId(), site.linkedEntityUuid(),
                                site.entityX(), site.entityY(), site.entityZ()
                        );
                    }
                }
            }

            List<StructureRegistry.StructureEntry> removedPostDawn = new ArrayList<>(reg.removeStructuresCreatedAfterDay(dayNumber));
            for (String pfId : postDawnFieldIds) {
                StructureRegistry.StructureEntry pfEntry = reg.get(pfId);
                if (pfEntry != null) {
                    reg.remove(pfId);
                    removedPostDawn.add(pfEntry);
                }
            }
            for (StructureRegistry.StructureEntry rem : removedPostDawn) {
                if (!rem.materialized() && rem.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION) continue;
                var remBox = HeavyCrateDeploymentService.findAmmoBoxInSite(ow, rem);
                if (remBox != null) {
                    remBox.clearAllItems();
                }
                int minY = Math.max(cfg.minCutY(), rem.minY());
                FieldConstructionStore.FieldSiteRecord remSite = removedFieldSites.get(rem.id());
                if (remSite != null && !remSite.plannedBlocks().isEmpty()) {
                    // Only clear planned footprint + any corner FORT_FRAME markers (never wipe untouched corners of diagonal walls/spurs!)
                    for (FieldConstructionStore.SavedBlock pb : remSite.plannedBlocks()) {
                        if (pb.y() < cfg.minCutY()) continue;
                        BlockState revert = (pb.y() <= 62 && grid.sample(pb.x(), pb.z()).isWater())
                                ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
                        restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(pb.x(), pb.y(), pb.z(), revert));
                    }
                    BlockPos.MutableBlockPos fmPos = new BlockPos.MutableBlockPos();
                    for (int y = minY; y <= rem.maxY(); y++) {
                        for (int z = rem.minZ(); z <= rem.maxZ(); z++) {
                            for (int x = rem.minX(); x <= rem.maxX(); x++) {
                                if (!FieldConstructionStore.doesSiteFootprintContain(rem, remSite, x, y, z)) continue;
                                if (ow.getBlockState(fmPos.set(x, y, z)).is(StarfallRegistry.FORT_FRAME.get())) {
                                    BlockState clr = clearBlockState(grid, x, y, z);
                                    restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, clr));
                                    removedSiteClearList.add(new DawnDiffCodec.BlockDiffEntry(x, y, z, NbtBlueprintCache.serializeBlockState(clr)));
                                }
                            }
                        }
                    }
                    if (rem.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && rem.roadCenterline() != null) {
                        for (int[] cpt : rem.roadCenterline()) {
                            if (cpt.length >= 3 && cpt[1] + 1 >= cfg.minCutY() && ow.getBlockState(fmPos.set(cpt[0], cpt[1] + 1, cpt[2])).is(StarfallRegistry.FORT_FRAME.get())) {
                                BlockState clr = clearBlockState(grid, cpt[0], cpt[1] + 1, cpt[2]);
                                restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(cpt[0], cpt[1] + 1, cpt[2], clr));
                                removedSiteClearList.add(new DawnDiffCodec.BlockDiffEntry(cpt[0], cpt[1] + 1, cpt[2], NbtBlueprintCache.serializeBlockState(clr)));
                            }
                        }
                    }
                } else {
                    removedBoxes.add(new int[]{rem.minX(), minY, rem.minZ(), rem.maxX(), rem.maxY(), rem.maxZ()});
                    for (int y = minY; y <= rem.maxY(); y++) {
                        for (int z = rem.minZ(); z <= rem.maxZ(); z++) {
                            for (int x = rem.minX(); x <= rem.maxX(); x++) {
                                restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, clearBlockState(grid, x, y, z)));
                            }
                        }
                    }
                }
            }

            if (dawnFieldStore != null) {
                curFieldStore.loadCompressedBytes(dawnFieldStore.toCompressedBytes());
            } else {
                curFieldStore.removeSitesCreatedAfterDay(dayNumber);
                curFieldStore.removeGhostsDamagedAfterDay(dayNumber);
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
                    if (cur == null) {
                        // Reconstruct pre-dawn field fortification / emplacement / mine spur if salvaged post-dawn
                        FieldConstructionStore.FieldSiteRecord dawnSite = curFieldStore.getSite(st.id());
                        if (dawnSite != null) {
                            StructureRegistry.StructureKind sk = StructureRegistry.StructureKind.valueOf(dawnSite.kindName());
                            StructureRegistry.BuildState bs = parseBuildState(st.buildStateName(), st.materialized());
                            StructureRegistry.ConstructionMode cm = parseConstructionMode(st.constructionModeName());
                            StructureRegistry.StructureEntry rebuilt = new StructureRegistry.StructureEntry(
                                    st.id(), sk, st.blueprintId(), "",
                                    st.tier(), st.targetTier(),
                                    st.originX(), st.originY(), st.originZ(), dawnSite.facingDeg(),
                                    st.minX(), st.minY(), st.minZ(), st.maxX(), st.maxY(), st.maxZ(),
                                    st.minX(), st.minZ(), st.maxX(), st.maxZ(),
                                    bs, cm, st.placedBlocks(), st.totalBlocks(), st.materialized(),
                                    dawnSite.createdDay(),
                                    dawnSite.roadCenterline() != null ? dawnSite.roadCenterline() : List.of(),
                                    dawnSite.roadWidth()
                            );
                            toRestore.add(rebuilt);
                            entriesNeedingRestamp.add(rebuilt.id());
                        }
                        continue;
                    }
                    boolean inFlightPostDawnStream = !st.materialized()
                            && cur.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION;
                    boolean changed = !cur.blueprintId().equals(st.blueprintId())
                            || cur.tier() != st.tier()
                            || cur.targetTier() != st.targetTier()
                            || cur.originX() != st.originX()
                            || cur.originY() != st.originY()
                            || cur.originZ() != st.originZ()
                            || cur.materialized() != st.materialized()
                            || !cur.buildState().name().equals(st.buildStateName())
                            || !cur.constructionMode().name().equals(st.constructionModeName())
                            || cur.placedBlocks() != st.placedBlocks()
                            || inFlightPostDawnStream;
                    boolean dawnProgressive = !st.materialized()
                            && "UNDER_CONSTRUCTION".equals(st.buildStateName())
                            && "PROGRESSIVE_SITE".equals(st.constructionModeName());
                    if (changed && (st.materialized() || cur.materialized() || inFlightPostDawnStream || dawnProgressive)) {
                        entriesNeedingRestamp.add(cur.id());
                    }
                    if (changed && cur.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                        BlueprintManifest.TemplateDef curDef = BlueprintManifest.get().templates().get(cur.blueprintId());
                        int curGroundY = curDef != null ? curDef.groundY() : 0;
                        int floorY = cur.originY() + curGroundY;
                        int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                        int clearToY = Math.max(cur.maxY(), st.maxY());
                        int[] clearBox = new int[]{cur.padMinX(), clearFromY, cur.padMinZ(), cur.padMaxX(), clearToY, cur.padMaxZ()};
                        removedBoxes.add(clearBox);
                        upperClearBoxes.add(clearBox);
                        for (int y = clearFromY; y <= clearToY; y++) {
                            for (int z = cur.padMinZ(); z <= cur.padMaxZ(); z++) {
                                for (int x = cur.padMinX(); x <= cur.padMaxX(); x++) {
                                    restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, clearBlockState(grid, x, y, z)));
                                }
                            }
                        }
                        int subLow = Math.max(cfg.minWritableY(), Math.min(cur.minY(), floorY - 2));
                        changedPadsXZ.add(new int[]{cur.padMinX() - 1, cur.padMinZ() - 1, cur.padMaxX() + 1, cur.padMaxZ() + 1, subLow, floorY});
                        subfloorProtectBoxes.add(new int[]{cur.padMinX(), subLow, cur.padMinZ(), cur.padMaxX(), floorY, cur.padMaxZ()});
                        appendSubfloorRestoration(restoreEdits, cur.padMinX(), cur.padMinZ(), cur.padMaxX(), cur.padMaxZ(), subLow, floorY, cfg, terrainMode);
                    } else if (changed && (cur.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                            || cur.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)
                            && !cur.blueprintId().equals(st.blueprintId())) {
                        int floorY = cur.originY();
                        int clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                        int clearToY = Math.max(cur.maxY(), st.maxY());
                        int[] clearBox = new int[]{cur.minX(), clearFromY, cur.minZ(), cur.maxX(), clearToY, cur.maxZ()};
                        removedBoxes.add(clearBox);
                        upperClearBoxes.add(clearBox);
                        for (int y = clearFromY; y <= clearToY; y++) {
                            for (int z = cur.minZ(); z <= cur.maxZ(); z++) {
                                for (int x = cur.minX(); x <= cur.maxX(); x++) {
                                    restoreEdits.add(new ChunkSectionBatchWriter.BlockEdit(x, y, z, clearBlockState(grid, x, y, z)));
                                }
                            }
                        }
                    }
                    StructureRegistry.StructureEntry restoredEntry = cur.withDawnProgressiveState(
                            st.blueprintId(), st.tier(), st.targetTier(),
                            st.originX(), st.originY(), st.originZ(),
                            st.minX(), st.minY(), st.minZ(),
                            st.maxX(), st.maxY(), st.maxZ(),
                            parseBuildState(st.buildStateName(), st.materialized()),
                            parseConstructionMode(st.constructionModeName()),
                            st.placedBlocks(), st.totalBlocks(), st.materialized()
                    );
                    if ((cur.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                            || cur.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)
                            && st.blueprintId() != null) {
                        if (st.blueprintId().startsWith("outposts/friendly_")) {
                            restoredEntry = restoredEntry.withKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
                        } else if (st.blueprintId().startsWith("outposts/enemy_")) {
                            restoredEntry = restoredEntry.withKind(StructureRegistry.StructureKind.OUTPOST_ENEMY);
                        }
                    }
                    toRestore.add(restoredEntry);
                }
            }
            for (BlockPos postPos : POST_DAWN_DIRTY) {
                int ppx = postPos.getX(), ppy = postPos.getY(), ppz = postPos.getZ();
                for (StructureRegistry.StructureEntry hit : reg.findContaining(ppx, ppy, ppz)) {
                    entriesNeedingRestamp.add(hit.id());
                }
                if (removedFieldSiteKeys.contains(postPos.asLong())) {
                    continue; // originalTerrainBlocks takes strict precedence for removed post-dawn field sites
                }
                if (isInsideAnyBox(removedBoxes, ppx, ppy, ppz) || isInsideAnyBox(subfloorProtectBoxes, ppx, ppy, ppz)) {
                    continue; // Keep upper-box clears & upgraded subfloor restoration intact
                }
                BlockState orig = POST_DAWN_ORIGINALS.getOrDefault(postPos, Blocks.AIR.defaultBlockState());
                postDawnOrigList.add(new DawnDiffCodec.BlockDiffEntry(
                        ppx, ppy, ppz, NbtBlueprintCache.serializeBlockState(orig)
                ));
            }
            for (DawnDiffCodec.BlockDiffEntry cl : removedSiteClearList) {
                if (!isInsideAnyBox(upperClearBoxes, cl.x(), cl.y(), cl.z())
                        && !isInsideAnyBox(subfloorProtectBoxes, cl.x(), cl.y(), cl.z())) {
                    postDawnOrigList.add(cl);
                }
            }
            for (DawnDiffCodec.BlockDiffEntry og : removedSiteOrigList) {
                if (!isInsideAnyBox(upperClearBoxes, og.x(), og.y(), og.z())
                        && !isInsideAnyBox(subfloorProtectBoxes, og.x(), og.y(), og.z())) {
                    postDawnOrigList.add(og);
                }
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
        BASELINE_POS_CACHE.clear();
        for (String id : entriesNeedingRestamp) {
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, id);
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.STREAM_BUILD, id);
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.HQ_BUILD, id);
        }

        // 3. Collect clearing of post-dawn streamed structures first, restore original terrain of removed sites,
        //    and then re-stamp dirty/changed dawn structures & progressive sites cleanly on top.
        Map<BlockPos, BlockState> targetMap = new LinkedHashMap<>();
        for (ChunkSectionBatchWriter.BlockEdit pre : restoreEdits) {
            targetMap.put(new BlockPos(pre.x(), pre.y(), pre.z()), pre.state());
        }
        // Pass 3A-orig: unconditionally restore original terrain / pre-mutation originals (overwriting AIR clears of removed post-dawn boxes)
        for (DawnDiffCodec.BlockDiffEntry postOrig : postDawnOrigList) {
            BlockPos postPos = new BlockPos(postOrig.x(), postOrig.y(), postOrig.z());
            BlockState orig = NbtBlueprintCache.parseBlockSpec(postOrig.blockStateSpec());
            if (orig.isAir() && postPos.getY() < cfg.minCutY()) continue;
            if (postPos.getY() >= cfg.minWritableY()) {
                targetMap.put(postPos, orig);
            }
        }
        FieldConstructionStore fieldStore = data.getFieldConstructionStore();
        // Pass 3A-perim: stamp dirty HQ_PERIMETER segments BEFORE Pass 3B so PROGRESSIVE_SITE HQ_SLOT floors win
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized() || e.kind() != StructureRegistry.StructureKind.HQ_PERIMETER) continue;
            if (!entriesNeedingRestamp.contains(e.id()) && changedPadsXZ.isEmpty()) continue;
            for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid, fieldStore)) {
                if (isNearPostDawnDirtyOrPad(ed.x(), ed.z(), changedPadsXZ, postDawnOrigList)) {
                    targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
                }
            }
        }
        // Pass 3B: clear blocks of PLANNED structures OR restore exact partial PROGRESSIVE_SITE progress
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized() && entriesNeedingRestamp.contains(e.id())) {
                if (e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION
                        && e.constructionMode() == StructureRegistry.ConstructionMode.PROGRESSIVE_SITE
                        && e.createdDay() <= dayNumber) {
                    int clearFromY = Math.max(cfg.minCutY(), e.minY());
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(e.blueprintId());
                        int floorY = e.originY() + (def != null ? def.groundY() : 0);
                        clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                    }
                    FieldConstructionStore.FieldSiteRecord dawnProgSite = fieldStore.getSite(e.id());
                    if (dawnProgSite != null && !dawnProgSite.plannedBlocks().isEmpty()) {
                        for (FieldConstructionStore.SavedBlock pb : dawnProgSite.plannedBlocks()) {
                            if (pb.y() >= clearFromY) {
                                targetMap.put(new BlockPos(pb.x(), pb.y(), pb.z()), clearBlockState(grid, pb.x(), pb.y(), pb.z()));
                            }
                        }
                        for (FieldConstructionStore.SavedBlock ob : dawnProgSite.originalTerrainBlocks()) {
                            if (ob.y() >= cfg.minWritableY()) {
                                targetMap.put(new BlockPos(ob.x(), ob.y(), ob.z()), NbtBlueprintCache.parseBlockSpec(ob.blockSpec()));
                            }
                        }
                    } else {
                        for (int y = clearFromY; y <= e.maxY(); y++) {
                            for (int z = e.minZ(); z <= e.maxZ(); z++) {
                                for (int x = e.minX(); x <= e.maxX(); x++) {
                                    targetMap.put(new BlockPos(x, y, z), clearBlockState(grid, x, y, z));
                                }
                            }
                        }
                    }
                    // Preserve standing old-tier blocks for partial pre-dawn HQ_SLOT upgrades before replaying clear/new edits
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT && e.tier() < e.targetTier() && !e.slotId().isBlank()) {
                        BlueprintManifest.Catalog cat = BlueprintManifest.get();
                        BlueprintManifest.SlotDef sd = cat.findSlot(e.slotId());
                        if (sd != null) {
                            String oldTplId = sd.resolveTemplateForTier(e.tier());
                            BlueprintManifest.TemplateDef oldDef = oldTplId != null ? cat.templates().get(oldTplId) : null;
                            BlueprintManifest.TemplateDef newDef = cat.templates().get(e.blueprintId());
                            if (oldDef != null && newDef != null) {
                                int floorY = e.originY() + newDef.groundY();
                                int oldOy = floorY - oldDef.groundY();
                                net.minecraft.world.level.block.Rotation rot = NbtBlueprintCache.toRotation(e.rotation());
                                boolean swapXZ = rot == net.minecraft.world.level.block.Rotation.CLOCKWISE_90
                                        || rot == net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90;
                                int rotSx = swapXZ ? oldDef.sizeZ() : oldDef.sizeX();
                                int rotSz = swapXZ ? oldDef.sizeX() : oldDef.sizeZ();
                                int oldOx = ((e.padMinX() + e.padMaxX()) / 2) - rotSx / 2;
                                int oldOz = ((e.padMinZ() + e.padMaxZ()) / 2) - rotSz / 2;
                                int minOldKeepY = oldDef.groundY() > 0 ? Math.max(cfg.minWritableY(), oldOy) : Math.max(cfg.minCutY(), floorY);
                                for (ChunkSectionBatchWriter.BlockEdit oldEd : NbtBlueprintCache.expandTemplateToEdits(
                                        oldTplId, oldOx, oldOy, oldOz, e.rotation(), cfg)) {
                                    if (oldEd.y() < minOldKeepY || oldEd.state() == null) continue;
                                    // Preserve underground basement AIR rooms (overwriting appendSubfloorRestoration SOLID stone!) + floorY deck + solid upper structure
                                    if (oldEd.y() <= floorY) {
                                        if (!oldEd.state().isAir() || oldEd.y() >= cfg.minCutY()) {
                                            targetMap.put(new BlockPos(oldEd.x(), oldEd.y(), oldEd.z()), oldEd.state());
                                        }
                                    } else if (!oldEd.state().isAir()) {
                                        targetMap.put(new BlockPos(oldEd.x(), oldEd.y(), oldEd.z()), oldEd.state());
                                    }
                                }
                            }
                        }
                    }
                    List<ChunkSectionBatchWriter.BlockEdit> fullProg = expandProgressiveDawnEdits(ow, reg, e, cfg, grid, fieldStore);
                    int limit = Math.min(fullProg.size(), Math.max(0, e.placedBlocks()));
                    for (int i = 0; i < limit; i++) {
                        ChunkSectionBatchWriter.BlockEdit ed = fullProg.get(i);
                        targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
                    }
                    if (limit == 0 && (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                            || e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                            || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD)) {
                        if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                                && e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
                            int[] firstPt = e.roadCenterline().get(0);
                            int[] lastPt = e.roadCenterline().get(e.roadCenterline().size() - 1);
                            targetMap.put(new BlockPos(firstPt[0], Math.max(cfg.minCutY(), firstPt[1] + 1), firstPt[2]),
                                    StarfallRegistry.FORT_FRAME.get().defaultBlockState());
                            targetMap.put(new BlockPos(lastPt[0], Math.max(cfg.minCutY(), lastPt[1] + 1), lastPt[2]),
                                    StarfallRegistry.FORT_FRAME.get().defaultBlockState());
                        } else if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                                && e.blueprintId() != null && e.blueprintId().startsWith("wall/")
                                && dawnProgSite != null && !dawnProgSite.plannedBlocks().isEmpty()) {
                            FieldConstructionStore.SavedBlock first = dawnProgSite.plannedBlocks().get(0);
                            FieldConstructionStore.SavedBlock last = dawnProgSite.plannedBlocks().get(dawnProgSite.plannedBlocks().size() - 1);
                            for (FieldConstructionStore.SavedBlock sb : dawnProgSite.plannedBlocks()) {
                                if (sb.x() == first.x() && sb.z() == first.z() && sb.y() < first.y()) first = sb;
                                if (sb.x() == last.x() && sb.z() == last.z() && sb.y() < last.y()) last = sb;
                            }
                            targetMap.put(new BlockPos(first.x(), Math.max(cfg.minCutY(), first.y()), first.z()),
                                    StarfallRegistry.FORT_FRAME.get().defaultBlockState());
                            targetMap.put(new BlockPos(last.x(), Math.max(cfg.minCutY(), last.y()), last.z()),
                                    StarfallRegistry.FORT_FRAME.get().defaultBlockState());
                        } else {
                            int markerY = Math.max(cfg.minCutY(), (e.minY() + 1 <= e.maxY()) ? e.minY() + 1 : e.minY());
                            int cx = (e.minX() + e.maxX()) / 2;
                            int cz = (e.minZ() + e.maxZ()) / 2;
                            int[][] corners = {{e.minX(), e.minZ()}, {e.maxX(), e.minZ()}, {e.minX(), e.maxZ()}, {e.maxX(), e.maxZ()}, {cx, cz}};
                            for (int[] c : corners) {
                                targetMap.put(new BlockPos(c[0], markerY, c[1]), StarfallRegistry.FORT_FRAME.get().defaultBlockState());
                            }
                        }
                    }
                } else {
                    int clearFromY = cfg.minCutY();
                    if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                        BlueprintManifest.TemplateDef def = BlueprintManifest.get().templates().get(e.blueprintId());
                        int floorY = e.originY() + (def != null ? def.groundY() : 0);
                        clearFromY = Math.max(cfg.minCutY(), floorY + 1);
                    }
                    for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid, fieldStore)) {
                        if (ed.y() < clearFromY) continue;
                        BlockState revertState = clearBlockState(grid, ed.x(), ed.y(), ed.z());
                        targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), revertState);
                    }
                }
            }
        }
        // Pass 3C: re-stamp dirty/changed materialized structures (HQ_PERIMETER already applied in Pass 3A-perim)
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized() || e.kind() == StructureRegistry.StructureKind.HQ_PERIMETER) continue;
            if (!entriesNeedingRestamp.contains(e.id())) {
                continue;
            }
            for (ChunkSectionBatchWriter.BlockEdit ed : expandBaselineForEntry(ow, reg, e, cfg, grid, fieldStore)) {
                targetMap.put(new BlockPos(ed.x(), ed.y(), ed.z()), ed.state());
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

        final DawnDiffCodec.DawnStructureDiffFile completedDiffFile = diffFile;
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
                    if (completedDiffFile != null && completedDiffFile.emplacements() != null) {
                        for (DawnDiffCodec.EmplacementDawnSnapshot em : completedDiffFile.emplacements()) {
                            HeavyCrateDeploymentService.ensureDawnEmplacementAlive(ow, data, em);
                        }
                    }
                    for (FieldConstructionStore.FieldSiteRecord fs : data.getFieldConstructionStore().allSites()) {
                        if ("PLAYER_EMPLACEMENT".equals(fs.kindName()) && !fs.entityAliveAtDawn()) {
                            HeavyCrateDeploymentService.discardEmplacementEntities(
                                    ow, fs.structureId(), fs.linkedEntityUuid(), fs.entityX(), fs.entityY(), fs.entityZ()
                            );
                        }
                    }
                    data.getFieldConstructionStore().removeGhostsDamagedAfterDay(dayNumber);
                    SupplyConvoyManager.restoreDawn(server, ow, data, dayNumber);
                    DefenseManager.restoreDawn(server, ow, data, dayNumber);
                    CompanionAndMerchantManager.restoreDawn(server, ow, data, dayNumber);
                    WarfrontManager.restoreDawn(server, ow, data, dayNumber);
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

    private static List<ChunkSectionBatchWriter.BlockEdit> expandProgressiveDawnEdits(
            ServerLevel ow,
            StructureRegistry reg,
            StructureRegistry.StructureEntry e,
            BuildingConfig cfg,
            TerrainGrid grid,
            FieldConstructionStore fieldStore
    ) {
        if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
            return BuildingEngineManager.rebuildSlotEdits(e, cfg);
        }
        return expandBaselineForEntry(ow, reg, e, cfg, grid, fieldStore);
    }

    private static List<ChunkSectionBatchWriter.BlockEdit> expandBaselineForEntry(
            ServerLevel ow,
            StructureRegistry reg,
            StructureRegistry.StructureEntry e,
            BuildingConfig cfg,
            TerrainGrid grid,
            FieldConstructionStore fieldStore
    ) {
        if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                || e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
            FieldConstructionStore.FieldSiteRecord site = fieldStore != null ? fieldStore.getSite(e.id()) : null;
            if (site != null && !site.plannedBlocks().isEmpty()) {
                List<ChunkSectionBatchWriter.BlockEdit> out = new ArrayList<>(site.plannedBlocks().size());
                for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                    out.add(new ChunkSectionBatchWriter.BlockEdit(sb.x(), sb.y(), sb.z(), NbtBlueprintCache.parseBlockSpec(sb.blockSpec())));
                }
                return out;
            }
        }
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

    private static StructureRegistry.BuildState parseBuildState(String name, boolean materialized) {
        if (name != null && !name.isBlank()) {
            try {
                return StructureRegistry.BuildState.valueOf(name);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return materialized ? StructureRegistry.BuildState.COMPLETED : StructureRegistry.BuildState.PLANNED;
    }

    private static StructureRegistry.ConstructionMode parseConstructionMode(String name) {
        if (name != null && !name.isBlank()) {
            try {
                return StructureRegistry.ConstructionMode.valueOf(name);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return StructureRegistry.ConstructionMode.INSTANT_SLICED;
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

    public static String lookupBaselineBlockSpec(
            ServerLevel ow,
            CampaignSavedData data,
            StructureRegistry.StructureEntry e,
            BlockPos pos
    ) {
        if (ow == null || data == null || e == null || pos == null) return null;
        String cacheKey = e.id() + "|" + e.blueprintId() + "|" + e.tier() + "|" + e.originX() + "," + e.originY() + "," + e.originZ() + "," + e.rotation();
        Map<Long, String> map = BASELINE_POS_CACHE.get(cacheKey);
        if (map == null) {
            BuildingEngineManager.ensureBlueprintsLoaded();
            BuildingConfig cfg = StarfallConfig.get().buildings();
            TerrainGrid grid = BuildingEngineManager.createBackgroundTerrainGrid(ow);
            List<ChunkSectionBatchWriter.BlockEdit> edits = expandBaselineForEntry(
                    ow, data.getStructureRegistry(), e, cfg, grid, data.getFieldConstructionStore()
            );
            Map<Long, String> built = new HashMap<>(edits.size());
            for (ChunkSectionBatchWriter.BlockEdit ed : edits) {
                if (ed.state() != null && !ed.state().isAir()) {
                    built.put(BlockPos.asLong(ed.x(), ed.y(), ed.z()), NbtBlueprintCache.serializeBlockState(ed.state()));
                }
            }
            BASELINE_POS_CACHE.put(cacheKey, built);
            map = built;
        }
        return map.get(pos.asLong());
    }

    public static String lookupTemplateBlockSpec(
            String templateId,
            int originX,
            int originY,
            int originZ,
            int rotation,
            BlockPos pos
    ) {
        if (templateId == null || templateId.isBlank() || pos == null) return null;
        String cacheKey = "tpl|" + templateId + "|" + originX + "," + originY + "," + originZ + "," + rotation;
        Map<Long, String> map = BASELINE_POS_CACHE.get(cacheKey);
        if (map == null) {
            BuildingEngineManager.ensureBlueprintsLoaded();
            BuildingConfig cfg = StarfallConfig.get().buildings();
            List<ChunkSectionBatchWriter.BlockEdit> edits = NbtBlueprintCache.expandTemplateToEdits(
                    templateId, originX, originY, originZ, rotation, cfg
            );
            Map<Long, String> built = new HashMap<>(edits.size());
            for (ChunkSectionBatchWriter.BlockEdit ed : edits) {
                if (ed.state() != null && !ed.state().isAir()) {
                    built.put(BlockPos.asLong(ed.x(), ed.y(), ed.z()), NbtBlueprintCache.serializeBlockState(ed.state()));
                }
            }
            BASELINE_POS_CACHE.put(cacheKey, built);
            map = built;
        }
        return map.get(pos.asLong());
    }

    public static boolean isSiteInLatestDawn(MinecraftServer server, CampaignSavedData data, String structureId) {
        if (server == null || data == null || structureId == null || structureId.isBlank()) return false;
        DawnSnapshot latest = data.getDawnSnapshots().latest();
        int dawnDay = latest != null ? latest.dayNumber() : 0;
        if (dawnDay <= 0) return false;
        try {
            byte[] raw = DawnDiffCodec.readFieldDayBytes(getDawnDir(server), dawnDay);
            if (raw != null && raw.length > 0) {
                FieldConstructionStore dawnFs = new FieldConstructionStore();
                dawnFs.loadCompressedBytes(raw);
                return dawnFs.getSite(structureId) != null;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static void clearPostDawnDirtyAt(CampaignSavedData data, BlockPos pos) {
        if (pos == null) return;
        BlockPos imm = pos.immutable();
        POST_DAWN_DIRTY.remove(imm);
        POST_DAWN_ORIGINALS.remove(imm);
        if (data != null) {
            data.removePostDawnDirtyOriginal(imm.asLong());
        }
    }
}
