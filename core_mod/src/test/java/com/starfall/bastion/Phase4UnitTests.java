package com.starfall.bastion;

import com.starfall.bastion.defense.DefenseConfig;
import com.starfall.bastion.defense.DefenseStore;
import com.starfall.bastion.defense.DefenseTargetingLogic;
import com.starfall.bastion.defense.PowerGridLogic;

import java.util.List;

/**
 * 1-second pure-Java unit test suite for Phase 4 Base Power Grid, Backup Batteries,
 * MFFS Shields, Smart Minefields, CBC/TaCZ Targeting & Outpost Starved Reserve,
 * Helipad Billing, and DefenseStore GZIP persistence round-trip.
 */
public final class Phase4UnitTests {
    private static int passed = 0;

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Phase4UnitTest FAILED: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        DefenseConfig cfg = DefenseConfig.defaults();

        // 1. Supply curve T0-T5 + S6 substation bonus
        assertTrue(cfg.reactorSupplyKw(0, false) == 120, "T0 supply");
        assertTrue(cfg.reactorSupplyKw(1, false) == 300, "T1 supply");
        assertTrue(cfg.reactorSupplyKw(2, false) == 600, "T2 supply");
        assertTrue(cfg.reactorSupplyKw(3, false) == 1200, "T3 supply");
        assertTrue(cfg.reactorSupplyKw(4, false) == 2500, "T4 supply");
        assertTrue(cfg.reactorSupplyKw(5, false) == 5000, "T5 supply");
        assertTrue(cfg.reactorSupplyKw(2, true) == 700, "T2 + S6 bonus");

        // 2. All-or-Nothing Blackout lifecycle + battery drain + shed + manual reboot
        DefenseStore store = new DefenseStore();
        store.getPower().reactorTier = 0;
        PowerGridLogic.syncCapacity(store.getPower(), cfg);
        assertTrue(store.getPower().batteryKwSec == 6000.0, "battery initialized to max");
        store.getMffs().enabled = false;
        store.getPower().extraDemandKwForTest = 200; // core(20)+ae2(20)+extra(200)=240 > supply(120) => deficit=120kW
        PowerGridLogic.TickEvent t1 = PowerGridLogic.stepTick(store, cfg, false, 200); // 10s => -1200 kWs
        assertTrue(t1.drainingBattery() && !t1.trippedThisTick(), "drains battery before trip");
        assertTrue(Math.abs(store.getPower().batteryKwSec - 4800.0) < 0.01, "battery drained by 1200 kWs");
        PowerGridLogic.TickEvent t2 = PowerGridLogic.stepTick(store, cfg, false, 800); // 40s => trips at 0
        assertTrue(t2.trippedThisTick() && store.getPower().blackoutActive, "trips all-or-nothing blackout");
        assertTrue(!PowerGridLogic.isSubsystemPowered(store.getPower(), "mffs"), "mffs off on blackout");
        assertTrue(!PowerGridLogic.isSubsystemPowered(store.getPower(), "cbc"), "cbc off on blackout");
        assertTrue(!PowerGridLogic.isSubsystemPowered(store.getPower(), "tacz"), "tacz off on blackout");
        assertTrue(!PowerGridLogic.isSubsystemPowered(store.getPower(), "ae2"), "ae2 off on blackout");
        assertTrue(!PowerGridLogic.isSubsystemPowered(store.getPower(), "helipad"), "helipad off on blackout");
        assertTrue(!PowerGridLogic.tryManualReboot(store, cfg, false).ok(), "reboot refused while overloaded with empty battery");
        store.getPower().extraDemandKwForTest = 0;
        assertTrue(PowerGridLogic.tryManualReboot(store, cfg, false).ok(), "reboot succeeds after shed/relief");
        assertTrue(!store.getPower().blackoutActive, "grid back online");

        // 3. Disaster blackout + backup battery stabilize + auto-recovery
        PowerGridLogic.triggerDisasterBlackout(store, cfg, 20, "disaster");
        assertTrue(store.getPower().blackoutActive && "disaster".equals(store.getPower().blackoutReason), "disaster blackout");
        PowerGridLogic.TickEvent recEv = PowerGridLogic.stepTick(store, cfg, false, 400);
        assertTrue(recEv.autoRecoveredThisTick() && !store.getPower().blackoutActive, "disaster auto-recovery");
        store.getPower().batteryKwSec = 0.0;
        PowerGridLogic.activateBatteryStabilize(store, cfg);
        assertTrue(store.getPower().batteryStabilizeRemainingTicks == cfg.batteryStabilizeSeconds() * 20, "stabilize ticks set");
        assertTrue(store.getPower().batteryKwSec >= store.getPower().batteryMaxKwSec * 0.25, "emergency reserve restored");

