package com.starfall.bastion.warfront;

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
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java typed persistent state store for Phase 6 warfront squads, outpost tug-of-war,
 * structure integrity, weather/Blood Moon, and daytime HVT contracts.
 */
public final class WarfrontStore {
    public enum Faction {
        FRIENDLY,
        ENEMY
    }

    public enum FriendlyGlobalOrder {
        DEFEND_HQ,
        HOLD_OUTPOSTS,
        ASSAULT,
        RALLY
    }

    public static final class SquadUnitRecord {
        public String id = "";
        public Faction faction = Faction.ENEMY;
        public String squadId = "";
        public String roleId = "rifleman";
        public String entityType = "easy_npc:humanoid";
        public String entityUuid = "";
        public boolean virtualized = true;
        public double x = 0.0;
        public double y = 64.0;
        public double z = 0.0;
        public float hp = 32.0f;
        public float maxHp = 32.0f;
        public int ammoInMag = 30;
        public int reloadTicks = 0;
        public int fireCooldown = 0;
        public int auxCooldown = 0;
        public String targetOutpostId = "";
        public String laneKey = "";
        public boolean isVehicle = false;
        public boolean isAirborne = false;
        public boolean isNaval = false;
        public boolean isContractTarget = false;
        public boolean isBloodMoonUnit = false;
        public boolean isSpearhead = false;
        public boolean isHvtCommander = false;
        public boolean isGarrison = false;
        public float headingYaw = 0.0f;
        public int slotIndex = 0;
        public String ridingVehicleId = "";
        public boolean isShuttleApc = false;
        public boolean shuttleReturning = false;
        public String originStopId = "";
        public String patrolPeerOutpostId = "";
        public boolean patrolReverse = false;
        public int shuttleAgeTicks = 0;
        public boolean alive = true;
        public int createdDay = 1;
        public int mortarWarningTicks = 0;
        public double mortarTargetX = 0.0;
        public double mortarTargetY = 64.0;
        public double mortarTargetZ = 0.0;
        public boolean mortarWarningActive = false;

        public SquadUnitRecord() {}

        public SquadUnitRecord(String id) {
            this.id = id == null ? "" : id;
        }

        public SquadUnitRecord copy() {
            SquadUnitRecord c = new SquadUnitRecord(this.id);
            c.faction = this.faction != null ? this.faction : Faction.ENEMY;
            c.squadId = this.squadId;
            c.roleId = this.roleId;
            c.entityType = this.entityType;
            c.entityUuid = this.entityUuid;
            c.virtualized = this.virtualized;
            c.x = this.x;
            c.y = this.y;
            c.z = this.z;
            c.hp = this.hp;
            c.maxHp = this.maxHp;
            c.ammoInMag = this.ammoInMag;
            c.reloadTicks = this.reloadTicks;
            c.fireCooldown = this.fireCooldown;
            c.auxCooldown = this.auxCooldown;
            c.targetOutpostId = this.targetOutpostId;
            c.laneKey = this.laneKey;
            c.isVehicle = this.isVehicle;
            c.isAirborne = this.isAirborne;
            c.isNaval = this.isNaval;
            c.isContractTarget = this.isContractTarget;
            c.isBloodMoonUnit = this.isBloodMoonUnit;
            c.isSpearhead = this.isSpearhead;
            c.isHvtCommander = this.isHvtCommander;
            c.isGarrison = this.isGarrison;
            c.headingYaw = this.headingYaw;
            c.slotIndex = this.slotIndex;
            c.ridingVehicleId = this.ridingVehicleId != null ? this.ridingVehicleId : "";
            c.isShuttleApc = this.isShuttleApc;
            c.shuttleReturning = this.shuttleReturning;
            c.originStopId = this.originStopId != null ? this.originStopId : "";
            c.patrolPeerOutpostId = this.patrolPeerOutpostId != null ? this.patrolPeerOutpostId : "";
            c.patrolReverse = this.patrolReverse;
            c.shuttleAgeTicks = this.shuttleAgeTicks;
            c.alive = this.alive;
            c.createdDay = this.createdDay;
            c.mortarWarningTicks = this.mortarWarningTicks;
            c.mortarTargetX = this.mortarTargetX;
            c.mortarTargetY = this.mortarTargetY;
            c.mortarTargetZ = this.mortarTargetZ;
            c.mortarWarningActive = this.mortarWarningActive;
            return c;
        }
    }

