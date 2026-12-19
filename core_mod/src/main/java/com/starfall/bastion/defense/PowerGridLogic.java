package com.starfall.bastion.defense;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java All-or-Nothing Power Grid state machine for Phase 4.
 * - demandKw > supplyKw drains backup battery (kW-sec) first.
 * - Once battery reaches 0 (and not stabilized), triggers All-or-Nothing blackout:
 *   MFFS, CBC, TaCZ, B1 AE2, Helipad, and Radar go offline simultaneously while Core + lighting stay on.
 * - Supports manual load shedding, immediate manual breaker reboot (Track B),
 *   backup battery stabilize override, and Phase 6 disaster blackout auto-recovery (Track A).
 */
public final class PowerGridLogic {
    public record LoadBreakdown(
            int coreKw,
            int mffsKw,
            int cbcKw,
            int taczKw,
            int ae2Kw,
            int helipadKw,
            int radarKw,
            int extraTestKw,
            int totalKw
    ) {
        public Map<String, Integer> asMap() {
            Map<String, Integer> m = new LinkedHashMap<>();
            m.put("core", coreKw);
            m.put("mffs", mffsKw);
            m.put("cbc", cbcKw);
            m.put("tacz", taczKw);
            m.put("ae2", ae2Kw);
            m.put("helipad", helipadKw);
            m.put("radar", radarKw);
            if (extraTestKw > 0) m.put("extra", extraTestKw);
            return m;
        }
    }

    public record RebootResult(boolean ok, String reason) {}

    public record TickEvent(boolean trippedThisTick, boolean autoRecoveredThisTick, boolean drainingBattery) {}

    private PowerGridLogic() {}

    public static LoadBreakdown computeDemand(DefenseStore store, DefenseConfig cfg, boolean radarBuilt) {
        DefenseStore.PowerGridState p = store.getPower();
        int coreKw = Math.max(0, cfg.coreBaseLoadKw());
        int mffsKw = (!p.shedSystems.contains("mffs") && store.getMffs().enabled)
                ? cfg.mffsLoadKw(store.getMffs().tier) : 0;

        int activeCbc = 0;
        if (!p.shedSystems.contains("cbc")) {
            for (DefenseStore.CbcTurretRecord c : store.allCbcTurrets()) {
                if (c.enabled && c.assembled) activeCbc++;
            }
        }
        int cbcKw = activeCbc * cfg.cbcTurretLoadKw();

        int activeTacz = 0;
        if (!p.shedSystems.contains("tacz")) {
            for (DefenseStore.TaczTurretRecord t : store.allTaczTurrets()) {
                if (t.active) activeTacz++;
            }
        }
        int taczKw = activeTacz * cfg.taczTurretLoadKw();

        int ae2Kw = !p.shedSystems.contains("ae2") ? cfg.ae2LoadKw(store.getAe2().logisticsTier) : 0;
        int helipadKw = (!p.shedSystems.contains("helipad") && store.getHelipad().padLocated) ? cfg.helipadLoadKw() : 0;
        int radarKw = (!p.shedSystems.contains("radar") && radarBuilt) ? cfg.radarLoadKw() : 0;
        int extra = Math.max(0, p.extraDemandKwForTest);

        int total = coreKw + mffsKw + cbcKw + taczKw + ae2Kw + helipadKw + radarKw + extra;
        return new LoadBreakdown(coreKw, mffsKw, cbcKw, taczKw, ae2Kw, helipadKw, radarKw, extra, total);
    }

    public static void syncCapacity(DefenseStore.PowerGridState p, DefenseConfig cfg) {
        p.supplyKw = cfg.reactorSupplyKw(p.reactorTier, p.substationOnline);
        double newMax = cfg.batteryCapacityKwSec(p.reactorTier);
        p.batteryMaxKwSec = newMax;
        if (!p.batteryInitialized) {
            p.batteryKwSec = newMax;
            p.batteryInitialized = true;
        } else if (p.batteryKwSec > newMax) {
            p.batteryKwSec = newMax;
        }
    }

