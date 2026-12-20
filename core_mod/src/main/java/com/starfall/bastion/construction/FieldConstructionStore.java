package com.starfall.bastion.construction;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bastion.building.StructureRegistry;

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
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java persistent store for Phase 2 field construction sites, paid cost ledger,
 * original terrain backups, emplacement entity bindings, and damaged block ghosts.
 * Serialized into CampaignSavedData via GZIP JSON for 100% cold-restart continuity.
 */
public final class FieldConstructionStore {
    public enum HammerMode {
        REPAIR_BUILD("repair_build", "維修與推進"),
        LINE_WALL("line_wall", "拉線築牆"),
        MINE_SPUR("mine_spur", "礦脈支路鋪設"),
        SALVAGE("salvage", "長按無損回收");

        private final String id;
        private final String zhLabel;

        HammerMode(String id, String zhLabel) {
            this.id = id;
            this.zhLabel = zhLabel;
        }

        public String id() {
            return id;
        }

        public String zhLabel() {
            return zhLabel;
        }

        public HammerMode next() {
            HammerMode[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }

        public HammerMode prev() {
            HammerMode[] vals = values();
            return vals[(ordinal() + vals.length - 1) % vals.length];
        }

        public static HammerMode fromId(String id) {
            for (HammerMode m : values()) {
                if (m.id.equalsIgnoreCase(id)) return m;
            }
            return REPAIR_BUILD;
        }
    }

    public record SavedBlock(int x, int y, int z, String blockSpec) {}

    public record FieldSiteRecord(
            String structureId,
            String kindName,
            String blueprintId,
            String crateId,
            String ownerUuid,
            int createdDay,
            long completedGameTime,
            long paidCredits,
            int paidAlloy,
            long paidTechCores,
            String paidCrateItemId,
            long paidTreasuryCredits,
            int facingDeg,
            String linkedEntityUuid,
            String linkedEntityType,
            double entityX,
            double entityY,
            double entityZ,
            boolean entityAliveAtDawn,
            List<SavedBlock> plannedBlocks,
            List<SavedBlock> originalTerrainBlocks,
            List<int[]> roadCenterline,
            int roadWidth,
            boolean suppressInitialAmmo
    ) {
        public FieldSiteRecord(
                String structureId,
                String kindName,
                String blueprintId,
                String crateId,
                String ownerUuid,
                int createdDay,
                long completedGameTime,
                long paidCredits,
                int paidAlloy,
                long paidTechCores,
                String paidCrateItemId,
                long paidTreasuryCredits,
                int facingDeg,
                String linkedEntityUuid,
                String linkedEntityType,
                double entityX,
                double entityY,
                double entityZ,
                boolean entityAliveAtDawn,
                List<SavedBlock> plannedBlocks,
                List<SavedBlock> originalTerrainBlocks,
                List<int[]> roadCenterline,
                int roadWidth
        ) {
            this(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    completedGameTime, paidCredits, paidAlloy, paidTechCores, paidCrateItemId, paidTreasuryCredits,
                    facingDeg, linkedEntityUuid, linkedEntityType, entityX, entityY, entityZ, entityAliveAtDawn,
                    plannedBlocks, originalTerrainBlocks, roadCenterline, roadWidth, false
            );
        }

        public FieldSiteRecord(
                String structureId,
                String kindName,
                String blueprintId,
                String crateId,
                String ownerUuid,
                int createdDay,
                long completedGameTime,
                long paidCredits,
                int paidAlloy,
                long paidTechCores,
                String paidCrateItemId,
                int facingDeg,
                String linkedEntityUuid,
                String linkedEntityType,
                double entityX,
                double entityY,
                double entityZ,
                boolean entityAliveAtDawn,
                List<SavedBlock> plannedBlocks,
                List<SavedBlock> originalTerrainBlocks
        ) {
            this(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    completedGameTime, paidCredits, paidAlloy, paidTechCores, paidCrateItemId, 0L,
                    facingDeg, linkedEntityUuid, linkedEntityType, entityX, entityY, entityZ, entityAliveAtDawn,
                    plannedBlocks, originalTerrainBlocks, List.of(), 0, false
            );
        }

        public ConstructionLedgerLogic.PaidCost paidCost() {
            return new ConstructionLedgerLogic.PaidCost(paidCredits, paidAlloy, paidTechCores, paidCrateItemId, paidTreasuryCredits);
        }

        public FieldSiteRecord withCompletedTime(long gameTime) {
            return new FieldSiteRecord(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    gameTime, paidCredits, paidAlloy, paidTechCores, paidCrateItemId, paidTreasuryCredits, facingDeg,
                    linkedEntityUuid, linkedEntityType, entityX, entityY, entityZ, entityAliveAtDawn,
                    plannedBlocks, originalTerrainBlocks, roadCenterline, roadWidth, suppressInitialAmmo
            );
        }

        public FieldSiteRecord withEntityBinding(String uuid, String type, double ex, double ey, double ez, boolean alive) {
            return new FieldSiteRecord(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    completedGameTime, paidCredits, paidAlloy, paidTechCores, paidCrateItemId, paidTreasuryCredits, facingDeg,
                    uuid == null ? "" : uuid, type == null ? "" : type, ex, ey, ez, alive,
                    plannedBlocks, originalTerrainBlocks, roadCenterline, roadWidth, suppressInitialAmmo
            );
        }

        public FieldSiteRecord withPaidCost(long nextCredits, int nextAlloy, long nextTechCores, String nextCrateItemId) {
            return new FieldSiteRecord(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    completedGameTime, nextCredits, nextAlloy, nextTechCores, nextCrateItemId == null ? "" : nextCrateItemId,
                    paidTreasuryCredits, facingDeg, linkedEntityUuid, linkedEntityType, entityX, entityY, entityZ, entityAliveAtDawn,
                    plannedBlocks, originalTerrainBlocks, roadCenterline, roadWidth, suppressInitialAmmo
            );
        }

        public FieldSiteRecord withSuppressInitialAmmo(boolean suppress) {
            return new FieldSiteRecord(
                    structureId, kindName, blueprintId, crateId, ownerUuid, createdDay,
                    completedGameTime, paidCredits, paidAlloy, paidTechCores, paidCrateItemId, paidTreasuryCredits, facingDeg,
                    linkedEntityUuid, linkedEntityType, entityX, entityY, entityZ, entityAliveAtDawn,
                    plannedBlocks, originalTerrainBlocks, roadCenterline, roadWidth, suppress
            );
        }
    }

