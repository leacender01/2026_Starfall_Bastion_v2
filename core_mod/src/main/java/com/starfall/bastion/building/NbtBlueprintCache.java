package com.starfall.bastion.building;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Atomic hot-reloadable cache for .nbt structure templates & .json parametric blueprints,
 * with rotation, BlockState property parsing, and thin-crust y>=49 / minCutY=50 clamping.
 */
public final class NbtBlueprintCache {
    public record LocalVoxel(int x, int y, int z, BlockState state) {}

    public record ParsedTemplate(
            String id,
            int sizeX,
            int sizeY,
            int sizeZ,
            int groundY,
            List<LocalVoxel> voxels
    ) {}

    private static volatile Map<String, ParsedTemplate> CACHE = Map.of();
    private static final Map<String, BlockState> BLOCK_SPEC_CACHE = new ConcurrentHashMap<>();

    private NbtBlueprintCache() {}

    public static synchronized BlueprintManifest.ReloadResult reload(Path starfallConfigDir) {
        BlueprintManifest.Catalog prevCat = BlueprintManifest.get();
        BlueprintManifest.ReloadResult manRes = BlueprintManifest.reload(starfallConfigDir);
        if (!manRes.ok()) {
            return manRes;
        }
        BlueprintManifest.Catalog nextCat = BlueprintManifest.get();
        Map<String, ParsedTemplate> nextCache = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();

        for (BlueprintManifest.TemplateDef def : nextCat.templates().values()) {
            try {
                ParsedTemplate pt = loadTemplate(nextCat, def);
                nextCache.put(def.id(), pt);
            } catch (Exception ex) {
                errors.add(def.id() + ": " + ex.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            // Roll back catalog atomically so invalid .nbt/.json never corrupts runtime cache
            BlueprintManifest.setForTest(prevCat);
            return new BlueprintManifest.ReloadResult(false, 0, 0, List.copyOf(errors));
        }

        CACHE = Collections.unmodifiableMap(nextCache);
        BLOCK_SPEC_CACHE.clear();
        return manRes;
    }

    public static ParsedTemplate getTemplate(String id) {
        return id == null ? null : CACHE.get(id);
    }

    public static boolean isEmpty() {
        return CACHE.isEmpty();
    }

    public static BlockState parseBlockSpec(String rawSpec) {
        if (rawSpec == null || rawSpec.isBlank()) return Blocks.AIR.defaultBlockState();
        return BLOCK_SPEC_CACHE.computeIfAbsent(rawSpec, spec -> {
            String blockId = spec;
            String propsPart = null;
            int br = spec.indexOf('[');
            if (br > 0 && spec.endsWith("]")) {
                blockId = spec.substring(0, br);
                propsPart = spec.substring(br + 1, spec.length() - 1);
            }
            ResourceLocation rl = ResourceLocation.tryParse(blockId.trim());
            Block block = rl == null ? Blocks.DEEPSLATE_BRICKS : BuiltInRegistries.BLOCK.getOptional(rl).orElse(Blocks.DEEPSLATE_BRICKS);
            BlockState state = block.defaultBlockState();
            if (propsPart != null && !propsPart.isBlank()) {
                StateDefinition<Block, BlockState> def = block.getStateDefinition();
                for (String kv : propsPart.split(",")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq).trim();
                    String v = kv.substring(eq + 1).trim();
                    Property<?> prop = def.getProperty(k);
                    if (prop != null) {
                        state = applyProp(state, prop, v);
                    }
                }
            }
            return state;
        });
    }

    private static <T extends Comparable<T>> BlockState applyProp(BlockState state, Property<T> prop, String val) {
        Optional<T> parsed = prop.getValue(val);
        return parsed.map(t -> state.setValue(prop, t)).orElse(state);
    }

    private static ParsedTemplate loadTemplate(BlueprintManifest.Catalog cat, BlueprintManifest.TemplateDef def) throws IOException {
        if ("json".equalsIgnoreCase(def.format())) {
            BlueprintManifest.JsonBlueprint jbp = cat.jsonBlueprints().get(def.id());
            if (jbp == null) {
                throw new IOException("Missing JSON blueprint body for " + def.id());
            }
            List<LocalVoxel> voxels = new ArrayList<>(jbp.voxels().size());
            for (BlueprintManifest.JsonVoxel v : jbp.voxels()) {
                voxels.add(new LocalVoxel(v.x(), v.y(), v.z(), parseBlockSpec(v.blockSpec())));
            }
            return new ParsedTemplate(def.id(), jbp.sizeX(), jbp.sizeY(), jbp.sizeZ(), jbp.groundY(), List.copyOf(voxels));
        }

        List<LocalVoxel> merged = new ArrayList<>();
        Path bpRoot = cat.blueprintsRoot();
        for (BlueprintManifest.TileRef tile : def.tiles()) {
            Path nbtPath = bpRoot.resolve(tile.file());
            if (!Files.exists(nbtPath)) {
                throw new IOException("Missing NBT file: " + nbtPath);
            }
            CompoundTag root = NbtIo.readCompressed(nbtPath, NbtAccounter.unlimitedHeap());
            ListTag palTag = root.getList("palette", Tag.TAG_COMPOUND);
            boolean stripBarbedWire = isPerimeterWallOrGateTemplate(def.id());
            List<BlockState> palette = new ArrayList<>(palTag.size());
            for (int i = 0; i < palTag.size(); i++) {
                CompoundTag pe = palTag.getCompound(i);
                if (stripBarbedWire && "superbwarfare:barbed_wire".equals(pe.getString("Name"))) {
                    palette.add(Blocks.AIR.defaultBlockState());
                } else {
                    palette.add(parseNbtPaletteEntry(pe));
                }
            }
            ListTag blocksTag = root.getList("blocks", Tag.TAG_COMPOUND);
            for (int i = 0; i < blocksTag.size(); i++) {
                CompoundTag bt = blocksTag.getCompound(i);
                ListTag pos = bt.getList("pos", Tag.TAG_INT);
                int stateIdx = bt.getInt("state");
                if (pos.size() < 3 || stateIdx < 0 || stateIdx >= palette.size()) continue;
                BlockState st = palette.get(stateIdx);
                // Ignore vanilla structure_void markers; preserve air & solid blocks
                if (st.is(Blocks.STRUCTURE_VOID)) continue;
                int lx = tile.offsetX() + pos.getInt(0);
                int ly = tile.offsetY() + pos.getInt(1);
                int lz = tile.offsetZ() + pos.getInt(2);
                merged.add(new LocalVoxel(lx, ly, lz, st));
            }
        }
        return new ParsedTemplate(def.id(), def.sizeX(), def.sizeY(), def.sizeZ(), def.groundY(), List.copyOf(merged));
    }

    private static boolean isPerimeterWallOrGateTemplate(String id) {
        if (id == null) return false;
        return id.startsWith("base/gate_")
                || id.startsWith("base/fortress_gate")
                || id.startsWith("base/curtain_wall")
                || id.startsWith("base/corner_bastion");
    }

    private static BlockState parseNbtPaletteEntry(CompoundTag entry) {
        String name = entry.getString("Name");
        ResourceLocation rl = ResourceLocation.tryParse(name);
        Block block = rl == null ? Blocks.DEEPSLATE_BRICKS : BuiltInRegistries.BLOCK.getOptional(rl).orElse(Blocks.DEEPSLATE_BRICKS);
        BlockState state = block.defaultBlockState();
        if (entry.contains("Properties", Tag.TAG_COMPOUND)) {
            CompoundTag props = entry.getCompound("Properties");
            StateDefinition<Block, BlockState> def = block.getStateDefinition();
            for (String k : props.getAllKeys()) {
                Property<?> prop = def.getProperty(k);
                if (prop != null) {
                    state = applyProp(state, prop, props.getString(k));
                }
            }
        }
        return state;
    }

    /**
     * Expands a cached template into bottom-up world BlockEdits, clamping below minWritableY (49)
     * and sealing truncated groundY shafts cleanly at minCutY (50) so bedrock y=48 is never breached.
     */
    public static List<ChunkSectionBatchWriter.BlockEdit> expandTemplateToEdits(
            String templateId,
            int originX,
            int originY,
            int originZ,
            int rotationDeg,
            BuildingConfig cfg
    ) {
        ParsedTemplate tpl = getTemplate(templateId);
        if (tpl == null) return List.of();
        Rotation rot = toRotation(rotationDeg);
        int sx = tpl.sizeX();
        int sz = tpl.sizeZ();

        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(tpl.voxels().size() + 64);
        int capY = Math.max(cfg.minWritableY() + 1, cfg.minCutY());
        java.util.Set<Long> clippedCols = new java.util.HashSet<>();
        java.util.Set<Long> occupiedAtCapY = new java.util.HashSet<>();

        for (LocalVoxel v : tpl.voxels()) {
            int[] rxz = rotateXZ(v.x(), v.z(), sx, sz, rot);
            int wx = originX + rxz[0];
            int wy = originY + v.y();
            int wz = originZ + rxz[1];
            long colKey = (((long) wx) << 32) | (wz & 0xFFFFFFFFL);
            if (wy < cfg.minWritableY()) {
                clippedCols.add(colKey);
                continue;
            }
            BlockState rotated = v.state().rotate(rot);
            if (rotated.isAir() && wy < cfg.minCutY()) {
                continue;
            }
            if (wy == capY) {
                occupiedAtCapY.add(colKey);
            }
            edits.add(new ChunkSectionBatchWriter.BlockEdit(wx, wy, wz, rotated));
        }

        // Seal only clipped B1 shaft columns at capY=50 where template doesn't already place a voxel at capY
        if (!clippedCols.isEmpty()) {
            BlockState capMat = parseBlockSpec("create:industrial_iron_block");
            for (Long colKey : clippedCols) {
                if (occupiedAtCapY.contains(colKey)) continue;
                int wx = (int) (colKey >> 32);
                int wz = (int) colKey.longValue();
                edits.add(new ChunkSectionBatchWriter.BlockEdit(wx, capY, wz, capMat));
            }
        }

        edits.sort(Comparator
                .comparingInt((ChunkSectionBatchWriter.BlockEdit e) -> e.x() >> 4)
                .thenComparingInt(e -> e.z() >> 4)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::y)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::z)
                .thenComparingInt(ChunkSectionBatchWriter.BlockEdit::x));
        return edits;
    }

    public static List<ChunkSectionBatchWriter.BlockEdit> expandProceduralBlocks(
            List<CompoundLayoutPlanner.PlannedBlock> blocks,
            BuildingConfig cfg
    ) {
        if (blocks == null || blocks.isEmpty()) return List.of();
        List<ChunkSectionBatchWriter.BlockEdit> edits = new ArrayList<>(blocks.size());
        for (CompoundLayoutPlanner.PlannedBlock b : blocks) {
            if (b.y() < cfg.minWritableY()) continue;
            BlockState st = parseBlockSpec(b.blockSpec());
            if (st.isAir() && b.y() < cfg.minCutY()) continue;
            edits.add(new ChunkSectionBatchWriter.BlockEdit(b.x(), b.y(), b.z(), st));
        }
        return edits;
    }

    public static int[] rotateXZ(int lx, int lz, int sx, int sz, Rotation rot) {
        return switch (rot) {
            case CLOCKWISE_90 -> new int[]{sz - 1 - lz, lx};
            case CLOCKWISE_180 -> new int[]{sx - 1 - lx, sz - 1 - lz};
            case COUNTERCLOCKWISE_90 -> new int[]{lz, sx - 1 - lx};
            default -> new int[]{lx, lz};
        };
    }

    public static Rotation toRotation(int deg) {
        int norm = Math.floorMod(deg, 360);
        if (norm >= 45 && norm < 135) return Rotation.CLOCKWISE_90;
        if (norm >= 135 && norm < 225) return Rotation.CLOCKWISE_180;
        if (norm >= 225 && norm < 315) return Rotation.COUNTERCLOCKWISE_90;
        return Rotation.NONE;
    }

    public static String serializeBlockState(BlockState state) {
        if (state == null || state.isAir()) return "minecraft:air";
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String base = key.toString();
        if (state.getValues().isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base).append('[');
        boolean first = true;
        for (Map.Entry<Property<?>, Comparable<?>> e : state.getValues().entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey().getName()).append('=').append(formatPropValue(e.getKey(), e.getValue()));
        }
        return sb.append(']').toString();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Comparable<T>> String formatPropValue(Property<T> prop, Comparable<?> val) {
        return prop.getName((T) val);
    }

    public static String makeTestAnchorPosKey(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }
}