        // 4. Unified targeting: strict zero friendly fire + AP/AA/CBC mode checks
        List<DefenseTargetingLogic.TargetCandidate> cands = List.of(
                new DefenseTargetingLogic.TargetCandidate("ally", 1, 64, 1, 999.0, false, true, false, 4.0),
                new DefenseTargetingLogic.TargetCandidate("both_flag", 1, 64, 2, 999.0, true, true, true, 5.0),
                new DefenseTargetingLogic.TargetCandidate("ground_heavy", 10, 64, 0, 120.0, true, false, false, 100.0),
                new DefenseTargetingLogic.TargetCandidate("air_light", 10, 74, 0, 20.0, true, false, true, 140.0)
        );
        var aaPick = DefenseTargetingLogic.selectBestTarget(cands, DefenseStore.TurretFireMode.AA, false, 64.0, 4.0, 48.0);
        assertTrue(aaPick != null && "air_light".equals(aaPick.id()), "AA prioritizes airborne hostile");
        var apPick = DefenseTargetingLogic.selectBestTarget(cands, DefenseStore.TurretFireMode.AP, false, 64.0, 4.0, 48.0);
        assertTrue(apPick != null && "ground_heavy".equals(apPick.id()), "AP prioritizes high-HP hostile");
        var cbcAaOnly = DefenseTargetingLogic.selectBestTarget(cands, DefenseStore.TurretFireMode.BALANCED, true, 64.0, 4.0, 48.0);
        assertTrue(cbcAaOnly != null && "air_light".equals(cbcAaOnly.id()), "CBC AA-only ignores ground and allies");
        var noHostile = DefenseTargetingLogic.selectBestTarget(
                List.of(cands.get(0), cands.get(1)), DefenseStore.TurretFireMode.BALANCED, false, 64.0, 4.0, 48.0
        );
        assertTrue(noHostile == null, "strictly zero friendly fire");

        // 5. TaCZ ammo regimes: HQ infinite, outpost supplied infinite, outpost starved 30-shot exhaustion & reset
        DefenseStore.TaczTurretRecord hqT = new DefenseStore.TaczTurretRecord("t_hq");
        hqT.ownerZone = "hq";
        var stHq = DefenseTargetingLogic.evaluateTaczAmmo(hqT, true, true, 30);
        assertTrue(stHq == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_HQ, "HQ ignores starved flag");
        assertTrue(DefenseTargetingLogic.evaluateTaczAmmo(hqT, false, false, 30) == DefenseTargetingLogic.TaczAmmoStatus.OFFLINE_POWER, "HQ blackout stops turret");

        DefenseStore.TaczTurretRecord opT = new DefenseStore.TaczTurretRecord("t_op");
        opT.ownerZone = "outpost_f_0";
        assertTrue(DefenseTargetingLogic.evaluateTaczAmmo(opT, true, false, 30) == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED, "supplied outpost infinite");
        int fired = 0;
        for (int i = 0; i < 40; i++) {
            var st = DefenseTargetingLogic.evaluateTaczAmmo(opT, true, true, 30);
            if (DefenseTargetingLogic.consumeTaczShot(opT, st)) fired++;
        }
        assertTrue(fired == 30 && opT.starvedReserveShotsRemaining == 0, "starved outpost fires exactly 30 reserve shots");
        assertTrue(DefenseTargetingLogic.evaluateTaczAmmo(opT, true, true, 30) == DefenseTargetingLogic.TaczAmmoStatus.STARVED_DEPLETED, "starved outpost stops at 0");
        assertTrue(DefenseTargetingLogic.evaluateTaczAmmo(opT, true, false, 30) == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED, "resupply restores infinite");
        assertTrue(opT.starvedReserveShotsRemaining == 30, "resupply resets reserve to 30");