    public record DamagedGhostRecord(
            long packedPos,
            int x,
            int y,
            int z,
            String structureId,
            String expectedBlockSpec,
            int damagedDay
    ) {}

    public static final class HammerPlayerState {
        public HammerMode mode = HammerMode.REPAIR_BUILD;
        public String wallStyleId = "sandbag_wall";
        public String roadStyleId = "asphalt_road_3w";
        public int heightMode = 0; // 0 = GROUND_FOLLOW, 1 = HORIZONTAL_LOCK, 2 = FREE_3D
        public int airDistance = 8; // 3..32m mid-air cursor distance
        public boolean hasStartPos = false;
        public int startX = 0;
        public int startY = 0;
        public int startZ = 0;
        public boolean hasEndPos = false;
        public int endX = 0;
        public int endY = 0;
        public int endZ = 0;

        public void clearStart() {
            hasStartPos = false;
            hasEndPos = false;
        }

        public void clearEnd() {
            hasEndPos = false;
        }
    }

    public static final class ShovelPlayerState {
        public int mode = 0; // 0 = DEEP_TRENCH, 1 = STEPPED_TRENCH, 2 = CRATER_FILL
        public int width = 3; // 1..3
        public int depth = 1; // 1..3
        public final List<int[]> nodes = new ArrayList<>();

        public void clearNodes() {
            nodes.clear();
        }
    }

    public static final class ActiveTrenchJob {
        public final String id;
        public final String ownerUuid;
        public final int minX;
        public final int minY;
        public final int minZ;
        public final int maxX;
        public final int maxY;
        public final int maxZ;
        public final int totalCount;
        public final List<int[]> remainingBlocks;
        public final List<int[]> markerBlocks;

        public ActiveTrenchJob(
                String id, String ownerUuid,
                int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                int totalCount, List<int[]> remainingBlocks
        ) {
            this(id, ownerUuid, minX, minY, minZ, maxX, maxY, maxZ, totalCount, remainingBlocks, List.of());
        }

        public ActiveTrenchJob(
                String id, String ownerUuid,
                int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                int totalCount, List<int[]> remainingBlocks, List<int[]> markerBlocks
        ) {
            this.id = id;
            this.ownerUuid = ownerUuid == null ? "" : ownerUuid;
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.totalCount = totalCount;
            this.remainingBlocks = new ArrayList<>(remainingBlocks);
            this.markerBlocks = markerBlocks == null ? new ArrayList<>() : new ArrayList<>(markerBlocks);
        }
    }

