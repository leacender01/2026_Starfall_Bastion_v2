package com.starfall.bastion.client;

import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.network.S2CVehicleCargoPayload;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-side cache of two-arm carried crates and 3D vehicle bed cargo lists [0..4].
 */
public final class StarfallLogisticsClientState {
    public record CarryVisual(String crateId, int tier) {
        public boolean active() {
            return crateId != null && !crateId.isBlank();
        }
    }

    private static final Map<Integer, CarryVisual> CARRY_BY_ENTITY = new ConcurrentHashMap<>();
    private static final Map<Integer, List<String>> CARGO_BY_VEHICLE = new ConcurrentHashMap<>();

    private StarfallLogisticsClientState() {}

    public static void applyCarryState(S2CCarryStatePayload p) {
        if (p == null) return;
        if (p.crateId() == null || p.crateId().isBlank()) {
            CARRY_BY_ENTITY.remove(p.carrierEntityId());
        } else {
            CARRY_BY_ENTITY.put(p.carrierEntityId(), new CarryVisual(p.crateId(), p.tier()));
        }
    }

    public static void applyVehicleCargo(S2CVehicleCargoPayload p) {
        if (p == null) return;
        if (p.crateIds() == null || p.crateIds().isEmpty()) {
            CARGO_BY_VEHICLE.remove(p.vehicleEntityId());
        } else {
            CARGO_BY_VEHICLE.put(p.vehicleEntityId(), p.crateIds());
        }
    }

    public static CarryVisual getCarry(int entityId) {
        return CARRY_BY_ENTITY.get(entityId);
    }

    public static List<String> getVehicleCargo(int vehicleEntityId) {
        return CARGO_BY_VEHICLE.getOrDefault(vehicleEntityId, List.of());
    }

    public static Map<Integer, List<String>> allVehicleCargo() {
        return CARGO_BY_VEHICLE;
    }

    public static void pruneDeadEntities(net.minecraft.client.multiplayer.ClientLevel level) {
        if (level == null) return;
        CARRY_BY_ENTITY.keySet().removeIf(id -> level.getEntity(id) == null);
        CARGO_BY_VEHICLE.keySet().removeIf(id -> level.getEntity(id) == null);
    }

    public static void clear() {
        CARRY_BY_ENTITY.clear();
        CARGO_BY_VEHICLE.clear();
    }
}
