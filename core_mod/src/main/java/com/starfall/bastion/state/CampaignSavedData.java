package com.starfall.bastion.state;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.CompanionAndMerchantStore;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.core.DownedLogic;
import com.starfall.bastion.defense.DefenseStore;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.warfront.WarfrontStore;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Single typed SavedData source of truth for Starfall Bastion v2 Overworld campaign state.
 */
public final class CampaignSavedData extends SavedData {
    public static final String DATA_NAME = "starfall_bastion_campaign";

    public record RelicCrateRecord(
            UUID crateId,
            UUID ownerUuid,
            String ownerName,
            String dimensionId,
            int x,
            int y,
            int z,
            long createdGameTime,
            int dayNumber
    ) {}

    public record PendingRollback(int dayNumber, long credits, byte[] nbtBytes) {}

    private CampaignPhase phase = CampaignPhase.STAGING;
    private DifficultyId difficulty = DifficultyId.STANDARD;
    private TerrainMode terrainMode = TerrainMode.PLAINS;
    private int dayNumber = 0;
    private int rerollNonce = 0;
    private long pausedDayTime = 0L;

    private SiteAnchor hqAnchor = null;
    private CitadelAnchor citadelAnchor = null;

    private int coreHp = 1000;
    private int coreMaxHp = 1000;

    private final LedgerState ledger = new LedgerState();
    private final DawnSnapshotRingBuffer dawnSnapshots;
    private final DownedLogic downedLogic = new DownedLogic();
    private final StructureRegistry structureRegistry = new StructureRegistry();
    private final FieldConstructionStore fieldConstructionStore = new FieldConstructionStore();
    private final LogisticsStore logisticsStore = new LogisticsStore();
    private final DefenseStore defenseStore = new DefenseStore();
    private final CompanionAndMerchantStore companionStore = new CompanionAndMerchantStore();
    private final WarfrontStore warfrontStore = new WarfrontStore();
    private int pendingDawnRestoreDay = 0;
    private long logisticsRollbackEpoch = 1L;
    private final java.util.Set<Long> trackedStructureDirtyCoords = new java.util.LinkedHashSet<>();
    private final Map<Long, String> postDawnDirtyOriginals = new LinkedHashMap<>();
    private final Map<UUID, RelicCrateRecord> relicCrates = new LinkedHashMap<>();
    private final Map<UUID, PendingRollback> pendingRollbacks = new LinkedHashMap<>();
    private final java.util.Set<UUID> starterKitGranted = new java.util.LinkedHashSet<>();
    private final java.util.Set<UUID> postDawnDestroyedFleet = new java.util.LinkedHashSet<>();

    public CampaignSavedData() {
        int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
        this.dawnSnapshots = new DawnSnapshotRingBuffer(keepDays);
        this.coreMaxHp = StarfallConfig.get().core().coreMaxHp();
        this.coreHp = this.coreMaxHp;
    }

    public static CampaignSavedData get(ServerLevel overworld) {
        return overworld.getDataStorage().computeIfAbsent(
                new Factory<>(CampaignSavedData::new, CampaignSavedData::load, DataFixTypes.LEVEL),
                DATA_NAME
        );
    }

    // --- Accessors & Mutators ---

    public CampaignPhase getPhase() {
        return phase;
    }

    public void setPhase(CampaignPhase phase) {
        this.phase = phase == null ? CampaignPhase.STAGING : phase;
        setDirty();
    }

    public DifficultyId getDifficulty() {
        return difficulty;
    }

    public void setDifficulty(DifficultyId difficulty) {
        this.difficulty = difficulty == null ? DifficultyId.STANDARD : difficulty;
        setDirty();
    }

    public TerrainMode getTerrainMode() {
        return terrainMode;
    }

    public void setTerrainMode(TerrainMode terrainMode) {
        this.terrainMode = terrainMode == null ? TerrainMode.PLAINS : terrainMode;
        setDirty();
    }

    public int getDayNumber() {
        return dayNumber;
    }