    private static final Gson GSON = new GsonBuilder().create();

    private final Map<String, FieldSiteRecord> fieldSites = new LinkedHashMap<>();
    private final Map<Long, DamagedGhostRecord> damagedGhosts = new LinkedHashMap<>();
    private final Map<UUID, HammerPlayerState> hammerStates = new LinkedHashMap<>();
    private final Map<UUID, ShovelPlayerState> shovelStates = new LinkedHashMap<>();
    private final Map<String, ActiveTrenchJob> activeTrenches = new LinkedHashMap<>();
    private long nextSeq = 1L;

    public synchronized String allocateStructureId(String prefix) {
        String p = (prefix == null || prefix.isBlank()) ? "field" : prefix;
        String cand;
        do {
            cand = p + "_" + (nextSeq++);
        } while (fieldSites.containsKey(cand));
        return cand;
    }

    public synchronized void putSite(FieldSiteRecord rec) {
        if (rec != null && rec.structureId() != null && !rec.structureId().isBlank()) {
            fieldSites.put(rec.structureId(), rec);
        }
    }

    public synchronized FieldSiteRecord getSite(String structureId) {
        return structureId == null ? null : fieldSites.get(structureId);
    }

    public synchronized FieldSiteRecord removeSite(String structureId) {
        return structureId == null ? null : fieldSites.remove(structureId);
    }

    public synchronized Collection<FieldSiteRecord> allSites() {
        return List.copyOf(fieldSites.values());
    }

    public synchronized FieldSiteRecord findSiteByEntityUuid(String entityUuid) {
        if (entityUuid == null || entityUuid.isBlank()) return null;
        for (FieldSiteRecord r : fieldSites.values()) {
            if (entityUuid.equals(r.linkedEntityUuid())) return r;
        }
        return null;
    }

    public synchronized int countActiveSitesByCrate(String crateId) {
        if (crateId == null || crateId.isBlank()) return 0;
        int c = 0;
        for (FieldSiteRecord r : fieldSites.values()) {
            if (crateId.equalsIgnoreCase(r.crateId())) c++;
        }
        return c;
    }

    public synchronized void recordDamagedGhost(int x, int y, int z, String structureId, String expectedSpec, int day) {
        if (expectedSpec == null || expectedSpec.isBlank() || "minecraft:air".equals(expectedSpec)) return;
        long packed = packPos(x, y, z);
        damagedGhosts.putIfAbsent(packed, new DamagedGhostRecord(
                packed, x, y, z, structureId == null ? "" : structureId, expectedSpec, day
        ));
    }

    public synchronized DamagedGhostRecord removeGhostAt(int x, int y, int z) {
        return damagedGhosts.remove(packPos(x, y, z));
    }

    public synchronized DamagedGhostRecord getGhostAt(int x, int y, int z) {
        return damagedGhosts.get(packPos(x, y, z));
    }

    public synchronized void clearGhostsForStructure(String structureId) {
        if (structureId == null) return;
        damagedGhosts.values().removeIf(g -> structureId.equals(g.structureId()));
    }

    public synchronized void removeGhostsDamagedAfterDay(int dawnDay) {
        damagedGhosts.values().removeIf(g -> g.damagedDay() > dawnDay);
    }

    public synchronized int ghostCount() {
        return damagedGhosts.size();
    }

    public synchronized java.util.Set<String> collectDamagedStructureIds() {
        if (damagedGhosts.isEmpty()) return java.util.Set.of();
        java.util.Set<String> out = new java.util.HashSet<>();
        for (DamagedGhostRecord g : damagedGhosts.values()) {
            if (g.structureId() != null && !g.structureId().isBlank()) {
                out.add(g.structureId());
            }
        }
        return java.util.Set.copyOf(out);
    }

    public synchronized List<DamagedGhostRecord> findGhostsNear(int cx, int cy, int cz, int radius, int limit) {
        int rSq = radius * radius;
        List<DamagedGhostRecord> out = new ArrayList<>();
        for (DamagedGhostRecord g : damagedGhosts.values()) {
            int dx = g.x() - cx;
            int dy = g.y() - cy;
            int dz = g.z() - cz;
            if (dx * dx + dy * dy + dz * dz <= rSq) {
                out.add(g);
            }
        }
        out.sort((a, b) -> {
            int da = (a.x() - cx) * (a.x() - cx) + (a.y() - cy) * (a.y() - cy) + (a.z() - cz) * (a.z() - cz);
            int db = (b.x() - cx) * (b.x() - cx) + (b.y() - cy) * (b.y() - cy) + (b.z() - cz) * (b.z() - cz);
            return Integer.compare(da, db);
        });
        if (limit > 0 && out.size() > limit) {
            return List.copyOf(out.subList(0, limit));
        }
        return List.copyOf(out);
    }

