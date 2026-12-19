package com.starfall.bastion.logistics;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.atsuishio.superbwarfare.tools.InventoryTool;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.SlicedBuildScheduler;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.construction.RepairHammerService;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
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
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Isolated NeoForge real-world self-test driver for Phase 3 (/starfall selftest phase3 <stage>).
 * Tests all 4 Rule 11 axes in single-pass try/catch/finally runs.
 */
public final class Phase3WorldSelftest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase3Selftest");

    @FunctionalInterface
    private interface CheckBody {
        String run() throws Exception;
    }

    private static final class PendingRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        final boolean part2Mode;
        final List<ChunkPos> forcedChunks = new ArrayList<>();
        final List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        int ticksWaited = 0;
        boolean outpostPrepDone = false;
        int entityLoadWaitTicks = 0;
        BlockPos waitTargetApp = null;
        BlockPos waitTargetBay = null;

        PendingRun(CommandSourceStack src, String stage, TerrainMode mode, boolean part2Mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
            this.part2Mode = part2Mode;
        }
    }

    private static PendingRun ACTIVE = null;

    private Phase3WorldSelftest() {}

    public static int start(CommandSourceStack src, String stage) {
        MinecraftServer srv = src.getServer();
        if ("plains_part2_restart".equalsIgnoreCase(stage) || "part2".equalsIgnoreCase(stage)) {
            ACTIVE = new PendingRun(src, stage, TerrainMode.PLAINS, true);
            return 1;
        }

        TerrainMode mode;
        if ("plains_part1".equalsIgnoreCase(stage) || "part1".equalsIgnoreCase(stage)) {
            mode = TerrainMode.PLAINS;
        } else if ("mountain".equalsIgnoreCase(stage)) {
            mode = TerrainMode.MOUNTAIN;
        } else if ("sea".equalsIgnoreCase(stage)) {
            mode = TerrainMode.SEA;
        } else {
            src.sendFailure(Component.literal("Unknown phase3 selftest stage: " + stage));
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
        run.ticksWaited++;

        if (run.part2Mode) {
            if (run.ticksWaited < 10) return;
            ACTIVE = null;
            executePart2Checks(run, srv, ow, data);
            return;
        }

        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) {
            if (run.ticksWaited > 2400) {
                ACTIVE = null;
                record(run, "hq_plan_timeout", () -> { throw new AssertionError("hqState null after 120s"); });
                finishReport(run.src, srv, run.stage, run.checks, false);
            }
            return;
        }

        if (!hqs.hqBuildComplete() || BuildingEngineManager.getScheduler().hasCategory(SlicedBuildScheduler.JobCategory.HQ_BUILD)) {
            BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
            return;
        }

        if (!run.outpostPrepDone) {
            try {
                var bcfg = StarfallConfig.get().buildings();
                if (data.getPhase() == CampaignPhase.READY) {
                    var startRes = CoreCampaignManager.startCampaign(srv);
                    if (!startRes.ok()) throw new AssertionError("startCampaign failed: " + startRes.message());
                }

                // Day 1 check BEFORE manual outpost materialization: outposts must already register & seed 1 initial ore crate!
                if (run.mode == TerrainMode.PLAINS) {
                    record(run, "day1_immediate_outpost_and_hq_pad", () -> {
                        LogisticsStore st0 = data.getLogisticsStore();
                        LogisticsConfig lcfg0 = StarfallConfig.get().logistics();
                        OutpostLogisticsLogic.syncFromRegistry(st0, reg, BlueprintManifest.get(), lcfg0);
                        if (st0.allOutposts().isEmpty()) {
                            throw new AssertionError("Day 1 friendly outposts missing before materialization!");
                        }
                        int seeded = 0;
                        for (var op0 : st0.allOutposts()) {
                            if (!op0.padOreCrateTiers.isEmpty()) seeded++;
                        }
                        if (seeded == 0) {
                            throw new AssertionError("Day 1 friendly outposts were not seeded with 1 initial raw ore crate!");
                        }
                        var hq0 = st0.getHq();
                        ow.setChunkForced(hq0.dockPadX >> 4, hq0.dockPadZ >> 4, true);
                        run.forcedChunks.add(new ChunkPos(hq0.dockPadX >> 4, hq0.dockPadZ >> 4));
                        SupplyConvoyManager.syncHqUpkeepPadBlocks(ow, data);
                        int upkeepBlocks = 0;
                        BlockPos firstUpkeep = null;
                        for (int i = 0; i < 6; i++) {
                            BlockPos bp = new BlockPos(hq0.dockPadX + ((i % 3) - 1), hq0.dockPadY, hq0.dockPadZ + ((i / 3) - 1));
                            if (ow.getBlockState(bp).is(StarfallRegistry.UPKEEP_SUPPLY_CRATE.get())) {
                                upkeepBlocks++;
                                if (firstUpkeep == null) firstUpkeep = bp;
                            }
                        }
                        if (hq0.upkeepCrateStock > 0 && upkeepBlocks == 0) {
                            throw new AssertionError("HQ 3x3 upkeep pad failed to spawn UPKEEP_SUPPLY_CRATE blocks!");
                        }
                        if (firstUpkeep != null) {
                            FakePlayer pHq = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("Phase3HqPad".getBytes(StandardCharsets.UTF_8)), "Phase3HqPad"));
                            pHq.setGameMode(GameType.SURVIVAL);
                            pHq.getInventory().clearContent();
                            pHq.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                            pHq.setShiftKeyDown(true);
                            int beforeStock = hq0.upkeepCrateStock;
                            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                                    pHq, InteractionHand.MAIN_HAND, firstUpkeep,
                                    new BlockHitResult(Vec3.atCenterOf(firstUpkeep), Direction.UP, firstUpkeep, false)));
                            if (hq0.upkeepCrateStock != beforeStock - 1 || !PhysicalCargoCarryService.isCarryingCrate(data, pHq.getUUID())) {
                                throw new AssertionError("HQ pad upkeep pickup did not deduct stock! before=" + beforeStock + " after=" + hq0.upkeepCrateStock);
                            }
                            BlockPos emptySlot = null;
                            for (int si = 0; si < 6; si++) {
                                BlockPos cand = new BlockPos(hq0.dockPadX + ((si % 3) - 1), hq0.dockPadY, hq0.dockPadZ + ((si / 3) - 1));
                                if (ow.getBlockState(cand).isAir()) {
                                    emptySlot = cand;
                                    break;
                                }
                            }
                            if (emptySlot == null) throw new AssertionError("No empty HQ pad slot after picking up upkeep crate!");
                            pHq.setShiftKeyDown(false);
                            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                                    pHq, InteractionHand.MAIN_HAND, emptySlot.below(),
                                    new BlockHitResult(Vec3.atCenterOf(emptySlot.below()), Direction.UP, emptySlot.below(), false)));
                            SupplyConvoyManager.syncHqUpkeepPadBlocks(ow, data);
                            if (hq0.upkeepCrateStock != beforeStock) {
                                throw new AssertionError("HQ pad upkeep return did not restore stock! expected=" + beforeStock + " got=" + hq0.upkeepCrateStock);
                            }
                        }
                        return "day1Outposts=" + st0.allOutposts().size() + ",seeded=" + seeded + ",hqUpkeepBlocks=" + upkeepBlocks;
                    });
                }

                // Materialize all friendly outposts & external roads immediately so full warfront road network is testable
                for (StructureRegistry.StructureEntry e : new ArrayList<>(reg.all())) {
                    if (!e.materialized() && (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                            || e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT)) {
                        BuildingEngineManager.enqueueSingleEntry(srv, ow, data, e, SlicedBuildScheduler.JobCategory.STREAM_BUILD, bcfg);
                    }
                }
                BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, bcfg);
                OutpostLogisticsLogic.syncFromRegistry(data.getLogisticsStore(), reg, BlueprintManifest.get(), StarfallConfig.get().logistics());

                if (run.mode == TerrainMode.PLAINS && !data.getLogisticsStore().allOutposts().isEmpty()) {
                    var opWait = data.getLogisticsStore().allOutposts().iterator().next();
                    force3x3Chunks(ow, run.forcedChunks, (int) Math.floor(opWait.approachX), (int) Math.floor(opWait.approachZ));
                    force3x3Chunks(ow, run.forcedChunks, (int) Math.floor(opWait.bayX), (int) Math.floor(opWait.bayZ));
                    force3x3Chunks(ow, run.forcedChunks, opWait.padX, opWait.padZ);
                    run.waitTargetApp = BlockPos.containing(opWait.approachX, opWait.bayY, opWait.approachZ);
                    run.waitTargetBay = BlockPos.containing(opWait.bayX, opWait.bayY, opWait.bayZ);
                    run.outpostPrepDone = true;
                    return; // Wait across real server ticks for async entity-section loading!
                }
                run.outpostPrepDone = true;
            } catch (Throwable ex) {
                ACTIVE = null;
                record(run, "outpost_prep", () -> { throw (ex instanceof Exception e ? e : new RuntimeException(ex)); });
                for (ChunkPos cp : run.forcedChunks) {
                    ow.setChunkForced(cp.x, cp.z, false);
                }
                finishReport(run.src, srv, run.stage, run.checks, false);
                return;
            }
        }

        if (run.waitTargetApp != null && run.waitTargetBay != null) {
            run.entityLoadWaitTicks++;
            boolean appLoaded = ow.areEntitiesLoaded(ChunkPos.asLong(run.waitTargetApp.getX() >> 4, run.waitTargetApp.getZ() >> 4));
            boolean bayLoaded = ow.areEntitiesLoaded(ChunkPos.asLong(run.waitTargetBay.getX() >> 4, run.waitTargetBay.getZ() >> 4));
            if ((!appLoaded || !bayLoaded) && run.entityLoadWaitTicks < 200) {
                return;
            }
        }

        ACTIVE = null;
        try {
            if (run.mode == TerrainMode.PLAINS) {
                executePlainsPart1Checks(run, srv, ow, data);
            } else {
                executeTerrainVariantChecks(run, srv, ow, data);
            }
        } finally {
            for (ChunkPos cp : run.forcedChunks) {
                ow.setChunkForced(cp.x, cp.z, false);
            }
        }
        finishReport(run.src, srv, run.stage, run.checks, run.allPass);
    }

    private static void force3x3Chunks(ServerLevel ow, List<ChunkPos> tracked, int bx, int bz) {
        int baseCx = bx >> 4;
        int baseCz = bz >> 4;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkPos cp = new ChunkPos(baseCx + dx, baseCz + dz);
                if (!tracked.contains(cp)) {
                    ow.setChunkForced(cp.x, cp.z, true);
                    ow.getChunk(cp.x, cp.z);
                    tracked.add(cp);
                }
            }
        }
    }

    private static void executePlainsPart1Checks(
            PendingRun run, MinecraftServer srv, ServerLevel ow, CampaignSavedData data
    ) {
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        OutpostLogisticsLogic.syncFromRegistry(store, data.getStructureRegistry(), BlueprintManifest.get(), cfg);

        record(run, "spawns_and_outpost_tiers", () -> {
            if (!StarfallConfig.get().spawns().suppressHostileMonsters()) {
                throw new AssertionError("suppressHostileMonsters expected true in spawns.json");
            }
            List<StructureRegistry.StructureEntry> friendlyOps = data.getStructureRegistry().listByKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
            if (friendlyOps.isEmpty()) throw new AssertionError("No friendly outposts registered");
            boolean matchedTemplateTier = true;
            for (var op : friendlyOps) {
                int expected = BuildingEngineManager.resolveExternalBlueprintTier(BlueprintManifest.get(), op.blueprintId());
                if (op.tier() != expected) matchedTemplateTier = false;
            }
            if (!matchedTemplateTier) throw new AssertionError("Outpost StructureEntry.tier() did not match blueprint tier");
            return "friendlyOutposts=" + friendlyOps.size() + ",suppressHostile=true";
        });

        FakePlayer fp = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("Phase3ProbeP1".getBytes(StandardCharsets.UTF_8)), "Phase3ProbeP1"));
        fp.setGameMode(GameType.SURVIVAL);
        fp.getInventory().clearContent();
        data.getLedger().ensurePlayerInitialized(fp.getUUID(), 500L);
        data.getLedger().grantTeamTreasuryCredits(500L);

        record(run, "closed_loop_economy_and_manual_carry", () -> {
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            op.padOreCrateTiers.clear();
            op.upkeepSecondsRemaining = 0.0;
            OutpostLogisticsLogic.stepEconomy(store, 0, cfg, cfg.outpostProductionIntervalSeconds(), amt -> data.getLedger().spendTeamTreasuryCredits(amt));
            if (!op.isStarved() || !op.padOreCrateTiers.isEmpty()) {
                throw new AssertionError("Starved outpost failed to halt ore production");
            }

            // Deliver upkeep crate via two-arm carry (force chunk & sync pad first so op.padY is snapped to real terrain!)
            ow.setChunkForced(op.padX >> 4, op.padZ >> 4, true);
            run.forcedChunks.add(new ChunkPos(op.padX >> 4, op.padZ >> 4));
            SupplyConvoyManager.syncOutpostPadBlocks(ow, data, op);
            BlockPos opPadPos = new BlockPos(op.padX, op.padY, op.padZ);
            forceBlockAir(ow, opPadPos.above());
            BlockPos upkGround = new BlockPos(op.padX + 12, op.padY, op.padZ);
            ow.setBlock(upkGround, StarfallRegistry.UPKEEP_SUPPLY_CRATE.get().defaultBlockState(), 3);
            fp.moveTo(upkGround.getX() + 0.5, upkGround.getY(), upkGround.getZ() + 0.5);
            fp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            fp.setShiftKeyDown(true);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, upkGround,
                    new BlockHitResult(Vec3.atCenterOf(upkGround), Direction.UP, upkGround, false)));
            if (!PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID())) {
                throw new AssertionError("Shift+RightClick failed to hoist upkeep crate");
            }

            // Anti-cheese checks while carrying: attack canceled + item use canceled + /tp command canceled
            var atkEv = new AttackEntityEvent(fp, fp);
            NeoForge.EVENT_BUS.post(atkEv);
            if (!atkEv.isCanceled()) throw new AssertionError("AttackEntityEvent was not canceled while carrying crate");

            var useItemEv = new PlayerInteractEvent.RightClickItem(fp, InteractionHand.MAIN_HAND);
            NeoForge.EVENT_BUS.post(useItemEv);
            if (!useItemEv.isCanceled()) throw new AssertionError("RightClickItem was not canceled while carrying crate");

            var parseTp = srv.getCommands().getDispatcher().parse("tp 0 70 0", fp.createCommandSourceStack());
            var cmdEv = new CommandEvent(parseTp);
            NeoForge.EVENT_BUS.post(cmdEv);
            if (!cmdEv.isCanceled()) throw new AssertionError("/tp command was not blocked while carrying crate");

            // Place upkeep crate on outpost pad -> auto-refills upkeep!
            fp.setShiftKeyDown(false);
            ow.setBlock(opPadPos, Blocks.AIR.defaultBlockState(), 3);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, opPadPos.below(),
                    new BlockHitResult(Vec3.atCenterOf(opPadPos.below()), Direction.UP, opPadPos.below(), false)));
            if (op.isStarved() || PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID())) {
                throw new AssertionError("Delivering upkeep crate to outpost pad failed to restore upkeep");
            }

            // Produce 1 raw ore crate on outpost pad & sync pad blocks
            BlockPos padSlot0 = new BlockPos(op.padX - 1, op.padY, op.padZ - 1);
            ow.setChunkForced(padSlot0.getX() >> 4, padSlot0.getZ() >> 4, true);
            run.forcedChunks.add(new ChunkPos(padSlot0));
            OutpostLogisticsLogic.stepEconomy(store, 0, cfg, cfg.outpostProductionIntervalSeconds(), amt -> data.getLedger().spendTeamTreasuryCredits(amt));
            SupplyConvoyManager.syncOutpostPadBlocks(ow, data, op);
            if (op.padOreCrateTiers.size() != 1) {
                throw new AssertionError("Resumed outpost failed to produce 1 raw ore crate");
            }

            // Hoist raw ore crate from pad -> put back on pad slot via two-arm carry (must preserve padOreCrateTiers!), then hoist again -> deliver to HQ dock
            fp.moveTo(padSlot0.getX() + 0.5, padSlot0.getY(), padSlot0.getZ() + 0.5);
            fp.setShiftKeyDown(true);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, padSlot0,
                    new BlockHitResult(Vec3.atCenterOf(padSlot0), Direction.UP, padSlot0, false)));
            if (!PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID()) || !op.padOreCrateTiers.isEmpty()) {
                throw new AssertionError("Picking up raw_ore_crate from pad failed or did not deduct pad count");
            }
            // Put raw ore crate back onto padSlot0 -> padOreCrateTiers must restore to 1 and survive syncOutpostPadBlocks
            fp.setShiftKeyDown(false);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, padSlot0.below(),
                    new BlockHitResult(Vec3.atCenterOf(padSlot0.below()), Direction.UP, padSlot0.below(), false)));
            SupplyConvoyManager.syncOutpostPadBlocks(ow, data, op);
            if (op.padOreCrateTiers.size() != 1 || PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID())) {
                throw new AssertionError("Placing raw_ore_crate onto pad slot failed to record in padOreCrateTiers");
            }
            // Pick up again for HQ delivery
            fp.setShiftKeyDown(true);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, padSlot0,
                    new BlockHitResult(Vec3.atCenterOf(padSlot0), Direction.UP, padSlot0, false)));
            if (!PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID()) || !op.padOreCrateTiers.isEmpty()) {
                throw new AssertionError("Second pickup of raw_ore_crate from pad failed");
            }

            BlockPos dockPos = new BlockPos(store.getHq().dockX, store.getHq().dockY, store.getHq().dockZ);
            ow.setChunkForced(dockPos.getX() >> 4, dockPos.getZ() >> 4, true);
            run.forcedChunks.add(new ChunkPos(dockPos));
            ow.setBlock(dockPos, Blocks.AIR.defaultBlockState(), 3);
            fp.setShiftKeyDown(false);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.RightClickBlock(
                    fp, InteractionHand.MAIN_HAND, dockPos.below(),
                    new BlockHitResult(Vec3.atCenterOf(dockPos.below()), Direction.UP, dockPos.below(), false)));
            if (store.getHq().refineryQueue.isEmpty()) {
                throw new AssertionError("Dropping raw_ore_crate at HQ dock did not enqueue RefineryJob");
            }
            int expectedYield = cfg.alloyYieldForTier(op.tier);
            int beforePool = store.getHq().refinedAlloyPool;
            store.getHq().upkeepCrateStock = cfg.hqUpkeepBufferTarget(); // isolate refinery test from auto-prep
            OutpostLogisticsLogic.stepEconomy(store, 0, cfg, cfg.refinerySecondsForLogisticsTier(0) + 1, amt -> data.getLedger().spendTeamTreasuryCredits(amt));
            int afterPool = store.getHq().refinedAlloyPool;
            if (afterPool - beforePool != expectedYield) {
                throw new AssertionError("Refinery yield mismatch: got " + (afterPool - beforePool) + " expected " + expectedYield);
            }
            return "op=" + op.outpostId + ",tier=" + op.tier + ",yield=" + expectedYield;
        });

        record(run, "aircraft_heavy_crate_ban", () -> {
            EntityType<?> heliType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:ah_6"));
            if (heliType == EntityType.PIG) throw new AssertionError("ah_6 entity type not found");
            BlockPos spawnPos = new BlockPos(store.getHq().dockPadX + 12, store.getHq().dockPadY, store.getHq().dockPadZ + 12);
            Entity heli = heliType.create(ow, null, spawnPos, MobSpawnType.EVENT, true, false);
            if (heli == null) throw new AssertionError("Failed creating ah_6 entity");
            heli.moveTo(spawnPos.getX() + 0.5, spawnPos.getY(), spawnPos.getZ() + 0.5);
            ow.addFreshEntity(heli);
            try {
                // 1. Direct container placement blocked via SuperbWarfareVehicleMixin.canPlaceItem
                if (heli instanceof VehicleEntity ve) {
                    if (ve.canPlaceItem(0, new ItemStack(StarfallRegistry.RAW_ORE_CRATE.get()))
                            || ve.canPlaceItem(0, new ItemStack(StarfallRegistry.FOXHOLE_CRATE.get()))) {
                        throw new AssertionError("Aircraft canPlaceItem allowed heavy crate!");
                    }
                }
                // 2. Player carrying logistics OR Phase 2 sapper crate in inventory cannot board aircraft
                fp.getInventory().clearContent();
                fp.getInventory().add(new ItemStack(StarfallRegistry.FIELD_ARTILLERY.get(), 1));
                var mountEv = new EntityMountEvent(fp, heli, ow, true);
                NeoForge.EVENT_BUS.post(mountEv);
                if (!mountEv.isCanceled()) {
                    throw new AssertionError("Aircraft mount allowed while holding heavy sapper crate!");
                }
                fp.getInventory().clearContent();
                fp.getInventory().add(new ItemStack(StarfallRegistry.RAW_ORE_CRATE.get(), 1));
                var mountEv2 = new EntityMountEvent(fp, heli, ow, true);
                NeoForge.EVENT_BUS.post(mountEv2);
                if (!mountEv2.isCanceled()) {
                    throw new AssertionError("Aircraft mount allowed while holding raw_ore_crate!");
                }
                fp.getInventory().clearContent();
                return "aircraftCanPlace=blocked,mountSap=blocked,mountOre=blocked";
            } finally {
                PlayerFleetService.onVehicleDestroyed(heli);
                heli.discard();
            }
        });

        record(run, "team_fleet_cap_and_tow_anti_cheese", () -> {
            int cap = PlayerFleetService.getTeamFleetCap(data);
            EntityType<?> truckType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:sodayo_pick_up_hmg"));
            if (truckType == EntityType.PIG) throw new AssertionError("sodayo_pick_up_hmg missing");

            List<Entity> spawned = new ArrayList<>();
            BlockPos basePos = new BlockPos(store.getHq().dockPadX + 6, store.getHq().dockPadY, store.getHq().dockPadZ + 6);
            ow.setChunkForced(basePos.getX() >> 4, basePos.getZ() >> 4, true);
            run.forcedChunks.add(new ChunkPos(basePos));
            ow.setChunkForced((basePos.getX() + 20) >> 4, basePos.getZ() >> 4, true);
            run.forcedChunks.add(new ChunkPos(basePos.offset(20, 0, 0)));
            try {
                for (int i = 0; i < cap; i++) {
                    Entity t = truckType.create(ow, null, basePos.offset(i * 4, 0, 0), MobSpawnType.EVENT, true, false);
                    if (t == null) throw new AssertionError("Failed creating truck #" + i);
                    t.moveTo(basePos.getX() + i * 4.0, basePos.getY(), basePos.getZ());
                    ow.addFreshEntity(t);
                    spawned.add(t);
                }
                if (store.countFleetVehicles() != cap) {
                    throw new AssertionError("Expected fleet count " + cap + " got " + store.countFleetVehicles());
                }
                // Cap + 1 must be canceled!
                Entity excess = truckType.create(ow, null, basePos.offset(20, 0, 0), MobSpawnType.EVENT, true, false);
                if (excess != null) {
                    excess.moveTo(basePos.getX() + 20.0, basePos.getY(), basePos.getZ());
                    ow.addFreshEntity(excess);
                }
                if (store.countFleetVehicles() > cap) {
                    throw new AssertionError("Team fleet cap exceeded: " + store.countFleetVehicles() + " > " + cap);
                }

                // Load 1 raw ore crate onto truck #0 bed -> tow MUST reject!
                Entity t0 = spawned.get(0);
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, t0, List.of(
                        new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, 2, 8, "test")
                ));
                var fv0 = store.getFleetVehicle(t0.getUUID());
                fv0.lastCombatGameTime = ow.getGameTime() - 1000L;
                var towReject = PlayerFleetService.towVehicleByCommand(ow, fp, t0.getUUID().toString());
                if (towReject.ok()) {
                    throw new AssertionError("Tow succeeded despite truck carrying heavy crate!");
                }

                // Unload crate -> tow MUST succeed!
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, t0, List.of());
                var towOk = PlayerFleetService.towVehicleByCommand(ow, fp, t0.getUUID().toString());
                if (!towOk.ok()) {
                    throw new AssertionError("Empty out-of-combat tow failed: " + towOk.message());
                }

                // Unattended road-blocker auto-tow with crate drops crate roadside (NOT at HQ!)
                Entity t1 = spawned.get(1);
                double roadX = t1.getX();
                double roadY = t1.getY();
                double roadZ = t1.getZ();
                PhysicalCargoCarryService.setTruckBedCrates(ow, data, t1, List.of(
                        new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_UPKEEP, 1, 0, "hq")
                ));
                PlayerFleetService.autoTowRoadBlocker(ow, data, t1, store.getFleetVehicle(t1.getUUID()), "test_road_block");
                List<ItemEntity> droppedNearRoad = ow.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(
                        roadX - 5, roadY - 5, roadZ - 5, roadX + 5, roadY + 5, roadZ + 5
                ));
                boolean foundDrop = false;
                for (ItemEntity ie : droppedNearRoad) {
                    if (ie.getTags().contains("starfall_strategic_crate")) {
                        foundDrop = true;
                        ie.discard();
                    }
                }
                if (!foundDrop) {
                    throw new AssertionError("Road auto-tow did not drop heavy crate safely roadside!");
                }
                return "cap=" + cap + ",towWithCargo=rejected,emptyTow=ok,roadAutoTowDrop=ok";
            } finally {
                for (int i = 1; i < spawned.size(); i++) {
                    Entity s = spawned.get(i);
                    PlayerFleetService.onVehicleDestroyed(s);
                    s.discard();
                }
                // Keep spawned.get(0) alive for part2 restart fleet check!
            }
        });

        record(run, "convoy_astar_spur_turnback_and_seat2", () -> {
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            store.getHq().unlockedConvoys = 2;
            var c = new LogisticsStore.ConvoyMissionRecord(store.allocateConvoyId());
            store.putConvoy(c);
            var dispRes = SupplyConvoyManager.startConvoyMissionToOutpost(ow, data, c, op.outpostId, true, cfg);
            if (!dispRes.ok()) throw new AssertionError("Convoy dispatch failed: " + dispRes.message());
            if (c.waypoints.size() < 4) throw new AssertionError("Convoy route missing HQ A* + road waypoints");

            // Materialize convoy & verify cargo preservation (anti-self-aliasing), Seat 0 driver, Seat 1 loader, Seat 2 player HMG reservation
            int cargoBeforeMat = c.cargo.size();
            ow.setChunkForced(((int) Math.floor(c.x)) >> 4, ((int) Math.floor(c.z)) >> 4, true);
            run.forcedChunks.add(new ChunkPos(BlockPos.containing(c.x, c.y, c.z)));
            SupplyConvoyManager.materializeConvoy(ow, data, c);
            Entity veh = ow.getEntity(UUID.fromString(c.vehicleUuid));
            if (!(veh instanceof VehicleEntity ve) || c.virtualMode) {
                throw new AssertionError("Convoy failed to materialize physical VehicleEntity");
            }
            if (!(veh instanceof ConvoyVehicleAccess access) || !access.starfall$isConvoyControlled()) {
                throw new AssertionError("Convoy VehicleEntity missing isolated starfall$isConvoyControlled() flag!");
            }
            if (!InventoryTool.hasCreativeAmmoBox(ve) || !InventoryTool.hasCreativeAmmoBoxForVehicle(ve)) {
                throw new AssertionError("AI convoy truck did not report infinite creative ammo box via InventoryTool mixin!");
            }
            EntityType<?> pTruckType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:sodayo_pick_up_hmg"));
            Entity pTruckProbe = pTruckType != null ? pTruckType.create(ow) : null;
            if (pTruckProbe instanceof VehicleEntity pVe) {
                try {
                    if (InventoryTool.hasCreativeAmmoBox(pVe) || InventoryTool.hasCreativeAmmoBoxForVehicle(pVe)) {
                        throw new AssertionError("Normal player truck incorrectly reported infinite ammo box!");
                    }
                } finally {
                    pVe.discard();
                }
            }
            if (!veh.isAlive() || veh.isRemoved()) {
                throw new AssertionError("Convoy truck immediately died/discarded after materializeConvoy!");
            }
            if (c.cargo.size() != cargoBeforeMat || PhysicalCargoCarryService.getTruckBedCrates(data, veh).size() != cargoBeforeMat) {
                throw new AssertionError("materializeConvoy lost convoy bed cargo! expected=" + cargoBeforeMat
                        + ", record=" + c.cargo.size() + ", bed=" + PhysicalCargoCarryService.getTruckBedCrates(data, veh).size());
            }
            if (ve.getEntityIndexOverride() == null || !Integer.valueOf(2).equals(ve.getEntityIndexOverride().apply(fp))) {
                throw new AssertionError("Player seat index override did not reserve Seat 2 HMG! got="
                        + (ve.getEntityIndexOverride() == null ? "null" : ve.getEntityIndexOverride().apply(fp)));
            }
            Entity driverEnt = !c.driverUuid.isBlank() ? ow.getEntity(UUID.fromString(c.driverUuid)) : null;
            Entity loaderEnt = !c.loaderUuid.isBlank() ? ow.getEntity(UUID.fromString(c.loaderUuid)) : null;
            if (driverEnt == null || !driverEnt.isAlive() || driverEnt.isRemoved() || ve.getSeatIndex(driverEnt) != 0) {
                throw new AssertionError("Convoy NPC driver not alive or not seated at Seat 0! got="
                        + (driverEnt == null ? "null" : ("alive=" + driverEnt.isAlive() + ",seat=" + ve.getSeatIndex(driverEnt))));
            }
            if (loaderEnt == null || !loaderEnt.isAlive() || loaderEnt.isRemoved() || ve.getSeatIndex(loaderEnt) != 1) {
                throw new AssertionError("Convoy NPC loader not alive or not seated at Seat 1! got="
                        + (loaderEnt == null ? "null" : ("alive=" + loaderEnt.isAlive() + ",seat=" + ve.getSeatIndex(loaderEnt))));
            }
            // Genuine VehicleEntity#interact + changeSeat + canAddPassenger tests (NOT FakePlayer, NOT just startRiding!):
            // Proves Seat 0 friendly EasyNPC stays mounted, player boards Seat 2, Seat 0/1 switching is blocked even during DWELL_TRANSFER,
            // 2nd player cannot overwrite Seat 2, and empty-hand Shift+RightClick / Crowbar / NameTag are blocked on AI convoys!
            net.minecraft.world.entity.player.Player realTestP1 = new net.minecraft.world.entity.player.Player(
                    ow, ve.blockPosition(), 0.0f,
                    new GameProfile(UUID.nameUUIDFromBytes("Phase3RealRider1".getBytes(StandardCharsets.UTF_8)), "Phase3RealRider1")
            ) {
                @Override public boolean isSpectator() { return false; }
                @Override public boolean isCreative() { return false; }
            };
            net.minecraft.world.entity.player.Player realTestP2 = new net.minecraft.world.entity.player.Player(
                    ow, ve.blockPosition(), 0.0f,
                    new GameProfile(UUID.nameUUIDFromBytes("Phase3RealRider2".getBytes(StandardCharsets.UTF_8)), "Phase3RealRider2")
            ) {
                @Override public boolean isSpectator() { return false; }
                @Override public boolean isCreative() { return false; }
            };
            try {
                realTestP1.setPos(ve.getX(), ve.getY(), ve.getZ());
                realTestP2.setPos(ve.getX(), ve.getY(), ve.getZ());
                realTestP1.setShiftKeyDown(false);
                realTestP2.setShiftKeyDown(false);
                realTestP1.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                realTestP2.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

                // 1) Normal right-click VehicleEntity#interact -> Seat 0 NPC MUST NOT be ejected, Player 1 boards Seat 2 HMG!
                var ir1 = ve.interact(realTestP1, InteractionHand.MAIN_HAND);
                if (ir1 != net.minecraft.world.InteractionResult.CONSUME) {
                    throw new AssertionError("VehicleEntity#interact failed to board Seat 2! result=" + ir1);
                }
                if (driverEnt.getVehicle() != ve || ve.getSeatIndex(driverEnt) != 0) {
                    throw new AssertionError("VehicleEntity#interact ejected Seat 0 EasyNPC driver! veh=" + driverEnt.getVehicle()
                            + ", seat=" + ve.getSeatIndex(driverEnt));
                }
                if (realTestP1.getVehicle() != ve || ve.getSeatIndex(realTestP1) != 2) {
                    throw new AssertionError("VehicleEntity#interact did not place player into Seat 2 HMG! veh=" + realTestP1.getVehicle()
                            + ", seat=" + ve.getSeatIndex(realTestP1));
                }

                // 2) Seat-switch lock: changeSeat to Seat 0 or Seat 1 MUST fail EVEN WHILE loader is dismounted (DWELL_TRANSFER)!
                if (ve.changeSeat(realTestP1, 0) || ve.changeSeat(realTestP1, 1)) {
                    throw new AssertionError("Player was allowed to changeSeat into Seat 0 or Seat 1 on AI convoy!");
                }
                loaderEnt.stopRiding();
                if (ve.changeSeat(realTestP1, 1)) {
                    throw new AssertionError("Player was allowed to changeSeat into vacant Seat 1 while loader dismounted!");
                }

                // 3) 2nd player while loader is dismounted CANNOT board or overwrite Player 1 in Seat 2!
                var ir2 = ve.interact(realTestP2, InteractionHand.MAIN_HAND);
                if (ir2 != net.minecraft.world.InteractionResult.PASS || realTestP2.getVehicle() != null) {
                    throw new AssertionError("2nd player boarded AI convoy while Seat 2 occupied and loader dismounted! res=" + ir2);
                }
                if (realTestP1.getVehicle() != ve || ve.getSeatIndex(realTestP1) != 2 || driverEnt.getVehicle() != ve) {
                    throw new AssertionError("2nd player interact corrupted Seat 0 driver or Seat 2 player!");
                }

                // 4) Empty-hand Shift+RightClick + NameTag + Crowbar blocked on AI convoy!
                realTestP2.setShiftKeyDown(true);
                var irShift = ve.interact(realTestP2, InteractionHand.MAIN_HAND);
                if (irShift != net.minecraft.world.InteractionResult.PASS) {
                    throw new AssertionError("Empty-hand Shift+RightClick was not blocked on AI convoy! res=" + irShift);
                }
                realTestP2.setShiftKeyDown(false);
                ItemStack nameTag = new ItemStack(net.minecraft.world.item.Items.NAME_TAG);
                nameTag.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal("IllegalRename"));
                realTestP2.setItemInHand(InteractionHand.MAIN_HAND, nameTag);
                var irTag = ve.interact(realTestP2, InteractionHand.MAIN_HAND);
                if (irTag != net.minecraft.world.InteractionResult.PASS || ve.hasCustomName()) {
                    throw new AssertionError("NameTag rename was not blocked on AI convoy! res=" + irTag);
                }
                var crowbarItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:crowbar"));
                if (crowbarItem != net.minecraft.world.item.Items.AIR) {
                    realTestP2.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(crowbarItem));
                    var irCrow = ve.interact(realTestP2, InteractionHand.MAIN_HAND);
                    if (irCrow != net.minecraft.world.InteractionResult.PASS) {
                        throw new AssertionError("Crowbar interact was not blocked on AI convoy! res=" + irCrow);
                    }
                }
                var vKeyItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:vehicle_key"));
                if (vKeyItem != net.minecraft.world.item.Items.AIR) {
                    realTestP2.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(vKeyItem));
                    var irKey = ve.interact(realTestP2, InteractionHand.MAIN_HAND);
                    if (irKey != net.minecraft.world.InteractionResult.PASS || ve.getLocked()) {
                        throw new AssertionError("VehicleKey IVehicleInteract was not blocked on AI convoy! res=" + irKey + ", locked=" + ve.getLocked());
                    }
                }
                realTestP2.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

                // 4b) Client/post-reload Seat-2 invariant: EVEN WITH entityIndexOverride==null AND loader dismounted (Seat 1 vacant),
                //     SuperbWarfareVehicleMixin#getEntityIndexOverride MUST still place a boarding player in Seat 2 HMG (NEVER Seat 1)!
                realTestP1.stopRiding();
                var savedOverride = ve.getEntityIndexOverride();
                try {
                    ve.setEntityIndexOverride(null);
                    var irDwellBoard = ve.interact(realTestP1, InteractionHand.MAIN_HAND);
                    if (irDwellBoard != net.minecraft.world.InteractionResult.CONSUME
                            || driverEnt.getVehicle() != ve || ve.getSeatIndex(driverEnt) != 0
                            || realTestP1.getVehicle() != ve || ve.getSeatIndex(realTestP1) != 2) {
                        throw new AssertionError("Boarding AI convoy while loader dismounted & entityIndexOverride==null failed Seat-2 lock! res="
                                + irDwellBoard + ", drvSeat=" + ve.getSeatIndex(driverEnt) + ", p1Seat=" + ve.getSeatIndex(realTestP1));
                    }
                } finally {
                    ve.setEntityIndexOverride(savedOverride);
                }

                // 5) Non-convoy friendly EasyNPC-driven vehicle ALSO protects its Seat 0 driver on VehicleEntity#interact!
                Entity escortVeh = pTruckType != null ? pTruckType.create(ow) : null;
                EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
                Entity escortDriver = (npcType != null && npcType != EntityType.PIG) ? npcType.create(ow) : null;
                if (escortVeh instanceof VehicleEntity eve && escortDriver != null) {
                    try {
                        escortVeh.moveTo(ve.getX() + 5.0, ve.getY(), ve.getZ());
                        escortDriver.moveTo(ve.getX() + 5.0, ve.getY(), ve.getZ());
                        ow.addFreshEntity(escortVeh);
                        ow.addFreshEntity(escortDriver);
                        escortDriver.startRiding(eve, true);
                        var irEscort = eve.interact(realTestP2, InteractionHand.MAIN_HAND);
                        if (irEscort != net.minecraft.world.InteractionResult.CONSUME
                                || escortDriver.getVehicle() != eve || eve.getSeatIndex(escortDriver) != 0
                                || realTestP2.getVehicle() != eve || eve.getSeatIndex(realTestP2) == 0) {
                            throw new AssertionError("Non-convoy friendly EasyNPC vehicle failed anti-eject! res=" + irEscort
                                    + ", drvSeat=" + eve.getSeatIndex(escortDriver) + ", p2Seat=" + eve.getSeatIndex(realTestP2));
                        }
                    } finally {
                        realTestP2.stopRiding();
                        escortDriver.stopRiding();
                        escortDriver.discard();
                        PlayerFleetService.onVehicleDestroyed(escortVeh);
                        escortVeh.discard();
                    }
                }

                // Remount loader and verify forced teardown succeeds cleanly even when Seat 2 is occupied
                loaderEnt.startRiding(ve, true);
                SupplyConvoyManager.dematerializeConvoy(ow, data, c, true);
                if (!c.virtualMode || !c.vehicleUuid.isBlank()) {
                    throw new AssertionError("Forced dematerializeConvoy failed while Seat 2 passenger was riding!");
                }
            } finally {
                realTestP1.stopRiding();
                realTestP2.stopRiding();
            }
            // Re-materialize cleanly for subsequent cargo/turnback checks
            SupplyConvoyManager.materializeConvoy(ow, data, c);
            veh = ow.getEntity(UUID.fromString(c.vehicleUuid));
            if (!(veh instanceof VehicleEntity ve2) || c.virtualMode) {
                throw new AssertionError("Convoy failed to re-materialize after forced teardown test");
            }
            ve = ve2;

            // Double-packet Shift+RightClick truck bed load/unload anti-toggle check
            var origCargo = List.copyOf(c.cargo);
            PhysicalCargoCarryService.setTruckBedCrates(ow, data, ve, List.of(
                    new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, 3, 12, op.outpostId)
            ));
            fp.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            fp.setShiftKeyDown(true);
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(fp, InteractionHand.MAIN_HAND, ve, Vec3.ZERO));
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(fp, InteractionHand.MAIN_HAND, ve));
            if (!PhysicalCargoCarryService.isCarryingCrate(data, fp.getUUID())
                    || !PhysicalCargoCarryService.getTruckBedCrates(data, ve).isEmpty()) {
                throw new AssertionError("Double-packet Shift+RightClick toggled truck crate back instead of deduplicating!");
            }
            data.getLogisticsStore().removeCarriedCrate(fp.getUUID());
            PhysicalCargoCarryService.syncPlayerCarryToClients(fp, null);
            PhysicalCargoCarryService.setTruckBedCrates(ow, data, ve, origCargo);
            fp.setShiftKeyDown(false);
            if (ve.getPassengers().size() < 2) {
                throw new AssertionError("Convoy NPC driver + loader did not mount VehicleEntity");
            }

            // Virtual dematerialize -> virtual transit steps smoothly without chunk loading
            SupplyConvoyManager.dematerializeConvoy(ow, data, c);
            if (!c.virtualMode) throw new AssertionError("Convoy failed to dematerialize to virtualMode");
            double x0 = c.x, z0 = c.z;
            ConvoyKinematicsLogic.advanceVirtualAlongWaypoints(c, cfg, 20);
            if (Math.hypot(c.x - x0, c.z - z0) < 2.0) {
                throw new AssertionError("Virtual convoy did not advance along waypoints");
            }

            // Test MINE_SPUR_ROAD completion bump & damaged-road detour + turnback FSM
            c.distSinceJunction = 10.0;
            SupplyConvoyManager.triggerTurnbackOrDetour(ow, data, c, cfg, "probe_short_reverse");
            if (c.state != LogisticsStore.ConvoyFsmState.REVERSING) {
                throw new AssertionError("Short distance did not trigger REVERSING");
            }
            c.distSinceJunction = 45.0;
            SupplyConvoyManager.triggerTurnbackOrDetour(ow, data, c, cfg, "probe_three_point");
            if (c.state != LogisticsStore.ConvoyFsmState.THREE_POINT_TURN) {
                throw new AssertionError("Long distance did not trigger THREE_POINT_TURN");
            }
            // Restore clean transit state for part2 persistence test
            SupplyConvoyManager.replanActiveMission(data, c, cfg);
            return "hqWaypoints=" + c.waypoints.size() + ",seat2=ok,virtualStep=ok,turnback=ok";
        });

        record(run, "outpost_roadside_pad_and_bay_geometry", () -> {
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            StructureRegistry.StructureEntry entry = data.getStructureRegistry().get(op.outpostId);
            if (entry == null) throw new AssertionError("Outpost entry missing: " + op.outpostId);
            ow.setChunkForced(op.padX >> 4, op.padZ >> 4, true);
            run.forcedChunks.add(new ChunkPos(op.padX >> 4, op.padZ >> 4));
            ow.setChunkForced(((int) Math.floor(op.bayX)) >> 4, ((int) Math.floor(op.bayZ)) >> 4, true);
            run.forcedChunks.add(new ChunkPos(((int) Math.floor(op.bayX)) >> 4, ((int) Math.floor(op.bayZ)) >> 4));
            op.padPlatformBuilt = false;
            if (op.padOreCrateTiers.isEmpty()) op.padOreCrateTiers.add(op.tier);
            SupplyConvoyManager.syncOutpostPadBlocks(ow, data, op);

            int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(entry);
            boolean bayOutKeep = op.bayX < keep[0] || op.bayX > keep[2] || op.bayZ < keep[1] || op.bayZ > keep[3];
            boolean padOutKeep = op.padX < keep[0] || op.padX > keep[2] || op.padZ < keep[1] || op.padZ > keep[3];
            double bayFromRoadJoin = Math.hypot(op.bayX - op.roadJoinX, op.bayZ - op.roadJoinZ);
            if (!bayOutKeep || !padOutKeep) {
                throw new AssertionError("Outpost red-box bay/pad overlapped inner fortress masonry keepout!");
            }
            if (bayFromRoadJoin < 6.5) {
                throw new AssertionError("Outpost bay sits too close to driveway centerline! distFromRoadJoin=" + bayFromRoadJoin);
            }
            var td = BlueprintManifest.get().templates().get(entry.blueprintId());
            int expectedFloorY = entry.originY() + (td != null ? td.groundY() : 0);
            if (op.padY != expectedFloorY + 1) {
                throw new AssertionError("Outpost red-box terrace NOT flush with driveway floorY+1! got=" + op.padY + " expected=" + (expectedFloorY + 1));
            }
            BlockPos padFloor = new BlockPos(op.padX, op.padY - 1, op.padZ);
            if (ow.getBlockState(padFloor).isAir()) {
                throw new AssertionError("Outpost 3x3 cargo pad floor is missing at " + padFloor);
            }
            BlockPos crate0 = new BlockPos(op.padX - 1, op.padY, op.padZ - 1);
            if (!ow.getBlockState(crate0).is(StarfallRegistry.RAW_ORE_CRATE.get())) {
                throw new AssertionError("Outpost RAW_ORE_CRATE missing on leveled pad at " + crate0);
            }
            return String.format("redBoxFlush=ok,padY=%d,roadOffset=%.1f", op.padY, bayFromRoadJoin);
        });

        record(run, "physical_convoy_no_wall_clip_no_sink_no_jitter", () -> {
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            op.padOreCrateTiers.clear();
            op.padOreCrateTiers.add(op.tier);
            op.padOreCrateTiers.add(op.tier);
            op.upkeepSecondsRemaining = 200.0;
            SupplyConvoyManager.syncOutpostPadBlocks(ow, data, op);

            var c = new LogisticsStore.ConvoyMissionRecord(store.allocateConvoyId());
            store.putConvoy(c);
            store.getHq().upkeepCrateStock = Math.max(2, store.getHq().upkeepCrateStock);
            var disp = SupplyConvoyManager.startConvoyMissionToOutpost(ow, data, c, op.outpostId, true, cfg);
            if (!disp.ok()) throw new AssertionError("Fidelity convoy dispatch failed: " + disp.message());

            // Verify 0 solid wall overlaps across full outbound HQ->gate->road->bay waypoints first
            int outWallHits = 0;
            for (int i = 0; i < c.waypoints.size(); i++) {
                double[] wp = c.waypoints.get(i);
                if (HqAStarPlanner.isPointInsideAnyStructureObstacle(data.getStructureRegistry(), wp[0], wp[2])) {
                    outWallHits++;
                }
            }
            if (outWallHits > 0) {
                throw new AssertionError("Convoy outbound route waypoints intersect structure walls! hits=" + outWallHits);
            }

            // Force-load outpost roadJoin, approach, bay, and pad chunks; start at roadJoin turning into the red-box bay!
            ow.setChunkForced(((int) Math.floor(op.roadJoinX)) >> 4, ((int) Math.floor(op.roadJoinZ)) >> 4, true);
            run.forcedChunks.add(new ChunkPos(BlockPos.containing(op.roadJoinX, op.bayY, op.roadJoinZ)));
            ow.setChunkForced(((int) Math.floor(op.approachX)) >> 4, ((int) Math.floor(op.approachZ)) >> 4, true);
            run.forcedChunks.add(new ChunkPos(BlockPos.containing(op.approachX, op.bayY, op.approachZ)));
            ow.setChunkForced(((int) Math.floor(op.bayX)) >> 4, ((int) Math.floor(op.bayZ)) >> 4, true);
            run.forcedChunks.add(new ChunkPos(BlockPos.containing(op.bayX, op.bayY, op.bayZ)));
            ow.setChunkForced(op.padX >> 4, op.padZ >> 4, true);
            run.forcedChunks.add(new ChunkPos(op.padX >> 4, op.padZ >> 4));

            // Start further back at approach (approach -> roadJoin -> bay along Proposal C spline + RPP!)
            c.x = op.approachX;
            c.z = op.approachZ;
            c.y = op.bayY;
            c.headingYaw = op.bayYaw;
            c.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
            c.waypoints.clear();
            c.waypoints.add(new double[]{op.approachX, op.bayY, op.approachZ, 1.0});
            c.waypoints.add(new double[]{op.roadJoinX, op.bayY, op.roadJoinZ, 1.0});
            c.waypoints.add(new double[]{0.5 * (op.roadJoinX + op.bayX), op.bayY, 0.5 * (op.roadJoinZ + op.bayZ), 1.0});
            c.waypoints.add(new double[]{op.bayX, op.bayY, op.bayZ, 1.0});
            c.wpIdx = 0;
            c.splineS = 0.0;
            SupplyConvoyManager.invalidateConvoySpline(c.convoyId);

            SupplyConvoyManager.materializeConvoy(ow, data, c);
            try {
                if (c.vehicleUuid.isBlank()) {
                    throw new AssertionError("materializeConvoy skipped; areEntitiesLoaded="
                            + ow.areEntitiesLoaded(ChunkPos.asLong(((int) Math.floor(c.x)) >> 4, ((int) Math.floor(c.z)) >> 4))
                            + ", pos=(" + c.x + "," + c.y + "," + c.z + ")");
                }
                Entity veh = ow.getEntity(UUID.fromString(c.vehicleUuid));
                if (veh == null) throw new AssertionError("Fidelity convoy entity null");

                double maxSink = 0.0;
                String maxSinkDiag = "";
                double maxYawStep = 0.0;
                float maxServerYawLag = 0.0f;
                float maxPitch = 0.0f;
                float maxParkedPitch = 0.0f;
                double maxLoaderDeltaY = 0.0;
                int arrivalTicks = -1;
                int hullWallHits = 0;
                String firstWallHit = "";
                int bedAtStart = c.cargo.size(); // 1 upkeep crate
                boolean sawBedDropToZero = false;
                boolean sawBedGrow = false;
                double parkedMinY = Double.MAX_VALUE;
                double parkedMaxY = -Double.MAX_VALUE;

                for (int tick = 0; tick < 800; tick++) {
                    double prevYaw = c.headingYaw;
                    c.lastPhysicalStepTick = -1L; // Allow stepping across simulated ticks inside single selftest tick
                    Entity vTick = !c.vehicleUuid.isBlank() ? ow.getEntity(UUID.fromString(c.vehicleUuid)) : null;
                    if (vTick != null && vTick.isAlive()) {
                        vTick.baseTick(); // Runs pre-baseTick Proposal C kinematics -> handleClientSync()!
                        if (vTick instanceof VehicleEntity vtVe) {
                            float lag = Math.abs(net.minecraft.util.Mth.wrapDegrees(vtVe.getServerYaw() - vtVe.getYRot()));
                            if (lag > maxServerYawLag) maxServerYawLag = lag;
                        }
                    }
                    // Fallback only if pre-baseTick didn't step (e.g. virtual/re-materialized)
                    if (c.lastPhysicalStepTick != ow.getGameTime()) {
                        c.lastPhysicalStepTick = ow.getGameTime();
                        SupplyConvoyManager.stepPhysicalConvoy(ow, data, c, 0, cfg);
                    }
                    double dyaw = Math.abs(ConvoyKinematicsLogic.wrapDeg(c.headingYaw - prevYaw));
                    if (c.state == LogisticsStore.ConvoyFsmState.TRANSIT_ROAD && dyaw > maxYawStep) {
                        maxYawStep = dyaw;
                    }
                    if (c.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN || c.state == LogisticsStore.ConvoyFsmState.REVERSING) break;
                    Entity vNow = !c.vehicleUuid.isBlank() ? ow.getEntity(UUID.fromString(c.vehicleUuid)) : null;
                    if (vNow != null && vNow.isAlive()) {
                        double supY = SupplyConvoyManager.resolveVehicleSupportY(ow, vNow.getX(), vNow.getZ(), vNow.getYRot(), vNow.getY());
                        double sink = Math.abs(vNow.getY() - supY);
                        if (sink > maxSink) {
                            maxSink = sink;
                            maxSinkDiag = String.format("tick=%d,st=%s,cy=%.2f,vy=%.2f,supY=%.2f,pos=(%.2f,%.2f)",
                                    tick, c.state, c.y, vNow.getY(), supY, vNow.getX(), vNow.getZ());
                        }
                        maxPitch = Math.max(maxPitch, Math.abs(vNow.getXRot()));

                        // Check zero solid full-block wall overlap inside truck horizontal hull
                        for (double dx : new double[]{-0.8, 0.0, 0.8}) {
                            for (double dz : new double[]{-0.8, 0.0, 0.8}) {
                                for (double dy : new double[]{0.6, 1.5}) {
                                    BlockPos bp = BlockPos.containing(vNow.getX() + dx, vNow.getY() + dy, vNow.getZ() + dz);
                                    var bs = ow.getBlockState(bp);
                                    if (!bs.isAir() && !bs.canBeReplaced() && !bs.liquid()) {
                                        var shape = bs.getCollisionShape(ow, bp);
                                        if (!shape.isEmpty() && shape.max(Direction.Axis.Y) > 0.65) {
                                            hullWallHits++;
                                            if (firstWallHit.isEmpty()) {
                                                firstWallHit = bp + ":" + BuiltInRegistries.BLOCK.getKey(bs.getBlock());
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (c.state == LogisticsStore.ConvoyFsmState.DWELL_TRANSFER) {
                            if (arrivalTicks < 0) arrivalTicks = tick;
                            parkedMinY = Math.min(parkedMinY, vNow.getY());
                            parkedMaxY = Math.max(parkedMaxY, vNow.getY());
                            maxParkedPitch = Math.max(maxParkedPitch, Math.abs(vNow.getXRot()));
                            if (!c.loaderUuid.isBlank()) {
                                Entity ldr = ow.getEntity(UUID.fromString(c.loaderUuid));
                                if (ldr != null && ldr.isAlive() && !ldr.isPassenger()) {
                                    maxLoaderDeltaY = Math.max(maxLoaderDeltaY, Math.abs(ldr.getY() - op.padY));
                                }
                            }
                            if (c.cargo.isEmpty()) sawBedDropToZero = true;
                            if (!c.cargo.isEmpty() && FleetPolicyLogic.CRATE_RAW_ORE.equals(c.cargo.get(0).crateId())) {
                                sawBedGrow = true;
                            }
                        }
                    }
                }
                if (arrivalTicks < 0 || arrivalTicks > 150) {
                    throw new AssertionError("Convoy failed to dock cleanly without circling! arrivalTicks=" + arrivalTicks
                            + ", state=" + c.state + ", reason=" + c.blockedReason
                            + ", pos=(" + String.format("%.1f,%.1f,%.1f", c.x, c.y, c.z) + ")"
                            + ", bay=(" + String.format("%.1f,%.1f,%.1f", op.bayX, op.bayY, op.bayZ) + ")");
                }
                if (maxYawStep > 6.5) {
                    throw new AssertionError("Convoy spun faster than physical Ackermann limit! maxYawStep=" + maxYawStep);
                }
                if (maxServerYawLag > 0.05f) {
                    throw new AssertionError("SERVER_YAW lagged behind entity YRot! maxLag=" + maxServerYawLag);
                }
                if (maxPitch > 8.0f || maxParkedPitch >= 0.01f) {
                    throw new AssertionError("Convoy wheelie pitch detected! maxPitch=" + maxPitch + ", maxParkedPitch=" + maxParkedPitch);
                }
                if (maxLoaderDeltaY > 0.35) {
                    throw new AssertionError("Loader NPC stood above/below terrace floor (hood clipping)! maxLoaderDeltaY=" + maxLoaderDeltaY);
                }
                if (hullWallHits > 0) {
                    throw new AssertionError("Convoy truck hull intersected solid wall blocks! hits=" + hullWallHits + ", first=" + firstWallHit);
                }
                if (maxSink > 0.25) {
                    throw new AssertionError("Convoy truck sank/floated relative to true VoxelShape support! maxDelta=" + maxSink + " [" + maxSinkDiag + "]");
                }
                double parkJitter = parkedMaxY > parkedMinY ? (parkedMaxY - parkedMinY) : 0.0;
                if (parkJitter > 0.05) {
                    throw new AssertionError("Convoy truck jittered vertically while parked in bay! jitter=" + parkJitter);
                }
                boolean departed = (c.state == LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN || c.state == LogisticsStore.ConvoyFsmState.REVERSING);
                if (!departed || !sawBedDropToZero || !sawBedGrow) {
                    throw new AssertionError("1-by-1 NPC bay transfer incomplete! state=" + c.state
                            + ", pos=(" + String.format("%.1f,%.1f,%.1f", c.x, c.y, c.z)
                            + "), bay=(" + String.format("%.1f,%.1f,%.1f", op.bayX, op.bayY, op.bayZ)
                            + "), blocked=" + c.blockedReason + ", ticks=" + c.blockedTicks
                            + ", phase=" + c.transferPhase + ", cargo=" + c.cargo.size()
                            + ", bedStart=" + bedAtStart + ", sawDrop=" + sawBedDropToZero + ", sawGrow=" + sawBedGrow);
                }
                // Verify 0 solid wall overlaps across return-leg waypoints
                int retWallHits = 0;
                for (int i = 0; i < c.waypoints.size(); i++) {
                    double[] wp = c.waypoints.get(i);
                    if (HqAStarPlanner.isPointInsideAnyStructureObstacle(data.getStructureRegistry(), wp[0], wp[2])) {
                        retWallHits++;
                    }
                }
                if (retWallHits > 0) {
                    throw new AssertionError("Convoy return-leg waypoints intersect structure walls! hits=" + retWallHits);
                }
                if (op.upkeepSecondsRemaining <= 250.0) {
                    throw new AssertionError("Upkeep crate was not delivered to outpost during transfer!");
                }
                if (c.cargo.size() != 2 || !op.padOreCrateTiers.isEmpty()) {
                    throw new AssertionError("Raw ore crates not loaded 1-by-1 cleanly! cargo=" + c.cargo.size() + ", padLeft=" + op.padOreCrateTiers.size());
                }
                return String.format("arrive=%dt,maxYaw=%.2f,yawLag=%.3f,maxPitch=%.2f,npcDy=%.2f,outWall=0,retWall=0,hullWall=0,maxSink=%.3f,parkJitter=%.3f,depart=%s",
                        arrivalTicks, maxYawStep, maxServerYawLag, maxPitch, maxLoaderDeltaY, maxSink, parkJitter, c.state);
            } finally {
                SupplyConvoyManager.dematerializeConvoy(ow, data, c, true);
                store.releaseAllBaysForConvoy(c.convoyId);
                store.removeConvoy(c.convoyId);
            }
        });

        record(run, "outpost_two_convoy_roadside_queueing", () -> {
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            var c1 = new LogisticsStore.ConvoyMissionRecord(store.allocateConvoyId());
            var c2 = new LogisticsStore.ConvoyMissionRecord(store.allocateConvoyId());
            store.putConvoy(c1);
            store.putConvoy(c2);
            try {
                c1.targetOutpostId = op.outpostId;
                c1.state = LogisticsStore.ConvoyFsmState.DWELL_TRANSFER;
                c1.x = op.bayX; c1.y = op.bayY; c1.z = op.bayZ;
                store.tryReserveBay("outpost:" + op.outpostId, c1.convoyId);

                c2.targetOutpostId = op.outpostId;
                c2.returnLeg = false;
                c2.state = LogisticsStore.ConvoyFsmState.TRANSIT_ROAD;
                c2.x = op.approachX; c2.y = op.bayY; c2.z = op.approachZ;
                c2.waypoints.add(new double[]{op.bayX, op.bayY, op.bayZ, 1.0});
                c2.wpIdx = 0;

                // Tick convoy manager -> c2 must stop cleanly in QUEUED_BAY outside c1!
                SupplyConvoyManager.onServerTickPost(new ServerTickEvent.Post(() -> true, srv));
                if (c2.state != LogisticsStore.ConvoyFsmState.QUEUED_BAY) {
                    throw new AssertionError("Second convoy did not enter QUEUED_BAY when bay occupied! got=" + c2.state);
                }
                double sep = Math.hypot(c2.x - c1.x, c2.z - c1.z);
                if (sep < 6.0) {
                    throw new AssertionError("Queued convoy overlapped occupied bay truck! sep=" + sep);
                }
                return String.format("queuedState=QUEUED_BAY,separation=%.1fm", sep);
            } finally {
                store.releaseAllBaysForConvoy(c1.convoyId);
                store.releaseAllBaysForConvoy(c2.convoyId);
                store.removeConvoy(c1.convoyId);
                store.removeConvoy(c2.convoyId);
            }
        });

        record(run, "hot_reload_and_core_zero_conservation", () -> {
            // 1. Test /starfall reload
            Path cfgDir = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get().resolve("starfall");
            var relRes = StarfallConfig.reload(cfgDir);
            if (!relRes.ok() || !relRes.loadedFiles().contains("logistics.json")) {
                throw new AssertionError("StarfallConfig.reload did not reload logistics.json: " + relRes.errors());
            }

            // 2. Capture clean Day 1 snapshot, create post-dawn alloy + ground crate + post-dawn loaded truck, then trigger core_zero!
            int dawnPool = store.getHq().refinedAlloyPool;
            int dawnFleetCount = store.countFleetVehicles();
            CoreCampaignManager.captureDawnSnapshot(srv, data, 1, 0L);

            store.getHq().refinedAlloyPool += 50; // post-dawn illicit gain
            BlockPos postCrate = new BlockPos(store.getHq().dockPadX + 2, store.getHq().dockPadY, store.getHq().dockPadZ + 2);
            ow.setChunkForced(postCrate.getX() >> 4, postCrate.getZ() >> 4, true);
            run.forcedChunks.add(new ChunkPos(postCrate));
            PhysicalCargoCarryService.placeCrateBlockInWorld(ow, data, postCrate, FleetPolicyLogic.CRATE_RAW_ORE, 5, 25, "test", 1);

            EntityType<?> truckType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("superbwarfare:sodayo_pick_up_hmg"));
            Entity postTruck = truckType.create(ow, null, postCrate.offset(2, 0, 2), MobSpawnType.EVENT, true, false);
            if (postTruck == null) throw new AssertionError("Failed spawning post-dawn truck for core_zero test");
            postTruck.moveTo(postCrate.getX() + 2.5, postCrate.getY(), postCrate.getZ() + 2.5);
            ow.addFreshEntity(postTruck);
            PhysicalCargoCarryService.setTruckBedCrates(ow, data, postTruck, List.of(
                    new LogisticsStore.CargoItem(FleetPolicyLogic.CRATE_RAW_ORE, 5, 25, "test")
            ));

            var rbRes = CoreCampaignManager.triggerCoreZeroRollback(srv);
            if (!rbRes.ok()) throw new AssertionError("triggerCoreZeroRollback failed: " + rbRes.message());
            // While pendingDawnRestoreDay > 0, logistics claim & crate break must guard cleanly (anti-dupe during multi-tick restore)
            if (data.getPendingDawnRestoreDay() > 0) {
                int blockedClaim = srv.getCommands().getDispatcher().execute("starfall logistics claim ingots 1", fp.createCommandSourceStack());
                if (blockedClaim != 0) {
                    throw new AssertionError("/starfall logistics claim succeeded during active DAWN_RESTORE window!");
                }
                var brkEv = new net.neoforged.neoforge.event.level.BlockEvent.BreakEvent(ow, postCrate, ow.getBlockState(postCrate), fp);
                NeoForge.EVENT_BUS.post(brkEv);
                if (!brkEv.isCanceled()) {
                    throw new AssertionError("BlockEvent.BreakEvent on crate was not canceled during active DAWN_RESTORE window!");
                }
            }
            BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());

            // Verify UPKEEP_SUPPLY_CRATE survival drop fallback emits a protected ItemEntity drop
            List<ItemEntity> upkeepDrops = new ArrayList<>();
            ow.setBlock(postCrate, StarfallRegistry.UPKEEP_SUPPLY_CRATE.get().defaultBlockState(), 3);
            var dropEv = new net.neoforged.neoforge.event.level.BlockDropsEvent(
                    ow, postCrate, StarfallRegistry.UPKEEP_SUPPLY_CRATE.get().defaultBlockState(),
                    null, upkeepDrops, fp, ItemStack.EMPTY);
            NeoForge.EVENT_BUS.post(dropEv);
            ow.setBlock(postCrate, Blocks.AIR.defaultBlockState(), 3);
            if (upkeepDrops.size() != 1 || !upkeepDrops.get(0).getTags().contains("starfall_strategic_crate")) {
                throw new AssertionError("UPKEEP_SUPPLY_CRATE block drop fallback missing protected crate ItemEntity! count=" + upkeepDrops.size());
            }

            if (store.getHq().refinedAlloyPool != dawnPool) {
                throw new AssertionError("core_zero failed to roll back refinedAlloyPool: got=" + store.getHq().refinedAlloyPool + " expected=" + dawnPool);
            }
            if (!ow.getBlockState(postCrate).isAir()) {
                throw new AssertionError("core_zero failed to remove post-dawn logistics ground crate!");
            }
            if (!postTruck.isRemoved() || store.countFleetVehicles() != dawnFleetCount) {
                throw new AssertionError("core_zero failed to discard post-dawn loaded fleet truck! removed=" + postTruck.isRemoved() + ", fleet=" + store.countFleetVehicles());
            }
            return "reload=ok,coreZeroPool=" + store.getHq().refinedAlloyPool + ",postCrateRemoved=true,postTruckRolledBack=true";
        });
    }

    private static void executePart2Checks(
            PendingRun run, MinecraftServer srv, ServerLevel ow, CampaignSavedData data
    ) {
        record(run, "cold_restart_logistics_persistence", () -> {
            LogisticsStore store = data.getLogisticsStore();
            if (store.allOutposts().isEmpty()) {
                throw new AssertionError("Outpost logistics lost after cold restart");
            }
            if (store.allConvoys().isEmpty()) {
                throw new AssertionError("Convoys lost after cold restart");
            }
            if (store.countFleetVehicles() == 0) {
                throw new AssertionError("Player fleet vehicles lost after cold restart");
            }
            int hqRoads = data.getStructureRegistry().listByKind(StructureRegistry.StructureKind.HQ_INTERNAL_ROAD).size();
            if (hqRoads < 4) {
                throw new AssertionError("Persisted HQ_INTERNAL_ROAD entries lost after cold restart! got=" + hqRoads);
            }
            // Verify zero duplicate convoy entities
            Set<String> seenTags = new java.util.HashSet<>();
            int unitCount = 0;
            for (Entity e : ow.getAllEntities()) {
                if (e.getTags().contains("starfall_convoy_unit")) {
                    unitCount++;
                    for (String t : e.getTags()) {
                        if (t.startsWith("starfall_convoy_id_") && !seenTags.add(t)) {
                            throw new AssertionError("Duplicate physical convoy entity after cold restart: " + t);
                        }
                    }
                }
            }
            return "outposts=" + store.allOutposts().size()
                    + ",convoys=" + store.allConvoys().size()
                    + ",fleet=" + store.countFleetVehicles()
                    + ",loadedConvoyEntities=" + unitCount;
        });
        finishReport(run.src, srv, run.stage, run.checks, run.allPass);
    }

    private static void executeTerrainVariantChecks(
            PendingRun run, MinecraftServer srv, ServerLevel ow, CampaignSavedData data
    ) {
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        OutpostLogisticsLogic.syncFromRegistry(store, data.getStructureRegistry(), BlueprintManifest.get(), cfg);

        record(run, "terrain_" + run.mode.id() + "_convoy_and_outpost_loop", () -> {
            if (store.allOutposts().isEmpty()) {
                throw new AssertionError("No friendly outposts synced on terrain " + run.mode);
            }
            LogisticsStore.OutpostLogisticsState op = store.allOutposts().iterator().next();
            var c = new LogisticsStore.ConvoyMissionRecord(store.allocateConvoyId());
            store.putConvoy(c);
            var res = SupplyConvoyManager.startConvoyMissionToOutpost(ow, data, c, op.outpostId, true, cfg);
            if (!res.ok()) {
                ConvoyRoadGraph g = SupplyConvoyManager.getRoadGraph(data);
                throw new AssertionError("Convoy routing failed on " + run.mode + ": " + res.message()
                        + " [nodes=" + g.nodes().size() + ", edges=" + g.edges().size()
                        + ", bay=(" + op.bayX + "," + op.bayY + "," + op.bayZ + ")]");
            }
            ConvoyKinematicsLogic.advanceVirtualAlongWaypoints(c, cfg, 15);
            return "mode=" + run.mode.id() + ",outpost=" + op.outpostId + ",waypoints=" + c.waypoints.size();
        });
    }

    private static void forceBlockAir(ServerLevel ow, BlockPos pos) {
        if (!ow.getBlockState(pos).isAir()) {
            ow.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }
    }

    private static void record(PendingRun run, String name, CheckBody body) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        try {
            String detail = body.run();
            item.put("ok", true);
            item.put("detail", detail);
        } catch (Throwable ex) {
            run.allPass = false;
            item.put("ok", false);
            item.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
            LOGGER.error("[Phase3Selftest] Check '{}' failed", name, ex);
        }
        run.checks.add(item);
    }

    private static int finishReport(
            CommandSourceStack src,
            MinecraftServer srv,
            String stage,
            List<Map<String, Object>> checks,
            boolean allPass
    ) {
        try {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("stage", stage);
            report.put("allPass", allPass);
            report.put("checks", checks);
            Path out = srv.getServerDirectory().resolve("phase3_world_report_" + stage + ".json");
            Files.writeString(out, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ex) {
            LOGGER.error("Failed writing phase3 selftest report", ex);
        }

        if (allPass) {
            src.sendSuccess(() -> Component.literal("[SELFTEST_PASS] phase3 " + stage + " (" + checks.size() + " checks)"), false);
            return 1;
        }
        src.sendFailure(Component.literal("[SELFTEST_FAIL] phase3 " + stage));
        return 0;
    }
}
