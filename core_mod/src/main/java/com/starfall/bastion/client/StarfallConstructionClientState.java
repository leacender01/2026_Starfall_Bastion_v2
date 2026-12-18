package com.starfall.bastion.client;

import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.network.S2CDamagedGhostsPayload;
import com.starfall.bastion.network.S2CHammerStatePayload;
import com.starfall.bastion.network.S2CShovelStatePayload;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Client-side cache of Builder/Repair Hammer state, Tactical Sapper Shovel state,
 * 180m corridor telemetry, and nearby damaged ghosts.
 */
public final class StarfallConstructionClientState {
    public record ResolvedGhostVoxel(int x, int y, int z, boolean progressive, int faceMask) {}

    private static volatile S2CHammerStatePayload hammerState = new S2CHammerStatePayload(
            "repair_build", "sandbag_wall", "asphalt_road_3w", 0, 8,
            false, 0, 0, 0, false, 0, 0, 0,
            false, true, 0.0, 0.0, 0.0, 180
    );
    private static volatile List<S2CDamagedGhostsPayload.GhostVoxel> ghostVoxels = List.of();
    private static volatile List<ResolvedGhostVoxel> resolvedGhosts = List.of();
    private static volatile S2CShovelStatePayload shovelState = new S2CShovelStatePayload(
            0, 3, 1, List.of(), List.of()
    );

    private StarfallConstructionClientState() {}

    public static void applyHammerState(S2CHammerStatePayload payload) {
        if (payload != null) {
            hammerState = payload;
        }
    }

    public static void applyDamagedGhosts(S2CDamagedGhostsPayload payload) {
        if (payload == null || payload.voxels() == null) return;
        List<S2CDamagedGhostsPayload.GhostVoxel> raw = List.copyOf(payload.voxels());
        ghostVoxels = raw;
        if (raw.isEmpty()) {
            resolvedGhosts = List.of();
            return;
        }
        List<S2CDamagedGhostsPayload.GhostVoxel> visible = new ArrayList<>(raw.size());
        Set<Long> progOccupied = new HashSet<>(raw.size());
        Set<Long> dmgOccupied = new HashSet<>(64);
        for (S2CDamagedGhostsPayload.GhostVoxel gv : raw) {
            BlockState bs = NbtBlueprintCache.parseBlockSpec(gv.blockSpec());
            if (bs == null || bs.isAir() || bs.getRenderShape() == RenderShape.INVISIBLE) {
                continue;
            }
            visible.add(gv);
            long key = BlockPos.asLong(gv.x(), gv.y(), gv.z());
            if (gv.progressive()) {
                progOccupied.add(key);
            } else {
                dmgOccupied.add(key);
            }
        }
        List<ResolvedGhostVoxel> resolved = new ArrayList<>(visible.size());
        for (S2CDamagedGhostsPayload.GhostVoxel gv : visible) {
            int x = gv.x();
            int y = gv.y();
            int z = gv.z();
            Set<Long> group = gv.progressive() ? progOccupied : dmgOccupied;
            int mask = 0;
            if (!group.contains(BlockPos.asLong(x, y - 1, z))) mask |= 1;
            if (!group.contains(BlockPos.asLong(x, y + 1, z))) mask |= 2;
            if (!group.contains(BlockPos.asLong(x, y, z - 1))) mask |= 4;
            if (!group.contains(BlockPos.asLong(x, y, z + 1))) mask |= 8;
            if (!group.contains(BlockPos.asLong(x - 1, y, z))) mask |= 16;
            if (!group.contains(BlockPos.asLong(x + 1, y, z))) mask |= 32;
            if (mask != 0) {
                resolved.add(new ResolvedGhostVoxel(x, y, z, gv.progressive(), mask));
            }
        }
        resolvedGhosts = List.copyOf(resolved);
    }

    public static void applyShovelState(S2CShovelStatePayload payload) {
        if (payload != null) {
            shovelState = payload;
        }
    }

    public static S2CHammerStatePayload getHammerState() {
        return hammerState;
    }

    public static List<S2CDamagedGhostsPayload.GhostVoxel> getGhostVoxels() {
        return ghostVoxels;
    }

    public static List<ResolvedGhostVoxel> getResolvedGhosts() {
        return resolvedGhosts;
    }

    public static S2CShovelStatePayload getShovelState() {
        return shovelState;
    }

    public static void clear() {
        hammerState = new S2CHammerStatePayload(
                "repair_build", "sandbag_wall", "asphalt_road_3w", 0, 8,
                false, 0, 0, 0, false, 0, 0, 0,
                false, true, 0.0, 0.0, 0.0, 180
        );
        ghostVoxels = List.of();
        resolvedGhosts = List.of();
        shovelState = new S2CShovelStatePayload(0, 3, 1, List.of(), List.of());
    }
}
