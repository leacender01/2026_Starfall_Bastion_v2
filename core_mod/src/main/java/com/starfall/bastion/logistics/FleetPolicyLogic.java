package com.starfall.bastion.logistics;

import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java classification and policy rules for heavy crates, aircraft airlift ban,
 * team-shared player fleet cap, and out-of-combat tow anti-cheese validation.
 */
public final class FleetPolicyLogic {
    public static final String CRATE_RAW_ORE = "starfall_bastion:raw_ore_crate";
    public static final String CRATE_ALLOY = "starfall_bastion:refined_alloy_crate";
    public static final String CRATE_UPKEEP = "starfall_bastion:upkeep_supply_crate";
    public static final String CRATE_AMMO = "starfall_bastion:ammo_supply_crate";
    public static final String CRATE_MEDICAL = "starfall_bastion:medical_supply_crate";
    public static final String CRATE_FOXHOLE = "starfall_bastion:foxhole_crate";
    public static final String CRATE_BUNKER = "starfall_bastion:bunker_crate";
    public static final String CRATE_MG = "starfall_bastion:mg_emplacement";
    public static final String CRATE_ARTILLERY = "starfall_bastion:field_artillery";

    public static final Set<String> CARRYABLE_CRATES = Set.of(
            CRATE_RAW_ORE,
            CRATE_ALLOY,
            CRATE_UPKEEP,
            CRATE_AMMO,
            CRATE_MEDICAL
    );

    public static final Set<String> HEAVY_CRATES = Set.of(
            CRATE_RAW_ORE,
            CRATE_ALLOY,
            CRATE_UPKEEP,
            CRATE_AMMO,
            CRATE_MEDICAL,
            CRATE_FOXHOLE,
            CRATE_BUNKER,
            CRATE_MG,
            CRATE_ARTILLERY
    );

    public record TowValidationResult(boolean allowed, String reason) {}

    private FleetPolicyLogic() {}

    public static boolean isCarryableCrateId(String id) {
        return id != null && CARRYABLE_CRATES.contains(id.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isHeavyCrateId(String id) {
        return id != null && HEAVY_CRATES.contains(id.trim().toLowerCase(Locale.ROOT));
    }

    public static boolean isAircraftEntityId(String entityTypeId) {
        if (entityTypeId == null || entityTypeId.isBlank()) return false;
        String id = entityTypeId.trim().toLowerCase(Locale.ROOT);
        return id.contains("heli")
                || id.contains("littlebird")
                || id.contains("mi_28")
                || id.contains("ah_6")
                || id.contains("uh_60")
                || id.contains("ka_52")
                || id.contains("ka52")
                || id.contains("ch_47")
                || id.contains("airplane")
                || id.contains("aircraft")
                || id.contains("plane")
                || id.contains("a_10")
                || id.contains("j_16")
                || id.contains("ac_130")
                || id.contains("ju_87")
                || id.contains("kv_16")
                || id.contains("tom_6")
                || id.contains("drone");
    }

    public static boolean isCargoTruckEntityId(String entityTypeId) {
        if (entityTypeId == null || entityTypeId.isBlank()) return false;
        String id = entityTypeId.trim().toLowerCase(Locale.ROOT);
        return id.contains("sodayo_pick_up")
                || id.contains("truck")
                || id.contains("pickup")
                || id.contains("cargo")
                || id.contains("humvee")
                || id.contains("ural");
    }

    public static boolean isFleetExemptEntityId(String entityTypeId) {
        if (entityTypeId == null || entityTypeId.isBlank()) return false;
        String id = entityTypeId.trim().toLowerCase(Locale.ROOT);
        return id.contains("empl_") || id.contains("turret") || id.contains("cannon");
    }

    /**
     * Strict player-fleet vehicle filter: never captures projectiles, grenades, C4, mines, or shells.
     */
    public static boolean isPlayerFleetCandidateEntity(boolean isSuperbWarfareVehicleEntity, String entityTypeId) {
        if (entityTypeId == null || entityTypeId.isBlank()) return false;
        if (isFleetExemptEntityId(entityTypeId)) return false;
        if (isSuperbWarfareVehicleEntity) return true;
        String id = entityTypeId.trim().toLowerCase(Locale.ROOT);
        return id.startsWith("automobility:") && !id.contains("hit");
    }

    public static int getTeamPlayerFleetCap(int airpadTier, LogisticsConfig cfg) {
        return cfg != null ? cfg.teamPlayerFleetCapForAirpadTier(airpadTier) : 3;
    }

    public static TowValidationResult validateTowRequest(
            boolean hasPassengers,
            long currentGameTime,
            long lastCombatGameTime,
            int loadedHeavyCrateCount,
            LogisticsConfig cfg
    ) {
        if (hasPassengers) {
            return new TowValidationResult(false, "載具內仍有乘員，無法執行遠端拖吊！");
        }
        if (loadedHeavyCrateCount > 0) {
            return new TowValidationResult(false, "車斗仍載有重型貨箱（" + loadedHeavyCrateCount + " 箱），嚴禁遠端拖吊防無線運礦！");
        }
        long waitTicks = (cfg != null ? cfg.fleetTowOutOfCombatSeconds() : 20L) * 20L;
        long elapsed = currentGameTime - lastCombatGameTime;
        if (elapsed < waitTicks) {
            long remSec = Math.max(1L, (waitTicks - elapsed + 19L) / 20L);
            return new TowValidationResult(false, "載具仍在戰鬥狀態中，需脫離戰鬥後再等 " + remSec + " 秒方可拖吊。");
        }
        return new TowValidationResult(true, "ok");
    }
}
