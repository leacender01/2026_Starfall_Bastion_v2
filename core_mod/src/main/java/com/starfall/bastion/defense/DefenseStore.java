package com.starfall.bastion.defense;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java persistent store for Phase 4 Base Power Grid, MFFS 4-gate + core mini-dome shields,
 * HQ smart minefields, system-only CBC turrets, TaCZ sentry turrets, B1 AE2 storage, and helipad service.
 * Serialized via GZIP JSON inside CampaignSavedData and daily dawn snapshots.
 */
public final class DefenseStore {
    public enum TurretFireMode {
        BALANCED("balanced", "均勻掃射"),
        AP("ap", "穿甲重擊"),
        AA("aa", "防空優先");

        private final String id;
        private final String zhLabel;

        TurretFireMode(String id, String zhLabel) {
            this.id = id;
            this.zhLabel = zhLabel;
        }

        public String id() {
            return id;
        }

        public String zhLabel() {
            return zhLabel;
        }

        public static TurretFireMode fromId(String raw) {
            if (raw == null) return BALANCED;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "ap", "armor", "anti_armor" -> AP;
                case "aa", "air", "anti_air" -> AA;
                default -> BALANCED;
            };
        }
    }

    public static final class PowerGridState {
        public int reactorTier = 0;
        public boolean substationOnline = false;
        public int supplyKw = 120;
        public int demandKw = 20;
        public double batteryKwSec = 6000.0;
        public double batteryMaxKwSec = 6000.0;
        public boolean batteryInitialized = false;
        public boolean blackoutActive = false;
        public String blackoutReason = "";
        public int blackoutRemainingTicks = 0;
        public int batteryStabilizeRemainingTicks = 0;
        public final Set<String> shedSystems = new LinkedHashSet<>();
        public int tripCount = 0;
        public int extraDemandKwForTest = 0;
    }

    public record GateShieldSpan(
            String gateId,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ
    ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
    }

    public static final class MffsShieldState {
        public int tier = 1;
        public int shieldHp = 2000;
        public int shieldMaxHp = 2000;
        public boolean enabled = true;
        public boolean collapsed = false;
        public boolean fieldPhysicallyActive = false;
        public long totalAbsorbedDamage = 0L;
        public int coreDomeX = 0;
        public int coreDomeY = 64;
        public int coreDomeZ = 0;
        public int coreDomeRadius = 18;
        public boolean coreDomeConfigured = false;
        public final List<GateShieldSpan> gateSpans = new ArrayList<>();
    }

    public static final class MinefieldNode {
        public final String nodeId;
        public final String gateId;
        public final int x;
        public final int y;
        public final int z;
        public boolean armed = true;
        public int rearmTicksRemaining = 0;
        public int triggeredCount = 0;
        public int killCount = 0;
        public boolean blocksPlaced = false;
        public int createdDay = 1;

        public MinefieldNode(String nodeId, String gateId, int x, int y, int z) {
            this.nodeId = nodeId;
            this.gateId = gateId;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public static final class CbcTurretRecord {
        public final String turretId;
        public String bastionId = "";
        public int mountX = 0;
        public int mountY = 64;
        public int mountZ = 0;
        public String role = "friendly_ag"; // friendly_ag | friendly_aa
        public String facing = "north";
        public int tier = 1;
        public boolean assembled = false;
        public boolean enabled = true;
        public float yawDeg = 0.0f;
        public float pitchDeg = 0.0f;
        public int fireCooldownTicks = 0;
        public int shotsFired = 0;
        public int kills = 0;
        public int reassembleCount = 0;
        public int createdDay = 1;

        public CbcTurretRecord(String turretId) {
            this.turretId = turretId;
        }
    }

    public static final class TaczTurretRecord {
        public final String turretId;
        public String entityUuid = "";
        public String ownerZone = "hq"; // "hq" or outpost structureId
        public String gunId = "tacz:m249";
        public double x = 0.0;
        public double y = 64.0;
        public double z = 0.0;
        public boolean active = true;
        public boolean needsRespawn = false;
        public int starvedReserveShotsRemaining = 30;
        public boolean lastStarvedState = false;
        public int shotsFired = 0;
        public int kills = 0;
        public int createdDay = 1;

        public TaczTurretRecord(String turretId) {
            this.turretId = turretId;
        }
    }

    public static final class Ae2StorageState {
        public int logisticsTier = 0;
        public boolean online = false;
        public int driveX = 0;
        public int driveY = 64;
        public int driveZ = 0;
        public boolean driveLocated = false;
        public int installedCells = 0;
        public int provisionedTier = -1;
        public String installedCellItemId = "ae2:item_storage_cell_1k";
        public long lastEnergyInjectedFe = 0L;
    }

    public static final class HelipadServiceState {
        public int padX = 0;
        public int padY = 64;
        public int padZ = 0;
        public boolean padLocated = false;
        public boolean online = false;
        public int totalRefuels = 0;
        public int totalRepairs = 0;
        public int totalRearms = 0;
        public long totalCreditsCharged = 0L;
        public int insufficientFundsSkips = 0;
    }

    private static final Gson GSON = new GsonBuilder().create();
    public static final Set<String> VALID_SHED_SYSTEMS = Set.of("mffs", "cbc", "tacz", "ae2", "helipad", "radar");

    private final PowerGridState power = new PowerGridState();
    private final MffsShieldState mffs = new MffsShieldState();
    private final List<MinefieldNode> minefieldNodes = new ArrayList<>();
    private final Map<String, CbcTurretRecord> cbcTurrets = new LinkedHashMap<>();
    private final Map<String, TaczTurretRecord> taczTurrets = new LinkedHashMap<>();
    private final Set<String> pendingDiscardTaczUuids = new LinkedHashSet<>();
    private final Set<String> pendingOrphanForceFields = new LinkedHashSet<>();
    private final Set<String> pendingDespawnCbcCoords = new LinkedHashSet<>();
    private final Set<String> pendingClearMineCoords = new LinkedHashSet<>();
    private TurretFireMode turretFireMode = TurretFireMode.BALANCED;
    private final Ae2StorageState ae2 = new Ae2StorageState();
    private final HelipadServiceState helipad = new HelipadServiceState();
    private long defenseRollbackEpoch = 1L;
    private int nextTaczSeq = 1;
    private boolean initializedDefaults = false;

    public synchronized PowerGridState getPower() {
        return power;
    }

    public synchronized MffsShieldState getMffs() {
        return mffs;
    }

    public synchronized List<MinefieldNode> getMinefieldNodesMutable() {
        return minefieldNodes;
    }

    public synchronized List<MinefieldNode> allMinefieldNodes() {
        return List.copyOf(minefieldNodes);
    }

    public synchronized void replaceMinefieldNodes(List<MinefieldNode> next) {
        minefieldNodes.clear();
        if (next != null) minefieldNodes.addAll(next);
    }

    public synchronized void putCbcTurret(CbcTurretRecord rec) {
        if (rec != null && rec.turretId != null && !rec.turretId.isBlank()) {
            cbcTurrets.put(rec.turretId, rec);
        }
    }

    public synchronized CbcTurretRecord getCbcTurret(String id) {
        return id == null ? null : cbcTurrets.get(id);
    }

    public synchronized CbcTurretRecord removeCbcTurret(String id) {
        return id == null ? null : cbcTurrets.remove(id);
    }

    public synchronized Collection<CbcTurretRecord> allCbcTurrets() {
        return List.copyOf(cbcTurrets.values());
    }

    public synchronized String allocateTaczTurretId() {
        String cand;
        do {
            cand = "tacz_" + (nextTaczSeq++);
        } while (taczTurrets.containsKey(cand));
        return cand;
    }

    public synchronized void putTaczTurret(TaczTurretRecord rec) {
        if (rec != null && rec.turretId != null && !rec.turretId.isBlank()) {
            taczTurrets.put(rec.turretId, rec);
        }
    }

    public synchronized TaczTurretRecord getTaczTurret(String id) {
        return id == null ? null : taczTurrets.get(id);
    }

    public synchronized TaczTurretRecord findTaczTurretByEntityUuid(String entityUuid) {
        if (entityUuid == null || entityUuid.isBlank()) return null;
        for (TaczTurretRecord r : taczTurrets.values()) {
            if (entityUuid.equals(r.entityUuid)) return r;
        }
        return null;
    }

    public synchronized TaczTurretRecord removeTaczTurret(String id) {
        return id == null ? null : taczTurrets.remove(id);
    }

    public synchronized Collection<TaczTurretRecord> allTaczTurrets() {
        return List.copyOf(taczTurrets.values());
    }

    public synchronized void addPendingDiscardTaczUuid(String uuid) {
        if (uuid != null && !uuid.isBlank()) {
            pendingDiscardTaczUuids.add(uuid);
        }
    }

    public synchronized boolean consumePendingDiscardTaczUuid(String uuid) {
        return uuid != null && pendingDiscardTaczUuids.remove(uuid);
    }

    public synchronized Set<String> allPendingDiscardTaczUuids() {
        return Set.copyOf(pendingDiscardTaczUuids);
    }

    public synchronized void addPendingOrphanForceField(int x, int y, int z) {
        if (pendingOrphanForceFields.size() < 20000) {
            pendingOrphanForceFields.add(x + "," + y + "," + z);
        }
    }

    public synchronized boolean removePendingOrphanForceField(int x, int y, int z) {
        return pendingOrphanForceFields.remove(x + "," + y + "," + z);
    }

    public synchronized boolean removePendingOrphanForceFieldKey(String key) {
        return key != null && pendingOrphanForceFields.remove(key);
    }

    public synchronized List<String> allPendingOrphanForceFields() {
        return List.copyOf(pendingOrphanForceFields);
    }

    public synchronized void clearPendingOrphanForceFields() {
        pendingOrphanForceFields.clear();
    }

    public synchronized void addPendingDespawnCbcCoord(int x, int y, int z) {
        if (pendingDespawnCbcCoords.size() < 256) {
            pendingDespawnCbcCoords.add(x + "," + y + "," + z);
        }
    }

    public synchronized boolean removePendingDespawnCbcCoord(int x, int y, int z) {
        return pendingDespawnCbcCoords.remove(x + "," + y + "," + z);
    }

    public synchronized boolean removePendingDespawnCbcCoordKey(String key) {
        return key != null && pendingDespawnCbcCoords.remove(key);
    }

    public synchronized List<String> allPendingDespawnCbcCoords() {
        return List.copyOf(pendingDespawnCbcCoords);
    }

    public synchronized void addPendingClearMineCoord(int x, int y, int z) {
        if (pendingClearMineCoords.size() < 256) {
            pendingClearMineCoords.add(x + "," + y + "," + z);
        }
    }

    public synchronized boolean removePendingClearMineCoord(int x, int y, int z) {
        return pendingClearMineCoords.remove(x + "," + y + "," + z);
    }

    public synchronized boolean removePendingClearMineCoordKey(String key) {
        return key != null && pendingClearMineCoords.remove(key);
    }

    public synchronized List<String> allPendingClearMineCoords() {
        return List.copyOf(pendingClearMineCoords);
    }

    public synchronized TurretFireMode getTurretFireMode() {
        return turretFireMode;
    }

    public synchronized void setTurretFireMode(TurretFireMode mode) {
        this.turretFireMode = mode == null ? TurretFireMode.BALANCED : mode;
    }

    public synchronized Ae2StorageState getAe2() {
        return ae2;
    }

    public synchronized HelipadServiceState getHelipad() {
        return helipad;
    }

    public synchronized long getDefenseRollbackEpoch() {
        return defenseRollbackEpoch;
    }

    public synchronized long bumpDefenseRollbackEpoch() {
        defenseRollbackEpoch++;
        return defenseRollbackEpoch;
    }

    public synchronized boolean isInitializedDefaults() {
        return initializedDefaults;
    }

    public synchronized void setInitializedDefaults(boolean v) {
        this.initializedDefaults = v;
    }

    public synchronized boolean isInsideAnyGateShieldSpan(int x, int y, int z) {
        for (GateShieldSpan s : mffs.gateSpans) {
            if (s.contains(x, y, z)) return true;
        }
        return false;
    }

    public synchronized boolean isNearCoreDome(int x, int y, int z) {
        if (!mffs.coreDomeConfigured) return false;
        double dx = (x + 0.5) - (mffs.coreDomeX + 0.5);
        double dy = (y + 0.5) - (mffs.coreDomeY + 0.5);
        double dz = (z + 0.5) - (mffs.coreDomeZ + 0.5);
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        return Math.abs(d - mffs.coreDomeRadius) <= 2.2;
    }

    public synchronized boolean isOnCoreDomeShell(int x, int y, int z) {
        if (!mffs.coreDomeConfigured || mffs.coreDomeRadius < 6) return false;
        int r = mffs.coreDomeRadius;
        int dx = x - mffs.coreDomeX;
        int dy = y - mffs.coreDomeY;
        int dz = z - mffs.coreDomeZ;
        if (dy < 0 || dy > r || Math.abs(dx) > r || Math.abs(dz) > r) return false;
        double d = Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz);
        return d >= (r - 0.55) && d <= (r + 0.45);
    }

    public synchronized void clear() {
        power.reactorTier = 0;
        power.substationOnline = false;
        power.supplyKw = 120;
        power.demandKw = 20;
        power.batteryKwSec = 6000.0;
        power.batteryMaxKwSec = 6000.0;
        power.batteryInitialized = false;
        power.blackoutActive = false;
        power.blackoutReason = "";
        power.blackoutRemainingTicks = 0;
        power.batteryStabilizeRemainingTicks = 0;
        power.shedSystems.clear();
        power.tripCount = 0;
        power.extraDemandKwForTest = 0;

        mffs.tier = 1;
        mffs.shieldHp = 2000;
        mffs.shieldMaxHp = 2000;
        mffs.enabled = true;
        mffs.collapsed = false;
        mffs.fieldPhysicallyActive = false;
        mffs.totalAbsorbedDamage = 0L;
        mffs.coreDomeX = 0;
        mffs.coreDomeY = 64;
        mffs.coreDomeZ = 0;
        mffs.coreDomeRadius = 18;
        mffs.coreDomeConfigured = false;
        mffs.gateSpans.clear();

        minefieldNodes.clear();
        cbcTurrets.clear();
        taczTurrets.clear();
        pendingDiscardTaczUuids.clear();
        pendingOrphanForceFields.clear();
        pendingDespawnCbcCoords.clear();
        pendingClearMineCoords.clear();
        turretFireMode = TurretFireMode.BALANCED;

        ae2.logisticsTier = 0;
        ae2.online = false;
        ae2.driveX = 0;
        ae2.driveY = 64;
        ae2.driveZ = 0;
        ae2.driveLocated = false;
        ae2.installedCells = 0;
        ae2.provisionedTier = -1;
        ae2.installedCellItemId = "ae2:item_storage_cell_1k";
        ae2.lastEnergyInjectedFe = 0L;

        helipad.padX = 0;
        helipad.padY = 64;
        helipad.padZ = 0;
        helipad.padLocated = false;
        helipad.online = false;
        helipad.totalRefuels = 0;
        helipad.totalRepairs = 0;
        helipad.totalRearms = 0;
        helipad.totalCreditsCharged = 0L;
        helipad.insufficientFundsSkips = 0;

        defenseRollbackEpoch = 1L;
        nextTaczSeq = 1;
        initializedDefaults = false;
    }

    public synchronized byte[] toCompressedBytes() {
        JsonObject root = new JsonObject();
        root.addProperty("turretFireMode", turretFireMode.id());
        root.addProperty("defenseRollbackEpoch", defenseRollbackEpoch);
        root.addProperty("nextTaczSeq", nextTaczSeq);
        root.addProperty("initializedDefaults", initializedDefaults);

        JsonObject po = new JsonObject();
        po.addProperty("reactorTier", power.reactorTier);
        po.addProperty("substationOnline", power.substationOnline);
        po.addProperty("supplyKw", power.supplyKw);
        po.addProperty("demandKw", power.demandKw);
        po.addProperty("batteryKwSec", power.batteryKwSec);
        po.addProperty("batteryMaxKwSec", power.batteryMaxKwSec);
        po.addProperty("batteryInitialized", power.batteryInitialized);
        po.addProperty("blackoutActive", power.blackoutActive);
        po.addProperty("blackoutReason", power.blackoutReason);
        po.addProperty("blackoutRemainingTicks", power.blackoutRemainingTicks);
        po.addProperty("batteryStabilizeRemainingTicks", power.batteryStabilizeRemainingTicks);
        po.addProperty("tripCount", power.tripCount);
        po.addProperty("extraDemandKwForTest", power.extraDemandKwForTest);
        JsonArray shedArr = new JsonArray();
        for (String s : power.shedSystems) shedArr.add(s);
        po.add("shedSystems", shedArr);
        root.add("power", po);

        JsonObject mo = new JsonObject();
        mo.addProperty("tier", mffs.tier);
        mo.addProperty("shieldHp", mffs.shieldHp);
        mo.addProperty("shieldMaxHp", mffs.shieldMaxHp);
        mo.addProperty("enabled", mffs.enabled);
        mo.addProperty("collapsed", mffs.collapsed);
        mo.addProperty("fieldPhysicallyActive", mffs.fieldPhysicallyActive);
        mo.addProperty("totalAbsorbedDamage", mffs.totalAbsorbedDamage);
        mo.addProperty("coreDomeX", mffs.coreDomeX);
        mo.addProperty("coreDomeY", mffs.coreDomeY);
        mo.addProperty("coreDomeZ", mffs.coreDomeZ);
        mo.addProperty("coreDomeRadius", mffs.coreDomeRadius);
        mo.addProperty("coreDomeConfigured", mffs.coreDomeConfigured);
        JsonArray gsArr = new JsonArray();
        for (GateShieldSpan gs : mffs.gateSpans) {
            JsonObject go = new JsonObject();
            go.addProperty("gateId", gs.gateId());
            go.addProperty("minX", gs.minX());
            go.addProperty("minY", gs.minY());
            go.addProperty("minZ", gs.minZ());
            go.addProperty("maxX", gs.maxX());
            go.addProperty("maxY", gs.maxY());
            go.addProperty("maxZ", gs.maxZ());
            gsArr.add(go);
        }
        mo.add("gateSpans", gsArr);
        root.add("mffs", mo);

        JsonArray mfArr = new JsonArray();
        for (MinefieldNode n : minefieldNodes) {
            JsonObject no = new JsonObject();
            no.addProperty("nodeId", n.nodeId);
            no.addProperty("gateId", n.gateId);
            no.addProperty("x", n.x);
            no.addProperty("y", n.y);
            no.addProperty("z", n.z);
            no.addProperty("armed", n.armed);
            no.addProperty("rearmTicksRemaining", n.rearmTicksRemaining);
            no.addProperty("triggeredCount", n.triggeredCount);
            no.addProperty("killCount", n.killCount);
            no.addProperty("blocksPlaced", n.blocksPlaced);
            no.addProperty("createdDay", n.createdDay);
            mfArr.add(no);
        }
        root.add("minefieldNodes", mfArr);

        JsonArray cbcArr = new JsonArray();
        for (CbcTurretRecord c : cbcTurrets.values()) {
            JsonObject co = new JsonObject();
            co.addProperty("turretId", c.turretId);
            co.addProperty("bastionId", c.bastionId);
            co.addProperty("mountX", c.mountX);
            co.addProperty("mountY", c.mountY);
            co.addProperty("mountZ", c.mountZ);
            co.addProperty("role", c.role);
            co.addProperty("facing", c.facing);
            co.addProperty("tier", c.tier);
            co.addProperty("assembled", c.assembled);
            co.addProperty("enabled", c.enabled);
            co.addProperty("yawDeg", c.yawDeg);
            co.addProperty("pitchDeg", c.pitchDeg);
            co.addProperty("fireCooldownTicks", c.fireCooldownTicks);
            co.addProperty("shotsFired", c.shotsFired);
            co.addProperty("kills", c.kills);
            co.addProperty("reassembleCount", c.reassembleCount);
            co.addProperty("createdDay", c.createdDay);
            cbcArr.add(co);
        }
        root.add("cbcTurrets", cbcArr);

        JsonArray tzArr = new JsonArray();
        for (TaczTurretRecord t : taczTurrets.values()) {
            JsonObject to = new JsonObject();
            to.addProperty("turretId", t.turretId);
            to.addProperty("entityUuid", t.entityUuid);
            to.addProperty("ownerZone", t.ownerZone);
            to.addProperty("gunId", t.gunId);
            to.addProperty("x", t.x);
            to.addProperty("y", t.y);
            to.addProperty("z", t.z);
            to.addProperty("active", t.active);
            to.addProperty("needsRespawn", t.needsRespawn);
            to.addProperty("starvedReserveShotsRemaining", t.starvedReserveShotsRemaining);
            to.addProperty("lastStarvedState", t.lastStarvedState);
            to.addProperty("shotsFired", t.shotsFired);
            to.addProperty("kills", t.kills);
            to.addProperty("createdDay", t.createdDay);
            tzArr.add(to);
        }
        root.add("taczTurrets", tzArr);

        JsonArray pdArr = new JsonArray();
        for (String u : pendingDiscardTaczUuids) pdArr.add(u);
        root.add("pendingDiscardTaczUuids", pdArr);

        JsonArray ofArr = new JsonArray();
        for (String c : pendingOrphanForceFields) ofArr.add(c);
        root.add("pendingOrphanForceFields", ofArr);

        JsonArray pcArr = new JsonArray();
        for (String c : pendingDespawnCbcCoords) pcArr.add(c);
        root.add("pendingDespawnCbcCoords", pcArr);

        JsonArray pmArr = new JsonArray();
        for (String c : pendingClearMineCoords) pmArr.add(c);
        root.add("pendingClearMineCoords", pmArr);

        JsonObject ao = new JsonObject();
        ao.addProperty("logisticsTier", ae2.logisticsTier);
        ao.addProperty("online", ae2.online);
        ao.addProperty("driveX", ae2.driveX);
        ao.addProperty("driveY", ae2.driveY);
        ao.addProperty("driveZ", ae2.driveZ);
        ao.addProperty("driveLocated", ae2.driveLocated);
        ao.addProperty("installedCells", ae2.installedCells);
        ao.addProperty("provisionedTier", ae2.provisionedTier);
        ao.addProperty("installedCellItemId", ae2.installedCellItemId);
        ao.addProperty("lastEnergyInjectedFe", ae2.lastEnergyInjectedFe);
        root.add("ae2", ao);

        JsonObject ho = new JsonObject();
        ho.addProperty("padX", helipad.padX);
        ho.addProperty("padY", helipad.padY);
        ho.addProperty("padZ", helipad.padZ);
        ho.addProperty("padLocated", helipad.padLocated);
        ho.addProperty("online", helipad.online);
        ho.addProperty("totalRefuels", helipad.totalRefuels);
        ho.addProperty("totalRepairs", helipad.totalRepairs);
        ho.addProperty("totalRearms", helipad.totalRearms);
        ho.addProperty("totalCreditsCharged", helipad.totalCreditsCharged);
        ho.addProperty("insufficientFundsSkips", helipad.insufficientFundsSkips);
        root.add("helipad", ho);

        String json = GSON.toJson(root);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing DefenseStore", ex);
        }
    }

    public synchronized void loadCompressedBytes(byte[] raw) {
        clear();
        if (raw == null || raw.length == 0) return;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw);
             GZIPInputStream gz = new GZIPInputStream(bais)) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            turretFireMode = root.has("turretFireMode") ? TurretFireMode.fromId(root.get("turretFireMode").getAsString()) : TurretFireMode.BALANCED;
            defenseRollbackEpoch = root.has("defenseRollbackEpoch") ? Math.max(1L, root.get("defenseRollbackEpoch").getAsLong()) : 1L;
            nextTaczSeq = root.has("nextTaczSeq") ? Math.max(1, root.get("nextTaczSeq").getAsInt()) : 1;
            initializedDefaults = root.has("initializedDefaults") && root.get("initializedDefaults").getAsBoolean();

            if (root.has("power") && root.get("power").isJsonObject()) {
                JsonObject po = root.getAsJsonObject("power");
                power.reactorTier = po.has("reactorTier") ? po.get("reactorTier").getAsInt() : 0;
                power.substationOnline = po.has("substationOnline") && po.get("substationOnline").getAsBoolean();
                power.supplyKw = po.has("supplyKw") ? po.get("supplyKw").getAsInt() : 120;
                power.demandKw = po.has("demandKw") ? po.get("demandKw").getAsInt() : 20;
                power.batteryKwSec = po.has("batteryKwSec") ? Math.max(0.0, po.get("batteryKwSec").getAsDouble()) : 6000.0;
                power.batteryMaxKwSec = po.has("batteryMaxKwSec") ? Math.max(0.0, po.get("batteryMaxKwSec").getAsDouble()) : 6000.0;
                power.batteryInitialized = po.has("batteryInitialized") && po.get("batteryInitialized").getAsBoolean();
                power.blackoutActive = po.has("blackoutActive") && po.get("blackoutActive").getAsBoolean();
                power.blackoutReason = po.has("blackoutReason") ? po.get("blackoutReason").getAsString() : "";
                power.blackoutRemainingTicks = po.has("blackoutRemainingTicks") ? Math.max(0, po.get("blackoutRemainingTicks").getAsInt()) : 0;
                power.batteryStabilizeRemainingTicks = po.has("batteryStabilizeRemainingTicks") ? Math.max(0, po.get("batteryStabilizeRemainingTicks").getAsInt()) : 0;
                power.tripCount = po.has("tripCount") ? Math.max(0, po.get("tripCount").getAsInt()) : 0;
                power.extraDemandKwForTest = po.has("extraDemandKwForTest") ? Math.max(0, po.get("extraDemandKwForTest").getAsInt()) : 0;
                if (po.has("shedSystems") && po.get("shedSystems").isJsonArray()) {
                    for (JsonElement el : po.getAsJsonArray("shedSystems")) {
                        String sys = el.getAsString().trim().toLowerCase(Locale.ROOT);
                        if (VALID_SHED_SYSTEMS.contains(sys)) {
                            power.shedSystems.add(sys);
                        }
                    }
                }
            }

            if (root.has("mffs") && root.get("mffs").isJsonObject()) {
                JsonObject mo = root.getAsJsonObject("mffs");
                mffs.tier = mo.has("tier") ? Math.max(1, Math.min(5, mo.get("tier").getAsInt())) : 1;
                mffs.shieldMaxHp = mo.has("shieldMaxHp") ? Math.max(100, mo.get("shieldMaxHp").getAsInt()) : 2000;
                mffs.shieldHp = mo.has("shieldHp") ? Math.max(0, Math.min(mffs.shieldMaxHp, mo.get("shieldHp").getAsInt())) : mffs.shieldMaxHp;
                mffs.enabled = !mo.has("enabled") || mo.get("enabled").getAsBoolean();
                mffs.collapsed = mo.has("collapsed") && mo.get("collapsed").getAsBoolean();
                mffs.fieldPhysicallyActive = mo.has("fieldPhysicallyActive") && mo.get("fieldPhysicallyActive").getAsBoolean();
                mffs.totalAbsorbedDamage = mo.has("totalAbsorbedDamage") ? Math.max(0L, mo.get("totalAbsorbedDamage").getAsLong()) : 0L;
                mffs.coreDomeX = mo.has("coreDomeX") ? mo.get("coreDomeX").getAsInt() : 0;
                mffs.coreDomeY = mo.has("coreDomeY") ? mo.get("coreDomeY").getAsInt() : 64;
                mffs.coreDomeZ = mo.has("coreDomeZ") ? mo.get("coreDomeZ").getAsInt() : 0;
                mffs.coreDomeRadius = mo.has("coreDomeRadius") ? Math.max(6, mo.get("coreDomeRadius").getAsInt()) : 18;
                mffs.coreDomeConfigured = mo.has("coreDomeConfigured") && mo.get("coreDomeConfigured").getAsBoolean();
                if (mo.has("gateSpans") && mo.get("gateSpans").isJsonArray()) {
                    for (JsonElement el : mo.getAsJsonArray("gateSpans")) {
                        JsonObject go = el.getAsJsonObject();
                        mffs.gateSpans.add(new GateShieldSpan(
                                go.get("gateId").getAsString(),
                                go.get("minX").getAsInt(), go.get("minY").getAsInt(), go.get("minZ").getAsInt(),
                                go.get("maxX").getAsInt(), go.get("maxY").getAsInt(), go.get("maxZ").getAsInt()
                        ));
                    }
                }
            }

            if (root.has("minefieldNodes") && root.get("minefieldNodes").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("minefieldNodes")) {
                    JsonObject no = el.getAsJsonObject();
                    MinefieldNode n = new MinefieldNode(
                            no.get("nodeId").getAsString(),
                            no.get("gateId").getAsString(),
                            no.get("x").getAsInt(),
                            no.get("y").getAsInt(),
                            no.get("z").getAsInt()
                    );
                    n.armed = !no.has("armed") || no.get("armed").getAsBoolean();
                    n.rearmTicksRemaining = no.has("rearmTicksRemaining") ? Math.max(0, no.get("rearmTicksRemaining").getAsInt()) : 0;
                    n.triggeredCount = no.has("triggeredCount") ? Math.max(0, no.get("triggeredCount").getAsInt()) : 0;
                    n.killCount = no.has("killCount") ? Math.max(0, no.get("killCount").getAsInt()) : 0;
                    n.blocksPlaced = no.has("blocksPlaced") && no.get("blocksPlaced").getAsBoolean();
                    n.createdDay = no.has("createdDay") ? no.get("createdDay").getAsInt() : 1;
                    minefieldNodes.add(n);
                }
            }

            if (root.has("cbcTurrets") && root.get("cbcTurrets").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("cbcTurrets")) {
                    JsonObject co = el.getAsJsonObject();
                    CbcTurretRecord c = new CbcTurretRecord(co.get("turretId").getAsString());
                    c.bastionId = co.has("bastionId") ? co.get("bastionId").getAsString() : "";
                    c.mountX = co.get("mountX").getAsInt();
                    c.mountY = co.get("mountY").getAsInt();
                    c.mountZ = co.get("mountZ").getAsInt();
                    c.role = co.has("role") ? co.get("role").getAsString() : "friendly_ag";
                    c.facing = co.has("facing") ? co.get("facing").getAsString() : "north";
                    c.tier = co.has("tier") ? Math.max(1, co.get("tier").getAsInt()) : 1;
                    c.assembled = co.has("assembled") && co.get("assembled").getAsBoolean();
                    c.enabled = !co.has("enabled") || co.get("enabled").getAsBoolean();
                    c.yawDeg = co.has("yawDeg") ? co.get("yawDeg").getAsFloat() : 0.0f;
                    c.pitchDeg = co.has("pitchDeg") ? co.get("pitchDeg").getAsFloat() : 0.0f;
                    c.fireCooldownTicks = co.has("fireCooldownTicks") ? Math.max(0, co.get("fireCooldownTicks").getAsInt()) : 0;
                    c.shotsFired = co.has("shotsFired") ? Math.max(0, co.get("shotsFired").getAsInt()) : 0;
                    c.kills = co.has("kills") ? Math.max(0, co.get("kills").getAsInt()) : 0;
                    c.reassembleCount = co.has("reassembleCount") ? Math.max(0, co.get("reassembleCount").getAsInt()) : 0;
                    c.createdDay = co.has("createdDay") ? co.get("createdDay").getAsInt() : 1;
                    cbcTurrets.put(c.turretId, c);
                }
            }

            if (root.has("taczTurrets") && root.get("taczTurrets").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("taczTurrets")) {
                    JsonObject to = el.getAsJsonObject();
                    TaczTurretRecord t = new TaczTurretRecord(to.get("turretId").getAsString());
                    t.entityUuid = to.has("entityUuid") ? to.get("entityUuid").getAsString() : "";
                    t.ownerZone = to.has("ownerZone") ? to.get("ownerZone").getAsString() : "hq";
                    t.gunId = to.has("gunId") ? to.get("gunId").getAsString() : "tacz:m249";
                    t.x = to.has("x") ? to.get("x").getAsDouble() : 0.0;
                    t.y = to.has("y") ? to.get("y").getAsDouble() : 64.0;
                    t.z = to.has("z") ? to.get("z").getAsDouble() : 0.0;
                    t.active = !to.has("active") || to.get("active").getAsBoolean();
                    t.needsRespawn = to.has("needsRespawn") && to.get("needsRespawn").getAsBoolean();
                    t.starvedReserveShotsRemaining = to.has("starvedReserveShotsRemaining") ? Math.max(0, to.get("starvedReserveShotsRemaining").getAsInt()) : 30;
                    t.lastStarvedState = to.has("lastStarvedState") && to.get("lastStarvedState").getAsBoolean();
                    t.shotsFired = to.has("shotsFired") ? Math.max(0, to.get("shotsFired").getAsInt()) : 0;
                    t.kills = to.has("kills") ? Math.max(0, to.get("kills").getAsInt()) : 0;
                    t.createdDay = to.has("createdDay") ? to.get("createdDay").getAsInt() : 1;
                    taczTurrets.put(t.turretId, t);
                }
            }

            if (root.has("pendingDiscardTaczUuids") && root.get("pendingDiscardTaczUuids").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("pendingDiscardTaczUuids")) {
                    String u = el.getAsString();
                    if (u != null && !u.isBlank()) pendingDiscardTaczUuids.add(u);
                }
            }

            if (root.has("pendingOrphanForceFields") && root.get("pendingOrphanForceFields").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("pendingOrphanForceFields")) {
                    String c = el.getAsString();
                    if (c != null && !c.isBlank() && pendingOrphanForceFields.size() < 20000) {
                        pendingOrphanForceFields.add(c);
                    }
                }
            }

            if (root.has("pendingDespawnCbcCoords") && root.get("pendingDespawnCbcCoords").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("pendingDespawnCbcCoords")) {
                    String c = el.getAsString();
                    if (c != null && !c.isBlank() && pendingDespawnCbcCoords.size() < 256) {
                        pendingDespawnCbcCoords.add(c);
                    }
                }
            }

            if (root.has("pendingClearMineCoords") && root.get("pendingClearMineCoords").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("pendingClearMineCoords")) {
                    String c = el.getAsString();
                    if (c != null && !c.isBlank() && pendingClearMineCoords.size() < 256) {
                        pendingClearMineCoords.add(c);
                    }
                }
            }

            if (root.has("ae2") && root.get("ae2").isJsonObject()) {
                JsonObject ao = root.getAsJsonObject("ae2");
                ae2.logisticsTier = ao.has("logisticsTier") ? ao.get("logisticsTier").getAsInt() : 0;
                ae2.online = ao.has("online") && ao.get("online").getAsBoolean();
                ae2.driveX = ao.has("driveX") ? ao.get("driveX").getAsInt() : 0;
                ae2.driveY = ao.has("driveY") ? ao.get("driveY").getAsInt() : 64;
                ae2.driveZ = ao.has("driveZ") ? ao.get("driveZ").getAsInt() : 0;
                ae2.driveLocated = ao.has("driveLocated") && ao.get("driveLocated").getAsBoolean();
                ae2.installedCells = ao.has("installedCells") ? Math.max(0, ao.get("installedCells").getAsInt()) : 0;
                ae2.provisionedTier = ao.has("provisionedTier") ? ao.get("provisionedTier").getAsInt() : -1;
                ae2.installedCellItemId = ao.has("installedCellItemId") ? ao.get("installedCellItemId").getAsString() : "ae2:item_storage_cell_1k";
                ae2.lastEnergyInjectedFe = ao.has("lastEnergyInjectedFe") ? Math.max(0L, ao.get("lastEnergyInjectedFe").getAsLong()) : 0L;
            }

            if (root.has("helipad") && root.get("helipad").isJsonObject()) {
                JsonObject ho = root.getAsJsonObject("helipad");
                helipad.padX = ho.has("padX") ? ho.get("padX").getAsInt() : 0;
                helipad.padY = ho.has("padY") ? ho.get("padY").getAsInt() : 64;
                helipad.padZ = ho.has("padZ") ? ho.get("padZ").getAsInt() : 0;
                helipad.padLocated = ho.has("padLocated") && ho.get("padLocated").getAsBoolean();
                helipad.online = ho.has("online") && ho.get("online").getAsBoolean();
                helipad.totalRefuels = ho.has("totalRefuels") ? Math.max(0, ho.get("totalRefuels").getAsInt()) : 0;
                helipad.totalRepairs = ho.has("totalRepairs") ? Math.max(0, ho.get("totalRepairs").getAsInt()) : 0;
                helipad.totalRearms = ho.has("totalRearms") ? Math.max(0, ho.get("totalRearms").getAsInt()) : 0;
                helipad.totalCreditsCharged = ho.has("totalCreditsCharged") ? Math.max(0L, ho.get("totalCreditsCharged").getAsLong()) : 0L;
                helipad.insufficientFundsSkips = ho.has("insufficientFundsSkips") ? Math.max(0, ho.get("insufficientFundsSkips").getAsInt()) : 0;
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing DefenseStore", ex);
        }
    }
}
