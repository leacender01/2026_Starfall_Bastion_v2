package com.starfall.bastion.building;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CrossCollisionBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-speed LevelChunkSection palette batch writer with strict thin-crust bedrock guard (y>=49, cut>=50)
 * and nanosecond frame budget clamping (< 3ms/tick).
 */
public final class ChunkSectionBatchWriter {
    public record BlockEdit(int x, int y, int z, BlockState state) {}

    public static final TicketType<ChunkPos> BUILD_TICKET =
            TicketType.create("starfall_build", Comparator.comparingLong(ChunkPos::toLong), 100);

    private static final ConcurrentHashMap<Block, Boolean> CONNECTOR_CACHE = new ConcurrentHashMap<>();

    private ChunkSectionBatchWriter() {}

    /**
     * Detects vanilla fences/walls AND modded horizontal-connecting fences/railings (such as mcwfences:MetalFence)
     * that extend Block directly with four directional BooleanProperties (north/south/east/west).
     */
    public static boolean isHorizontalConnector(BlockState state) {
        if (state == null) return false;
        Block block = state.getBlock();
        if (block instanceof CrossCollisionBlock || block instanceof WallBlock) {
            return true;
        }
        return CONNECTOR_CACHE.computeIfAbsent(block, b -> {
            int dirs = 0;
            for (Property<?> prop : b.defaultBlockState().getProperties()) {
                if (prop instanceof BooleanProperty) {
                    String name = prop.getName();
                    if ("north".equals(name) || "south".equals(name) || "east".equals(name) || "west".equals(name)) {
                        dirs++;
                    }
                }
            }
            return dirs == 4;
        });
    }

