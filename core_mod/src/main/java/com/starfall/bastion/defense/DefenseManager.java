package com.starfall.bastion.defense;

import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime coordinator for Phase 4 Base Power Grid, MFFS 4-gate + core mini-dome shields,
 * HQ smart minefields, CBC bastion turrets, TaCZ sentry turrets, B1 AE2 storage, and helipad service.
 * Strictly command-driven in Phase 4 (zero right-click terminal hooks until Phase 10).
 */
public final class DefenseManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallDefense");
    private static int tickCounter = 0;
    private static volatile double lastTickMs = 0.0;

    private DefenseManager() {}

    public static double getLastTickMs() {
        return lastTickMs;
    }

    public static void onConfigReloaded(MinecraftServer srv) {
        if (srv == null) return;
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        // Never mutate blocks/state mid-dawn-rollback (restoreDawn() clears old geometry itself)
        if (data.getPendingDawnRestoreDay() > 0) return;
        DefenseConfig cfg = StarfallConfig.get().defense();
        MffsShieldService.clearAllForceFieldBlocksImmediate(ow, data);
        MffsShieldService.resetRuntime();
        PowerGridLogic.syncCapacity(data.getDefenseStore().getPower(), cfg);
        MffsShieldService.syncGeometryFromRegistry(ow, data, cfg);
        data.setDirty();
    }

    public static void onServerStarted(ServerStartedEvent event) {
        tickCounter = 0;
        MffsShieldService.resetRuntime();
        CbcTurretService.resetRuntime();
        TaczTurretService.resetRuntime();
        Ae2AndHelipadService.resetRuntime();

        ServerLevel ow = event.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        DefenseConfig cfg = StarfallConfig.get().defense();
        syncStructureDerivedState(ow, data, cfg);
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        MffsShieldService.resetRuntime();
        CbcTurretService.resetRuntime();
        TaczTurretService.resetRuntime();
        Ae2AndHelipadService.resetRuntime();
    }

    public static void syncStructureDerivedState(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        StructureRegistry reg = data.getStructureRegistry();
        DefenseStore store = data.getDefenseStore();
        DefenseStore.PowerGridState p = store.getPower();

        StructureRegistry.StructureEntry reactor = reg.findBySlot("reactor_plant");
        if (reactor != null) {
            p.reactorTier = Math.max(0, Math.min(5, reactor.tier()));
        }
        StructureRegistry.StructureEntry sub = reg.findBySlot("S6");
        p.substationOnline = (sub != null && sub.materialized());
        PowerGridLogic.syncCapacity(p, cfg);

        MffsShieldService.syncGeometryFromRegistry(ow, data, cfg);
        Ae2AndHelipadService.syncFromRegistry(ow, data, cfg);
        if (!store.isInitializedDefaults() && reg.getHqState() != null && reg.getHqState().hqBuildComplete()) {
            SmartMinefieldService.deployAroundHqGates(ow, data, cfg);
            store.setInitializedDefaults(true);
            data.setDirty();
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING) return;
        // Never mutate blocks/entities while DawnStructureRestoreService is rolling back
        if (data.getPendingDawnRestoreDay() > 0) return;

        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) return;

        tickCounter++;
        long t0 = System.nanoTime();
        DefenseConfig cfg = StarfallConfig.get().defense();
        DefenseStore store = data.getDefenseStore();
        DefenseStore.PowerGridState p = store.getPower();

        boolean radarBuilt = isRadarBuilt(data.getStructureRegistry());
        boolean isPaused = (data.getPhase() == CampaignPhase.PAUSED);

        // 1. Power Grid tick (every 10 ticks = 0.5s)
        if (tickCounter % 10 == 0 && !isPaused) {
            syncStructureDerivedState(ow, data, cfg);
            double prevBat = p.batteryKwSec;
            int prevBlk = p.blackoutRemainingTicks;
            int prevStab = p.batteryStabilizeRemainingTicks;
            PowerGridLogic.TickEvent pev = PowerGridLogic.stepTick(store, cfg, radarBuilt, 10);
            if (pev.trippedThisTick() || pev.autoRecoveredThisTick()
                    || Math.abs(p.batteryKwSec - prevBat) >= 1.0
                    || p.blackoutRemainingTicks != prevBlk
                    || p.batteryStabilizeRemainingTicks != prevStab) {
                data.setDirty();
            }
        }

        boolean gridOnline = PowerGridLogic.isGridOnline(p);
        boolean mffsPowered = PowerGridLogic.isSubsystemPowered(p, "mffs");
        boolean cbcPowered = PowerGridLogic.isSubsystemPowered(p, "cbc");
        boolean taczPowered = PowerGridLogic.isSubsystemPowered(p, "tacz");
        boolean ae2Powered = PowerGridLogic.isSubsystemPowered(p, "ae2");
        boolean helipadPowered = PowerGridLogic.isSubsystemPowered(p, "helipad");

        // 2. MFFS sliced block sync (keep already-powered dome standing during daytime PAUSED; pause HP regen ticks)
        if (tickCounter % 2 == 0) {
            MffsShieldService.tick(ow, data, cfg, mffsPowered, isPaused ? 0 : 2, tickCounter % 40 == 0);
        }

        // 3. Smart Minefields (HQ 4 gates only; armed mines fire even in blackout, rearm pauses)
        if (tickCounter % 10 == 0 && !isPaused) {
            SmartMinefieldService.ensureBlocksPlaced(ow, data);
            SmartMinefieldService.tick(ow, data, cfg, gridOnline, 10);
        }

        // 4. CBC bastion turrets (every 10 ticks)
        if (tickCounter % 10 == 0 && !isPaused) {
            CbcTurretService.syncBastionTurretsFromRegistry(ow, data, cfg);
            CbcTurretService.tickAll(ow, data, cfg, cbcPowered, 10);
        }

        // 5. TaCZ sentry turrets (every 10 ticks; power down to ALWAYS_OFF during daytime PAUSED too)
        if (tickCounter % 10 == 0) {
            TaczTurretService.tickAll(srv, ow, data, cfg, taczPowered && !isPaused);
        }

        // 6. B1 AE2 storage energy feed (keep ME terminals online during daytime PAUSED!)
        if (tickCounter % 40 == 0) {
            Ae2AndHelipadService.tickAe2(ow, data, cfg, ae2Powered);
        }

        // 7. Helipad service (every configured interval, default 40 ticks)
        int hpInt = Math.max(10, cfg.helipadServiceIntervalTicks());
        if (tickCounter % hpInt == 0 && !isPaused) {
            Ae2AndHelipadService.tickHelipad(srv, ow, data, cfg, helipadPowered);
        }

        lastTickMs = (System.nanoTime() - t0) / 1_000_000.0;
    }

    public static boolean isRadarBuilt(StructureRegistry reg) {
        StructureRegistry.StructureEntry s3 = reg.findBySlot("S3");
        if (s3 != null && s3.materialized()) return true;
        StructureRegistry.StructureEntry ap = reg.findBySlot("airpad_radar");
        return ap != null && ap.materialized() && ap.tier() >= 1;
    }

    // --- Dawn Snapshot Capture & Core-Zero Rollback ---

    public static void captureDawn(ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
            DawnDiffCodec.writeDefenseDayBytesAndPrune(
                    DawnStructureRestoreService.getDawnDir(ow.getServer()),
                    dayNumber,
                    data.getDefenseStore().toCompressedBytes(),
                    keepDays
            );
        } catch (Exception ex) {
            LOGGER.warn("[StarfallDefense] Failed capturing dawn defense snapshot: {}", ex.toString());
        }
    }

    public static void restoreDawn(MinecraftServer server, ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            byte[] raw = DawnDiffCodec.readDefenseDayBytes(DawnStructureRestoreService.getDawnDir(server), dayNumber);
            DefenseStore current = data.getDefenseStore();
            if (raw != null && raw.length > 0) {
                DefenseStore dawn = new DefenseStore();
                dawn.loadCompressedBytes(raw);
                // Precompute dawn-occupied coords BEFORE despawning/clearing post-dawn entries
                java.util.Set<String> dawnCbcCoords = new java.util.HashSet<>();
                for (DefenseStore.CbcTurretRecord dc : dawn.allCbcTurrets()) {
                    dawnCbcCoords.add(dc.mountX + "," + dc.mountY + "," + dc.mountZ);
                }
                java.util.Set<String> dawnMineCoords = new java.util.HashSet<>();
                for (DefenseStore.MinefieldNode dm : dawn.allMinefieldNodes()) {
                    dawnMineCoords.add(dm.x + "," + dm.y + "," + dm.z);
                }
                // Clean up post-dawn TaCZ turrets and post-dawn CBC mounts (skipping dawn-occupied coords)
                TaczTurretService.discardPostDawnTurrets(ow, current, dawn);
                for (DefenseStore.CbcTurretRecord curCbc : current.allCbcTurrets()) {
                    if (dawn.getCbcTurret(curCbc.turretId) == null) {
                        String ck = curCbc.mountX + "," + curCbc.mountY + "," + curCbc.mountZ;
                        if (!dawnCbcCoords.contains(ck)) {
                            CbcTurretService.despawnTurretAtOrQueue(ow, dawn, curCbc.mountX, curCbc.mountY, curCbc.mountZ);
                        }
                    }
                }
                // Clear post-dawn minefield nodes (skipping dawn-occupied coords)
                java.util.Set<String> dawnMineIds = new java.util.HashSet<>();
                for (DefenseStore.MinefieldNode n : dawn.allMinefieldNodes()) dawnMineIds.add(n.nodeId);
                java.util.List<DefenseStore.MinefieldNode> extraMines = new java.util.ArrayList<>();
                for (DefenseStore.MinefieldNode n : current.allMinefieldNodes()) {
                    if (!dawnMineIds.contains(n.nodeId) && !dawnMineCoords.contains(n.x + "," + n.y + "," + n.z)) {
                        extraMines.add(n);
                    }
                }
                if (!extraMines.isEmpty()) {
                    SmartMinefieldService.clearNodeBlocksOrQueue(ow, dawn, extraMines);
                }
                // Preserve pending discards for post-dawn unloaded reclaimed turrets so they never resurrect
                java.util.Set<String> dawnAliveUuids = new java.util.HashSet<>();
                for (DefenseStore.TaczTurretRecord dr : dawn.allTaczTurrets()) {
                    if (dr.entityUuid != null && !dr.entityUuid.isBlank()) dawnAliveUuids.add(dr.entityUuid);
                }
                for (String pendingUuid : current.allPendingDiscardTaczUuids()) {
                    if (!dawnAliveUuids.contains(pendingUuid)) {
                        dawn.addPendingDiscardTaczUuid(pendingUuid);
                    }
                }
                // Clear old force field blocks before applying dawn state, preserving ALL pending orphan/despawn queues
                MffsShieldService.clearAllForceFieldBlocksImmediate(ow, data);
                for (String c : current.allPendingOrphanForceFields()) {
                    String[] parts = c.split(",");
                    if (parts.length == 3) {
                        try {
                            dawn.addPendingOrphanForceField(
                                    Integer.parseInt(parts[0]),
                                    Integer.parseInt(parts[1]),
                                    Integer.parseInt(parts[2])
                            );
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                for (String c : current.allPendingDespawnCbcCoords()) {
                    if (dawnCbcCoords.contains(c)) continue;
                    String[] parts = c.split(",");
                    if (parts.length == 3) {
                        try {
                            dawn.addPendingDespawnCbcCoord(
                                    Integer.parseInt(parts[0]),
                                    Integer.parseInt(parts[1]),
                                    Integer.parseInt(parts[2])
                            );
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                for (String c : current.allPendingClearMineCoords()) {
                    if (dawnMineCoords.contains(c)) continue;
                    String[] parts = c.split(",");
                    if (parts.length == 3) {
                        try {
                            dawn.addPendingClearMineCoord(
                                    Integer.parseInt(parts[0]),
                                    Integer.parseInt(parts[1]),
                                    Integer.parseInt(parts[2])
                            );
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }

                current.loadCompressedBytes(dawn.toCompressedBytes());
                current.bumpDefenseRollbackEpoch();
                MffsShieldService.resetRuntime();
                CbcTurretService.resetRuntime();
                TaczTurretService.resetRuntime();
                // Re-sync physical blocks immediately for restored dawn state
                boolean mffsOn = PowerGridLogic.isSubsystemPowered(current.getPower(), "mffs")
                        && current.getMffs().enabled && !current.getMffs().collapsed
                        && current.getMffs().shieldHp > 0;
                MffsShieldService.queueSyncImmediate(ow, data, mffsOn);
                CbcTurretService.reassembleAll(ow, data);
                TaczTurretService.ensureDawnTurretsPresent(ow, data, StarfallConfig.get().defense());
                SmartMinefieldService.ensureBlocksPlaced(ow, data);
                data.setDirty();
            } else {
                // No snapshot file for this day: bump epoch and re-sync conservatively
                current.bumpDefenseRollbackEpoch();
                data.setDirty();
            }
        } catch (Exception ex) {
            LOGGER.warn("[StarfallDefense] Failed restoring dawn defense snapshot: {}", ex.toString());
        }
    }
}
