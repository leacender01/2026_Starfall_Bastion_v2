package com.starfall.bastion.building;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bastion.state.TerrainMode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java unified spatial bounds, four-way gate, facility slot, outpost, Citadel shell, POI,
 * and road segment registry with progressive construction state tracking and GZIP JSON persistence.
 */
public final class StructureRegistry {
    public enum BuildState {
        PLANNED,
        UNDER_CONSTRUCTION,
        COMPLETED,
        DAMAGED
    }

    public enum ConstructionMode {
        INSTANT_SLICED,
        PROGRESSIVE_SITE
    }

    public enum StructureKind {
        HQ_SLOT,
        HQ_GATE,
        HQ_BASTION,
        HQ_PERIMETER,
        OUTPOST_FRIENDLY,
        OUTPOST_ENEMY,
        CITADEL_SHELL,
        POI,
        SEA_HARBOR,
        ROAD_SEGMENT,
        PLAYER_FORTIFICATION,
        PLAYER_EMPLACEMENT,
        MINE_SPUR_ROAD,
        HQ_INTERNAL_ROAD
    }

    public record StructureEntry(
            String id,
            StructureKind kind,
            String blueprintId,
            String slotId,
            int tier,
            int targetTier,
            int originX,
            int originY,
            int originZ,
            int rotation,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            int padMinX,
            int padMinZ,
            int padMaxX,
            int padMaxZ,
            BuildState buildState,
            ConstructionMode constructionMode,
            int placedBlocks,
            int totalBlocks,
            boolean materialized,
            int createdDay,
            List<int[]> roadCenterline,
            int roadWidth
    ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }

        public boolean containsXZ(int x, int z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }

        public double progressRatio() {
            if (totalBlocks <= 0) return materialized ? 1.0 : 0.0;
            return Math.max(0.0, Math.min(1.0, placedBlocks / (double) totalBlocks));
        }

        public StructureEntry withProgress(int nextPlaced, int nextTotal, BuildState nextState, boolean nextMat, int nextTier) {
            return new StructureEntry(
                    id, kind, blueprintId, slotId, nextTier, targetTier,
                    originX, originY, originZ, rotation,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    padMinX, padMinZ, padMaxX, padMaxZ,
                    nextState, constructionMode, nextPlaced, nextTotal, nextMat, createdDay,
                    roadCenterline, roadWidth
            );
        }

        public StructureEntry withBlueprintAndState(
                String nextBlueprint, int nextTier, int nextTargetTier,
                int nextOy, int nextMinY, int nextMaxY,
                BuildState nextState, ConstructionMode nextMode,
                int nextPlaced, int nextTotal, boolean nextMat
        ) {
            return new StructureEntry(
                    id, kind, nextBlueprint, slotId, nextTier, nextTargetTier,
                    originX, nextOy, originZ, rotation,
                    minX, nextMinY, minZ, maxX, nextMaxY, maxZ,
                    padMinX, padMinZ, padMaxX, padMaxZ,
                    nextState, nextMode, nextPlaced, nextTotal, nextMat, createdDay,
                    roadCenterline, roadWidth
            );
        }

        public StructureEntry withRestoredDawnBounds(
                String nextBlueprint, int nextTier,
                int nextOx, int nextOy, int nextOz,
                int nextMinX, int nextMinY, int nextMinZ,
                int nextMaxX, int nextMaxY, int nextMaxZ,
                int nextTotal, boolean nextMat
        ) {
            return withDawnProgressiveState(
                    nextBlueprint, nextTier, nextTier,
                    nextOx, nextOy, nextOz,
                    nextMinX, nextMinY, nextMinZ, nextMaxX, nextMaxY, nextMaxZ,
                    nextMat ? BuildState.COMPLETED : BuildState.PLANNED,
                    ConstructionMode.INSTANT_SLICED,
                    nextMat ? nextTotal : 0, nextTotal, nextMat
            );
        }

        public StructureEntry withDawnProgressiveState(
                String nextBlueprint, int nextTier, int nextTargetTier,
                int nextOx, int nextOy, int nextOz,
                int nextMinX, int nextMinY, int nextMinZ,
                int nextMaxX, int nextMaxY, int nextMaxZ,
                BuildState nextState, ConstructionMode nextMode,
                int nextPlaced, int nextTotal, boolean nextMat
        ) {
            return new StructureEntry(
                    id, kind, nextBlueprint, slotId, nextTier, nextTargetTier,
                    nextOx, nextOy, nextOz, rotation,
                    nextMinX, nextMinY, nextMinZ, nextMaxX, nextMaxY, nextMaxZ,
                    padMinX, padMinZ, padMaxX, padMaxZ,
                    nextState != null ? nextState : (nextMat ? BuildState.COMPLETED : BuildState.PLANNED),
                    nextMode != null ? nextMode : ConstructionMode.INSTANT_SLICED,
                    Math.max(0, nextPlaced), nextTotal, nextMat, createdDay,
                    roadCenterline, roadWidth
            );
        }

