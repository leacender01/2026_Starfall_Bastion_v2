package com.starfall.bastion.construction;

import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.ChunkSectionBatchWriter;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.SlicedBuildScheduler;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.network.C2SHammerModePayload;
import com.starfall.bastion.network.S2CDamagedGhostsPayload;
import com.starfall.bastion.network.S2CHammerStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Unified Phase 2 Builder / Repair Hammer service:
 * - 4 modes (REPAIR_BUILD / LINE_WALL / MINE_SPUR / SALVAGE)
 * - Progressive HQ slot & field fort construction (with co-op multiplier)
 * - Line wall building (sandbag/barbed wire/heavy progressive steel)
 * - Mine spur paving (extends 180m frontline corridor immediately)
 * - Damaged ghost batch repair (zero refund inflation)
 * - Hold-to-salvage (40 ticks) with grace/post-grace conservation
 * - 3-second (60 ticks) hydraulic vehicle upright-flip + repair + emplacement resupply
 */
public final class RepairHammerService {
    private static final class HoldChannel {
        final UUID playerUuid;
        final boolean isSalvage;
        final String targetId; // structureId for salvage, vehicle UUID string for flip
        int progressTicks = 0;
        int lastTouchTick;

        HoldChannel(UUID playerUuid, boolean isSalvage, String targetId, int nowTick) {
            this.playerUuid = playerUuid;
            this.isSalvage = isSalvage;
            this.targetId = targetId;
            this.lastTouchTick = nowTick;
        }
    }

    private static final Map<UUID, HoldChannel> HOLD_CHANNELS = new LinkedHashMap<>();
    private static final Map<UUID, Integer> RECENT_HAMMER_STRIKES = new LinkedHashMap<>();
    private static final Map<UUID, Integer> LAST_BLOCK_INTERACT_TICK = new LinkedHashMap<>();
    private static final Map<UUID, Integer> LAST_ENTITY_INTERACT_TICK = new LinkedHashMap<>();
    private static final Map<UUID, Long> LAST_GHOST_SYNC_HASH = new LinkedHashMap<>();
    private static final Map<UUID, Integer> LAST_GHOST_SYNC_TICK = new LinkedHashMap<>();
    private static int syncCounter = 0;

    private RepairHammerService() {}

    public static void onServerStarted(ServerStartedEvent event) {
        HOLD_CHANNELS.clear();
        RECENT_HAMMER_STRIKES.clear();
        LAST_BLOCK_INTERACT_TICK.clear();
        LAST_ENTITY_INTERACT_TICK.clear();
        LAST_GHOST_SYNC_HASH.clear();
        LAST_GHOST_SYNC_TICK.clear();
        syncCounter = 0;
    }

    public static void handleModePacket(ServerPlayer player, C2SHammerModePayload payload) {
        if (player == null || player.server == null) return;
        ServerLevel ow = player.server.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (com.starfall.bastion.logistics.PhysicalCargoCarryService.isCarryingCrate(data, player.getUUID())) {
            player.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間無法操作建築槌，請先放下或裝車！"), true);
            return;
        }
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.HammerPlayerState st = store.getOrCreateHammerState(player.getUUID());
        ConstructionConfig cfg = StarfallConfig.get().construction();

        switch (payload.action()) {
            case 0 -> {
                st.mode = payload.delta() >= 0 ? st.mode.next() : st.mode.prev();
                st.clearStart();
                HOLD_CHANNELS.remove(player.getUUID());
                data.setDirty();
                player.displayClientMessage(Component.literal("§b[建築槌模式] §f切換為：§e" + st.mode.zhLabel()), true);
            }
            case 1 -> {
                if (st.mode == FieldConstructionStore.HammerMode.MINE_SPUR) {
                    List<String> roadStyles = cfg.roadStyleIds();
                    if (!roadStyles.isEmpty()) {
                        int idx = Math.max(0, roadStyles.indexOf(st.roadStyleId));
                        int nextIdx = Math.floorMod(idx + (payload.delta() >= 0 ? 1 : -1), roadStyles.size());
                        st.roadStyleId = roadStyles.get(nextIdx);
                        data.setDirty();
                        ConstructionConfig.MineSpurStyle rs = cfg.findRoadStyle(st.roadStyleId);
                        player.displayClientMessage(Component.literal("§b[道路樣式] §f" + (rs != null ? rs.label() : st.roadStyleId)), true);
                    }
                } else {
                    List<String> styles = cfg.wallStyleIds();
                    if (!styles.isEmpty()) {
                        int idx = Math.max(0, styles.indexOf(st.wallStyleId));
                        int nextIdx = Math.floorMod(idx + (payload.delta() >= 0 ? 1 : -1), styles.size());
                        st.wallStyleId = styles.get(nextIdx);
                        data.setDirty();
                        ConstructionConfig.LineWallStyle ws = cfg.findWallStyle(st.wallStyleId);
                        player.displayClientMessage(Component.literal("§b[牆體樣式] §f" + (ws != null ? ws.label() : st.wallStyleId)), true);
                    }
                }
            }
            case 2 -> {
                st.clearStart();
                data.setDirty();
                player.displayClientMessage(Component.literal("§7[建築槌] §f已清除拉線起點與預覽終點。"), true);
            }
            case 3 -> {
                st.heightMode = Math.floorMod(st.heightMode + (payload.delta() >= 0 ? 1 : -1), 3);
                if (st.heightMode == 1 && st.hasStartPos && st.hasEndPos) {
                    st.endY = st.startY;
                }
                data.setDirty();
                player.displayClientMessage(Component.literal("§b[高度控制] §f切換為：§e" + heightModeLabel(st.heightMode)), true);
            }
            case 4 -> {
                int step = payload.delta() >= 0 ? 1 : -1;
                st.airDistance = Math.max(3, Math.min(32, st.airDistance + step));
                data.setDirty();
                player.displayClientMessage(Component.literal("§b[空中游標投射距離] §f" + st.airDistance + "m"), true);
            }
            case 5 -> {
                if (st.hasStartPos && st.hasEndPos) {
                    int minY = Math.max(50, StarfallConfig.get().buildings().minCutY());
                    switch (payload.delta()) {
                        case 0 -> st.endX += 1;
                        case 1 -> st.endX -= 1;
                        case 2 -> st.endZ += 1;
                        case 3 -> st.endZ -= 1;
                        case 4 -> {
                            st.endY += 1;
                            if (st.heightMode != 2) st.heightMode = 2;
                        }
                        case 5 -> {
                            st.endY = Math.max(minY, st.endY - 1);
                            if (st.heightMode != 2) st.heightMode = 2;
                        }
                        default -> {}
                    }
                    data.setDirty();
                    player.displayClientMessage(Component.literal(String.format(
                            "§b[終點微調] §f(%d, %d, %d) — 再按右鍵或 Enter 確認開工",
                            st.endX, st.endY, st.endZ
                    )), true);
                }
            }
            case 6 -> {
                if (st.hasStartPos && st.hasEndPos
                        && (st.mode == FieldConstructionStore.HammerMode.LINE_WALL
                        || st.mode == FieldConstructionStore.HammerMode.MINE_SPUR)) {
                    executeLockedLineAction(ow, data, player, st);
                }
            }
            default -> {}
        }
        syncHammerStateToPlayer(ow, data, player);
    }

    public static String heightModeLabel(int heightMode) {
        return switch (heightMode) {
            case 1 -> "水平鎖定起點Y (空中平拉)";
            case 2 -> "3D 自由坡度高度";
            default -> "貼地跟隨";
        };
    }

    private static BlockPos resolveBlockClickTarget(
            FieldConstructionStore.HammerPlayerState st, BlockPos pos, net.minecraft.core.Direction face
    ) {
        if (st.mode == FieldConstructionStore.HammerMode.LINE_WALL) {
            return face != null ? pos.relative(face) : pos.above();
        }
        // MINE_SPUR: ground-follow clicks the surface deck block; horizontal/free3D uses exposed face when aiming horizontally/upward
        if (st.heightMode == 0) {
            return pos;
        }
        return face != null ? pos.relative(face) : pos;
    }

    private static void handleLineOrRoadAnchorClick(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            FieldConstructionStore.HammerPlayerState st,
            BlockPos target
    ) {
        int minY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        BlockPos clamped = new BlockPos(target.getX(), Math.max(minY, target.getY()), target.getZ());
        if (!st.hasStartPos) {
            st.hasStartPos = true;
            st.hasEndPos = false;
            st.startX = clamped.getX();
            st.startY = clamped.getY();
            st.startZ = clamped.getZ();
            data.setDirty();
            sp.displayClientMessage(Component.literal(String.format(
                    "§b[%s] §f已鎖定起點 A (%d, %d, %d)，請點選終點 B 進入預覽微調（H 切換高度模式）。",
                    st.mode.zhLabel(), clamped.getX(), clamped.getY(), clamped.getZ()
            )), true);
            syncHammerStateToPlayer(ow, data, sp);
            return;
        }
        if (!st.hasEndPos) {
            st.hasEndPos = true;
            st.endX = clamped.getX();
            st.endY = (st.heightMode == 1) ? st.startY : clamped.getY();
            st.endZ = clamped.getZ();
            data.setDirty();
            sp.displayClientMessage(Component.literal(String.format(
                    "§a[%s] §f已鎖定終點 B (%d, %d, %d)！可用方向鍵/PgUp/PgDn 微調 ±1格，再按右鍵或 Enter 確認開工（Shift+V 取消）。",
                    st.mode.zhLabel(), st.endX, st.endY, st.endZ
            )), true);
            syncHammerStateToPlayer(ow, data, sp);
            return;
        }
        executeLockedLineAction(ow, data, sp, st);
    }

