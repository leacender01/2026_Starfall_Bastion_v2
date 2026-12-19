package com.starfall.bastion.defense;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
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
import java.util.UUID;

/**
 * Automated Phase 4 real-world NeoForge selftest runner for isolated probe servers.
 * Stages: plains_part1, plains_part2_restart, mountain, sea.
 */
public final class Phase4WorldSelftest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallSelftest");
    private static final UUID PROBE_UUID = UUID.fromString("00000000-0000-4000-8000-00000000a401");

    private static PendingRun pending = null;

    private static final class PendingRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        int ticksWaited = 0;

        PendingRun(CommandSourceStack src, String stage, TerrainMode mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
        }
    }

    private Phase4WorldSelftest() {}

    public static int start(CommandSourceStack src, String rawStage) {
        String stage = (rawStage == null || rawStage.isBlank()) ? "plains_part1" : rawStage.trim().toLowerCase();
        MinecraftServer srv = src.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);

        TerrainMode mode = TerrainMode.PLAINS;
        if ("mountain".equals(stage)) mode = TerrainMode.MOUNTAIN;
        else if ("sea".equals(stage)) mode = TerrainMode.SEA;

        if ("plains_part2_restart".equals(stage)) {
            runRestartVerify(src, srv, ow, data);
            return 1;
        }

        // Fresh campaign setup for part1 / mountain / sea
        data.setDifficulty(DifficultyId.STANDARD);
        CoreCampaignManager.rerollSite(srv, mode);
        var confirmRes = CoreCampaignManager.confirmSite(srv);
        if (!confirmRes.ok()) {
            writeAndEmit(src, stage, false, List.of(check("confirmSite", false, confirmRes.message())));
            return 0;
        }
        CoreCampaignManager.startCampaign(srv);
        pending = new PendingRun(src, stage, mode);
        return 1;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        PendingRun run = pending;
        if (run == null) return;
        run.ticksWaited++;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs != null && !hqs.hqBuildComplete()) {
            BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
        }
        if (hqs == null || !hqs.hqBuildComplete()) {
            if (run.ticksWaited > 2400) {
                pending = null;
                writeAndEmit(run.src, run.stage, false, List.of(check("hq_build_complete", false, "timeout")));
            }
            return;
        }
        pending = null;
        runMainSuite(run.src, srv, ow, data, run.stage, run.mode);
    }

    private static void runMainSuite(
            CommandSourceStack src, MinecraftServer srv, ServerLevel ow,
            CampaignSavedData data, String stage, TerrainMode mode
    ) {
        List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        DefenseConfig cfg = StarfallConfig.get().defense();
        DefenseStore ds = data.getDefenseStore();
        StructureRegistry reg = data.getStructureRegistry();
        OutpostLogisticsLogic.syncFromRegistry(
                data.getLogisticsStore(), reg,
                com.starfall.bastion.building.BlueprintManifest.get(),
                StarfallConfig.get().logistics()
        );
        DefenseManager.syncStructureDerivedState(ow, data, cfg);
        SiteAnchor hq = data.getHqAnchor();
        FakePlayer fp = FakePlayerFactory.get(ow, new GameProfile(PROBE_UUID, "Phase4Probe"));

        // 1. Force reactor T1 and materialize S6/S2/ae2_logistics_center/airpad_radar for full-spectrum verification
        try {
            StructureRegistry.StructureEntry rx = reg.findBySlot("reactor_plant");
            if (rx != null) {
                reg.register(rx.withProgress(rx.totalBlocks(), rx.totalBlocks(), StructureRegistry.BuildState.COMPLETED, true, 2));
            }
            StructureRegistry.StructureEntry s6 = reg.findBySlot("S6");
            if (s6 != null) {
                reg.register(s6.withProgress(s6.totalBlocks(), s6.totalBlocks(), StructureRegistry.BuildState.COMPLETED, true, 1));
            }
            StructureRegistry.StructureEntry ap = reg.findBySlot("airpad_radar");
            if (ap != null) {
                reg.register(ap.withProgress(ap.totalBlocks(), ap.totalBlocks(), StructureRegistry.BuildState.COMPLETED, true, 1));
            }
            DefenseManager.syncStructureDerivedState(ow, data, cfg);
            int expectedSupply = cfg.reactorSupplyKw(2, true);
            boolean ok = ds.getPower().supplyKw == expectedSupply && ds.getPower().reactorTier == 2 && ds.getPower().substationOnline;
            checks.add(check("power_supply_curve_with_s6", ok, "supply=" + ds.getPower().supplyKw + " expected=" + expectedSupply));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("power_supply_curve_with_s6", false, t.toString()));
            allPass = false;
        }

        // 2. Power Grid Overload -> Battery Drain -> All-or-Nothing Blackout -> Shed -> Reboot
        try {
            ds.getPower().batteryKwSec = 100.0;
            ds.getPower().extraDemandKwForTest = 1000;
            PowerGridLogic.TickEvent e1 = PowerGridLogic.stepTick(ds, cfg, true, 20);
            boolean tripped = e1.trippedThisTick() && ds.getPower().blackoutActive
                    && !PowerGridLogic.isSubsystemPowered(ds.getPower(), "mffs")
                    && !PowerGridLogic.isSubsystemPowered(ds.getPower(), "cbc")
                    && !PowerGridLogic.isSubsystemPowered(ds.getPower(), "tacz")
                    && !PowerGridLogic.isSubsystemPowered(ds.getPower(), "ae2")
                    && !PowerGridLogic.isSubsystemPowered(ds.getPower(), "helipad");
            PowerGridLogic.RebootResult failReb = PowerGridLogic.tryManualReboot(ds, cfg, true);
            ds.getPower().extraDemandKwForTest = 0;
            PowerGridLogic.setShed(ds, "radar", true);
            PowerGridLogic.RebootResult okReb = PowerGridLogic.tryManualReboot(ds, cfg, true);
            PowerGridLogic.setShed(ds, "radar", false);
            boolean ok = tripped && !failReb.ok() && okReb.ok() && !ds.getPower().blackoutActive;
            checks.add(check("power_overload_blackout_reboot_cycle", ok,
                    "tripped=" + tripped + " failReb=" + failReb.ok() + " okReb=" + okReb.ok()));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("power_overload_blackout_reboot_cycle", false, t.toString()));
            allPass = false;
        }

        // 3. MFFS 4-gate + Core Mini-Dome physical blocks + Mixin ally pass-through & hostile block
        try {
            MffsShieldService.syncGeometryFromRegistry(data, cfg);
            int gateCount = ds.getMffs().gateSpans.size();
            MffsShieldService.queueSyncImmediate(ow, data, true);
            int placed = MffsShieldService.drainAllImmediate(ow, true);
            BlockPos sampleGatePos = null;
            if (!ds.getMffs().gateSpans.isEmpty()) {
                var gs = ds.getMffs().gateSpans.get(0);
                for (int y = gs.minY(); y <= gs.maxY() && sampleGatePos == null; y++) {
                    for (int x = gs.minX(); x <= gs.maxX() && sampleGatePos == null; x++) {
                        for (int z = gs.minZ(); z <= gs.maxZ() && sampleGatePos == null; z++) {
                            BlockPos bp = new BlockPos(x, y, z);
                            if (MffsShieldService.isForceFieldBlock(ow.getBlockState(bp))) {
                                sampleGatePos = bp;
                            }
                        }
                    }
                }
            }
            boolean allyBypass = false;
            boolean vehicleBypass = false;
            boolean convoyGateClear = false;
            boolean enemyBlocked = false;
            int domeBaseRing = 0;
            if (ds.getMffs().coreDomeConfigured) {
                int dy0 = ds.getMffs().coreDomeY;
                int dcx = ds.getMffs().coreDomeX;
                int dcz = ds.getMffs().coreDomeZ;
                int dr = ds.getMffs().coreDomeRadius;
                for (int dz = -dr; dz <= dr; dz++) {
                    for (int dx = -dr; dx <= dr; dx++) {
                        if (ds.isOnCoreDomeShell(dcx + dx, dy0, dcz + dz)
                                && MffsShieldService.isForceFieldBlock(ow.getBlockState(new BlockPos(dcx + dx, dy0, dcz + dz)))) {
                            domeBaseRing++;
                        }
                    }
                }
            }
            if (sampleGatePos != null) {
                BlockState ffState = ow.getBlockState(sampleGatePos);
                fp.setPos(sampleGatePos.getX() + 0.5, sampleGatePos.getY(), sampleGatePos.getZ() + 0.5);
                var playerShape = ffState.getCollisionShape(ow, sampleGatePos, CollisionContext.of(fp));
                allyBypass = playerShape.isEmpty();
                var gs0 = ds.getMffs().gateSpans.get(0);
                double gcx = (gs0.minX() + gs0.maxX()) * 0.5 + 0.5;
                double gcz = (gs0.minZ() + gs0.maxZ()) * 0.5 + 0.5;
                boolean isNsGate = gs0.minZ() == gs0.maxZ();
                convoyGateClear = com.starfall.bastion.logistics.SupplyConvoyManager.isConvoyClearThroughPos(
                        ow, data, gcx, gs0.minY(), gcz, isNsGate ? 0.0 : 90.0
                );

                var vehType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:lav_150"))
                        .or(() -> BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:truck")))
                        .orElse(null);
                if (vehType != null) {
                    Entity veh = vehType.create(ow);
                    if (veh != null) {
                        veh.setPos(sampleGatePos.getX() + 0.5, sampleGatePos.getY(), sampleGatePos.getZ() + 0.5);
                        vehicleBypass = ffState.getCollisionShape(ow, sampleGatePos, CollisionContext.of(veh)).isEmpty();
                        veh.discard();
                    }
                } else {
                    vehicleBypass = true;
                }

                Zombie zom = EntityType.ZOMBIE.create(ow);
                if (zom != null) {
                    zom.setPos(sampleGatePos.getX() + 0.5, sampleGatePos.getY(), sampleGatePos.getZ() + 0.5);
                    var zomShape = ffState.getCollisionShape(ow, sampleGatePos, CollisionContext.of(zom));
                    enemyBlocked = !zomShape.isEmpty();
                    zom.discard();
                }
            }
            // Also verify survival break blocked on force field
            boolean breakBlocked = false;
            if (sampleGatePos != null) {
                BlockEvent.BreakEvent bev = new BlockEvent.BreakEvent(ow, sampleGatePos, ow.getBlockState(sampleGatePos), fp);
                MffsShieldService.onBlockBreak(bev);
                breakBlocked = bev.isCanceled();
            }
            // Verify shield HP absorb -> collapse -> clear force fields -> emergency recharge
            ds.getMffs().enabled = true;
            ds.getMffs().collapsed = false;
            ds.getMffs().fieldPhysicallyActive = true;
            ds.getMffs().shieldHp = 50;
            var absRes = DefenseTargetingLogic.absorbMffsDamage(ds.getMffs(), 100);
            boolean collapsed = absRes.collapsedNow() && ds.getMffs().collapsed && absRes.remainingDamage() == 50;
            ds.getMffs().shieldHp = ds.getMffs().shieldMaxHp;
            ds.getMffs().collapsed = false;
            ds.getMffs().fieldPhysicallyActive = true;
            MffsShieldService.queueSyncImmediate(ow, data, true);
            MffsShieldService.drainAllImmediate(ow, true);

            boolean ok = gateCount == 4 && placed > 0 && domeBaseRing > 0 && sampleGatePos != null && allyBypass && vehicleBypass && convoyGateClear && enemyBlocked && breakBlocked && collapsed;
            checks.add(check("mffs_4gate_dome_filter_and_protect", ok,
                    "gates=" + gateCount + " placed=" + placed + " domeBaseRing=" + domeBaseRing
                            + " allyBypass=" + allyBypass + " vehicleBypass=" + vehicleBypass + " convoyGateClear=" + convoyGateClear
                            + " enemyBlocked=" + enemyBlocked + " breakBlocked=" + breakBlocked + " collapsed=" + collapsed));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("mffs_4gate_dome_filter_and_protect", false, t.toString()));
            allPass = false;
        }

        // 4. Smart Minefield HQ-4-gates only, zero-FF, zero terrain damage, blackout last-shot
        try {
            int count = SmartMinefieldService.deployAroundHqGates(ow, data, cfg);
            int expected = 4 * cfg.minefieldPerGateNodes();
            boolean okCount = count == expected && ds.allMinefieldNodes().size() == expected;
            DefenseStore.MinefieldNode n0 = ds.allMinefieldNodes().get(0);
            n0.armed = true;
            // Friendly villager must NOT trigger mine
            Villager vil = EntityType.VILLAGER.create(ow);
            float vilHp0 = 20.0f;
            if (vil != null) {
                vil.setPos(n0.x + 0.5, n0.y + 0.1, n0.z + 0.5);
                ow.addFreshEntity(vil);
                vilHp0 = vil.getHealth();
            }
            int detFriend = SmartMinefieldService.tick(ow, data, cfg, true, 10);
            boolean friendSafe = (detFriend == 0) && n0.armed && (vil == null || vil.getHealth() >= vilHp0);
            if (vil != null) vil.discard();

            // Hostile zombie MUST trigger mine even during blackout (last shot), then pause rearm
            Zombie zom = EntityType.ZOMBIE.create(ow);
            if (zom != null) {
                zom.setPos(n0.x + 0.5, n0.y + 0.1, n0.z + 0.5);
                ow.addFreshEntity(zom);
            }
            int detBlackout = SmartMinefieldService.tick(ow, data, cfg, false, 10);
            int remBefore = n0.rearmTicksRemaining;
            SmartMinefieldService.tick(ow, data, cfg, false, 200);
            boolean rearmPausedInBlackout = !n0.armed && n0.rearmTicksRemaining == remBefore;
            boolean zomHurt = zom != null && (!zom.isAlive() || zom.getHealth() < zom.getMaxHealth());
            if (zom != null && zom.isAlive()) zom.discard();
            // Reset node armed for clean restart check
            n0.armed = true;
            n0.rearmTicksRemaining = 0;

            boolean ok = okCount && friendSafe && detBlackout >= 1 && rearmPausedInBlackout && zomHurt;
            checks.add(check("minefield_hq_only_zero_ff_blackout_lastshot", ok,
                    "nodes=" + count + " friendSafe=" + friendSafe + " detBlackout=" + detBlackout
                            + " rearmPaused=" + rearmPausedInBlackout + " zomHurt=" + zomHurt));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("minefield_hq_only_zero_ff_blackout_lastshot", false, t.toString()));
            allPass = false;
        }

        // 5. System-only CBC Bastion Turrets: assemble, aim, zero-FF volley, anti-tamper & zero drops
        try {
            int synced = CbcTurretService.syncBastionTurretsFromRegistry(ow, data, cfg);
            boolean hasCbc = !ds.allCbcTurrets().isEmpty();
            DefenseStore.CbcTurretRecord first = hasCbc ? ds.allCbcTurrets().iterator().next() : null;
            boolean assembled = first != null && first.assembled;
            boolean antiBreak = false;
            boolean antiInteract = false;
            boolean volleyHit = false;
            boolean friendSafe = true;
            if (first != null) {
                BlockPos mp = new BlockPos(first.mountX, first.mountY, first.mountZ);
                BlockEvent.BreakEvent bev = new BlockEvent.BreakEvent(ow, mp, ow.getBlockState(mp), fp);
                CbcTurretService.onBlockBreak(bev);
                antiBreak = bev.isCanceled();

                PlayerInteractEvent.RightClickBlock rev = new PlayerInteractEvent.RightClickBlock(
                        fp, InteractionHand.MAIN_HAND, mp,
                        new net.minecraft.world.phys.BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(mp), net.minecraft.core.Direction.UP, mp, false)
                );
                CbcTurretService.onRightClickBlock(rev);
                antiInteract = rev.isCanceled();

                // Spawn friendly villager & hostile zombie near turret
                Villager vil = EntityType.VILLAGER.create(ow);
                if (vil != null) {
                    vil.setPos(first.mountX + 12.0, first.mountY, first.mountZ + 0.5);
                    ow.addFreshEntity(vil);
                }
                Zombie zom = EntityType.ZOMBIE.create(ow);
                if (zom != null) {
                    zom.setPos(first.mountX + 16.0, first.mountY + (first.role.endsWith("_aa") ? 8.0 : 0.0), first.mountZ + 0.5);
                    ow.addFreshEntity(zom);
                }
                first.fireCooldownTicks = 0;
                int shots = CbcTurretService.tickAll(ow, data, cfg, true, 10);
                volleyHit = shots >= 1 && (zom == null || !zom.isAlive() || zom.getHealth() < zom.getMaxHealth());
                friendSafe = (vil == null || vil.getHealth() >= vil.getMaxHealth());
                if (vil != null) vil.discard();
                if (zom != null && zom.isAlive()) zom.discard();
            }
            boolean ok = hasCbc && assembled && antiBreak && antiInteract && volleyHit && friendSafe;
            checks.add(check("cbc_bastion_assemble_fire_antitamper", ok,
                    "synced=" + synced + " count=" + ds.allCbcTurrets().size() + " assembled=" + assembled
                            + " antiBreak=" + antiBreak + " antiInteract=" + antiInteract
                            + " volleyHit=" + volleyHit + " friendSafe=" + friendSafe));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("cbc_bastion_assemble_fire_antitamper", false, t.toString()));
            allPass = false;
        }

        // 6. TaCZ Turret Net: HQ infinite ammo, zero duplicate on deploy, unknown zone rejected, Outpost isStarved() 30-shot exhaustion & recovery
        try {
            int taczCountBefore = ds.allTaczTurrets().size();
            DefenseStore.TaczTurretRecord fakeReject = TaczTurretService.deployTurret(
                    ow, data, cfg, "fake_nonexistent_zone", hq.x() + 4.5, hq.y() + 1.0, hq.z() + 4.5, "tacz:m249"
            );
            boolean unknownRejected = (fakeReject == null);
            DefenseStore.TaczTurretRecord hqTur = TaczTurretService.deployTurret(
                    ow, data, cfg, "hq", hq.x() + 5.5, hq.y() + 1.0, hq.z() + 5.5, "tacz:m249"
            );
            boolean noDupOnDeploy = (hqTur != null && ds.allTaczTurrets().size() == taczCountBefore + 1);
            String opId = null;
            for (var e : reg.listByKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY)) {
                opId = e.id();
                break;
            }
            boolean opFlowOk = true;
            if (opId != null) {
                LogisticsStore.OutpostLogisticsState opState = data.getLogisticsStore().getOrCreateOutpost(opId);
                opState.upkeepSecondsRemaining = 0.0; // starved!
                DefenseStore.TaczTurretRecord opTur = TaczTurretService.deployTurret(
                        ow, data, cfg, opId, hq.x() + 7.5, hq.y() + 1.0, hq.z() + 7.5, "tacz:m249"
                );
                int firedStarved = 0;
                if (opTur != null) {
                    for (int i = 0; i < cfg.taczStarvedReserveShots() + 5; i++) {
                        if (TaczTurretService.fireSimulatedShot(data, cfg, opTur.turretId, true)) {
                            firedStarved++;
                        }
                    }
                    boolean exhausted = firedStarved == cfg.taczStarvedReserveShots() && opTur.starvedReserveShotsRemaining == 0;
                    // Resupply outpost -> unlimited again
                    opState.upkeepSecondsRemaining = 600.0;
                    boolean recovered = TaczTurretService.fireSimulatedShot(data, cfg, opTur.turretId, true);
                    opFlowOk = exhausted && recovered;
                } else {
                    opFlowOk = false;
                }
            }
            TaczTurretService.tickAll(srv, ow, data, cfg, true);
            boolean hqFired = hqTur != null && TaczTurretService.fireSimulatedShot(data, cfg, hqTur.turretId, true);
            boolean hqBlockedOff = hqTur != null && !TaczTurretService.fireSimulatedShot(data, cfg, hqTur.turretId, false);
            boolean ok = unknownRejected && noDupOnDeploy && hqTur != null && hqFired && hqBlockedOff && opFlowOk;
            checks.add(check("tacz_hq_infinite_and_outpost_starved_reserve", ok,
                    "unknownRejected=" + unknownRejected + " noDup=" + noDupOnDeploy
                            + " hqFired=" + hqFired + " hqBlockedOff=" + hqBlockedOff + " opFlowOk=" + opFlowOk));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("tacz_hq_infinite_and_outpost_starved_reserve", false, t.toString()));
            allPass = false;
        }

        // 7. B1 AE2 storage core power feed + anti-break/anti-steal protection
        try {
            Ae2AndHelipadService.syncFromRegistry(ow, data, cfg);
            Ae2AndHelipadService.tickAe2(ow, data, cfg, true);
            boolean ae2On = ds.getAe2().online && ds.getAe2().driveLocated;
            BlockPos dp = new BlockPos(ds.getAe2().driveX, ds.getAe2().driveY, ds.getAe2().driveZ);
            boolean breakBlocked = false;
            var ae2Slot = reg.findBySlot("ae2_logistics_center");
            if (ae2Slot != null && ae2Slot.contains(dp.getX(), dp.getY(), dp.getZ())) {
                BlockEvent.BreakEvent bev = new BlockEvent.BreakEvent(ow, dp, ow.getBlockState(dp), fp);
                Ae2AndHelipadService.onBlockBreak(bev);
                breakBlocked = bev.isCanceled();
            }
            Ae2AndHelipadService.tickAe2(ow, data, cfg, false);
            boolean ae2Off = !ds.getAe2().online;
            Ae2AndHelipadService.tickAe2(ow, data, cfg, true);
            boolean ok = ae2On && ae2Off && (ae2Slot == null || breakBlocked);
            checks.add(check("ae2_power_and_core_protection", ok,
                    "on=" + ae2On + " off=" + ae2Off + " breakBlocked=" + breakBlocked + " cells=" + ds.getAe2().installedCells));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("ae2_power_and_core_protection", false, t.toString()));
            allPass = false;
        }

        // 8. Helipad billing & REAL VehicleEntity service (free refuel, paid repair/rearm, insufficient funds)
        try {
            var billPaid = DefenseTargetingLogic.computeHelipadBilling(true, true, true, 100L, cfg);
            var billPoor = DefenseTargetingLogic.computeHelipadBilling(true, true, true, 0L, cfg);
            boolean logicOk = billPaid.refuelFree() && billPaid.repairAllowed() && billPaid.rearmAllowed()
                    && billPaid.remainingTreasury() == (100L - cfg.helipadRepairCreditsCost() - cfg.helipadRearmCreditsCost())
                    && billPoor.refuelFree() && !billPoor.repairAllowed() && !billPoor.rearmAllowed() && billPoor.insufficientFunds();

            boolean realVehOk = true;
            String vehDetail = "no_veh_type";
            Ae2AndHelipadService.syncFromRegistry(ow, data, cfg);
            DefenseStore.HelipadServiceState hpState = ds.getHelipad();
            var vehType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:lav_150"))
                    .or(() -> BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:bmp_2")))
                    .orElse(null);
            if (vehType != null && hpState.padLocated) {
                Entity rawVeh = vehType.create(ow);
                if (rawVeh instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity ve) {
                    ve.setPos(hpState.padX + 0.5, hpState.padY + 1.0, hpState.padZ + 0.5);
                    ow.addFreshEntity(ve);
                    float maxHp = ve.getMaxHealth();
                    float lowHp = Math.max(1.0f, maxHp * 0.5f);
                    ve.setHealth(lowHp);
                    boolean hasEng = ve.hasEnergyStorage() && ve.getMaxEnergy() > 0;
                    if (hasEng) ve.setEnergy(0);
                    String gunKey = null;
                    int origMag = 0;
                    if (ve.getGunDataMap() != null) {
                        for (var entry : ve.getGunDataMap().entrySet()) {
                            var def = entry.getValue().compute();
                            if (def != null && def.getMagazine() > 0) {
                                gunKey = entry.getKey();
                                origMag = def.getMagazine();
                                final int zero = 0;
                                ve.modifyGunData(gunKey, gd -> gd.ammo.set(zero));
                                break;
                            }
                        }
                    }

                    long savedTreasury = data.getLedger().getTeamTreasuryCredits();
                    int skips0 = hpState.insufficientFundsSkips;
                    // Phase A: 0 treasury => FREE energy refill only, repair/rearm skipped
                    if (savedTreasury > 0) data.getLedger().spendTeamTreasuryCredits(savedTreasury);
                    Ae2AndHelipadService.tickHelipad(srv, ow, data, cfg, true);
                    boolean engRefilledFree = !hasEng || ve.getEnergy() == ve.getMaxEnergy();
                    boolean hpNotRepairedPoor = ve.getHealth() <= lowHp + 0.01f;
                    boolean skipRecorded = hpState.insufficientFundsSkips > skips0;

                    // Phase B: grant 100 credits => repair + rearm execute & deduct exact fee
                    data.getLedger().grantTeamTreasuryCredits(100L);
                    Ae2AndHelipadService.tickHelipad(srv, ow, data, cfg, true);
                    boolean hpRepaired = ve.getHealth() > lowHp;
                    boolean ammoRefilled = gunKey == null || ve.getGunDataMap().get(gunKey).ammo.get() == origMag;
                    long expectedFee = cfg.helipadRepairCreditsCost() + (gunKey != null ? cfg.helipadRearmCreditsCost() : 0);
                    boolean exactFee = (100L - data.getLedger().getTeamTreasuryCredits()) == expectedFee;

                    // Restore original treasury & discard probe vehicle
                    long curBal = data.getLedger().getTeamTreasuryCredits();
                    if (curBal > 0) data.getLedger().spendTeamTreasuryCredits(curBal);
                    if (savedTreasury > 0) data.getLedger().grantTeamTreasuryCredits(savedTreasury);
                    ve.discard();

                    realVehOk = engRefilledFree && hpNotRepairedPoor && skipRecorded && hpRepaired && ammoRefilled && exactFee;
                    vehDetail = "freeEng=" + engRefilledFree + " noRepPoor=" + hpNotRepairedPoor
                            + " skip=" + skipRecorded + " rep=" + hpRepaired + " ammo=" + ammoRefilled + " exactFee=" + exactFee;
                }
            }
            boolean ok = logicOk && realVehOk;
            checks.add(check("helipad_free_refuel_paid_repair_rearm", ok,
                    "paidRem=" + billPaid.remainingTreasury() + " " + vehDetail));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("helipad_free_refuel_paid_repair_rearm", false, t.toString()));
            allPass = false;
        }

        // 9. Dawn snapshot + core_zero rollback (cleans up post-dawn TaCZ turret & restores power/shield state)
        try {
            int day = Math.max(1, data.getDayNumber());
            data.setDayNumber(day);
            int cbcBefore = ds.allCbcTurrets().size();
            int taczBefore = ds.allTaczTurrets().size();
            int hpBefore = ds.getMffs().shieldHp;
            DawnStructureRestoreService.captureDawn(ow, data, day);
            // Mutate post-dawn
            ds.getMffs().shieldHp = 123;
            ds.getPower().tripCount += 5;
            DefenseStore.TaczTurretRecord postTur = TaczTurretService.deployTurret(
                    ow, data, cfg, "hq", hq.x() + 9.5, hq.y() + 1.0, hq.z() + 9.5, "tacz:rpk"
            );
            long epBefore = ds.getDefenseRollbackEpoch();
            DefenseManager.restoreDawn(srv, ow, data, day);
            boolean ok = ds.getDefenseRollbackEpoch() == epBefore + 1
                    && ds.allTaczTurrets().size() == taczBefore
                    && ds.allCbcTurrets().size() == cbcBefore
                    && ds.getMffs().shieldHp == hpBefore
                    && (postTur == null || ds.getTaczTurret(postTur.turretId) == null);
            checks.add(check("dawn_snapshot_core_zero_rollback", ok,
                    "tacz=" + ds.allTaczTurrets().size() + "/" + taczBefore + " cbc=" + ds.allCbcTurrets().size() + "/" + cbcBefore
                            + " hp=" + ds.getMffs().shieldHp + "/" + hpBefore));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("dawn_snapshot_core_zero_rollback", false, t.toString()));
            allPass = false;
        }

        // 10. Tick budget check
        double tickMs = DefenseManager.getLastTickMs();
        boolean budgetOk = tickMs < 3.0;
        checks.add(check("defense_tick_budget_under_3ms", budgetOk, String.format("lastTickMs=%.3f", tickMs)));
        allPass &= budgetOk;

        data.setDirty();
        writeAndEmit(src, stage, allPass, checks);
    }

    private static void runRestartVerify(CommandSourceStack src, MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        List<Map<String, Object>> checks = new ArrayList<>();
        DefenseStore ds = data.getDefenseStore();
        DefenseConfig cfg = StarfallConfig.get().defense();
        boolean okPower = ds.getPower().reactorTier == 2 && ds.getPower().substationOnline
                && ds.getPower().supplyKw == cfg.reactorSupplyKw(2, true);
        boolean okMines = ds.allMinefieldNodes().size() == 4 * cfg.minefieldPerGateNodes();
        boolean okCbc = !ds.allCbcTurrets().isEmpty();
        boolean okTacz = !ds.allTaczTurrets().isEmpty();
        boolean okMffs = ds.getMffs().gateSpans.size() == 4 && ds.getMffs().coreDomeConfigured;
        boolean okAe2 = ds.getAe2().driveLocated;
        boolean allPass = okPower && okMines && okCbc && okTacz && okMffs && okAe2;
        checks.add(check("cold_restart_defense_persistence", allPass,
                "power=" + okPower + " mines=" + ds.allMinefieldNodes().size() + " cbc=" + ds.allCbcTurrets().size()
                        + " tacz=" + ds.allTaczTurrets().size() + " mffsGates=" + ds.getMffs().gateSpans.size() + " ae2=" + okAe2));
        writeAndEmit(src, "plains_part2_restart", allPass, checks);
    }

    private static Map<String, Object> check(String name, boolean pass, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("pass", pass);
        m.put("detail", detail);
        return m;
    }

    private static void writeAndEmit(CommandSourceStack src, String stage, boolean allPass, List<Map<String, Object>> checks) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stage", stage);
        report.put("allPass", allPass);
        report.put("checks", checks);
        try {
            Path out = Path.of("phase4_world_report_" + stage + ".json");
            Files.writeString(out, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.error("Failed writing phase4 report", t);
        }
        String tag = allPass ? "[SELFTEST_PASS]" : "[SELFTEST_FAIL]";
        LOGGER.info("{} Phase4 stage={} checks={}", tag, stage, checks);
        src.sendSuccess(() -> Component.literal(tag + " Phase4 " + stage), false);
    }
}
