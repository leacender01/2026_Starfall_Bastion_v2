package com.starfall.bastion.defense;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.level.PistonEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Runtime manager for Phase 4 MFFS shields:
 * - Strictly 4 HQ gate curtains (9x6 opening) + compact HQ core mini-dome ONLY.
 * - Zero HQ-wide aerial weather/artillery shield layer.
 * - Places/clears real mffs:force_field blocks sliced per tick for 20-TPS budget.
 * - Energizes S2 MFFS tower machines when built; protects system MFFS blocks from survival break.
 */
public final class MffsShieldService {
    private static final ResourceLocation FORCE_FIELD_ID = ResourceLocation.parse("mffs:force_field");
    private static final int MAX_BLOCK_EDITS_PER_TICK = 240;

    private static final Deque<BlockPos> PENDING_PLACE = new ArrayDeque<>();
    private static final Deque<BlockPos> PENDING_CLEAR = new ArrayDeque<>();
    private static final Set<BlockPos> DEFERRED_UNLOADED_PLACE = new LinkedHashSet<>();
    private static final Set<BlockPos> DEFERRED_UNLOADED_CLEAR = new LinkedHashSet<>();
    private static final Set<String> LAST_DISABLED_GATES = new HashSet<>();
    private static int deferredRetryCounter = 0;
    private static boolean lastPhysicalState = false;
    private static boolean forceFieldQueueSeeded = false;
    private static boolean mffsReflectionInit = false;
    private static Class<?> FORTRON_BE_CLASS = null;
    private static java.lang.reflect.Method M_FORTRON_SET_ACTIVE = null;
    private static java.lang.reflect.Field F_FORTRON_STORAGE = null;
    private static java.lang.reflect.Method M_FORTRON_GET_CAP = null;
    private static java.lang.reflect.Method M_FORTRON_SET_STORED = null;

    private MffsShieldService() {}

    private static void ensureMffsReflection() {
        if (mffsReflectionInit) return;
        mffsReflectionInit = true;
        try {
            FORTRON_BE_CLASS = Class.forName("dev.su5ed.mffs.blockentity.FortronBlockEntity");
            M_FORTRON_SET_ACTIVE = FORTRON_BE_CLASS.getMethod("setActive", boolean.class);
            F_FORTRON_STORAGE = FORTRON_BE_CLASS.getField("fortronStorage");
        } catch (Throwable ignored) {
            FORTRON_BE_CLASS = null;
        }
    }

    public static void resetRuntime() {
        PENDING_PLACE.clear();
        PENDING_CLEAR.clear();
        DEFERRED_UNLOADED_PLACE.clear();
        DEFERRED_UNLOADED_CLEAR.clear();
        LAST_DISABLED_GATES.clear();
        PENDING_CLEAR.clear();
        DEFERRED_UNLOADED_PLACE.clear();
        DEFERRED_UNLOADED_CLEAR.clear();
        deferredRetryCounter = 0;
        lastPhysicalState = false;
        forceFieldQueueSeeded = false;
    }

    private static int computeGeometryHash(DefenseStore.MffsShieldState mffs) {
        int h = 17;
        h = 31 * h + (mffs.coreDomeConfigured ? 1 : 0);
        h = 31 * h + mffs.coreDomeX;
        h = 31 * h + mffs.coreDomeY;
        h = 31 * h + mffs.coreDomeZ;
        h = 31 * h + mffs.coreDomeRadius;
        for (DefenseStore.GateShieldSpan s : mffs.gateSpans) {
            h = 31 * h + s.hashCode();
        }
        return h;
    }

    public static Block getForceFieldBlock() {
        Block b = BuiltInRegistries.BLOCK.get(FORCE_FIELD_ID);
        return (b != null && b != Blocks.AIR) ? b : Blocks.AIR;
    }

    public static boolean isForceFieldBlock(BlockState state) {
        if (state == null || state.isAir()) return false;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return key != null && "mffs".equals(key.getNamespace()) && "force_field".equals(key.getPath());
    }