    public static final class OutpostWarState {
        public String outpostId = "";
        public Faction owner = Faction.ENEMY;
        public Faction originalOwner = Faction.ENEMY;
        public int tier = 1;
        public double contestProgress = 0.0; // +100 friendly captured, -100 enemy captured
        public long graceUntilGameTime = 0L;
        public long garrisonCooldownUntilGameTime = 0L;
        public double laneHeat = 0.0; // 0..100
        public boolean disabled = false;
        public double integrityRatio = 1.0;
        public int damagedBlockCount = 0;
        public int maxShellBlocks = 40;

        public OutpostWarState() {}

        public OutpostWarState(String outpostId, Faction owner, int tier, int maxShellBlocks) {
            this.outpostId = outpostId == null ? "" : outpostId;
            this.owner = owner != null ? owner : Faction.ENEMY;
            this.originalOwner = this.owner;
            this.tier = Math.max(1, Math.min(5, tier));
            this.maxShellBlocks = Math.max(8, maxShellBlocks);
        }

        public OutpostWarState copy() {
            OutpostWarState c = new OutpostWarState(outpostId, owner, tier, maxShellBlocks);
            c.originalOwner = originalOwner != null ? originalOwner : Faction.ENEMY;
            c.contestProgress = contestProgress;
            c.graceUntilGameTime = graceUntilGameTime;
            c.garrisonCooldownUntilGameTime = garrisonCooldownUntilGameTime;
            c.laneHeat = laneHeat;
            c.disabled = disabled;
            c.integrityRatio = integrityRatio;
            c.damagedBlockCount = damagedBlockCount;
            return c;
        }
    }

    public static final class StructureIntegrityRecord {
        public String structureId = "";
        public int damagedBlockCount = 0;
        public int maxShellBlocks = 36;
        public double integrityRatio = 1.0;
        public boolean disabled = false;

        public StructureIntegrityRecord() {}

        public StructureIntegrityRecord(String structureId, int maxShellBlocks) {
            this.structureId = structureId == null ? "" : structureId;
            this.maxShellBlocks = Math.max(8, maxShellBlocks);
        }

        public StructureIntegrityRecord copy() {
            StructureIntegrityRecord c = new StructureIntegrityRecord(structureId, maxShellBlocks);
            c.damagedBlockCount = damagedBlockCount;
            c.integrityRatio = integrityRatio;
            c.disabled = disabled;
            return c;
        }
    }

    public static final class WeatherState {
        public String activeWeather = "calm";
        public int weatherRemainingTicks = 0;
        public int lastWeatherDay = 0;
        public boolean bloodMoonActive = false;
        public int bloodMoonDay = 0;
        public int bloodMoonCrossLineSpawnedCount = 0;
        public long bloodMoonLastWaveGameTime = -999999L;

        public WeatherState copy() {
            WeatherState c = new WeatherState();
            c.activeWeather = activeWeather != null ? activeWeather : "calm";
            c.weatherRemainingTicks = weatherRemainingTicks;
            c.lastWeatherDay = lastWeatherDay;
            c.bloodMoonActive = bloodMoonActive;
            c.bloodMoonDay = bloodMoonDay;
            c.bloodMoonCrossLineSpawnedCount = bloodMoonCrossLineSpawnedCount;
            c.bloodMoonLastWaveGameTime = bloodMoonLastWaveGameTime;
            return c;
        }
    }

    public static final class ContractState {
        public boolean active = false;
        public int tier = 1;
        public String contractType = "";
        public int targetX = 0;
        public int targetY = 64;
        public int targetZ = 0;
        public int remainingTicks = 0;
        public int progress = 0;
        public int goal = 1;
        public boolean jammerPlaced = false;
        public boolean jammerPendingPlace = false;
        public String jammerOrig0 = "";
        public String jammerOrig1 = "";
        public int jammerX = 0;
        public int jammerY = 64;
        public int jammerZ = 0;
        public int completedCount = 0;
        public Map<Integer, Long> tierCooldownUntilGameTime = new LinkedHashMap<>();
        public List<PendingBlockRestore> pendingJammerRestores = new ArrayList<>();

        public static final class PendingBlockRestore {
            public int x = 0;
            public int y = 64;
            public int z = 0;
            public String orig0 = "";
            public String orig1 = "";