    public synchronized HammerPlayerState getOrCreateHammerState(UUID playerUuid) {
        return hammerStates.computeIfAbsent(playerUuid, k -> new HammerPlayerState());
    }

    public synchronized ShovelPlayerState getOrCreateShovelState(UUID playerUuid) {
        return shovelStates.computeIfAbsent(playerUuid, k -> new ShovelPlayerState());
    }

    public synchronized void putActiveTrench(ActiveTrenchJob job) {
        if (job != null && job.id != null && !job.id.isBlank()) {
            activeTrenches.put(job.id, job);
        }
    }

    public synchronized ActiveTrenchJob findActiveTrenchNear(int x, int y, int z, int margin) {
        for (ActiveTrenchJob j : activeTrenches.values()) {
            if (j.remainingBlocks.isEmpty()) continue;
            if (x >= j.minX - margin && x <= j.maxX + margin
                    && y >= j.minY - margin - 2 && y <= j.maxY + margin + 2
                    && z >= j.minZ - margin && z <= j.maxZ + margin) {
                return j;
            }
        }
        return null;
    }

    public synchronized ActiveTrenchJob findActiveTrenchForOwner(UUID ownerUuid) {
        if (ownerUuid == null) return null;
        String uid = ownerUuid.toString();
        for (ActiveTrenchJob j : activeTrenches.values()) {
            if (!j.remainingBlocks.isEmpty() && uid.equals(j.ownerUuid)) {
                return j;
            }
        }
        return null;
    }

    public synchronized ActiveTrenchJob findNearestActiveTrenchForOwner(UUID ownerUuid, double x, double y, double z) {
        if (ownerUuid == null) return null;
        String uid = ownerUuid.toString();
        ActiveTrenchJob best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ActiveTrenchJob j : activeTrenches.values()) {
            if (j.remainingBlocks.isEmpty() || !uid.equals(j.ownerUuid)) continue;
            double cx = Math.max(j.minX, Math.min(x, j.maxX + 1.0));
            double cy = Math.max(j.minY, Math.min(y, j.maxY + 1.0));
            double cz = Math.max(j.minZ, Math.min(z, j.maxZ + 1.0));
            double dSq = (x - cx) * (x - cx) + (y - cy) * (y - cy) + (z - cz) * (z - cz);
            if (best == null || dSq <= bestDistSq + 1e-6) {
                bestDistSq = dSq;
                best = j;
            }
        }
        return best;
    }

    public synchronized void removeActiveTrench(String id) {
        if (id != null) {
            activeTrenches.remove(id);
        }
    }

    public synchronized Collection<ActiveTrenchJob> allActiveTrenches() {
        return List.copyOf(activeTrenches.values());
    }

    public synchronized ActiveTrenchJob findActiveTrenchByMarker(int x, int y, int z) {
        for (ActiveTrenchJob j : activeTrenches.values()) {
            if (j.remainingBlocks.isEmpty() || j.markerBlocks == null) continue;
            for (int[] mp : j.markerBlocks) {
                if (mp.length >= 3 && mp[0] == x && mp[1] == y && mp[2] == z) {
                    return j;
                }
            }
        }
        return null;
    }

    public synchronized List<FieldSiteRecord> removeSitesCreatedAfterDay(int dawnDay) {
        List<FieldSiteRecord> removed = new ArrayList<>();
        var it = fieldSites.entrySet().iterator();
        while (it.hasNext()) {
            FieldSiteRecord r = it.next().getValue();
            if (r.createdDay() > dawnDay) {
                removed.add(r);
                it.remove();
            }
        }
        for (FieldSiteRecord r : removed) {
            clearGhostsForStructure(r.structureId());
        }
        return removed;
    }

    public synchronized void clear() {
        fieldSites.clear();
        damagedGhosts.clear();
        hammerStates.clear();
        shovelStates.clear();
        activeTrenches.clear();
        nextSeq = 1L;
    }