    public static void syncGeometryFromRegistry(CampaignSavedData data, DefenseConfig cfg) {
        syncGeometryFromRegistry(null, data, cfg);
    }

    public static void syncGeometryFromRegistry(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        if (data == null || cfg == null) return;
        DefenseStore.MffsShieldState mffs = data.getDefenseStore().getMffs();
        StructureRegistry reg = data.getStructureRegistry();

        int oldHash = computeGeometryHash(mffs);
        boolean oldConf = mffs.coreDomeConfigured;
        int oldX = mffs.coreDomeX;
        int oldY = mffs.coreDomeY;
        int oldZ = mffs.coreDomeZ;
        int oldR = mffs.coreDomeRadius;
        List<DefenseStore.GateShieldSpan> oldSpans = new ArrayList<>(mffs.gateSpans);

        // Derive shield tier from S2 slot tier (min 1 once HQ exists)
        StructureRegistry.StructureEntry s2 = reg.findBySlot("S2");
        if (s2 != null && s2.materialized()) {
            mffs.tier = Math.max(1, Math.min(5, s2.tier()));
        } else {
            mffs.tier = Math.max(1, Math.min(5, mffs.tier));
        }
        mffs.shieldMaxHp = cfg.mffsMaxHp(mffs.tier);
        mffs.shieldHp = Math.max(0, Math.min(mffs.shieldMaxHp, mffs.shieldHp));

        SiteAnchor hq = data.getHqAnchor();
        if (hq != null) {
            mffs.coreDomeX = hq.x();
            mffs.coreDomeY = hq.y();
            mffs.coreDomeZ = hq.z();
            mffs.coreDomeRadius = cfg.mffsCoreDomeRadius();
            mffs.coreDomeConfigured = true;
        }

        // Compute exact 9x6 openings for the 4 HQ gates (offset by template groundY so T1 & T2 align on road deck)
        var bpTemplates = com.starfall.bastion.building.BlueprintManifest.get().templates();
        List<DefenseStore.GateShieldSpan> spans = new ArrayList<>();
        for (StructureRegistry.StructureEntry g : reg.listByKind(StructureRegistry.StructureKind.HQ_GATE)) {
            String gid = g.id();
            var td = bpTemplates.get(g.blueprintId());
            int gateGroundY = td != null ? td.groundY() : 0;
            int baseY = g.originY() + gateGroundY + 1;
            boolean isNS = gid.contains("north") || gid.contains("south");
            int cx = (g.minX() + g.maxX()) / 2;
            int cz = (g.minZ() + g.maxZ()) / 2;
            if (isNS) {
                spans.add(new DefenseStore.GateShieldSpan(gid, cx - 4, baseY, cz, cx + 4, baseY + 5, cz));
            } else {
                spans.add(new DefenseStore.GateShieldSpan(gid, cx, baseY, cz - 4, cx, baseY + 5, cz + 4));
            }
        }
        mffs.gateSpans.clear();
        mffs.gateSpans.addAll(spans);

        int newHash = computeGeometryHash(mffs);
        if (oldHash != newHash) {
            List<BlockPos> oldCoords = collectShieldPositions(oldSpans, oldConf, oldX, oldY, oldZ, oldR);
            Set<BlockPos> newSet = new HashSet<>(collectAllShieldPositions(mffs));
            Block ff = getForceFieldBlock();
            for (BlockPos oldP : oldCoords) {
                if (newSet.contains(oldP)) continue;
                if (ow != null && ow.isLoaded(oldP)) {
                    applyForceFieldBlock(ow, oldP, false, ff);
                } else {
                    data.getDefenseStore().addPendingOrphanForceField(oldP.getX(), oldP.getY(), oldP.getZ());
                }
            }
            forceFieldQueueSeeded = false;
            data.setDirty();
        }
    }