            public PendingBlockRestore() {}

            public PendingBlockRestore(int x, int y, int z, String orig0, String orig1) {
                this.x = x;
                this.y = y;
                this.z = z;
                this.orig0 = orig0 == null ? "" : orig0;
                this.orig1 = orig1 == null ? "" : orig1;
            }

            public PendingBlockRestore copy() {
                return new PendingBlockRestore(x, y, z, orig0, orig1);
            }
        }

        public ContractState copy() {
            ContractState c = new ContractState();
            c.active = active;
            c.tier = tier;
            c.contractType = contractType != null ? contractType : "";
            c.targetX = targetX;
            c.targetY = targetY;
            c.targetZ = targetZ;
            c.remainingTicks = remainingTicks;
            c.progress = progress;
            c.goal = goal;
            c.jammerPlaced = jammerPlaced;
            c.jammerPendingPlace = jammerPendingPlace;
            c.jammerOrig0 = jammerOrig0 != null ? jammerOrig0 : "";
            c.jammerOrig1 = jammerOrig1 != null ? jammerOrig1 : "";
            c.jammerX = jammerX;
            c.jammerY = jammerY;
            c.jammerZ = jammerZ;
            c.completedCount = completedCount;
            if (tierCooldownUntilGameTime != null) {
                c.tierCooldownUntilGameTime.putAll(tierCooldownUntilGameTime);
            }
            if (pendingJammerRestores != null) {
                for (PendingBlockRestore r : pendingJammerRestores) {
                    if (r != null) c.pendingJammerRestores.add(r.copy());
                }
            }
            return c;
        }
    }

    private static final class SerializedPayload {
        int nextUnitSeq = 1;
        int nextSquadSeq = 1;
        FriendlyGlobalOrder friendlyOrder = FriendlyGlobalOrder.HOLD_OUTPOSTS;
        boolean explicitOrderSet = false;
        String assaultTargetOutpostId = "";
        int friendlyWaveCycleIndex = 0;
        int friendlyWaveCooldownTicks = 0;
        double spearheadChargeRatio = 0.0;
        int nightSurgeCooldownTicks = 0;
        int daytimeSkirmishCooldownTicks = 0;
        Map<String, SquadUnitRecord> units = new LinkedHashMap<>();
        Map<String, OutpostWarState> outposts = new LinkedHashMap<>();
        Map<String, StructureIntegrityRecord> hqIntegrities = new LinkedHashMap<>();
        WeatherState weather = new WeatherState();
        ContractState contract = new ContractState();
        List<String> pendingDiscardUuids = new ArrayList<>();
    }

    private static final Gson GSON = new GsonBuilder().create();

    private int nextUnitSeq = 1;
    private int nextSquadSeq = 1;
    private FriendlyGlobalOrder friendlyOrder = FriendlyGlobalOrder.HOLD_OUTPOSTS;
    private boolean explicitOrderSet = false;
    private String assaultTargetOutpostId = "";
    private int friendlyWaveCycleIndex = 0;
    private int friendlyWaveCooldownTicks = 0;
    private double spearheadChargeRatio = 0.0;
    private int nightSurgeCooldownTicks = 0;
    private int daytimeSkirmishCooldownTicks = 0;
    private final Map<String, SquadUnitRecord> units = new LinkedHashMap<>();
    private final Map<String, OutpostWarState> outposts = new LinkedHashMap<>();
    private final Map<String, StructureIntegrityRecord> hqIntegrities = new LinkedHashMap<>();
    private WeatherState weather = new WeatherState();
    private ContractState contract = new ContractState();
    private final Set<String> pendingDiscardUuids = new LinkedHashSet<>();

    public String allocateUnitId(String prefix) {
        int seq = Math.max(1, nextUnitSeq++);
        return (prefix == null || prefix.isBlank() ? "wf" : prefix) + "_" + seq;
    }

    public String allocateSquadId(String prefix) {
        int seq = Math.max(1, nextSquadSeq++);
        return (prefix == null || prefix.isBlank() ? "sq" : prefix) + "_" + seq;
    }