    private static void executeLockedLineAction(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            FieldConstructionStore.HammerPlayerState st
    ) {
        BlockPos start = new BlockPos(st.startX, st.startY, st.startZ);
        BlockPos end = new BlockPos(st.endX, st.heightMode == 1 ? st.startY : st.endY, st.endZ);
        st.clearStart();
        data.setDirty();
        CoreCampaignManager.ActionResult res = (st.mode == FieldConstructionStore.HammerMode.MINE_SPUR)
                ? buildMineSpur(ow, sp, start, end, st.roadStyleId, st.heightMode)
                : buildLineWall(ow, sp, start, end, st.wallStyleId, st.heightMode);
        sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
        syncHammerStateToPlayer(ow, data, sp);
        syncNearbyGhostsToPlayer(data, sp);
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.isCanceled()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!sp.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())) return;

        LAST_BLOCK_INTERACT_TICK.put(sp.getUUID(), sl.getServer().getTickCount());
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§c[戰備待機] §f選址確認後才可使用建築槌。"), true);
            return;
        }

        BlockPos pos = event.getPos();
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.HammerPlayerState st = store.getOrCreateHammerState(sp.getUUID());
        int nowTick = sl.getServer().getTickCount();
        RECENT_HAMMER_STRIKES.put(sp.getUUID(), nowTick);

        // Continue active vehicle flip or salvage hold seamlessly even if crosshair drifts onto an adjacent block
        HoldChannel active = HOLD_CHANNELS.get(sp.getUUID());
        if (active != null && (nowTick - active.lastTouchTick) <= 6) {
            ConstructionConfig activeCfg = StarfallConfig.get().construction();
            if (!active.isSalvage) {
                Entity veh = findVehicleByUuid(sl, active.targetId);
                if (veh != null && veh.isAlive() && veh.distanceTo(sp) <= activeCfg.hammer().vehicleFlipMaxDist()) {
                    event.setCanceled(true);
                    event.setCancellationResult(InteractionResult.SUCCESS);
                    advanceVehicleFlipHold(sl, sp, veh, nowTick);
                    return;
                }
            } else {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                advanceSalvageHold(sl, sp, active.targetId, nowTick);
                return;
            }
        }

        if (st.mode == FieldConstructionStore.HammerMode.SALVAGE) {
            StructureRegistry.StructureEntry fieldHit = findSalvageableAt(data.getStructureRegistry(), store, pos);
            if (fieldHit != null) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                advanceSalvageHold(sl, sp, fieldHit.id(), nowTick);
                return;
            }
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§7[長按回收] §f請對準玩家自建工事、支路或重貨箱陣地長按右鍵。"), true);
            return;
        }

        // Shift + RightClick -> STRICTLY hammer unfinished PROGRESSIVE_SITE (never places A/B, never salvages)
        if (sp.isShiftKeyDown()) {
            StructureRegistry.StructureEntry prog = findProgressiveAt(data.getStructureRegistry(), store, pos);
            if (prog == null) {
                prog = findNearestUnfinishedProgressive(data.getStructureRegistry(), sp, 6.0);
            }
            if (prog != null) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                CoreCampaignManager.ActionResult res = strikeProgressiveSite(sl, data, sp, prog, nowTick);
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
                syncNearbyGhostsToPlayer(data, sp);
                syncHammerStateToPlayer(sl, data, sp);
                return;
            }
            if (st.mode == FieldConstructionStore.HammerMode.LINE_WALL || st.mode == FieldConstructionStore.HammerMode.MINE_SPUR) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.FAIL);
                sp.displayClientMessage(Component.literal("§7[蹲下施工] §f附近無未完工工地（放開 Shift 右鍵可規劃起終點）。"), true);
                return;
            }
        }

        // Plain RightClick in LINE_WALL / MINE_SPUR -> STRICTLY set A/B anchor & confirm preview
        if (st.mode == FieldConstructionStore.HammerMode.LINE_WALL || st.mode == FieldConstructionStore.HammerMode.MINE_SPUR) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            BlockPos target = resolveBlockClickTarget(st, pos, event.getFace());
            handleLineOrRoadAnchorClick(sl, data, sp, st, target);
            return;
        }

        // REPAIR_BUILD plain RightClick:
        // 1) Hint when clicking an unfinished progressive site without Shift
        StructureRegistry.StructureEntry progHint = findProgressiveAt(data.getStructureRegistry(), store, pos);
        if (progHint != null) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            sp.displayClientMessage(Component.literal("§e[施工提示] §f請按住 §bShift + 右鍵§f 敲擊推進施工！"), true);
            syncNearbyGhostsToPlayer(data, sp);
            return;
        }

        // 2) Damaged Ghosts nearby
        ConstructionConfig cfg = StarfallConfig.get().construction();
        if (!store.findGhostsNear(pos.getX(), pos.getY(), pos.getZ(), cfg.hammer().ghostRepairRadius(), 1).isEmpty()) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            CoreCampaignManager.ActionResult res = repairDamagedGhostsNear(sl, sp, pos);
            sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            return;
        }

        // 3) Emplacement pit block whose bound entity was destroyed -> reconstruct weapon entity
        FieldConstructionStore.FieldSiteRecord emplSite = findEmplacementSiteAt(data.getStructureRegistry(), store, pos);
        if (emplSite != null) {
            Entity bound = HeavyCrateDeploymentService.findBoundEmplacementEntity(sl, emplSite);
            if (bound == null || !bound.isAlive()) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                CoreCampaignManager.ActionResult res = HeavyCrateDeploymentService.resupplyEmplacement(sl, sp, emplSite, cfg);
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            }
        }
    }

    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (event.isCanceled()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!sp.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())) return;

        int nowTick = sl.getServer().getTickCount();
        Integer lastBlk = LAST_BLOCK_INTERACT_TICK.get(sp.getUUID());
        Integer lastEnt = LAST_ENTITY_INTERACT_TICK.get(sp.getUUID());
        if ((lastBlk != null && lastBlk == nowTick) || (lastEnt != null && lastEnt == nowTick)) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) return;

        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.HammerPlayerState st = store.getOrCreateHammerState(sp.getUUID());
        ConstructionConfig cfg = StarfallConfig.get().construction();

        // Continue active hold channel (flip or salvage) if player keeps holding right click
        HoldChannel active = HOLD_CHANNELS.get(sp.getUUID());
        if (active != null && (nowTick - active.lastTouchTick) <= 6) {
            if (!active.isSalvage) {
                Entity veh = findVehicleByUuid(sl, active.targetId);
                if (veh != null && veh.isAlive() && veh.distanceTo(sp) <= cfg.hammer().vehicleFlipMaxDist()) {
                    advanceVehicleFlipHold(sl, sp, veh, nowTick);
                    return;
                }
            } else {
                advanceSalvageHold(sl, sp, active.targetId, nowTick);
                return;
            }
        }

        // Shift + RightClick in air -> hammer looked-at / nearby unfinished PROGRESSIVE_SITE
        if (sp.isShiftKeyDown() && st.mode != FieldConstructionStore.HammerMode.SALVAGE) {
            Vec3 eye = sp.getEyePosition();
            Vec3 look = sp.getLookAngle();
            StructureRegistry.StructureEntry prog = null;
            for (double t = 1.0; t <= 6.0; t += 0.5) {
                BlockPos samplePos = BlockPos.containing(eye.add(look.scale(t)));
                prog = findProgressiveAt(data.getStructureRegistry(), store, samplePos);
                if (prog != null) break;
            }
            if (prog == null) {
                prog = findNearestUnfinishedProgressive(data.getStructureRegistry(), sp, 6.0);
            }
            if (prog != null) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.SUCCESS);
                RECENT_HAMMER_STRIKES.put(sp.getUUID(), nowTick);
                CoreCampaignManager.ActionResult res = strikeProgressiveSite(sl, data, sp, prog, nowTick);
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
                syncNearbyGhostsToPlayer(data, sp);
                return;
            }
            if (st.mode == FieldConstructionStore.HammerMode.LINE_WALL || st.mode == FieldConstructionStore.HammerMode.MINE_SPUR) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.FAIL);
                sp.displayClientMessage(Component.literal("§7[蹲下施工] §f附近無未完工工地（放開 Shift 右鍵可規劃起終點）。"), true);
                return;
            }
        }

        if (!sp.isShiftKeyDown() && (st.mode == FieldConstructionStore.HammerMode.LINE_WALL || st.mode == FieldConstructionStore.HammerMode.MINE_SPUR)) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.SUCCESS);
            HitResult ray = sp.pick(32.0, 0.0f, false);
            BlockPos target;
            if (ray instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                target = resolveBlockClickTarget(st, bhr.getBlockPos(), bhr.getDirection());
            } else {
                int airDist = Math.max(3, Math.min(32, st.airDistance));
                target = BlockPos.containing(sp.getEyePosition().add(sp.getLookAngle().scale(airDist)));
            }
            handleLineOrRoadAnchorClick(sl, data, sp, st, target);
            return;
        }

        if (st.mode == FieldConstructionStore.HammerMode.REPAIR_BUILD && !sp.isShiftKeyDown()) {
            // Allow repairing nearby damaged ghosts when aiming at empty air where a block was destroyed
            BlockPos eyeBlock = BlockPos.containing(sp.getEyePosition().add(sp.getLookAngle().scale(3.5)));
            if (!store.findGhostsNear(eyeBlock.getX(), eyeBlock.getY(), eyeBlock.getZ(), cfg.hammer().ghostRepairRadius(), 1).isEmpty()) {
                CoreCampaignManager.ActionResult res = repairDamagedGhostsNear(sl, sp, eyeBlock);
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            }
        }
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        handleEntityHammerInteract(event, event.getTarget(), event.getHand());
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        handleEntityHammerInteract(event, event.getTarget(), event.getHand());
    }

    private static void handleEntityHammerInteract(PlayerInteractEvent event, Entity target, InteractionHand hand) {
        if (event instanceof ICancellableEvent ce && ce.isCanceled()) return;
        if (hand != InteractionHand.MAIN_HAND) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!sp.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())) return;
        if (!isSupportedVehicleOrEmplacement(target)) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) return;

        if (event instanceof ICancellableEvent ce) {
            ce.setCanceled(true);
        }
        if (event instanceof PlayerInteractEvent.EntityInteract ei) {
            ei.setCancellationResult(InteractionResult.SUCCESS);
        } else if (event instanceof PlayerInteractEvent.EntityInteractSpecific eis) {
            eis.setCancellationResult(InteractionResult.SUCCESS);
        }

        int nowTick = sl.getServer().getTickCount();
        Integer prevEntTick = LAST_ENTITY_INTERACT_TICK.put(sp.getUUID(), nowTick);
        if (prevEntTick != null && prevEntTick == nowTick) {
            // NeoForge fires both EntityInteractSpecific and EntityInteract on a single click; process only once per tick!
            return;
        }
        ConstructionConfig cfg = StarfallConfig.get().construction();
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.HammerPlayerState st = store.getOrCreateHammerState(sp.getUUID());
        FieldConstructionStore.FieldSiteRecord site = store.findSiteByEntityUuid(target.getUUID().toString());

        // Continue active salvage or vehicle flip hold even if player crosshair drifts onto entity or releases Shift mid-channel
        HoldChannel active = HOLD_CHANNELS.get(sp.getUUID());
        if (active != null && (nowTick - active.lastTouchTick) <= 6) {
            if (active.isSalvage) {
                advanceSalvageHold(sl, sp, active.targetId, nowTick);
                return;
            }
            if (target.getUUID().toString().equals(active.targetId)) {
                advanceVehicleFlipHold(sl, sp, target, nowTick);
                return;
            }
        }

        // Salvage mode or Shift+Hammer on owned emplacement -> hold-to-salvage
        if (st.mode == FieldConstructionStore.HammerMode.SALVAGE && site != null) {
            advanceSalvageHold(sl, sp, site.structureId(), nowTick);
            return;
        }

        // Shift + Hammer on owned emplacement -> quick credit ammo resupply
        if (sp.isShiftKeyDown() && site != null) {
            CoreCampaignManager.ActionResult res = HeavyCrateDeploymentService.resupplyEmplacement(sl, sp, site, cfg);
            sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            return;
        }

        // Flipped/tilted vehicle or Shift+Hammer on mobile vehicle -> 3s hydraulic upright-flip
        if (site == null && (isVehicleTiltedOrStuck(target) || sp.isShiftKeyDown())) {
            advanceVehicleFlipHold(sl, sp, target, nowTick);
            return;
        }

        // Otherwise repair vehicle/emplacement HP & energy
        CoreCampaignManager.ActionResult res = repairVehicleOrEmplacement(sl, data, sp, target, cfg);
        sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
    }

    public static void onPlayerDamaged(LivingDamageEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        HoldChannel ch = HOLD_CHANNELS.remove(sp.getUUID());
        if (ch != null) {
            sp.displayClientMessage(Component.literal("§c[施工中斷] §f受到攻擊，引導已取消。"), true);
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        int nowTick = srv.getTickCount();
        ConstructionConfig cfg = StarfallConfig.get().construction();
        CampaignSavedData data = CampaignSavedData.get(ow);

        // Tick & validate active hold channels (3s vehicle flip / 2s salvage)
        if (!HOLD_CHANNELS.isEmpty()) {
            Iterator<Map.Entry<UUID, HoldChannel>> it = HOLD_CHANNELS.entrySet().iterator();
            while (it.hasNext()) {
                HoldChannel ch = it.next().getValue();
                ServerPlayer sp = srv.getPlayerList().getPlayer(ch.playerUuid);
                if (sp == null || !sp.isAlive() || sp.isSpectator()
                        || !sp.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())
                        || (nowTick - ch.lastTouchTick) > 6) {
                    it.remove();
                    if (sp != null) {
                        sp.displayClientMessage(Component.literal(ch.isSalvage ? "§7[長按回收] §f已中斷。" : "§7[液壓翻正] §f已中斷。"), true);
                    }
                    continue;
                }
                if (!ch.isSalvage) {
                    Entity veh = findVehicleByUuid(ow, ch.targetId);
                    if (veh == null || !veh.isAlive() || veh.distanceTo(sp) > cfg.hammer().vehicleFlipMaxDist()) {
                        it.remove();
                        sp.displayClientMessage(Component.literal("§c[液壓翻正] §f距離過遠或載具已失效，翻正中斷。"), true);
                    }
                } else {
                    StructureRegistry.StructureEntry salvageTarget = data.getStructureRegistry().get(ch.targetId);
                    if (salvageTarget == null || !isWithinStructureHoldDistance(sp, salvageTarget, cfg.hammer().vehicleFlipMaxDist() + 4.0)) {
                        it.remove();
                        sp.displayClientMessage(Component.literal("§c[長按回收] §f距離目標過遠或目標已失效，回收中斷。"), true);
                    }
                }
            }
        }

        syncCounter++;
        if (syncCounter >= 10) {
            syncCounter = 0;
            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                syncNearbyGhostsToPlayer(data, sp, false);
                boolean holdingHammer = sp.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get());
                boolean holdingShovel = sp.getMainHandItem().is(StarfallRegistry.SAPPER_SHOVEL.get());
                ResourceLocation heldKey = BuiltInRegistries.ITEM.getKey(sp.getMainHandItem().getItem());
                boolean holdingCrate = StarfallRegistry.MOD_ID.equals(heldKey.getNamespace()) && cfg.findCrate(heldKey.getPath()) != null;
                if (holdingHammer || holdingCrate || holdingShovel) {
                    syncHammerStateToPlayer(ow, data, sp);
                    if (holdingShovel) {
                        SapperToolService.syncShovelStateToPlayer(data, sp);
                    }
                }
            }
        }
    }

    public static void syncHammerStateToPlayer(ServerLevel ow, CampaignSavedData data, ServerPlayer sp) {
        if (sp == null || sp.connection == null) return;
        ConstructionConfig cfg = StarfallConfig.get().construction();
        FieldConstructionStore.HammerPlayerState st = data.getFieldConstructionStore().getOrCreateHammerState(sp.getUUID());
        var eval = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), sp.getX(), sp.getZ(), cfg);
        PacketDistributor.sendToPlayer(sp, new S2CHammerStatePayload(
                st.mode.id(), st.wallStyleId, st.roadStyleId, st.heightMode, st.airDistance,
                st.hasStartPos, st.startX, st.startY, st.startZ,
                st.hasEndPos, st.endX, st.endY, st.endZ,
                eval.hasAnchors(), eval.insideCorridor(), eval.distanceToNearestAnchor(),
                eval.nearestAnchorX(), eval.nearestAnchorZ(), eval.corridorHalfWidth()
        ));
    }

    public static void syncNearbyGhostsToPlayer(CampaignSavedData data, ServerPlayer sp) {
        syncNearbyGhostsToPlayer(data, sp, true);
    }

    public static void syncNearbyGhostsToPlayer(CampaignSavedData data, ServerPlayer sp, boolean force) {
        if (sp == null || sp.connection == null) return;
        int px = sp.blockPosition().getX();
        int py = sp.blockPosition().getY();
        int pz = sp.blockPosition().getZ();
        List<S2CDamagedGhostsPayload.GhostVoxel> voxels = new ArrayList<>(256);

        List<FieldConstructionStore.DamagedGhostRecord> near = data.getFieldConstructionStore().findGhostsNear(
                px, py, pz, 48, 128
        );
        for (FieldConstructionStore.DamagedGhostRecord g : near) {
            voxels.add(new S2CDamagedGhostsPayload.GhostVoxel(g.x(), g.y(), g.z(), g.expectedBlockSpec(), false));
        }

        // Include up to 256 remaining unbuilt non-air planned voxels from nearby UNDER_CONSTRUCTION field PROGRESSIVE_SITEs
        int progBudget = 256;
        int progAdded = 0;
        FieldConstructionStore store = data.getFieldConstructionStore();
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (progAdded >= progBudget) break;
            if (e.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                    || e.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
                continue;
            }
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) continue;
            if (px < e.minX() - 48 || px > e.maxX() + 48 || pz < e.minZ() - 48 || pz > e.maxZ() + 48) continue;
            FieldConstructionStore.FieldSiteRecord site = store.getSite(e.id());
            if (site == null || site.plannedBlocks().isEmpty()) continue;
            List<FieldConstructionStore.SavedBlock> planned = site.plannedBlocks();
            int startIdx = Math.max(0, e.placedBlocks());
            for (int i = startIdx; i < planned.size() && progAdded < progBudget; i++) {
                FieldConstructionStore.SavedBlock sb = planned.get(i);
                String spec = sb.blockSpec();
                if (spec == null || spec.isBlank() || "minecraft:air".equals(spec)
                        || "minecraft:cave_air".equals(spec) || "minecraft:void_air".equals(spec)) {
                    continue;
                }
                voxels.add(new S2CDamagedGhostsPayload.GhostVoxel(sb.x(), sb.y(), sb.z(), spec, true));
                progAdded++;
            }
        }

        long hash = 1469598103934665603L;
        for (S2CDamagedGhostsPayload.GhostVoxel gv : voxels) {
            hash = (hash ^ BlockPos.asLong(gv.x(), gv.y(), gv.z())) * 1099511628211L;
            hash = (hash ^ (gv.progressive() ? 1L : 0L)) * 1099511628211L;
            hash = (hash ^ gv.blockSpec().hashCode()) * 1099511628211L;
        }
        int nowTick = sp.server != null ? sp.server.getTickCount() : 0;
        if (!force) {
            Long prevHash = LAST_GHOST_SYNC_HASH.get(sp.getUUID());
            Integer prevTick = LAST_GHOST_SYNC_TICK.get(sp.getUUID());
            if (prevHash != null && prevHash == hash && prevTick != null && (nowTick - prevTick) < 40) {
                return;
            }
        }
        LAST_GHOST_SYNC_HASH.put(sp.getUUID(), hash);
        LAST_GHOST_SYNC_TICK.put(sp.getUUID(), nowTick);
        PacketDistributor.sendToPlayer(sp, new S2CDamagedGhostsPayload(voxels));
    }

    // --- Core Business Methods (shared by live player interaction & Phase2WorldSelftest) ---

    public static CoreCampaignManager.ActionResult strikeProgressiveSite(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            StructureRegistry.StructureEntry prog,
            int nowTick
    ) {
        ConstructionConfig cfg = StarfallConfig.get().construction();
        int baseBudget = cfg.hammer().progressiveBlockBudgetPerStrike();
        if (prog.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
            baseBudget = Math.max(baseBudget, Math.min(800, (int) Math.ceil(prog.totalBlocks() / 36.0)));
        } else {
            FieldConstructionStore.FieldSiteRecord fs = data.getFieldConstructionStore().getSite(prog.id());
            if (fs != null && "foxhole_crate".equals(fs.crateId())) {
                baseBudget = Math.max(baseBudget, (int) Math.round(baseBudget * cfg.hammer().foxholeProgressiveSpeedMultiplier()));
            }
        }
        int coopExtras = countCoopHammerers(ow, sp, prog, nowTick);
        double mult = Math.min(cfg.hammer().coopMaxMultiplier(), 1.0 + coopExtras * cfg.hammer().coopBonusPerExtraPlayer());
        int budget = Math.max(1, (int) Math.round(baseBudget * mult));

        CoreCampaignManager.ActionResult res;
        if (prog.kind() == StructureRegistry.StructureKind.HQ_SLOT && !prog.slotId().isBlank()) {
            res = BuildingEngineManager.advanceSlotConstruction(ow.getServer(), prog.slotId(), budget);
        } else {
            res = BuildingEngineManager.advanceFieldProgressiveSite(ow, data, prog.id(), budget, sp);
        }

        if (res.ok()) {
            BlockPos center = new BlockPos((prog.minX() + prog.maxX()) / 2, prog.minY() + 1, (prog.minZ() + prog.maxZ()) / 2);
            ow.playSound(null, center, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.7f, 1.25f);
            ow.sendParticles(ParticleTypes.CRIT, center.getX() + 0.5, center.getY() + 0.5, center.getZ() + 0.5, 10, 0.8, 0.5, 0.8, 0.05);
            if (sp != null) {
                syncNearbyGhostsToPlayer(data, sp);
            }
        }
        return res;
    }

    public static CoreCampaignManager.ActionResult repairDamagedGhostsNear(
            ServerLevel ow,
            ServerPlayer sp,
            BlockPos center
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        FieldConstructionStore store = data.getFieldConstructionStore();
        ConstructionConfig cfg = StarfallConfig.get().construction();
        int radius = cfg.hammer().ghostRepairRadius();
        int batchLimit = cfg.hammer().ghostRepairBlocksPerClick();

        List<FieldConstructionStore.DamagedGhostRecord> ghosts = store.findGhostsNear(
                center.getX(), center.getY(), center.getZ(), radius, batchLimit
        );
        if (ghosts.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "附近無受損建築虛影。");
        }

        int cost = cfg.hammer().ghostRepairCreditsPerBatch();
        if (sp != null && !sp.isCreative() && cost > 0) {
            if (!ConstructionLedgerLogic.executeCreditSplit(data.getLedger(), sp.getUUID(), cost)) {
                return new CoreCampaignManager.ActionResult(false, "虛影修復需要 " + cost + " 信用幣。");
            }
        }

        BuildingConfig bCfg = StarfallConfig.get().buildings();
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(ghosts.size());
        for (FieldConstructionStore.DamagedGhostRecord g : ghosts) {
            BlockState st = NbtBlueprintCache.parseBlockSpec(g.expectedBlockSpec());
            edits.add(new ChunkSectionBatchWriter.BlockEdit(g.x(), g.y(), g.z(), st));
            store.removeGhostAt(g.x(), g.y(), g.z());
            com.starfall.bastion.warfront.WarfrontManager.onStructureGhostRepaired(ow, data, g.structureId());
        }
        ChunkSectionBatchWriter.applyBatch(ow, edits, 0, edits.size(), Long.MAX_VALUE, bCfg);
        SupplyConvoyManager.bumpRoadGraphRevision();
        data.setDirty();
        if (sp != null) {
            syncNearbyGhostsToPlayer(data, sp);
        }
        ow.playSound(null, center, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.7f, 1.35f);
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已消耗 %d 信用幣修復 %d 格受損虛影（剩餘 %d 格）。",
                (sp != null && sp.isCreative()) ? 0 : cost, ghosts.size(), store.ghostCount()
        ));
    }

    public static CoreCampaignManager.ActionResult buildLineWall(
            ServerLevel ow,
            ServerPlayer sp,
            BlockPos a,
            BlockPos b,
            String styleId
    ) {
        return buildLineWall(ow, sp, a, b, styleId, 0);
    }

    public static CoreCampaignManager.ActionResult buildLineWall(
            ServerLevel ow,
            ServerPlayer sp,
            BlockPos a,
            BlockPos b,
            String styleId,
            int heightMode
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        ConstructionConfig cfg = StarfallConfig.get().construction();
        BuildingConfig bCfg = StarfallConfig.get().buildings();

        ConstructionConfig.LineWallStyle style = cfg.findWallStyle(styleId);
        if (style == null) {
            return new CoreCampaignManager.ActionResult(false, "找不到牆體樣式：" + styleId);
        }

        int dx = b.getX() - a.getX();
        int dz = b.getZ() - a.getZ();
        double dist = Math.hypot(dx, dz);
        if (dist > cfg.hammer().lineWallMaxLength()) {
            return new CoreCampaignManager.ActionResult(false, String.format(
                    "拉線長度 %.1fm 超出上限 %dm！", dist, cfg.hammer().lineWallMaxLength()
            ));
        }

        List<int[]> linePts = bresenhamXZ(a.getX(), a.getZ(), b.getX(), b.getZ());
        if (linePts.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "無效的拉線座標。");
        }

        // Validate every column against 180m corridor, height lock, y>=50, and protected structures
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        List<int[]> colBases = new ArrayList<>(linePts.size());
        int ptCount = linePts.size();

        for (int i = 0; i < ptCount; i++) {
            int cx = linePts.get(i)[0];
            int cz = linePts.get(i)[1];
            var eval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), cx + 0.5, cz + 0.5, cfg);
            if (eval.hasAnchors() && !eval.insideCorridor()) {
                return new CoreCampaignManager.ActionResult(false, String.format(
                        "拉線路徑 (%d, %d) 超出 180m 戰線走廊（%.0fm）！", cx, cz, eval.distanceToNearestAnchor()
                ));
            }
            int wgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, cx, cz);
            double t = ptCount <= 1 ? 0.0 : i / (double) (ptCount - 1);
            int interpY = (int) Math.round(a.getY() + (b.getY() - a.getY()) * t);
            int baseY;
            if (heightMode == 1) {
                baseY = Math.max(bCfg.minCutY(), a.getY());
            } else if (heightMode == 2) {
                baseY = Math.max(bCfg.minCutY(), interpY);
            } else {
                int liveTop = eval.insideFriendlyBaseBounds()
                        ? findLiveSolidGroundY(ow, cx, cz, Math.max(interpY, wgSurf), bCfg.minCutY(), 3)
                        : findLiveSolidGroundY(ow, cx, cz, wgSurf, bCfg.minCutY(), 0);
                if (!eval.insideFriendlyBaseBounds()) {
                    for (StructureRegistry.StructureEntry re : reg.all()) {
                        if (re.kind() != StructureRegistry.StructureKind.MINE_SPUR_ROAD
                                || re.buildState() != StructureRegistry.BuildState.COMPLETED
                                || re.roadCenterline() == null || re.roadCenterline().isEmpty()) {
                            continue;
                        }
                        if (cx < re.minX() || cx > re.maxX() || cz < re.minZ() || cz > re.maxZ()) continue;
                        int halfW = Math.max(1, re.roadWidth() / 2);
                        boolean onSpurXZ = false;
                        for (int[] pt : re.roadCenterline()) {
                            if (Math.abs(cx - pt[0]) <= halfW && Math.abs(cz - pt[2]) <= halfW) {
                                onSpurXZ = true;
                                break;
                            }
                        }
                        if (onSpurXZ) {
                            int deckY = FrontlineCorridorLogic.resolveRoadColumnDeckY(re.roadCenterline(), cx, cz);
                            if (deckY > liveTop) {
                                liveTop = deckY;
                            }
                        }
                    }
                }
                baseY = (liveTop >= bCfg.minCutY()) ? (liveTop + 1) : Math.max(bCfg.minCutY(), wgSurf);
                StructureRegistry.HqCompoundState hqsState = reg.getHqState();
                if (eval.insideFriendlyBaseBounds() && hqsState != null && hqsState.terrainMode() == TerrainMode.SEA) {
                    baseY = Math.max(baseY, hqsState.baseY());
                }
            }
            int topY = baseY + style.height() - 1;
            var hr = FrontlineCorridorLogic.checkOutdoorHeight(eval.insideFriendlyBaseBounds(), topY, wgSurf, false, cfg);
            if (!hr.allowed()) {
                return new CoreCampaignManager.ActionResult(false, hr.reason());
            }
            for (int y = baseY; y <= topY; y++) {
                if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, cx, y, cz)
                        || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, cx, y, cz)
                        || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, store, cx, y, cz, false)) {
                    return new CoreCampaignManager.ActionResult(false, "拉線路徑與基地受保護系統設施或既有結構重疊！");
                }
                BlockState curSt = ow.getBlockState(new BlockPos(cx, y, cz));
                if (curSt.is(StarfallRegistry.BASTION_CORE.get()) || curSt.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                    return new CoreCampaignManager.ActionResult(false, "拉線路徑包含核心祭壇或遺物箱，禁止覆蓋！");
                }
            }
            colBases.add(new int[]{cx, baseY, cz});
            minX = Math.min(minX, cx);
            maxX = Math.max(maxX, cx);
            minZ = Math.min(minZ, cz);
            maxZ = Math.max(maxZ, cz);
            minY = Math.min(minY, baseY);
            maxY = Math.max(maxY, topY);
        }

        int blockCount = colBases.size() * style.height();
        long creditsCost = (long) colBases.size() * style.creditsPerMeter();
        int alloyCost = ConstructionLedgerLogic.computeAlloyCost(blockCount, style);

        boolean charge = sp != null && !sp.isCreative();
        ConstructionLedgerLogic.CreditSplitPlan creditPlan = null;
        if (charge) {
            var split = ConstructionLedgerLogic.planCreditSplit(
                    data.getLedger().getCredits(sp.getUUID()),
                    data.getLedger().getTeamTreasuryCredits(),
                    creditsCost
            );
            if (!split.affordable()) {
                return new CoreCampaignManager.ActionResult(false, "拉線築牆信用幣不足（需 " + creditsCost + "，缺 " + split.shortfall() + "）。");
            }
            if (alloyCost > 0 && BuildingEngineManager.countPlayerAlloy(sp) < alloyCost) {
                return new CoreCampaignManager.ActionResult(false, "背包精煉合金錠不足（需 " + alloyCost + "）。");
            }
            creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(data.getLedger(), sp.getUUID(), creditsCost);
            if (creditPlan == null) {
                return new CoreCampaignManager.ActionResult(false, "信用幣扣款失敗。");
            }
            if (alloyCost > 0 && !BuildingEngineManager.consumePlayerAlloy(sp, alloyCost)) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), sp.getUUID(), creditPlan);
                return new CoreCampaignManager.ActionResult(false, "精煉合金扣款失敗。");
            }
        }

        List<FieldConstructionStore.SavedBlock> origTerrain = new ArrayList<>(blockCount);
        List<FieldConstructionStore.SavedBlock> plannedSaved = new ArrayList<>(blockCount);
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(blockCount);
        BlockState primary = NbtBlueprintCache.parseBlockSpec(style.primaryBlock());
        BlockState cap = NbtBlueprintCache.parseBlockSpec(style.capBlock());
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int[] col : colBases) {
            int cx = col[0], by = col[1], cz = col[2];
            for (int dy = 0; dy < style.height(); dy++) {
                int wy = by + dy;
                ow.getChunk(cx >> 4, cz >> 4);
                BlockState prev = ow.getBlockState(mpos.set(cx, wy, cz));
                origTerrain.add(new FieldConstructionStore.SavedBlock(cx, wy, cz, NbtBlueprintCache.serializeBlockState(prev)));
                BlockState target = (dy == style.height() - 1) ? cap : primary;
                plannedSaved.add(new FieldConstructionStore.SavedBlock(cx, wy, cz, NbtBlueprintCache.serializeBlockState(target)));
                edits.add(new ChunkSectionBatchWriter.BlockEdit(cx, wy, cz, target));
            }
        }

        String structId = store.allocateStructureId("wall");
        int day = Math.max(1, data.getDayNumber());
        boolean useProgressive = edits.size() > 1 && style.progressive();

        if (useProgressive) {
            // Place starter marker blocks at ends so player sees and hammers the progressive site
            BlockState frame = StarfallRegistry.FORT_FRAME.get().defaultBlockState();
            int[] first = colBases.get(0);
            int[] last = colBases.get(colBases.size() - 1);
            ow.setBlock(new BlockPos(first[0], first[1], first[2]), frame, 3);
            ow.setBlock(new BlockPos(last[0], last[1], last[2]), frame, 3);
            reg.register(new StructureRegistry.StructureEntry(
                    structId, StructureRegistry.StructureKind.PLAYER_FORTIFICATION, "wall/" + style.id(), "",
                    1, 1, minX, minY, minZ, 0,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.PROGRESSIVE_SITE,
                    0, Math.max(1, edits.size()), false, day, List.of(), 0
            ));
        } else {
            ChunkSectionBatchWriter.applyBatch(ow, edits, 0, edits.size(), Long.MAX_VALUE, bCfg);
            reg.register(new StructureRegistry.StructureEntry(
                    structId, StructureRegistry.StructureKind.PLAYER_FORTIFICATION, "wall/" + style.id(), "",
                    1, 1, minX, minY, minZ, 0,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.COMPLETED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    edits.size(), Math.max(1, edits.size()), true, day, List.of(), 0
            ));
        }

        store.putSite(new FieldConstructionStore.FieldSiteRecord(
                structId,
                StructureRegistry.StructureKind.PLAYER_FORTIFICATION.name(),
                "wall/" + style.id(),
                "",
                sp != null ? sp.getUUID().toString() : "",
                day,
                useProgressive ? 0L : ow.getGameTime(),
                charge ? creditsCost : 0L,
                charge ? alloyCost : 0,
                0L,
                "",
                (charge && creditPlan != null) ? creditPlan.fromTreasury() : 0L,
                0,
                "", "", 0, 0, 0, false,
                plannedSaved,
                origTerrain,
                List.of(),
                0
        ));
        data.setDirty();
        ow.playSound(null, b, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.8f, 1.05f);

        return new CoreCampaignManager.ActionResult(true, String.format(
                "%s %s (%d m, 扣款 %d 信用幣%s)%s",
                style.label(), structId, colBases.size(),
                charge ? creditsCost : 0L,
                (charge && alloyCost > 0) ? (" + " + alloyCost + " 精煉合金") : "",
                useProgressive ? " — 已放置工地框架，請按住 Shift+右鍵 敲擊建造！" : " 已築成！"
        ));
    }

    public static CoreCampaignManager.ActionResult buildMineSpur(
            ServerLevel ow,
            ServerPlayer sp,
            BlockPos a,
            BlockPos b
    ) {
        return buildMineSpur(ow, sp, a, b, "asphalt_road_3w", 0);
    }

    public static CoreCampaignManager.ActionResult buildMineSpur(
            ServerLevel ow,
            ServerPlayer sp,
            BlockPos a,
            BlockPos b,
            String roadStyleId,
            int heightMode
    ) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        ConstructionConfig cfg = StarfallConfig.get().construction();
        BuildingConfig bCfg = StarfallConfig.get().buildings();
        ConstructionConfig.MineSpurConfig spurCfg = cfg.hammer().mineSpur();
        ConstructionConfig.MineSpurStyle roadStyle = cfg.findRoadStyle(roadStyleId);

        int roadWidth = roadStyle != null ? roadStyle.width() : spurCfg.width();
        String label = roadStyle != null ? roadStyle.label() : "3 寬礦脈支路";
        int creditsPerMeter = roadStyle != null ? roadStyle.creditsPerMeter() : spurCfg.creditsPerMeter();
        int alloyCost = roadStyle != null ? roadStyle.alloyPerSegment() : spurCfg.alloyPerSegment();
        String surfSpec = roadStyle != null ? roadStyle.surfaceBlock() : spurCfg.surfaceBlock();
        String centerSpec = (roadStyle != null && !roadStyle.centerBlock().isBlank()) ? roadStyle.centerBlock() : surfSpec;
        String edgeSpec = roadStyle != null ? roadStyle.edgeBlock() : spurCfg.edgeBlock();
        String railSpec = roadStyle != null ? roadStyle.railingBlock() : "";
        String subBaseSpec = (roadStyle != null && !roadStyle.subBaseBlock().isBlank()) ? roadStyle.subBaseBlock() : "minecraft:stone_bricks";

        double dist = Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ());
        if (dist > spurCfg.maxLength()) {
            return new CoreCampaignManager.ActionResult(false, String.format(
                    "支路長度 %.1fm 超出單段上限 %dm！", dist, spurCfg.maxLength()
            ));
        }

        // Start point must anchor within existing 180m frontline corridor
        var startEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), a.getX() + 0.5, a.getZ() + 0.5, cfg);
        if (startEval.hasAnchors() && !startEval.insideCorridor()) {
            return new CoreCampaignManager.ActionResult(false, "支路起點必須位於現有 180m 戰線走廊內！");
        }

        List<int[]> linePts = bresenhamXZ(a.getX(), a.getZ(), b.getX(), b.getZ());
        if (linePts.size() < 2) {
            return new CoreCampaignManager.ActionResult(false, "支路起終點距離過短。");
        }

        int halfW = Math.max(1, roadWidth / 2);
        List<int[]> centerline = new ArrayList<>(linePts.size());
        int startCx = linePts.get(0)[0];
        int startCz = linePts.get(0)[1];
        var firstEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), startCx + 0.5, startCz + 0.5, cfg);
        int prevY = (heightMode == 0)
                ? findLiveRoadTopY(ow, startCx, startCz, a.getY(), bCfg.minCutY(), firstEval.insideFriendlyBaseBounds())
                : Math.max(bCfg.minCutY(), a.getY());
        int ptCount = linePts.size();
        boolean hasRailing = railSpec != null && !railSpec.isBlank();

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        for (int i = 0; i < ptCount; i++) {
            int cx = linePts.get(i)[0];
            int cz = linePts.get(i)[1];
            double t = ptCount <= 1 ? 0.0 : i / (double) (ptCount - 1);
            var centerEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), cx + 0.5, cz + 0.5, cfg);
            int centerWgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, cx, cz);
            int targetY;
            if (heightMode == 1) {
                targetY = Math.max(bCfg.minCutY(), a.getY());
            } else if (heightMode == 2) {
                targetY = Math.max(bCfg.minCutY(), (int) Math.round(a.getY() + (b.getY() - a.getY()) * t));
            } else {
                int liveGround = findLiveRoadTopY(ow, cx, cz, prevY, bCfg.minCutY(), centerEval.insideFriendlyBaseBounds());
                targetY = liveGround;
                if (targetY > prevY + 1) targetY = prevY + 1;
                else if (targetY < prevY - 1) targetY = prevY - 1;
                if (!centerEval.insideFriendlyBaseBounds()) {
                    int maxCenterDeckY = centerWgSurf + cfg.outdoorNormalMaxLiftAboveSurface() - 1 - (hasRailing ? 1 : 0);
                    targetY = Math.min(targetY, maxCenterDeckY);
                }
                targetY = Math.max(bCfg.minCutY(), targetY);
            }
            prevY = targetY;

            int topCenterY = hasRailing ? (targetY + 1) : targetY;
            var hr = FrontlineCorridorLogic.checkOutdoorHeight(centerEval.insideFriendlyBaseBounds(), topCenterY, centerWgSurf, hasRailing && heightMode != 0, cfg);
            if (!hr.allowed()) {
                return new CoreCampaignManager.ActionResult(false, "道路高度違規：" + hr.reason());
            }
            centerline.add(new int[]{cx, targetY, cz, 0});
        }

        List<FrontlineCorridorLogic.RoadColumn> roadCols = FrontlineCorridorLogic.computeRoadColumns(
                centerline, halfW, a.getX(), a.getZ(), b.getX(), b.getZ()
        );
        if (roadCols.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "道路列規劃為空。");
        }

        for (FrontlineCorridorLogic.RoadColumn col : roadCols) {
            int wx = col.x();
            int wz = col.z();
            int targetY = col.deckY();
            for (int sy = Math.max(bCfg.minWritableY(), targetY - 1); sy <= targetY + 3; sy++) {
                if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, wx, sy, wz)
                        || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, wx, sy, wz)
                        || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, store, wx, sy, wz, false)) {
                    return new CoreCampaignManager.ActionResult(false, "支路與受保護基地設施或既有結構重疊！");
                }
                BlockState curSt = ow.getBlockState(new BlockPos(wx, sy, wz));
                if (curSt.is(StarfallRegistry.BASTION_CORE.get()) || curSt.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                    return new CoreCampaignManager.ActionResult(false, "支路範圍包含核心祭壇或遺物箱，禁止覆蓋！");
                }
            }
            minX = Math.min(minX, wx);
            maxX = Math.max(maxX, wx);
            minZ = Math.min(minZ, wz);
            maxZ = Math.max(maxZ, wz);
            minY = Math.min(minY, Math.max(bCfg.minWritableY(), targetY - 2));
            maxY = Math.max(maxY, targetY + 3);
        }

        long creditsCost = (long) linePts.size() * creditsPerMeter;
        boolean charge = sp != null && !sp.isCreative();
        ConstructionLedgerLogic.CreditSplitPlan creditPlan = null;
        if (charge) {
            var split = ConstructionLedgerLogic.planCreditSplit(
                    data.getLedger().getCredits(sp.getUUID()),
                    data.getLedger().getTeamTreasuryCredits(),
                    creditsCost
            );
            if (!split.affordable()) {
                return new CoreCampaignManager.ActionResult(false, "道路鋪設信用幣不足（需 " + creditsCost + "，缺 " + split.shortfall() + "）。");
            }
            if (alloyCost > 0 && BuildingEngineManager.countPlayerAlloy(sp) < alloyCost) {
                return new CoreCampaignManager.ActionResult(false, "精煉合金錠不足（需 " + alloyCost + "）。");
            }
            creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(data.getLedger(), sp.getUUID(), creditsCost);
            if (creditPlan == null) {
                return new CoreCampaignManager.ActionResult(false, "信用幣扣款失敗。");
            }
            if (alloyCost > 0 && !BuildingEngineManager.consumePlayerAlloy(sp, alloyCost)) {
                ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), sp.getUUID(), creditPlan);
                return new CoreCampaignManager.ActionResult(false, "精煉合金扣款失敗。");
            }
        }

        BlockState surfState = NbtBlueprintCache.parseBlockSpec(surfSpec);
        BlockState centerState = NbtBlueprintCache.parseBlockSpec(centerSpec);
        BlockState edgeState = NbtBlueprintCache.parseBlockSpec(edgeSpec);
        BlockState railState = hasRailing ? NbtBlueprintCache.parseBlockSpec(railSpec) : Blocks.AIR.defaultBlockState();
        BlockState subBase = NbtBlueprintCache.parseBlockSpec(subBaseSpec);
        BlockState air = Blocks.AIR.defaultBlockState();

        Map<Long, ChunkSectionBatchWriter.BlockEdit> editMap = new LinkedHashMap<>();
        java.util.Set<Long> prioritySurfaceKeys = new java.util.HashSet<>();
        BlockPos.MutableBlockPos mposScan = new BlockPos.MutableBlockPos();
        for (FrontlineCorridorLogic.RoadColumn col : roadCols) {
            int wx = col.x();
            int wz = col.z();
            int dy = col.deckY();
            ow.getChunk(wx >> 4, wz >> 4);
            BlockState deckState = !col.isEdge()
                    ? ((roadWidth >= 5 && col.perpDist() <= 0.65) ? centerState : surfState)
                    : edgeState;
            long deckKey = BlockPos.asLong(wx, dy, wz);
            editMap.put(deckKey, new ChunkSectionBatchWriter.BlockEdit(wx, dy, wz, deckState));
            prioritySurfaceKeys.add(deckKey);
            int subY = Math.max(bCfg.minWritableY(), dy - 1);
            editMap.put(BlockPos.asLong(wx, subY, wz), new ChunkSectionBatchWriter.BlockEdit(wx, subY, wz, subBase));

            int airStart = dy + 1;
            if (hasRailing && col.isEdge() && !col.nearEnds()) {
                long railKey = BlockPos.asLong(wx, dy + 1, wz);
                editMap.put(railKey, new ChunkSectionBatchWriter.BlockEdit(wx, dy + 1, wz, railState));
                prioritySurfaceKeys.add(railKey);
                airStart = dy + 2;
            }
            for (int cy = Math.max(bCfg.minCutY(), airStart); cy <= dy + 3; cy++) {
                if (!ow.getBlockState(mposScan.set(wx, cy, wz)).isAir()) {
                    editMap.put(BlockPos.asLong(wx, cy, wz), new ChunkSectionBatchWriter.BlockEdit(wx, cy, wz, air));
                }
            }

            // Periodic bridge piers down to solid ground when elevated above natural surface
            if (heightMode != 0 && col.isEdge() && (col.ownerIdx() % 8 == 0)) {
                for (int py = dy - 2; py >= bCfg.minWritableY(); py--) {
                    if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, wx, py, wz)
                            || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, wx, py, wz)
                            || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, store, wx, py, wz, true)) {
                        break;
                    }
                    BlockState curPier = ow.getBlockState(new BlockPos(wx, py, wz));
                    if (curPier.is(StarfallRegistry.BASTION_CORE.get()) || curPier.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                        break;
                    }
                    if (!curPier.isAir() && !curPier.liquid() && !curPier.canBeReplaced()) {
                        break;
                    }
                    editMap.put(BlockPos.asLong(wx, py, wz), new ChunkSectionBatchWriter.BlockEdit(wx, py, wz, subBase));
                    minY = Math.min(minY, py);
                }
            }
        }

        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(editMap.values());
        final int axSort = a.getX();
        final int azSort = a.getZ();
        edits.sort(Comparator
                .comparingInt((ChunkSectionBatchWriter.BlockEdit e) -> {
                    if (prioritySurfaceKeys.contains(BlockPos.asLong(e.x(), e.y(), e.z()))) return 0;
                    if (!e.state().isAir()) return 1;
                    return 2;
                })
                .thenComparingInt(e -> {
                    int dxS = e.x() - axSort;
                    int dzS = e.z() - azSort;
                    return dxS * dxS + dzS * dzS;
                })
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y));

        List<FieldConstructionStore.SavedBlock> origTerrain = new ArrayList<>(edits.size());
        List<FieldConstructionStore.SavedBlock> plannedSaved = new ArrayList<>(edits.size());
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (ChunkSectionBatchWriter.BlockEdit ed : edits) {
            ow.getChunk(ed.x() >> 4, ed.z() >> 4);
            BlockState prev = ow.getBlockState(mpos.set(ed.x(), ed.y(), ed.z()));
            origTerrain.add(new FieldConstructionStore.SavedBlock(ed.x(), ed.y(), ed.z(), NbtBlueprintCache.serializeBlockState(prev)));
            plannedSaved.add(new FieldConstructionStore.SavedBlock(ed.x(), ed.y(), ed.z(), NbtBlueprintCache.serializeBlockState(ed.state())));
        }

        String structId = store.allocateStructureId("spur");
        int day = Math.max(1, data.getDayNumber());
        boolean useProgressive = edits.size() > 1;
        String bpId = roadStyle != null ? ("road/" + roadStyle.id()) : "road/mine_spur";

        if (useProgressive) {
            BlockState frame = StarfallRegistry.FORT_FRAME.get().defaultBlockState();
            int[] firstPt = centerline.get(0);
            int[] lastPt = centerline.get(centerline.size() - 1);
            ow.setBlock(new BlockPos(firstPt[0], firstPt[1] + 1, firstPt[2]), frame, 3);
            if (centerline.size() >= 6) {
                int[] midPt = centerline.get(centerline.size() / 2);
                ow.setBlock(new BlockPos(midPt[0], midPt[1] + 1, midPt[2]), frame, 3);
            }
            ow.setBlock(new BlockPos(lastPt[0], lastPt[1] + 1, lastPt[2]), frame, 3);
            reg.register(new StructureRegistry.StructureEntry(
                    structId, StructureRegistry.StructureKind.MINE_SPUR_ROAD, bpId, "",
                    1, 1, minX, minY, minZ, 0,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.UNDER_CONSTRUCTION,
                    StructureRegistry.ConstructionMode.PROGRESSIVE_SITE,
                    0, Math.max(1, edits.size()), false, day, List.copyOf(centerline), roadWidth
            ));
        } else {
            ChunkSectionBatchWriter.applyBatch(ow, edits, 0, edits.size(), Long.MAX_VALUE, bCfg);
            reg.register(new StructureRegistry.StructureEntry(
                    structId, StructureRegistry.StructureKind.MINE_SPUR_ROAD, bpId, "",
                    1, 1, minX, minY, minZ, 0,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    minX, minZ, maxX, maxZ,
                    StructureRegistry.BuildState.COMPLETED,
                    StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    edits.size(), Math.max(1, edits.size()), true, day, List.copyOf(centerline), roadWidth
            ));
            SupplyConvoyManager.bumpRoadGraphRevision();
        }

        store.putSite(new FieldConstructionStore.FieldSiteRecord(
                structId,
                StructureRegistry.StructureKind.MINE_SPUR_ROAD.name(),
                bpId,
                "",
                sp != null ? sp.getUUID().toString() : "",
                day,
                useProgressive ? 0L : ow.getGameTime(),
                charge ? creditsCost : 0L,
                charge ? alloyCost : 0,
                0L,
                "",
                (charge && creditPlan != null) ? creditPlan.fromTreasury() : 0L,
                0,
                "", "", 0, 0, 0, false,
                plannedSaved,
                origTerrain,
                List.copyOf(centerline),
                roadWidth
        ));
        data.setDirty();
        ow.playSound(null, b, SoundEvents.STONE_PLACE, SoundSource.BLOCKS, 0.9f, 1.0f);

        return new CoreCampaignManager.ActionResult(true, String.format(
                "%s %s (%d m，扣款 %d 信用幣%s)%s",
                label, structId, linePts.size(),
                charge ? creditsCost : 0L,
                (charge && alloyCost > 0) ? (" + " + alloyCost + " 精煉合金") : "",
                useProgressive ? " — 已展開工地框架，請按住 Shift+右鍵 敲擊鋪設完工（完工後延伸 180m 走廊）！" : " 已鋪設，180m 戰線走廊已同步延伸！"
        ));
    }

    private static boolean isGroundSupportBlock(ServerLevel ow, BlockPos pos, BlockState st) {
        if (st == null || st.isAir() || st.liquid() || st.canBeReplaced()) return false;
        if (st.is(BlockTags.LEAVES) || st.is(BlockTags.LOGS) || st.is(BlockTags.SAPLINGS) || st.is(BlockTags.FLOWERS)) {
            return false;
        }
        String blockId = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
        if (SapperProtectionRules.isAxeClearableBlock(blockId)) {
            return false;
        }
        return !st.getCollisionShape(ow, pos).isEmpty();
    }

    private static int findLiveSolidGroundY(ServerLevel ow, int x, int z, int hintY, int minCutY) {
        return findLiveSolidGroundY(ow, x, z, hintY, minCutY, 3);
    }

    private static int findLiveSolidGroundY(ServerLevel ow, int x, int z, int hintY, int minCutY, int scanUp) {
        ow.getChunk(x >> 4, z >> 4);
        int top = Math.min(ow.getMaxBuildHeight() - 2, hintY + Math.max(0, scanUp));
        int bot = Math.max(minCutY, hintY - 6);
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = top; y >= bot; y--) {
            BlockState st = ow.getBlockState(mpos.set(x, y, z));
            if (isGroundSupportBlock(ow, mpos, st)) {
                return y;
            }
        }
        return minCutY - 1;
    }

    private static int findLiveRoadTopY(ServerLevel ow, int x, int z, int hintY, int minCutY, boolean insideBase) {
        ow.getChunk(x >> 4, z >> 4);
        int top = Math.min(ow.getMaxBuildHeight() - 2, hintY + 3);
        int bot = Math.max(minCutY, hintY - 6);
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = top; y >= bot; y--) {
            BlockState st = ow.getBlockState(mpos.set(x, y, z));
            if (st.liquid() || isGroundSupportBlock(ow, mpos, st)) {
                return y;
            }
        }
        int wgTop = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x, z) - 1;
        return Math.max(minCutY, wgTop);
    }

    public static boolean advanceSalvageHold(ServerLevel ow, ServerPlayer sp, String structureId, int nowTick) {
        ConstructionConfig cfg = StarfallConfig.get().construction();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.StructureEntry target = data.getStructureRegistry().get(structureId);
        if (target == null || !isWithinStructureHoldDistance(sp, target, cfg.hammer().vehicleFlipMaxDist() + 4.0)) {
            HOLD_CHANNELS.remove(sp.getUUID());
            sp.displayClientMessage(Component.literal("§c[長按回收] §f距離目標過遠或目標已失效。"), true);
            return false;
        }
        int reqTicks = cfg.hammer().salvageHoldTicks();
        HoldChannel ch = HOLD_CHANNELS.get(sp.getUUID());
        if (ch == null || !ch.isSalvage || !structureId.equals(ch.targetId)) {
            ch = new HoldChannel(sp.getUUID(), true, structureId, nowTick);
            HOLD_CHANNELS.put(sp.getUUID(), ch);
        } else if (nowTick <= ch.lastTouchTick) {
            return false;
        }
        int delta = (ch.progressTicks == 0) ? 4 : Math.max(1, Math.min(5, nowTick - ch.lastTouchTick));
        ch.progressTicks += delta;
        ch.lastTouchTick = nowTick;

        int pct = Math.min(100, (int) Math.round((ch.progressTicks * 100.0) / reqTicks));
        sp.displayClientMessage(Component.literal("§e[長按無損回收] §f進度 " + pct + "% (" + structureId + ")"), true);
        if (ch.progressTicks >= reqTicks) {
            HOLD_CHANNELS.remove(sp.getUUID());
            CoreCampaignManager.ActionResult res = HeavyCrateDeploymentService.salvageFieldSite(ow, sp, structureId);
            sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            return true;
        }
        return false;
    }

    public static boolean advanceVehicleFlipHold(ServerLevel ow, ServerPlayer sp, Entity veh, int nowTick) {
        return advanceVehicleFlipHoldByDelta(ow, sp, veh, nowTick, -1);
    }

    public static boolean advanceVehicleFlipHoldByDelta(
            ServerLevel ow, ServerPlayer sp, Entity veh, int nowTick, int explicitDeltaTicks
    ) {
        ConstructionConfig cfg = StarfallConfig.get().construction();
        int reqTicks = cfg.hammer().vehicleFlipHoldTicks();
        String vehId = veh.getUUID().toString();
        HoldChannel ch = HOLD_CHANNELS.get(sp.getUUID());
        if (ch == null || ch.isSalvage || !vehId.equals(ch.targetId)) {
            ch = new HoldChannel(sp.getUUID(), false, vehId, nowTick);
            HOLD_CHANNELS.put(sp.getUUID(), ch);
        } else if (explicitDeltaTicks <= 0 && nowTick <= ch.lastTouchTick) {
            return false;
        }
        int delta = explicitDeltaTicks > 0 ? explicitDeltaTicks : (ch.progressTicks == 0 ? 4 : Math.max(1, Math.min(5, nowTick - ch.lastTouchTick)));
        ch.progressTicks += delta;
        ch.lastTouchTick = nowTick;

        int pct = Math.min(100, (int) Math.round((ch.progressTicks * 100.0) / reqTicks));
        sp.displayClientMessage(Component.literal("§b[液壓載具翻正] §f進度 " + pct + "%（保持準星與距離）"), true);
        ow.sendParticles(ParticleTypes.SMOKE, veh.getX(), veh.getY() + 0.5, veh.getZ(), 4, 0.4, 0.2, 0.4, 0.02);
        if ((ch.progressTicks % 10) < 4) {
            ow.playSound(null, veh.blockPosition(), SoundEvents.PISTON_EXTEND, SoundSource.PLAYERS, 0.5f, 1.0f);
        }

        if (ch.progressTicks >= reqTicks) {
            HOLD_CHANNELS.remove(sp.getUUID());
            performVehicleUprightFlip(ow, veh);
            sp.displayClientMessage(Component.literal("§a[液壓翻正完成] §f載具已安全翻正脫困！"), true);
            return true;
        }
        return false;
    }

    public static void performVehicleUprightFlip(ServerLevel ow, Entity veh) {
        if (veh == null) return;
        invokeSetterFloat(veh, "setRoll", 0.0f);
        invokeSetterFloat(veh, "setPrevRoll", 0.0f);
        invokeSetterFloat(veh, "setRollAngle", 0.0f);
        invokeSetterFloat(veh, "setRollVelocity", 0.0f);
        invokeSetterFloat(veh, "setZRot", 0.0f);
        veh.setXRot(0.0f);
        veh.fallDistance = 0.0f;

        // Find safe non-colliding Y up to +4 blocks so vehicle never stays embedded in ground
        double targetY = veh.getY();
        for (int dy = 0; dy <= 4; dy++) {
            AABB testBox = veh.getBoundingBox().move(0.0, dy + 0.25, 0.0);
            if (ow.noCollision(veh, testBox)) {
                targetY = veh.getY() + dy + 0.25;
                break;
            }
        }
        veh.setPos(veh.getX(), targetY, veh.getZ());
        veh.setDeltaMovement(new Vec3(0.0, 0.12, 0.0));
        veh.hurtMarked = true;
        ow.playSound(null, veh.blockPosition(), SoundEvents.ANVIL_USE, SoundSource.PLAYERS, 0.9f, 1.1f);
        ow.sendParticles(ParticleTypes.CLOUD, veh.getX(), veh.getY() + 0.8, veh.getZ(), 14, 0.8, 0.4, 0.8, 0.04);
    }

    public static CoreCampaignManager.ActionResult repairVehicleOrEmplacement(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            Entity target,
            ConstructionConfig cfg
    ) {
        float curHp = invokeGetterFloat(target, "getHealth", -1.0f);
        float maxHp = invokeGetterFloat(target, "getMaxHealth", -1.0f);
        if (maxHp <= 0.0f || curHp < 0.0f) {
            return new CoreCampaignManager.ActionResult(false, "目標載具無需維修。");
        }
        if (curHp >= maxHp - 0.05f) {
            return new CoreCampaignManager.ActionResult(false, "目標狀態滿血完好（蹲下右鍵陣地可補彈 / 載具可啟動翻正）。");
        }

        boolean heavyDamage = (curHp / maxHp) < 0.40f;
        int creditsCost = cfg.hammer().vehicleRepairCredits();
        int alloyCost = heavyDamage ? cfg.hammer().vehicleHeavyRepairAlloy() : 0;

        if (sp != null && !sp.isCreative()) {
            var split = ConstructionLedgerLogic.planCreditSplit(
                    data.getLedger().getCredits(sp.getUUID()),
                    data.getLedger().getTeamTreasuryCredits(),
                    creditsCost
            );
            if (!split.affordable()) {
                return new CoreCampaignManager.ActionResult(false, "維修載具需要 " + creditsCost + " 信用幣。");
            }
            // If player lacks alloy on heavy damage, still allow basic credit repair at reduced heal amount
            boolean payAlloy = alloyCost > 0 && BuildingEngineManager.countPlayerAlloy(sp) >= alloyCost;
            if (!ConstructionLedgerLogic.executeCreditSplit(data.getLedger(), sp.getUUID(), creditsCost)) {
                return new CoreCampaignManager.ActionResult(false, "信用幣扣款失敗。");
            }
            if (payAlloy) {
                BuildingEngineManager.consumePlayerAlloy(sp, alloyCost);
            } else {
                alloyCost = 0;
            }
            data.setDirty();
        }

        float healAmt = alloyCost > 0 ? Math.max(20.0f, maxHp * 0.45f) : Math.max(12.0f, maxHp * 0.25f);
        float nextHp = Math.min(maxHp, curHp + healAmt);
        invokeSetterFloat(target, "setHealth", nextHp);
        ow.playSound(null, target.blockPosition(), SoundEvents.ANVIL_USE, SoundSource.PLAYERS, 0.8f, 1.3f);
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已修復載具 %.1f/%.1f HP（消耗 %d 信用幣%s）。",
                nextHp, maxHp, (sp != null && sp.isCreative()) ? 0 : creditsCost,
                alloyCost > 0 ? (" + " + alloyCost + " 精煉合金") : ""
        ));
    }

    public static boolean isSupportedVehicleOrEmplacement(Entity ent) {
        if (ent == null || !ent.isAlive()) return false;
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(ent.getType());
        String ns = key.getNamespace();
        return "superbwarfare".equals(ns) || "fcp".equals(ns) || "automobility".equals(ns);
    }

    public static boolean isVehicleTiltedOrStuck(Entity ent) {
        float roll = Math.abs(invokeGetterFloat(ent, "getRoll", 0.0f));
        if (roll > 25.0f) return true;
        float rollAngle = Math.abs(invokeGetterFloat(ent, "getRollAngle", 0.0f));
        if (rollAngle > 25.0f) return true;
        float pitch = Math.abs(ent.getXRot());
        return pitch > 35.0f;
    }

    private static StructureRegistry.StructureEntry findNearestUnfinishedProgressive(
            StructureRegistry reg, ServerPlayer sp, double maxDist
    ) {
        if (reg == null || sp == null) return null;
        StructureRegistry.StructureEntry best = null;
        double bestDistSq = maxDist * maxDist;
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                    || e.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
                continue;
            }
            double cx = Math.max(e.minX(), Math.min(sp.getX(), e.maxX() + 1.0));
            double cy = Math.max(e.minY(), Math.min(sp.getY(), e.maxY() + 1.0));
            double cz = Math.max(e.minZ(), Math.min(sp.getZ(), e.maxZ() + 1.0));
            double dSq = (sp.getX() - cx) * (sp.getX() - cx)
                    + (sp.getY() - cy) * (sp.getY() - cy)
                    + (sp.getZ() - cz) * (sp.getZ() - cz);
            if (dSq <= bestDistSq) {
                bestDistSq = dSq;
                best = e;
            }
        }
        return best;
    }

    private static StructureRegistry.StructureEntry findProgressiveAt(
            StructureRegistry reg, FieldConstructionStore store, BlockPos pos
    ) {
        BlockPos above = pos.above();
        for (BlockPos probe : new BlockPos[]{pos, above}) {
            for (StructureRegistry.StructureEntry e : reg.findContaining(probe.getX(), probe.getY(), probe.getZ())) {
                if (e.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                        || e.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
                    continue;
                }
                FieldConstructionStore.FieldSiteRecord site = store != null ? store.getSite(e.id()) : null;
                if (store == null || FieldConstructionStore.doesSiteFootprintContain(e, site, probe.getX(), probe.getY(), probe.getZ())) {
                    return e;
                }
            }
        }
        // Fallback: allow striking near/within the 1-block boundary or between starter markers of any active field PROGRESSIVE_SITE
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                    || e.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
                continue;
            }
            if (pos.getX() < e.minX() - 1 || pos.getX() > e.maxX() + 1
                    || pos.getY() < e.minY() - 1 || pos.getY() > e.maxY() + 1
                    || pos.getZ() < e.minZ() - 1 || pos.getZ() > e.maxZ() + 1) {
                continue;
            }
            FieldConstructionStore.FieldSiteRecord site = store != null ? store.getSite(e.id()) : null;
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
                int halfW = Math.max(1, e.roadWidth() / 2) + 1;
                for (int[] pt : e.roadCenterline()) {
                    if (Math.abs(pos.getX() - pt[0]) <= halfW && Math.abs(pos.getZ() - pt[2]) <= halfW
                            && pos.getY() >= Math.min(e.minY(), pt[1]) - 1 && pos.getY() <= pt[1] + 3) {
                        return e;
                    }
                }
                continue;
            }
            if (site != null && e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                    && e.blueprintId() != null && e.blueprintId().startsWith("wall/") && !site.plannedBlocks().isEmpty()) {
                for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                    if (Math.abs(sb.x() - pos.getX()) <= 1 && Math.abs(sb.y() - pos.getY()) <= 1 && Math.abs(sb.z() - pos.getZ()) <= 1) {
                        return e;
                    }
                }
                continue;
            }
            return e;
        }
        return null;
    }

    private static StructureRegistry.StructureEntry findSalvageableAt(
            StructureRegistry reg, FieldConstructionStore store, BlockPos pos
    ) {
        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (store != null && !FieldConstructionStore.doesSiteFootprintContain(e, store.getSite(e.id()), pos.getX(), pos.getY(), pos.getZ())) {
                continue;
            }
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                    || e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT
                    || e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                return e;
            }
        }
        return null;
    }

    private static FieldConstructionStore.FieldSiteRecord findEmplacementSiteAt(
            StructureRegistry reg, FieldConstructionStore store, BlockPos pos
    ) {
        for (StructureRegistry.StructureEntry e : reg.findContaining(pos.getX(), pos.getY(), pos.getZ())) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT) {
                FieldConstructionStore.FieldSiteRecord rec = store.getSite(e.id());
                if (rec != null) return rec;
            }
        }
        return null;
    }

    private static boolean isWithinStructureHoldDistance(ServerPlayer sp, StructureRegistry.StructureEntry e, double maxDist) {
        if (sp == null || e == null) return false;
        double cx = Math.max(e.minX(), Math.min(sp.getX(), e.maxX() + 1.0));
        double cy = Math.max(e.minY(), Math.min(sp.getY(), e.maxY() + 1.0));
        double cz = Math.max(e.minZ(), Math.min(sp.getZ(), e.maxZ() + 1.0));
        double dx = sp.getX() - cx;
        double dy = sp.getY() - cy;
        double dz = sp.getZ() - cz;
        return (dx * dx + dy * dy + dz * dz) <= (maxDist * maxDist);
    }

    private static int countCoopHammerers(ServerLevel ow, ServerPlayer striker, StructureRegistry.StructureEntry prog, int nowTick) {
        int extras = 0;
        double cx = (prog.minX() + prog.maxX()) * 0.5;
        double cz = (prog.minZ() + prog.maxZ()) * 0.5;
        for (ServerPlayer other : ow.getServer().getPlayerList().getPlayers()) {
            if (striker != null && other.getUUID().equals(striker.getUUID())) continue;
            if (!other.isAlive() || other.isSpectator()) continue;
            if (!other.getMainHandItem().is(StarfallRegistry.REPAIR_HAMMER.get())) continue;
            Integer last = RECENT_HAMMER_STRIKES.get(other.getUUID());
            if (last == null || (nowTick - last) > 40) continue;
            if (Math.hypot(other.getX() - cx, other.getZ() - cz) <= 18.0) {
                extras++;
            }
        }
        return extras;
    }

    private static Entity findVehicleByUuid(ServerLevel ow, String uuidStr) {
        if (uuidStr == null || uuidStr.isBlank()) return null;
        try {
            return ow.getEntity(UUID.fromString(uuidStr));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static List<int[]> bresenhamXZ(int x0, int z0, int x1, int z1) {
        List<int[]> pts = new ArrayList<>();
        int dx = Math.abs(x1 - x0);
        int dz = Math.abs(z1 - z0);
        int sx = x0 < x1 ? 1 : -1;
        int sz = z0 < z1 ? 1 : -1;
        int err = dx - dz;
        int x = x0;
        int z = z0;
        while (true) {
            pts.add(new int[]{x, z});
            if (x == x1 && z == z1) break;
            int e2 = 2 * err;
            if (e2 > -dz) {
                err -= dz;
                x += sx;
            }
            if (e2 < dx) {
                err += dx;
                z += sz;
            }
        }
        return pts;
    }

    private static float invokeGetterFloat(Entity ent, String methodName, float fallback) {
        try {
            Method m = ent.getClass().getMethod(methodName);
            Object v = m.invoke(ent);
            if (v instanceof Number n) return n.floatValue();
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static void invokeSetterFloat(Entity ent, String methodName, float value) {
        try {
            Method m = ent.getClass().getMethod(methodName, float.class);
            m.invoke(ent, value);
        } catch (Throwable ignored) {
        }
    }
}
