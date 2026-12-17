package com.starfall.bastion.building;

/**
 * Pure-Java terrain column sampler abstraction so site scanning, layout planning, and road A*
 * run identically in 1-second unit tests and on background NeoForge ChunkGenerator threads.
 */
@FunctionalInterface
public interface TerrainGrid {
    record ColumnSample(int surfaceY, boolean isWater, int floorY) {}

    ColumnSample sample(int x, int z);
}
