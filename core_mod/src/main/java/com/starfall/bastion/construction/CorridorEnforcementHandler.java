package com.starfall.bastion.construction;

import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.DispensibleContainerItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SolidBucketItem;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime enforcement of the 180m dynamic frontline corridor, outdoor height-lock,
 * thin-crust y>=50 bedrock protection, and friendly DamagedGhost recording.
 */
public final class CorridorEnforcementHandler {
    private static final Set<String> SUPPRESSED_SALVAGE_STRUCTS = ConcurrentHashMap.newKeySet();

    private CorridorEnforcementHandler() {}

    public static void beginSalvageSuppression(String structureId) {
        if (structureId != null && !structureId.isBlank()) {
            SUPPRESSED_SALVAGE_STRUCTS.add(structureId);
        }
    }

    public static void endSalvageSuppression(String structureId) {
        if (structureId != null) {
            SUPPRESSED_SALVAGE_STRUCTS.remove(structureId);
        }
    }

    public static int sampleLocalSurfaceY(ServerLevel level, int x, int z) {
        var gen = level.getChunkSource().getGenerator();
        var rs = level.getChunkSource().randomState();
        int oceanFloor = gen.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, level, rs);
        int surf = Math.max(gen.getSeaLevel(), oceanFloor);
        return Math.max(50, surf);
    }

    public static boolean isProtectedHqPerimeterBlock(ServerLevel ow, CampaignSavedData data, int x, int y, int z) {
        if (ow == null || data == null) return false;
        BlockPos pos = new BlockPos(x, y, z);
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().findContaining(x, y, z)) {
            if (e.kind() != StructureRegistry.StructureKind.HQ_PERIMETER) continue;
            String bs = DawnStructureRestoreService.lookupBaselineBlockSpec(ow, data, e, pos);
            if (bs == null || bs.isBlank()) continue;
            int br = bs.indexOf('[');
            String baseId = br > 0 ? bs.substring(0, br) : bs;
            if ("minecraft:air".equals(baseId)
                    || "minecraft:cave_air".equals(baseId)
                    || "minecraft:void_air".equals(baseId)
                    || SapperProtectionRules.isShovelExcavatableBlock(baseId)) {
                continue;
            }
            return true;
        }
        return false;
    }

    public static boolean isInsideEnemyBase(StructureRegistry reg, BlockPos pos) {
        if (reg == null || pos == null) return false;
        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                    || e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL) {
                return true;
            }
        }
        return false;
    }

    public static boolean isFilledFluidBucket(ItemStack stack) {
        if (stack == null || stack.isEmpty() || stack.is(Items.BUCKET)) return false;
        if (stack.getItem() instanceof BucketItem || stack.getItem() instanceof SolidBucketItem) {
            return true;
        }
        if (stack.getItem() instanceof DispensibleContainerItem) {
            return FluidUtil.getFluidContained(stack).map(fs -> !fs.isEmpty()).orElse(false);
        }
        return false;
    }

    public static String checkFluidPlacementRejection(ServerLevel sl, CampaignSavedData data, BlockPos pos) {
        if (sl == null || data == null || pos == null) return null;
        if (data.getPhase() == CampaignPhase.STAGING) {
            return "§c[戰備待機] §f請先完成基地選址確認再使用流體桶。";
        }
        int minCutY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        if (pos.getY() < minCutY) {
            return "§c[薄地殼紅線] §f禁止於 Y < " + minCutY + " 投放流體！";
        }
        StructureRegistry reg = data.getStructureRegistry();
        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                    || e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL) {
                return "§c[敵方陣地封鎖] §f敵軍前哨與核心要塞範圍內禁止投放流體！";
            }
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                return "§c[基地槽位防護] §f基地功能建築槽位內禁止隨意傾倒流體！";
            }
        }
        ConstructionConfig cfg = StarfallConfig.get().construction();
        FrontlineCorridorLogic.CorridorEvaluation eval = FrontlineCorridorLogic.evaluate(
                reg, data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cfg
        );
        if (eval.hasAnchors() && !eval.insideCorridor()) {
            return String.format(
                    "§c[戰線走廊封鎖] §f距離最近友軍據點/連通路網 §e%.0fm§f（上限 %dm），走廊外禁止傾倒水／熔岩桶！",
                    eval.distanceToNearestAnchor(), eval.corridorHalfWidth()
            );
        }
        int localSurf = sampleLocalSurfaceY(sl, pos.getX(), pos.getZ());
        FrontlineCorridorLogic.HeightCheckResult hr = FrontlineCorridorLogic.checkOutdoorHeight(
                eval.insideFriendlyBaseBounds(), pos.getY(), localSurf, false, cfg
        );
        if (!hr.allowed()) {
            return "§c[防天橋高度鎖] §f" + hr.reason();
        }
        return null;
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.isCreative() || sp.isSpectator()) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[戰備待機] §f請先完成基地選址確認再開始建設。"), true);
            return;
        }

        BlockPos pos = event.getPos();
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(event.getPlacedBlock().getBlock());
        String blockId = key.toString();

        ConstructionConfig cfg = StarfallConfig.get().construction();
        // Heavy crates handle their own atomic validation + blueprint expansion in HeavyCrateDeploymentService
        if (StarfallRegistry.MOD_ID.equals(key.getNamespace()) && cfg.findCrate(key.getPath()) != null) {
            return;
        }
        if (com.starfall.bastion.logistics.FleetPolicyLogic.isCarryableCrateId(blockId)) {
            return;
        }

        if (isInsideEnemyBase(data.getStructureRegistry(), pos)) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[敵方陣地封鎖] §f敵軍前哨與核心要塞範圍內禁止搭建方塊！"), true);
            return;
        }

        boolean exemptCorridor = FrontlineCorridorLogic.isExemptOutsideCorridor(blockId, cfg);
        FrontlineCorridorLogic.CorridorEvaluation eval = FrontlineCorridorLogic.evaluate(
                data.getStructureRegistry(), data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cfg
        );
        if (!exemptCorridor && eval.hasAnchors() && !eval.insideCorridor()) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal(String.format(
                    "§c[戰線走廊封鎖] §f距離最近友軍據點/連通路網 §e%.0fm§f（上限 %dm），走廊外僅限散兵坑箱/C4/戰術信標/載具！",
                    eval.distanceToNearestAnchor(), eval.corridorHalfWidth()
            )), true);
            return;
        }

        int localSurf = sampleLocalSurfaceY(sl, pos.getX(), pos.getZ());
        boolean isFort = "starfall_bastion:fort_frame".equals(blockId) || "starfall_bastion:bunker_crate".equals(blockId);
        FrontlineCorridorLogic.HeightCheckResult hr = FrontlineCorridorLogic.checkOutdoorHeight(
                eval.insideFriendlyBaseBounds(), pos.getY(), localSurf, isFort, cfg
        );
        if (!hr.allowed()) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[防天橋高度鎖] §f" + hr.reason()), true);
            return;
        }

        if (data.getFieldConstructionStore().removeGhostAt(pos.getX(), pos.getY(), pos.getZ()) != null) {
            data.setDirty();
        }
    }

    public static void onBucketRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative() || sp.isSpectator()) return;
        if (!isFilledFluidBucket(event.getItemStack())) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        BlockPos clicked = event.getPos();
        BlockState clickedState = sl.getBlockState(clicked);
        BlockPos target = (event.getFace() != null && !clickedState.canBeReplaced())
                ? clicked.relative(event.getFace())
                : clicked;

        String msg = checkFluidPlacementRejection(sl, data, target);
        if (msg == null && clickedState.getBlock() instanceof LiquidBlockContainer) {
            msg = checkFluidPlacementRejection(sl, data, clicked);
        }
        if (msg != null) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal(msg), true);
        }
    }

    public static void onBucketRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative() || sp.isSpectator()) return;
        if (!isFilledFluidBucket(event.getItemStack())) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§c[戰備待機] §f請先完成基地選址確認再使用流體桶。"), true);
            return;
        }
        HitResult hit = sp.pick(sp.blockInteractionRange(), 0.0f, false);
        if (hit instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = bhr.getBlockPos();
            BlockState hitState = sl.getBlockState(hitPos);
            BlockPos placed = !hitState.canBeReplaced() ? hitPos.relative(bhr.getDirection()) : hitPos;
            String msg = checkFluidPlacementRejection(sl, data, placed);
            if (msg == null && hitState.getBlock() instanceof LiquidBlockContainer) {
                msg = checkFluidPlacementRejection(sl, data, hitPos);
            }
            if (msg != null) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.FAIL);
                sp.displayClientMessage(Component.literal(msg), true);
            }
        }
    }

    public static void onFluidPlaceBlock(BlockEvent.FluidPlaceBlockEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (checkFluidPlacementRejection(sl, data, event.getPos()) != null) {
            event.setNewState(event.getOriginalState());
            event.setCanceled(true);
        }
    }

    public static void onBlockBreakHigh(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Player player = event.getPlayer();
        if (player == null || player.isCreative()) return;

        BlockPos pos = event.getPos();
        int minCutY = StarfallConfig.get().buildings().minCutY();
        if (!SapperProtectionRules.canBreakAtY(pos.getY(), minCutY)) {
            event.setCanceled(true);
            player.displayClientMessage(Component.literal("§c[薄地殼紅線] §f禁止破壞 Y < " + Math.max(50, minCutY) + " 底層岩層與基岩！"), true);
            return;
        }

        String blockId = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock()).toString();
        if ("starfall_bastion:bastion_core".equals(blockId) || "starfall_bastion:foxhole_relic_crate".equals(blockId)) {
            event.setCanceled(true);
            player.displayClientMessage(Component.literal("§c[核心防護] §f系統核心與散兵坑遺物箱禁止破壞。"), true);
        }
    }

    public static void onBlockBreakLow(BlockEvent.BreakEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        // Never turn manual player mining into DamagedGhost (prevents mine-and-repair block duplication exploits);
        // only non-player breaks or ExplosionEvent.Detonate record ghosts against verified blueprints.
        if (event.getPlayer() != null) return;

        BlockPos pos = event.getPos();
        BlockState state = event.getState();
        if (state.isAir()) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        recordDamagedGhostIfEligible(sl, data, pos, state);
    }

    public static void onExplosionDetonateLow(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!event.getExplosion().interactsWithBlocks()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        for (BlockPos pos : event.getAffectedBlocks()) {
            BlockState state = sl.getBlockState(pos);
            if (!state.isAir()) {
                recordDamagedGhostIfEligible(sl, data, pos, state);
            }
        }
    }

    /**
     * Suppresses item/block drops when any baseline/planned block of a friendly structure is broken by mining or explosions.
     * Prevents free-material harvesting, incomplete-site 100% salvage dupes, and explosion+repair dupes.
     */
    public static void onBlockDrops(BlockDropsEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (event.getBreaker() instanceof ServerPlayer sp && sp.isCreative()) return;
        if (event.getDrops().isEmpty() && event.getDroppedExperience() <= 0) return;

        BlockPos pos = event.getPos();
        CampaignSavedData data = CampaignSavedData.get(sl);
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        if (event.getState().is(StarfallRegistry.FORT_FRAME.get())
                && store.findActiveTrenchByMarker(pos.getX(), pos.getY(), pos.getZ()) != null) {
            event.getDrops().clear();
            event.setDroppedExperience(0);
            event.setCanceled(true);
            return;
        }

        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (SUPPRESSED_SALVAGE_STRUCTS.contains(e.id())) continue;
            if (!FieldConstructionStore.isFriendlyGhostTrackableKind(e.kind())
                    && e.kind() != StructureRegistry.StructureKind.HQ_PERIMETER) {
                continue;
            }
            if (!e.materialized() && e.buildState() == StructureRegistry.BuildState.PLANNED) continue;

            FieldConstructionStore.FieldSiteRecord site = store.getSite(e.id());
            if ((e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                    || e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                    || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD)
                    && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION
                    && event.getState().is(StarfallRegistry.FORT_FRAME.get())) {
                event.getDrops().clear();
                event.setDroppedExperience(0);
                event.setCanceled(true);
                return;
            }
            if (site != null && !site.plannedBlocks().isEmpty()) {
                for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                    if (sb.x() == pos.getX() && sb.y() == pos.getY() && sb.z() == pos.getZ()
                            && sb.blockSpec() != null && !"minecraft:air".equals(sb.blockSpec())) {
                        event.getDrops().clear();
                        event.setDroppedExperience(0);
                        event.setCanceled(true);
                        return;
                    }
                }
                continue;
            }

            String baselineSpec = DawnStructureRestoreService.lookupBaselineBlockSpec(sl, data, e, pos);
            if (baselineSpec != null && !"minecraft:air".equals(baselineSpec)) {
                event.getDrops().clear();
                event.setDroppedExperience(0);
                event.setCanceled(true);
                return;
            }
            // During active progressive HQ_SLOT upgrades (old tier still standing in world), suppress drops for old-tier blocks too!
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT
                    && (e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION || e.tier() < e.targetTier())
                    && !e.slotId().isBlank()) {
                BlueprintManifest.Catalog cat = BlueprintManifest.get();
                BlueprintManifest.SlotDef sd = cat.findSlot(e.slotId());
                if (sd != null) {
                    String oldTplId = sd.resolveTemplateForTier(e.tier());
                    BlueprintManifest.TemplateDef oldDef = oldTplId != null ? cat.templates().get(oldTplId) : null;
                    BlueprintManifest.TemplateDef newDef = cat.templates().get(e.blueprintId());
                    if (oldDef != null && newDef != null) {
                        int floorY = e.originY() + newDef.groundY();
                        int oldOy = floorY - oldDef.groundY();
                        Rotation rot = NbtBlueprintCache.toRotation(e.rotation());
                        int rotSx = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? oldDef.sizeZ() : oldDef.sizeX();
                        int rotSz = (rot == Rotation.CLOCKWISE_90 || rot == Rotation.COUNTERCLOCKWISE_90) ? oldDef.sizeX() : oldDef.sizeZ();
                        int oldOx = ((e.padMinX() + e.padMaxX()) / 2) - rotSx / 2;
                        int oldOz = ((e.padMinZ() + e.padMaxZ()) / 2) - rotSz / 2;
                        String oldSpec = DawnStructureRestoreService.lookupTemplateBlockSpec(oldTplId, oldOx, oldOy, oldOz, e.rotation(), pos);
                        if (oldSpec != null && !"minecraft:air".equals(oldSpec)) {
                            event.getDrops().clear();
                            event.setDroppedExperience(0);
                            event.setCanceled(true);
                            return;
                        }
                    }
                }
            }
        }
    }

    private static void recordDamagedGhostIfEligible(ServerLevel sl, CampaignSavedData data, BlockPos pos, BlockState prevState) {
        if (prevState == null || prevState.isAir()) return;
        if (pos.getY() < StarfallConfig.get().buildings().minCutY()) return;

        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        int day = Math.max(1, data.getDayNumber());

        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (SUPPRESSED_SALVAGE_STRUCTS.contains(e.id())) continue;
            if (!FieldConstructionStore.isFriendlyGhostTrackableKind(e.kind())) continue;
            if (!e.materialized() && e.buildState() != StructureRegistry.BuildState.COMPLETED) continue;

            // For field structures, verify this coordinate is part of the planned footprint (so nearby wild grass/player blocks never become ghost)
            FieldConstructionStore.FieldSiteRecord site = store.getSite(e.id());
            if (site != null && !site.plannedBlocks().isEmpty()) {
                String expectedSpec = null;
                for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                    if (sb.x() == pos.getX() && sb.y() == pos.getY() && sb.z() == pos.getZ()) {
                        expectedSpec = sb.blockSpec();
                        break;
                    }
                }
                if (expectedSpec == null || "minecraft:air".equals(expectedSpec)) {
                    continue;
                }
                store.recordDamagedGhost(pos.getX(), pos.getY(), pos.getZ(), e.id(), expectedSpec, day);
                data.setDirty();
                return;
            }

            // For system structures (HQ_SLOT, HQ_GATE, HQ_BASTION, OUTPOST_FRIENDLY, SEA_HARBOR, ROAD_SEGMENT),
            // verify the coordinate exists as a non-air block in the structure's blueprint baseline.
            String baselineSpec = DawnStructureRestoreService.lookupBaselineBlockSpec(sl, data, e, pos);
            if (baselineSpec == null || "minecraft:air".equals(baselineSpec)) {
                continue;
            }
            store.recordDamagedGhost(pos.getX(), pos.getY(), pos.getZ(), e.id(), baselineSpec, day);
            data.setDirty();
            return;
        }
    }
}
