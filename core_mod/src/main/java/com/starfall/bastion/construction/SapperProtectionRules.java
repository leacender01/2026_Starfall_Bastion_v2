package com.starfall.bastion.construction;

import com.starfall.bastion.building.StructureRegistry;

/**
 * Pure-Java redline guards for Sapper Shovel / Sapper Axe & thin-crust bedrock safety.
 */
public final class SapperProtectionRules {
    private SapperProtectionRules() {}

    public static boolean isProtectedBlockId(String blockId) {
        if (blockId == null || blockId.isBlank()) return false;
        return "minecraft:bedrock".equals(blockId)
                || "minecraft:reinforced_deepslate".equals(blockId)
                || "starfall_bastion:bastion_core".equals(blockId)
                || "starfall_bastion:foxhole_relic_crate".equals(blockId)
                || blockId.startsWith("starfall_bastion:");
    }

    public static boolean canBreakAtY(int y, int minCutY) {
        int hardFloor = Math.max(50, minCutY);
        return y >= hardFloor;
    }

    public static boolean canSapperDigAt(
            int y,
            int localSurfaceY,
            boolean insideFriendlyBaseBounds,
            int minCutY,
            int maxTrenchDepth,
            String blockId,
            StructureRegistry reg,
            int x,
            int z
    ) {
        if (!canBreakAtY(y, minCutY)) return false;
        if (isProtectedBlockId(blockId)) return false;
        if (isInsideProtectedSystemFacility(reg, x, y, z)) return false;
        if (!insideFriendlyBaseBounds) {
            int floorY = Math.max(Math.max(50, minCutY), localSurfaceY - Math.max(1, maxTrenchDepth));
            if (y < floorY) return false;
        }
        return true;
    }

    public static boolean canCraterFillAt(
            int targetY,
            int surroundingSurfaceY,
            int minCutY,
            StructureRegistry reg,
            int x,
            int z
    ) {
        if (targetY < Math.max(50, minCutY)) return false;
        if (targetY > surroundingSurfaceY) return false;
        return !isInsideProtectedSystemFacility(reg, x, targetY, z);
    }

    public static boolean isInsideProtectedSystemFacility(StructureRegistry reg, int x, int y, int z) {
        if (reg == null) return false;
        for (StructureRegistry.StructureEntry e : reg.findContaining(x, y, z)) {
            switch (e.kind()) {
                case HQ_SLOT, HQ_GATE, HQ_BASTION, OUTPOST_FRIENDLY, SEA_HARBOR -> {
                    return true;
                }
                default -> {}
            }
        }
        return false;
    }

    public static boolean isBlockedForSapperOrBuildOverlap(StructureRegistry reg, int x, int y, int z, boolean includeRoadSegments) {
        return isBlockedForSapperOrBuildOverlap(reg, null, x, y, z, includeRoadSegments);
    }

    public static boolean isBlockedForSapperOrBuildOverlap(
            StructureRegistry reg, FieldConstructionStore store, int x, int y, int z, boolean includeRoadSegments
    ) {
        if (reg == null) return false;
        for (StructureRegistry.StructureEntry e : reg.findContaining(x, y, z)) {
            if (store != null && !FieldConstructionStore.doesSiteFootprintContain(e, store.getSite(e.id()), x, y, z)) {
                continue;
            }
            switch (e.kind()) {
                case HQ_SLOT, HQ_GATE, HQ_BASTION, OUTPOST_FRIENDLY, SEA_HARBOR,
                        OUTPOST_ENEMY, CITADEL_SHELL, POI, PLAYER_FORTIFICATION, PLAYER_EMPLACEMENT, MINE_SPUR_ROAD -> {
                    return true;
                }
                case ROAD_SEGMENT -> {
                    if (includeRoadSegments) return true;
                }
                default -> {}
            }
        }
        return false;
    }

    public static boolean isShovelExcavatableBlock(String blockId) {
        if (blockId == null) return false;
        return "minecraft:dirt".equals(blockId)
                || "minecraft:grass_block".equals(blockId)
                || "minecraft:coarse_dirt".equals(blockId)
                || "minecraft:rooted_dirt".equals(blockId)
                || "minecraft:mud".equals(blockId)
                || "minecraft:muddy_mangrove_roots".equals(blockId)
                || "minecraft:sand".equals(blockId)
                || "minecraft:red_sand".equals(blockId)
                || "minecraft:gravel".equals(blockId)
                || "minecraft:clay".equals(blockId)
                || "minecraft:podzol".equals(blockId)
                || "minecraft:mycelium".equals(blockId)
                || "minecraft:snow_block".equals(blockId)
                || "minecraft:snow".equals(blockId)
                || "minecraft:short_grass".equals(blockId)
                || "minecraft:tall_grass".equals(blockId)
                || "minecraft:fern".equals(blockId)
                || "minecraft:large_fern".equals(blockId);
    }

    public static boolean isAxeClearableBlock(String blockId) {
        if (blockId == null || blockId.isBlank()) return false;
        if ("superbwarfare:barbed_wire".equals(blockId)) return true;
        int colon = blockId.indexOf(':');
        String path = colon >= 0 ? blockId.substring(colon + 1) : blockId;
        if ("grass_block".equals(path) || path.contains("fence") || path.contains("gate") || path.contains("wall") || path.contains("planks")) {
            return false;
        }
        return "short_grass".equals(path)
                || "tall_grass".equals(path)
                || "fern".equals(path)
                || "large_fern".equals(path)
                || "dead_bush".equals(path)
                || "sweet_berry_bush".equals(path)
                || "vine".equals(path)
                || "glow_lichen".equals(path)
                || "azalea".equals(path)
                || "flowering_azalea".equals(path)
                || "sugar_cane".equals(path)
                || "bamboo".equals(path)
                || "mangrove_roots".equals(path)
                || "moss_carpet".equals(path)
                || "pink_petals".equals(path)
                || "big_dripleaf".equals(path)
                || "small_dripleaf".equals(path)
                || "lily_pad".equals(path)
                || "seagrass".equals(path)
                || "tall_seagrass".equals(path)
                || "kelp".equals(path)
                || "kelp_plant".equals(path)
                || "dandelion".equals(path)
                || "poppy".equals(path)
                || "blue_orchid".equals(path)
                || "allium".equals(path)
                || "azure_bluet".equals(path)
                || "oxeye_daisy".equals(path)
                || "cornflower".equals(path)
                || "lily_of_the_valley".equals(path)
                || "wither_rose".equals(path)
                || "torchflower".equals(path)
                || "pitcher_plant".equals(path)
                || "sunflower".equals(path)
                || "lilac".equals(path)
                || "rose_bush".equals(path)
                || "peony".equals(path)
                || path.endsWith("_bush")
                || path.endsWith("_flower")
                || path.endsWith("_tulip")
                || path.endsWith("_mushroom")
                || path.endsWith("_log")
                || path.endsWith("_wood")
                || path.endsWith("_stem")
                || path.endsWith("_hyphae")
                || path.endsWith("_leaves")
                || path.endsWith("_sapling");
    }
}