        public StructureEntry withKind(StructureKind nextKind) {
            return new StructureEntry(
                    id, nextKind != null ? nextKind : kind, blueprintId, slotId, tier, targetTier,
                    originX, originY, originZ, rotation,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    padMinX, padMinZ, padMaxX, padMaxZ,
                    buildState, constructionMode, placedBlocks, totalBlocks, materialized, createdDay,
                    roadCenterline, roadWidth
            );
        }
    }

    public record HqCompoundState(
            int hqX,
            int hqY,
            int hqZ,
            String terrainModeId,
            int baseY,
            int minX,
            int minZ,
            int maxX,
            int maxZ,
            boolean wallSealPassed,
            boolean hqBuildComplete,
            int placedHqBlocks,
            int totalHqBlocks,
            List<int[]> hullVertices
    ) {
        public TerrainMode terrainMode() {
            return TerrainMode.fromId(terrainModeId);
        }

        public int progressPercent() {
            if (hqBuildComplete) return 100;
            if (totalHqBlocks <= 0) return 0;
            return Math.max(0, Math.min(99, (int) Math.round((placedHqBlocks * 100.0) / totalHqBlocks)));
        }

        public HqCompoundState withProgress(int nextPlaced, int nextTotal, boolean complete) {
            return new HqCompoundState(
                    hqX, hqY, hqZ, terrainModeId, baseY, minX, minZ, maxX, maxZ,
                    wallSealPassed, complete, nextPlaced, nextTotal, hullVertices
            );
        }

        public HqCompoundState withWallSeal(boolean sealed) {
            return new HqCompoundState(
                    hqX, hqY, hqZ, terrainModeId, baseY, minX, minZ, maxX, maxZ,
                    sealed, hqBuildComplete, placedHqBlocks, totalHqBlocks, hullVertices
            );
        }
    }

    private static final Gson GSON = new GsonBuilder().create();

    private HqCompoundState hqState = null;
    private final Map<String, StructureEntry> entries = new LinkedHashMap<>();

    public HqCompoundState getHqState() {
        return hqState;
    }

    public void setHqState(HqCompoundState hqState) {
        this.hqState = hqState;
    }

    public void register(StructureEntry entry) {
        if (entry != null && entry.id() != null && !entry.id().isBlank()) {
            entries.put(entry.id(), entry);
        }
    }

    public StructureEntry get(String id) {
        return id == null ? null : entries.get(id);
    }

    public StructureEntry findBySlot(String slotId) {
        if (slotId == null || slotId.isBlank()) return null;
        StructureEntry direct = entries.get("slot:" + slotId);
        if (direct != null) return direct;
        for (StructureEntry e : entries.values()) {
            if (slotId.equals(e.slotId())) return e;
        }
        return null;
    }

    public Collection<StructureEntry> all() {
        return Collections.unmodifiableCollection(entries.values());
    }

    public List<StructureEntry> listByKind(StructureKind kind) {
        List<StructureEntry> out = new ArrayList<>();
        for (StructureEntry e : entries.values()) {
            if (e.kind() == kind) out.add(e);
        }
        return out;
    }

    public List<StructureEntry> findContaining(int x, int y, int z) {
        List<StructureEntry> out = new ArrayList<>();
        for (StructureEntry e : entries.values()) {
            if (e.contains(x, y, z)) out.add(e);
        }
        return out;
    }

    public boolean remove(String id) {
        return id != null && entries.remove(id) != null;
    }

    public void clear() {
        hqState = null;
        entries.clear();
    }

    /**
     * Initiates a slot upgrade (INSTANT_SLICED in Phase 1 or PROGRESSIVE_SITE for Phase 2 Repair Hammer).
     */
    public StructureEntry beginSlotUpgrade(
            String slotId,
            int targetTier,
            String newBlueprintId,
            int newOriginY,
            int newMinY,
            int newMaxY,
            int totalBlocks,
            ConstructionMode mode
    ) {
        StructureEntry cur = findBySlot(slotId);
        if (cur == null) return null;
        ConstructionMode safeMode = mode == null ? ConstructionMode.INSTANT_SLICED : mode;
        StructureEntry next = cur.withBlueprintAndState(
                newBlueprintId,
                cur.tier(),
                targetTier,
                newOriginY,
                newMinY,
                newMaxY,
                BuildState.UNDER_CONSTRUCTION,
                safeMode,
                0,
                Math.max(1, totalBlocks),
                false
        );
        entries.put(cur.id(), next);
        return next;
    }

    /**
     * Advances construction progress on a slot (called per tick by SlicedBuildScheduler or per hammer strike in Phase 2).
     */
    public StructureEntry advanceSlotProgress(String slotId, int deltaBlocks) {
        StructureEntry cur = findBySlot(slotId);
        if (cur == null) return null;
        return advanceEntryProgress(cur.id(), deltaBlocks);
    }

    /**
     * Advances construction progress on any registered structure entry by its ID.
     */
    public StructureEntry advanceEntryProgress(String entryId, int deltaBlocks) {
        StructureEntry cur = get(entryId);
        if (cur == null) return null;
        int nextPlaced = Math.min(cur.totalBlocks(), Math.max(0, cur.placedBlocks() + Math.max(0, deltaBlocks)));
        boolean done = cur.totalBlocks() <= 0 || nextPlaced >= cur.totalBlocks();
        StructureEntry next = cur.withProgress(
                nextPlaced,
                cur.totalBlocks(),
                done ? BuildState.COMPLETED : BuildState.UNDER_CONSTRUCTION,
                done || cur.materialized(),
                done ? cur.targetTier() : cur.tier()
        );
        entries.put(cur.id(), next);
        return next;
    }

    public List<String> captureStructureStateTokens() {
        List<String> out = new ArrayList<>(entries.size());
        for (StructureEntry e : entries.values()) {
            out.add(e.id() + "@" + e.tier() + ":" + (e.materialized() ? "1" : "0") + ":" + e.blueprintId());
        }
        return out;
    }

    public List<StructureEntry> removeStructuresCreatedAfterDay(int dawnDay) {
        List<StructureEntry> removed = new ArrayList<>();
        List<String> toRemove = new ArrayList<>();
        for (StructureEntry e : entries.values()) {
            if (e.createdDay() > dawnDay) {
                removed.add(e);
                toRemove.add(e.id());
            }
        }
        for (String id : toRemove) {
            entries.remove(id);
        }
        return removed;
    }

    public byte[] toCompressedBytes() {
        JsonObject root = new JsonObject();
        if (this.hqState != null) {
            JsonObject hq = new JsonObject();
            hq.addProperty("hqX", hqState.hqX());
            hq.addProperty("hqY", hqState.hqY());
            hq.addProperty("hqZ", hqState.hqZ());
            hq.addProperty("terrainModeId", hqState.terrainModeId());
            hq.addProperty("baseY", hqState.baseY());
            hq.addProperty("minX", hqState.minX());
            hq.addProperty("minZ", hqState.minZ());
            hq.addProperty("maxX", hqState.maxX());
            hq.addProperty("maxZ", hqState.maxZ());
            hq.addProperty("wallSealPassed", hqState.wallSealPassed());
            hq.addProperty("hqBuildComplete", hqState.hqBuildComplete());
            hq.addProperty("placedHqBlocks", hqState.placedHqBlocks());
            hq.addProperty("totalHqBlocks", hqState.totalHqBlocks());
            JsonArray hv = new JsonArray();
            if (hqState.hullVertices() != null) {
                for (int[] p : hqState.hullVertices()) {
                    JsonArray pt = new JsonArray();
                    pt.add(p[0]);
                    pt.add(p[1]);
                    hv.add(pt);
                }
            }
            hq.add("hullVertices", hv);
            root.add("hqState", hq);
        }

        JsonArray arr = new JsonArray();
        for (StructureEntry e : this.entries.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", e.id());
            o.addProperty("kind", e.kind().name());
            o.addProperty("blueprintId", e.blueprintId());
            o.addProperty("slotId", e.slotId());
            o.addProperty("tier", e.tier());
            o.addProperty("targetTier", e.targetTier());
            o.addProperty("originX", e.originX());
            o.addProperty("originY", e.originY());
            o.addProperty("originZ", e.originZ());
            o.addProperty("rotation", e.rotation());
            o.addProperty("minX", e.minX());
            o.addProperty("minY", e.minY());
            o.addProperty("minZ", e.minZ());
            o.addProperty("maxX", e.maxX());
            o.addProperty("maxY", e.maxY());
            o.addProperty("maxZ", e.maxZ());
            o.addProperty("padMinX", e.padMinX());
            o.addProperty("padMinZ", e.padMinZ());
            o.addProperty("padMaxX", e.padMaxX());
            o.addProperty("padMaxZ", e.padMaxZ());
            o.addProperty("buildState", e.buildState().name());
            o.addProperty("constructionMode", e.constructionMode().name());
            o.addProperty("placedBlocks", e.placedBlocks());
            o.addProperty("totalBlocks", e.totalBlocks());
            o.addProperty("materialized", e.materialized());
            o.addProperty("createdDay", e.createdDay());
            o.addProperty("roadWidth", e.roadWidth());
            if (e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
                JsonArray cl = new JsonArray();
                for (int[] pt : e.roadCenterline()) {
                    JsonArray p = new JsonArray();
                    for (int v : pt) {
                        p.add(v);
                    }
                    cl.add(p);
                }
                o.add("roadCenterline", cl);
            }
            arr.add(o);
        }
        root.add("entries", arr);

        String json = GSON.toJson(root);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing StructureRegistry", ex);
        }
    }

    public void loadCompressedBytes(byte[] raw) {
        clear();
        if (raw == null || raw.length == 0) return;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw);
             GZIPInputStream gz = new GZIPInputStream(bais)) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.has("hqState") && root.get("hqState").isJsonObject()) {
                JsonObject hq = root.getAsJsonObject("hqState");
                List<int[]> hv = new ArrayList<>();
                if (hq.has("hullVertices") && hq.get("hullVertices").isJsonArray()) {
                    for (JsonElement el : hq.getAsJsonArray("hullVertices")) {
                        JsonArray pt = el.getAsJsonArray();
                        hv.add(new int[]{pt.get(0).getAsInt(), pt.get(1).getAsInt()});
                    }
                }
                this.hqState = new HqCompoundState(
                        hq.get("hqX").getAsInt(),
                        hq.get("hqY").getAsInt(),
                        hq.get("hqZ").getAsInt(),
                        hq.get("terrainModeId").getAsString(),
                        hq.get("baseY").getAsInt(),
                        hq.get("minX").getAsInt(),
                        hq.get("minZ").getAsInt(),
                        hq.get("maxX").getAsInt(),
                        hq.get("maxZ").getAsInt(),
                        hq.get("wallSealPassed").getAsBoolean(),
                        hq.get("hqBuildComplete").getAsBoolean(),
                        hq.get("placedHqBlocks").getAsInt(),
                        hq.get("totalHqBlocks").getAsInt(),
                        Collections.unmodifiableList(hv)
                );
            }
            if (root.has("entries") && root.get("entries").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("entries")) {
                    JsonObject o = el.getAsJsonObject();
                    List<int[]> cl = new ArrayList<>();
                    if (o.has("roadCenterline") && o.get("roadCenterline").isJsonArray()) {
                        for (JsonElement pe : o.getAsJsonArray("roadCenterline")) {
                            JsonArray pa = pe.getAsJsonArray();
                            int[] coords = new int[pa.size()];
                            for (int pi = 0; pi < pa.size(); pi++) {
                                coords[pi] = pa.get(pi).getAsInt();
                            }
                            cl.add(coords);
                        }
                    }
                    StructureEntry e = new StructureEntry(
                            o.get("id").getAsString(),
                            StructureKind.valueOf(o.get("kind").getAsString()),
                            o.get("blueprintId").getAsString(),
                            o.get("slotId").getAsString(),
                            o.get("tier").getAsInt(),
                            o.get("targetTier").getAsInt(),
                            o.get("originX").getAsInt(),
                            o.get("originY").getAsInt(),
                            o.get("originZ").getAsInt(),
                            o.get("rotation").getAsInt(),
                            o.get("minX").getAsInt(),
                            o.get("minY").getAsInt(),
                            o.get("minZ").getAsInt(),
                            o.get("maxX").getAsInt(),
                            o.get("maxY").getAsInt(),
                            o.get("maxZ").getAsInt(),
                            o.get("padMinX").getAsInt(),
                            o.get("padMinZ").getAsInt(),
                            o.get("padMaxX").getAsInt(),
                            o.get("padMaxZ").getAsInt(),
                            BuildState.valueOf(o.get("buildState").getAsString()),
                            ConstructionMode.valueOf(o.get("constructionMode").getAsString()),
                            o.get("placedBlocks").getAsInt(),
                            o.get("totalBlocks").getAsInt(),
                            o.get("materialized").getAsBoolean(),
                            o.get("createdDay").getAsInt(),
                            Collections.unmodifiableList(cl),
                            o.get("roadWidth").getAsInt()
                    );
                    this.entries.put(e.id(), e);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing StructureRegistry", ex);
        }
    }
}
