package com.starfall.bastion.building;

/**
 * Pure-Java terrain column sampler abstraction so site scanning, layout planning, and road A*
 * run identically in 1-second unit tests and on background NeoForge ChunkGenerator threads.
 */
@FunctionalInterface
public interface TerrainGrid {
    record ColumnSample(int surfaceY, boolean isWater, int floorY, String surfaceBlock) {
        public ColumnSample(int surfaceY, boolean isWater, int floorY) {
            this(surfaceY, isWater, floorY, "minecraft:grass_block");
        }

        public String safeSurfaceBlock() {
            return (surfaceBlock == null || surfaceBlock.isBlank()) ? "minecraft:grass_block" : surfaceBlock;
        }

        public String subSurfaceBlock() {
            String sb = safeSurfaceBlock();
            if ("minecraft:red_sand".equals(sb) || "minecraft:terracotta".equals(sb) || "minecraft:orange_terracotta".equals(sb)) {
                return "minecraft:terracotta";
            }
            if ("minecraft:sand".equals(sb)) {
                return "minecraft:sandstone";
            }
            return "minecraft:dirt";
        }
    }

    ColumnSample sample(int x, int z);
}
