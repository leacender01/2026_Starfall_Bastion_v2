package com.starfall.bastion.construction;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.network.C2SShovelActionPayload;
import com.starfall.bastion.network.S2CShovelStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Runtime handlers for Sapper Shovel (multi-node polyline deep/stepped trench + crater-fill + progressive digging)
 * and Sapper Axe (flora/trees/barbed-wire clearing), enforcing y>=50 and zero junk drops.
 */
public final class SapperToolService {
    private static final int SHOVEL_DIG_BUDGET_PER_STRIKE = 12;
    private static final int MAX_SHOVEL_NODES = 12;
    private static final double MAX_SHOVEL_PATH_METERS = 64.0;
    private static final Map<UUID, Integer> LAST_SHOVEL_BLOCK_TICK = new HashMap<>();

    private SapperToolService() {}

    public static void syncShovelStateToPlayer(CampaignSavedData data, ServerPlayer sp) {
        if (sp == null || sp.connection == null || data == null) return;
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.ShovelPlayerState sst = store.getOrCreateShovelState(sp.getUUID());
        FieldConstructionStore.ActiveTrenchJob job = store.findNearestActiveTrenchForOwner(sp.getUUID(), sp.getX(), sp.getY(), sp.getZ());
        List<int[]> rem = List.of();
        if (job != null && !job.remainingBlocks.isEmpty()) {
            rem = job.remainingBlocks.size() > 256
                    ? List.copyOf(job.remainingBlocks.subList(0, 256))
                    : List.copyOf(job.remainingBlocks);
        }
        PacketDistributor.sendToPlayer(sp, new S2CShovelStatePayload(
                sst.mode, sst.width, sst.depth, List.copyOf(sst.nodes), rem
        ));
    }

    public static void handleShovelAction(ServerPlayer sp, C2SShovelActionPayload payload) {
        if (sp == null || payload == null || !(sp.level() instanceof ServerLevel sl)) return;
        ServerLevel ow = sl.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (com.starfall.bastion.logistics.PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間無法使用戰術工兵鏟，請先放下或裝車！"), true);
            return;
        }
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.ShovelPlayerState sst = store.getOrCreateShovelState(sp.getUUID());

        switch (payload.action()) {
            case 0 -> { // width 1..3
                int step = payload.delta() >= 0 ? 1 : -1;
                sst.width = Math.max(1, Math.min(3, sst.width + step));
                sp.displayClientMessage(Component.literal("§e[戰術鏟寬度] §f已調整為 §b" + sst.width + " 格寬§f。"), true);
            }
            case 1 -> { // depth 1..3
                int step = payload.delta() >= 0 ? 1 : -1;
                sst.depth = Math.max(1, Math.min(3, sst.depth + step));
                sp.displayClientMessage(Component.literal("§e[戰術鏟深度] §f已調整為 §b" + sst.depth + " 格深§f。"), true);
            }
            case 2 -> { // cycle mode: 0=DEEP, 1=STEPPED, 2=CRATER_FILL
                int dir = payload.delta() >= 0 ? 1 : 2;
                sst.mode = (sst.mode + dir) % 3;
                if (sst.mode == 2) {
                    sst.clearNodes();
                }
                String mName = switch (sst.mode) {
                    case 1 -> "階梯進出戰壕";
                    case 2 -> "3×3 彈坑填平";
                    default -> "垂直深坑戰壕";
                };
                sp.displayClientMessage(Component.literal("§b[戰術鏟模式] §f" + mName), true);
            }
            case 3 -> { // undo last node
                if (!sst.nodes.isEmpty()) {
                    sst.nodes.remove(sst.nodes.size() - 1);
                    sp.displayClientMessage(Component.literal("§e[戰術鏟] §f已退回上一個節點（剩餘 " + sst.nodes.size() + " 點）。"), true);
                }
            }
            case 4 -> { // clear all nodes
                sst.clearNodes();
                sp.displayClientMessage(Component.literal("§7[戰術鏟] §f已清除所有規劃節點。"), true);
            }
            case 5 -> { // confirm polyline trench
                if (!sst.nodes.isEmpty()) {
                    CoreCampaignManager.ActionResult res = confirmPolylineTrench(ow, data, sp, sst);
                    sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
                }
            }
            default -> {}
        }
        data.setDirty();
        syncShovelStateToPlayer(data, sp);
        RepairHammerService.syncHammerStateToPlayer(ow, data, sp);
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.isCanceled()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;

        ItemStack held = sp.getMainHandItem();
        if (held.isEmpty()) return;
        boolean isShovel = held.is(StarfallRegistry.SAPPER_SHOVEL.get());
        boolean isAxe = held.is(StarfallRegistry.SAPPER_AXE.get());
        if (!isShovel && !isAxe) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§c[戰備待機] §f選址待機期間禁止工兵整地施工。"), true);
            return;
        }