    public static int applyBatch(
            ServerLevel level,
            List<BlockEdit> edits,
            int startIdx,
            int maxBlocks,
            long deadlineNanos,
            BuildingConfig cfg
    ) {
        if (level == null || edits == null || startIdx >= edits.size()) return 0;

        int minWritableY = Math.max(49, cfg.minWritableY());
        int minCutY = Math.max(50, cfg.minCutY());
        int minBuild = level.getMinBuildHeight();
        int maxBuild = level.getMaxBuildHeight();

        int maxWrites = Math.max(1, maxBlocks);
        int maxScans = (deadlineNanos == Long.MAX_VALUE) ? (edits.size() - startIdx) : Math.max(maxWrites, maxWrites * 8);
        int endIdx = Math.min(edits.size(), startIdx + maxScans);
        int processed = 0;
        int written = 0;

        int cachedCx = Integer.MIN_VALUE;
        int cachedCz = Integer.MIN_VALUE;
        LevelChunk cachedChunk = null;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        boolean anySolidWritten = false;
        int dMinX = Integer.MAX_VALUE;
        int dMinY = Integer.MAX_VALUE;
        int dMinZ = Integer.MAX_VALUE;
        int dMaxX = Integer.MIN_VALUE;
        int dMaxY = Integer.MIN_VALUE;
        int dMaxZ = Integer.MIN_VALUE;

        for (int i = startIdx; i < endIdx; i++) {
            if (written >= maxWrites) {
                break;
            }
            if (processed > 0 && System.nanoTime() >= deadlineNanos) {
                break;
            }

            BlockEdit edit = edits.get(i);
            int x = edit.x();
            int y = edit.y();
            int z = edit.z();
            if (y < minWritableY || y < minBuild || y >= maxBuild) {
                processed++;
                continue;
            }

            BlockState state = edit.state();
            if (state == null || (state.isAir() && y < minCutY)) {
                processed++;
                continue;
            }

            int cx = x >> 4;
            int cz = z >> 4;
            if (cx != cachedCx || cz != cachedCz || cachedChunk == null) {
                if (processed > 0 && System.nanoTime() >= deadlineNanos) {
                    break;
                }
                LevelChunk loaded = level.getChunkSource().getChunkNow(cx, cz);
                if (loaded == null) {
                    if (deadlineNanos != Long.MAX_VALUE) {
                        // Non-blocking async chunk ticket (never calls managedBlock on main thread!)
                        ChunkPos cp = new ChunkPos(cx, cz);
                        level.getChunkSource().addRegionTicket(BUILD_TICKET, cp, 2, cp);
                        break;
                    }
                    loaded = level.getChunk(cx, cz);
                }
                cachedCx = cx;
                cachedCz = cz;
                cachedChunk = loaded;
            }
            processed++;

            int lx = x & 15;
            int ly = y & 15;
            int lz = z & 15;
            int secIdx = level.getSectionIndex(y);
            if (secIdx < 0 || secIdx >= cachedChunk.getSectionsCount()) continue;
            LevelChunkSection section = cachedChunk.getSection(secIdx);

            BlockState existing = section.getBlockState(lx, ly, lz);
            if (existing.is(Blocks.BEDROCK) && y <= 49) continue;

            boolean isConnector = isHorizontalConnector(state);
            boolean wasConnector = isHorizontalConnector(existing);
            if (isConnector) {
                state = connectHorizontalShapes(level, mpos.set(x, y, z), state);
            }
            if (existing.equals(state)) {
                if (isConnector) {
                    refreshNeighborConnectors(level, cachedChunk, x, y, z, state);
                }
                continue;
            }

            written++;
            mpos.set(x, y, z);
            if (!state.isAir() && state.blocksMotion()) {
                anySolidWritten = true;
                if (x < dMinX) dMinX = x;
                if (y < dMinY) dMinY = y;
                if (z < dMinZ) dMinZ = z;
                if (x > dMaxX) dMaxX = x;
                if (y > dMaxY) dMaxY = y;
                if (z > dMaxZ) dMaxZ = z;
            }
            if (state.hasBlockEntity()) {
                level.setBlock(mpos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
                if (deadlineNanos != Long.MAX_VALUE) {
                    // At most 1 BlockEntity placement per sliced tick so BE initialization never exceeds 3ms
                    break;
                }
                continue;
            }

            boolean cutTreeWood = state.isAir() && existing.is(BlockTags.LOGS);
            boolean cutLeaves = state.isAir() && existing.is(BlockTags.LEAVES);

            if (existing.hasBlockEntity()) {
                cachedChunk.removeBlockEntity(mpos);
            }
            BlockState prev = section.setBlockState(lx, ly, lz, state, false);
            if (prev != state) {
                cachedChunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING).update(lx, y, lz, state);
                cachedChunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).update(lx, y, lz, state);
                cachedChunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).update(lx, y, lz, state);
                cachedChunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE).update(lx, y, lz, state);
                cachedChunk.setUnsaved(true);
                level.getChunkSource().blockChanged(mpos);
                if (state.getLightEmission() > 0 || existing.getLightEmission() > 0 || state.isAir() != existing.isAir()) {
                    level.getLightEngine().checkBlock(mpos);
                }
                if (isConnector || wasConnector) {
                    refreshNeighborConnectors(level, cachedChunk, x, y, z, state);
                }
                if (cutTreeWood) {
                    clearSeveredTreeCrown(level, x, y + 1, z, minCutY, deadlineNanos);
                } else if (cutLeaves) {
                    clearFloatingLeafColumn(level, x, y + 1, z, minCutY);
                }
            }
        }
        if (written > 0 && anySolidWritten) {
            liftBuriedEntitiesInBox(level, dMinX, dMinY, dMinZ, dMaxX, dMaxY, dMaxZ);
        }
        return processed;
    }

    /**
     * Scans a single merged dirty AABB once per batch and lifts any living entity or vehicle
     * that overlaps newly placed solid blocks up to safe open headroom.
     */
    public static int liftBuriedEntitiesInBox(
            ServerLevel level, int minX, int minY, int minZ, int maxX, int maxY, int maxZ
    ) {
        if (level == null || minX > maxX || minY > maxY || minZ > maxZ) return 0;
        AABB box = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0).inflate(1.0, 2.0, 1.0);
        List<Entity> hits = level.getEntities((Entity) null, box,
                e -> e.isAlive() && (e instanceof LivingEntity || e instanceof VehicleEntity));
        int lifted = 0;
        for (Entity e : hits) {
            if (e.isPassenger() || e.noPhysics) continue;
            if (!level.noCollision(e) || e.isInWall()) {
                double safeY = findSafeLiftY(level, e, maxY + 1);
                if (safeY > e.getY() + 0.05) {
                    e.teleportTo(e.getX(), safeY, e.getZ());
                    e.setDeltaMovement(0.0, 0.0, 0.0);
                    e.fallDistance = 0.0f;
                    lifted++;
                }
            }
        }
        return lifted;
    }

    /**
     * Finds the lowest collision-free Y at (e.getX(), y, e.getZ()) starting from max(floor(e.getY()), minBuild)
     * up to max(e.getY() + 24, hintTopY + 16).
     */
    public static double findSafeLiftY(ServerLevel level, Entity e, int hintTopY) {
        if (level == null || e == null) return 0.0;
        double startY = Math.max(e.getY(), level.getMinBuildHeight());
        int fromY = Mth.floor(startY);
        int toY = Math.min(level.getMaxBuildHeight() - 2, Math.max(fromY + 24, hintTopY + 16));
        AABB curBox = e.getBoundingBox();
        double baseY = e.getY();
        for (int y = fromY; y <= toY; y++) {
            double dy = y - baseY;
            if (level.noCollision(e, curBox.move(0.0, dy, 0.0))) {
                return y;
            }
        }
        return Math.max(baseY, Math.min(level.getMaxBuildHeight() - 2, hintTopY));
    }

    private static BlockState getLoadedState(ServerLevel level, int x, int y, int z) {
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) return null;
        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) return null;
        int secIdx = level.getSectionIndex(y);
        if (secIdx < 0 || secIdx >= chunk.getSectionsCount()) return null;
        return chunk.getSection(secIdx).getBlockState(x & 15, y & 15, z & 15);
    }

    private static void setLoadedStateFast(ServerLevel level, int x, int y, int z, BlockState nextState) {
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) return;
        int secIdx = level.getSectionIndex(y);
        if (secIdx < 0 || secIdx >= chunk.getSectionsCount()) return;
        int lx = x & 15, ly = y & 15, lz = z & 15;
        LevelChunkSection section = chunk.getSection(secIdx);
        BlockState prev = section.getBlockState(lx, ly, lz);
        if (prev.equals(nextState)) return;
        section.setBlockState(lx, ly, lz, nextState, false);
        chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING).update(lx, y, lz, nextState);
        chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES).update(lx, y, lz, nextState);
        chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR).update(lx, y, lz, nextState);
        chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE).update(lx, y, lz, nextState);
        chunk.setUnsaved(true);
        BlockPos p = new BlockPos(x, y, z);
        level.getChunkSource().blockChanged(p);
        if (prev.isAir() != nextState.isAir() || prev.getLightEmission() > 0 || nextState.getLightEmission() > 0) {
            level.getLightEngine().checkBlock(p);
        }
    }

    public static BlockState connectHorizontalShapes(ServerLevel level, BlockPos pos, BlockState state) {
        BlockPos.MutableBlockPos nbPos = new BlockPos.MutableBlockPos();
        BlockState cur = state;
        for (Direction d : Direction.Plane.HORIZONTAL) {
            int nx = pos.getX() + d.getStepX();
            int nz = pos.getZ() + d.getStepZ();
            BlockState nbState = getLoadedState(level, nx, pos.getY(), nz);
            if (nbState != null) {
                cur = cur.updateShape(d, nbState, level, pos, nbPos.set(nx, pos.getY(), nz));
            }
        }
        return cur;
    }

    private static void refreshNeighborConnectors(ServerLevel level, LevelChunk originChunk, int x, int y, int z, BlockState centerState) {
        BlockPos cPos = new BlockPos(x, y, z);
        BlockPos.MutableBlockPos nbPos = new BlockPos.MutableBlockPos();
        for (Direction d : Direction.Plane.HORIZONTAL) {
            int nx = x + d.getStepX();
            int nz = z + d.getStepZ();
            BlockState nbState = getLoadedState(level, nx, y, nz);
            if (nbState == null) continue;
            if (isHorizontalConnector(nbState)) {
                nbPos.set(nx, y, nz);
                BlockState updated = nbState.updateShape(d.getOpposite(), centerState, level, nbPos, cPos);
                if (!updated.equals(nbState)) {
                    setLoadedStateFast(level, nx, y, nz, updated);
                }
            }
        }
    }

    /**
     * When a road cuts a forest trunk, trace connected upper LOG blocks (including 2x2 trunks) and their nearby LEAVES canopy
     * strictly above minCutY so zero floating tree canopies remain along carriageways or shoulders.
     */
    public static int clearSeveredTreeCrown(ServerLevel level, int rootX, int startY, int rootZ, int minCutY, long deadlineNanos) {
        int maxClearY = Math.min(level.getMaxBuildHeight() - 1, startY + 28);
        if (startY < minCutY || startY > maxClearY) return 0;

        List<BlockPos> removedLogs = new ArrayList<>();
        ArrayDeque<BlockPos> logQueue = new ArrayDeque<>();
        Set<Long> visitedLogs = new HashSet<>();

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                BlockState st = getLoadedState(level, rootX + dx, startY, rootZ + dz);
                if (st != null && st.is(BlockTags.LOGS)) {
                    BlockPos p = new BlockPos(rootX + dx, startY, rootZ + dz);
                    long k = p.asLong();
                    if (visitedLogs.add(k)) logQueue.add(p);
                }
            }
        }

        int logSteps = 0;
        while (!logQueue.isEmpty() && logSteps < 140) {
            if (deadlineNanos != Long.MAX_VALUE && (logSteps & 15) == 15 && System.nanoTime() >= deadlineNanos) break;
            BlockPos p = logQueue.poll();
            logSteps++;
            setLoadedStateFast(level, p.getX(), p.getY(), p.getZ(), Blocks.AIR.defaultBlockState());
            removedLogs.add(p);

            for (int dy = 0; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        int nx = p.getX() + dx, ny = p.getY() + dy, nz = p.getZ() + dz;
                        if (ny < minCutY || ny > maxClearY) continue;
                        if (Math.abs(nx - rootX) > 2 || Math.abs(nz - rootZ) > 2) continue;
                        long nk = BlockPos.asLong(nx, ny, nz);
                        if (visitedLogs.contains(nk)) continue;
                        BlockState nst = getLoadedState(level, nx, ny, nz);
                        if (nst != null && nst.is(BlockTags.LOGS)) {
                            visitedLogs.add(nk);
                            logQueue.add(new BlockPos(nx, ny, nz));
                        }
                    }
                }
            }
        }

        int cleared = removedLogs.size();
        if (removedLogs.isEmpty()) return cleared;

        Set<Long> clearedLeafKeys = new HashSet<>();
        for (BlockPos lp : removedLogs) {
            for (int dy = -1; dy <= 3; dy++) {
                int ny = lp.getY() + dy;
                if (ny < minCutY || ny > maxClearY) continue;
                for (int dx = -3; dx <= 3; dx++) {
                    for (int dz = -3; dz <= 3; dz++) {
                        if (dx * dx + dy * dy + dz * dz > 12) continue;
                        int nx = lp.getX() + dx, nz = lp.getZ() + dz;
                        long lk = BlockPos.asLong(nx, ny, nz);
                        if (!clearedLeafKeys.add(lk)) continue;
                        BlockState nst = getLoadedState(level, nx, ny, nz);
                        if (nst != null && nst.is(BlockTags.LEAVES)) {
                            setLoadedStateFast(level, nx, ny, nz, Blocks.AIR.defaultBlockState());
                            cleared++;
                        }
                    }
                }
            }
        }
        return cleared;
    }

    private static void clearFloatingLeafColumn(ServerLevel level, int x, int startY, int z, int minCutY) {
        int maxY = Math.min(level.getMaxBuildHeight() - 1, startY + 8);
        for (int ny = startY; ny <= maxY; ny++) {
            if (ny < minCutY) continue;
            BlockState st = getLoadedState(level, x, ny, z);
            if (st != null && st.is(BlockTags.LEAVES)) {
                setLoadedStateFast(level, x, ny, z, Blocks.AIR.defaultBlockState());
            } else {
                break;
            }
        }
    }
}