    public FriendlyGlobalOrder getFriendlyOrder() { return friendlyOrder; }
    public void setFriendlyOrder(FriendlyGlobalOrder order) { this.friendlyOrder = order == null ? FriendlyGlobalOrder.HOLD_OUTPOSTS : order; }
    public boolean isExplicitOrderSet() { return explicitOrderSet; }
    public void setExplicitOrderSet(boolean explicit) { this.explicitOrderSet = explicit; }
    public String getAssaultTargetOutpostId() { return assaultTargetOutpostId; }
    public void setAssaultTargetOutpostId(String id) { this.assaultTargetOutpostId = id == null ? "" : id; }
    public int getFriendlyWaveCycleIndex() { return friendlyWaveCycleIndex; }
    public void setFriendlyWaveCycleIndex(int idx) { this.friendlyWaveCycleIndex = Math.floorMod(idx, 3); }
    public int getFriendlyWaveCooldownTicks() { return friendlyWaveCooldownTicks; }
    public void setFriendlyWaveCooldownTicks(int ticks) { this.friendlyWaveCooldownTicks = Math.max(0, ticks); }
    public double getSpearheadChargeRatio() { return spearheadChargeRatio; }
    public void setSpearheadChargeRatio(double ratio) { this.spearheadChargeRatio = Math.max(0.0, Math.min(1.0, ratio)); }
    public int getNightSurgeCooldownTicks() { return nightSurgeCooldownTicks; }
    public void setNightSurgeCooldownTicks(int ticks) { this.nightSurgeCooldownTicks = Math.max(0, ticks); }
    public int getDaytimeSkirmishCooldownTicks() { return daytimeSkirmishCooldownTicks; }
    public void setDaytimeSkirmishCooldownTicks(int ticks) { this.daytimeSkirmishCooldownTicks = Math.max(0, ticks); }

    public WeatherState getWeather() { return weather; }
    public ContractState getContract() { return contract; }

    public void putUnit(SquadUnitRecord u) {
        if (u != null && u.id != null && !u.id.isBlank()) {
            units.put(u.id, u);
        }
    }

    public SquadUnitRecord getUnit(String id) { return id == null ? null : units.get(id); }
    public SquadUnitRecord removeUnit(String id) { return id == null ? null : units.remove(id); }
    public Collection<SquadUnitRecord> allUnits() { return Collections.unmodifiableCollection(units.values()); }
    public List<SquadUnitRecord> allUnitsSnapshot() { return new ArrayList<>(units.values()); }