        BlockPos pos = event.getPos();
        if (isAxe) {
            CoreCampaignManager.ActionResult res = useAxeClear(sl, sp, pos);
            event.setCanceled(true);
            event.setCancellationResult(res.ok() ? InteractionResult.SUCCESS : InteractionResult.FAIL);
            if (res.message() != null && !res.message().isBlank()) {
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            }
            return;
        }

        // If player right-clicked stacked tall grass / snow / flowers while aiming at ground with Sapper Shovel, step down to the soil block below
        int minCutY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        for (int step = 0; step < 2; step++) {
            BlockState hitSt = sl.getBlockState(pos);
            if (!hitSt.is(StarfallRegistry.FORT_FRAME.get())
                    && hitSt.canBeReplaced() && !hitSt.liquid() && !hitSt.isAir() && pos.getY() > minCutY) {
                pos = pos.below();
            } else {
                break;
            }
        }

        // Sapper Shovel unified controls:
        // - Shift + RightClick -> STRICTLY excavate active trench jobs
        // - Plain RightClick   -> Crater Fill (mode 2) or append polyline nodes (double-click last node to confirm)
        LAST_SHOVEL_BLOCK_TICK.put(sp.getUUID(), sl.getServer().getTickCount());
        FieldConstructionStore store = data.getFieldConstructionStore();
        FieldConstructionStore.ShovelPlayerState sst = store.getOrCreateShovelState(sp.getUUID());
        event.setCanceled(true);