    public static TickEvent stepTick(
            DefenseStore store,
            DefenseConfig cfg,
            boolean radarBuilt,
            int dtTicks
    ) {
        if (dtTicks <= 0) return new TickEvent(false, false, false);
        DefenseStore.PowerGridState p = store.getPower();
        syncCapacity(p, cfg);
        LoadBreakdown lb = computeDemand(store, cfg, radarBuilt);
        p.demandKw = lb.totalKw();
        double dtSec = dtTicks / 20.0;

        if (p.batteryStabilizeRemainingTicks > 0) {
            p.batteryStabilizeRemainingTicks = Math.max(0, p.batteryStabilizeRemainingTicks - dtTicks);
        }

        if (p.blackoutActive) {
            if (p.blackoutRemainingTicks > 0) {
                p.blackoutRemainingTicks = Math.max(0, p.blackoutRemainingTicks - dtTicks);
                if (p.blackoutRemainingTicks == 0) {
                    boolean wasDisaster = "disaster".equals(p.blackoutReason);
                    // Track A auto-recovery: if overload persists without battery or stabilize, stay tripped until shed/reboot
                    if (wasDisaster || p.demandKw <= p.supplyKw
                            || p.batteryKwSec > 0.0 || p.batteryStabilizeRemainingTicks > 0) {
                        p.blackoutActive = false;
                        p.blackoutReason = "";
                        if (wasDisaster && p.demandKw > p.supplyKw && p.batteryKwSec <= 0.0) {
                            // Brief grace reserve so the recovered grid does not instantly re-trip on the exact same tick
                            p.batteryKwSec = Math.max(p.batteryKwSec, Math.min(p.batteryMaxKwSec, (p.demandKw - p.supplyKw) * 5.0));
                        }
                        return new TickEvent(false, true, false);
                    }
                    // Overload blackout stayed overloaded with zero battery: wait until player sheds load or reboots
                }
            }
            return new TickEvent(false, false, false);
        }

        int deficit = p.demandKw - p.supplyKw;
        if (deficit > 0) {
            if (p.batteryStabilizeRemainingTicks > 0) {
                return new TickEvent(false, false, true);
            }
            p.batteryKwSec = Math.max(0.0, p.batteryKwSec - deficit * dtSec);
            if (p.batteryKwSec <= 0.0) {
                p.blackoutActive = true;
                p.blackoutReason = "overload";
                p.blackoutRemainingTicks = cfg.autoRecoverySeconds(p.reactorTier) * 20;
                p.tripCount++;
                return new TickEvent(true, false, false);
            }
            return new TickEvent(false, false, true);
        }

        // Surplus charges backup battery
        double surplus = p.supplyKw - p.demandKw;
        double chargeKw = Math.min(surplus, cfg.batteryChargeRateKw(p.reactorTier));
        if (chargeKw > 0.0 && p.batteryKwSec < p.batteryMaxKwSec) {
            p.batteryKwSec = Math.min(p.batteryMaxKwSec, p.batteryKwSec + chargeKw * dtSec);
        }
        return new TickEvent(false, false, false);
    }

    public static boolean isGridOnline(DefenseStore.PowerGridState p) {
        return p != null && !p.blackoutActive;
    }

    public static boolean isSubsystemPowered(DefenseStore.PowerGridState p, String systemId) {
        if (p == null || p.blackoutActive) return false;
        if (systemId == null || systemId.isBlank()) return true;
        return !p.shedSystems.contains(systemId.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean setShed(DefenseStore store, String systemId, boolean shed) {
        if (systemId == null) return false;
        String norm = systemId.trim().toLowerCase(Locale.ROOT);
        if (!DefenseStore.VALID_SHED_SYSTEMS.contains(norm)) return false;
        if (shed) {
            store.getPower().shedSystems.add(norm);
        } else {
            store.getPower().shedSystems.remove(norm);
        }
        return true;
    }

    /** Track B immediate manual breaker reboot. Succeeds if not overloaded OR battery/stabilize can bridge it. */
    public static RebootResult tryManualReboot(DefenseStore store, DefenseConfig cfg, boolean radarBuilt) {
        DefenseStore.PowerGridState p = store.getPower();
        syncCapacity(p, cfg);
        LoadBreakdown lb = computeDemand(store, cfg, radarBuilt);
        p.demandKw = lb.totalKw();
        if (!p.blackoutActive) {
            return new RebootResult(true, "already_online");
        }
        if (p.demandKw > p.supplyKw && p.batteryKwSec <= 0.0 && p.batteryStabilizeRemainingTicks <= 0) {
            return new RebootResult(false, "still_overloaded:" + p.demandKw + ">" + p.supplyKw);
        }
        p.blackoutActive = false;
        p.blackoutReason = "";
        p.blackoutRemainingTicks = 0;
        return new RebootResult(true, "rebooted");
    }

    /** Phase 6 weather/disaster forced blackout hook (Track A countdown + Track B manual reboot). */
    public static void triggerDisasterBlackout(DefenseStore store, DefenseConfig cfg, int durationSeconds, String reason) {
        DefenseStore.PowerGridState p = store.getPower();
        p.blackoutActive = true;
        p.blackoutReason = (reason == null || reason.isBlank()) ? "disaster" : reason;
        int sec = durationSeconds > 0 ? durationSeconds : cfg.autoRecoverySeconds(p.reactorTier);
        p.blackoutRemainingTicks = sec * 20;
        p.tripCount++;
    }

    /** Activates emergency backup battery stabilization window (clears blackout immediately when not disaster-locked). */
    public static void activateBatteryStabilize(DefenseStore store, DefenseConfig cfg) {
        DefenseStore.PowerGridState p = store.getPower();
        syncCapacity(p, cfg);
        p.batteryStabilizeRemainingTicks = Math.max(p.batteryStabilizeRemainingTicks, cfg.batteryStabilizeSeconds() * 20);
        // Restore at least 25% emergency reserve if empty so grid can hold briefly after stabilization ends
        double minReserve = p.batteryMaxKwSec * 0.25;
        if (p.batteryKwSec < minReserve) {
            p.batteryKwSec = minReserve;
        }
        if (p.blackoutActive && !"disaster".equals(p.blackoutReason)) {
            p.blackoutActive = false;
            p.blackoutReason = "";
            p.blackoutRemainingTicks = 0;
        }
    }
}