    public int countAliveUnits(Faction faction, boolean vehicleOnly) {
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (!u.alive || u.faction != faction) continue;
            if (vehicleOnly && !u.isVehicle) continue;
            if (!vehicleOnly && u.isVehicle) continue;
            n++;
        }
        return n;
    }

    public int countAliveSpearheadVehicles(Faction faction) {
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (u.alive && u.faction == faction && u.isVehicle && !u.isShuttleApc) n++;
        }
        return n;
    }

    public int countAliveShuttleVehicles(Faction faction) {
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (u.alive && u.faction == faction && u.isVehicle && u.isShuttleApc) n++;
        }
        return n;
    }

    public int countAliveFriendlySquadInfantry() {
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (u.alive && u.faction == Faction.FRIENDLY && !u.isVehicle) n++;
        }
        return n;
    }

    public int countAliveEnemyRegularUnits() {
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (u.alive && u.faction == Faction.ENEMY && !u.isVehicle && !u.isContractTarget) n++;
        }
        return n;
    }

    public int countAliveGarrisonForOutpost(String outpostId) {
        if (outpostId == null || outpostId.isBlank()) return 0;
        int n = 0;
        for (SquadUnitRecord u : units.values()) {
            if (u.alive && u.faction == Faction.ENEMY && u.isGarrison && outpostId.equals(u.laneKey)) n++;
        }
        return n;
    }

    public void putOutpost(OutpostWarState st) {
        if (st != null && st.outpostId != null && !st.outpostId.isBlank()) {
            outposts.put(st.outpostId, st);
        }
    }

    public OutpostWarState getOutpost(String id) { return id == null ? null : outposts.get(id); }
    public OutpostWarState removeOutpost(String id) { return id == null ? null : outposts.remove(id); }
    public Collection<OutpostWarState> allOutposts() { return Collections.unmodifiableCollection(outposts.values()); }

    public boolean isOutpostDisabled(String id) {
        OutpostWarState st = getOutpost(id);
        return st != null && st.disabled;
    }

    public StructureIntegrityRecord getOrCreateHqIntegrity(String structureId, int defaultMaxBlocks) {
        return hqIntegrities.computeIfAbsent(structureId, k -> new StructureIntegrityRecord(k, defaultMaxBlocks));
    }

    public StructureIntegrityRecord getHqIntegrity(String structureId) {
        return structureId == null ? null : hqIntegrities.get(structureId);
    }

    public Collection<StructureIntegrityRecord> allHqIntegrities() {
        return Collections.unmodifiableCollection(hqIntegrities.values());
    }

    public boolean isStructureDisabled(String structureId) {
        if (structureId == null) return false;
        OutpostWarState op = outposts.get(structureId);
        if (op != null) return op.disabled;
        StructureIntegrityRecord hq = hqIntegrities.get(structureId);
        return hq != null && hq.disabled;
    }

    public void addPendingDiscardUuid(String uuid) {
        if (uuid != null && !uuid.isBlank()) pendingDiscardUuids.add(uuid);
    }

    public boolean consumePendingDiscardUuid(String uuid) {
        return uuid != null && pendingDiscardUuids.remove(uuid);
    }

    public Set<String> snapshotPendingDiscardUuids() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(pendingDiscardUuids));
    }

    public void copyFrom(WarfrontStore other) {
        units.clear();
        outposts.clear();
        hqIntegrities.clear();
        pendingDiscardUuids.clear();
        if (other == null) {
            nextUnitSeq = 1;
            nextSquadSeq = 1;
            friendlyOrder = FriendlyGlobalOrder.HOLD_OUTPOSTS;
            explicitOrderSet = false;
            assaultTargetOutpostId = "";
            friendlyWaveCycleIndex = 0;
            friendlyWaveCooldownTicks = 0;
            spearheadChargeRatio = 0.0;
            nightSurgeCooldownTicks = 0;
            daytimeSkirmishCooldownTicks = 0;
            weather = new WeatherState();
            contract = new ContractState();
            return;
        }
        this.nextUnitSeq = Math.max(1, other.nextUnitSeq);
        this.nextSquadSeq = Math.max(1, other.nextSquadSeq);
        this.friendlyOrder = other.friendlyOrder != null ? other.friendlyOrder : FriendlyGlobalOrder.HOLD_OUTPOSTS;
        this.explicitOrderSet = other.explicitOrderSet;
        this.assaultTargetOutpostId = other.assaultTargetOutpostId != null ? other.assaultTargetOutpostId : "";
        this.friendlyWaveCycleIndex = Math.floorMod(other.friendlyWaveCycleIndex, 3);
        this.friendlyWaveCooldownTicks = Math.max(0, other.friendlyWaveCooldownTicks);
        this.spearheadChargeRatio = Math.max(0.0, Math.min(1.0, other.spearheadChargeRatio));
        this.nightSurgeCooldownTicks = Math.max(0, other.nightSurgeCooldownTicks);
        this.daytimeSkirmishCooldownTicks = Math.max(0, other.daytimeSkirmishCooldownTicks);
        for (SquadUnitRecord u : other.units.values()) units.put(u.id, u.copy());
        for (OutpostWarState o : other.outposts.values()) outposts.put(o.outpostId, o.copy());
        for (StructureIntegrityRecord h : other.hqIntegrities.values()) hqIntegrities.put(h.structureId, h.copy());
        this.weather = other.weather != null ? other.weather.copy() : new WeatherState();
        this.contract = other.contract != null ? other.contract.copy() : new ContractState();
        this.pendingDiscardUuids.addAll(other.pendingDiscardUuids);
    }

    public byte[] toCompressedBytes() {
        SerializedPayload p = new SerializedPayload();
        p.nextUnitSeq = Math.max(1, nextUnitSeq);
        p.nextSquadSeq = Math.max(1, nextSquadSeq);
        p.friendlyOrder = friendlyOrder;
        p.explicitOrderSet = explicitOrderSet;
        p.assaultTargetOutpostId = assaultTargetOutpostId;
        p.friendlyWaveCycleIndex = friendlyWaveCycleIndex;
        p.friendlyWaveCooldownTicks = friendlyWaveCooldownTicks;
        p.spearheadChargeRatio = spearheadChargeRatio;
        p.nightSurgeCooldownTicks = nightSurgeCooldownTicks;
        p.daytimeSkirmishCooldownTicks = daytimeSkirmishCooldownTicks;
        p.units.putAll(units);
        p.outposts.putAll(outposts);
        p.hqIntegrities.putAll(hqIntegrities);
        p.weather = weather;
        p.contract = contract;
        p.pendingDiscardUuids.addAll(pendingDiscardUuids);
        String json = GSON.toJson(p);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing WarfrontStore", ex);
        }
        return baos.toByteArray();
    }

    public void loadCompressedBytes(byte[] raw) {
        units.clear();
        outposts.clear();
        hqIntegrities.clear();
        pendingDiscardUuids.clear();
        nextUnitSeq = 1;
        nextSquadSeq = 1;
        friendlyOrder = FriendlyGlobalOrder.HOLD_OUTPOSTS;
        explicitOrderSet = false;
        assaultTargetOutpostId = "";
        friendlyWaveCycleIndex = 0;
        friendlyWaveCooldownTicks = 0;
        spearheadChargeRatio = 0.0;
        nightSurgeCooldownTicks = 0;
        daytimeSkirmishCooldownTicks = 0;
        weather = new WeatherState();
        contract = new ContractState();
        if (raw == null || raw.length == 0) return;
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(raw))) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            SerializedPayload p = GSON.fromJson(json, SerializedPayload.class);
            if (p == null) return;
            nextUnitSeq = Math.max(1, p.nextUnitSeq);
            nextSquadSeq = Math.max(1, p.nextSquadSeq);
            explicitOrderSet = p.explicitOrderSet;
            friendlyOrder = p.friendlyOrder != null ? p.friendlyOrder : FriendlyGlobalOrder.HOLD_OUTPOSTS;
            if (!explicitOrderSet && friendlyOrder == FriendlyGlobalOrder.DEFEND_HQ) {
                // Upgrade legacy RC1 saves to active frontline posture automatically
                friendlyOrder = FriendlyGlobalOrder.HOLD_OUTPOSTS;
            }
            assaultTargetOutpostId = p.assaultTargetOutpostId != null ? p.assaultTargetOutpostId : "";
            friendlyWaveCycleIndex = Math.floorMod(p.friendlyWaveCycleIndex, 3);
            friendlyWaveCooldownTicks = Math.max(0, p.friendlyWaveCooldownTicks);
            spearheadChargeRatio = Math.max(0.0, Math.min(1.0, p.spearheadChargeRatio));
            nightSurgeCooldownTicks = Math.max(0, p.nightSurgeCooldownTicks);
            daytimeSkirmishCooldownTicks = Math.max(0, p.daytimeSkirmishCooldownTicks);
            if (p.units != null) {
                for (Map.Entry<String, SquadUnitRecord> e : p.units.entrySet()) {
                    if (e.getValue() != null) {
                        if (e.getValue().faction == null) e.getValue().faction = Faction.ENEMY;
                        units.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (p.outposts != null) {
                for (Map.Entry<String, OutpostWarState> e : p.outposts.entrySet()) {
                    if (e.getValue() != null) {
                        if (e.getValue().owner == null) e.getValue().owner = Faction.ENEMY;
                        if (e.getValue().originalOwner == null) e.getValue().originalOwner = e.getValue().owner;
                        outposts.put(e.getKey(), e.getValue());
                    }
                }
            }
            if (p.hqIntegrities != null) {
                for (Map.Entry<String, StructureIntegrityRecord> e : p.hqIntegrities.entrySet()) {
                    if (e.getValue() != null) hqIntegrities.put(e.getKey(), e.getValue());
                }
            }
            if (p.weather != null) {
                weather = p.weather;
                if (weather.activeWeather == null) weather.activeWeather = "calm";
            }
            if (p.contract != null) {
                contract = p.contract;
                if (contract.contractType == null) contract.contractType = "";
                if (contract.tierCooldownUntilGameTime == null) contract.tierCooldownUntilGameTime = new LinkedHashMap<>();
                if (contract.pendingJammerRestores == null) contract.pendingJammerRestores = new ArrayList<>();
            }
            if (p.pendingDiscardUuids != null) {
                pendingDiscardUuids.addAll(p.pendingDiscardUuids);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing WarfrontStore", ex);
        }
    }
}