    public void setDayNumber(int dayNumber) {
        this.dayNumber = Math.max(0, dayNumber);
        setDirty();
    }

    public int getRerollNonce() {
        return rerollNonce;
    }

    public int incrementRerollNonce() {
        this.rerollNonce++;
        setDirty();
        return this.rerollNonce;
    }

    public long getPausedDayTime() {
        return pausedDayTime;
    }

    public void setPausedDayTime(long pausedDayTime) {
        this.pausedDayTime = Math.max(0L, pausedDayTime);
        setDirty();
    }

    public SiteAnchor getHqAnchor() {
        return hqAnchor;
    }

    public void setHqAnchor(SiteAnchor hqAnchor) {
        this.hqAnchor = hqAnchor;
        setDirty();
    }

    public CitadelAnchor getCitadelAnchor() {
        return citadelAnchor;
    }

    public void setCitadelAnchor(CitadelAnchor citadelAnchor) {
        this.citadelAnchor = citadelAnchor;
        setDirty();
    }

    public int getCoreHp() {
        return coreHp;
    }

    public int getCoreMaxHp() {
        return coreMaxHp;
    }

    public void setCoreHp(int hp, int maxHp) {
        this.coreMaxHp = Math.max(100, maxHp);
        this.coreHp = Math.max(0, Math.min(this.coreMaxHp, hp));
        setDirty();
    }

    public LedgerState getLedger() {
        return ledger;
    }

    public DawnSnapshotRingBuffer getDawnSnapshots() {
        return dawnSnapshots;
    }

    public DownedLogic getDownedLogic() {
        return downedLogic;
    }

    public Map<UUID, RelicCrateRecord> getRelicCrates() {
        return Collections.unmodifiableMap(relicCrates);
    }

    public void putRelicCrate(RelicCrateRecord rec) {
        if (rec != null && rec.crateId() != null) {
            relicCrates.put(rec.crateId(), rec);
            setDirty();
        }
    }

    public RelicCrateRecord removeRelicCrate(UUID crateId) {
        if (crateId == null) return null;
        RelicCrateRecord removed = relicCrates.remove(crateId);
        if (removed != null) setDirty();
        return removed;
    }

    public RelicCrateRecord findRelicCrateAt(String dimensionId, int x, int y, int z) {
        String dim = dimensionId == null || dimensionId.isEmpty() ? "minecraft:overworld" : dimensionId;
        for (RelicCrateRecord r : relicCrates.values()) {
            String rd = r.dimensionId() == null || r.dimensionId().isEmpty() ? "minecraft:overworld" : r.dimensionId();
            if (rd.equals(dim) && r.x() == x && r.y() == y && r.z() == z) return r;
        }
        return null;
    }

    public void putPendingRollback(UUID uuid, PendingRollback pr) {
        if (uuid != null && pr != null) {
            byte[] copy = pr.nbtBytes() == null ? new byte[0] : Arrays.copyOf(pr.nbtBytes(), pr.nbtBytes().length);
            pendingRollbacks.put(uuid, new PendingRollback(pr.dayNumber(), Math.max(0L, pr.credits()), copy));
            setDirty();
        }
    }

    public PendingRollback consumePendingRollback(UUID uuid) {
        if (uuid == null) return null;
        PendingRollback pr = pendingRollbacks.remove(uuid);
        if (pr != null) setDirty();
        return pr;
    }

