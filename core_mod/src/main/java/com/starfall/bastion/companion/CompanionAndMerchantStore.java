package com.starfall.bastion.companion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java typed persistent state store for Phase 5 companions, 5 base specialist merchants,
 * and player tactical class selections (with GZIP JSON round-trip & dawn rollback copyFrom).
 */
public final class CompanionAndMerchantStore {
    public enum CompanionOrder {
        FOLLOW,
        HOLD
    }

    public enum CompanionFsmState {
        FOLLOW,
        HOLD,
        ENGAGE_COVER,
        RESCUE,
        YIELD_CONVOY,
        GATE_TRANSIT
    }

    public static final class CompanionRecord {
        public String id = "";
        public String ownerUuid = "";
        public String ownerName = "";
        public String roleId = "rifleman";
        public String entityUuid = "";
        public CompanionOrder order = CompanionOrder.FOLLOW;
        public CompanionFsmState fsmState = CompanionFsmState.FOLLOW;
        public double x = 0.0;
        public double y = 64.0;
        public double z = 0.0;
        public double holdX = 0.0;
        public double holdY = 64.0;
        public double holdZ = 0.0;
        public float hp = 40.0f;
        public float maxHp = 40.0f;
        public int ammoInMag = 30;
        public int reloadTicksRemaining = 0;
        public int fireCooldownTicks = 0;
        public int auxCooldownTicks = 0;
        public boolean alive = true;
        public int createdDay = 1;
        public boolean needsRespawn = false;

        public CompanionRecord() {}

        public CompanionRecord(String id) {
            this.id = id == null ? "" : id;
        }

        public CompanionRecord copy() {
            CompanionRecord c = new CompanionRecord(this.id);
            c.ownerUuid = this.ownerUuid;
            c.ownerName = this.ownerName;
            c.roleId = this.roleId;
            c.entityUuid = this.entityUuid;
            c.order = this.order != null ? this.order : CompanionOrder.FOLLOW;
            c.fsmState = this.fsmState != null ? this.fsmState : CompanionFsmState.FOLLOW;
            c.x = this.x;
            c.y = this.y;
            c.z = this.z;
            c.holdX = this.holdX;
            c.holdY = this.holdY;
            c.holdZ = this.holdZ;
            c.hp = this.hp;
            c.maxHp = this.maxHp;
            c.ammoInMag = this.ammoInMag;
            c.reloadTicksRemaining = this.reloadTicksRemaining;
            c.fireCooldownTicks = this.fireCooldownTicks;
            c.auxCooldownTicks = this.auxCooldownTicks;
            c.alive = this.alive;
            c.createdDay = this.createdDay;
            c.needsRespawn = this.needsRespawn;
            return c;
        }
    }

    public static final class MerchantRecord {
        public String merchantId = "";
        public String slotId = "";
        public String entityUuid = "";
        public double anchorX = 0.0;
        public double anchorY = 64.0;
        public double anchorZ = 0.0;
        public float yaw = 0.0f;
        public boolean active = true;

        public MerchantRecord() {}

        public MerchantRecord(String merchantId, String slotId) {
            this.merchantId = merchantId == null ? "" : merchantId;
            this.slotId = slotId == null ? "" : slotId;
        }

        public MerchantRecord copy() {
            MerchantRecord m = new MerchantRecord(this.merchantId, this.slotId);
            m.entityUuid = this.entityUuid;
            m.anchorX = this.anchorX;
            m.anchorY = this.anchorY;
            m.anchorZ = this.anchorZ;
            m.yaw = this.yaw;
            m.active = this.active;
            return m;
        }
    }

    public static final class PlayerClassRecord {
        public String playerUuid = "";
        public String classId = "rifleman";
        public long lastSwitchGameTime = -999999L;
        public long lastRecallGameTime = -999999L;

        public PlayerClassRecord() {}

        public PlayerClassRecord(String playerUuid) {
            this.playerUuid = playerUuid == null ? "" : playerUuid;
        }

        public PlayerClassRecord copy() {
            PlayerClassRecord p = new PlayerClassRecord(this.playerUuid);
            p.classId = this.classId;
            p.lastSwitchGameTime = this.lastSwitchGameTime;
            p.lastRecallGameTime = this.lastRecallGameTime;
            return p;
        }
    }

    private static final class SerializedPayload {
        int nextCompanionSeq = 1;
        Map<String, CompanionRecord> companions = new LinkedHashMap<>();
        Map<String, MerchantRecord> merchants = new LinkedHashMap<>();
        Map<String, PlayerClassRecord> playerClasses = new LinkedHashMap<>();
        List<String> pendingDiscardUuids = new ArrayList<>();
    }

    private static final Gson GSON = new GsonBuilder().create();

    private int nextCompanionSeq = 1;
    private final Map<String, CompanionRecord> companions = new LinkedHashMap<>();
    private final Map<String, MerchantRecord> merchants = new LinkedHashMap<>();
    private final Map<String, PlayerClassRecord> playerClasses = new LinkedHashMap<>();
    private final Set<String> pendingDiscardUuids = new LinkedHashSet<>();

    public String allocateCompanionId() {
        int seq = Math.max(1, nextCompanionSeq++);
        return "grd_" + seq;
    }

    public int getNextCompanionSeq() {
        return nextCompanionSeq;
    }

    public void putCompanion(CompanionRecord rec) {
        if (rec != null && rec.id != null && !rec.id.isBlank()) {
            companions.put(rec.id, rec);
        }
    }

    public CompanionRecord getCompanion(String id) {
        return id == null ? null : companions.get(id);
    }

    public CompanionRecord removeCompanion(String id) {
        return id == null ? null : companions.remove(id);
    }

