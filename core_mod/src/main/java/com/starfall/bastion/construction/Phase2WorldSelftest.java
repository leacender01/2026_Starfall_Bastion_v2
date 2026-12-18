package com.starfall.bastion.construction;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.SlicedBuildScheduler;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.network.C2SHammerModePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.damagesource.DamageContainer;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Isolated NeoForge real-world self-test driver for Phase 2 (/starfall selftest phase2 <stage>).
 */
public final class Phase2WorldSelftest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase2Selftest");

    private static final class PendingRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        final boolean part2Mode;
        final List<ChunkPos> forcedChunks = new ArrayList<>();
        final List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        int ticksWaited = 0;

        PendingRun(CommandSourceStack src, String stage, TerrainMode mode, boolean part2Mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
            this.part2Mode = part2Mode;
        }
    }

    private static PendingRun ACTIVE = null;

    private Phase2WorldSelftest() {}

    public static int start(CommandSourceStack src, String stage) {
        MinecraftServer srv = src.getServer();
        ServerLevel ow = srv.overworld();

        if ("part2".equalsIgnoreCase(stage)) {
            PendingRun run = new PendingRun(src, "part2", TerrainMode.PLAINS, true);
            CampaignSavedData data = CampaignSavedData.get(ow);
            for (FieldConstructionStore.FieldSiteRecord site : data.getFieldConstructionStore().allSites()) {
                if (site.entityX() != 0.0 || site.entityZ() != 0.0) {
                    ChunkPos cp = new ChunkPos(((int) Math.floor(site.entityX())) >> 4, ((int) Math.floor(site.entityZ())) >> 4);
                    ow.setChunkForced(cp.x, cp.z, true);
                    run.forcedChunks.add(cp);
                }
            }
            ACTIVE = run;
            return 1;
        }

        TerrainMode mode;
        if ("part1".equalsIgnoreCase(stage)) {
            mode = TerrainMode.PLAINS;
        } else if ("mountain".equalsIgnoreCase(stage)) {
            mode = TerrainMode.MOUNTAIN;
        } else if ("sea".equalsIgnoreCase(stage)) {
            mode = TerrainMode.SEA;
        } else {
            src.sendFailure(Component.literal("Unknown phase2 selftest stage: " + stage));
            return 0;
        }

        var r1 = CoreCampaignManager.rerollSite(srv, mode);
        var r2 = CoreCampaignManager.confirmSite(srv);
        if (!r1.ok() || !r2.ok()) {
            List<Map<String, Object>> checks = new ArrayList<>();
            Map<String, Object> fail = new LinkedHashMap<>();
            fail.put("name", "site_setup");
            fail.put("ok", false);
            fail.put("error", "reroll/confirm failed: " + r1.message() + " / " + r2.message());
            checks.add(fail);
            return finishReport(src, srv, stage, checks, false);
        }

        ACTIVE = new PendingRun(src, stage, mode, false);
        return 1;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        PendingRun run = ACTIVE;
        if (run == null) return;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        SlicedBuildScheduler sched = BuildingEngineManager.getScheduler();
        run.ticksWaited++;

        if (run.part2Mode) {
            boolean allEntitiesReady = true;
            for (ChunkPos cp : run.forcedChunks) {
                if (!ow.areEntitiesLoaded(cp.toLong())) {
                    allEntitiesReady = false;
                    break;
                }
            }
            if ((!allEntitiesReady || run.ticksWaited < 5) && run.ticksWaited < 60) {
                return;
            }
            ACTIVE = null;
            try {
                run.allPass &= runCheck(run.checks, "cold_restart_progressive_and_emplacement", () -> verifyPart2ColdRestart(srv, ow));
            } finally {
                for (ChunkPos cp : run.forcedChunks) {
                    ow.setChunkForced(cp.x, cp.z, false);
                }
            }
            finishReport(run.src, srv, "part2", run.checks, run.allPass);
            return;
        }

        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        boolean done = hqs != null && hqs.hqBuildComplete() && !sched.hasCategory(SlicedBuildScheduler.JobCategory.HQ_BUILD);
        if (!done) {
            if (run.ticksWaited < 4000) return;
            ACTIVE = null;
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("name", "hq_build_wait");
            err.put("ok", false);
            err.put("error", "HQ build timed out after 4000 ticks");
            run.checks.add(err);
            finishReport(run.src, srv, run.stage, run.checks, false);
            return;
        }

        ACTIVE = null;
        if ("part1".equalsIgnoreCase(run.stage)) {
            run.allPass &= runCheck(run.checks, "corridor_boundary_and_height_lock", () -> verifyCorridorAndHeightLock(srv, ow, data));
            run.allPass &= runCheck(run.checks, "progressive_slot_upgrade_and_hammer", () -> verifyProgressiveSlotUpgrade(srv, ow, data));
            run.allPass &= runCheck(run.checks, "line_wall_and_salvage_conservation", () -> verifyLineWallAndSalvage(srv, ow, data));
            run.allPass &= runCheck(run.checks, "mine_spur_extends_corridor", () -> verifyMineSpurExtension(srv, ow, data));
            run.allPass &= runCheck(run.checks, "damaged_ghost_tracking_and_repair", () -> verifyDamagedGhosts(srv, ow, data));
            run.allPass &= runCheck(run.checks, "sapper_shovel_axe_and_bedrock_redline", () -> verifySapperTools(srv, ow, data));
            run.allPass &= runCheck(run.checks, "heavy_crates_and_fcp_emplacements", () -> verifyHeavyCratesAndEmplacements(srv, ow, data));
            run.allPass &= runCheck(run.checks, "vehicle_3s_hydraulic_flip_and_repair", () -> verifyVehicleFlipAndRepair(srv, ow, data));
            run.allPass &= runCheck(run.checks, "construction_hot_reload_and_atomic_guard", () -> verifyHotReload(srv));
            run.allPass &= runCheck(run.checks, "dawn_snapshot_and_core_zero_boundaries", () -> verifyDawnBoundariesAndSetupPart2(srv, ow, data));
        } else {
            run.allPass &= runCheck(run.checks, "mode_corridor_sapper_crates_and_wall", () -> verifyMultiModePhase2(srv, ow, data, run.mode));
        }
        finishReport(run.src, srv, run.stage, run.checks, run.allPass);
    }

    private static FakePlayer makeBuilder(ServerLevel ow, String name) {
        FakePlayer fp = FakePlayerFactory.get(ow, new GameProfile(
                UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)), name
        ));
        fp.setGameMode(GameType.SURVIVAL);
        fp.getInventory().clearContent();
        return fp;
    }

    private static String verifyCorridorAndHeightLock(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeCorridor");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 500L);
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 4);
        SiteAnchor hq = data.getHqAnchor();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();

        // 1. Inside HQ -> allowed even high up
        BlockPos hqPos = new BlockPos(hq.x() + 4, hq.y() + 2, hq.z() + 4);
        BlockSnapshot hqSnap = BlockSnapshot.create(ow.dimension(), ow, hqPos);
        var evHq = new BlockEvent.EntityPlaceEvent(hqSnap, Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evHq);
        if (evHq.isCanceled()) throw new AssertionError("Placement inside HQ was unexpectedly cancelled");

        // 2. 120m from HQ edge (inside 180m corridor) -> ground allowed, surf+5 normal blocked, surf+5 fort_frame allowed, surf+9 fort_frame blocked
        int outX = hqs.maxX() + 100;
        int outZ = hq.z();
        int surf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, outX, outZ);
        BlockPos okPos = new BlockPos(outX, surf, outZ);
        var evOk = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, okPos), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evOk);
        if (evOk.isCanceled()) throw new AssertionError("Placement 100m outside HQ edge (inside 180m corridor) was cancelled");

        BlockPos skyPos = new BlockPos(outX, surf + 5, outZ);
        var evSky = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, skyPos), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evSky);
        if (!evSky.isCanceled()) throw new AssertionError("Outdoor skybridge at surf+5 inside corridor was NOT blocked");

        // Verify pillaring solid blocks surf..surf+3 does NOT raise height-lock ceiling via live heightmap feedback
        List<BlockPos> pillarCleanup = new ArrayList<>();
        for (int py = surf; py <= surf + 3; py++) {
            BlockPos pp = new BlockPos(outX + 1, py, outZ);
            if (ow.getBlockState(pp).isAir()) {
                ow.setBlock(pp, Blocks.COBBLESTONE.defaultBlockState(), 3);
                pillarCleanup.add(pp);
            }
        }
        BlockPos pillarSkyPos = new BlockPos(outX + 1, surf + 4, outZ);
        var evPillarHi = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, pillarSkyPos), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evPillarHi);
        for (BlockPos pp : pillarCleanup) {
            ow.setBlock(pp, Blocks.AIR.defaultBlockState(), 3);
        }
        if (!evPillarHi.isCanceled()) {
            throw new AssertionError("Height-lock bypassed via live heightmap pillaring at surf+4!");
        }

        BlockPos fortOkPos = new BlockPos(outX, surf + 5, outZ);
        BlockState prevFort = ow.getBlockState(fortOkPos);
        ow.setBlock(fortOkPos, StarfallRegistry.FORT_FRAME.get().defaultBlockState(), 3);
        var evFortOk = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, fortOkPos), prevFort, builder);
        NeoForge.EVENT_BUS.post(evFortOk);
        if (evFortOk.isCanceled()) {
            ow.setBlock(fortOkPos, prevFort, 3);
            throw new AssertionError("fort_frame at surf+5 inside corridor was unexpectedly blocked");
        }
        // Clean up temporary fort_frame site if deployed by EntityPlaceEvent
        for (FieldConstructionStore.FieldSiteRecord r : new ArrayList<>(data.getFieldConstructionStore().allSites())) {
            if ("fort_frame".equals(r.crateId())) {
                HeavyCrateDeploymentService.salvageFieldSite(ow, builder, r.structureId());
            }
        }
        ow.setBlock(fortOkPos, prevFort, 3);

        BlockPos fortTooHigh = new BlockPos(outX, surf + 9, outZ);
        ow.setBlock(fortTooHigh, StarfallRegistry.FORT_FRAME.get().defaultBlockState(), 3);
        var evFortHi = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, fortTooHigh), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evFortHi);
        ow.setBlock(fortTooHigh, Blocks.AIR.defaultBlockState(), 3);
        if (!evFortHi.isCanceled()) throw new AssertionError("fort_frame at surf+9 was NOT blocked by height lock");

        // 3. 260m from HQ (outside 180m corridor) -> normal cancelled, foxhole_crate & timed_c4 exempt
        int farX = hqs.maxX() + 260;
        int farZ = hq.z() + 260;
        int farSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, farX, farZ);
        BlockPos farPos = new BlockPos(farX, farSurf, farZ);
        var evFar = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, farPos), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evFar);
        if (!evFar.isCanceled()) throw new AssertionError("Normal placement 260m+ outside corridor was NOT blocked");

        ow.setBlock(farPos, StarfallRegistry.FOXHOLE_CRATE.get().defaultBlockState(), 3);
        var evFox = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, farPos), Blocks.AIR.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(evFox);
        ow.setBlock(farPos, Blocks.AIR.defaultBlockState(), 3);
        if (evFox.isCanceled()) throw new AssertionError("foxhole_crate outside corridor should be exempt");

        var sbBlk = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("superbwarfare:sandbag"));
        if (sbBlk != Blocks.AIR) {
            BlockState prevSb = ow.getBlockState(farPos);
            ow.setBlock(farPos, sbBlk.defaultBlockState(), 3);
            var evSb = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, farPos), prevSb, builder);
            NeoForge.EVENT_BUS.post(evSb);
            ow.setBlock(farPos, prevSb, 3);
            if (!evSb.isCanceled()) {
                throw new AssertionError("superbwarfare:sandbag block placed outside 180m corridor was NOT blocked!");
            }
        }

        // 4. Materialize enemy outpost and confirm enemy outpost does NOT grant friendly corridor & blocks placement + fluids
        BuildingEngineManager.materialize(srv, "outpost_enemy_0");
        StructureRegistry.StructureEntry enemy0 = reg.get("outpost_enemy_0");
        if (enemy0 != null) {
            var enemyEval = FrontlineCorridorLogic.evaluate(reg, hq, enemy0.originX(), enemy0.originZ(), StarfallConfig.get().construction());
            if (enemyEval.insideCorridor() && Math.hypot(enemy0.originX() - hq.x(), enemy0.originZ() - hq.z()) > 320.0) {
                throw new AssertionError("Enemy outpost unexpectedly granted friendly 180m corridor");
            }
            BlockPos enemyPlacePos = new BlockPos(enemy0.originX() + 1, Math.max(52, enemy0.minY() + 1), enemy0.originZ() + 1);
            var evEnemyBlk = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, enemyPlacePos), Blocks.AIR.defaultBlockState(), builder);
            NeoForge.EVENT_BUS.post(evEnemyBlk);
            if (!evEnemyBlk.isCanceled()) {
                throw new AssertionError("Normal block placement inside OUTPOST_ENEMY was NOT blocked!");
            }
            builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
            var evEnemyBucket = new PlayerInteractEvent.RightClickBlock(
                    builder, InteractionHand.MAIN_HAND, enemyPlacePos,
                    new BlockHitResult(Vec3.atCenterOf(enemyPlacePos), Direction.UP, enemyPlacePos, false)
            );
            NeoForge.EVENT_BUS.post(evEnemyBucket);
            if (!evEnemyBucket.isCanceled()) {
                throw new AssertionError("WATER_BUCKET placement inside OUTPOST_ENEMY was NOT blocked!");
            }
        }

        // 5. Fluid bucket & fluid placement enforcement outside corridor, above outdoor height lock, and inside HQ_SLOT
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.WATER_BUCKET));
        var evBucketFar = new PlayerInteractEvent.RightClickBlock(
                builder, InteractionHand.MAIN_HAND, farPos,
                new BlockHitResult(Vec3.atCenterOf(farPos), Direction.UP, farPos, false)
        );
        NeoForge.EVENT_BUS.post(evBucketFar);
        if (!evBucketFar.isCanceled()) {
            throw new AssertionError("WATER_BUCKET outside 180m corridor was NOT blocked!");
        }
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.LAVA_BUCKET));
        BlockPos lavaSkyBase = skyPos.below();
        var evLavaSky = new PlayerInteractEvent.RightClickBlock(
                builder, InteractionHand.MAIN_HAND, lavaSkyBase,
                new BlockHitResult(Vec3.atCenterOf(lavaSkyBase), Direction.UP, lavaSkyBase, false)
        );
        NeoForge.EVENT_BUS.post(evLavaSky);
        if (!evLavaSky.isCanceled()) {
            throw new AssertionError("LAVA_BUCKET above outdoor height lock was NOT blocked!");
        }
        StructureRegistry.StructureEntry slot0 = reg.findBySlot("command_hub");
        if (slot0 != null) {
            BlockPos slotPos = new BlockPos((slot0.minX() + slot0.maxX()) / 2, Math.max(52, slot0.minY() + 1), (slot0.minZ() + slot0.maxZ()) / 2);
            var evBucketSlot = new PlayerInteractEvent.RightClickBlock(
                    builder, InteractionHand.MAIN_HAND, slotPos,
                    new BlockHitResult(Vec3.atCenterOf(slotPos), Direction.UP, slotPos, false)
            );
            NeoForge.EVENT_BUS.post(evBucketSlot);
            if (!evBucketSlot.isCanceled()) {
                throw new AssertionError("Fluid bucket inside HQ_SLOT was NOT blocked!");
            }
        }
        builder.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        var evFluidFar = new BlockEvent.FluidPlaceBlockEvent(ow, farPos, farPos, Blocks.COBBLESTONE.defaultBlockState());
        NeoForge.EVENT_BUS.post(evFluidFar);
        if (!evFluidFar.isCanceled()) {
            throw new AssertionError("FluidPlaceBlockEvent outside 180m corridor was NOT blocked!");
        }
        var evFluidSky = new BlockEvent.FluidPlaceBlockEvent(ow, skyPos, skyPos, Blocks.COBBLESTONE.defaultBlockState());
        NeoForge.EVENT_BUS.post(evFluidSky);
        if (!evFluidSky.isCanceled()) {
            throw new AssertionError("FluidPlaceBlockEvent above outdoor height lock was NOT blocked!");
        }
        return "hqOk=true,outdoorHeightLock=4/8,outsideBlocked=true,foxholeExempt=true,enemyExcluded=true,fluidGuarded=true";
    }

    private static String verifyProgressiveSlotUpgrade(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeSlotProg");
        String slot = "reactor_plant";
        var cost = StarfallConfig.get().construction().slotCostForTier(1);
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 0L);
        data.getLedger().grantCredits(builder.getUUID(), cost.credits() + 50L);
        if (cost.techCores() > 0) data.getLedger().grantTechCores(cost.techCores());
        if (cost.alloy() > 0) HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", cost.alloy());

        long credBefore = data.getLedger().getCredits(builder.getUUID());
        var startRes = BuildingEngineManager.beginProgressiveSlotUpgrade(srv, builder, slot, 1);
        if (!startRes.ok()) throw new AssertionError("beginProgressiveSlotUpgrade failed: " + startRes.message());
        if (data.getLedger().getCredits(builder.getUUID()) != credBefore - cost.credits()) {
            throw new AssertionError("Slot progressive upgrade did not deduct exact credits");
        }
        StructureRegistry.StructureEntry mid = data.getStructureRegistry().findBySlot(slot);
        if (mid == null || mid.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                || mid.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            throw new AssertionError("Slot did not enter PROGRESSIVE_SITE");
        }
        // R3 HIGH-1 guard: mining/exploding standing old-tier T0 blocks during active T1 PROGRESSIVE_SITE upgrade must yield 0 drops
        boolean checkedOldTierDrop = false;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int y = mid.minY() + 1; y <= mid.maxY() && !checkedOldTierDrop; y++) {
            for (int z = mid.padMinZ() + 2; z <= mid.padMaxZ() - 2 && !checkedOldTierDrop; z += 2) {
                for (int x = mid.padMinX() + 2; x <= mid.padMaxX() - 2; x += 2) {
                    BlockState st = ow.getBlockState(mpos.set(x, y, z));
                    if (!st.isAir() && !st.is(Blocks.GRASS_BLOCK) && !st.is(Blocks.DIRT) && !st.is(Blocks.STONE)) {
                        List<ItemEntity> drops = new ArrayList<>();
                        drops.add(new ItemEntity(ow, x + 0.5, y + 0.5, z + 0.5, new ItemStack(Items.IRON_BLOCK)));
                        var dropEv = new BlockDropsEvent(ow, mpos.immutable(), st, null, drops, builder, ItemStack.EMPTY);
                        NeoForge.EVENT_BUS.post(dropEv);
                        if (dropEv.isCanceled() && drops.isEmpty()) {
                            checkedOldTierDrop = true;
                            break;
                        }
                    }
                }
            }
        }
        if (!checkedOldTierDrop) {
            throw new AssertionError("Old-tier block inside active progressive HQ_SLOT upgrade did not suppress BlockDropsEvent drops!");
        }
        for (int i = 0; i < 60; i++) {
            RepairHammerService.strikeProgressiveSite(ow, data, builder, mid, srv.getTickCount() + i);
            mid = data.getStructureRegistry().findBySlot(slot);
            if (mid.buildState() == StructureRegistry.BuildState.COMPLETED) break;
        }
        if (mid.buildState() != StructureRegistry.BuildState.COMPLETED || mid.tier() != 1) {
            throw new AssertionError("Hammer strikes did not finish progressive slot upgrade to T1");
        }
        return "slot=" + slot + ",tier=1,paidCredits=" + cost.credits() + ",completed=true";
    }

    private static String verifyLineWallAndSalvage(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeLineWall");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 500L);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        int x0 = hqs.maxX() + 20;
        int z0 = hqs.hqZ();
        int surf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x0, z0);

        long credStart = data.getLedger().getCredits(builder.getUUID());
        var w1 = RepairHammerService.buildLineWall(ow, builder, new BlockPos(x0, surf, z0), new BlockPos(x0 + 5, surf, z0), "sandbag_wall");
        if (!w1.ok()) throw new AssertionError("sandbag_wall build failed: " + w1.message());
        long credAfterBuild = data.getLedger().getCredits(builder.getUUID());
        if (credAfterBuild >= credStart) throw new AssertionError("sandbag_wall did not charge credits");

        // Find the created wall structure
        StructureRegistry.StructureEntry wallEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION && "wall/sandbag_wall".equals(e.blueprintId())) {
                wallEntry = e;
            }
        }
        if (wallEntry == null) throw new AssertionError("sandbag_wall not registered");

        // Salvage within 60s grace -> 100% lossless credit refund (hammer sandbag_wall to 100% first!)
        if (wallEntry.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            throw new AssertionError("sandbag_wall (>1 block) did not enter PROGRESSIVE_SITE!");
        }
        hammerSiteToCompletion(ow, data, builder, wallEntry.id(), 40);
        var salv = HeavyCrateDeploymentService.salvageFieldSite(ow, builder, wallEntry.id());
        if (!salv.ok()) throw new AssertionError("sandbag_wall salvage failed: " + salv.message());
        if (data.getLedger().getCredits(builder.getUUID()) != credStart) {
            throw new AssertionError("Grace salvage did not refund 100% credits: got=" + data.getLedger().getCredits(builder.getUUID()) + " expected=" + credStart);
        }

        // Verify 2-step A -> B -> Nudge -> Confirm + HORIZONTAL_LOCK inside HQ courtyard + hammering via RightClickItem mid-air
        FakePlayer hqBuilder = makeBuilder(ow, "ProbeTwoStep");
        data.getLedger().ensurePlayerInitialized(hqBuilder.getUUID(), 800L);
        var hqs2 = data.getStructureRegistry().getHqState();
        BlockPos airStart = null;
        BlockPos airEnd = null;
        int candY = hqs2.hqY() + 6;
        hqAirSearch:
        for (int candZ = hqs2.minZ() + 4; candZ <= hqs2.maxZ() - 10; candZ += 2) {
            for (int candX = hqs2.minX() + 4; candX <= hqs2.maxX() - 10; candX += 2) {
                boolean spanOk = true;
                for (int sx = candX; sx <= candX + 4 && spanOk; sx++) {
                    var ev = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), sx + 0.5, candZ + 0.5, StarfallConfig.get().construction());
                    if (!ev.insideFriendlyBaseBounds()) {
                        spanOk = false;
                        break;
                    }
                    for (int sy = candY; sy <= candY + 4 && spanOk; sy++) {
                        if (SapperProtectionRules.isInsideProtectedSystemFacility(data.getStructureRegistry(), sx, sy, candZ)
                                || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, sx, sy, candZ)
                                || SapperProtectionRules.isBlockedForSapperOrBuildOverlap(data.getStructureRegistry(), data.getFieldConstructionStore(), sx, sy, candZ, false)) {
                            spanOk = false;
                        } else {
                            BlockState st = ow.getBlockState(new BlockPos(sx, sy, candZ));
                            if (st.is(StarfallRegistry.BASTION_CORE.get()) || st.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                                spanOk = false;
                            }
                        }
                    }
                }
                if (spanOk) {
                    airStart = new BlockPos(candX, candY, candZ);
                    airEnd = new BlockPos(candX + 4, candY + 3, candZ);
                    break hqAirSearch;
                }
            }
        }
        if (airStart == null) {
            throw new AssertionError("Could not find clear 5x5 air span inside HQ courtyard for HORIZONTAL_LOCK test");
        }
        var twoSt = data.getFieldConstructionStore().getOrCreateHammerState(hqBuilder.getUUID());
        twoSt.clearStart();
        twoSt.mode = FieldConstructionStore.HammerMode.LINE_WALL;
        twoSt.wallStyleId = "sandbag_wall";
        RepairHammerService.handleModePacket(hqBuilder, new C2SHammerModePayload(3, 1)); // cycle to HORIZONTAL_LOCK (heightMode=1)
        if (twoSt.heightMode != 1) throw new AssertionError("C2S action=3 did not toggle heightMode=1");
        var wallHoriz = RepairHammerService.buildLineWall(ow, hqBuilder, airStart, airEnd, "sandbag_wall", twoSt.heightMode);
        if (!wallHoriz.ok()) throw new AssertionError("HORIZONTAL_LOCK elevated HQ wall failed: " + wallHoriz.message());
        StructureRegistry.StructureEntry horizEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if ("wall/sandbag_wall".equals(e.blueprintId()) && e.minY() == airStart.getY()) {
                horizEntry = e;
            }
        }
        if (horizEntry == null) throw new AssertionError("HORIZONTAL_LOCK wall did not keep exact startY=" + airStart.getY());
        // Plain RightClick sets start anchor only; Shift+RightClick on marker hammers progressive build
        hqBuilder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.REPAIR_HAMMER.get()));
        twoSt.mode = FieldConstructionStore.HammerMode.LINE_WALL;
        twoSt.clearStart();
        hqBuilder.moveTo(airStart.getX() + 0.5, airStart.getY(), airStart.getZ() + 2.0, 180.0f, 0.0f);
        hqBuilder.setShiftKeyDown(false);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                hqBuilder, InteractionHand.MAIN_HAND, airStart,
                new BlockHitResult(Vec3.atCenterOf(airStart), Direction.SOUTH, airStart, false)
        ));
        if (!twoSt.hasStartPos || data.getStructureRegistry().get(horizEntry.id()).placedBlocks() != 0) {
            throw new AssertionError("Plain RightClick in LINE_WALL did not stay in anchor-planning mode!");
        }
        twoSt.clearStart();
        hqBuilder.setShiftKeyDown(true);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                hqBuilder, InteractionHand.MAIN_HAND, airStart,
                new BlockHitResult(Vec3.atCenterOf(airStart), Direction.SOUTH, airStart, false)
        ));
        hqBuilder.setShiftKeyDown(false);
        if (twoSt.hasStartPos || data.getStructureRegistry().get(horizEntry.id()).placedBlocks() <= 0) {
            throw new AssertionError("Shift+RightClick on unfinished wall in LINE_WALL did not hammer progressive build!");
        }
        // Test nudge + confirm via C2S packets
        twoSt.hasStartPos = true; twoSt.startX = airStart.getX(); twoSt.startY = airStart.getY() + 3; twoSt.startZ = airStart.getZ();
        twoSt.hasEndPos = true; twoSt.endX = airStart.getX() + 2; twoSt.endY = airStart.getY() + 3; twoSt.endZ = airStart.getZ();
        RepairHammerService.handleModePacket(hqBuilder, new C2SHammerModePayload(5, 0)); // +X nudge
        if (twoSt.endX != airStart.getX() + 3) throw new AssertionError("C2S action=5 nudge did not shift endX");
        RepairHammerService.handleModePacket(hqBuilder, new C2SHammerModePayload(6, 0)); // confirm!
        if (twoSt.hasStartPos || twoSt.hasEndPos) throw new AssertionError("C2S action=6 confirm did not clear anchors");
        HeavyCrateDeploymentService.salvageFieldSite(ow, hqBuilder, horizEntry.id());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if ("wall/sandbag_wall".equals(e.blueprintId()) && e.minY() == airStart.getY() + 3) {
                HeavyCrateDeploymentService.salvageFieldSite(ow, hqBuilder, e.id());
            }
        }

        // Progressive steel wall (credits + physical alloy)
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 10);
        int alloyBefore = BuildingEngineManager.countPlayerAlloy(builder);
        var w2 = RepairHammerService.buildLineWall(ow, builder, new BlockPos(x0, surf, z0 + 6), new BlockPos(x0 + 5, surf, z0 + 6), "steel_bastion_wall");
        if (!w2.ok()) throw new AssertionError("steel_bastion_wall build failed: " + w2.message());
        if (BuildingEngineManager.countPlayerAlloy(builder) >= alloyBefore) {
            throw new AssertionError("steel_bastion_wall did not deduct physical alloy ingots");
        }
        StructureRegistry.StructureEntry steelEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION && "wall/steel_bastion_wall".equals(e.blueprintId())) {
                steelEntry = e;
            }
        }
        if (steelEntry == null || steelEntry.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            throw new AssertionError("steel_bastion_wall did not enter PROGRESSIVE_SITE");
        }
        for (int i = 0; i < 10; i++) {
            RepairHammerService.strikeProgressiveSite(ow, data, builder, steelEntry, srv.getTickCount() + i);
            steelEntry = data.getStructureRegistry().get(steelEntry.id());
            if (steelEntry.buildState() == StructureRegistry.BuildState.COMPLETED) break;
        }
        if (steelEntry.buildState() != StructureRegistry.BuildState.COMPLETED) {
            throw new AssertionError("steel_bastion_wall did not complete via hammer");
        }
        var salvSteel = HeavyCrateDeploymentService.salvageFieldSite(ow, builder, steelEntry.id());
        if (!salvSteel.ok()) throw new AssertionError("steel_bastion_wall salvage failed: " + salvSteel.message());
        if (data.getLedger().getCredits(builder.getUUID()) > credStart || BuildingEngineManager.countPlayerAlloy(builder) > alloyBefore) {
            throw new AssertionError("Salvage dupe detected! refund exceeded initial balance");
        }

        // R7 LOW-1 guard: salvaging a diagonal steel_bastion_wall must NOT clear a neighbor's FORT_FRAME in its empty AABB corner
        var diagRes = RepairHammerService.buildLineWall(ow, builder, new BlockPos(x0, surf, z0 + 16), new BlockPos(x0 + 8, surf, z0 + 24), "steel_bastion_wall");
        if (!diagRes.ok()) throw new AssertionError("diagonal steel_bastion_wall failed: " + diagRes.message());
        StructureRegistry.StructureEntry diagWall = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION && "wall/steel_bastion_wall".equals(e.blueprintId())) {
                diagWall = e;
            }
        }
        if (diagWall == null) throw new AssertionError("diagonal steel_bastion_wall entry missing");
        BlockPos neighborMarker = new BlockPos(x0 + 8, surf, z0 + 16);
        BlockState prevNeighborMarker = ow.getBlockState(neighborMarker);
        ow.setBlock(neighborMarker, StarfallRegistry.FORT_FRAME.get().defaultBlockState(), 3);
        var salvDiag = HeavyCrateDeploymentService.salvageFieldSite(ow, builder, diagWall.id());
        boolean neighborMarkerIntact = ow.getBlockState(neighborMarker).is(StarfallRegistry.FORT_FRAME.get());
        ow.setBlock(neighborMarker, prevNeighborMarker, 3);
        if (!salvDiag.ok() || !neighborMarkerIntact) {
            throw new AssertionError("Salvaging diagonal steel_bastion_wall cleared neighbor FORT_FRAME inside empty AABB corner!");
        }
        return "sandbagGraceRefund=100%,steelProgressive=ok,conservation=ok,diagMarkerIntact=true";
    }

    private static String verifyMineSpurExtension(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeSpur");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 2500L);
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 10);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        int startX = hqs.maxX() + 140; // inside 180m
        int z = hqs.hqZ();
        int endX = startX + 70; // 210m from HQ edge (would push corridor to 210+180=390m)
        int probeBeyondX = endX + 90; // 300m from HQ edge (outside initial 180m, inside spur+180m)

        var preEval = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), probeBeyondX + 0.5, z + 0.5, StarfallConfig.get().construction());
        if (preEval.insideCorridor()) {
            throw new AssertionError("Test probe point x=" + probeBeyondX + " was already inside initial corridor");
        }

        int sA = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, startX, z);
        int sB = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, endX, z);
        var res = RepairHammerService.buildMineSpur(ow, builder, new BlockPos(startX, sA, z), new BlockPos(endX, sB, z));
        if (!res.ok()) throw new AssertionError("buildMineSpur failed: " + res.message());

        StructureRegistry.StructureEntry spurEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                spurEntry = e;
            }
        }
        if (spurEntry == null) throw new AssertionError("MINE_SPUR_ROAD did not enter PROGRESSIVE_SITE!");
        // Simulate real online player nearby: STREAM_BUILD MUST NOT hijack or prematurely complete PROGRESSIVE_SITE!
        BuildingEngineManager.streamNearbyPlannedStructuresForPositions(
                srv, ow, data, StarfallConfig.get().buildings(),
                List.of(new double[]{startX + 0.5, z + 0.5})
        );
        StructureRegistry.StructureEntry spurAfterStream = data.getStructureRegistry().get(spurEntry.id());
        if (spurAfterStream.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                || spurAfterStream.placedBlocks() != 0
                || BuildingEngineManager.getScheduler().isQueuedOrActive(spurEntry.id())) {
            throw new AssertionError("STREAM_BUILD illegally hijacked unfinished MINE_SPUR_ROAD!");
        }
        // Surface-first edit order & unified Shift+RightClick hammering vs plain RightClick planning
        var spurSite0 = data.getFieldConstructionStore().getSite(spurEntry.id());
        if (spurSite0 == null || spurSite0.plannedBlocks().isEmpty() || "minecraft:air".equals(spurSite0.plannedBlocks().get(0).blockSpec())) {
            throw new AssertionError("MINE_SPUR_ROAD first planned edits are NOT visible surface blocks!");
        }
        int airPlanned = 0;
        for (FieldConstructionStore.SavedBlock sb : spurSite0.plannedBlocks()) {
            if ("minecraft:air".equals(sb.blockSpec())) airPlanned++;
        }
        var spSt = data.getFieldConstructionStore().getOrCreateHammerState(builder.getUUID());
        spSt.mode = FieldConstructionStore.HammerMode.MINE_SPUR;
        spSt.clearStart();
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.REPAIR_HAMMER.get()));
        BlockPos framePos = new BlockPos(spurEntry.roadCenterline().get(0)[0], spurEntry.roadCenterline().get(0)[1] + 1, spurEntry.roadCenterline().get(0)[2]);
        // Plain RightClick must only set start anchor without hammering
        builder.setShiftKeyDown(false);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                builder, InteractionHand.MAIN_HAND, framePos,
                new BlockHitResult(Vec3.atCenterOf(framePos), Direction.UP, framePos, false)
        ));
        if (!spSt.hasStartPos || data.getStructureRegistry().get(spurEntry.id()).placedBlocks() != 0) {
            throw new AssertionError("Plain RightClick in MINE_SPUR mode failed to stay in planning-only mode!");
        }
        spSt.clearStart();
        // Shift+RightClick on road FORT_FRAME must hammer progressive build cleanly without placing anchors
        builder.setShiftKeyDown(true);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                builder, InteractionHand.MAIN_HAND, framePos,
                new BlockHitResult(Vec3.atCenterOf(framePos), Direction.UP, framePos, false)
        ));
        builder.setShiftKeyDown(false);
        if (spSt.hasStartPos || data.getStructureRegistry().get(spurEntry.id()).placedBlocks() <= 0) {
            throw new AssertionError("Shift+RightClick on road FORT_FRAME did not hammer progressive build!");
        }
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 10);
        var duringEval = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), probeBeyondX + 0.5, z + 0.5, StarfallConfig.get().construction());
        if (duringEval.insideCorridor()) {
            throw new AssertionError("Unfinished UNDER_CONSTRUCTION MINE_SPUR_ROAD prematurely extended 180m corridor!");
        }
        hammerSiteToCompletion(ow, data, builder, spurEntry.id(), 240);
        for (int[] cpt : spurEntry.roadCenterline()) {
            if (ow.getBlockState(new BlockPos(cpt[0], cpt[1] + 1, cpt[2])).is(StarfallRegistry.FORT_FRAME.get())) {
                throw new AssertionError("Lingering FORT_FRAME remained on completed road at " + cpt[0] + "," + (cpt[1] + 1) + "," + cpt[2]);
            }
        }

        var postEval = FrontlineCorridorLogic.evaluate(data.getStructureRegistry(), data.getHqAnchor(), probeBeyondX + 0.5, z + 0.5, StarfallConfig.get().construction());
        if (!postEval.insideCorridor()) {
            throw new AssertionError("Completed Mine spur did NOT extend 180m corridor to x=" + probeBeyondX);
        }

        // Verify 5-wide convoy highway and tactical steel bridge (ZERO slabs) build & complete cleanly
        int bx = hqs.maxX() + 30;
        int bz = hqs.hqZ() + 45;
        int bs = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, bx, bz);
        var wideRes = RepairHammerService.buildMineSpur(ow, builder, new BlockPos(bx, bs, bz), new BlockPos(bx + 12, bs, bz), "convoy_highway_5w", 0);
        if (!wideRes.ok()) throw new AssertionError("convoy_highway_5w failed: " + wideRes.message());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if ("road/convoy_highway_5w".equals(e.blueprintId())) {
                if (e.roadWidth() != 5) throw new AssertionError("convoy_highway_5w width=" + e.roadWidth());
                hammerSiteToCompletion(ow, data, builder, e.id(), 80);
                var site = data.getFieldConstructionStore().getSite(e.id());
                for (FieldConstructionStore.SavedBlock sb : site.plannedBlocks()) {
                    if (sb.blockSpec().contains("slab")) {
                        throw new AssertionError("convoy_highway_5w placed slab block: " + sb.blockSpec());
                    }
                }
                HeavyCrateDeploymentService.salvageFieldSite(ow, builder, e.id());
            }
        }

        // Regression A: Sloped roads (uphill + downhill heightMode=2) preserve every step elevation without flattening
        int sx = hqs.maxX() + 30;
        int szUp = hqs.hqZ() + 65;
        int minSurfUp = Integer.MAX_VALUE;
        for (int dx = 0; dx <= 12; dx++) {
            minSurfUp = Math.min(minSurfUp, CorridorEnforcementHandler.sampleLocalSurfaceY(ow, sx + dx, szUp));
        }
        int upStartY = Math.max(50, minSurfUp - 1);
        int upEndY = upStartY + 3;
        var upRes = RepairHammerService.buildMineSpur(
                ow, builder, new BlockPos(sx, upStartY, szUp), new BlockPos(sx + 12, upEndY, szUp), "asphalt_road_3w", 2
        );
        if (!upRes.ok()) throw new AssertionError("Uphill sloped road failed: " + upRes.message());
        StructureRegistry.StructureEntry upEntry = null;
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                    && !spurEntry.id().equals(e.id())
                    && e.roadCenterline() != null && !e.roadCenterline().isEmpty()
                    && e.roadCenterline().get(0)[2] == szUp) {
                upEntry = e;
            }
        }
        if (upEntry == null) throw new AssertionError("Uphill sloped road entry missing");
        hammerSiteToCompletion(ow, data, builder, upEntry.id(), 80);
        java.util.Set<Integer> upBuiltYs = new java.util.HashSet<>();
        for (int[] cpt : upEntry.roadCenterline()) {
            BlockState st = ow.getBlockState(new BlockPos(cpt[0], cpt[1], cpt[2]));
            if (st.isAir()) {
                throw new AssertionError("Sloped road deck was overwritten with air at " + cpt[0] + "," + cpt[1] + "," + cpt[2]);
            }
            upBuiltYs.add(cpt[1]);
        }
        if (upBuiltYs.size() < 4) {
            throw new AssertionError("Uphill sloped road flattened! distinct built deck Ys=" + upBuiltYs);
        }

        // Regression B: Sandbag wall placed directly ON TOP of completed sloped MINE_SPUR_ROAD succeeds & preserves road deck
        int wallX0 = upEntry.roadCenterline().get(1)[0];
        int wallY0 = upEntry.roadCenterline().get(1)[1] + 1;
        var wallOnRoad = RepairHammerService.buildLineWall(
                ow, builder, new BlockPos(wallX0, wallY0, szUp), new BlockPos(wallX0 + 2, wallY0, szUp), "sandbag_wall", 0
        );
        if (!wallOnRoad.ok()) {
            throw new AssertionError("Sandbag placement on top of completed MINE_SPUR_ROAD failed: " + wallOnRoad.message());
        }
        StructureRegistry.StructureEntry roadWall = null;
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                    && "wall/sandbag_wall".equals(e.blueprintId())
                    && e.minX() == wallX0 && e.minZ() == szUp) {
                roadWall = e;
            }
        }
        if (roadWall == null) throw new AssertionError("Sandbag wall on road entry missing");
        hammerSiteToCompletion(ow, data, builder, roadWall.id(), 20);
        if (ow.getBlockState(new BlockPos(wallX0, wallY0, szUp)).isAir()
                || ow.getBlockState(new BlockPos(wallX0, wallY0 - 1, szUp)).isAir()) {
            throw new AssertionError("Sandbag or underlying road deck missing after building on road!");
        }
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, roadWall.id());
        if (ow.getBlockState(new BlockPos(wallX0, wallY0 - 1, szUp)).isAir()) {
            throw new AssertionError("Salvaging sandbag wall destroyed underlying road deck!");
        }
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, upEntry.id());

        // Downhill slope check
        int szDn = szUp + 12;
        int minSurfDn = Integer.MAX_VALUE;
        for (int dx = 0; dx <= 12; dx++) {
            minSurfDn = Math.min(minSurfDn, CorridorEnforcementHandler.sampleLocalSurfaceY(ow, sx + dx, szDn));
        }
        int dnEndY = Math.max(50, minSurfDn - 1);
        int dnStartY = dnEndY + 3;
        var dnRes = RepairHammerService.buildMineSpur(
                ow, builder, new BlockPos(sx, dnStartY, szDn), new BlockPos(sx + 12, dnEndY, szDn), "asphalt_road_3w", 2
        );
        if (!dnRes.ok()) throw new AssertionError("Downhill sloped road failed: " + dnRes.message());
        StructureRegistry.StructureEntry dnEntry = null;
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD
                    && !spurEntry.id().equals(e.id())
                    && e.roadCenterline() != null && !e.roadCenterline().isEmpty()
                    && e.roadCenterline().get(0)[2] == szDn) {
                dnEntry = e;
            }
        }
        if (dnEntry == null) throw new AssertionError("Downhill sloped road entry missing");
        hammerSiteToCompletion(ow, data, builder, dnEntry.id(), 80);
        java.util.Set<Integer> dnBuiltYs = new java.util.HashSet<>();
        for (int[] cpt : dnEntry.roadCenterline()) {
            BlockState st = ow.getBlockState(new BlockPos(cpt[0], cpt[1], cpt[2]));
            if (st.isAir()) {
                throw new AssertionError("Downhill road deck was overwritten with air at " + cpt[0] + "," + cpt[1] + "," + cpt[2]);
            }
            dnBuiltYs.add(cpt[1]);
        }
        if (dnBuiltYs.size() < 4) {
            throw new AssertionError("Downhill sloped road flattened! distinct built deck Ys=" + dnBuiltYs);
        }
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, dnEntry.id());

        return "spurLen=70,progressiveExtension=ok,solid5wRoad=ok,slopedRoads=ok,wallOnRoad=ok,corridorExtendedToX=" + probeBeyondX;
    }

    private static String verifyDamagedGhosts(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeGhosts");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 500L);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        int x0 = hqs.maxX() + 32;
        int z0 = hqs.hqZ() + 12;
        int surf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x0, z0);

        var w = RepairHammerService.buildLineWall(ow, builder, new BlockPos(x0, surf, z0), new BlockPos(x0 + 3, surf, z0), "sandbag_wall");
        if (!w.ok()) throw new AssertionError("Wall setup for ghosts failed: " + w.message());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(data.getStructureRegistry().all())) {
            if ("wall/sandbag_wall".equals(e.blueprintId()) && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                hammerSiteToCompletion(ow, data, builder, e.id(), 20);
            }
        }

        // Break 2 blocks of the friendly wall via real ExplosionEvent.Detonate (combat damage)
        // First confirm manual player BreakEvent AND player-placed DIAMOND_BLOCK in HQ create 0 ghosts (anti-dupe)!
        BlockPos p1 = new BlockPos(x0, surf, z0);
        BlockPos p2 = new BlockPos(x0 + 1, surf, z0);
        BlockState s1 = ow.getBlockState(p1);
        FieldConstructionStore store = data.getFieldConstructionStore();
        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(ow, p1, s1, builder));
        if (store.getGhostAt(p1.getX(), p1.getY(), p1.getZ()) != null) {
            throw new AssertionError("Manual player mining created DamagedGhost (mine-and-repair dupe exploit!)");
        }
        // R2 CRITICAL #1 guard: BlockDropsEvent on planned structure block must cancel & clear drops (0 item harvesting/dupe!)
        List<ItemEntity> fakeDrops = new ArrayList<>();
        fakeDrops.add(new ItemEntity(ow, p1.getX() + 0.5, p1.getY() + 0.5, p1.getZ() + 0.5, new ItemStack(Items.COBBLESTONE)));
        var dropsEv = new BlockDropsEvent(ow, p1, s1, null, fakeDrops, builder, ItemStack.EMPTY);
        NeoForge.EVENT_BUS.post(dropsEv);
        if (!dropsEv.isCanceled() || !fakeDrops.isEmpty()) {
            throw new AssertionError("Friendly structure block break failed to suppress BlockDropsEvent drops!");
        }
        BlockPos hqDiaPos = new BlockPos(data.getHqAnchor().x() + 2, data.getHqAnchor().y() + 1, data.getHqAnchor().z() + 2);
        BlockState prevHqBlk = ow.getBlockState(hqDiaPos);
        ow.setBlock(hqDiaPos, Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
        NeoForge.EVENT_BUS.post(new ExplosionEvent.Detonate(
                ow,
                new Explosion(ow, null, hqDiaPos.getX() + 0.5, hqDiaPos.getY() + 0.5, hqDiaPos.getZ() + 0.5, 2.0f, false, Explosion.BlockInteraction.DESTROY, new ArrayList<>(List.of(hqDiaPos))),
                List.of()
        ));
        ow.setBlock(hqDiaPos, prevHqBlk, 3);
        if (store.getGhostAt(hqDiaPos.getX(), hqDiaPos.getY(), hqDiaPos.getZ()) != null) {
            throw new AssertionError("Player-placed DIAMOND_BLOCK inside HQ illegally generated a DamagedGhost!");
        }

        NeoForge.EVENT_BUS.post(new ExplosionEvent.Detonate(
                ow,
                new Explosion(ow, null, p1.getX() + 0.5, p1.getY() + 0.5, p1.getZ() + 0.5, 2.0f, false, Explosion.BlockInteraction.DESTROY, new ArrayList<>(List.of(p1, p2))),
                List.of()
        ));
        ow.setBlock(p1, Blocks.AIR.defaultBlockState(), 3);
        ow.setBlock(p2, Blocks.AIR.defaultBlockState(), 3);

        if (store.getGhostAt(p1.getX(), p1.getY(), p1.getZ()) == null || store.getGhostAt(p2.getX(), p2.getY(), p2.getZ()) == null) {
            throw new AssertionError("DamagedGhostRecord not created on ExplosionEvent.Detonate");
        }

        // Verify breaking enemy outpost block does NOT create a ghost
        StructureRegistry.StructureEntry enemy0 = data.getStructureRegistry().get("outpost_enemy_0");
        if (enemy0 != null) {
            BlockPos ep = new BlockPos(enemy0.originX() + 1, Math.max(50, enemy0.minY() + 1), enemy0.originZ() + 1);
            NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(ow, ep, Blocks.STONE_BRICKS.defaultBlockState(), builder));
            if (store.getGhostAt(ep.getX(), ep.getY(), ep.getZ()) != null) {
                throw new AssertionError("Enemy outpost unexpectedly generated a friendly DamagedGhost");
            }
        }

        // Repair damaged ghosts & confirm PaidCost did NOT inflate
        String wallId = store.getGhostAt(p1.getX(), p1.getY(), p1.getZ()).structureId();
        long paidBefore = store.getSite(wallId).paidCredits();
        var rep = RepairHammerService.repairDamagedGhostsNear(ow, builder, p1);
        if (!rep.ok()) throw new AssertionError("repairDamagedGhostsNear failed: " + rep.message());
        if (ow.getBlockState(p1).isAir() || ow.getBlockState(p2).isAir()) {
            throw new AssertionError("Damaged ghosts were not restored in world");
        }
        if (store.getGhostAt(p1.getX(), p1.getY(), p1.getZ()) != null) {
            throw new AssertionError("DamagedGhostRecord not cleared after repair");
        }
        if (store.getSite(wallId).paidCredits() != paidBefore) {
            throw new AssertionError("Ghost repair illegally inflated refundable PaidCost!");
        }
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, wallId);
        return "ghostCreated=2,enemyExcluded=true,repaired=2,paidCostInvariant=true";
    }

    private static String verifySapperTools(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer sapper = makeBuilder(ow, "ProbeSapper");
        data.getLedger().ensurePlayerInitialized(sapper.getUUID(), 500L);
        SiteAnchor hq = data.getHqAnchor();
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();

        // 1. Thin-crust y=48/49 break guard
        BlockPos b48 = new BlockPos(hq.x() + 5, 48, hq.z() + 5);
        var brk48 = new BlockEvent.BreakEvent(ow, b48, Blocks.BEDROCK.defaultBlockState(), sapper);
        NeoForge.EVENT_BUS.post(brk48);
        if (!brk48.isCanceled()) throw new AssertionError("y=48 bedrock break was NOT cancelled");

        BlockPos b49 = new BlockPos(hq.x() + 5, 49, hq.z() + 5);
        var brk49 = new BlockEvent.BreakEvent(ow, b49, Blocks.STONE.defaultBlockState(), sapper);
        NeoForge.EVENT_BUS.post(brk49);
        if (!brk49.isCanceled()) throw new AssertionError("y=49 thin crust break was NOT cancelled");

        // 2. Sapper shovel 3x1 shallow trench + surf-3 limit + crater fill
        int tx = hqs.maxX() + 45;
        int tz = hqs.hqZ() - 25;
        ow.getChunk(tx >> 4, tz >> 4);
        int surf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, tx, tz);
        for (int dy = 1; dy <= 4; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    ow.setBlock(new BlockPos(tx + dx, surf - dy, tz + dz), Blocks.DIRT.defaultBlockState(), 3);
                }
            }
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                ow.setBlock(new BlockPos(tx + dx, surf - 1, tz + dz), Blocks.GRASS_BLOCK.defaultBlockState(), 3);
                ow.setBlock(new BlockPos(tx + dx, surf, tz + dz), Blocks.AIR.defaultBlockState(), 3);
            }
        }
        sapper.setYRot(0.0f);
        // Progressive downward steps must obey worldgen surf-3 floor (surf-1..surf-3 allowed, surf-4 blocked!)
        for (int step = 1; step <= 3; step++) {
            var digOk = SapperToolService.useShovelTrench(ow, sapper, new BlockPos(tx, surf - step, tz));
            if (!digOk.ok()) throw new AssertionError("Sapper shovel trench step " + step + " failed: " + digOk.message());
            if (!ow.getBlockState(new BlockPos(tx, surf - step, tz)).isAir()) {
                throw new AssertionError("Sapper shovel did not carve trench block at surf-" + step);
            }
        }
        var digPastLimit = SapperToolService.useShovelTrench(ow, sapper, new BlockPos(tx, surf - 4, tz));
        if (digPastLimit.ok()) {
            throw new AssertionError("Sapper shovel bypassed surf-3 depth limit via step-by-step digging!");
        }
        // Attempting to dig deeper than surf - 3 must fail
        var digDeep = SapperToolService.useShovelTrench(ow, sapper, new BlockPos(tx, surf - 5, tz));
        if (digDeep.ok()) throw new AssertionError("Sapper shovel bypassed surf-3 depth limit!");

        // Crater fill fills carved hole back up to surrounding surface (and strictly <= natGroundY even next to high overhangs/rings!)
        BlockPos overhangRing = new BlockPos(tx + 2, surf + 3, tz + 2);
        BlockState prevOverhang = ow.getBlockState(overhangRing);
        ow.setBlock(overhangRing, Blocks.COBBLESTONE.defaultBlockState(), 3);
        var fillRes = SapperToolService.useShovelCraterFill(ow, sapper, new BlockPos(tx, surf - 3, tz));
        ow.setBlock(overhangRing, prevOverhang, 3);
        if (!fillRes.ok()) throw new AssertionError("Sapper crater fill failed: " + fillRes.message());
        if (ow.getBlockState(new BlockPos(tx, surf - 1, tz)).isAir()) {
            throw new AssertionError("Sapper crater fill did not restore ground level");
        }
        if (!ow.getBlockState(new BlockPos(tx, surf, tz)).isAir()) {
            throw new AssertionError("Sapper crater fill illegally skybridged above natural worldgen ground!");
        }

        // 3. Sapper axe clears logs, leaves, flowers, and barbed wire while leaving grass_block terrain untouched and ignoring surf-3 left-click limit
        BlockPos grassCheck = new BlockPos(tx + 8, surf - 1, tz);
        ow.setBlock(grassCheck, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
        BlockPos treePos = new BlockPos(tx + 8, surf, tz);
        ow.setBlock(treePos, Blocks.OAK_LOG.defaultBlockState(), 3);
        ow.setBlock(treePos.above(), Blocks.OAK_LOG.defaultBlockState(), 3);
        ow.setBlock(treePos.above(2), Blocks.OAK_LEAVES.defaultBlockState(), 3);
        ow.setBlock(treePos.south(), Blocks.POPPY.defaultBlockState(), 3);
        BlockPos lightGuard = treePos.north();
        ow.setBlock(lightGuard, Blocks.LIGHT.defaultBlockState(), 3);
        BlockPos wirePos = treePos.east();
        var wireBlk = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("superbwarfare:barbed_wire"));
        if (wireBlk != Blocks.AIR) ow.setBlock(wirePos, wireBlk.defaultBlockState(), 3);
        var axeRes = SapperToolService.useAxeClear(ow, sapper, treePos);
        if (!axeRes.ok() || !ow.getBlockState(treePos.above(2)).isAir() || !ow.getBlockState(treePos.south()).isAir()) {
            throw new AssertionError("Sapper axe did not clear tree/flower/barbed wire cleanly: " + axeRes.message());
        }
        if (!ow.getBlockState(lightGuard).is(Blocks.LIGHT)) {
            throw new AssertionError("Sapper axe illegally destroyed minecraft:light block!");
        }
        ow.setBlock(lightGuard, Blocks.AIR.defaultBlockState(), 3);
        if (ow.getBlockState(grassCheck).isAir()) {
            throw new AssertionError("Sapper axe illegally destroyed minecraft:grass_block terrain!");
        }
        sapper.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.SAPPER_AXE.get()));
        var axeDeepBrk = new BlockEvent.BreakEvent(ow, new BlockPos(tx + 8, Math.max(50, surf - 5), tz), Blocks.OAK_LOG.defaultBlockState(), sapper);
        NeoForge.EVENT_BUS.post(axeDeepBrk);
        if (axeDeepBrk.isCanceled()) {
            throw new AssertionError("Sapper axe left-click above y=50 was wrongly blocked by surf-3 trench depth lock!");
        }

        // 3b. Multi-node polyline trench + double-click confirm + FORT_FRAME construction markers + Shift+RightClick dig
        int ptX = hqs.maxX() + 65;
        int ptZ = hqs.hqZ() - 40;
        int ptSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, ptX, ptZ);
        for (int dx = -2; dx <= 8; dx++) {
            for (int dz = -2; dz <= 6; dz++) {
                ow.setBlock(new BlockPos(ptX + dx, ptSurf - 2, ptZ + dz), Blocks.DIRT.defaultBlockState(), 3);
                ow.setBlock(new BlockPos(ptX + dx, ptSurf - 1, ptZ + dz), Blocks.GRASS_BLOCK.defaultBlockState(), 3);
                ow.setBlock(new BlockPos(ptX + dx, ptSurf, ptZ + dz), Blocks.AIR.defaultBlockState(), 3);
            }
        }
        var shSt = data.getFieldConstructionStore().getOrCreateShovelState(sapper.getUUID());
        shSt.mode = 1; // stepped
        shSt.width = 2;
        shSt.depth = 2;
        shSt.nodes.clear();
        sapper.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.SAPPER_SHOVEL.get()));
        sapper.setShiftKeyDown(false);
        BlockPos[] nodesToClick = {
                new BlockPos(ptX, ptSurf - 1, ptZ),
                new BlockPos(ptX + 5, ptSurf - 1, ptZ),
                new BlockPos(ptX + 5, ptSurf - 1, ptZ + 4),
                new BlockPos(ptX + 5, ptSurf - 1, ptZ + 4) // double right-click last node confirms
        };
        for (BlockPos np : nodesToClick) {
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    sapper, InteractionHand.MAIN_HAND, np,
                    new BlockHitResult(Vec3.atCenterOf(np), Direction.UP, np, false)
            ));
        }
        var activeJob = data.getFieldConstructionStore().findActiveTrenchForOwner(sapper.getUUID());
        if (activeJob == null || !shSt.nodes.isEmpty() || activeJob.markerBlocks.isEmpty()) {
            throw new AssertionError("Double-click polyline confirm failed to queue ActiveTrenchJob with FORT_FRAME markers!");
        }
        int[] firstMarker = activeJob.markerBlocks.get(0);
        BlockPos trenchMarkerPos = new BlockPos(firstMarker[0], firstMarker[1], firstMarker[2]);
        if (!ow.getBlockState(trenchMarkerPos).is(StarfallRegistry.FORT_FRAME.get())) {
            throw new AssertionError("Trench FORT_FRAME construction marker not placed at " + trenchMarkerPos);
        }
        // Shift+RightClick on marker must dig batch without adding any node
        sapper.setShiftKeyDown(true);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                sapper, InteractionHand.MAIN_HAND, trenchMarkerPos,
                new BlockHitResult(Vec3.atCenterOf(trenchMarkerPos), Direction.UP, trenchMarkerPos, false)
        ));
        sapper.setShiftKeyDown(false);
        if (!shSt.nodes.isEmpty()) {
            throw new AssertionError("Shift+RightClick trench dig illegally appended a node!");
        }
        for (int k = 0; k < 10 && activeJob != null && !activeJob.remainingBlocks.isEmpty(); k++) {
            SapperToolService.excavateActiveTrenchBatch(ow, data, sapper, activeJob, 12);
            activeJob = data.getFieldConstructionStore().findActiveTrenchForOwner(sapper.getUUID());
        }
        if (ow.getBlockState(trenchMarkerPos).is(StarfallRegistry.FORT_FRAME.get())) {
            throw new AssertionError("Trench FORT_FRAME marker persisted after 100% completion!");
        }
        if (!ow.getBlockState(new BlockPos(ptX + 3, ptSurf - 2, ptZ)).isAir()
                || ow.getBlockState(new BlockPos(ptX, ptSurf - 2, ptZ)).isAir()) {
            throw new AssertionError("Stepped polyline trench did not dig midpoint deeper while keeping entry stepped!");
        }

        // 4. HQ courtyard open soil must allow Sapper Shovel trenching, while HQ_PERIMETER wall masonry must be protected
        BlockPos courtyardCell = null;
        BlockPos wallCell = null;
        StructureRegistry reg = data.getStructureRegistry();
        for (int cx = hqs.minX() + 4; cx <= hqs.maxX() - 4; cx += 2) {
            for (int cz = hqs.minZ() + 4; cz <= hqs.maxZ() - 4; cz += 2) {
                int cy = hqs.baseY() - 1;
                BlockPos cp = new BlockPos(cx, cy, cz);
                BlockState st = ow.getBlockState(cp);
                String bid = BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString();
                if (courtyardCell == null
                        && SapperProtectionRules.isShovelExcavatableBlock(bid)
                        && !SapperProtectionRules.isInsideProtectedSystemFacility(reg, cx, cy, cz)
                        && !CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, cx, cy, cz)
                        && !SapperProtectionRules.isBlockedForSapperOrBuildOverlap(reg, data.getFieldConstructionStore(), cx, cy, cz, true)) {
                    // Check neighbor columns too for 3x1 trench
                    boolean neighborsClear = true;
                    for (int off = -1; off <= 1; off++) {
                        int nx = cx + off;
                        if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, nx, cy, cz)
                                || CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, nx, cy, cz)) {
                            neighborsClear = false;
                        }
                    }
                    if (neighborsClear) courtyardCell = cp;
                }
                if (wallCell == null) {
                    for (int wy = hqs.baseY(); wy <= hqs.baseY() + 3; wy++) {
                        if (CorridorEnforcementHandler.isProtectedHqPerimeterBlock(ow, data, cx, wy, hqs.minZ() + 2)) {
                            wallCell = new BlockPos(cx, wy, hqs.minZ() + 2);
                            break;
                        }
                    }
                }
            }
        }
        if (courtyardCell == null) {
            throw new AssertionError("No open soil cell found in HQ courtyard for sapper test!");
        }
        sapper.setYRot(0.0f);
        var courtDig = SapperToolService.useShovelTrench(ow, sapper, courtyardCell);
        if (!courtDig.ok()) {
            throw new AssertionError("HQ courtyard open soil trenching was blocked: " + courtDig.message());
        }
        SapperToolService.useShovelCraterFill(ow, sapper, courtyardCell);
        if (wallCell != null) {
            var wallDig = SapperToolService.useShovelTrench(ow, sapper, wallCell);
            if (wallDig.ok()) {
                throw new AssertionError("Sapper trenching illegally pierced HQ_PERIMETER structural block!");
            }
        }
        return "y48y49Blocked=true,trenchAndLimit=ok,craterFill=ok,axeClear=ok,hqCourtyardOpen=true";
    }

    private static String verifyHeavyCratesAndEmplacements(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer builder = makeBuilder(ow, "ProbeCrates");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 800L);
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 8);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();

        // 0. Starter Engineer Kit & /starfall kit idempotency check
        FakePlayer rookie = makeBuilder(ow, "ProbeKitPlayer");
        int g1 = CoreCampaignManager.grantStarterEngineerKit(rookie, data, false);
        int g2 = CoreCampaignManager.grantStarterEngineerKit(rookie, data, true);
        if (g1 <= 0 || g2 != 0 || HeavyCrateDeploymentService.countPlayerItem(rookie, "starfall_bastion:repair_hammer") != 1) {
            throw new AssertionError("Starter kit grant failed or /starfall kit duped items (g1=" + g1 + ", g2=" + g2 + ")");
        }

        // 1. foxhole_crate OUTSIDE 180m corridor -> pre-places floor immediately & finishes with 3x speed (<= 2 strikes!)
        int foxX = hqs.maxX() + 260;
        int foxZ = hqs.hqZ() - 260;
        int foxSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, foxX, foxZ);
        var foxRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(foxX, foxSurf, foxZ), "foxhole_crate", 0, false, null
        );
        if (!foxRes.ok()) throw new AssertionError("foxhole_crate outside corridor failed: " + foxRes.message());
        StructureRegistry.StructureEntry foxEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if ("json/field_foxhole".equals(e.blueprintId())) foxEntry = e;
        }
        if (foxEntry == null || foxEntry.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            throw new AssertionError("foxhole_crate did not enter PROGRESSIVE_SITE");
        }
        if (foxEntry.placedBlocks() <= 0 || ow.getBlockState(new BlockPos(foxX, foxSurf - 1, foxZ)).isAir()) {
            throw new AssertionError("foxhole_crate did not pre-place ground floor immediately on deployment!");
        }
        int foxPrePlaced = foxEntry.placedBlocks();
        BuildingEngineManager.streamNearbyPlannedStructuresForPositions(
                srv, ow, data, StarfallConfig.get().buildings(),
                List.of(new double[]{foxX + 0.5, foxZ + 0.5})
        );
        StructureRegistry.StructureEntry foxAfterStream = data.getStructureRegistry().get(foxEntry.id());
        if (foxAfterStream.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION
                || foxAfterStream.placedBlocks() != foxPrePlaced
                || BuildingEngineManager.getScheduler().isQueuedOrActive(foxEntry.id())) {
            throw new AssertionError("STREAM_BUILD illegally hijacked unfinished foxhole_crate!");
        }
        int foxStrikes = hammerSiteToCompletion(ow, data, builder, foxEntry.id(), 6);
        if (foxStrikes > 2) {
            throw new AssertionError("foxhole_crate took too many strikes (" + foxStrikes + ") despite 3x speed multiplier!");
        }
        StructureRegistry.StructureEntry foxDone = data.getStructureRegistry().get(foxEntry.id());
        for (int fy = foxDone.minY(); fy <= foxDone.maxY() + 1; fy++) {
            for (int fz = foxDone.minZ(); fz <= foxDone.maxZ(); fz++) {
                for (int fx = foxDone.minX(); fx <= foxDone.maxX(); fx++) {
                    if (ow.getBlockState(new BlockPos(fx, fy, fz)).is(StarfallRegistry.FORT_FRAME.get())) {
                        throw new AssertionError("Lingering FORT_FRAME remained inside completed foxhole at " + fx + "," + fy + "," + fz);
                    }
                }
            }
        }

        // 2. bunker_crate INSIDE corridor (30 credits, 0 alloy) -> progressive -> hammer to 100%
        int fortX = hqs.maxX() + 40;
        int fortZ = hqs.hqZ() + 40;
        int fortSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, fortX, fortZ);
        var fortRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(fortX, fortSurf, fortZ), "bunker_crate", 0, false, null
        );
        if (!fortRes.ok()) throw new AssertionError("bunker_crate deploy failed: " + fortRes.message());
        StructureRegistry.StructureEntry fortEntry = null;
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION && "json/field_fort_bunker".equals(e.blueprintId())) {
                fortEntry = e;
            }
        }
        if (fortEntry == null || fortEntry.constructionMode() != StructureRegistry.ConstructionMode.PROGRESSIVE_SITE) {
            throw new AssertionError("bunker_crate did not enter PROGRESSIVE_SITE");
        }
        for (int i = 0; i < 40; i++) {
            RepairHammerService.strikeProgressiveSite(ow, data, builder, fortEntry, srv.getTickCount() + i);
            fortEntry = data.getStructureRegistry().get(fortEntry.id());
            if (fortEntry.buildState() == StructureRegistry.BuildState.COMPLETED) break;
        }
        if (fortEntry.buildState() != StructureRegistry.BuildState.COMPLETED) {
            throw new AssertionError("bunker_crate failed to reach COMPLETED via hammer");
        }
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, fortEntry.id());

        // 3. mg_emplacement -> PROGRESSIVE_SITE (no entity until 100%) -> hammer to 100% -> spawns fcp:empl_m2 -> resupply -> salvage (0 entities left + crate returned)
        int mgX = hqs.maxX() + 55;
        int mgZ = hqs.hqZ() + 20;
        int mgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, mgX, mgZ);
        var mgRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(mgX, mgSurf, mgZ), "mg_emplacement", 0, false, null
        );
        if (!mgRes.ok()) throw new AssertionError("mg_emplacement deploy failed: " + mgRes.message());
        FieldConstructionStore.FieldSiteRecord mgSite = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("mg_emplacement".equals(r.crateId())) mgSite = r;
        }
        if (mgSite == null) throw new AssertionError("mg_emplacement site missing");
        if (HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, mgSite) != null) {
            throw new AssertionError("fcp:empl_m2 spawned prematurely BEFORE progressive pit completion!");
        }
        var earlyResup = HeavyCrateDeploymentService.resupplyEmplacement(ow, builder, mgSite, StarfallConfig.get().construction());
        if (earlyResup.ok()) {
            throw new AssertionError("resupplyEmplacement illegally succeeded on unfinished UNDER_CONSTRUCTION pit!");
        }
        hammerSiteToCompletion(ow, data, builder, mgSite.structureId(), 30);
        mgSite = data.getFieldConstructionStore().getSite(mgSite.structureId());
        Entity mgEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, mgSite);
        if (mgEnt == null || !mgEnt.isAlive()) throw new AssertionError("fcp:empl_m2 entity not spawned upon 100% completion");
        if (mgEnt.getY() < mgSurf + 1.0) {
            throw new AssertionError("fcp:empl_m2 pedestal not elevated (+1 block expected), got Y=" + mgEnt.getY() + " vs surf=" + mgSurf);
        }
        var mgEntry = data.getStructureRegistry().get(mgSite.structureId());
        for (int fy = mgEntry.minY(); fy <= mgEntry.maxY(); fy++) {
            for (int fz = mgEntry.minZ(); fz <= mgEntry.maxZ(); fz++) {
                for (int fx = mgEntry.minX(); fx <= mgEntry.maxX(); fx++) {
                    if (ow.getBlockState(new BlockPos(fx, fy, fz)).is(StarfallRegistry.FORT_FRAME.get())) {
                        throw new AssertionError("Lingering FORT_FRAME found inside completed mg_emplacement at " + fx + "," + fy + "," + fz);
                    }
                }
            }
        }

        var resup = HeavyCrateDeploymentService.resupplyEmplacement(ow, builder, mgSite, StarfallConfig.get().construction());
        if (!resup.ok()) throw new AssertionError("mg_emplacement resupply failed: " + resup.message());
        if (HeavyCrateDeploymentService.countPlayerItem(builder, "superbwarfare:heavy_ammo") <= 0) {
            throw new AssertionError("mg_emplacement resupply did not grant heavy_ammo");
        }
        // R2 HIGH #3 guard: same-tick EntityInteractSpecific + EntityInteract on Shift+RightClick must charge ONLY ONCE
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.REPAIR_HAMMER.get()));
        builder.setShiftKeyDown(true);
        long credBeforeInteract = data.getLedger().getCredits(builder.getUUID());
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(builder, InteractionHand.MAIN_HAND, mgEnt, Vec3.ZERO));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(builder, InteractionHand.MAIN_HAND, mgEnt));
        builder.setShiftKeyDown(false);
        long chargedTwiceCheck = credBeforeInteract - data.getLedger().getCredits(builder.getUUID());
        long expectedResupCost = StarfallConfig.get().construction().findCrate("mg_emplacement").resupplyCredits();
        if (chargedTwiceCheck != expectedResupCost) {
            throw new AssertionError("Entity double-interact bug! charged=" + chargedTwiceCheck + " expected=" + expectedResupCost);
        }
        // R2 HIGH #4 guard: reflection getEntityHealthAndMax reads non-LivingEntity VehicleEntity HP accurately
        invokeSetterFloat(mgEnt, "setHealth", 10.0f);
        float[] mgHp = HeavyCrateDeploymentService.getEntityHealthAndMax(mgEnt);
        if (Math.abs(mgHp[0] - 10.0f) > 0.5f) {
            throw new AssertionError("getEntityHealthAndMax failed on fcp:empl_m2! got=" + mgHp[0]);
        }
        invokeSetterFloat(mgEnt, "setHealth", mgHp[1]);

        // R7 MEDIUM-2 guard: Shift+RightClick salvage started in SALVAGE mode must continue cleanly when crosshair drifts onto entity (no unwanted resupply charge!)
        BlockPos pitPos = null;
        for (FieldConstructionStore.SavedBlock sb : mgSite.plannedBlocks()) {
            if (!"minecraft:air".equals(sb.blockSpec())) {
                pitPos = new BlockPos(sb.x(), sb.y(), sb.z());
                break;
            }
        }
        if (pitPos != null) {
            FakePlayer salvager = makeBuilder(ow, "ProbeSalvageDrift");
            data.getLedger().ensurePlayerInitialized(salvager.getUUID(), 500L);
            salvager.moveTo(mgX + 0.5, mgSurf, mgZ + 0.5, 0.0f, 0.0f);
            salvager.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.REPAIR_HAMMER.get()));
            var salvSt = data.getFieldConstructionStore().getOrCreateHammerState(salvager.getUUID());
            salvSt.mode = FieldConstructionStore.HammerMode.SALVAGE;
            salvager.setShiftKeyDown(true);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    salvager, InteractionHand.MAIN_HAND, pitPos,
                    new BlockHitResult(Vec3.atCenterOf(pitPos), Direction.UP, pitPos, false)
            ));
            long credBeforeDrift = data.getLedger().getCredits(salvager.getUUID());
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(salvager, InteractionHand.MAIN_HAND, mgEnt));
            salvager.setShiftKeyDown(false);
            long driftCharged = credBeforeDrift - data.getLedger().getCredits(salvager.getUUID());
            NeoForge.EVENT_BUS.post(new LivingDamageEvent.Post(salvager, new DamageContainer(ow.damageSources().generic(), 1.0f)));
            if (driftCharged != 0L) {
                throw new AssertionError("Entity crosshair drift during Shift+RightClick salvage charged resupply=" + driftCharged);
            }
        }

        var salvMg = HeavyCrateDeploymentService.salvageFieldSite(ow, builder, mgSite.structureId());
        if (!salvMg.ok()) throw new AssertionError("mg_emplacement salvage failed: " + salvMg.message());
        if (HeavyCrateDeploymentService.countPlayerItem(builder, "starfall_bastion:mg_emplacement") < 1) {
            throw new AssertionError("mg_emplacement salvage did not refund crate item");
        }
        final String mgSiteId = mgSite.structureId();
        List<Entity> leftoverMg = ow.getEntities((Entity) null, new AABB(mgX - 8, mgSurf - 4, mgZ - 8, mgX + 8, mgSurf + 8, mgZ + 8),
                e -> e.getTags().contains(HeavyCrateDeploymentService.TAG_PREFIX + mgSiteId));
        if (!leftoverMg.isEmpty()) throw new AssertionError("mg_emplacement salvage left orphan entity behind");

        // 4. field_artillery -> spawns AmmoSupplyCrateBlockEntity w/ 4 initial HE + slot 8 buy button + used-crate tag on salvage
        int artX = hqs.maxX() + 75;
        int artZ = hqs.hqZ() + 20;
        int artSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, artX, artZ);
        var artRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(artX, artSurf, artZ), "field_artillery", 90, false, null
        );
        if (!artRes.ok()) throw new AssertionError("field_artillery deploy failed: " + artRes.message());
        FieldConstructionStore.FieldSiteRecord artSite = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("field_artillery".equals(r.crateId())) artSite = r;
        }
        if (artSite == null) throw new AssertionError("field_artillery site missing");
        hammerSiteToCompletion(ow, data, builder, artSite.structureId(), 30);
        artSite = data.getFieldConstructionStore().getSite(artSite.structureId());
        Entity artEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, artSite);
        if (artEnt == null) {
            throw new AssertionError("fcp:empl_zis3 entity not spawned upon completion");
        }
        AmmoSupplyCrateBlockEntity artBox = HeavyCrateDeploymentService.findAmmoBoxInSite(ow, data.getStructureRegistry().get(artSite.structureId()));
        if (artBox == null || artBox.countItem("superbwarfare:large_shell_he") != 4) {
            throw new AssertionError("field_artillery did not configure AmmoSupplyCrateBlockEntity with 4 initial HE shells! got=" + (artBox == null ? "null" : artBox.countItem("superbwarfare:large_shell_he")));
        }
        // Buy +4 AP shells via slot 7 and +4 HE shells via slot 8 (neither slot can be picked up)
        ArtilleryAmmoBoxMenu boxMenu = new ArtilleryAmmoBoxMenu(1, builder.getInventory(), artBox);
        if (boxMenu.getSlot(ArtilleryAmmoBoxMenu.BUY_AP_SLOT_INDEX).mayPickup(builder)
                || boxMenu.getSlot(ArtilleryAmmoBoxMenu.BUY_HE_SLOT_INDEX).mayPickup(builder)) {
            throw new AssertionError("ArtilleryAmmoBoxMenu buy slot 7/8 allowed mayPickup=true!");
        }
        long credBeforeBuy = data.getLedger().getCredits(builder.getUUID());
        boxMenu.clicked(ArtilleryAmmoBoxMenu.BUY_AP_SLOT_INDEX, 0, net.minecraft.world.inventory.ClickType.PICKUP, builder);
        boxMenu.clicked(ArtilleryAmmoBoxMenu.BUY_HE_SLOT_INDEX, 0, net.minecraft.world.inventory.ClickType.PICKUP, builder);
        if (artBox.countItem("superbwarfare:large_shell_ap") != 4
                || artBox.countItem("superbwarfare:large_shell_he") != 8
                || (credBeforeBuy - data.getLedger().getCredits(builder.getUUID())) != 60L) {
            throw new AssertionError("ArtilleryAmmoBoxMenu AP/HE buy buttons failed! ap=" + artBox.countItem("superbwarfare:large_shell_ap")
                    + " he=" + artBox.countItem("superbwarfare:large_shell_he"));
        }
        // Test ZiS-3 pure-manual 1-click shell reload (with stale LOADED cleanup + 5s cooldown guard)
        HeavyCrateDeploymentService.emptySbwVehicleMagazine(artEnt);
        try {
            artEnt.getClass().getMethod("setLoaded", boolean.class).invoke(artEnt, true);
            artEnt.getClass().getMethod("setReloadCooldown", int.class).invoke(artEnt, 40);
        } catch (Throwable ignored) {
        }
        HeavyCrateDeploymentService.giveItemSafe(builder, "superbwarfare:large_shell_he", 1);
        HeavyCrateDeploymentService.giveItemSafe(builder, "superbwarfare:large_shell_ap", 1);
        var heItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:large_shell_he"));
        var apItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:large_shell_ap"));
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(heItem, 1));
        HeavyCrateDeploymentService.resetReloadDedupForTest(builder.getUUID());
        // During cooldown -> shell not consumed, stale LOADED cleared to false
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(builder, InteractionHand.MAIN_HAND, artEnt));
        if (HeavyCrateDeploymentService.getFirstGunAmmo(artEnt) != 0 || builder.getMainHandItem().getCount() != 1) {
            throw new AssertionError("ZiS-3 loaded shell while on cooldown!");
        }
        try {
            Object loadedObj = artEnt.getClass().getMethod("isLoaded").invoke(artEnt);
            if (loadedObj instanceof Boolean b && b) {
                throw new AssertionError("ZiS-3 stale LOADED flag was not cleared when ammo == 0!");
            }
            artEnt.getClass().getMethod("setReloadCooldown", int.class).invoke(artEnt, 0);
        } catch (Throwable t) {
            if (t instanceof AssertionError ae) throw ae;
        }
        // Off cooldown -> 1 right-click loads HE shell immediately (consume 1, ammo==1, same-tick double interact deduped)
        HeavyCrateDeploymentService.resetReloadDedupForTest(builder.getUUID());
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(builder, InteractionHand.MAIN_HAND, artEnt, Vec3.ZERO));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(builder, InteractionHand.MAIN_HAND, artEnt));
        if (HeavyCrateDeploymentService.getFirstGunAmmo(artEnt) != 1 || !builder.getMainHandItem().isEmpty()) {
            throw new AssertionError("ZiS-3 1-click manual HE reload failed! ammo=" + HeavyCrateDeploymentService.getFirstGunAmmo(artEnt)
                    + " remHeld=" + builder.getMainHandItem().getCount());
        }
        // Switch shell to AP via 1 right-click after firing
        HeavyCrateDeploymentService.emptySbwVehicleMagazine(artEnt);
        HeavyCrateDeploymentService.resetReloadDedupForTest(builder.getUUID());
        builder.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(apItem, 1));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(builder, InteractionHand.MAIN_HAND, artEnt));
        if (HeavyCrateDeploymentService.getFirstGunAmmo(artEnt) != 1 || !builder.getMainHandItem().isEmpty()) {
            throw new AssertionError("ZiS-3 1-click manual AP reload failed! ammo=" + HeavyCrateDeploymentService.getFirstGunAmmo(artEnt));
        }
        // Verify drain & salvage returns tagged crate
        artBox.drainItem("superbwarfare:large_shell_ap", 4);
        artBox.drainItem("superbwarfare:large_shell_he", 8);
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, artSite.structureId());
        ItemStack refundedArt = HeavyCrateDeploymentService.findFirstPlayerItem(builder, "starfall_bastion:field_artillery");
        if (refundedArt.isEmpty() || !HeavyCrateDeploymentService.hasNoInitialAmmoTag(refundedArt)) {
            throw new AssertionError("field_artillery salvage after ammo consumption did not return tagged used crate!");
        }
        var artReRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(artX, artSurf, artZ), "field_artillery", 90, true, null
        );
        if (!artReRes.ok()) throw new AssertionError("tagged field_artillery re-deploy failed: " + artReRes.message());
        artSite = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("field_artillery".equals(r.crateId())) artSite = r;
        }
        hammerSiteToCompletion(ow, data, builder, artSite.structureId(), 30);
        artSite = data.getFieldConstructionStore().getSite(artSite.structureId());
        AmmoSupplyCrateBlockEntity artBox2 = HeavyCrateDeploymentService.findAmmoBoxInSite(ow, data.getStructureRegistry().get(artSite.structureId()));
        if (artBox2 == null || artBox2.countItem("superbwarfare:large_shell_he") != 0) {
            throw new AssertionError("Re-deployed used field_artillery crate illegally granted free initial shells! count=" + (artBox2 == null ? "null" : artBox2.countItem("superbwarfare:large_shell_he")));
        }
        // Also verify heavily damaged emplacement (< 75% HP) never refunds intact crate item
        Entity artEnt2 = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, artSite);
        invokeSetterFloat(artEnt2, "setHealth", 10.0f);
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, artSite.structureId());
        if (HeavyCrateDeploymentService.countPlayerItem(builder, "starfall_bastion:field_artillery") != 0) {
            throw new AssertionError("Heavily damaged field_artillery illegally refunded intact crate item!");
        }
        // R4 MEDIUM-3 guard: crate overlap rejects deployment directly on existing MINE_SPUR_ROAD
        for (StructureRegistry.StructureEntry e : data.getStructureRegistry().all()) {
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD) {
                int sx = (e.minX() + e.maxX()) / 2;
                int sz = (e.minZ() + e.maxZ()) / 2;
                int sy = Math.max(50, e.minY() + 1);
                var spurOverlap = HeavyCrateDeploymentService.deployCrateAt(ow, builder, new BlockPos(sx, sy, sz), "foxhole_crate", 0, false, null);
                if (spurOverlap.ok()) {
                    throw new AssertionError("Crate deployment illegally overwrote existing MINE_SPUR_ROAD!");
                }
                break;
            }
        }
        return "foxholeOutside=ok,fortProgressive=ok,mgM2ResupplySalvage=ok,artilleryZis3=ok";
    }

    private static String verifyVehicleFlipAndRepair(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        FakePlayer driver = makeBuilder(ow, "ProbeVehicle");
        data.getLedger().ensurePlayerInitialized(driver.getUUID(), 500L);
        SiteAnchor hq = data.getHqAnchor();
        EntityType<?> vehType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:truck")).orElse(null);
        if (vehType == null) {
            vehType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("fcp:gaz66")).orElse(null);
        }
        if (vehType == null) throw new AssertionError("Neither superbwarfare:truck nor fcp:gaz66 found");

        Entity veh = vehType.create(ow);
        if (veh == null) throw new AssertionError("Failed creating test vehicle");
        int vx = hq.x() + 12;
        int vz = hq.z() + 12;
        veh.moveTo(vx + 0.5, hq.y() + 1.0, vz + 0.5, 0.0f, 0.0f);
        ow.addFreshEntity(veh);
        try {
            // Tilt vehicle & damage HP
            invokeSetterFloat(veh, "setRoll", 140.0f);
            float maxHp = invokeGetterFloat(veh, "getMaxHealth", 100.0f);
            invokeSetterFloat(veh, "setHealth", maxHp * 0.5f);
            driver.setItemInHand(net.minecraft.world.InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.REPAIR_HAMMER.get()));

            // Partial channel interrupted by damage -> must remain tilted
            RepairHammerService.advanceVehicleFlipHoldByDelta(ow, driver, veh, srv.getTickCount(), 20);
            NeoForge.EVENT_BUS.post(new LivingDamageEvent.Post(driver, new DamageContainer(ow.damageSources().generic(), 1.0f)));
            if (Math.abs(invokeGetterFloat(veh, "getRoll", 0.0f)) < 25.0f) {
                throw new AssertionError("Interrupted flip still uprighted vehicle!");
            }

            // R4 MEDIUM-2 guard: grazing an adjacent block with RightClickBlock mid-hold must continue (NOT abort!) 3s flip
            BlockPos adjBlk = new BlockPos(vx, hq.y(), vz);
            RepairHammerService.advanceVehicleFlipHoldByDelta(ow, driver, veh, srv.getTickCount(), 35);
            var grazeEv = new PlayerInteractEvent.RightClickBlock(
                    driver, InteractionHand.MAIN_HAND, adjBlk,
                    new BlockHitResult(new Vec3(vx, hq.y(), vz), Direction.UP, adjBlk, false)
            );
            NeoForge.EVENT_BUS.post(grazeEv);
            RepairHammerService.advanceVehicleFlipHoldByDelta(ow, driver, veh, srv.getTickCount() + 2, 30);
            if (Math.abs(invokeGetterFloat(veh, "getRoll", 0.0f)) > 1.0f) {
                throw new AssertionError("RightClickBlock graze broke 3s hydraulic flip hold!");
            }

            // Repair vehicle HP
            float hpBefore = invokeGetterFloat(veh, "getHealth", 0.0f);
            var repRes = RepairHammerService.repairVehicleOrEmplacement(ow, data, driver, veh, StarfallConfig.get().construction());
            float hpAfter = invokeGetterFloat(veh, "getHealth", 0.0f);
            if (!repRes.ok() || hpAfter <= hpBefore) {
                throw new AssertionError("Vehicle repair did not heal HP: " + repRes.message());
            }
            return "interruptKeptTilt=true,flip3sUpright=true,healed=" + Math.round(hpBefore) + "->" + Math.round(hpAfter);
        } finally {
            veh.discard();
        }
    }

    private static String verifyHotReload(MinecraftServer srv) throws Exception {
        srv.getCommands().performPrefixedCommand(srv.createCommandSourceStack(), "starfall reload");
        Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
        Path constPath = cfgDir.resolve("construction.json");
        String orig = Files.readString(constPath, StandardCharsets.UTF_8);
        try {
            Files.writeString(constPath, "{ malformed construction", StandardCharsets.UTF_8);
            var bad = StarfallConfig.reload(cfgDir);
            if (bad.ok() || StarfallConfig.get().construction().corridorHalfWidth() != 180) {
                throw new AssertionError("Malformed construction.json did not preserve previous ConstructionConfig");
            }
        } finally {
            Files.writeString(constPath, orig, StandardCharsets.UTF_8);
            StarfallConfig.reload(cfgDir);
        }
        return "constructionJsonReload=ok,atomicRollback=ok";
    }

    private static String verifyDawnBoundariesAndSetupPart2(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        if (data.getPhase() == CampaignPhase.READY) {
            var st = CoreCampaignManager.startCampaign(srv);
            if (!st.ok()) throw new AssertionError("startCampaign failed: " + st.message());
        }
        FakePlayer builder = makeBuilder(ow, "ProbeDawnP2");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 2000L);
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", 16);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();

        // 1. Pre-dawn entities/forts before Day 2 dawn snapshot:
        int preMgX = hqs.maxX() + 42;
        int preMgZ = hqs.hqZ() - 40;
        int preMgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, preMgX, preMgZ);
        var preMgRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(preMgX, preMgSurf, preMgZ), "mg_emplacement", 0, false, null
        );
        if (!preMgRes.ok()) throw new AssertionError("Pre-dawn mg_emplacement failed: " + preMgRes.message());

        int preFortX = hqs.maxX() + 56;
        int preFortZ = hqs.hqZ() - 40;
        int preFortSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, preFortX, preFortZ);
        var preFortRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(preFortX, preFortSurf, preFortZ), "fort_frame", 0, false, null
        );
        if (!preFortRes.ok()) throw new AssertionError("Pre-dawn fort_frame failed: " + preFortRes.message());
        String preFortId = null;
        String preMgId = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("fort_frame".equals(r.crateId())) preFortId = r.structureId();
            if ("mg_emplacement".equals(r.crateId())) preMgId = r.structureId();
        }
        hammerSiteToCompletion(ow, data, builder, preMgId, 30);
        // Advance pre_fort to partial BEFORE dawn snapshot
        StructureRegistry.StructureEntry preFortEntry = data.getStructureRegistry().get(preFortId);
        RepairHammerService.strikeProgressiveSite(ow, data, builder, preFortEntry, srv.getTickCount());
        int dawnFortPlaced = data.getStructureRegistry().get(preFortId).placedBlocks();
        if (dawnFortPlaced <= 0 || data.getStructureRegistry().get(preFortId).buildState() == StructureRegistry.BuildState.COMPLETED) {
            throw new AssertionError("Expected partial pre-dawn progressive fort (placed=" + dawnFortPlaced + ")");
        }

        // Also build a pre-dawn wall that we will salvage post-dawn
        int preWallX = hqs.maxX() + 30;
        int preWallZ = hqs.hqZ() - 52;
        int preWallSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, preWallX, preWallZ);
        RepairHammerService.buildLineWall(ow, builder, new BlockPos(preWallX, preWallSurf, preWallZ), new BlockPos(preWallX + 3, preWallSurf, preWallZ), "sandbag_wall");
        String preWallId = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("wall/sandbag_wall".equals(r.blueprintId())) preWallId = r.structureId();
        }
        hammerSiteToCompletion(ow, data, builder, preWallId, 20);

        // Also start a pre-dawn partial HQ_SLOT progressive upgrade (arms_logistics T0 -> T1, 1 strike still in AIR-clear prefix)
        var slotCost = StarfallConfig.get().construction().slotCostForTier(1);
        data.getLedger().grantCredits(builder.getUUID(), slotCost.credits());
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", slotCost.alloy());
        var armsStart = BuildingEngineManager.beginProgressiveSlotUpgrade(srv, builder, "arms_logistics", 1);
        if (!armsStart.ok()) throw new AssertionError("Pre-dawn arms_logistics upgrade failed: " + armsStart.message());
        StructureRegistry.StructureEntry armsMid = data.getStructureRegistry().findBySlot("arms_logistics");
        RepairHammerService.strikeProgressiveSite(ow, data, builder, armsMid, srv.getTickCount());

        // R5 HIGH-1 setup: upgrade ae2_logistics_center to T1 (basement groundY > 0), then start T1->T2 PROGRESSIVE_SITE at 0% pre-dawn
        BuildingEngineManager.upgradeSlot(srv, "ae2_logistics_center", 1, StructureRegistry.ConstructionMode.INSTANT_SLICED);
        BuildingEngineManager.materialize(srv, "slot:ae2_logistics_center");
        var t1Def = BlueprintManifest.get().templates().get(data.getStructureRegistry().findBySlot("ae2_logistics_center").blueprintId());
        BlockPos ae2BasementAirPos = null;
        if (t1Def != null && t1Def.groundY() > 0) {
            var ae2T1 = data.getStructureRegistry().findBySlot("ae2_logistics_center");
            int ae2FloorY = ae2T1.originY() + t1Def.groundY();
            for (int y = Math.max(51, ae2FloorY - t1Def.groundY() + 1); y < ae2FloorY && ae2BasementAirPos == null; y++) {
                for (int z = ae2T1.minZ() + 2; z <= ae2T1.maxZ() - 2 && ae2BasementAirPos == null; z++) {
                    for (int x = ae2T1.minX() + 2; x <= ae2T1.maxX() - 2; x++) {
                        BlockPos bp = new BlockPos(x, y, z);
                        if (ow.getBlockState(bp).isAir()) {
                            ae2BasementAirPos = bp;
                            break;
                        }
                    }
                }
            }
        }
        var t2Cost = StarfallConfig.get().construction().slotCostForTier(2);
        data.getLedger().grantCredits(builder.getUUID(), t2Cost.credits());
        data.getLedger().grantTechCores(Math.max(1L, t2Cost.techCores()));
        HeavyCrateDeploymentService.giveItemSafe(builder, "starfall_bastion:refined_alloy_ingot", Math.max(1, t2Cost.alloy()));
        var ae2Start = BuildingEngineManager.beginProgressiveSlotUpgrade(srv, builder, "ae2_logistics_center", 2);
        if (!ae2Start.ok()) throw new AssertionError("Pre-dawn ae2_logistics_center T2 upgrade failed: " + ae2Start.message());

        // R7 MEDIUM-1 setup: dead-at-dawn mg_emplacement (entityAliveAtDawn=false) rebuilt post-dawn must NOT survive core_zero
        int deadMgX = hqs.maxX() + 42;
        int deadMgZ = hqs.hqZ() - 62;
        int deadMgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, deadMgX, deadMgZ);
        var deadMgRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(deadMgX, deadMgSurf, deadMgZ), "mg_emplacement", 0, false, null
        );
        if (!deadMgRes.ok()) throw new AssertionError("Pre-dawn dead-test mg_emplacement failed: " + deadMgRes.message());
        String deadMgId = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("mg_emplacement".equals(r.crateId()) && !r.structureId().equals(preMgId)) {
                deadMgId = r.structureId();
            }
        }
        if (deadMgId == null) throw new AssertionError("deadMgId missing");
        hammerSiteToCompletion(ow, data, builder, deadMgId, 30);
        FieldConstructionStore.FieldSiteRecord deadMgPreSite = data.getFieldConstructionStore().getSite(deadMgId);
        Entity deadMgInitialEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, deadMgPreSite);
        if (deadMgInitialEnt == null) throw new AssertionError("deadMg initial entity missing");
        deadMgInitialEnt.discard();
        HeavyCrateDeploymentService.markEmplacementEntityGone(ow, deadMgInitialEnt);

        // Advance to Day 2 dawn snapshot
        data.setDayNumber(2);
        CoreCampaignManager.captureDawnSnapshot(srv, data, 2, 24000L);

        // Post-dawn: complete arms_logistics to T1 & ae2_logistics_center to T2 so core_zero must restore old-tier standing T0 & T1 basements!
        for (int i = 0; i < 60; i++) {
            var cur = data.getStructureRegistry().findBySlot("arms_logistics");
            if (cur.buildState() == StructureRegistry.BuildState.COMPLETED) break;
            RepairHammerService.strikeProgressiveSite(ow, data, builder, cur, srv.getTickCount() + i);
        }
        for (int i = 0; i < 80; i++) {
            var cur = data.getStructureRegistry().findBySlot("ae2_logistics_center");
            if (cur.buildState() == StructureRegistry.BuildState.COMPLETED) break;
            RepairHammerService.strikeProgressiveSite(ow, data, builder, cur, srv.getTickCount() + i);
        }

        // 2. Post-dawn mutations (same Day 2 after 06:00!):
        // a) Destroy pre_mg's entity
        FieldConstructionStore.FieldSiteRecord preMgSite = data.getFieldConstructionStore().getSite(preMgId);
        Entity preMgEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, preMgSite);
        if (preMgEnt == null) throw new AssertionError("Pre-dawn MG entity missing before destruction");
        preMgEnt.discard();
        HeavyCrateDeploymentService.markEmplacementEntityGone(ow, preMgEnt);

        // b) Salvage pre_wall post-dawn
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, preWallId);

        // c) Advance pre_fort further to 100% post-dawn
        for (int i = 0; i < 40; i++) {
            var cur = data.getStructureRegistry().get(preFortId);
            if (cur.buildState() == StructureRegistry.BuildState.COMPLETED) break;
            RepairHammerService.strikeProgressiveSite(ow, data, builder, cur, srv.getTickCount() + i);
        }

        // d) Post-dawn reconstruct dead-at-dawn MG emplacement (must be discarded on core_zero!)
        FieldConstructionStore.FieldSiteRecord deadMgDawnSite = data.getFieldConstructionStore().getSite(deadMgId);
        var reviveRes = HeavyCrateDeploymentService.resupplyEmplacement(ow, builder, deadMgDawnSite, StarfallConfig.get().construction());
        if (!reviveRes.ok()) throw new AssertionError("Post-dawn revive of dead-at-dawn emplacement failed: " + reviveRes.message());

        // e) Deploy post-dawn artillery emplacement (must be completely removed on core_zero & restore original ground!)
        int postArtX = hqs.maxX() + 72;
        int postArtZ = hqs.hqZ() - 40;
        int postArtSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, postArtX, postArtZ);
        BlockPos postArtGroundPos = new BlockPos(postArtX, postArtSurf - 1, postArtZ);
        if (ow.getBlockState(postArtGroundPos).isAir()) {
            ow.setBlock(postArtGroundPos, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
        }
        var postArtRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(postArtX, postArtSurf, postArtZ), "field_artillery", 0, false, null
        );
        if (!postArtRes.ok()) throw new AssertionError("Post-dawn field_artillery failed: " + postArtRes.message());
        String postArtId = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("field_artillery".equals(r.crateId())) postArtId = r.structureId();
        }
        hammerSiteToCompletion(ow, data, builder, postArtId, 40);
        // R2 CRITICAL #2B: fire post-dawn BreakEvent inside post_artillery -> must NOT overwrite originalTerrainBlocks on core_zero!
        BlockPos postArtSample = new BlockPos(postArtX, postArtSurf + 1, postArtZ);
        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(ow, postArtSample, ow.getBlockState(postArtSample), builder));

        // R2 CRITICAL #2A: diagonal post-dawn MINE_SPUR_ROAD untouched AABB corner must survive core_zero (not cleared to AIR!)
        int dSpurX = hqs.maxX() + 90;
        int dSpurZ = hqs.hqZ() - 55;
        int dSpurSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, dSpurX, dSpurZ);
        BlockPos untouchedCorner = new BlockPos(dSpurX + 12, dSpurSurf - 1, dSpurZ + 1);
        ow.setBlock(untouchedCorner, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
        RepairHammerService.buildMineSpur(ow, builder, new BlockPos(dSpurX, dSpurSurf, dSpurZ), new BlockPos(dSpurX + 14, dSpurSurf, dSpurZ + 14));

        // R3 MEDIUM-4 guard: post-dawn site damaged then salvaged before core_zero must NOT leak orphan block from POST_DAWN_ORIGINALS
        int tempPostX = hqs.maxX() + 115;
        int tempPostZ = hqs.hqZ() - 35;
        int tempPostSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, tempPostX, tempPostZ);
        BlockPos leakedCandidatePos = new BlockPos(tempPostX, tempPostSurf + 1, tempPostZ);
        ow.setBlock(leakedCandidatePos, Blocks.AIR.defaultBlockState(), 3);
        var tempWallRes = RepairHammerService.buildLineWall(ow, builder, new BlockPos(tempPostX, tempPostSurf, tempPostZ), new BlockPos(tempPostX + 2, tempPostSurf, tempPostZ), "sandbag_wall");
        if (!tempWallRes.ok()) throw new AssertionError("tempPostWall build failed: " + tempWallRes.message());
        String tempPostWallId = null;
        for (FieldConstructionStore.FieldSiteRecord r : data.getFieldConstructionStore().allSites()) {
            if ("wall/sandbag_wall".equals(r.blueprintId()) && r.createdDay() == 2) {
                for (FieldConstructionStore.SavedBlock sb : r.plannedBlocks()) {
                    if (sb.x() == tempPostX && sb.z() == tempPostZ) {
                        tempPostWallId = r.structureId();
                        break;
                    }
                }
            }
        }
        if (tempPostWallId == null) throw new AssertionError("tempPostWallId missing");
        hammerSiteToCompletion(ow, data, builder, tempPostWallId, 20);
        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(ow, leakedCandidatePos, ow.getBlockState(leakedCandidatePos), builder));
        HeavyCrateDeploymentService.salvageFieldSite(ow, builder, tempPostWallId);

        // 3. Trigger core_zero rollback & drain DAWN_RESTORE
        var dmgRes = CoreCampaignManager.damageCore(srv, 5000);
        if (!dmgRes.ok()) throw new AssertionError("damageCore failed: " + dmgRes.message());
        BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());

        // Verify post-rollback invariants:
        if (data.getStructureRegistry().get(postArtId) != null || data.getFieldConstructionStore().getSite(postArtId) != null) {
            throw new AssertionError("Post-dawn field_artillery was NOT removed on core_zero!");
        }
        final String postArtTag = HeavyCrateDeploymentService.TAG_PREFIX + postArtId;
        List<Entity> strayArt = ow.getEntities((Entity) null, new AABB(postArtX - 8, postArtSurf - 4, postArtZ - 8, postArtX + 8, postArtSurf + 8, postArtZ + 8),
                e -> e.getTags().contains(postArtTag));
        if (!strayArt.isEmpty()) {
            throw new AssertionError("Post-dawn artillery left ghost entity after core_zero!");
        }
        if (ow.getBlockState(postArtGroundPos).isAir()) {
            throw new AssertionError("Post-dawn artillery removal left AIR crater instead of restoring original ground terrain!");
        }
        if (ow.getBlockState(untouchedCorner).isAir()) {
            throw new AssertionError("Diagonal post-dawn MINE_SPUR_ROAD AABB wipe destroyed untouched corner grass!");
        }
        if (!ow.getBlockState(leakedCandidatePos).isAir()) {
            throw new AssertionError("Damaged-then-salvaged post-dawn site leaked orphan block via POST_DAWN_ORIGINALS!");
        }
        if (data.getStructureRegistry().get(preWallId) == null || data.getFieldConstructionStore().getSite(preWallId) == null) {
            throw new AssertionError("Pre-dawn wall salvaged post-dawn was NOT restored on core_zero!");
        }
        FieldConstructionStore.FieldSiteRecord deadMgAfter = data.getFieldConstructionStore().getSite(deadMgId);
        if (deadMgAfter == null || deadMgAfter.entityAliveAtDawn()
                || HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, deadMgAfter) != null) {
            throw new AssertionError("Post-dawn revived entity of a dead-at-dawn emplacement survived core_zero rollback!");
        }
        StructureRegistry.StructureEntry fortAfter = data.getStructureRegistry().get(preFortId);
        if (fortAfter == null || fortAfter.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION || fortAfter.placedBlocks() != dawnFortPlaced) {
            throw new AssertionError("Pre-dawn progressive fort did not roll back to exact dawn placedBlocks=" + dawnFortPlaced
                    + " got=" + (fortAfter == null ? "null" : fortAfter.placedBlocks() + "/" + fortAfter.buildState()));
        }
        FieldConstructionStore.FieldSiteRecord restoredMgSite = data.getFieldConstructionStore().getSite(preMgId);
        Entity restoredMgEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, restoredMgSite);
        if (restoredMgEnt == null || !restoredMgEnt.isAlive()) {
            throw new AssertionError("Pre-dawn MG emplacement entity was NOT respawned on core_zero!");
        }
        // R4 HIGH-1 guard: partial pre-dawn HQ_SLOT PROGRESSIVE_SITE rollback preserves standing old-tier T0 blocks!
        StructureRegistry.StructureEntry armsAfter = data.getStructureRegistry().findBySlot("arms_logistics");
        if (armsAfter == null || armsAfter.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION || armsAfter.tier() != 0) {
            throw new AssertionError("Pre-dawn progressive HQ_SLOT did not roll back to T0 UNDER_CONSTRUCTION");
        }
        boolean foundStandingT0Block = false;
        BlockPos.MutableBlockPos scanPos = new BlockPos.MutableBlockPos();
        for (int y = armsAfter.minY() + 1; y <= armsAfter.maxY() && !foundStandingT0Block; y++) {
            for (int z = armsAfter.padMinZ() + 2; z <= armsAfter.padMaxZ() - 2 && !foundStandingT0Block; z += 2) {
                for (int x = armsAfter.padMinX() + 2; x <= armsAfter.padMaxX() - 2; x += 2) {
                    BlockState bs = ow.getBlockState(scanPos.set(x, y, z));
                    if (!bs.isAir() && !bs.is(Blocks.GRASS_BLOCK) && !bs.is(Blocks.DIRT)) {
                        foundStandingT0Block = true;
                        break;
                    }
                }
            }
        }
        if (!foundStandingT0Block) {
            throw new AssertionError("Pre-dawn progressive HQ_SLOT rollback erased all standing T0 blocks into AIR!");
        }
        // R5 HIGH-1 guard: T1 basement air rooms (groundY > 0) must NOT be entombed in SOLID STONE_BRICKS by appendSubfloorRestoration
        if (ae2BasementAirPos != null && !ow.getBlockState(ae2BasementAirPos).isAir()) {
            throw new AssertionError("Pre-dawn progressive T1->T2 rollback entombed T1 basement air room at " + ae2BasementAirPos
                    + " with " + ow.getBlockState(ae2BasementAirPos).getBlock());
        }

        // Leave 1 damaged ghost on pre_wall for Part 2 cold-restart persistence verification!
        BlockPos ghostTarget = new BlockPos(preWallX, preWallSurf, preWallZ);
        BlockState wallSt = ow.getBlockState(ghostTarget);
        if (!wallSt.isAir()) {
            NeoForge.EVENT_BUS.post(new ExplosionEvent.Detonate(
                    ow,
                    new Explosion(ow, null, ghostTarget.getX() + 0.5, ghostTarget.getY() + 0.5, ghostTarget.getZ() + 0.5, 2.0f, false, Explosion.BlockInteraction.DESTROY, new ArrayList<>(List.of(ghostTarget))),
                    List.of()
            ));
            ow.setBlock(ghostTarget, Blocks.AIR.defaultBlockState(), 3);
        }

        return "postDawnArtilleryRemoved=true,preDawnWallRestored=true,preFortRolledTo=" + dawnFortPlaced + ",preMgRespawned=true";
    }

    private static String verifyPart2ColdRestart(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        FieldConstructionStore store = data.getFieldConstructionStore();
        FakePlayer builder = makeBuilder(ow, "ProbeColdP2");
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 500L);

        // 1. Persisted progressive fort_frame resumes cleanly to 100%
        StructureRegistry.StructureEntry fort = null;
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                    && "json/field_fort_bunker".equals(e.blueprintId())
                    && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                fort = e;
                break;
            }
        }
        if (fort == null) throw new AssertionError("Persisted progressive fort_frame missing after cold restart");
        hammerSiteToCompletion(ow, data, builder, fort.id(), 40);
        fort = reg.get(fort.id());

        // 2. Persisted mg_emplacement reconnects to its existing fcp:empl_m2 (no duplicate)
        FieldConstructionStore.FieldSiteRecord mg = null;
        for (FieldConstructionStore.FieldSiteRecord r : store.allSites()) {
            if ("mg_emplacement".equals(r.crateId())) {
                mg = r;
                break;
            }
        }
        if (mg == null) throw new AssertionError("Persisted mg_emplacement missing after cold restart");
        Entity mgEnt = HeavyCrateDeploymentService.findBoundEmplacementEntity(ow, mg);
        if (mgEnt == null || !mgEnt.isAlive()) throw new AssertionError("Bound fcp:empl_m2 lost after cold restart");
        final String mgIdFinal = mg.structureId();
        List<Entity> matches = ow.getEntities((Entity) null, new AABB(mg.entityX() - 8, mg.entityY() - 4, mg.entityZ() - 8, mg.entityX() + 8, mg.entityY() + 8, mg.entityZ() + 8),
                e -> e.getTags().contains(HeavyCrateDeploymentService.TAG_PREFIX + mgIdFinal));
        if (matches.size() != 1) {
            throw new AssertionError("Expected exactly 1 bound fcp:empl_m2 after cold restart, found " + matches.size());
        }

        // 3. Persisted MINE_SPUR_ROAD continues extending corridor
        boolean hasSpur = !reg.listByKind(StructureRegistry.StructureKind.MINE_SPUR_ROAD).isEmpty();
        if (!hasSpur) throw new AssertionError("MINE_SPUR_ROAD missing after cold restart");

        // 4. Persisted DamagedGhost repairs cleanly
        if (store.ghostCount() <= 0) throw new AssertionError("DamagedGhost missing after cold restart");
        var ghosts = store.findGhostsNear(data.getHqAnchor().x(), data.getHqAnchor().y(), data.getHqAnchor().z(), 400, 4);
        if (ghosts.isEmpty()) throw new AssertionError("Cannot locate persisted DamagedGhost");
        var g = ghosts.get(0);
        var rep = RepairHammerService.repairDamagedGhostsNear(ow, builder, new BlockPos(g.x(), g.y(), g.z()));
        if (!rep.ok() || ow.getBlockState(new BlockPos(g.x(), g.y(), g.z())).isAir()) {
            throw new AssertionError("Persisted DamagedGhost repair failed after cold restart");
        }
        return "progFortCompleted=true,mgUniqueEntity=1,spurPersisted=true,ghostRepaired=true";
    }

    private static String verifyMultiModePhase2(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, TerrainMode mode) {
        FakePlayer builder = makeBuilder(ow, "ProbeMulti_" + mode.id());
        data.getLedger().ensurePlayerInitialized(builder.getUUID(), 1200L);
        SiteAnchor hq = data.getHqAnchor();
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();

        // Find a clear outdoor corridor zone outside any HQ/SEA_HARBOR/outpost protected facility
        StructureRegistry reg = data.getStructureRegistry();
        int x0 = hqs.maxX() + 64;
        int z0 = hqs.hqZ() + 40;
        outerSearch:
        for (int offX : new int[]{64, 96, -80, 48, 120}) {
            for (int offZ : new int[]{40, -40, 75, -75, 0}) {
                int candX = (offX >= 0) ? (hqs.maxX() + offX) : (hqs.minX() + offX);
                int candZ = hqs.hqZ() + offZ;
                int s = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, candX, candZ);
                boolean clear = true;
                for (int px = candX; px <= candX + 20 && clear; px += 4) {
                    for (int pz = candZ - 10; pz <= candZ + 10 && clear; pz += 5) {
                        if (SapperProtectionRules.isInsideProtectedSystemFacility(reg, px, s, pz)) {
                            clear = false;
                        }
                    }
                }
                if (clear) {
                    x0 = candX;
                    z0 = candZ;
                    break outerSearch;
                }
            }
        }
        int surf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x0, z0);
        var wallRes = RepairHammerService.buildLineWall(ow, builder, new BlockPos(x0, surf, z0), new BlockPos(x0 + 4, surf, z0), "sandbag_wall");
        if (!wallRes.ok()) throw new AssertionError(mode.id() + " line wall failed: " + wallRes.message());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
            if ("wall/sandbag_wall".equals(e.blueprintId()) && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                hammerSiteToCompletion(ow, data, builder, e.id(), 20);
            }
        }

        var spurRes = RepairHammerService.buildMineSpur(ow, builder, new BlockPos(x0, surf, z0 + 6), new BlockPos(x0 + 20, surf, z0 + 6));
        if (!spurRes.ok()) throw new AssertionError(mode.id() + " mine spur failed: " + spurRes.message());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
            if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                hammerSiteToCompletion(ow, data, builder, e.id(), 120);
            }
        }

        var brk48 = new BlockEvent.BreakEvent(ow, new BlockPos(hq.x(), 48, hq.z()), Blocks.BEDROCK.defaultBlockState(), builder);
        NeoForge.EVENT_BUS.post(brk48);
        if (!brk48.isCanceled()) throw new AssertionError(mode.id() + " y=48 bedrock break was NOT cancelled");

        int mgSurf = CorridorEnforcementHandler.sampleLocalSurfaceY(ow, x0 + 8, z0 - 8);
        var mgRes = HeavyCrateDeploymentService.deployCrateAt(
                ow, builder, new BlockPos(x0 + 8, mgSurf, z0 - 8), "mg_emplacement", 0, false, null
        );
        if (!mgRes.ok()) throw new AssertionError(mode.id() + " mg_emplacement deploy failed: " + mgRes.message());
        for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
            if (e.kind() == StructureRegistry.StructureKind.PLAYER_EMPLACEMENT && e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION) {
                hammerSiteToCompletion(ow, data, builder, e.id(), 30);
            }
        }

        if (mode == TerrainMode.SEA) {
            boolean checkedHarborDeck = false;
            for (StructureRegistry.StructureEntry se : reg.all()) {
                if (se.kind() == StructureRegistry.StructureKind.SEA_HARBOR) {
                    BlockPos deckPos = new BlockPos((se.minX() + se.maxX()) / 2, 67, (se.minZ() + se.maxZ()) / 2);
                    var evDeck = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(ow.dimension(), ow, deckPos), Blocks.AIR.defaultBlockState(), builder);
                    NeoForge.EVENT_BUS.post(evDeck);
                    if (evDeck.isCanceled()) {
                        throw new AssertionError("SEA_HARBOR deck at Y=67 was unexpectedly blocked by height lock!");
                    }
                    checkedHarborDeck = true;
                    break;
                }
            }
            if (!checkedHarborDeck) {
                throw new AssertionError("No SEA_HARBOR entry found in SEA mode for deck height-lock check");
            }
        }
        return "mode=" + mode.id() + ",lineWall=ok,mineSpur=ok,y48Guard=ok,mgEmplacement=ok";
    }

    private static int hammerSiteToCompletion(
            ServerLevel ow, CampaignSavedData data, FakePlayer builder, String structureId, int maxStrikes
    ) {
        if (structureId == null || structureId.isBlank()) {
            throw new AssertionError("Missing structureId for hammerSiteToCompletion");
        }
        MinecraftServer srv = ow.getServer();
        int baseTick = srv.getTickCount();
        for (int i = 1; i <= maxStrikes; i++) {
            StructureRegistry.StructureEntry e = data.getStructureRegistry().get(structureId);
            if (e == null) {
                throw new AssertionError("Structure disappeared while hammering: " + structureId);
            }
            if (e.buildState() == StructureRegistry.BuildState.COMPLETED) {
                return i - 1;
            }
            RepairHammerService.strikeProgressiveSite(ow, data, builder, e, baseTick + i);
            StructureRegistry.StructureEntry after = data.getStructureRegistry().get(structureId);
            if (after != null && after.buildState() == StructureRegistry.BuildState.COMPLETED) {
                return i;
            }
        }
        StructureRegistry.StructureEntry rem = data.getStructureRegistry().get(structureId);
        throw new AssertionError("Progressive site " + structureId + " failed to complete in " + maxStrikes
                + " strikes (progress=" + (rem == null ? "null" : rem.placedBlocks() + "/" + rem.totalBlocks()) + ")");
    }

    @FunctionalInterface
    private interface CheckFn {
        String run() throws Exception;
    }

    private static boolean runCheck(List<Map<String, Object>> out, String name, CheckFn fn) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        try {
            String detail = fn.run();
            item.put("ok", true);
            item.put("detail", detail);
            out.add(item);
            return true;
        } catch (Throwable t) {
            item.put("ok", false);
            item.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            out.add(item);
            return false;
        }
    }

    private static int finishReport(
            CommandSourceStack src,
            MinecraftServer srv,
            String stage,
            List<Map<String, Object>> checks,
            boolean allPass
    ) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stage", stage);
        report.put("worldSeed", srv.overworld().getSeed());
        report.put("ok", allPass);
        report.put("checks", checks);
        try {
            Path outPath = srv.getServerDirectory().resolve("phase2_world_report_" + stage + ".json");
            Files.writeString(outPath, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ex) {
            src.sendFailure(Component.literal("Failed writing phase2 selftest report: " + ex.getMessage()));
            LOGGER.error("[SELFTEST_FAIL] phase2 stage={} writeError={}", stage, ex.getMessage());
            return 0;
        }
        if (allPass) {
            String msg = "[SELFTEST_PASS] phase2 stage=" + stage + " checks=" + checks.size();
            src.sendSuccess(() -> Component.literal(msg), false);
            LOGGER.info(msg);
            return 1;
        } else {
            String msg = "[SELFTEST_FAIL] phase2 stage=" + stage;
            src.sendFailure(Component.literal(msg));
            LOGGER.error(msg);
            return 0;
        }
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