    public Map<UUID, PendingRollback> snapshotPendingRollbacks() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(pendingRollbacks));
    }

    public void clearPendingRollbackPlayers() {
        if (!pendingRollbacks.isEmpty()) {
            pendingRollbacks.clear();
            setDirty();
        }
    }

    public StructureRegistry getStructureRegistry() {
        return structureRegistry;
    }

    public FieldConstructionStore getFieldConstructionStore() {
        return fieldConstructionStore;
    }

    public LogisticsStore getLogisticsStore() {
        return logisticsStore;
    }

    public DefenseStore getDefenseStore() {
        return defenseStore;
    }

    public CompanionAndMerchantStore getCompanionStore() {
        return companionStore;
    }

    public WarfrontStore getWarfrontStore() {
        return warfrontStore;
    }

    public int getPendingDawnRestoreDay() {
        return pendingDawnRestoreDay;
    }

    public void setPendingDawnRestoreDay(int day) {
        this.pendingDawnRestoreDay = Math.max(0, day);
        setDirty();
    }

    public long getLogisticsRollbackEpoch() {
        return logisticsRollbackEpoch;
    }

    public long bumpLogisticsRollbackEpoch() {
        this.logisticsRollbackEpoch++;
        setDirty();
        return this.logisticsRollbackEpoch;
    }

    public void recordPostDawnDestroyedFleet(UUID vehicleUuid) {
        if (vehicleUuid != null && postDawnDestroyedFleet.add(vehicleUuid)) {
            setDirty();
        }
    }

    public List<UUID> consumePostDawnDestroyedFleet() {
        List<UUID> copy = new ArrayList<>(postDawnDestroyedFleet);
        if (!postDawnDestroyedFleet.isEmpty()) {
            postDawnDestroyedFleet.clear();
            setDirty();
        }
        return copy;
    }

    public void clearPostDawnDestroyedFleet() {
        if (!postDawnDestroyedFleet.isEmpty()) {
            postDawnDestroyedFleet.clear();
            setDirty();
        }
    }

    public boolean markStarterKitGranted(UUID playerId) {
        if (playerId == null) return false;
        boolean added = starterKitGranted.add(playerId);
        if (added) setDirty();
        return added;
    }

    public java.util.Set<Long> getTrackedStructureDirtyCoords() {
        return Collections.unmodifiableSet(trackedStructureDirtyCoords);
    }

    public void addTrackedStructureDirtyCoord(long packedBlockPos) {
        if (trackedStructureDirtyCoords.add(packedBlockPos)) {
            setDirty();
        }
    }

    public void setTrackedStructureDirtyCoords(java.util.Collection<Long> coords) {
        trackedStructureDirtyCoords.clear();
        if (coords != null) trackedStructureDirtyCoords.addAll(coords);
        setDirty();
    }

    public Map<Long, String> getPostDawnDirtyOriginals() {
        return Collections.unmodifiableMap(postDawnDirtyOriginals);
    }

    public void putPostDawnDirtyOriginal(long packedBlockPos, String blockSpec) {
        String spec = blockSpec == null || blockSpec.isEmpty() ? "minecraft:air" : blockSpec;
        if (postDawnDirtyOriginals.putIfAbsent(packedBlockPos, spec) == null) {
            setDirty();
        }
    }

    public void removePostDawnDirtyOriginal(long packedBlockPos) {
        if (postDawnDirtyOriginals.remove(packedBlockPos) != null) {
            setDirty();
        }
    }

    public void clearPostDawnDirtyOriginals() {
        if (!postDawnDirtyOriginals.isEmpty()) {
            postDawnDirtyOriginals.clear();
            setDirty();
        }
    }

    // --- NBT Serialization ---

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider registries) {
        tag.putString("phase", phase.id());
        tag.putString("difficulty", difficulty.id());
        tag.putString("terrainMode", terrainMode.id());
        tag.putInt("dayNumber", dayNumber);
        tag.putInt("rerollNonce", rerollNonce);
        tag.putLong("pausedDayTime", pausedDayTime);
        tag.putInt("coreHp", coreHp);
        tag.putInt("coreMaxHp", coreMaxHp);

        if (hqAnchor != null) {
            CompoundTag hq = new CompoundTag();
            hq.putInt("x", hqAnchor.x());
            hq.putInt("y", hqAnchor.y());
            hq.putInt("z", hqAnchor.z());
            tag.put("hqAnchor", hq);
        }
        if (citadelAnchor != null) {
            CompoundTag cit = new CompoundTag();
            cit.putInt("x", citadelAnchor.x());
            cit.putInt("z", citadelAnchor.z());
            tag.put("citadelAnchor", cit);
        }

        // Ledger
        CompoundTag ltag = new CompoundTag();
        ltag.putLong("teamTreasuryCredits", ledger.getTeamTreasuryCredits());
        ltag.putLong("teamTechCores", ledger.getTeamTechCores());
        ListTag wallets = new ListTag();
        for (Map.Entry<UUID, Long> e : ledger.snapshotPlayerCredits().entrySet()) {
            CompoundTag w = new CompoundTag();
            w.putUUID("uuid", e.getKey());
            w.putLong("credits", e.getValue());
            wallets.add(w);
        }
        ltag.put("wallets", wallets);
        tag.put("ledger", ltag);

        // Dawn Snapshots
        ListTag snaps = new ListTag();
        for (DawnSnapshot s : dawnSnapshots.listAll()) {
            CompoundTag st = new CompoundTag();
            st.putInt("dayNumber", s.dayNumber());
            st.putLong("worldDayTime", s.worldDayTime());
            st.putInt("coreHp", s.coreHp());
            st.putInt("coreMaxHp", s.coreMaxHp());
            st.putLong("teamTreasuryCredits", s.teamTreasuryCredits());
            st.putLong("teamTechCores", s.teamTechCores());

            ListTag sw = new ListTag();
            for (Map.Entry<UUID, Long> e : s.playerCredits().entrySet()) {
                CompoundTag w = new CompoundTag();
                w.putUUID("uuid", e.getKey());
                w.putLong("credits", e.getValue());
                sw.add(w);
            }
            st.put("wallets", sw);

            ListTag pnbts = new ListTag();
            for (Map.Entry<UUID, byte[]> e : s.copyPlayerNbtBytes().entrySet()) {
                CompoundTag pt = new CompoundTag();
                pt.putUUID("uuid", e.getKey());
                pt.putByteArray("data", e.getValue());
                pnbts.add(pt);
            }
            st.put("playerNbts", pnbts);

            ListTag structs = new ListTag();
            for (String sid : s.registeredStructureIds()) {
                structs.add(StringTag.valueOf(sid));
            }
            st.put("structures", structs);
            snaps.add(st);
        }
        tag.put("dawnSnapshots", snaps);

        // Downed players & self-revive cooldowns
        ListTag downedList = new ListTag();
        for (DownedLogic.DownedRecord rec : downedLogic.listDowned()) {
            CompoundTag dt = new CompoundTag();
            dt.putUUID("uuid", rec.playerUuid);
            dt.putInt("bleedoutTicks", rec.bleedoutTicksRemaining);
            dt.putFloat("reviveProgress", rec.reviveProgress);
            if (rec.carrierUuid != null) dt.putUUID("carrierUuid", rec.carrierUuid);
            dt.putInt("x", rec.x);
            dt.putInt("y", rec.y);
            dt.putInt("z", rec.z);
            downedList.add(dt);
        }
        tag.put("downedPlayers", downedList);

        ListTag cdList = new ListTag();
        for (Map.Entry<UUID, Long> e : downedLogic.snapshotCooldowns().entrySet()) {
            CompoundTag ct = new CompoundTag();
            ct.putUUID("uuid", e.getKey());
            ct.putLong("until", e.getValue());
            cdList.add(ct);
        }
        tag.put("selfReviveCooldowns", cdList);

        // Relic crates
        ListTag crateList = new ListTag();
        for (RelicCrateRecord r : relicCrates.values()) {
            CompoundTag ct = new CompoundTag();
            ct.putUUID("crateId", r.crateId());
            if (r.ownerUuid() != null) ct.putUUID("ownerUuid", r.ownerUuid());
            ct.putString("ownerName", r.ownerName() == null ? "" : r.ownerName());
            ct.putString("dimensionId", r.dimensionId() == null ? "minecraft:overworld" : r.dimensionId());
            ct.putInt("x", r.x());
            ct.putInt("y", r.y());
            ct.putInt("z", r.z());
            ct.putLong("createdGameTime", r.createdGameTime());
            ct.putInt("dayNumber", r.dayNumber());
            crateList.add(ct);
        }
        tag.put("relicCrates", crateList);

        ListTag pendList = new ListTag();
        for (Map.Entry<UUID, PendingRollback> e : pendingRollbacks.entrySet()) {
            CompoundTag pt = new CompoundTag();
            pt.putUUID("uuid", e.getKey());
            pt.putInt("dayNumber", e.getValue().dayNumber());
            pt.putLong("credits", e.getValue().credits());
            pt.putByteArray("data", e.getValue().nbtBytes());
            pendList.add(pt);
        }
        tag.put("pendingRollbacks", pendList);

        tag.putInt("pendingDawnRestoreDay", pendingDawnRestoreDay);
        tag.putLong("logisticsRollbackEpoch", logisticsRollbackEpoch);
        tag.putByteArray("structureRegistryGz", structureRegistry.toCompressedBytes());
        tag.putByteArray("fieldConstructionGz", fieldConstructionStore.toCompressedBytes());
        tag.putByteArray("logisticsStoreGz", logisticsStore.toCompressedBytes());
        tag.putByteArray("defenseStoreGz", defenseStore.toCompressedBytes());
        tag.putByteArray("companionStoreGz", companionStore.toCompressedBytes());
        tag.putByteArray("warfrontStoreGz", warfrontStore.toCompressedBytes());
        tag.putLongArray("trackedDirtyCoords", trackedStructureDirtyCoords.stream().mapToLong(Long::longValue).toArray());
        ListTag pdList = new ListTag();
        for (Map.Entry<Long, String> e : postDawnDirtyOriginals.entrySet()) {
            CompoundTag pt = new CompoundTag();
            pt.putLong("pos", e.getKey());
            pt.putString("spec", e.getValue());
            pdList.add(pt);
        }
        tag.put("postDawnDirtyOriginals", pdList);

        ListTag kitList = new ListTag();
        for (UUID u : starterKitGranted) {
            kitList.add(StringTag.valueOf(u.toString()));
        }
        tag.put("starterKitGranted", kitList);

        ListTag pdDeadList = new ListTag();
        for (UUID u : postDawnDestroyedFleet) {
            pdDeadList.add(StringTag.valueOf(u.toString()));
        }
        tag.put("postDawnDestroyedFleet", pdDeadList);

        return tag;
    }

    public static CampaignSavedData load(CompoundTag tag, HolderLookup.Provider registries) {
        CampaignSavedData data = new CampaignSavedData();
        data.phase = CampaignPhase.fromId(tag.getString("phase"));
        data.difficulty = DifficultyId.fromId(tag.getString("difficulty"));
        data.terrainMode = TerrainMode.fromId(tag.getString("terrainMode"));
        data.dayNumber = Math.max(0, tag.getInt("dayNumber"));
        data.rerollNonce = Math.max(0, tag.getInt("rerollNonce"));
        data.pausedDayTime = Math.max(0L, tag.getLong("pausedDayTime"));
        if (tag.contains("coreMaxHp")) {
            data.coreMaxHp = Math.max(100, tag.getInt("coreMaxHp"));
        }
        if (tag.contains("coreHp")) {
            data.coreHp = Math.max(0, Math.min(data.coreMaxHp, tag.getInt("coreHp")));
        }

        if (tag.contains("hqAnchor", Tag.TAG_COMPOUND)) {
            CompoundTag hq = tag.getCompound("hqAnchor");
            data.hqAnchor = new SiteAnchor(hq.getInt("x"), hq.getInt("y"), hq.getInt("z"));
        }
        if (tag.contains("citadelAnchor", Tag.TAG_COMPOUND)) {
            CompoundTag cit = tag.getCompound("citadelAnchor");
            data.citadelAnchor = new CitadelAnchor(cit.getInt("x"), cit.getInt("z"));
        }

        if (tag.contains("ledger", Tag.TAG_COMPOUND)) {
            CompoundTag ltag = tag.getCompound("ledger");
            Map<UUID, Long> wallets = new LinkedHashMap<>();
            ListTag wlist = ltag.getList("wallets", Tag.TAG_COMPOUND);
            for (int i = 0; i < wlist.size(); i++) {
                CompoundTag w = wlist.getCompound(i);
                if (w.hasUUID("uuid")) {
                    wallets.put(w.getUUID("uuid"), Math.max(0L, w.getLong("credits")));
                }
            }
            data.ledger.restoreExact(
                    wallets,
                    Math.max(0L, ltag.getLong("teamTreasuryCredits")),
                    Math.max(0L, ltag.getLong("teamTechCores"))
            );
        }

        ListTag snaps = tag.getList("dawnSnapshots", Tag.TAG_COMPOUND);
        for (int i = 0; i < snaps.size(); i++) {
            CompoundTag st = snaps.getCompound(i);
            Map<UUID, Long> wallets = new LinkedHashMap<>();
            ListTag sw = st.getList("wallets", Tag.TAG_COMPOUND);
            for (int j = 0; j < sw.size(); j++) {
                CompoundTag w = sw.getCompound(j);
                if (w.hasUUID("uuid")) {
                    wallets.put(w.getUUID("uuid"), Math.max(0L, w.getLong("credits")));
                }
            }
            Map<UUID, byte[]> nbts = new LinkedHashMap<>();
            ListTag pn = st.getList("playerNbts", Tag.TAG_COMPOUND);
            for (int j = 0; j < pn.size(); j++) {
                CompoundTag pt = pn.getCompound(j);
                if (pt.hasUUID("uuid")) {
                    nbts.put(pt.getUUID("uuid"), pt.getByteArray("data"));
                }
            }
            List<String> structs = new ArrayList<>();
            ListTag sl = st.getList("structures", Tag.TAG_STRING);
            for (int j = 0; j < sl.size(); j++) {
                structs.add(sl.getString(j));
            }
            data.dawnSnapshots.push(new DawnSnapshot(
                    st.getInt("dayNumber"),
                    st.getLong("worldDayTime"),
                    st.getInt("coreHp"),
                    st.getInt("coreMaxHp"),
                    st.getLong("teamTreasuryCredits"),
                    st.getLong("teamTechCores"),
                    wallets,
                    nbts,
                    structs
            ));
        }

        ListTag downedList = tag.getList("downedPlayers", Tag.TAG_COMPOUND);
        for (int i = 0; i < downedList.size(); i++) {
            CompoundTag dt = downedList.getCompound(i);
            if (!dt.hasUUID("uuid")) continue;
            UUID u = dt.getUUID("uuid");
            UUID carrier = dt.hasUUID("carrierUuid") ? dt.getUUID("carrierUuid") : null;
            data.downedLogic.restoreRecord(
                    u,
                    dt.getInt("bleedoutTicks"),
                    dt.getFloat("reviveProgress"),
                    carrier,
                    dt.getInt("x"),
                    dt.getInt("y"),
                    dt.getInt("z")
            );
        }

        ListTag cdList = tag.getList("selfReviveCooldowns", Tag.TAG_COMPOUND);
        for (int i = 0; i < cdList.size(); i++) {
            CompoundTag ct = cdList.getCompound(i);
            if (ct.hasUUID("uuid")) {
                data.downedLogic.setSelfReviveCooldownUntil(ct.getUUID("uuid"), ct.getLong("until"));
            }
        }

        ListTag crateList = tag.getList("relicCrates", Tag.TAG_COMPOUND);
        for (int i = 0; i < crateList.size(); i++) {
            CompoundTag ct = crateList.getCompound(i);
            if (!ct.hasUUID("crateId")) continue;
            UUID cid = ct.getUUID("crateId");
            UUID owner = ct.hasUUID("ownerUuid") ? ct.getUUID("ownerUuid") : null;
            String dimId = ct.contains("dimensionId") ? ct.getString("dimensionId") : "minecraft:overworld";
            data.relicCrates.put(cid, new RelicCrateRecord(
                    cid,
                    owner,
                    ct.getString("ownerName"),
                    dimId,
                    ct.getInt("x"),
                    ct.getInt("y"),
                    ct.getInt("z"),
                    ct.getLong("createdGameTime"),
                    ct.getInt("dayNumber")
            ));
        }

        ListTag pendList = tag.getList("pendingRollbacks", Tag.TAG_COMPOUND);
        for (int i = 0; i < pendList.size(); i++) {
            CompoundTag pt = pendList.getCompound(i);
            if (!pt.hasUUID("uuid")) continue;
            data.pendingRollbacks.put(pt.getUUID("uuid"), new PendingRollback(
                    pt.getInt("dayNumber"),
                    Math.max(0L, pt.getLong("credits")),
                    pt.getByteArray("data")
            ));
        }

        data.pendingDawnRestoreDay = Math.max(0, tag.getInt("pendingDawnRestoreDay"));
        data.logisticsRollbackEpoch = tag.contains("logisticsRollbackEpoch") ? Math.max(1L, tag.getLong("logisticsRollbackEpoch")) : 1L;
        if (tag.contains("structureRegistryGz", Tag.TAG_BYTE_ARRAY)) {
            data.structureRegistry.loadCompressedBytes(tag.getByteArray("structureRegistryGz"));
        }
        if (tag.contains("fieldConstructionGz", Tag.TAG_BYTE_ARRAY)) {
            data.fieldConstructionStore.loadCompressedBytes(tag.getByteArray("fieldConstructionGz"));
        }
        if (tag.contains("logisticsStoreGz", Tag.TAG_BYTE_ARRAY)) {
            data.logisticsStore.loadCompressedBytes(tag.getByteArray("logisticsStoreGz"));
        }
        if (tag.contains("defenseStoreGz", Tag.TAG_BYTE_ARRAY)) {
            data.defenseStore.loadCompressedBytes(tag.getByteArray("defenseStoreGz"));
        }
        if (tag.contains("companionStoreGz", Tag.TAG_BYTE_ARRAY)) {
            data.companionStore.loadCompressedBytes(tag.getByteArray("companionStoreGz"));
        }
        if (tag.contains("warfrontStoreGz", Tag.TAG_BYTE_ARRAY)) {
            data.warfrontStore.loadCompressedBytes(tag.getByteArray("warfrontStoreGz"));
        }
        data.trackedStructureDirtyCoords.clear();
        if (tag.contains("trackedDirtyCoords", Tag.TAG_LONG_ARRAY)) {
            for (long v : tag.getLongArray("trackedDirtyCoords")) {
                data.trackedStructureDirtyCoords.add(v);
            }
        }
        data.postDawnDirtyOriginals.clear();
        ListTag pdList = tag.getList("postDawnDirtyOriginals", Tag.TAG_COMPOUND);
        for (int i = 0; i < pdList.size(); i++) {
            CompoundTag pt = pdList.getCompound(i);
            data.postDawnDirtyOriginals.put(pt.getLong("pos"), pt.getString("spec"));
        }

        data.starterKitGranted.clear();
        ListTag kitList = tag.getList("starterKitGranted", Tag.TAG_STRING);
        for (int i = 0; i < kitList.size(); i++) {
            try {
                data.starterKitGranted.add(UUID.fromString(kitList.getString(i)));
            } catch (IllegalArgumentException ignored) {
            }
        }

        data.postDawnDestroyedFleet.clear();
        ListTag pdDeadList = tag.getList("postDawnDestroyedFleet", Tag.TAG_STRING);
        for (int i = 0; i < pdDeadList.size(); i++) {
            try {
                data.postDawnDestroyedFleet.add(UUID.fromString(pdDeadList.getString(i)));
            } catch (IllegalArgumentException ignored) {
            }
        }

        return data;
    }
}
