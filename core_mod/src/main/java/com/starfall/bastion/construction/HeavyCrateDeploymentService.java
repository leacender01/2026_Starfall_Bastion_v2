package com.starfall.bastion.construction;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.ChunkSectionBatchWriter;
import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.SlicedBuildScheduler;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Handles Heavy Sapper Crates (foxhole_crate, fort_frame, mg_emplacement, field_artillery),
 * FCP/SBW emplacement entity lifecycle, ammo resupply, and conservation-safe lossless salvage.
 */
public final class HeavyCrateDeploymentService {
    public static final String TAG_PREFIX = "starfall_emplacement:";
    public static final String TAG_NO_INITIAL_AMMO = "starfall_no_initial_ammo";
    private static final Set<UUID> IN_FLIGHT_SPAWNS = ConcurrentHashMap.newKeySet();
    private static final Map<String, Integer> PENDING_NO_INITIAL_AMMO = new ConcurrentHashMap<>();
    private static final Map<UUID, Integer> LAST_ARTILLERY_RELOAD_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Integer> ZIS3_SHELL_INDEX = Map.of(
            "superbwarfare:large_shell_ap", 0,
            "superbwarfare:large_shell_he", 1,
            "superbwarfare:large_shell_cm", 2,
            "superbwarfare:large_shell_gs", 3,
            "superbwarfare:large_shell_wp", 4
    );
    private static final Map<String, String> ZIS3_SHELL_LABELS = Map.of(
            "superbwarfare:large_shell_ap", "AP 穿甲彈",
            "superbwarfare:large_shell_he", "HE 高爆彈",
            "superbwarfare:large_shell_cm", "CM 子母彈",
            "superbwarfare:large_shell_gs", "GS 霰彈",
            "superbwarfare:large_shell_wp", "WP 白磷彈"
    );

    private HeavyCrateDeploymentService() {}

    public static boolean hasNoInitialAmmoTag(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        return cd != null && cd.contains(TAG_NO_INITIAL_AMMO) && cd.copyTag().getBoolean(TAG_NO_INITIAL_AMMO);
    }

    public static ItemStack createTaggedUsedCrate(String itemId) {
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return ItemStack.EMPTY;
        ItemStack st = new ItemStack(item, 1);
        CustomData.update(DataComponents.CUSTOM_DATA, st, tag -> tag.putBoolean(TAG_NO_INITIAL_AMMO, true));
        return st;
    }

    public static void onRightClickCrateBlockPrePlace(PlayerInteractEvent.RightClickBlock event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        ItemStack stack = event.getItemStack();
        if (stack.isEmpty()) return;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (!StarfallRegistry.MOD_ID.equals(key.getNamespace())) return;
        if (StarfallConfig.get().construction().findCrate(key.getPath()) == null) return;
        String mapKey = sp.getUUID() + ":" + key.getPath();
        if (hasNoInitialAmmoTag(stack)) {
            PENDING_NO_INITIAL_AMMO.put(mapKey, sl.getServer().getTickCount());
        } else {
            PENDING_NO_INITIAL_AMMO.remove(mapKey);
        }
    }