        CoreCampaignManager.ActionResult res;
        if (sp.isShiftKeyDown()) {
            FieldConstructionStore.ActiveTrenchJob nearJob = findTrenchForPlayerAimOrProximity(sl, store, sp, pos);
            if (nearJob != null) {
                res = excavateActiveTrenchBatch(sl, data, sp, nearJob, SHOVEL_DIG_BUDGET_PER_STRIKE);
            } else {
                res = new CoreCampaignManager.ActionResult(false, "附近無未完工戰壕工地（放開 Shift 右鍵可規劃節點或填平彈坑）。");
            }
        } else if (sst.mode == 2) {
            res = useShovelCraterFill(sl, sp, pos);
        } else if (!sst.nodes.isEmpty() && isSameNode(sst.nodes.get(sst.nodes.size() - 1), pos)) {
            res = confirmPolylineTrench(sl, data, sp, sst);
        } else {
            res = appendShovelNode(sl, data, sp, sst, pos);
        }
        event.setCancellationResult(res.ok() ? InteractionResult.SUCCESS : InteractionResult.FAIL);
        if (res.message() != null && !res.message().isBlank()) {
            sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
        }
        syncShovelStateToPlayer(data, sp);
        RepairHammerService.syncHammerStateToPlayer(sl, data, sp);
    }

    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (event.isCanceled()) return;
        if (event.getHand() != InteractionHand.MAIN_HAND) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!sp.getMainHandItem().is(StarfallRegistry.SAPPER_SHOVEL.get())) return;

        int nowTick = sl.getServer().getTickCount();
        Integer lastBlk = LAST_SHOVEL_BLOCK_TICK.get(sp.getUUID());
        if (lastBlk != null && lastBlk == nowTick) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) return;

        FieldConstructionStore store = data.getFieldConstructionStore();
        if (sp.isShiftKeyDown()) {
            FieldConstructionStore.ActiveTrenchJob job = findTrenchForPlayerAimOrProximity(sl, store, sp, null);
            event.setCanceled(true);
            if (job != null) {
                event.setCancellationResult(InteractionResult.SUCCESS);
                CoreCampaignManager.ActionResult res = excavateActiveTrenchBatch(sl, data, sp, job, SHOVEL_DIG_BUDGET_PER_STRIKE);
                sp.displayClientMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
            } else {
                event.setCancellationResult(InteractionResult.FAIL);
                sp.displayClientMessage(Component.literal("§7[戰術鏟] §f附近無未完工戰壕工地（放開 Shift 右鍵可規劃節點）。"), true);
            }
            syncShovelStateToPlayer(data, sp);
        }
    }

    private static boolean isSameNode(int[] node, BlockPos pos) {
        return node != null && node.length >= 3 && node[0] == pos.getX() && node[1] == pos.getY() && node[2] == pos.getZ();
    }

    private static FieldConstructionStore.ActiveTrenchJob findTrenchForPlayerAimOrProximity(
            ServerLevel sl, FieldConstructionStore store, ServerPlayer sp, BlockPos clickedPos
    ) {
        if (clickedPos != null) {
            FieldConstructionStore.ActiveTrenchJob byMarker = store.findActiveTrenchByMarker(
                    clickedPos.getX(), clickedPos.getY(), clickedPos.getZ()
            );
            if (byMarker != null) return byMarker;
            FieldConstructionStore.ActiveTrenchJob nearBlk = store.findActiveTrenchNear(
                    clickedPos.getX(), clickedPos.getY(), clickedPos.getZ(), 2
            );
            if (nearBlk != null) return nearBlk;
        }
        Vec3 eye = sp.getEyePosition();
        Vec3 look = sp.getLookAngle();
        for (double t = 1.0; t <= 6.0; t += 0.5) {
            BlockPos p = BlockPos.containing(eye.add(look.scale(t)));
            FieldConstructionStore.ActiveTrenchJob mJob = store.findActiveTrenchByMarker(p.getX(), p.getY(), p.getZ());
            if (mJob != null && isPlayerNearTrenchJob(sp, mJob, 16.0)) return mJob;
            FieldConstructionStore.ActiveTrenchJob rayJob = store.findActiveTrenchNear(p.getX(), p.getY(), p.getZ(), 2);
            if (rayJob != null && isPlayerNearTrenchJob(sp, rayJob, 16.0)) return rayJob;
        }
        FieldConstructionStore.ActiveTrenchJob ownerJob = store.findNearestActiveTrenchForOwner(sp.getUUID(), sp.getX(), sp.getY(), sp.getZ());
        return isPlayerNearTrenchJob(sp, ownerJob, 16.0) ? ownerJob : null;
    }

    private static CoreCampaignManager.ActionResult appendShovelNode(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            FieldConstructionStore.ShovelPlayerState sst,
            BlockPos pos
    ) {
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        if (sp != null && !sp.isCreative()) {
            var eval = FrontlineCorridorLogic.evaluate(
                    data.getStructureRegistry(), data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cCfg
            );
            if (eval.hasAnchors() && !eval.insideCorridor()) {
                return new CoreCampaignManager.ActionResult(false, "超出 180m 戰線走廊，禁止設定戰壕節點！");
            }
        }
        int minCutY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        if (pos.getY() < minCutY) {
            return new CoreCampaignManager.ActionResult(false, "薄地殼紅線 (Y < " + minCutY + ")，禁止向下設定節點！");
        }
        if (!sst.nodes.isEmpty()) {
            int[] last = sst.nodes.get(sst.nodes.size() - 1);
            if (last[0] == pos.getX() && last[1] == pos.getY() && last[2] == pos.getZ()) {
                return new CoreCampaignManager.ActionResult(true, String.format(
                        "節點 P%d 維持 (%d,%d,%d) — 若要直接開挖請 Shift+右鍵或按 Enter！",
                        sst.nodes.size(), pos.getX(), pos.getY(), pos.getZ()
                ));
            }
        }
        if (sst.nodes.size() >= MAX_SHOVEL_NODES) {
            return new CoreCampaignManager.ActionResult(false, "單條戰壕最多 " + MAX_SHOVEL_NODES + " 個節點，請雙擊末點或按 Enter 確認開挖！");
        }
        List<int[]> cand = new ArrayList<>(sst.nodes);
        cand.add(new int[]{pos.getX(), pos.getY(), pos.getZ()});
        double len = TrenchGeometryLogic.totalPolylineLength(cand);
        if (len > MAX_SHOVEL_PATH_METERS) {
            return new CoreCampaignManager.ActionResult(false, String.format(
                    "戰壕總長 %.1fm 超出單段上限 %.0fm！", len, MAX_SHOVEL_PATH_METERS
            ));
        }
        sst.nodes.add(new int[]{pos.getX(), pos.getY(), pos.getZ()});
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已設定節點 P%d (%d,%d,%d) | %d×%d | 總長 %.0fm（雙擊末點或按 Enter 開工，左鍵退回）",
                sst.nodes.size(), pos.getX(), pos.getY(), pos.getZ(), sst.width, sst.depth, len
        ));
    }

    public static CoreCampaignManager.ActionResult confirmPolylineTrench(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            FieldConstructionStore.ShovelPlayerState sst
    ) {
        if (sst.nodes.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "尚未選取戰壕節點。");
        }
        int minCutY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        boolean stepped = sst.mode == 1;
        List<TrenchGeometryLogic.TrenchVoxel> voxels = TrenchGeometryLogic.computePolylineTrench(
                sst.nodes, sst.width, sst.depth, stepped, minCutY, sp != null ? sp.getYRot() : 0.0f
        );
        sst.clearNodes();
        if (voxels.isEmpty()) {
            data.setDirty();
            return new CoreCampaignManager.ActionResult(false, "無有效開挖範圍。");
        }
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int maxDepth = cCfg.sapperTools().trenchMaxDepthBelowSurface();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        List<int[]> validCells = new ArrayList<>(voxels.size());
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        for (TrenchGeometryLogic.TrenchVoxel v : voxels) {
            var colEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), v.x() + 0.5, v.z() + 0.5, cCfg);
            if (sp != null && !sp.isCreative() && colEval.hasAnchors() && !colEval.insideCorridor()) {
                continue;
            }
            int surfY = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, v.x(), v.z());
            ow.getChunk(v.x() >> 4, v.z() >> 4);
            BlockState curSt = ow.getBlockState(mpos.set(v.x(), v.y(), v.z()));
            if (curSt.isAir()) continue;
            String bid = BuiltInRegistries.BLOCK.getKey(curSt.getBlock()).toString();
            if (!SapperProtectionRules.canSapperDigAt(v.y(), surfY, colEval.insideFriendlyBaseBounds(), minCutY, maxDepth, bid, reg, v.x(), v.z())
                    || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, v.x(), v.y(), v.z())
                    || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, store, v.x(), v.y(), v.z(), true)
                    || !SapperProtectionRules.isShovelExcavatableBlock(bid)) {
                continue;
            }
            validCells.add(new int[]{v.x(), v.y(), v.z()});
            minX = Math.min(minX, v.x()); maxX = Math.max(maxX, v.x());
            minY = Math.min(minY, v.y()); maxY = Math.max(maxY, v.y());
            minZ = Math.min(minZ, v.z()); maxZ = Math.max(maxZ, v.z());
        }

        if (validCells.isEmpty()) {
            data.setDirty();
            return new CoreCampaignManager.ActionResult(false, "規劃路徑均為岩石、紅線深度或受保護設施，無可開挖土層。");
        }

        // Place visible FORT_FRAME construction markers above trench start/mid/end columns
        Map<Long, int[]> colTopMap = new java.util.LinkedHashMap<>();
        for (int[] c : validCells) {
            long colKey = BlockPos.asLong(c[0], 0, c[2]);
            int[] existing = colTopMap.get(colKey);
            if (existing == null || c[1] > existing[1]) {
                colTopMap.put(colKey, new int[]{c[0], c[1], c[2]});
            }
        }
        List<int[]> cols = new ArrayList<>(colTopMap.values());
        List<int[]> markerCols = new ArrayList<>();
        if (!cols.isEmpty()) {
            markerCols.add(cols.get(0));
            if (cols.size() >= 6) {
                markerCols.add(cols.get(cols.size() / 2));
            }
            if (cols.size() >= 2) {
                markerCols.add(cols.get(cols.size() - 1));
            }
        }
        List<int[]> markers = new ArrayList<>();
        BlockState frameState = StarfallRegistry.FORT_FRAME.get().defaultBlockState();
        for (int[] mc : markerCols) {
            int my = Math.max(minCutY, mc[1] + 1);
            if (my < ow.getMaxBuildHeight() - 1) {
                BlockState cur = ow.getBlockState(mpos.set(mc[0], my, mc[2]));
                if (cur.isAir() || (cur.canBeReplaced() && !cur.liquid())) {
                    ow.setBlock(mpos, frameState, 3);
                    markers.add(new int[]{mc[0], my, mc[2]});
                }
            }
        }

        String jobId = "trench_" + ow.getGameTime() + "_" + (sp != null ? sp.getId() : 0);
        FieldConstructionStore.ActiveTrenchJob job = new FieldConstructionStore.ActiveTrenchJob(
                jobId, sp != null ? sp.getUUID().toString() : "",
                minX, minY, minZ, maxX, maxY, maxZ, validCells.size(), validCells, markers
        );
        store.putActiveTrench(job);
        data.setDirty();
        ow.playSound(null, new BlockPos((minX + maxX) / 2, maxY, (minZ + maxZ) / 2),
                SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 0.8f, 1.15f);
        return new CoreCampaignManager.ActionResult(true, String.format(
                "戰壕工地已建立（%d 格，已插設施工框架）— 請按住 Shift+右鍵 持續挖掘！",
                validCells.size()
        ));
    }

    public static CoreCampaignManager.ActionResult excavateActiveTrenchBatch(
            ServerLevel ow,
            CampaignSavedData data,
            ServerPlayer sp,
            FieldConstructionStore.ActiveTrenchJob job,
            int budget
    ) {
        if (job == null || job.remainingBlocks.isEmpty()) {
            if (job != null) {
                clearTrenchMarkers(ow, job);
                data.getFieldConstructionStore().removeActiveTrench(job.id);
                data.setDirty();
            }
            return new CoreCampaignManager.ActionResult(true, "戰壕已全數開挖完成！");
        }
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int minCutY = Math.max(50, StarfallConfig.get().buildings().minCutY());
        int maxDepth = cCfg.sapperTools().trenchMaxDepthBelowSurface();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        int dug = 0;
        while (!job.remainingBlocks.isEmpty() && dug < Math.max(1, budget)) {
            int[] c = job.remainingBlocks.remove(0);
            int x = c[0], y = c[1], z = c[2];
            var colEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), x + 0.5, z + 0.5, cCfg);
            int surfY = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x, z);
            ow.getChunk(x >> 4, z >> 4);
            BlockState cur = ow.getBlockState(mpos.set(x, y, z));
            if (cur.isAir()) continue;
            String bid = BuiltInRegistries.BLOCK.getKey(cur.getBlock()).toString();
            if (!SapperProtectionRules.canSapperDigAt(y, surfY, colEval.insideFriendlyBaseBounds(), minCutY, maxDepth, bid, reg, x, z)
                    || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, x, y, z)
                    || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, store, x, y, z, true)
                    || !SapperProtectionRules.isShovelExcavatableBlock(bid)) {
                continue;
            }
            ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
            dug++;
        }

        if (dug > 0) {
            ow.playSound(null, new BlockPos((job.minX + job.maxX) / 2, job.maxY, (job.minZ + job.maxZ) / 2),
                    SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 0.85f, 1.0f);
        }
        int rem = job.remainingBlocks.size();
        if (rem == 0) {
            clearTrenchMarkers(ow, job);
            store.removeActiveTrench(job.id);
        }
        data.setDirty();
        int done = Math.max(0, job.totalCount - rem);
        int pct = job.totalCount <= 0 ? 100 : (int) Math.round((done * 100.0) / job.totalCount);
        if (rem == 0) {
            return new CoreCampaignManager.ActionResult(true, String.format("戰壕開挖完工！（共開挖 %d 格，施工標記已清除）", job.totalCount));
        }
        return new CoreCampaignManager.ActionResult(true, String.format("戰壕挖掘 +%d 格 (%d%%，剩餘 %d 格 — 按住 Shift+右鍵 繼續挖)", dug, pct, rem));
    }

    private static void clearTrenchMarkers(ServerLevel ow, FieldConstructionStore.ActiveTrenchJob job) {
        if (ow == null || job == null || job.markerBlocks == null) return;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int[] mp : job.markerBlocks) {
            if (mp.length < 3) continue;
            BlockState st = ow.getBlockState(mpos.set(mp[0], mp[1], mp[2]));
            if (st.is(StarfallRegistry.FORT_FRAME.get())) {
                ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
            }
        }
    }

    public static void onSapperLeftClickBreakCheck(BlockEvent.BreakEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        Player player = event.getPlayer();
        if (player == null || player.isCreative()) return;

        ItemStack held = player.getMainHandItem();
        boolean isShovel = held.is(StarfallRegistry.SAPPER_SHOVEL.get());
        boolean isAxe = held.is(StarfallRegistry.SAPPER_AXE.get());
        if (!isShovel && !isAxe) return;

        BlockPos pos = event.getPos();
        CampaignSavedData data = CampaignSavedData.get(sl);
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int minCutY = StarfallConfig.get().buildings().minCutY();
        var eval = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cCfg);
        int surfY = CorridorEnforcementHandler.sampleLocalSurfaceY(sl, pos.getX(), pos.getZ());
        String blockId = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock()).toString();

        if (isAxe) {
            if (!SapperProtectionRules.canBreakAtY(pos.getY(), minCutY)
                    || SapperProtectionRules.isProtectedBlockId(blockId)
                    || SapperProtectionRules.isInsideProtectedSystemFacility(data.getStructureRegistry(), pos.getX(), pos.getY(), pos.getZ())
                    || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(sl, data, pos.getX(), pos.getY(), pos.getZ())) {
                event.setCanceled(true);
                player.displayClientMessage(Component.literal("§c[工兵紅線] §f禁止於薄地殼紅線 (Y<" + Math.max(50, minCutY) + ") 或受保護設施使用工兵斧！"), true);
            }
            return;
        }

        if (!SapperProtectionRules.canSapperDigAt(
                pos.getY(), surfY, eval.insideFriendlyBaseBounds(),
                minCutY, cCfg.sapperTools().trenchMaxDepthBelowSurface(),
                blockId, data.getStructureRegistry(), pos.getX(), pos.getZ()
        ) || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(sl, data, pos.getX(), pos.getY(), pos.getZ())) {
            event.setCanceled(true);
            player.displayClientMessage(Component.literal("§c[工兵紅線] §f禁止破壞底層岩石、受保護設施或深逾地表下 3 格！"), true);
        }
    }

    public static CoreCampaignManager.ActionResult useShovelTrench(ServerLevel ow, ServerPlayer sp, BlockPos pos) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int minCutY = StarfallConfig.get().buildings().minCutY();
        int maxDepth = cCfg.sapperTools().trenchMaxDepthBelowSurface();

        var eval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cCfg);
        if (!sp.isCreative() && eval.hasAnchors() && !eval.insideCorridor()) {
            return new CoreCampaignManager.ActionResult(false, "超出 180m 戰線走廊，禁止使用工兵鏟整地挖壕。");
        }

        double yawRad = Math.toRadians(sp.getYRot());
        boolean alongX = Math.abs(Math.sin(yawRad)) > 0.707;
        int dug = 0;
        boolean hitDepthLimit = false;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int off = -1; off <= 1; off++) {
            int tx = pos.getX() + (alongX ? 0 : off);
            int tz = pos.getZ() + (alongX ? off : 0);
            int ty = pos.getY();
            var colEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), tx + 0.5, tz + 0.5, cCfg);
            int surfY = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, tx, tz);
            BlockState st = ow.getBlockState(mpos.set(tx, ty, tz));
            String bid = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();

            if (!SapperProtectionRules.canSapperDigAt(ty, surfY, colEval.insideFriendlyBaseBounds(), minCutY, maxDepth, bid, reg, tx, tz)
                    || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, tx, ty, tz)
                    || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, data.getFieldConstructionStore(), tx, ty, tz, true)) {
                if (!colEval.insideFriendlyBaseBounds() && ty < Math.max(minCutY, surfY - maxDepth)) {
                    hitDepthLimit = true;
                }
                continue;
            }
            if (!SapperProtectionRules.isShovelExcavatableBlock(bid)) {
                continue;
            }
            ow.setBlock(mpos, Blocks.AIR.defaultBlockState(), 3);
            dug++;
        }

        if (dug > 0) {
            ow.playSound(null, pos, SoundEvents.SHOVEL_FLATTEN, SoundSource.BLOCKS, 0.8f, 1.0f);
            return new CoreCampaignManager.ActionResult(true, "工兵戰術鍬已開挖 " + dug + " 格淺戰壕（無泥土垃圾）。");
        }
        if (hitDepthLimit) {
            return new CoreCampaignManager.ActionResult(false, "淺戰壕紅線：不可低於地表下 " + maxDepth + " 格或 Y < " + Math.max(50, minCutY) + "。");
        }
        return new CoreCampaignManager.ActionResult(false, "目標為堅硬岩石、受保護設施或非可開挖土層。");
    }

    public static CoreCampaignManager.ActionResult useShovelCraterFill(ServerLevel ow, ServerPlayer sp, BlockPos pos) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int minCutY = StarfallConfig.get().buildings().minCutY();

        var eval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cCfg);
        if (!sp.isCreative() && eval.hasAnchors() && !eval.insideCorridor()) {
            return new CoreCampaignManager.ActionResult(false, "超出 180m 戰線走廊，禁止填平彈坑。");
        }

        // Compute surrounding natural surface height from the 16 perimeter cells around the 3x3 target
        int[] ringHeights = new int[16];
        int ri = 0;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.abs(dx) <= 1 && Math.abs(dz) <= 1) continue;
                int rx = pos.getX() + dx;
                int rz = pos.getZ() + dz;
                int topY = findSolidGroundY(ow, rx, rz, minCutY, pos.getY() + 6, mpos);
                ringHeights[ri++] = topY;
            }
        }
        Arrays.sort(ringHeights);
        int refSurfaceY = Math.max(minCutY, ringHeights[ringHeights.length / 2]);

        // Collect all crater fill cells strictly <= min(refSurfaceY, naturalWorldgenGroundY) outside base bounds
        List<BlockPos> fillPositions = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int tx = pos.getX() + dx;
                int tz = pos.getZ() + dz;
                var colEval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), tx + 0.5, tz + 0.5, cCfg);
                int natGroundY = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, tx, tz) - 1;
                int maxColY = colEval.insideFriendlyBaseBounds() ? refSurfaceY : Math.min(refSurfaceY, natGroundY);
                int colTop = findSolidGroundY(ow, tx, tz, Math.max(49, minCutY - 1), maxColY, mpos);
                for (int y = Math.max(minCutY, colTop + 1); y <= maxColY; y++) {
                    if (!SapperProtectionRules.canCraterFillAt(y, maxColY, minCutY, reg, tx, tz)
                            || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, tx, y, tz)
                            || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, data.getFieldConstructionStore(), tx, y, tz, true)
                            || data.getFieldConstructionStore().getGhostAt(tx, y, tz) != null) continue;
                    BlockState cur = ow.getBlockState(mpos.set(tx, y, tz));
                    if (cur.isAir() || cur.liquid() || cur.canBeReplaced()) {
                        fillPositions.add(new BlockPos(tx, y, tz));
                    }
                }
            }
        }

        if (fillPositions.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "範圍內無低窪彈坑可填平（不可堆高超過周圍地表 Y=" + refSurfaceY + "）。");
        }

        int cost = cCfg.sapperTools().craterFillCreditsPerUse();
        if (!sp.isCreative() && cost > 0) {
            if (!ConstructionLedgerLogic.executeCreditSplit(data.getLedger(), sp.getUUID(), cost)) {
                return new CoreCampaignManager.ActionResult(false, "填平彈坑需要 " + cost + " 信用幣。");
            }
            data.setDirty();
        }

        for (BlockPos fp : fillPositions) {
            BlockState fillState = (fp.getY() == refSurfaceY) ? Blocks.GRASS_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState();
            ow.setBlock(fp, fillState, 3);
        }
        ow.playSound(null, pos, SoundEvents.GRAVEL_PLACE, SoundSource.BLOCKS, 0.85f, 1.0f);
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已消耗 %d 信用幣填平 %d 格彈坑至自然地表 Y=%d。",
                sp.isCreative() ? 0 : cost, fillPositions.size(), refSurfaceY
        ));
    }

    public static CoreCampaignManager.ActionResult useAxeClear(ServerLevel ow, ServerPlayer sp, BlockPos pos) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        ConstructionConfig cCfg = StarfallConfig.get().construction();
        int minCutY = StarfallConfig.get().buildings().minCutY();
        int limit = cCfg.sapperTools().axeMaxBlocksPerSwing();

        var eval = FrontlineCorridorLogic.evaluate(reg, data.getHqAnchor(), pos.getX() + 0.5, pos.getZ() + 0.5, cCfg);
        if (!sp.isCreative() && eval.hasAnchors() && !eval.insideCorridor()) {
            return new CoreCampaignManager.ActionResult(false, "超出 180m 戰線走廊，禁止使用工兵斧清障。");
        }

        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        for (int dy = -1; dy <= 2; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int nx = pos.getX() + dx;
                    int ny = pos.getY() + dy;
                    int nz = pos.getZ() + dz;
                    if (!SapperProtectionRules.canBreakAtY(ny, minCutY)) continue;
                    BlockState st = ow.getBlockState(mpos.set(nx, ny, nz));
                    String bid = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                    if (canAxeClearBlock(ow, reg, data, st, bid, nx, ny, nz)) {
                        BlockPos bp = new BlockPos(nx, ny, nz);
                        if (visited.add(bp.asLong())) queue.add(bp);
                    }
                }
            }
        }

        int cleared = 0;
        while (!queue.isEmpty() && cleared < limit) {
            BlockPos cur = queue.poll();
            if (!SapperProtectionRules.canBreakAtY(cur.getY(), minCutY)) continue;
            BlockState st = ow.getBlockState(cur);
            String bid = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
            if (!canAxeClearBlock(ow, reg, data, st, bid, cur.getX(), cur.getY(), cur.getZ())) {
                continue;
            }
            ow.setBlock(cur, Blocks.AIR.defaultBlockState(), 3);
            cleared++;

            // Propagate upward/laterally for connected upper tree logs & leaves within tight 4-block reach
            for (int dy = 0; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        int nx = cur.getX() + dx;
                        int ny = cur.getY() + dy;
                        int nz = cur.getZ() + dz;
                        if (Math.abs(nx - pos.getX()) > 3 || Math.abs(nz - pos.getZ()) > 3 || ny - pos.getY() > 10) continue;
                        if (!SapperProtectionRules.canBreakAtY(ny, minCutY)) continue;
                        BlockPos np = new BlockPos(nx, ny, nz);
                        if (visited.add(np.asLong())) {
                            BlockState nst = ow.getBlockState(np);
                            String nbid = BuiltInRegistries.BLOCK.getKey(nst.getBlock()).toString();
                            if (canAxeClearBlock(ow, reg, data, nst, nbid, nx, ny, nz)) {
                                queue.add(np);
                            }
                        }
                    }
                }
            }
        }

        if (cleared > 0) {
            ow.playSound(null, pos, SoundEvents.AXE_STRIP, SoundSource.BLOCKS, 0.85f, 1.1f);
            return new CoreCampaignManager.ActionResult(true, "工兵破障斧已清除 " + cleared + " 格植物／木構／鐵絲網。");
        }
        return new CoreCampaignManager.ActionResult(false, "範圍內無可清除之草木、原木或鐵絲網（受保護設施禁破）。");
    }

    private static boolean isPlayerNearTrenchJob(ServerPlayer sp, FieldConstructionStore.ActiveTrenchJob job, double maxDist) {
        if (sp == null || job == null || job.remainingBlocks.isEmpty()) return false;
        double cx = Math.max(job.minX, Math.min(sp.getX(), job.maxX + 1.0));
        double cy = Math.max(job.minY, Math.min(sp.getY(), job.maxY + 1.0));
        double cz = Math.max(job.minZ, Math.min(sp.getZ(), job.maxZ + 1.0));
        double dx = sp.getX() - cx;
        double dy = sp.getY() - cy;
        double dz = sp.getZ() - cz;
        return (dx * dx + dy * dy + dz * dz) <= (maxDist * maxDist);
    }

    private static boolean canAxeClearBlock(
            ServerLevel ow,
            StructureRegistry reg,
            CampaignSavedData data,
            BlockState st,
            String bid,
            int x,
            int y,
            int z
    ) {
        if (st == null || st.isAir() || st.liquid()
                || st.is(Blocks.LIGHT) || st.is(Blocks.STRUCTURE_VOID)
                || "minecraft:light".equals(bid) || "minecraft:structure_void".equals(bid)) {
            return false;
        }
        if (SapperProtectionRules.isProtectedBlockId(bid)) return false;
        boolean isBarbedWire = "superbwarfare:barbed_wire".equals(bid);
        boolean isFloraOrWood = SapperProtectionRules.isAxeClearableBlock(bid)
                || st.is(BlockTags.LOGS)
                || st.is(BlockTags.LEAVES)
                || st.is(BlockTags.FLOWERS)
                || st.is(BlockTags.SMALL_FLOWERS)
                || st.is(BlockTags.TALL_FLOWERS)
                || st.is(BlockTags.SAPLINGS)
                || st.is(BlockTags.REPLACEABLE_BY_TREES)
                || st.is(BlockTags.CROPS)
                || (st.canBeReplaced() && !"minecraft:grass_block".equals(bid));
        if (!isBarbedWire && !isFloraOrWood) return false;
        if (CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, x, y, z)) return false;
        if (isBarbedWire) {
            if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, x, y, z)) return false;
            FieldConstructionStore store = data.getFieldConstructionStore();
            for (StructureRegistry.StructureEntry e : reg.findContaining(x, y, z)) {
                if (e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                        || e.kind() == StructureRegistry.StructureKind.CITADEL_SHELL
                        || e.kind() == StructureRegistry.StructureKind.POI) {
                    return false;
                }
                if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                        && FieldConstructionStore.doesSiteFootprintContain(e, store.getSite(e.id()), x, y, z)) {
                    return false;
                }
            }
            return true;
        }
        // Natural flora/trees/weeds: allow clearing along roads & field fortifications (keep HQ/outpost interiors protected except grass)
        if (!st.canBeReplaced() && SapperProtectionRules.isInsideProtectedSystemFacility(reg, x, y, z)) {
            return false;
        }
        return true;
    }

    private static int findSolidGroundY(
            ServerLevel ow, int x, int z, int minY, int maxScanY, BlockPos.MutableBlockPos mpos
    ) {
        ow.getChunk(x >> 4, z >> 4);
        int top = Math.min(ow.getMaxBuildHeight() - 1, maxScanY);
        for (int y = top; y >= minY; y--) {
            BlockState st = ow.getBlockState(mpos.set(x, y, z));
            if (!st.isAir() && !st.liquid() && !st.canBeReplaced()) {
                return y;
            }
        }
        return minY;
    }
}