    public Collection<CompanionRecord> allCompanions() {
        return Collections.unmodifiableCollection(companions.values());
    }

    public List<CompanionRecord> listCompanionsByOwner(UUID ownerUuid) {
        if (ownerUuid == null) return List.of();
        String key = ownerUuid.toString();
        List<CompanionRecord> out = new ArrayList<>();
        for (CompanionRecord r : companions.values()) {
            if (r.alive && key.equalsIgnoreCase(r.ownerUuid)) {
                out.add(r);
            }
        }
        return out;
    }

    public int countAliveByOwner(UUID ownerUuid) {
        if (ownerUuid == null) return 0;
        String key = ownerUuid.toString();
        int n = 0;
        for (CompanionRecord r : companions.values()) {
            if (r.alive && key.equalsIgnoreCase(r.ownerUuid)) n++;
        }
        return n;
    }

    public int countAliveGlobal() {
        int n = 0;
        for (CompanionRecord r : companions.values()) {
            if (r.alive) n++;
        }
        return n;
    }

    public CompanionRecord findCompanionByEntityUuid(String entityUuid) {
        if (entityUuid == null || entityUuid.isBlank()) return null;
        for (CompanionRecord r : companions.values()) {
            if (entityUuid.equalsIgnoreCase(r.entityUuid)) return r;
        }
        return null;
    }

    public void putMerchant(MerchantRecord rec) {
        if (rec != null && rec.merchantId != null && !rec.merchantId.isBlank()) {
            merchants.put(rec.merchantId, rec);
        }
    }

    public MerchantRecord getMerchant(String merchantId) {
        return merchantId == null ? null : merchants.get(merchantId);
    }

    public Collection<MerchantRecord> allMerchants() {
        return Collections.unmodifiableCollection(merchants.values());
    }

    public MerchantRecord findMerchantByEntityUuid(String entityUuid) {
        if (entityUuid == null || entityUuid.isBlank()) return null;
        for (MerchantRecord m : merchants.values()) {
            if (entityUuid.equalsIgnoreCase(m.entityUuid)) return m;
        }
        return null;
    }

    public PlayerClassRecord getOrCreatePlayerClass(UUID uuid) {
        String key = uuid.toString();
        return playerClasses.computeIfAbsent(key, PlayerClassRecord::new);
    }

    public PlayerClassRecord getPlayerClass(UUID uuid) {
        return uuid == null ? null : playerClasses.get(uuid.toString());
    }

    public void addPendingDiscardUuid(String uuid) {
        if (uuid != null && !uuid.isBlank()) {
            pendingDiscardUuids.add(uuid);
        }
    }

    public boolean consumePendingDiscardUuid(String uuid) {
        return uuid != null && pendingDiscardUuids.remove(uuid);
    }

    public Set<String> snapshotPendingDiscardUuids() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(pendingDiscardUuids));
    }

    public void copyFrom(CompanionAndMerchantStore other) {
        this.nextCompanionSeq = other == null ? 1 : Math.max(1, other.nextCompanionSeq);
        this.companions.clear();
        this.merchants.clear();
        this.playerClasses.clear();
        this.pendingDiscardUuids.clear();
        if (other == null) return;
        for (CompanionRecord r : other.companions.values()) {
            this.companions.put(r.id, r.copy());
        }
        for (MerchantRecord m : other.merchants.values()) {
            this.merchants.put(m.merchantId, m.copy());
        }
        for (PlayerClassRecord p : other.playerClasses.values()) {
            this.playerClasses.put(p.playerUuid, p.copy());
        }
        this.pendingDiscardUuids.addAll(other.pendingDiscardUuids);
    }

    public byte[] toCompressedBytes() {
        SerializedPayload p = new SerializedPayload();
        p.nextCompanionSeq = Math.max(1, nextCompanionSeq);
        p.companions.putAll(companions);
        p.merchants.putAll(merchants);
        p.playerClasses.putAll(playerClasses);
        p.pendingDiscardUuids.addAll(pendingDiscardUuids);
        String json = GSON.toJson(p);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing CompanionAndMerchantStore", ex);
        }
        return baos.toByteArray();
    }

    public void loadCompressedBytes(byte[] raw) {
        companions.clear();
        merchants.clear();
        playerClasses.clear();
        pendingDiscardUuids.clear();
        nextCompanionSeq = 1;
        if (raw == null || raw.length == 0) return;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            SerializedPayload p = GSON.fromJson(json, SerializedPayload.class);
            if (p == null) return;
            nextCompanionSeq = Math.max(1, p.nextCompanionSeq);
            if (p.companions != null) {
                for (Map.Entry<String, CompanionRecord> e : p.companions.entrySet()) {
                    if (e.getValue() != null) {
                        CompanionRecord r = e.getValue();
                        if (r.order == null) r.order = CompanionOrder.FOLLOW;
                        if (r.fsmState == null) r.fsmState = r.order == CompanionOrder.HOLD ? CompanionFsmState.HOLD : CompanionFsmState.FOLLOW;
                        companions.put(e.getKey(), r);
                    }
                }
            }
            if (p.merchants != null) {
                for (Map.Entry<String, MerchantRecord> e : p.merchants.entrySet()) {
                    if (e.getValue() != null) {
                        merchants.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (p.playerClasses != null) {
                for (Map.Entry<String, PlayerClassRecord> e : p.playerClasses.entrySet()) {
                    if (e.getValue() != null) {
                        playerClasses.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (p.pendingDiscardUuids != null) {
                pendingDiscardUuids.addAll(p.pendingDiscardUuids);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing CompanionAndMerchantStore", ex);
        }
    }
}