    public static void onCrateBlockPlaced(BlockEvent.EntityPlaceEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;

        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(event.getPlacedBlock().getBlock());
        if (!StarfallRegistry.MOD_ID.equals(key.getNamespace())) return;

        ConstructionConfig cfg = StarfallConfig.get().construction();
        ConstructionConfig.HeavyCrateConfig crate = cfg.findCrate(key.getPath());
        if (crate == null) return;

        BlockPos pos = event.getPos();
        BlockState prevState = event.getBlockSnapshot() != null
                ? event.getBlockSnapshot().getState()
                : Blocks.AIR.defaultBlockState();
        int facingDeg = playerLookToBlueprintRotation(sp);
        String mapKey = sp.getUUID() + ":" + crate.crateId();
        Integer recordedTick = PENDING_NO_INITIAL_AMMO.remove(mapKey);
        boolean suppressInitialAmmo = recordedTick != null && Math.abs(sl.getServer().getTickCount() - recordedTick) <= 2;

        CoreCampaignManager.ActionResult res = deployCrateAt(
                sl, sp, pos, crate.crateId(), facingDeg, false, prevState, suppressInitialAmmo
        );
        if (!res.ok()) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c" + res.message()), true);
        } else {
            sp.displayClientMessage(Component.literal("§a" + res.message()), true);
        }
    }

    public static CoreCampaignManager.ActionResult deployCrateAt(
            ServerLevel ow,
            ServerPlayer player,
            BlockPos pos,
            String rawCrateId,
            int facingDeg,
            boolean consumeCrateItemFromInventory,
            BlockState replaceMarkerPrevState
    ) {
        return deployCrateAt(ow, player, pos, rawCrateId, facingDeg, consumeCrateItemFromInventory, replaceMarkerPrevState, false);
    }

    public static CoreCampaignManager.ActionResult deployCrateAt(
            ServerLevel ow,
            ServerPlayer player,
            BlockPos pos,
            String rawCrateId,
            int facingDeg,
            boolean consumeCrateItemFromInventory,
            BlockState replaceMarkerPrevState,
            boolean suppressInitialAmmo
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING) {
            return new CoreCampaignManager.ActionResult(false, "請先完成基地選址確認，再展開重型工兵貨箱。");
        }

        BuildingEngineManager.ensureBlueprintsLoaded();
        ConstructionConfig cfg = StarfallConfig.get().construction();
        BuildingConfig bCfg = StarfallConfig.get().buildings();
        ConstructionConfig.HeavyCrateConfig crate = cfg.findCrate(rawCrateId);
        if (crate == null) {
            return new CoreCampaignManager.ActionResult(false, "未知重型工兵貨箱：" + rawCrateId);
        }

        BlueprintManifest.TemplateDef td = BlueprintManifest.get().templates().get(crate.blueprintId());
        if (td == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到陣地藍圖：" + crate.blueprintId());
        }

        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();

        FrontlineCorridorLogic.CorridorEvaluation eval = FrontlineCorridorLogic.evaluate(
                reg, data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cfg
        );
        if (crate.corridorRequired() && eval.hasAnchors() && !eval.insideCorridor()) {
            return new CoreCampaignManager.ActionResult(false, String.format(
                    "戰線走廊封鎖：距離最近友軍據點 %.0fm（上限 %dm），僅散兵坑箱可於走廊外展開！",
                    eval.distanceToNearestAnchor(), eval.corridorHalfWidth()
            ));
        }

        int localSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, pos.getX(), pos.getZ());
        boolean isFortFrame = "fort_frame".equals(crate.crateId()) || "bunker_crate".equals(crate.crateId());
        FrontlineCorridorLogic.HeightCheckResult hr = FrontlineCorridorLogic.checkOutdoorHeight(
                eval.insideFriendlyBaseBounds(), pos.getY(), localSurf, isFortFrame, cfg
        );
        if (!hr.allowed()) {
            return new CoreCampaignManager.ActionResult(false, hr.reason());
        }

        if (crate.maxCap() > 0 && store.countActiveSitesByCrate(crate.crateId()) >= crate.maxCap()) {
            return new CoreCampaignManager.ActionResult(false, crate.label() + " 已達戰地部署上限 (" + crate.maxCap() + " 座)。");
        }

        Rotation rot = NbtBlueprintCache.toRotation(facingDeg);
        int rotSx = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? td.sizeZ() : td.sizeX();
        int rotSz = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? td.sizeX() : td.sizeZ();
        int ox = pos.getX() - rotSx / 2;
        int oz = pos.getZ() - rotSz / 2;
        int oy = Math.max(bCfg.minWritableY(), pos.getY() - 1 - td.groundY());
        int minX = ox;
        int minY = Math.max(bCfg.minWritableY(), oy);
        int minZ = oz;
        int maxX = ox + rotSx - 1;
        int maxY = oy + td.sizeY() - 1;
        int maxZ = oz + rotSz - 1;

        // Protect HQ facilities, perimeter walls, gates, outposts, enemy bases, mine spurs, core altar, and existing emplacements from overwrite
        BlockPos.MutableBlockPos overlapPos = new BlockPos.MutableBlockPos();
        for (StructureRegistry.StructureEntry hit : reg.all()) {
            if (!boxesOverlapXZ(minX, minZ, maxX, maxZ, hit.minX(), hit.minZ(), hit.maxX(), hit.maxZ())
                    || maxY < hit.minY() || minY > hit.maxY()) {
                continue;
            }
            if (hit.kind() == StructureRegistry.StructureKind.HQ_PERIMETER) {
                int ox0 = Math.max(minX, hit.minX()), ox1 = Math.min(maxX, hit.maxX());
                int oy0 = Math.max(minY, hit.minY()), oy1 = Math.min(maxY, hit.maxY());
                int oz0 = Math.max(minZ, hit.minZ()), oz1 = Math.min(maxZ, hit.maxZ());
                for (int yy = oy0; yy <= oy1; yy++) {
                    for (int zz = oz0; zz <= oz1; zz++) {
                        for (int xx = ox0; xx <= ox1; xx++) {
                            if (CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, xx, yy, zz)) {
                                return new CoreCampaignManager.ActionResult(false, "與基地外牆或護城構造重疊，無法展開 " + crate.label() + "。");
                            }
                        }
                    }
                }
                continue;
            }
            if (hit.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    || hit.kind() == StructureRegistry.StructureKind.HQ_GATE
                    || hit.kind() == StructureRegistry.StructureKind.HQ_BASTION
                    || hit.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || hit.kind() == StructureRegistry.StructureKind.SEA_HARBOR
                    || hit.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                    || hit.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                    || hit.kind() == StructureRegistry.StructureKind.POI
                    || hit.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT) {
                return new CoreCampaignManager.ActionResult(false, "與受保護結構或既有陣地重疊，無法展開 " + crate.label() + "。");
            }
            if (hit.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                FieldConstructionStore.FieldSiteRecord hs = store.getSite(hit.id());
                int ox0 = Math.max(minX, hit.minX()), ox1 = Math.min(maxX, hit.maxX());
                int oy0 = Math.max(minY, hit.minY()), oy1 = Math.min(maxY, hit.maxY());
                int oz0 = Math.max(minZ, hit.minZ()), oz1 = Math.min(maxZ, hit.maxZ());
                for (int yy = oy0; yy <= oy1; yy++) {
                    for (int zz = oz0; zz <= oz1; zz++) {
                        for (int xx = ox0; xx <= ox1; xx++) {
                            if (FieldConstructionStore.doesSiteFootprintContain(hit, hs, xx, yy, zz)) {
                                return new CoreCampaignManager.ActionResult(false, "與既有礦脈支路重疊，無法展開 " + crate.label() + "。");
                            }
                        }
                    }
                }
                continue;
            }
            if (hit.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION) {
                FieldConstructionStore.FieldSiteRecord hs = store.getSite(hit.id());
                if (hit.blueprintId() != null && hit.blueprintId().startsWith("wall/") && hs != null && !hs.plannedBlocks().isEmpty()) {
                    for (FieldConstructionStore.SavedBlock sb : hs.plannedBlocks()) {
                        if (sb.x() >= minX && sb.x() <= maxX && sb.y() >= minY && sb.y() <= maxY && sb.z() >= minZ && sb.z() <= maxZ) {
                            return new CoreCampaignManager.ActionResult(false, "與既有牆體/工事重疊，無法展開 " + crate.label() + "。");
                        }
                    }
                } else {
                    return new CoreCampaignManager.ActionResult(false, "與既有牆體/工事重疊，無法展開 " + crate.label() + "。");
                }
            }
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    BlockState st = ow.getBlockState(mpos.set(x, y, z));
                    if (st.is(StarfallRegistry.BASTION_CORE.get()) || st.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                        return new CoreCampaignManager.ActionResult(false, "範圍內包含核心祭壇或遺物箱，禁止覆蓋。");
                    }
                }
            }
        }

        EntityType<?> emplEntityType = null;
        if (crate.entityType() != null && !crate.entityType().isBlank()) {
            ResourceLocation etRl = ResourceLocation.tryParse(crate.entityType());
            emplEntityType = etRl != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(etRl).orElse(null) : null;
            if (emplEntityType == null) {
                return new CoreCampaignManager.ActionResult(false, "找不到軍工陣地實體：" + crate.entityType());
            }
        }

        boolean chargeCosts = player != null && !player.isCreative();
        String crateItemId = StarfallRegistry.MOD_ID + ":" + crate.crateId();
        boolean effectiveSuppressInitialAmmo = suppressInitialAmmo;
        ItemStack consumedTaggedStack = ItemStack.EMPTY;
        if (chargeCosts) {
            if (consumeCrateItemFromInventory) {
                consumedTaggedStack = findFirstPlayerItem(player, crateItemId);
                if (consumedTaggedStack.isEmpty()) {
                    return new CoreCampaignManager.ActionResult(false, "背包缺少 " + crate.label() + "。");
                }
                if (hasNoInitialAmmoTag(consumedTaggedStack)) {
                    effectiveSuppressInitialAmmo = true;
                }
            }
            if (crate.creditsCost() > 0) {
                var split = ConstructionLedgerLogic.planCreditSplit(
                        data.getLedger().getCredits(player.getUUID()),
                        data.getLedger().getTeamTreasuryCredits(),
                        crate.creditsCost()
                );
                if (!split.affordable()) {
                    return new CoreCampaignManager.ActionResult(false, "信用幣不足（需 " + crate.creditsCost() + "，缺 " + split.shortfall() + "）。");
                }
            }
            if (crate.alloyCost() > 0 && BuildingEngineManager.countPlayerAlloy(player) < crate.alloyCost()) {
                return new CoreCampaignManager.ActionResult(false, "精煉合金錠不足（需 " + crate.alloyCost() + "）。");
            }
        }

        // Restore marker block state first so original terrain snapshot is clean
        if (replaceMarkerPrevState != null) {
            ow.setBlock(pos, replaceMarkerPrevState, 3);
        }

        ConstructionLedgerLogic.CreditSplitPlan creditPlan = null;
        if (chargeCosts) {
            if (consumeCrateItemFromInventory && !consumePlayerItem(player, crateItemId, 1)) {
                return new CoreCampaignManager.ActionResult(false, "扣除重型貨箱失敗。");
            }
            if (crate.creditsCost() > 0) {
                creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(data.getLedger(), player.getUUID(), crate.creditsCost());
                if (creditPlan == null) {
                    if (consumeCrateItemFromInventory) {
                        if (effectiveSuppressInitialAmmo) giveStackSafe(player, createTaggedUsedCrate(crateItemId));
                        else giveItemSafe(player, crateItemId, 1);
                    }
                    return new CoreCampaignManager.ActionResult(false, "信用幣扣款失敗。");
                }
            }
            if (crate.alloyCost() > 0 && !BuildingEngineManager.consumePlayerAlloy(player, crate.alloyCost())) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player.getUUID(), creditPlan);
                if (consumeCrateItemFromInventory) {
                    if (effectiveSuppressInitialAmmo) giveStackSafe(player, createTaggedUsedCrate(crateItemId));
                    else giveItemSafe(player, crateItemId, 1);
                }
                return new CoreCampaignManager.ActionResult(false, "精煉合金錠扣款失敗。");
            }
        }

        // Build full edit plan (clear ONLY non-air interior blocks above floor + blueprint voxels)
        List<ChunkSectionBatchWriter.BlockEdit> tplEdits = NbtBlueprintCache.expandTemplateToEdits(
                crate.blueprintId(), ox, oy, oz, facingDeg, bCfg
        );
        Map<Long, ChunkSectionBatchWriter.BlockEdit> editMap = new LinkedHashMap<>();
        int floorY = Math.max(bCfg.minWritableY(), oy + td.groundY());
        for (int y = Math.max(bCfg.minCutY(), floorY + 1); y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    ow.getChunk(x >> 4, z >> 4);
                    if (!ow.getBlockState(mpos.set(x, y, z)).isAir()) {
                        editMap.put(BlockPos.asLong(x, y, z), new ChunkSectionBatchWriter.BlockEdit(x, y, z, Blocks.AIR.defaultBlockState()));
                    }
                }
            }
        }
        for (ChunkSectionBatchWriter.BlockEdit ed : tplEdits) {
            editMap.put(BlockPos.asLong(ed.x(), ed.y(), ed.z()), ed);
        }
        List<ChunkSectionBatchWriter.BlockEdit> orderedEdits = new ArrayList<>(editMap.values());
        orderedEdits.sort(Comparator
                .comparingInt(ChunkSectionBatchWriter.BlockEdit::y)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::z)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::x));

        // Capture original terrain snapshot before any block edits
        List<FieldConstructionStore.SavedBlock> origTerrain = new ArrayList<>();
        List<FieldConstructionStore.SavedBlock> plannedSaved = new ArrayList<>(orderedEdits.size());
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int x = minX; x <= maxX; x++) {
                    ow.getChunk(x >> 4, z >> 4);
                    BlockState curSt = ow.getBlockState(mpos.set(x, y, z));
                    origTerrain.add(new FieldConstructionStore.SavedBlock(x, y, z, NbtBlueprintCache.serializeBlockState(curSt)));
                }
            }
        }
        for (ChunkSectionBatchWriter.BlockEdit ed : orderedEdits) {
            plannedSaved.add(new FieldConstructionStore.SavedBlock(ed.x(), ed.y(), ed.z(), NbtBlueprintCache.serializeBlockState(ed.state())));
        }

        String prefix = emplEntityType != null ? "empl" : (crate.progressive() ? "fort" : "foxhole");
        String structId = store.allocateStructureId(prefix);
        StructureRegistry.StructureKind kind = emplEntityType != null
                ? StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                : StructureRegistry.StructureKind.PLAYER_FORTIFICATION;
        int day = Math.max(1, data.getDayNumber());

        String entityUuidStr = "";
        double ex = ox + rotSx * 0.5;
        double ey = floorY + crate.entityOffsetY();
        double ez = oz + rotSz * 0.5;
        boolean entityAlive = false;

        boolean useProgressive = orderedEdits.size() > 1 && crate.progressive();
        int initialPlaced = 0;
        if (useProgressive) {
            // Clear replaceable vegetation inside the pit volume immediately so stray grass cannot linger inside fortifications
            for (int cy = Math.max(bCfg.minCutY(), floorY + 1); cy <= maxY; cy++) {
                for (int cz = minZ; cz <= maxZ; cz++) {
                    for (int cx = minX; cx <= maxX; cx++) {
                        BlockState curSt = ow.getBlockState(mpos.set(cx, cy, cz));
                        if (!curSt.isAir() && curSt.canBeReplaced() && !curSt.liquid()) {
                            ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
                        }
                    }
                }
            }
            // Foxhole fast deployment: materialize ground floor right away so player sees the 5x5 footprint and finishes in 1-2 strikes
            if ("foxhole_crate".equals(crate.crateId())) {
                int floorCount = 0;
                while (floorCount < orderedEdits.size() && orderedEdits.get(floorCount).y() <= floorY) {
                    floorCount++;
                }
                if (floorCount > 0 && floorCount < orderedEdits.size()) {
                    ChunkSectionBatchWriter.applyBatch(ow, orderedEdits, 0, floorCount, Long.MAX_VALUE, bCfg);
                    initialPlaced = floorCount;
                }
            }
            // Place starter fort_frame skeleton markers at corners/center so player sees and strikes the progressive site
            BlockState frameState = StarfallRegistry.FORT_FRAME.get().defaultBlockState();
            int markerY = Math.max(bCfg.minCutY(), floorY + 1);
            int[][] corners = {{minX, minZ}, {maxX, minZ}, {minX, maxZ}, {maxX, maxZ}, {pos.getX(), pos.getZ()}};
            for (int[] c : corners) {
                BlockState cs = ow.getBlockState(mpos.set(c[0], markerY, c[1]));
                if (cs.isAir() || (cs.canBeReplaced() && !cs.liquid())) {
                    ow.setBlock(mpos, frameState, 3);
                }
            }
            reg.register(new StructureRegistry.StructureEntry(
                    structId, kind, crate.blueprintId(), "",
                    1, 1, ox, oy, oz, facingDeg,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.PROGRESSIVE_SITE,
                    initialPlaced, Math.max(1, orderedEdits.size()), false, day, List.of(), 0
            ));
        } else {
            ChunkSectionBatchWriter.applyBatch(ow, orderedEdits, 0, orderedEdits.size(), Long.MAX_VALUE, bCfg);
            if (emplEntityType != null) {
                Entity spawned = spawnEmplacementEntity(ow, emplEntityType, structId, ex, ey, ez, blueprintRotationToEntityYaw(facingDeg), effectiveSuppressInitialAmmo);
                if (spawned == null) {
                    // Rollback terrain & refund cleanly if entity spawn failed
                    restoreOriginalTerrain(ow, origTerrain, bCfg);
                    if (chargeCosts) {
                        if (consumeCrateItemFromInventory) {
                            if (effectiveSuppressInitialAmmo) giveStackSafe(player, createTaggedUsedCrate(crateItemId));
                            else giveItemSafe(player, crateItemId, 1);
                        }
                        ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player.getUUID(), creditPlan);
                        if (crate.alloyCost() > 0) giveItemSafe(player, StarfallRegistry.MOD_ID + ":refined_alloy_ingot", crate.alloyCost());
                    }
                    return new CoreCampaignManager.ActionResult(false, "軍工實體生成失敗，已還原地形與退還物品。");
                }
                entityUuidStr = spawned.getUUID().toString();
                entityAlive = true;
            }
            reg.register(new StructureRegistry.StructureEntry(
                    structId, kind, crate.blueprintId(), "",
                    1, 1, ox, oy, oz, facingDeg,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.COMPLETED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    orderedEdits.size(), Math.max(1, orderedEdits.size()), true, day, List.of(), 0
            ));
        }

        long recCredits = chargeCosts ? crate.creditsCost() : 0L;
        long recTreasuryCredits = (chargeCosts && creditPlan != null) ? creditPlan.fromTreasury() : 0L;
        int recAlloy = chargeCosts ? crate.alloyCost() : 0;
        String recCrateItem = chargeCosts ? crateItemId : "";
        FieldConstructionStore.FieldSiteRecord siteRec = new FieldConstructionStore.FieldSiteRecord(
                structId,
                kind.name(),
                crate.blueprintId(),
                crate.crateId(),
                player != null ? player.getUUID().toString() : "",
                day,
                useProgressive ? 0L : ow.getGameTime(),
                recCredits,
                recAlloy,
                0L,
                recCrateItem,
                recTreasuryCredits,
                facingDeg,
                entityUuidStr,
                crate.entityType(),
                ex, ey, ez,
                entityAlive,
                plannedSaved,
                origTerrain,
                List.of(),
                0,
                effectiveSuppressInitialAmmo
        );
        store.putSite(siteRec);
        if (!useProgressive && emplEntityType != null) {
            Entity bound = findBoundEmplacementEntity(ow, siteRec);
            configureAmmoBoxAndInitialAmmo(ow, data, reg.get(structId), siteRec, crate, bound, player, true);
        }
        data.setDirty();
        if (player != null) {
            RepairHammerService.syncNearbyGhostsToPlayer(data, player);
        }
        ow.playSound(null, pos, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.8f, 1.1f);

        if (useProgressive) {
            int pct = (int) Math.round((initialPlaced * 100.0) / Math.max(1, orderedEdits.size()));
            return new CoreCampaignManager.ActionResult(true, crate.label() + " 已展開工地框架，請使用建築槌 Shift+右鍵 敲擊推進施工 (" + pct + "%)。");
        }
        return new CoreCampaignManager.ActionResult(true, crate.label() + " 已展開部署 (" + structId + ")。");
    }

    public static void spawnBoundEmplacementOnCompletion(
            ServerLevel ow,
            CampaignSavedData data,
            FieldConstructionStore.FieldSiteRecord site
    ) {
        spawnBoundEmplacementOnCompletion(ow, data, site, null);
    }

    public static void spawnBoundEmplacementOnCompletion(
            ServerLevel ow,
            CampaignSavedData data,
            FieldConstructionStore.FieldSiteRecord site,
            ServerPlayer completingPlayer
    ) {
        if (ow == null || data == null || site == null) return;
        if (!"PLAYER_EMPLACEMENT".equals(site.kindName())) return;
        if (site.linkedEntityType() == null || site.linkedEntityType().isBlank()) return;
        Entity existing = findBoundEmplacementEntity(ow, site);
        if (existing != null && existing.isAlive()) return;
        ResourceLocation rl = ResourceLocation.tryParse(site.linkedEntityType());
        EntityType<?> et = rl != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(rl).orElse(null) : null;
        if (et == null) return;
        discardEmplacementEntities(ow, site.structureId(), site.linkedEntityUuid(), site.entityX(), site.entityY(), site.entityZ());
        Entity spawned = spawnEmplacementEntity(
                ow, et, site.structureId(), site.entityX(), site.entityY(), site.entityZ(),
                blueprintRotationToEntityYaw(site.facingDeg()), site.suppressInitialAmmo()
        );
        if (spawned != null) {
            FieldConstructionStore.FieldSiteRecord boundSite = site.withEntityBinding(
                    spawned.getUUID().toString(), site.linkedEntityType(),
                    site.entityX(), site.entityY(), site.entityZ(), true
            );
            data.getFieldConstructionStore().putSite(boundSite);
            ConstructionConfig.HeavyCrateConfig crate = StarfallConfig.get().construction().findCrate(site.crateId());
            if (crate != null) {
                configureAmmoBoxAndInitialAmmo(
                        ow, data, data.getStructureRegistry().get(site.structureId()),
                        boundSite, crate, spawned, completingPlayer, true
                );
            }
            data.setDirty();
        }
    }

    public static AmmoSupplyCrateBlockEntity findAmmoBoxInSite(ServerLevel ow, StructureRegistry.StructureEntry entry) {
        if (ow == null || entry == null) return null;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = entry.minY(); y <= entry.maxY(); y++) {
            for (int z = entry.minZ(); z <= entry.maxZ(); z++) {
                for (int x = entry.minX(); x <= entry.maxX(); x++) {
                    BlockEntity be = ow.getBlockEntity(mpos.set(x, y, z));
                    if (be instanceof AmmoSupplyCrateBlockEntity box) {
                        return box;
                    }
                }
            }
        }
        return null;
    }

    private static void configureAmmoBoxAndInitialAmmo(
            ServerLevel ow,
            CampaignSavedData data,
            StructureRegistry.StructureEntry entry,
            FieldConstructionStore.FieldSiteRecord site,
            ConstructionConfig.HeavyCrateConfig crate,
            Entity spawned,
            ServerPlayer player,
            boolean isInitialLoad
    ) {
        if (crate == null) return;
        AmmoSupplyCrateBlockEntity box = findAmmoBoxInSite(ow, entry);
        String buyAmmo = (crate.resupplyAmmoItem() != null && !crate.resupplyAmmoItem().isBlank())
                ? crate.resupplyAmmoItem()
                : crate.initialAmmoItem();
        int buyQty = crate.initialAmmoCount() > 0 ? crate.initialAmmoCount() : Math.max(1, crate.resupplyAmmoCount());
        if (box != null) {
            box.configure(site.structureId(), buyAmmo, buyQty, Math.max(1, crate.resupplyCredits()));
        }
        if (!isInitialLoad) return;

        ServerPlayer recipient = player;
        if (recipient == null && site.ownerUuid() != null && !site.ownerUuid().isBlank()) {
            try {
                recipient = ow.getServer().getPlayerList().getPlayer(UUID.fromString(site.ownerUuid()));
            } catch (IllegalArgumentException ignored) {
            }
        }

        if (site.suppressInitialAmmo()) {
            if (recipient != null) {
                recipient.sendSystemMessage(Component.literal(
                        "§e[陣地戰備] §f此貨箱為回收重部署，不附帶免費初始彈藥（可打開軍需彈藥補給箱購買或 Shift+建築槌補彈）。"
                ));
            }
            return;
        }
        if (crate.initialAmmoCount() > 0 && crate.initialAmmoItem() != null && !crate.initialAmmoItem().isBlank()) {
            if (box != null) {
                ResourceLocation rl = ResourceLocation.tryParse(crate.initialAmmoItem());
                Item ammoItem = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
                if (ammoItem != Items.AIR) {
                    int rem = box.insertAmmo(new ItemStack(ammoItem, crate.initialAmmoCount()));
                    if (rem > 0) {
                        deliverReserveAmmo(ow, spawned, site, recipient, crate.initialAmmoItem(), rem, false);
                    }
                    if (recipient != null) {
                        recipient.sendSystemMessage(Component.literal(String.format(
                                "§b[陣地戰備] §f已於砲位「軍需彈藥補給箱」內配置 %d 發初始高爆備彈（右鍵開箱可領取或購買補彈）。",
                                crate.initialAmmoCount()
                        )));
                    }
                    return;
                }
            }
            deliverReserveAmmo(ow, spawned, site, recipient, crate.initialAmmoItem(), crate.initialAmmoCount(), true);
        }
    }

    private static void deliverReserveAmmo(
            ServerLevel ow,
            Entity emplacement,
            FieldConstructionStore.FieldSiteRecord site,
            ServerPlayer fallbackPlayer,
            String ammoItemId,
            int count,
            boolean isInitialLoad
    ) {
        if (count <= 0 || ammoItemId == null || ammoItemId.isBlank()) return;
        ResourceLocation rl = ResourceLocation.tryParse(ammoItemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return;
        int remaining = insertIntoVehicleContainer(emplacement, new ItemStack(item, count));
        if (remaining > 0) {
            ServerPlayer recipient = fallbackPlayer;
            if (recipient == null && site != null && site.ownerUuid() != null && !site.ownerUuid().isBlank() && ow != null) {
                try {
                    recipient = ow.getServer().getPlayerList().getPlayer(UUID.fromString(site.ownerUuid()));
                } catch (IllegalArgumentException ignored) {
                }
            }
            if (recipient != null) {
                giveItemSafe(recipient, ammoItemId, remaining);
                if (isInitialLoad) {
                    recipient.sendSystemMessage(Component.literal(String.format(
                            "§b[陣地戰備] §f已為砲位配置 %d 發初始備彈至背包（Shift+建築槌右鍵陣地可隨時補彈）。",
                            remaining
                    )));
                }
            }
        }
    }

    private static int insertIntoVehicleContainer(Entity ent, ItemStack stack) {
        if (ent == null || stack == null || stack.isEmpty()) return stack == null ? 0 : stack.getCount();
        try {
            Method hasCont = ent.getClass().getMethod("hasContainer");
            Object hasObj = hasCont.invoke(ent);
            if (!(hasObj instanceof Boolean b) || !b) {
                return stack.getCount();
            }
            Method getSize = ent.getClass().getMethod("getContainerSize");
            Method getItem = ent.getClass().getMethod("getItem", int.class);
            Method setItem = ent.getClass().getMethod("setItem", int.class, ItemStack.class);
            int size = ((Number) getSize.invoke(ent)).intValue();
            int rem = stack.getCount();
            for (int i = 0; i < size && rem > 0; i++) {
                Object slotObj = getItem.invoke(ent, i);
                ItemStack cur = slotObj instanceof ItemStack s ? s : ItemStack.EMPTY;
                if (cur.isEmpty()) {
                    int put = Math.min(rem, stack.getMaxStackSize());
                    setItem.invoke(ent, i, new ItemStack(stack.getItem(), put));
                    rem -= put;
                } else if (ItemStack.isSameItemSameComponents(cur, stack) && cur.getCount() < cur.getMaxStackSize()) {
                    int add = Math.min(rem, cur.getMaxStackSize() - cur.getCount());
                    ItemStack merged = cur.copy();
                    merged.grow(add);
                    setItem.invoke(ent, i, merged);
                    rem -= add;
                }
            }
            return rem;
        } catch (Throwable ignored) {
            return stack.getCount();
        }
    }

    private static int drainFromVehicleContainer(Entity ent, String itemId, int needed) {
        if (ent == null || needed <= 0 || itemId == null || itemId.isBlank()) return 0;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item target = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (target == Items.AIR) return 0;
        try {
            Method hasCont = ent.getClass().getMethod("hasContainer");
            Object hasObj = hasCont.invoke(ent);
            if (!(hasObj instanceof Boolean b) || !b) return 0;
            Method getSize = ent.getClass().getMethod("getContainerSize");
            Method getItem = ent.getClass().getMethod("getItem", int.class);
            Method setItem = ent.getClass().getMethod("setItem", int.class, ItemStack.class);
            int size = ((Number) getSize.invoke(ent)).intValue();
            int drained = 0;
            for (int i = 0; i < size && drained < needed; i++) {
                Object slotObj = getItem.invoke(ent, i);
                ItemStack cur = slotObj instanceof ItemStack s ? s : ItemStack.EMPTY;
                if (!cur.isEmpty() && cur.is(target)) {
                    int take = Math.min(needed - drained, cur.getCount());
                    ItemStack next = cur.copy();
                    next.shrink(take);
                    setItem.invoke(ent, i, next);
                    drained += take;
                }
            }
            return drained;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isEntityMagazineDepleted(Entity ent) {
        if (ent == null || !ent.isAlive()) return false;
        try {
            Method getMap = ent.getClass().getMethod("getGunDataMap");
            Object mapObj = getMap.invoke(ent);
            if (mapObj instanceof Map<?, ?> gdMap) {
                for (Object gd : gdMap.values()) {
                    if (gd == null) continue;
                    int maxMag = 0;
                    try {
                        Object defData = gd.getClass().getMethod("compute").invoke(gd);
                        if (defData != null) {
                            Object mObj = defData.getClass().getMethod("getMagazine").invoke(defData);
                            if (mObj instanceof Integer m) maxMag = m;
                        }
                    } catch (Throwable ignored) {
                    }
                    if (maxMag > 0) {
                        Field ammoField = gd.getClass().getField("ammo");
                        Object intVal = ammoField.get(gd);
                        if (intVal != null) {
                            Object curObj = intVal.getClass().getMethod("get").invoke(intVal);
                            if (curObj instanceof Integer cur && cur < maxMag) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void clearSiteMarkers(
            ServerLevel ow,
            StructureRegistry.StructureEntry e,
            FieldConstructionStore.FieldSiteRecord site,
            BuildingConfig bCfg
    ) {
        clearRemainingMarkers(ow, e, site, bCfg);
    }

    public static CoreCampaignManager.ActionResult resupplyEmplacement(
            ServerLevel ow,
            ServerPlayer player,
            FieldConstructionStore.FieldSiteRecord site,
            ConstructionConfig cfg
    ) {
        if (site == null || site.linkedEntityType().isBlank()) {
            return new CoreCampaignManager.ActionResult(false, "此處非軍工重火器陣地。");
        }
        ConstructionConfig.HeavyCrateConfig crate = cfg.findCrate(site.crateId());
        if (crate == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到陣地設定：" + site.crateId());
        }
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.StructureEntry regEntry = data.getStructureRegistry().get(site.structureId());
        if (regEntry != null && regEntry.buildState() != StructureRegistry.BuildState.COMPLETED) {
            return new CoreCampaignManager.ActionResult(false, "陣地仍在施工中，請先用建築槌敲至 100% 完工再部署／補彈武器實體！");
        }
        Entity ent = findBoundEmplacementEntity(ow, site);
        if (ent == null || !ent.isAlive()) {
            // Reconstruct missing emplacement entity at original cost if destroyed
            int cost = Math.max(15, crate.resupplyCredits());
            ConstructionLedgerLogic.CreditSplitPlan creditPlan = null;
            if (player != null && !player.isCreative()) {
                creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(data.getLedger(), player.getUUID(), cost);
                if (creditPlan == null) {
                    return new CoreCampaignManager.ActionResult(false, "重建受損陣地武器需 " + cost + " 信用幣。");
                }
            }
            ResourceLocation rl = ResourceLocation.tryParse(site.linkedEntityType());
            EntityType<?> et = rl != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(rl).orElse(null) : null;
            if (et == null) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player != null ? player.getUUID() : null, creditPlan);
                return new CoreCampaignManager.ActionResult(false, "陣地實體類型無效：" + site.linkedEntityType());
            }
            Entity respawned = spawnEmplacementEntity(
                    ow, et, site.structureId(), site.entityX(), site.entityY(), site.entityZ(),
                    blueprintRotationToEntityYaw(site.facingDeg())
            );
            if (respawned == null) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), player != null ? player.getUUID() : null, creditPlan);
                return new CoreCampaignManager.ActionResult(false, "重建陣地武器失敗（已退還信用幣）。");
            }
            data.getFieldConstructionStore().putSite(site.withEntityBinding(
                    respawned.getUUID().toString(), site.linkedEntityType(),
                    site.entityX(), site.entityY(), site.entityZ(), true
            ));
            data.setDirty();
            ow.playSound(null, BlockPos.containing(site.entityX(), site.entityY(), site.entityZ()), SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.9f, 1.2f);
            return new CoreCampaignManager.ActionResult(true, "已消耗 " + cost + " 信用幣修復重建 " + crate.label() + " 武器實體並裝滿彈藥！");
        }

        int cost = crate.resupplyCredits();
        if (player != null && !player.isCreative() && cost > 0) {
            if (!ConstructionLedgerLogic.executeCreditSplit(data.getLedger(), player.getUUID(), cost)) {
                return new CoreCampaignManager.ActionResult(false, "陣地補彈需要 " + cost + " 信用幣。");
            }
        }
        refillSbwVehicleMagazineAndEnergy(ent);
        AmmoSupplyCrateBlockEntity box = findAmmoBoxInSite(ow, regEntry);
        if (box != null) {
            int buyQty = crate.initialAmmoCount() > 0 ? crate.initialAmmoCount() : Math.max(1, crate.resupplyAmmoCount());
            box.configure(site.structureId(), crate.resupplyAmmoItem(), buyQty, Math.max(1, crate.resupplyCredits()));
        }
        if (crate.resupplyAmmoItem() != null && !crate.resupplyAmmoItem().isBlank() && crate.resupplyAmmoCount() > 0) {
            int remaining = crate.resupplyAmmoCount();
            if (box != null) {
                ResourceLocation rl = ResourceLocation.tryParse(crate.resupplyAmmoItem());
                Item ammoItem = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
                if (ammoItem != Items.AIR) {
                    remaining = box.insertAmmo(new ItemStack(ammoItem, remaining));
                }
            }
            if (remaining > 0 && player != null) {
                deliverReserveAmmo(ow, ent, site, player, crate.resupplyAmmoItem(), remaining, false);
            }
        }
        data.setDirty();
        ow.playSound(null, ent.blockPosition(), SoundEvents.ARMOR_EQUIP_IRON.value(), SoundSource.BLOCKS, 0.9f, 1.2f);
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已消耗 %d 信用幣為 %s 裝滿彈匣並補充 %d 發備彈。",
                cost, crate.label(), crate.resupplyAmmoCount()
        ));
    }

    public static CoreCampaignManager.ActionResult salvageFieldSite(
            ServerLevel ow,
            ServerPlayer player,
            String structureId
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        StructureRegistry.StructureEntry entry = reg.get(structureId);
        FieldConstructionStore.FieldSiteRecord site = store.getSite(structureId);
        if (entry == null || site == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家自建工事、支路與重貨箱陣地可回收。");
        }
        if (entry.kind() != StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                && entry.kind() != StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                && entry.kind() != StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
            return new CoreCampaignManager.ActionResult(false, "系統基地與前哨設施受保護，禁止拆除回收。");
        }

        // Compute structural integrity before clearing blocks
        double integrity = computeStructuralIntegrity(ow, entry, site);
        boolean completed = entry.buildState() == StructureRegistry.BuildState.COMPLETED || entry.materialized();
        long elapsedSec = completed && site.completedGameTime() > 0L
                ? Math.max(0L, (ow.getGameTime() - site.completedGameTime()) / 20L)
                : 0L;

        ConstructionLedgerLogic.RefundResult refund = ConstructionLedgerLogic.computeSalvageRefund(
                site.paidCost(), completed, integrity, elapsedSec, StarfallConfig.get().construction()
        );

        // One-time free initial ammo conservation: return used crate tagged starfall_no_initial_ammo=true
        AmmoSupplyCrateBlockEntity box = findAmmoBoxInSite(ow, entry);
        boolean reclaimCrate = refund.crateItemId() != null && !refund.crateItemId().isBlank();
        boolean reclaimTaggedUsed = false;
        if (completed && player != null && !player.isCreative() && reclaimCrate) {
            ConstructionConfig.HeavyCrateConfig crateCfg = StarfallConfig.get().construction().findCrate(site.crateId());
            Entity boundEnt = findBoundEmplacementEntity(ow, site);
            boolean magDepleted = crateCfg != null && !crateCfg.entityType().isBlank() && isEntityMagazineDepleted(boundEnt);
            if (site.suppressInitialAmmo() || magDepleted) {
                reclaimTaggedUsed = true;
            }
            if (crateCfg != null && crateCfg.initialAmmoCount() > 0
                    && crateCfg.initialAmmoItem() != null && !crateCfg.initialAmmoItem().isBlank()) {
                int need = crateCfg.initialAmmoCount();
                if (!reclaimTaggedUsed && box != null && box.countItem(crateCfg.initialAmmoItem()) >= need) {
                    box.drainItem(crateCfg.initialAmmoItem(), need);
                } else {
                    reclaimTaggedUsed = true;
                }
            }
        }
        if (box != null) {
            if (player != null) {
                box.drainAllToPlayer(player);
            }
            box.clearAllItems();
        }

        CorridorEnforcementHandler.beginSalvageSuppression(structureId);
        try {
            discardEmplacementEntities(ow, structureId, site.linkedEntityUuid(), site.entityX(), site.entityY(), site.entityZ());
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.STREAM_BUILD, structureId);
            BuildingEngineManager.getScheduler().cancelCategoryForStructure(SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, structureId);

            BuildingConfig bCfg = StarfallConfig.get().buildings();
            restoreOriginalTerrain(ow, site.originalTerrainBlocks(), bCfg);
            clearRemainingMarkers(ow, entry, site, bCfg);
            if (!DawnStructureRestoreService.isSiteInLatestDawn(ow.getServer(), data, structureId)) {
                for (FieldConstructionStore.SavedBlock pb : site.plannedBlocks()) {
                    DawnStructureRestoreService.clearPostDawnDirtyAt(data, new BlockPos(pb.x(), pb.y(), pb.z()));
                }
                for (FieldConstructionStore.SavedBlock ob : site.originalTerrainBlocks()) {
                    DawnStructureRestoreService.clearPostDawnDirtyAt(data, new BlockPos(ob.x(), ob.y(), ob.z()));
                }
            }
            store.clearGhostsForStructure(structureId);
            store.removeSite(structureId);
            reg.remove(structureId);

            if (player != null && !player.isCreative()) {
                if (refund.credits() > 0L) {
                    data.getLedger().grantCredits(player.getUUID(), refund.credits());
                }
                if (refund.treasuryCredits() > 0L) {
                    data.getLedger().grantTeamTreasuryCredits(refund.treasuryCredits());
                }
                if (refund.alloy() > 0) {
                    giveItemSafe(player, StarfallRegistry.MOD_ID + ":refined_alloy_ingot", refund.alloy());
                }
                if (reclaimCrate) {
                    if (reclaimTaggedUsed) {
                        giveStackSafe(player, createTaggedUsedCrate(refund.crateItemId()));
                    } else {
                        giveItemSafe(player, refund.crateItemId(), 1);
                    }
                }
            }
            data.setDirty();
        } finally {
            CorridorEnforcementHandler.endSalvageSuppression(structureId);
        }

        ow.playSound(null, new BlockPos(entry.originX(), entry.originY(), entry.originZ()), SoundEvents.ANVIL_BREAK, SoundSource.BLOCKS, 0.85f, 1.1f);
        String pctNote = refund.fullGrace() ? "100% 無損" : String.format("完好率 %.0f%% × 75%%", integrity * 100.0);
        String ammoHoldNote = (reclaimCrate && reclaimTaggedUsed) ? "（重貨箱已標記為已拆封，重放不附免費初始彈藥）" : "";
        String treasNote = refund.treasuryCredits() > 0L ? ("（另有 " + refund.treasuryCredits() + " 退回團隊國庫）") : "";
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已回收 %s（%s）：退還 %d 信用幣、%d 精煉合金%s%s%s。",
                structureId, pctNote, refund.credits(), refund.alloy(),
                !reclaimCrate ? "" : " + 原重貨箱", ammoHoldNote, treasNote
        ));
    }

    public static void onEntityDeath(LivingDeathEvent event) {
        if (!(event.getEntity().level() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        markEmplacementEntityGone(sl, event.getEntity());
    }

    public static void onEntityLeaveLevel(EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Entity ent = event.getEntity();
        if (!ent.getTags().contains("starfall_friendly_emplacement")) return;
        var reason = ent.getRemovalReason();
        if (reason != null && reason.shouldDestroy()) {
            markEmplacementEntityGone(sl, ent);
        }
    }

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Entity ent = event.getEntity();
        if (IN_FLIGHT_SPAWNS.contains(ent.getUUID())) return;
        if (!ent.getTags().contains("starfall_friendly_emplacement")) return;
        String structId = null;
        for (String tag : ent.getTags()) {
            if (tag.startsWith(TAG_PREFIX)) {
                structId = tag.substring(TAG_PREFIX.length());
                break;
            }
        }
        if (structId == null || structId.isBlank()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        FieldConstructionStore.FieldSiteRecord site = data.getFieldConstructionStore().getSite(structId);
        if (site == null || !site.linkedEntityUuid().equals(ent.getUUID().toString())) {
            event.setCanceled(true);
            ent.discard();
        }
    }

    public static void markEmplacementEntityGone(ServerLevel sl, Entity entity) {
        if (entity == null) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        FieldConstructionStore.FieldSiteRecord site = data.getFieldConstructionStore().findSiteByEntityUuid(entity.getUUID().toString());
        if (site != null && site.entityAliveAtDawn()) {
            data.getFieldConstructionStore().putSite(site.withEntityBinding(
                    "", site.linkedEntityType(), site.entityX(), site.entityY(), site.entityZ(), false
            ));
            data.setDirty();
        }
    }

    public static void discardEmplacementEntities(
            ServerLevel ow,
            String structureId,
            String linkedUuid,
            double hintX,
            double hintY,
            double hintZ
    ) {
        if (ow == null) return;
        if (linkedUuid != null && !linkedUuid.isBlank()) {
            try {
                Entity byId = ow.getEntity(UUID.fromString(linkedUuid));
                if (byId != null) {
                    byId.ejectPassengers();
                    byId.discard();
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (structureId != null && !structureId.isBlank()) {
            String tag = TAG_PREFIX + structureId;
            ow.getChunk(((int) Math.floor(hintX)) >> 4, ((int) Math.floor(hintZ)) >> 4);
            AABB box = new AABB(hintX - 8.0, hintY - 6.0, hintZ - 8.0, hintX + 8.0, hintY + 8.0, hintZ + 8.0);
            for (Entity e : ow.getEntities((Entity) null, box, ent -> ent.getTags().contains(tag))) {
                e.ejectPassengers();
                e.discard();
            }
        }
    }

    public static void ensureDawnEmplacementAlive(
            ServerLevel ow,
            CampaignSavedData data,
            DawnDiffCodec.EmplacementDawnSnapshot snap
    ) {
        if (ow == null || data == null || snap == null) return;
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.FieldSiteRecord site = store.getSite(snap.structureId());
        if (site == null) return;

        Entity existing = findBoundEmplacementEntity(ow, site);
        if (existing != null && existing.isAlive()) {
            existing.moveTo(snap.x(), snap.y(), snap.z(), snap.yaw(), 0.0f);
            float targetHp = snap.health() > 0.0f ? snap.health()
                    : (snap.maxHealth() > 0.0f ? snap.maxHealth() : getEntityHealthAndMax(existing)[0]);
            setVehicleHealthAndEnergy(existing, targetHp);
            if (!existing.getUUID().toString().equals(site.linkedEntityUuid())) {
                store.putSite(site.withEntityBinding(
                        existing.getUUID().toString(), snap.entityType(), snap.x(), snap.y(), snap.z(), true
                ));
                data.setDirty();
            }
            return;
        }
        // Sweep any orphan entity with same tag before spawning so zero duplicates ever occur
        discardEmplacementEntities(ow, snap.structureId(), site.linkedEntityUuid(), snap.x(), snap.y(), snap.z());
        ResourceLocation rl = ResourceLocation.tryParse(snap.entityType());
        EntityType<?> et = rl != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(rl).orElse(null) : null;
        if (et == null) return;
        Entity spawned = spawnEmplacementEntity(ow, et, snap.structureId(), snap.x(), snap.y(), snap.z(), snap.yaw());
        if (spawned != null) {
            if (snap.health() > 0.0f) {
                setVehicleHealthAndEnergy(spawned, snap.health());
            }
            store.putSite(site.withEntityBinding(
                    spawned.getUUID().toString(), snap.entityType(), snap.x(), snap.y(), snap.z(), true
            ));
            data.setDirty();
        }
    }

    public static Entity findBoundEmplacementEntity(ServerLevel ow, FieldConstructionStore.FieldSiteRecord site) {
        if (ow == null || site == null) return null;
        if (site.linkedEntityUuid() != null && !site.linkedEntityUuid().isBlank()) {
            try {
                Entity byId = ow.getEntity(UUID.fromString(site.linkedEntityUuid()));
                if (byId != null && byId.isAlive()) return byId;
            } catch (IllegalArgumentException ignored) {
            }
        }
        String tag = TAG_PREFIX + site.structureId();
        ow.getChunk(((int) Math.floor(site.entityX())) >> 4, ((int) Math.floor(site.entityZ())) >> 4);
        AABB box = new AABB(site.entityX() - 8.0, site.entityY() - 6.0, site.entityZ() - 8.0,
                site.entityX() + 8.0, site.entityY() + 8.0, site.entityZ() + 8.0);
        for (Entity e : ow.getEntities((Entity) null, box, ent -> ent.isAlive() && ent.getTags().contains(tag))) {
            return e;
        }
        return null;
    }

    public static Entity spawnEmplacementEntity(
            ServerLevel ow,
            EntityType<?> et,
            String structureId,
            double x,
            double y,
            double z,
            float yaw
    ) {
        return spawnEmplacementEntity(ow, et, structureId, x, y, z, yaw, false);
    }

    public static Entity spawnEmplacementEntity(
            ServerLevel ow,
            EntityType<?> et,
            String structureId,
            double x,
            double y,
            double z,
            float yaw,
            boolean emptyMagazine
    ) {
        ow.getChunk(((int) Math.floor(x)) >> 4, ((int) Math.floor(z)) >> 4);
        Entity ent = et.create(ow);
        if (ent == null) return null;
        ent.moveTo(x, y, z, yaw, 0.0f);
        ent.setYHeadRot(yaw);
        ent.setYBodyRot(yaw);
        ent.addTag(TAG_PREFIX + structureId);
        ent.addTag("starfall_friendly_emplacement");
        IN_FLIGHT_SPAWNS.add(ent.getUUID());
        try {
            if (!ow.addFreshEntity(ent)) {
                return null;
            }
        } finally {
            IN_FLIGHT_SPAWNS.remove(ent.getUUID());
        }
        if (emptyMagazine) {
            emptySbwVehicleMagazine(ent);
        } else {
            refillSbwVehicleMagazineAndEnergy(ent);
        }
        return ent;
    }

    public static void resetReloadDedupForTest(UUID playerUuid) {
        if (playerUuid != null) {
            LAST_ARTILLERY_RELOAD_TICK.remove(playerUuid);
        }
    }

    public static void onEmplacementEntityInteract(PlayerInteractEvent.EntityInteract event) {
        handleArtilleryManualReload(event, event.getTarget(), event.getHand());
    }

    public static void onEmplacementEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        handleArtilleryManualReload(event, event.getTarget(), event.getHand());
    }

    private static void handleArtilleryManualReload(PlayerInteractEvent event, Entity target, InteractionHand hand) {
        if (event instanceof ICancellableEvent ce && ce.isCanceled()) return;
        if (hand != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (target == null || !target.isAlive()) return;
        ResourceLocation etKey = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
        if (!"fcp:empl_zis3".equals(etKey.toString())) return;

        ItemStack held = sp.getMainHandItem();
        if (held.is(StarfallRegistry.REPAIR_HAMMER.get())) return;

        int curAmmo = getFirstGunAmmo(target);
        if (curAmmo <= 0 && isEmplacementLoaded(target)) {
            setEmplacementLoaded(target, false);
        }

        if (held.isEmpty()) return;
        String heldId = BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
        Integer shellIdx = ZIS3_SHELL_INDEX.get(heldId);
        if (shellIdx == null) return;

        if (event instanceof ICancellableEvent ce) {
            ce.setCanceled(true);
        }
        if (event instanceof PlayerInteractEvent.EntityInteract ei) {
            ei.setCancellationResult(InteractionResult.SUCCESS);
        } else if (event instanceof PlayerInteractEvent.EntityInteractSpecific eis) {
            eis.setCancellationResult(InteractionResult.SUCCESS);
        }

        int nowTick = sl.getServer().getTickCount();
        Integer prevTick = LAST_ARTILLERY_RELOAD_TICK.put(sp.getUUID(), nowTick);
        if (prevTick != null && prevTick == nowTick) {
            return;
        }

        if (sp.getVehicle() == target || sp.getRootVehicle() == target) {
            sp.displayClientMessage(Component.literal("§e[野戰砲裝彈] §f請先下砲位再手持砲彈對砲身右鍵裝填！"), true);
            return;
        }
        if (curAmmo >= 1) {
            sp.displayClientMessage(Component.literal("§e[野戰砲] §f砲膛已上膛（1/1），空手右鍵即可登砲射擊！"), true);
            return;
        }
        int cd = getEmplacementReloadCooldown(target);
        if (cd > 0) {
            sp.displayClientMessage(Component.literal(String.format(
                    "§e[野戰砲冷卻] §f裝填冷卻中（尚餘 %.1f 秒）...", cd / 20.0f
            )), true);
            return;
        }

        if (!loadArtilleryShellIntoBreech(target, sp, shellIdx)) {
            sp.displayClientMessage(Component.literal("§c[野戰砲裝彈] §f砲身資料同步失敗，請稍候再試。"), true);
            return;
        }
        setEmplacementLoaded(target, true);
        if (!sp.isCreative()) {
            held.shrink(1);
            sp.getInventory().setChanged();
        }
        var reloadSound = BuiltInRegistries.SOUND_EVENT.getOptional(ResourceLocation.parse("superbwarfare:type_63_reload"))
                .orElse(SoundEvents.ANVIL_PLACE);
        sl.playSound(null, target.blockPosition(), reloadSound, SoundSource.PLAYERS, 1.0f, 0.9f + sl.random.nextFloat() * 0.1f);
        String shellLabel = ZIS3_SHELL_LABELS.getOrDefault(heldId, "砲彈");
        sp.displayClientMessage(Component.literal("§a[野戰砲裝填完成] §f已裝入 1 發 " + shellLabel + "（1/1），空手右鍵登砲射擊！"), true);
    }

    public static int getFirstGunAmmo(Entity ent) {
        if (ent == null) return 0;
        try {
            Method getMap = ent.getClass().getMethod("getGunDataMap");
            Object mapObj = getMap.invoke(ent);
            if (mapObj instanceof Map<?, ?> gdMap) {
                for (Object gd : gdMap.values()) {
                    if (gd == null) continue;
                    Field ammoField = gd.getClass().getField("ammo");
                    Object intVal = ammoField.get(gd);
                    if (intVal != null) {
                        Object curObj = intVal.getClass().getMethod("get").invoke(intVal);
                        if (curObj instanceof Integer cur) {
                            return cur;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static boolean isEmplacementLoaded(Entity ent) {
        try {
            Object v = ent.getClass().getMethod("isLoaded").invoke(ent);
            return v instanceof Boolean b && b;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setEmplacementLoaded(Entity ent, boolean loaded) {
        try {
            ent.getClass().getMethod("setLoaded", boolean.class).invoke(ent, loaded);
        } catch (Throwable ignored) {
        }
    }

    private static int getEmplacementReloadCooldown(Entity ent) {
        try {
            Object v = ent.getClass().getMethod("getReloadCooldown").invoke(ent);
            return v instanceof Number n ? Math.max(0, n.intValue()) : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean loadArtilleryShellIntoBreech(Entity ent, Entity loader, int shellConsumerIdx) {
        try {
            Method modify = ent.getClass().getMethod("modifyGunData", int.class, Consumer.class);
            Consumer<Object> updater = gd -> {
                if (gd == null) return;
                try {
                    gd.getClass().getMethod("changeAmmoConsumer", int.class, Entity.class)
                            .invoke(gd, shellConsumerIdx, loader);
                } catch (Throwable ignored) {
                }
                try {
                    Field ammoField = gd.getClass().getField("ammo");
                    Object intVal = ammoField.get(gd);
                    if (intVal != null) {
                        intVal.getClass().getMethod("set", int.class).invoke(intVal, 1);
                    }
                } catch (Throwable ignored) {
                }
            };
            modify.invoke(ent, 0, updater);
            return getFirstGunAmmo(ent) >= 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void emptySbwVehicleMagazine(Entity ent) {
        if (ent == null) return;
        try {
            Method getMap = ent.getClass().getMethod("getGunDataMap");
            Object mapObj = getMap.invoke(ent);
            if (mapObj instanceof Map<?, ?> gdMap) {
                Method modifyByKey = null;
                try {
                    modifyByKey = ent.getClass().getMethod("modifyGunData", String.class, Consumer.class);
                } catch (Throwable ignored) {
                }
                for (Object keyObj : new ArrayList<>(gdMap.keySet())) {
                    String gunKey = keyObj != null ? keyObj.toString() : "";
                    if (modifyByKey != null && !gunKey.isBlank()) {
                        Consumer<Object> zeroer = gd -> setGunDataAmmoDirect(gd, 0);
                        modifyByKey.invoke(ent, gunKey, zeroer);
                    } else {
                        setGunDataAmmoDirect(gdMap.get(keyObj), 0);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        setEmplacementLoaded(ent, false);
    }

    private static void setGunDataAmmoDirect(Object gd, int amount) {
        if (gd == null) return;
        try {
            Field ammoField = gd.getClass().getField("ammo");
            Object intVal = ammoField.get(gd);
            if (intVal != null) {
                intVal.getClass().getMethod("set", int.class).invoke(intVal, amount);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void refillSbwVehicleMagazineAndEnergy(Entity ent) {
        if (ent == null) return;
        try {
            Method getMaxE = ent.getClass().getMethod("getMaxEnergy");
            Method setE = ent.getClass().getMethod("setEnergy", int.class);
            Object maxEObj = getMaxE.invoke(ent);
            if (maxEObj instanceof Integer maxE && maxE > 0) {
                setE.invoke(ent, maxE);
            }
        } catch (Throwable ignored) {
        }
        try {
            Method getMap = ent.getClass().getMethod("getGunDataMap");
            Object mapObj = getMap.invoke(ent);
            if (mapObj instanceof Map<?, ?> gdMap) {
                Method modifyByKey = null;
                try {
                    modifyByKey = ent.getClass().getMethod("modifyGunData", String.class, Consumer.class);
                } catch (Throwable ignored) {
                }
                for (Object keyObj : new ArrayList<>(gdMap.keySet())) {
                    String gunKey = keyObj != null ? keyObj.toString() : "";
                    Consumer<Object> filler = gd -> {
                        if (gd == null) return;
                        int mag = 64;
                        try {
                            Object defData = gd.getClass().getMethod("compute").invoke(gd);
                            if (defData != null) {
                                Object magObj = defData.getClass().getMethod("getMagazine").invoke(defData);
                                if (magObj instanceof Integer m && m > 0) {
                                    mag = m;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        setGunDataAmmoDirect(gd, mag);
                    };
                    if (modifyByKey != null && !gunKey.isBlank()) {
                        modifyByKey.invoke(ent, gunKey, filler);
                    } else {
                        filler.accept(gdMap.get(keyObj));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        setEmplacementLoaded(ent, true);
    }

    public static void setVehicleHealthAndEnergy(Entity ent, float hp) {
        if (ent == null) return;
        try {
            Method setH = ent.getClass().getMethod("setHealth", float.class);
            setH.invoke(ent, hp);
        } catch (Throwable ignored) {
        }
        try {
            Method getMaxE = ent.getClass().getMethod("getMaxEnergy");
            Method setE = ent.getClass().getMethod("setEnergy", int.class);
            Object maxEObj = getMaxE.invoke(ent);
            if (maxEObj instanceof Integer maxE && maxE > 0) {
                setE.invoke(ent, maxE);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void restoreOriginalTerrain(ServerLevel ow, List<FieldConstructionStore.SavedBlock> orig, BuildingConfig bCfg) {
        if (orig == null || orig.isEmpty()) return;
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(orig.size());
        for (FieldConstructionStore.SavedBlock sb : orig) {
            if (sb.y() < bCfg.minWritableY()) continue;
            BlockState st = NbtBlueprintCache.parseBlockSpec(sb.blockSpec());
            if (st.isAir() && sb.y() < bCfg.minCutY()) continue;
            edits.add(new ChunkSectionBatchWriter.BlockEdit(sb.x(), sb.y(), sb.z(), st));
        }
        ChunkSectionBatchWriter.applyBatch(ow, edits, 0, edits.size(), Long.MAX_VALUE, bCfg);
    }

    private static void clearRemainingMarkers(
            ServerLevel ow,
            StructureRegistry.StructureEntry e,
            FieldConstructionStore.FieldSiteRecord site,
            BuildingConfig bCfg
    ) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int yTop = Math.min(ow.getMaxBuildHeight() - 1, e.maxY() + 1);
        for (int y = Math.max(bCfg.minCutY(), e.minY()); y <= yTop; y++) {
            for (int z = e.minZ(); z <= e.maxZ(); z++) {
                for (int x = e.minX(); x <= e.maxX(); x++) {
                    if (!FieldConstructionStore.doesSiteFootprintContain(e, site, x, Math.min(y, e.maxY()), z)) continue;
                    BlockState cur = ow.getBlockState(mpos.set(x, y, z));
                    if (cur.is(StarfallRegistry.FORT_FRAME.get())) {
                        ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }
        if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && e.roadCenterline() != null) {
            for (int[] cpt : e.roadCenterline()) {
                if (cpt.length >= 3 && ow.getBlockState(mpos.set(cpt[0], cpt[1] + 1, cpt[2])).is(StarfallRegistry.FORT_FRAME.get())) {
                    ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
        if (site != null && site.plannedBlocks() != null) {
            for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                if (sb.y() < bCfg.minCutY()) continue;
                BlockState exp = NbtBlueprintCache.parseBlockSpec(sb.blockSpec());
                if (exp.isAir()) {
                    BlockState cur = ow.getBlockState(mpos.set(sb.x(), sb.y(), sb.z()));
                    if (!cur.isAir() && cur.canBeReplaced() && !cur.liquid()) {
                        ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
                    }
                }
            }
        }
    }

    public static float[] getEntityHealthAndMax(Entity ent) {
        if (ent == null || !ent.isAlive()) return new float[]{0.0f, 40.0f};
        if (ent instanceof net.minecraft.world.entity.LivingEntity le) {
            return new float[]{le.getHealth(), Math.max(1.0f, le.getMaxHealth())};
        }
        float hp = 40.0f;
        float maxHp = 40.0f;
        try {
            Method gh = ent.getClass().getMethod("getHealth");
            Object v = gh.invoke(ent);
            if (v instanceof Number n) hp = n.floatValue();
        } catch (Throwable ignored) {
        }
        try {
            Method gm = ent.getClass().getMethod("getMaxHealth");
            Object v = gm.invoke(ent);
            if (v instanceof Number n && n.floatValue() > 0.0f) maxHp = n.floatValue();
        } catch (Throwable ignored) {
        }
        return new float[]{Math.max(0.0f, hp), Math.max(1.0f, maxHp)};
    }

    private static double computeStructuralIntegrity(
            ServerLevel ow,
            StructureRegistry.StructureEntry entry,
            FieldConstructionStore.FieldSiteRecord site
    ) {
        List<FieldConstructionStore.SavedBlock> planned = site.plannedBlocks();
        if (planned == null || planned.isEmpty()) return 1.0;
        boolean completed = entry.buildState() == StructureRegistry.BuildState.COMPLETED || entry.materialized();
        int scanCount = completed ? planned.size() : Math.min(planned.size(), Math.max(0, entry.placedBlocks()));
        if (scanCount <= 0) return 1.0;
        int solidExpected = 0;
        int solidIntact = 0;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int i = 0; i < scanCount; i++) {
            FieldConstructionStore.SavedBlock sb = planned.get(i);
            BlockState exp = NbtBlueprintCache.parseBlockSpec(sb.blockSpec());
            if (exp.isAir()) continue;
            solidExpected++;
            BlockState actual = ow.getBlockState(mpos.set(sb.x(), sb.y(), sb.z()));
            if (!actual.isAir()) {
                solidIntact++;
            }
        }
        if (solidExpected <= 0) return 1.0;
        double ratio = Math.max(0.0, Math.min(1.0, solidIntact / (double) solidExpected));
        if (completed && entry.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT) {
            Entity ent = findBoundEmplacementEntity(ow, site);
            if (ent == null || !ent.isAlive()) {
                ratio = Math.min(ratio, 0.5);
            } else {
                float[] hm = getEntityHealthAndMax(ent);
                double hpRatio = Math.max(0.0, Math.min(1.0, hm[0] / (double) hm[1]));
                ratio = Math.min(ratio, hpRatio);
            }
        }
        return ratio;
    }

    public static int playerLookToBlueprintRotation(ServerPlayer sp) {
        float yaw = Math.floorMod(Math.round(sp.getYRot()), 360);
        // South (0) -> 180, West (90) -> 270, North (180) -> 0, East (270) -> 90
        if (yaw >= 315 || yaw < 45) return 180;
        if (yaw >= 45 && yaw < 135) return 270;
        if (yaw >= 135 && yaw < 225) return 0;
        return 90;
    }

    public static float blueprintRotationToEntityYaw(int rotDeg) {
        int r = Math.floorMod(rotDeg, 360);
        if (r == 0) return 180.0f;   // North (-Z)
        if (r == 90) return 270.0f;  // East (+X)
        if (r == 180) return 0.0f;   // South (+Z)
        return 90.0f;                // West (-X)
    }

    public static int countPlayerItem(ServerPlayer player, String itemId) {
        if (player == null || itemId == null || itemId.isBlank()) return 0;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return 0;
        int sum = 0;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) sum += st.getCount();
        }
        return sum;
    }

    public static boolean consumePlayerItem(ServerPlayer player, String itemId, int count) {
        if (count <= 0) return true;
        if (countPlayerItem(player, itemId) < count) return false;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return false;
        int rem = count;
        for (int i = 0; i < player.getInventory().getContainerSize() && rem > 0; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) {
                int take = Math.min(rem, st.getCount());
                st.shrink(take);
                rem -= take;
            }
        }
        player.getInventory().setChanged();
        return rem == 0;
    }

    public static ItemStack findFirstPlayerItem(ServerPlayer player, String itemId) {
        if (player == null || itemId == null || itemId.isBlank()) return ItemStack.EMPTY;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return ItemStack.EMPTY;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) return st;
        }
        return ItemStack.EMPTY;
    }

    public static void giveStackSafe(ServerPlayer player, ItemStack stack) {
        if (player == null || stack == null || stack.isEmpty()) return;
        ItemStack copy = stack.copy();
        if (!player.getInventory().add(copy) && !copy.isEmpty()) {
            ItemEntity drop = new ItemEntity(player.level(), player.getX(), player.getY() + 0.4, player.getZ(), copy);
            drop.setNoPickUpDelay();
            player.level().addFreshEntity(drop);
        }
        player.getInventory().setChanged();
    }

    public static void giveItemSafe(ServerPlayer player, String itemId, int count) {
        if (player == null || itemId == null || itemId.isBlank() || count <= 0) return;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return;
        int rem = count;
        int maxStack = Math.max(1, item.getDefaultMaxStackSize());
        while (rem > 0) {
            int batch = Math.min(rem, maxStack);
            ItemStack stack = new ItemStack(item, batch);
            if (!player.getInventory().add(stack)) {
                ItemEntity drop = new ItemEntity(player.level(), player.getX(), player.getY() + 0.4, player.getZ(), stack);
                drop.setNoPickUpDelay();
                player.level().addFreshEntity(drop);
            }
            rem -= batch;
        }
        player.getInventory().setChanged();
    }

    private static boolean boxesOverlapXZ(int ax1, int az1, int ax2, int az2, int bx1, int bz1, int bx2, int bz2) {
        return ax1 <= bx2 && ax2 >= bx1 && az1 <= bz2 && az2 >= bz1;
    }
}