        // 6. MFFS recharge / collapse / restart threshold
        DefenseStore.MffsShieldState mffs = store.getMffs();
        mffs.tier = 1;
        mffs.shieldMaxHp = 2000;
        mffs.shieldHp = 100;
        mffs.enabled = true;
        mffs.collapsed = false;
        mffs.fieldPhysicallyActive = true;
        var abs = DefenseTargetingLogic.absorbMffsDamage(mffs, 250);
        assertTrue(abs.absorbed() == 100 && abs.remainingDamage() == 150 && abs.collapsedNow() && mffs.collapsed, "MFFS collapse and overflow");
        var tickLow = DefenseTargetingLogic.stepMffsShield(mffs, cfg, true, 40); // +100 HP => 100 < 500
        assertTrue(mffs.collapsed && !tickLow.physicalFieldWanted(), "MFFS stays down below 25% threshold");
        var tickUp = DefenseTargetingLogic.stepMffsShield(mffs, cfg, true, 200); // +500 HP => 600 >= 500
        assertTrue(!mffs.collapsed && tickUp.physicalFieldWanted(), "MFFS restarts at >= 25% threshold");

        // 7. Smart minefield blackout final shot & paused rearm
        DefenseStore.MinefieldNode mn = new DefenseStore.MinefieldNode("m1", "gate:gate_north", 0, 64, 0);
        var d1 = DefenseTargetingLogic.stepMineNode(mn, cfg, false, true, 10);
        assertTrue(d1.triggerDetonate() && !mn.armed, "armed mine detonates even in blackout");
        int rem = mn.rearmTicksRemaining;
        var d2 = DefenseTargetingLogic.stepMineNode(mn, cfg, false, false, 600);
        assertTrue(!d2.rearmedNow() && mn.rearmTicksRemaining == rem, "rearm pauses during blackout");
        var d3 = DefenseTargetingLogic.stepMineNode(mn, cfg, true, false, rem);
        assertTrue(d3.rearmedNow() && mn.armed, "rearm finishes once grid online");

        // 8. Helipad billing: free refuel, independent paid repair/rearm
        var bp = DefenseTargetingLogic.computeHelipadBilling(true, true, true, 100, cfg);
        assertTrue(bp.refuelFree() && bp.repairAllowed() && bp.rearmAllowed() && bp.remainingTreasury() == 75, "full helipad service charges 10+15=25");
        var bh = DefenseTargetingLogic.computeHelipadBilling(true, true, true, 12, cfg);
        assertTrue(bh.refuelFree() && bh.repairAllowed() && !bh.rearmAllowed() && bh.remainingTreasury() == 2 && bh.insufficientFunds(), "partial treasury allows repair only");
        var b0 = DefenseTargetingLogic.computeHelipadBilling(true, true, true, 0, cfg);
        assertTrue(b0.refuelFree() && !b0.repairAllowed() && !b0.rearmAllowed() && b0.insufficientFunds(), "zero treasury keeps refuel free");

        // 9. DefenseStore GZIP round-trip
        store.putTaczTurret(hqT);
        store.putTaczTurret(opT);
        store.replaceMinefieldNodes(List.of(mn));
        DefenseStore.CbcTurretRecord cbc = new DefenseStore.CbcTurretRecord("cbc_test");
        cbc.role = "friendly_aa";
        cbc.assembled = true;
        cbc.shotsFired = 7;
        store.putCbcTurret(cbc);
        store.setTurretFireMode(DefenseStore.TurretFireMode.AA);
        store.getPower().shedSystems.add("radar");
        store.bumpDefenseRollbackEpoch();

        byte[] gz = store.toCompressedBytes();
        DefenseStore loaded = new DefenseStore();
        loaded.loadCompressedBytes(gz);
        assertTrue(loaded.getTurretFireMode() == DefenseStore.TurretFireMode.AA, "fire mode round-trip");
        assertTrue(loaded.getDefenseRollbackEpoch() == store.getDefenseRollbackEpoch(), "epoch round-trip");
        assertTrue(loaded.getPower().shedSystems.contains("radar"), "shed systems round-trip");
        assertTrue(loaded.allTaczTurrets().size() == 2, "tacz round-trip");
        assertTrue(loaded.getCbcTurret("cbc_test").shotsFired == 7, "cbc round-trip");
        assertTrue(loaded.allMinefieldNodes().size() == 1 && loaded.allMinefieldNodes().get(0).armed, "minefield round-trip");