    public static long packPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    public static boolean isFriendlyGhostTrackableKind(StructureRegistry.StructureKind kind) {
        if (kind == null) return false;
        return switch (kind) {
            case HQ_SLOT, HQ_GATE, HQ_BASTION,
                    OUTPOST_FRIENDLY, SEA_HARBOR, ROAD_SEGMENT,
                    MINE_SPUR_ROAD, PLAYER_FORTIFICATION, PLAYER_EMPLACEMENT -> true;
            case HQ_PERIMETER, HQ_INTERNAL_ROAD, OUTPOST_ENEMY, CITADEL_SHELL, POI -> false;
        };
    }

    /**
     * Exact containment check for irregular/diagonal field builds (LINE_WALL, MINE_SPUR_ROAD)
     * so coarse AABB bounding boxes do not swallow adjacent grass/air coordinates.
     */
    public static boolean doesSiteFootprintContain(
            StructureRegistry.StructureEntry e,
            FieldSiteRecord site,
            int x,
            int y,
            int z
    ) {
        if (e == null || !e.contains(x, y, z)) return false;
        if (e.kind() == StructureRegistry.StructureKind.MINE_SPUR_ROAD && e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
            int halfW = Math.max(1, e.roadWidth() / 2);
            boolean withinXZ = false;
            for (int[] pt : e.roadCenterline()) {
                if (Math.abs(x - pt[0]) <= halfW && Math.abs(z - pt[2]) <= halfW) {
                    withinXZ = true;
                    break;
                }
            }
            if (!withinXZ) return false;
            int colDeckY = FrontlineCorridorLogic.resolveRoadColumnDeckY(e.roadCenterline(), x, z);
            boolean underConstruction = e.buildState() == StructureRegistry.BuildState.UNDER_CONSTRUCTION;
            int yLow = Math.min(e.minY(), colDeckY - 1);
            int yHigh = underConstruction ? (colDeckY + 3) : colDeckY;
            if (y >= yLow && y <= yHigh) {
                return true;
            }
            if (!underConstruction && site != null && !site.plannedBlocks().isEmpty()) {
                for (SavedBlock sb : site.plannedBlocks()) {
                    if (sb.x() == x && sb.y() == y && sb.z() == z
                            && sb.blockSpec() != null && !sb.blockSpec().isBlank() && !"minecraft:air".equals(sb.blockSpec())) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (e.kind() == StructureRegistry.StructureKind.ROAD_SEGMENT && e.roadCenterline() != null && !e.roadCenterline().isEmpty()) {
            int halfW = Math.max(2, e.roadWidth() / 2 + 2);
            List<int[]> pts = e.roadCenterline();
            if (pts.size() == 1) {
                int[] pt = pts.get(0);
                return Math.hypot(x - pt[0], z - pt[2]) <= halfW && y <= pt[1] + 5;
            }
            for (int i = 0; i < pts.size() - 1; i++) {
                int[] a = pts.get(i);
                int[] b = pts.get(i + 1);
                double[] cp = FrontlineCorridorLogic.closestPointOnSegmentXZ(x, z, a[0], a[2], b[0], b[2]);
                if (Math.hypot(x - cp[0], z - cp[1]) <= halfW && y <= Math.max(a[1], b[1]) + 5) {
                    return true;
                }
            }
            return false;
        }
        if (site != null && e.kind() == StructureRegistry.StructureKind.PLAYER_FORTIFICATION
                && e.blueprintId() != null && e.blueprintId().startsWith("wall/")
                && !site.plannedBlocks().isEmpty()) {
            for (SavedBlock sb : site.plannedBlocks()) {
                if (sb.x() == x && sb.y() == y && sb.z() == z) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    public synchronized byte[] toCompressedBytes() {
        JsonObject root = new JsonObject();
        root.addProperty("nextSeq", nextSeq);

        JsonArray sitesArr = new JsonArray();
        for (FieldSiteRecord r : fieldSites.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("structureId", r.structureId());
            o.addProperty("kindName", r.kindName());
            o.addProperty("blueprintId", r.blueprintId());
            o.addProperty("crateId", r.crateId());
            o.addProperty("ownerUuid", r.ownerUuid());
            o.addProperty("createdDay", r.createdDay());
            o.addProperty("completedGameTime", r.completedGameTime());
            o.addProperty("paidCredits", r.paidCredits());
            o.addProperty("paidAlloy", r.paidAlloy());
            o.addProperty("paidTechCores", r.paidTechCores());
            o.addProperty("paidCrateItemId", r.paidCrateItemId());
            o.addProperty("paidTreasuryCredits", r.paidTreasuryCredits());
            o.addProperty("facingDeg", r.facingDeg());
            o.addProperty("linkedEntityUuid", r.linkedEntityUuid());
            o.addProperty("linkedEntityType", r.linkedEntityType());
            o.addProperty("entityX", r.entityX());
            o.addProperty("entityY", r.entityY());
            o.addProperty("entityZ", r.entityZ());
            o.addProperty("entityAliveAtDawn", r.entityAliveAtDawn());
            o.add("plannedBlocks", encodeBlockList(r.plannedBlocks()));
            o.add("originalTerrainBlocks", encodeBlockList(r.originalTerrainBlocks()));
            if (r.roadCenterline() != null && !r.roadCenterline().isEmpty()) {
                JsonArray clArr = new JsonArray();
                for (int[] pt : r.roadCenterline()) {
                    JsonArray pa = new JsonArray();
                    for (int v : pt) pa.add(v);
                    clArr.add(pa);
                }
                o.add("roadCenterline", clArr);
            }
            if (r.roadWidth() > 0) {
                o.addProperty("roadWidth", r.roadWidth());
            }
            if (r.suppressInitialAmmo()) {
                o.addProperty("suppressInitialAmmo", true);
            }
            sitesArr.add(o);
        }
        root.add("sites", sitesArr);

        JsonArray ghostArr = new JsonArray();
        for (DamagedGhostRecord g : damagedGhosts.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("x", g.x());
            o.addProperty("y", g.y());
            o.addProperty("z", g.z());
            o.addProperty("structureId", g.structureId());
            o.addProperty("spec", g.expectedBlockSpec());
            o.addProperty("day", g.damagedDay());
            ghostArr.add(o);
        }
        root.add("ghosts", ghostArr);

        JsonArray hmArr = new JsonArray();
        for (Map.Entry<UUID, HammerPlayerState> he : hammerStates.entrySet()) {
            JsonObject o = new JsonObject();
            HammerPlayerState hst = he.getValue();
            o.addProperty("uuid", he.getKey().toString());
            o.addProperty("mode", hst.mode.id());
            o.addProperty("wallStyleId", hst.wallStyleId);
            o.addProperty("roadStyleId", hst.roadStyleId);
            o.addProperty("heightMode", hst.heightMode);
            o.addProperty("airDistance", hst.airDistance);
            o.addProperty("hasStartPos", hst.hasStartPos);
            o.addProperty("startX", hst.startX);
            o.addProperty("startY", hst.startY);
            o.addProperty("startZ", hst.startZ);
            o.addProperty("hasEndPos", hst.hasEndPos);
            o.addProperty("endX", hst.endX);
            o.addProperty("endY", hst.endY);
            o.addProperty("endZ", hst.endZ);
            hmArr.add(o);
        }
        root.add("hammerStates", hmArr);

        JsonArray shArr = new JsonArray();
        for (Map.Entry<UUID, ShovelPlayerState> se : shovelStates.entrySet()) {
            JsonObject o = new JsonObject();
            ShovelPlayerState sst = se.getValue();
            o.addProperty("uuid", se.getKey().toString());
            o.addProperty("mode", sst.mode);
            o.addProperty("width", sst.width);
            o.addProperty("depth", sst.depth);
            JsonArray na = new JsonArray();
            for (int[] p : sst.nodes) {
                JsonArray row = new JsonArray();
                row.add(p[0]);
                row.add(p[1]);
                row.add(p[2]);
                na.add(row);
            }
            o.add("nodes", na);
            shArr.add(o);
        }
        root.add("shovelStates", shArr);

        JsonArray trArr = new JsonArray();
        for (ActiveTrenchJob tj : activeTrenches.values()) {
            if (tj.remainingBlocks.isEmpty()) continue;
            JsonObject o = new JsonObject();
            o.addProperty("id", tj.id);
            o.addProperty("ownerUuid", tj.ownerUuid);
            o.addProperty("minX", tj.minX);
            o.addProperty("minY", tj.minY);
            o.addProperty("minZ", tj.minZ);
            o.addProperty("maxX", tj.maxX);
            o.addProperty("maxY", tj.maxY);
            o.addProperty("maxZ", tj.maxZ);
            o.addProperty("totalCount", tj.totalCount);
            JsonArray rb = new JsonArray();
            for (int[] p : tj.remainingBlocks) {
                JsonArray row = new JsonArray();
                row.add(p[0]);
                row.add(p[1]);
                row.add(p[2]);
                rb.add(row);
            }
            o.add("remainingBlocks", rb);
            if (tj.markerBlocks != null && !tj.markerBlocks.isEmpty()) {
                JsonArray mb = new JsonArray();
                for (int[] mp : tj.markerBlocks) {
                    JsonArray row = new JsonArray();
                    row.add(mp[0]);
                    row.add(mp[1]);
                    row.add(mp[2]);
                    mb.add(row);
                }
                o.add("markerBlocks", mb);
            }
            trArr.add(o);
        }
        root.add("activeTrenches", trArr);

        String json = GSON.toJson(root);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing FieldConstructionStore", ex);
        }
    }

    public synchronized void loadCompressedBytes(byte[] raw) {
        clear();
        if (raw == null || raw.length == 0) return;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw);
             GZIPInputStream gz = new GZIPInputStream(bais)) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            nextSeq = root.has("nextSeq") ? Math.max(1L, root.get("nextSeq").getAsLong()) : 1L;

            if (root.has("sites") && root.get("sites").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("sites")) {
                    JsonObject o = el.getAsJsonObject();
                    List<int[]> roadCl = new ArrayList<>();
                    if (o.has("roadCenterline") && o.get("roadCenterline").isJsonArray()) {
                        for (JsonElement pe : o.getAsJsonArray("roadCenterline")) {
                            JsonArray pa = pe.getAsJsonArray();
                            int[] coords = new int[pa.size()];
                            for (int pi = 0; pi < pa.size(); pi++) coords[pi] = pa.get(pi).getAsInt();
                            roadCl.add(coords);
                        }
                    }
                    FieldSiteRecord r = new FieldSiteRecord(
                            o.get("structureId").getAsString(),
                            o.get("kindName").getAsString(),
                            o.get("blueprintId").getAsString(),
                            o.get("crateId").getAsString(),
                            o.get("ownerUuid").getAsString(),
                            o.get("createdDay").getAsInt(),
                            o.get("completedGameTime").getAsLong(),
                            o.get("paidCredits").getAsLong(),
                            o.get("paidAlloy").getAsInt(),
                            o.get("paidTechCores").getAsLong(),
                            o.get("paidCrateItemId").getAsString(),
                            o.has("paidTreasuryCredits") ? o.get("paidTreasuryCredits").getAsLong() : 0L,
                            o.get("facingDeg").getAsInt(),
                            o.get("linkedEntityUuid").getAsString(),
                            o.get("linkedEntityType").getAsString(),
                            o.get("entityX").getAsDouble(),
                            o.get("entityY").getAsDouble(),
                            o.get("entityZ").getAsDouble(),
                            o.get("entityAliveAtDawn").getAsBoolean(),
                            decodeBlockList(o.getAsJsonArray("plannedBlocks")),
                            decodeBlockList(o.getAsJsonArray("originalTerrainBlocks")),
                            Collections.unmodifiableList(roadCl),
                            o.has("roadWidth") ? o.get("roadWidth").getAsInt() : 0,
                            o.has("suppressInitialAmmo") && o.get("suppressInitialAmmo").getAsBoolean()
                    );
                    fieldSites.put(r.structureId(), r);
                }
            }
            if (root.has("ghosts") && root.get("ghosts").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("ghosts")) {
                    JsonObject o = el.getAsJsonObject();
                    int x = o.get("x").getAsInt();
                    int y = o.get("y").getAsInt();
                    int z = o.get("z").getAsInt();
                    long packed = packPos(x, y, z);
                    damagedGhosts.put(packed, new DamagedGhostRecord(
                            packed, x, y, z,
                            o.get("structureId").getAsString(),
                            o.get("spec").getAsString(),
                            o.get("day").getAsInt()
                    ));
                }
            }
            if (root.has("hammerStates") && root.get("hammerStates").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("hammerStates")) {
                    JsonObject o = el.getAsJsonObject();
                    try {
                        UUID u = UUID.fromString(o.get("uuid").getAsString());
                        HammerPlayerState st = new HammerPlayerState();
                        st.mode = HammerMode.fromId(o.get("mode").getAsString());
                        st.wallStyleId = o.get("wallStyleId").getAsString();
                        if (o.has("roadStyleId")) st.roadStyleId = o.get("roadStyleId").getAsString();
                        if (o.has("heightMode")) st.heightMode = Math.max(0, Math.min(2, o.get("heightMode").getAsInt()));
                        if (o.has("airDistance")) st.airDistance = Math.max(3, Math.min(32, o.get("airDistance").getAsInt()));
                        if (o.has("hasStartPos")) st.hasStartPos = o.get("hasStartPos").getAsBoolean();
                        if (o.has("startX")) st.startX = o.get("startX").getAsInt();
                        if (o.has("startY")) st.startY = o.get("startY").getAsInt();
                        if (o.has("startZ")) st.startZ = o.get("startZ").getAsInt();
                        if (o.has("hasEndPos")) st.hasEndPos = o.get("hasEndPos").getAsBoolean();
                        if (o.has("endX")) st.endX = o.get("endX").getAsInt();
                        if (o.has("endY")) st.endY = o.get("endY").getAsInt();
                        if (o.has("endZ")) st.endZ = o.get("endZ").getAsInt();
                        hammerStates.put(u, st);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            if (root.has("shovelStates") && root.get("shovelStates").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("shovelStates")) {
                    JsonObject o = el.getAsJsonObject();
                    try {
                        UUID u = UUID.fromString(o.get("uuid").getAsString());
                        ShovelPlayerState sst = new ShovelPlayerState();
                        if (o.has("mode")) sst.mode = Math.max(0, Math.min(2, o.get("mode").getAsInt()));
                        if (o.has("width")) sst.width = Math.max(1, Math.min(3, o.get("width").getAsInt()));
                        if (o.has("depth")) sst.depth = Math.max(1, Math.min(3, o.get("depth").getAsInt()));
                        if (o.has("nodes") && o.get("nodes").isJsonArray()) {
                            for (JsonElement ne : o.getAsJsonArray("nodes")) {
                                JsonArray pa = ne.getAsJsonArray();
                                if (pa.size() >= 3) {
                                    sst.nodes.add(new int[]{pa.get(0).getAsInt(), pa.get(1).getAsInt(), pa.get(2).getAsInt()});
                                }
                            }
                        }
                        shovelStates.put(u, sst);
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            if (root.has("activeTrenches") && root.get("activeTrenches").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("activeTrenches")) {
                    JsonObject o = el.getAsJsonObject();
                    List<int[]> rem = new ArrayList<>();
                    if (o.has("remainingBlocks") && o.get("remainingBlocks").isJsonArray()) {
                        for (JsonElement re : o.getAsJsonArray("remainingBlocks")) {
                            JsonArray pa = re.getAsJsonArray();
                            if (pa.size() >= 3) {
                                rem.add(new int[]{pa.get(0).getAsInt(), pa.get(1).getAsInt(), pa.get(2).getAsInt()});
                            }
                        }
                    }
                    List<int[]> mk = new ArrayList<>();
                    if (o.has("markerBlocks") && o.get("markerBlocks").isJsonArray()) {
                        for (JsonElement me : o.getAsJsonArray("markerBlocks")) {
                            JsonArray pa = me.getAsJsonArray();
                            if (pa.size() >= 3) {
                                mk.add(new int[]{pa.get(0).getAsInt(), pa.get(1).getAsInt(), pa.get(2).getAsInt()});
                            }
                        }
                    }
                    ActiveTrenchJob job = new ActiveTrenchJob(
                            o.get("id").getAsString(),
                            o.get("ownerUuid").getAsString(),
                            o.get("minX").getAsInt(),
                            o.get("minY").getAsInt(),
                            o.get("minZ").getAsInt(),
                            o.get("maxX").getAsInt(),
                            o.get("maxY").getAsInt(),
                            o.get("maxZ").getAsInt(),
                            o.get("totalCount").getAsInt(),
                            rem,
                            mk
                    );
                    if (!job.remainingBlocks.isEmpty()) {
                        activeTrenches.put(job.id, job);
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing FieldConstructionStore", ex);
        }
    }

    private static JsonArray encodeBlockList(List<SavedBlock> list) {
        JsonArray arr = new JsonArray();
        if (list == null) return arr;
        for (SavedBlock b : list) {
            JsonArray row = new JsonArray();
            row.add(b.x());
            row.add(b.y());
            row.add(b.z());
            row.add(b.blockSpec());
            arr.add(row);
        }
        return arr;
    }

    private static List<SavedBlock> decodeBlockList(JsonArray arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        List<SavedBlock> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            JsonArray row = el.getAsJsonArray();
            out.add(new SavedBlock(
                    row.get(0).getAsInt(),
                    row.get(1).getAsInt(),
                    row.get(2).getAsInt(),
                    row.get(3).getAsString()
            ));
        }
        return Collections.unmodifiableList(out);
    }
}