    public static List<BlockPos> collectAllShieldPositions(DefenseStore.MffsShieldState mffs) {
        return collectShieldPositions(
                mffs.gateSpans, mffs.coreDomeConfigured,
                mffs.coreDomeX, mffs.coreDomeY, mffs.coreDomeZ, mffs.coreDomeRadius
        );
    }

    private static List<BlockPos> collectShieldPositions(
            List<DefenseStore.GateShieldSpan> gateSpans,
            boolean coreDomeConfigured,
            int cx, int cy, int cz, int r
    ) {
        Set<BlockPos> positions = new LinkedHashSet<>();
        for (DefenseStore.GateShieldSpan s : gateSpans) {
            for (int y = s.minY(); y <= s.maxY(); y++) {
                for (int z = s.minZ(); z <= s.maxZ(); z++) {
                    for (int x = s.minX(); x <= s.maxX(); x++) {
                        positions.add(new BlockPos(x, y, z));
                    }
                }
            }
        }
        if (coreDomeConfigured && r >= 6) {
            double rMin = r - 0.55;
            double rMax = r + 0.45;
            for (int dy = 0; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    for (int dx = -r; dx <= r; dx++) {
                        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                        if (d >= rMin && d <= rMax) {
                            positions.add(new BlockPos(cx + dx, cy + dy, cz + dz));
                        }
                    }
                }
            }
        }
        return new ArrayList<>(positions);
    }

    public static void queueSyncImmediate(ServerLevel ow, CampaignSavedData data, boolean wantActive) {
        DefenseStore.MffsShieldState mffs = data.getDefenseStore().getMffs();
        List<BlockPos> allCoords = collectAllShieldPositions(mffs);
        PENDING_PLACE.clear();
        PENDING_CLEAR.clear();
        DEFERRED_UNLOADED_PLACE.clear();
        DEFERRED_UNLOADED_CLEAR.clear();
        if (wantActive) {
            List<DefenseStore.GateShieldSpan> activeSpans = new ArrayList<>();
            List<DefenseStore.GateShieldSpan> disabledSpans = new ArrayList<>();
            for (DefenseStore.GateShieldSpan s : mffs.gateSpans) {
                if (data.getWarfrontStore().isStructureDisabled(s.gateId())) disabledSpans.add(s);
                else activeSpans.add(s);
            }
            List<BlockPos> placeCoords = collectShieldPositions(
                    activeSpans, mffs.coreDomeConfigured,
                    mffs.coreDomeX, mffs.coreDomeY, mffs.coreDomeZ, mffs.coreDomeRadius
            );
            List<BlockPos> clearCoords = disabledSpans.isEmpty() ? List.of() : collectShieldPositions(
                    disabledSpans, false, 0, 0, 0, 0
            );
            DefenseStore ds = data.getDefenseStore();
            boolean removedAny = false;
            for (BlockPos p : placeCoords) {
                if (ds.removePendingOrphanForceField(p.getX(), p.getY(), p.getZ())) {
                    removedAny = true;
                }
            }
            if (removedAny) data.setDirty();
            PENDING_PLACE.addAll(placeCoords);
            PENDING_CLEAR.addAll(clearCoords);
        } else {
            PENDING_CLEAR.addAll(allCoords);
        }
        lastPhysicalState = wantActive;
        forceFieldQueueSeeded = true;
    }

    public static int drainAllImmediate(ServerLevel ow, boolean place) {
        Block ff = getForceFieldBlock();
        if (place && ff == Blocks.AIR) return 0;
        int count = 0;
        Deque<BlockPos> q = place ? PENDING_PLACE : PENDING_CLEAR;
        while (!q.isEmpty()) {
            BlockPos p = q.pollFirst();
            if (ow.isLoaded(p)) {
                if (applyForceFieldBlock(ow, p, place, ff)) count++;
            }
        }
        return count;
    }

    public static void tick(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean mffsPowered, int dtTicks, boolean runSlowMachineFeed) {
        DefenseStore.MffsShieldState mffs = data.getDefenseStore().getMffs();
        int prevHp = mffs.shieldHp;
        boolean prevCol = mffs.collapsed;
        boolean prevAct = mffs.fieldPhysicallyActive;
        int effDt = dtTicks;
        if (dtTicks > 0) {
            double regenMult = com.starfall.bastion.warfront.WeatherAndBloodMoonService.getShieldRegenMultiplier(data);
            if (regenMult < 0.999) {
                effDt = Math.max(0, (int) Math.round(dtTicks * regenMult));
            }
        }
        DefenseTargetingLogic.MffsTickResult res = DefenseTargetingLogic.stepMffsShield(mffs, cfg, mffsPowered, effDt);
        if (mffs.shieldHp != prevHp || mffs.collapsed != prevCol || mffs.fieldPhysicallyActive != prevAct) {
            data.setDirty();
        }
        boolean wantActive = res.physicalFieldWanted();

        // Sync gate span disable state from Phase 6 structure integrity
        boolean anyGateDisabledChanged = false;
        if (mffs.gateSpans != null) {
            java.util.Set<String> disabledNow = new java.util.HashSet<>();
            for (DefenseStore.GateShieldSpan s : mffs.gateSpans) {
                if (data.getWarfrontStore().isStructureDisabled(s.gateId())) disabledNow.add(s.gateId());
            }
            if (!disabledNow.equals(LAST_DISABLED_GATES)) {
                LAST_DISABLED_GATES.clear();
                LAST_DISABLED_GATES.addAll(disabledNow);
                anyGateDisabledChanged = true;
            }
        }

        if (!forceFieldQueueSeeded || wantActive != lastPhysicalState || anyGateDisabledChanged) {
            queueSyncImmediate(ow, data, wantActive);
        }

        // Re-check deferred unloaded positions every ~20 calls so late-loaded chunks never stay gapped or stuck
        deferredRetryCounter++;
        if (deferredRetryCounter >= 10) {
            deferredRetryCounter = 0;
            List<String> orphans = data.getDefenseStore().allPendingOrphanForceFields();
            if (!orphans.isEmpty()) {
                Block ffClear = getForceFieldBlock();
                int ob = 64;
                boolean dirtyOrphan = false;
                for (String key : orphans) {
                    if (ob <= 0) break;
                    String[] parts = key.split(",");
                    if (parts.length != 3) {
                        data.getDefenseStore().removePendingOrphanForceFieldKey(key);
                        dirtyOrphan = true;
                        continue;
                    }
                    int ox, oy, oz;
                    try {
                        ox = Integer.parseInt(parts[0]);
                        oy = Integer.parseInt(parts[1]);
                        oz = Integer.parseInt(parts[2]);
                    } catch (NumberFormatException ex) {
                        data.getDefenseStore().removePendingOrphanForceFieldKey(key);
                        dirtyOrphan = true;
                        continue;
                    }
                    BlockPos op = new BlockPos(ox, oy, oz);
                    // Never erase live shield geometry if an active shield re-claimed this coordinate
                    if (wantActive && (data.getDefenseStore().isInsideAnyGateShieldSpan(ox, oy, oz)
                            || data.getDefenseStore().isOnCoreDomeShell(ox, oy, oz))) {
                        data.getDefenseStore().removePendingOrphanForceFieldKey(key);
                        dirtyOrphan = true;
                        continue;
                    }
                    if (ow.isLoaded(op)) {
                        applyForceFieldBlock(ow, op, false, ffClear);
                        data.getDefenseStore().removePendingOrphanForceFieldKey(key);
                        dirtyOrphan = true;
                        ob--;
                    }
                }
                if (dirtyOrphan) data.setDirty();
            }
            Set<BlockPos> targetDef = wantActive ? DEFERRED_UNLOADED_PLACE : DEFERRED_UNLOADED_CLEAR;
            Deque<BlockPos> targetQ = wantActive ? PENDING_PLACE : PENDING_CLEAR;
            if (!targetDef.isEmpty()) {
                var it = targetDef.iterator();
                while (it.hasNext()) {
                    BlockPos dp = it.next();
                    if (ow.isLoaded(dp)) {
                        targetQ.addLast(dp);
                        it.remove();
                    }
                }
            }
        }

        // Sliced block updates (< 240 blocks/tick) to keep 20 TPS
        Block ff = getForceFieldBlock();
        int budget = MAX_BLOCK_EDITS_PER_TICK;
        if (!wantActive) {
            PENDING_PLACE.clear();
            DEFERRED_UNLOADED_PLACE.clear();
            while (budget > 0 && !PENDING_CLEAR.isEmpty()) {
                BlockPos p = PENDING_CLEAR.pollFirst();
                if (!ow.isLoaded(p)) {
                    DEFERRED_UNLOADED_CLEAR.add(p);
                    continue;
                }
                applyForceFieldBlock(ow, p, false, ff);
                budget--;
            }
        } else if (ff != Blocks.AIR) {
            // Drain disabled-gate clear queue alongside active placement (queueSyncImmediate produces disjoint sets!)
            while (budget > 0 && !PENDING_CLEAR.isEmpty()) {
                BlockPos p = PENDING_CLEAR.pollFirst();
                if (!ow.isLoaded(p)) {
                    DEFERRED_UNLOADED_CLEAR.add(p);
                    continue;
                }
                applyForceFieldBlock(ow, p, false, ff);
                budget--;
            }
            while (budget > 0 && !PENDING_PLACE.isEmpty()) {
                BlockPos p = PENDING_PLACE.pollFirst();
                if (!ow.isLoaded(p)) {
                    DEFERRED_UNLOADED_PLACE.add(p);
                    continue;
                }
                applyForceFieldBlock(ow, p, true, ff);
                budget--;
            }
        }

        if (runSlowMachineFeed) {
            energizeS2MffsTower(ow, data, wantActive);
        }
    }

    private static boolean applyForceFieldBlock(ServerLevel ow, BlockPos p, boolean place, Block ff) {
        BlockState cur = ow.getBlockState(p);
        if (place) {
            if (cur.isAir()) {
                ow.setBlock(p, ff.defaultBlockState(), 2);
                return true;
            }
            return false;
        } else {
            if (isForceFieldBlock(cur)) {
                ow.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                return true;
            }
            return false;
        }
    }

    public static void clearAllForceFieldBlocksImmediate(ServerLevel ow, CampaignSavedData data) {
        DefenseStore.MffsShieldState mffs = data.getDefenseStore().getMffs();
        List<BlockPos> coords = collectAllShieldPositions(mffs);
        PENDING_PLACE.clear();
        PENDING_CLEAR.clear();
        DEFERRED_UNLOADED_PLACE.clear();
        DEFERRED_UNLOADED_CLEAR.clear();
        boolean queuedOrphan = false;
        for (BlockPos p : coords) {
            if (ow.isLoaded(p)) {
                if (isForceFieldBlock(ow.getBlockState(p))) {
                    ow.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                }
            } else {
                data.getDefenseStore().addPendingOrphanForceField(p.getX(), p.getY(), p.getZ());
                queuedOrphan = true;
            }
        }
        if (queuedOrphan) data.setDirty();
        lastPhysicalState = false;
        forceFieldQueueSeeded = true;
    }

    public static void energizeS2MffsTower(ServerLevel ow, CampaignSavedData data, boolean active) {
        StructureRegistry.StructureEntry s2 = data.getStructureRegistry().findBySlot("S2");
        if (s2 == null || !s2.materialized()) return;
        int cx = (s2.minX() + s2.maxX()) / 2;
        int cz = (s2.minZ() + s2.maxZ()) / 2;
        if (!ow.isLoaded(new BlockPos(cx, s2.originY(), cz))) return;
        ensureMffsReflection();
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int y = s2.minY(); y <= s2.maxY(); y++) {
            for (int z = s2.minZ(); z <= s2.maxZ(); z++) {
                for (int x = s2.minX(); x <= s2.maxX(); x++) {
                    mp.set(x, y, z);
                    if (!ow.isLoaded(mp)) continue;
                    BlockEntity be = ow.getBlockEntity(mp);
                    if (be == null) continue;
                    ResourceLocation bk = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(mp).getBlock());
                    if (bk == null || !"mffs".equals(bk.getNamespace())) continue;
                    if (active) {
                        IEnergyStorage es = Capabilities.EnergyStorage.BLOCK.getCapability(ow, mp, ow.getBlockState(mp), be, Direction.UP);
                        if (es == null) es = Capabilities.EnergyStorage.BLOCK.getCapability(ow, mp, ow.getBlockState(mp), be, null);
                        if (es != null && es.canReceive()) {
                            es.receiveEnergy(4000, false);
                        }
                    }
                    if (FORTRON_BE_CLASS != null && FORTRON_BE_CLASS.isInstance(be)) {
                        try {
                            M_FORTRON_SET_ACTIVE.invoke(be, active);
                            Object fs = F_FORTRON_STORAGE.get(be);
                            if (fs != null) {
                                if (M_FORTRON_GET_CAP == null || M_FORTRON_SET_STORED == null) {
                                    M_FORTRON_GET_CAP = fs.getClass().getMethod("getFortronCapacity");
                                    M_FORTRON_SET_STORED = fs.getClass().getMethod("setStoredFortron", int.class);
                                }
                                int cap = (Integer) M_FORTRON_GET_CAP.invoke(fs);
                                M_FORTRON_SET_STORED.invoke(fs, active ? Math.max(1000, cap) : 0);
                            }
                            be.setChanged();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
    }

    private static boolean isProtectedMffsPos(ServerLevel sl, CampaignSavedData data, BlockPos pos) {
        if (pos == null) return false;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(sl.getBlockState(pos).getBlock());
        if (key == null || !"mffs".equals(key.getNamespace())) return false;
        return "force_field".equals(key.getPath())
                || data.getDefenseStore().isInsideAnyGateShieldSpan(pos.getX(), pos.getY(), pos.getZ())
                || !data.getStructureRegistry().findContaining(pos.getX(), pos.getY(), pos.getZ()).isEmpty();
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        Player p = event.getPlayer();
        if (p == null || p.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (isProtectedMffsPos(sl, data, event.getPos())) {
            event.setCanceled(true);
            p.displayClientMessage(Component.literal("§b[MFFS 防護] §f基地力場護盾與系統機組受保護，禁止拆解。"), true);
        }
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (isProtectedMffsPos(sl, data, event.getPos())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§b[MFFS 防護] §f基地力場護盾與 S2 機組採統一指令控制，禁止手動調整。"), true);
        }
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        var affected = event.getAffectedBlocks();
        if (affected == null || affected.isEmpty()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        affected.removeIf(bp -> isProtectedMffsPos(sl, data, bp));
    }

    public static void onPistonPre(PistonEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        BlockPos head = event.getFaceOffsetPos();
        if (isProtectedMffsPos(sl, data, head) || isProtectedMffsPos(sl, data, head.relative(event.getDirection()))) {
            event.setCanceled(true);
            return;
        }
        var helper = event.getStructureHelper();
        if (helper != null && helper.resolve()) {
            var dir = helper.getPushDirection();
            for (BlockPos bp : helper.getToPush()) {
                if (isProtectedMffsPos(sl, data, bp) || isProtectedMffsPos(sl, data, bp.relative(dir))) {
                    event.setCanceled(true);
                    return;
                }
            }
            for (BlockPos bp : helper.getToDestroy()) {
                if (isProtectedMffsPos(sl, data, bp)) {
                    event.setCanceled(true);
                    return;
                }
            }
        }
    }
}