        // 10. Regression: fresh T0 HQ baseline demand <= T0 supply (zero auto-blackout!)
        DefenseStore fresh = new DefenseStore();
        fresh.getPower().reactorTier = 0;
        PowerGridLogic.syncCapacity(fresh.getPower(), cfg);
        var freshLb = PowerGridLogic.computeDemand(fresh, cfg, false);
        assertTrue(freshLb.totalKw() <= fresh.getPower().supplyKw, "T0 baseline demand (" + freshLb.totalKw() + ") <= supply (" + fresh.getPower().supplyKw + ")");

        // 11. Regression: pendingDiscardTaczUuids & ae2.provisionedTier round-trip
        fresh.addPendingDiscardTaczUuid("00000000-0000-4000-8000-00000000dead");
        fresh.getAe2().provisionedTier = 2;
        DefenseStore loadedFresh = new DefenseStore();
        loadedFresh.loadCompressedBytes(fresh.toCompressedBytes());
        assertTrue(loadedFresh.getAe2().provisionedTier == 2, "provisionedTier round-trip");
        assertTrue(loadedFresh.consumePendingDiscardTaczUuid("00000000-0000-4000-8000-00000000dead"), "pending discard consumed once");
        assertTrue(!loadedFresh.consumePendingDiscardTaczUuid("00000000-0000-4000-8000-00000000dead"), "pending discard not double-consumed");

        // 12. Regression: isOnCoreDomeShell matches exact collectAllShieldPositions shell math
        DefenseStore.MffsShieldState dm = fresh.getMffs();
        dm.coreDomeConfigured = true;
        dm.coreDomeX = 100;
        dm.coreDomeY = 64;
        dm.coreDomeZ = 200;
        dm.coreDomeRadius = 10;
        assertTrue(fresh.isOnCoreDomeShell(100, 74, 200), "exact apex (dy=r) is on shell");
        assertTrue(fresh.isOnCoreDomeShell(110, 65, 200), "dx=r, dy=1 (d=10.05) is on shell");
        assertTrue(!fresh.isOnCoreDomeShell(100, 73, 200), "r-1 interior is NOT on shell");
        assertTrue(!fresh.isOnCoreDomeShell(100, 75, 200), "r+1 exterior is NOT on shell");
        assertTrue(!fresh.isOnCoreDomeShell(100, 76, 200), "r+2 exterior is NOT on shell");
        assertTrue(fresh.isOnCoreDomeShell(110, 64, 200), "dy=0 base ring IS on shell");
        assertTrue(!fresh.isOnCoreDomeShell(110, 63, 200), "dy<0 below center is NOT on shell");

        // 13. Regression: persisted pendingOrphanForceFields, pendingDespawnCbcCoords, TaczTurretRecord.needsRespawn
        fresh.addPendingOrphanForceField(10, 65, -20);
        fresh.addPendingDespawnCbcCoord(30, 80, 40);
        fresh.addPendingClearMineCoord(-5, 64, 15);
        DefenseStore.TaczTurretRecord tzResp = new DefenseStore.TaczTurretRecord("tacz_resp");
        tzResp.needsRespawn = true;
        fresh.putTaczTurret(tzResp);
        DefenseStore loadedR5 = new DefenseStore();
        loadedR5.loadCompressedBytes(fresh.toCompressedBytes());
        assertTrue(loadedR5.allPendingOrphanForceFields().contains("10,65,-20"), "pending orphan force field round-trip");
        assertTrue(loadedR5.allPendingDespawnCbcCoords().contains("30,80,40"), "pending despawn CBC coord round-trip");
        assertTrue(loadedR5.allPendingClearMineCoords().contains("-5,64,15"), "pending clear mine coord round-trip");
        assertTrue(loadedR5.getTaczTurret("tacz_resp") != null && loadedR5.getTaczTurret("tacz_resp").needsRespawn, "needsRespawn round-trip");
        assertTrue(loadedR5.removePendingOrphanForceField(10, 65, -20), "remove orphan force field works");
        assertTrue(loadedR5.removePendingDespawnCbcCoord(30, 80, 40), "remove pending despawn CBC coord works");
        assertTrue(loadedR5.removePendingClearMineCoord(-5, 64, 15), "remove pending clear mine coord works");

        System.out.println("[Phase4UnitTests] PASS " + passed + " assertions");
    }
}
