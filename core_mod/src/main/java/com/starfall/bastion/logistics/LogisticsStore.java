package com.starfall.bastion.logistics;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java persistent store for Phase 3 outpost ore production, HQ refinery queue,
 * AI supply convoys (physical + off-chunk virtual), two-arm carry state, team player fleet,
 * and world logistics ground crates. Serialized via GZIP JSON inside CampaignSavedData.
 */
public final class LogisticsStore {
    public enum ConvoyFsmState {
        IDLE_HQ,
        LOADING_HQ,
        TRANSIT_HQ_OUT,
        TRANSIT_ROAD,
        QUEUED_BAY,
        DWELL_TRANSFER,
        TRANSIT_HQ_IN,
        REVERSING,
        THREE_POINT_TURN,
        WAITING_GATE,
        YIELDING,
        HALTED_SOS
    }

    public enum TransferPhase {
        NONE,
        DISMOUNTING,
        WALK_TO_PICKUP,
        PICKUP_PAUSE,
        WALK_TO_DROP,
        DROP_PAUSE,
        REMOUNTING
    }

    public record CargoItem(
            String crateId,
            int tier,
            int alloyYield,
            String sourceOutpostId
    ) {}

    public record RefineryJob(
            String jobId,
            int oreTier,
            int alloyYield,
            int remainingTicks,
            int totalTicks
    ) {
        public RefineryJob tickDown(int dtTicks) {
            return new RefineryJob(jobId, oreTier, alloyYield, Math.max(0, remainingTicks - dtTicks), totalTicks);
        }
    }

    public static final class HqLogisticsState {
        public int refinedAlloyPool = 0;
        public int upkeepCrateStock = 3;
        public boolean initializedDefaults = false;
        public int unlockedConvoys = 2;
        public int dockX = 0;
        public int dockY = 64;
        public int dockZ = 0;
        public int dockPadX = 0;
        public int dockPadY = 64;
        public int dockPadZ = 0;
        public double dockBayX = 0.0;
        public double dockBayY = 64.0;
        public double dockBayZ = 0.0;
        public double dockYaw = 0.0;
        public boolean padPlatformBuilt = false;
        public boolean turnaroundBuilt = false;
        public final List<RefineryJob> refineryQueue = new ArrayList<>();
    }

    public static final class OutpostLogisticsState {
        public final String outpostId;
        public int tier = 1;
        public boolean friendly = true;
        public double upkeepSecondsRemaining = 1200.0;
        public double productionProgressSeconds = 0.0;
        public final List<Integer> padOreCrateTiers = new ArrayList<>();
        public int padUpkeepCrates = 0;
        public int padX = 0;
        public int padY = 64;
        public int padZ = 0;
        public double bayX = 0.0;
        public double bayY = 64.0;
        public double bayZ = 0.0;
        public double bayYaw = 0.0;
        public double approachX = 0.0;
        public double approachZ = 0.0;
        public double roadJoinX = 0.0;
        public double roadJoinZ = 0.0;
        public boolean padPlatformBuilt = false;
        public boolean ringRoadBuilt = false;
        public transient boolean disabledByDamage = false;

        public OutpostLogisticsState(String outpostId) {
            this.outpostId = outpostId;
        }

        public boolean isStarved() {
            return upkeepSecondsRemaining <= 0.0;
        }
    }

    public static final class ConvoyMissionRecord {
        public final String convoyId;
        public String targetOutpostId = "";
        public ConvoyFsmState state = ConvoyFsmState.IDLE_HQ;
        public ConvoyFsmState resumeState = ConvoyFsmState.TRANSIT_ROAD;
        public boolean returnLeg = false;
        public boolean virtualMode = true;
        public boolean manualPaused = false;

        public double x = 0.0;
        public double y = 64.0;
        public double z = 0.0;
        public double headingYaw = 0.0;
        public double currentSpeed = 0.0;
        public transient boolean reversing = false;
        public double steerAngleDeg = 0.0;

        public final List<CargoItem> cargo = new ArrayList<>();
        public final List<double[]> waypoints = new ArrayList<>();
        public int wpIdx = 0;
        public double splineS = 0.0;
        public int gearShiftTicks = 0;
        public transient long lastPhysicalStepTick = -1L;
        public transient int consecutiveTurnbacks = 0;
        public transient double turnbackResetDist = 0.0;
        public final List<String> roadEdgeKeys = new ArrayList<>();
        public int currentEdgeIdx = -1;
        public String exitGateDir = "north";
        public double distSinceJunction = 0.0;
        public final Map<String, Long> tempBlockedEdges = new LinkedHashMap<>();

        public String vehicleUuid = "";
        public String driverUuid = "";
        public String loaderUuid = "";

        public String blockedReason = "";
        public int blockedTicks = 0;
        public int gateWaitTicks = 0;
        public int replanCount = 0;
        public int reverseCount = 0;
        public int threePointCount = 0;
        public int turnPhase = 0;
        public double turnStartYaw = 0.0;
        public double turnAccumDeg = 0.0;
        public double turnLegDist = 0.0;

        public TransferPhase transferPhase = TransferPhase.NONE;
        public boolean transferIsLoad = false;
        public boolean transferAtOutpost = true;
        public int transferTicks = 0;
        public int transferTripsDone = 0;
        public int transferTripsTarget = 0;
        public CargoItem inHandCrate = null;
        public int createdDay = 1;

        public ConvoyMissionRecord(String convoyId) {
            this.convoyId = convoyId;
        }
    }

    public record CarriedCrateRecord(
            UUID playerUuid,
            String crateId,
            int tier,
            int alloyYield,
            String sourceOutpostId,
            long pickedUpGameTime
    ) {}

    public static final class PlayerFleetVehicleRecord {
        public final UUID vehicleUuid;
        public String entityType = "";
        public UUID ownerUuid = null;
        public String ownerName = "";
        public double lastX = 0.0;
        public double lastY = 64.0;
        public double lastZ = 0.0;
        public long lastCombatGameTime = -10000L;
        public int roadIdleTicks = 0;
        public int createdDay = 1;
        public int towedCount = 0;
        public final List<CargoItem> bedCrates = new ArrayList<>();

        public PlayerFleetVehicleRecord(UUID vehicleUuid) {
            this.vehicleUuid = vehicleUuid;
        }
    }

    public record GroundCrateRecord(
            long packedPos,
            int x,
            int y,
            int z,
            String crateId,
            int tier,
            int alloyYield,
            String sourceOutpostId,
            int createdDay
    ) {}

    private static final Gson GSON = new GsonBuilder().create();

    private final HqLogisticsState hq = new HqLogisticsState();
    private final Map<String, OutpostLogisticsState> outposts = new LinkedHashMap<>();
    private final Map<String, ConvoyMissionRecord> convoys = new LinkedHashMap<>();
    private final Map<UUID, CarriedCrateRecord> carriedByPlayer = new LinkedHashMap<>();
    private final Map<UUID, PlayerFleetVehicleRecord> playerFleet = new LinkedHashMap<>();
    private final Map<Long, GroundCrateRecord> groundCrates = new LinkedHashMap<>();
    private final Map<String, String> outpostBayOwner = new LinkedHashMap<>();
    private long nextConvoySeq = 1L;
    private long nextJobSeq = 1L;

    public synchronized HqLogisticsState getHq() {
        return hq;
    }

    public synchronized String allocateConvoyId() {
        String cand;
        do {
            cand = "convoy_" + (nextConvoySeq++);
        } while (convoys.containsKey(cand));
        return cand;
    }

    public synchronized String allocateRefineryJobId() {
        return "ref_" + (nextJobSeq++);
    }

    public synchronized OutpostLogisticsState getOrCreateOutpost(String outpostId) {
        return outposts.computeIfAbsent(outpostId, OutpostLogisticsState::new);
    }

    public synchronized OutpostLogisticsState getOutpost(String outpostId) {
        return outpostId == null ? null : outposts.get(outpostId);
    }

    public synchronized OutpostLogisticsState removeOutpost(String outpostId) {
        if (outpostId == null) return null;
        outpostBayOwner.remove("outpost:" + outpostId);
        return outposts.remove(outpostId);
    }

    public synchronized Collection<OutpostLogisticsState> allOutposts() {
        return List.copyOf(outposts.values());
    }

    public synchronized void putConvoy(ConvoyMissionRecord rec) {
        if (rec != null && rec.convoyId != null && !rec.convoyId.isBlank()) {
            convoys.put(rec.convoyId, rec);
        }
    }

    public synchronized ConvoyMissionRecord getConvoy(String convoyId) {
        return convoyId == null ? null : convoys.get(convoyId);
    }

    public synchronized ConvoyMissionRecord removeConvoy(String convoyId) {
        return convoyId == null ? null : convoys.remove(convoyId);
    }

    public synchronized Collection<ConvoyMissionRecord> allConvoys() {
        return List.copyOf(convoys.values());
    }

    public synchronized ConvoyMissionRecord findConvoyByVehicleUuid(String vehicleUuid) {
        if (vehicleUuid == null || vehicleUuid.isBlank()) return null;
        for (ConvoyMissionRecord r : convoys.values()) {
            if (vehicleUuid.equals(r.vehicleUuid)) return r;
        }
        return null;
    }

    public synchronized ConvoyMissionRecord findConvoyByCrewUuid(String entityUuid) {
        if (entityUuid == null || entityUuid.isBlank()) return null;
        for (ConvoyMissionRecord r : convoys.values()) {
            if (entityUuid.equals(r.driverUuid) || entityUuid.equals(r.loaderUuid)) return r;
        }
        return null;
    }

    public synchronized void setCarriedCrate(CarriedCrateRecord rec) {
        if (rec != null && rec.playerUuid() != null) {
            carriedByPlayer.put(rec.playerUuid(), rec);
        }
    }

    public synchronized CarriedCrateRecord getCarriedCrate(UUID playerUuid) {
        return playerUuid == null ? null : carriedByPlayer.get(playerUuid);
    }

    public synchronized CarriedCrateRecord removeCarriedCrate(UUID playerUuid) {
        return playerUuid == null ? null : carriedByPlayer.remove(playerUuid);
    }

    public synchronized Collection<CarriedCrateRecord> allCarriedCrates() {
        return List.copyOf(carriedByPlayer.values());
    }

    public synchronized void putFleetVehicle(PlayerFleetVehicleRecord rec) {
        if (rec != null && rec.vehicleUuid != null) {
            playerFleet.put(rec.vehicleUuid, rec);
        }
    }

    public synchronized PlayerFleetVehicleRecord getFleetVehicle(UUID vehicleUuid) {
        return vehicleUuid == null ? null : playerFleet.get(vehicleUuid);
    }

    public synchronized PlayerFleetVehicleRecord removeFleetVehicle(UUID vehicleUuid) {
        return vehicleUuid == null ? null : playerFleet.remove(vehicleUuid);
    }

    public synchronized Collection<PlayerFleetVehicleRecord> allFleetVehicles() {
        return List.copyOf(playerFleet.values());
    }

    public synchronized int countFleetVehicles() {
        return playerFleet.size();
    }

    public synchronized void putGroundCrate(GroundCrateRecord rec) {
        if (rec != null) {
            groundCrates.put(rec.packedPos(), rec);
        }
    }

    public synchronized GroundCrateRecord getGroundCrate(long packedPos) {
        return groundCrates.get(packedPos);
    }

    public synchronized GroundCrateRecord removeGroundCrate(long packedPos) {
        return groundCrates.remove(packedPos);
    }

    public synchronized Collection<GroundCrateRecord> allGroundCrates() {
        return List.copyOf(groundCrates.values());
    }

    public synchronized boolean tryReserveBay(String bayKey, String convoyId) {
        if (bayKey == null || convoyId == null) return false;
        String owner = outpostBayOwner.get(bayKey);
        if (owner == null || owner.equals(convoyId) || !convoys.containsKey(owner)) {
            outpostBayOwner.put(bayKey, convoyId);
            return true;
        }
        return false;
    }

    public synchronized void releaseBay(String bayKey, String convoyId) {
        if (bayKey == null || convoyId == null) return;
        String owner = outpostBayOwner.get(bayKey);
        if (convoyId.equals(owner)) {
            outpostBayOwner.remove(bayKey);
        }
    }

    public synchronized void releaseAllBaysForConvoy(String convoyId) {
        if (convoyId == null) return;
        outpostBayOwner.values().removeIf(convoyId::equals);
    }

    public synchronized String getBayOwner(String bayKey) {
        return bayKey == null ? null : outpostBayOwner.get(bayKey);
    }

    public synchronized void clear() {
        hq.refinedAlloyPool = 0;
        hq.upkeepCrateStock = 3;
        hq.initializedDefaults = false;
        hq.unlockedConvoys = 2;
        hq.dockX = 0;
        hq.dockY = 64;
        hq.dockZ = 0;
        hq.dockPadX = 0;
        hq.dockPadY = 64;
        hq.dockPadZ = 0;
        hq.refineryQueue.clear();
        outposts.clear();
        convoys.clear();
        carriedByPlayer.clear();
        playerFleet.clear();
        groundCrates.clear();
        outpostBayOwner.clear();
        nextConvoySeq = 1L;
        nextJobSeq = 1L;
    }

    public static long packPos(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    public synchronized byte[] toCompressedBytes() {
        JsonObject root = new JsonObject();
        root.addProperty("nextConvoySeq", nextConvoySeq);
        root.addProperty("nextJobSeq", nextJobSeq);

        JsonObject hqObj = new JsonObject();
        hqObj.addProperty("refinedAlloyPool", hq.refinedAlloyPool);
        hqObj.addProperty("upkeepCrateStock", hq.upkeepCrateStock);
        hqObj.addProperty("initializedDefaults", hq.initializedDefaults);
        hqObj.addProperty("unlockedConvoys", hq.unlockedConvoys);
        hqObj.addProperty("dockX", hq.dockX);
        hqObj.addProperty("dockY", hq.dockY);
        hqObj.addProperty("dockZ", hq.dockZ);
        hqObj.addProperty("dockPadX", hq.dockPadX);
        hqObj.addProperty("dockPadY", hq.dockPadY);
        hqObj.addProperty("dockPadZ", hq.dockPadZ);
        hqObj.addProperty("dockBayX", hq.dockBayX);
        hqObj.addProperty("dockBayY", hq.dockBayY);
        hqObj.addProperty("dockBayZ", hq.dockBayZ);
        hqObj.addProperty("dockYaw", hq.dockYaw);
        hqObj.addProperty("padPlatformBuilt", hq.padPlatformBuilt);
        hqObj.addProperty("turnaroundBuilt", hq.turnaroundBuilt);
        JsonArray rqArr = new JsonArray();
        for (RefineryJob rj : hq.refineryQueue) {
            JsonObject jo = new JsonObject();
            jo.addProperty("jobId", rj.jobId());
            jo.addProperty("oreTier", rj.oreTier());
            jo.addProperty("alloyYield", rj.alloyYield());
            jo.addProperty("remainingTicks", rj.remainingTicks());
            jo.addProperty("totalTicks", rj.totalTicks());
            rqArr.add(jo);
        }
        hqObj.add("refineryQueue", rqArr);
        root.add("hq", hqObj);

        JsonArray opArr = new JsonArray();
        for (OutpostLogisticsState op : outposts.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("outpostId", op.outpostId);
            o.addProperty("tier", op.tier);
            o.addProperty("friendly", op.friendly);
            o.addProperty("upkeepSecondsRemaining", op.upkeepSecondsRemaining);
            o.addProperty("productionProgressSeconds", op.productionProgressSeconds);
            JsonArray padArr = new JsonArray();
            for (int t : op.padOreCrateTiers) padArr.add(t);
            o.add("padOreCrateTiers", padArr);
            o.addProperty("padUpkeepCrates", op.padUpkeepCrates);
            o.addProperty("padX", op.padX);
            o.addProperty("padY", op.padY);
            o.addProperty("padZ", op.padZ);
            o.addProperty("bayX", op.bayX);
            o.addProperty("bayY", op.bayY);
            o.addProperty("bayZ", op.bayZ);
            o.addProperty("bayYaw", op.bayYaw);
            o.addProperty("approachX", op.approachX);
            o.addProperty("approachZ", op.approachZ);
            o.addProperty("roadJoinX", op.roadJoinX);
            o.addProperty("roadJoinZ", op.roadJoinZ);
            o.addProperty("padPlatformBuilt", op.padPlatformBuilt);
            o.addProperty("ringRoadBuilt", op.ringRoadBuilt);
            opArr.add(o);
        }
        root.add("outposts", opArr);

        JsonArray cvArr = new JsonArray();
        for (ConvoyMissionRecord c : convoys.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("convoyId", c.convoyId);
            o.addProperty("targetOutpostId", c.targetOutpostId);
            o.addProperty("state", c.state.name());
            o.addProperty("resumeState", c.resumeState.name());
            o.addProperty("returnLeg", c.returnLeg);
            o.addProperty("virtualMode", c.virtualMode);
            o.addProperty("manualPaused", c.manualPaused);
            o.addProperty("x", c.x);
            o.addProperty("y", c.y);
            o.addProperty("z", c.z);
            o.addProperty("headingYaw", c.headingYaw);
            o.addProperty("currentSpeed", c.currentSpeed);
            o.addProperty("steerAngleDeg", c.steerAngleDeg);
            JsonArray cargoArr = new JsonArray();
            for (CargoItem ci : c.cargo) {
                cargoArr.add(encodeCargo(ci));
            }
            o.add("cargo", cargoArr);
            JsonArray wpArr = new JsonArray();
            for (double[] wp : c.waypoints) {
                JsonArray pa = new JsonArray();
                for (double v : wp) pa.add(v);
                wpArr.add(pa);
            }
            o.add("waypoints", wpArr);
            o.addProperty("wpIdx", c.wpIdx);
            o.addProperty("splineS", c.splineS);
            o.addProperty("gearShiftTicks", c.gearShiftTicks);
            JsonArray ekArr = new JsonArray();
            for (String ek : c.roadEdgeKeys) ekArr.add(ek);
            o.add("roadEdgeKeys", ekArr);
            o.addProperty("currentEdgeIdx", c.currentEdgeIdx);
            o.addProperty("exitGateDir", c.exitGateDir);
            o.addProperty("distSinceJunction", c.distSinceJunction);
            JsonObject tbObj = new JsonObject();
            for (Map.Entry<String, Long> tbe : c.tempBlockedEdges.entrySet()) {
                tbObj.addProperty(tbe.getKey(), tbe.getValue());
            }
            o.add("tempBlockedEdges", tbObj);
            o.addProperty("vehicleUuid", c.vehicleUuid);
            o.addProperty("driverUuid", c.driverUuid);
            o.addProperty("loaderUuid", c.loaderUuid);
            o.addProperty("blockedReason", c.blockedReason);
            o.addProperty("blockedTicks", c.blockedTicks);
            o.addProperty("gateWaitTicks", c.gateWaitTicks);
            o.addProperty("replanCount", c.replanCount);
            o.addProperty("reverseCount", c.reverseCount);
            o.addProperty("threePointCount", c.threePointCount);
            o.addProperty("turnPhase", c.turnPhase);
            o.addProperty("turnStartYaw", c.turnStartYaw);
            o.addProperty("turnAccumDeg", c.turnAccumDeg);
            o.addProperty("turnLegDist", c.turnLegDist);
            o.addProperty("transferPhase", c.transferPhase.name());
            o.addProperty("transferIsLoad", c.transferIsLoad);
            o.addProperty("transferAtOutpost", c.transferAtOutpost);
            o.addProperty("transferTicks", c.transferTicks);
            o.addProperty("transferTripsDone", c.transferTripsDone);
            o.addProperty("transferTripsTarget", c.transferTripsTarget);
            if (c.inHandCrate != null) {
                o.add("inHandCrate", encodeCargo(c.inHandCrate));
            }
            o.addProperty("createdDay", c.createdDay);
            cvArr.add(o);
        }
        root.add("convoys", cvArr);

        JsonArray crArr = new JsonArray();
        for (CarriedCrateRecord cr : carriedByPlayer.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("playerUuid", cr.playerUuid().toString());
            o.addProperty("crateId", cr.crateId());
            o.addProperty("tier", cr.tier());
            o.addProperty("alloyYield", cr.alloyYield());
            o.addProperty("sourceOutpostId", cr.sourceOutpostId());
            o.addProperty("pickedUpGameTime", cr.pickedUpGameTime());
            crArr.add(o);
        }
        root.add("carriedByPlayer", crArr);

        JsonArray flArr = new JsonArray();
        for (PlayerFleetVehicleRecord fv : playerFleet.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("vehicleUuid", fv.vehicleUuid.toString());
            o.addProperty("entityType", fv.entityType);
            if (fv.ownerUuid != null) o.addProperty("ownerUuid", fv.ownerUuid.toString());
            o.addProperty("ownerName", fv.ownerName);
            o.addProperty("lastX", fv.lastX);
            o.addProperty("lastY", fv.lastY);
            o.addProperty("lastZ", fv.lastZ);
            o.addProperty("lastCombatGameTime", fv.lastCombatGameTime);
            o.addProperty("roadIdleTicks", fv.roadIdleTicks);
            o.addProperty("createdDay", fv.createdDay);
            o.addProperty("towedCount", fv.towedCount);
            if (!fv.bedCrates.isEmpty()) {
                JsonArray bedArr = new JsonArray();
                for (CargoItem ci : fv.bedCrates) bedArr.add(encodeCargo(ci));
                o.add("bedCrates", bedArr);
            }
            flArr.add(o);
        }
        root.add("playerFleet", flArr);

        JsonArray gcArr = new JsonArray();
        for (GroundCrateRecord gc : groundCrates.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("x", gc.x());
            o.addProperty("y", gc.y());
            o.addProperty("z", gc.z());
            o.addProperty("crateId", gc.crateId());
            o.addProperty("tier", gc.tier());
            o.addProperty("alloyYield", gc.alloyYield());
            o.addProperty("sourceOutpostId", gc.sourceOutpostId());
            o.addProperty("createdDay", gc.createdDay());
            gcArr.add(o);
        }
        root.add("groundCrates", gcArr);

        JsonObject bayObj = new JsonObject();
        for (Map.Entry<String, String> be : outpostBayOwner.entrySet()) {
            bayObj.addProperty(be.getKey(), be.getValue());
        }
        root.add("outpostBayOwner", bayObj);

        String json = GSON.toJson(root);
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(json.getBytes(StandardCharsets.UTF_8));
            gz.finish();
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed compressing LogisticsStore", ex);
        }
    }

    public synchronized void loadCompressedBytes(byte[] raw) {
        clear();
        if (raw == null || raw.length == 0) return;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw);
             GZIPInputStream gz = new GZIPInputStream(bais)) {
            String json = new String(gz.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            nextConvoySeq = root.has("nextConvoySeq") ? Math.max(1L, root.get("nextConvoySeq").getAsLong()) : 1L;
            nextJobSeq = root.has("nextJobSeq") ? Math.max(1L, root.get("nextJobSeq").getAsLong()) : 1L;

            if (root.has("hq") && root.get("hq").isJsonObject()) {
                JsonObject hqObj = root.getAsJsonObject("hq");
                hq.refinedAlloyPool = Math.max(0, hqObj.get("refinedAlloyPool").getAsInt());
                hq.upkeepCrateStock = Math.max(0, hqObj.get("upkeepCrateStock").getAsInt());
                hq.initializedDefaults = hqObj.has("initializedDefaults") && hqObj.get("initializedDefaults").getAsBoolean();
                hq.unlockedConvoys = hqObj.has("unlockedConvoys") ? Math.max(1, hqObj.get("unlockedConvoys").getAsInt()) : 2;
                hq.dockX = hqObj.get("dockX").getAsInt();
                hq.dockY = hqObj.get("dockY").getAsInt();
                hq.dockZ = hqObj.get("dockZ").getAsInt();
                hq.dockPadX = hqObj.get("dockPadX").getAsInt();
                hq.dockPadY = hqObj.get("dockPadY").getAsInt();
                hq.dockPadZ = hqObj.get("dockPadZ").getAsInt();
                hq.dockBayX = hqObj.has("dockBayX") ? hqObj.get("dockBayX").getAsDouble() : (hq.dockPadX + 0.5);
                hq.dockBayY = hqObj.has("dockBayY") ? hqObj.get("dockBayY").getAsDouble() : hq.dockPadY;
                hq.dockBayZ = hqObj.has("dockBayZ") ? hqObj.get("dockBayZ").getAsDouble() : (hq.dockPadZ + 0.5);
                hq.dockYaw = hqObj.has("dockYaw") ? hqObj.get("dockYaw").getAsDouble() : 0.0;
                hq.padPlatformBuilt = hqObj.has("padPlatformBuilt") && hqObj.get("padPlatformBuilt").getAsBoolean();
                hq.turnaroundBuilt = hqObj.has("turnaroundBuilt") && hqObj.get("turnaroundBuilt").getAsBoolean();
                if (hqObj.has("refineryQueue") && hqObj.get("refineryQueue").isJsonArray()) {
                    for (JsonElement el : hqObj.getAsJsonArray("refineryQueue")) {
                        JsonObject jo = el.getAsJsonObject();
                        hq.refineryQueue.add(new RefineryJob(
                                jo.get("jobId").getAsString(),
                                jo.get("oreTier").getAsInt(),
                                jo.get("alloyYield").getAsInt(),
                                jo.get("remainingTicks").getAsInt(),
                                jo.get("totalTicks").getAsInt()
                        ));
                    }
                }
            }

            if (root.has("outposts") && root.get("outposts").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("outposts")) {
                    JsonObject o = el.getAsJsonObject();
                    OutpostLogisticsState op = new OutpostLogisticsState(o.get("outpostId").getAsString());
                    op.tier = o.get("tier").getAsInt();
                    op.friendly = o.get("friendly").getAsBoolean();
                    op.upkeepSecondsRemaining = o.get("upkeepSecondsRemaining").getAsDouble();
                    op.productionProgressSeconds = o.get("productionProgressSeconds").getAsDouble();
                    if (o.has("padOreCrateTiers") && o.get("padOreCrateTiers").isJsonArray()) {
                        for (JsonElement te : o.getAsJsonArray("padOreCrateTiers")) {
                            op.padOreCrateTiers.add(te.getAsInt());
                        }
                    }
                    op.padUpkeepCrates = o.get("padUpkeepCrates").getAsInt();
                    op.padX = o.get("padX").getAsInt();
                    op.padY = o.get("padY").getAsInt();
                    op.padZ = o.get("padZ").getAsInt();
                    op.bayX = o.get("bayX").getAsDouble();
                    op.bayY = o.get("bayY").getAsDouble();
                    op.bayZ = o.get("bayZ").getAsDouble();
                    op.bayYaw = o.get("bayYaw").getAsDouble();
                    op.approachX = o.get("approachX").getAsDouble();
                    op.approachZ = o.get("approachZ").getAsDouble();
                    op.roadJoinX = o.has("roadJoinX") ? o.get("roadJoinX").getAsDouble() : op.approachX;
                    op.roadJoinZ = o.has("roadJoinZ") ? o.get("roadJoinZ").getAsDouble() : op.approachZ;
                    op.padPlatformBuilt = o.has("padPlatformBuilt") && o.get("padPlatformBuilt").getAsBoolean();
                    op.ringRoadBuilt = o.has("ringRoadBuilt") && o.get("ringRoadBuilt").getAsBoolean();
                    outposts.put(op.outpostId, op);
                }
            }

            if (root.has("convoys") && root.get("convoys").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("convoys")) {
                    JsonObject o = el.getAsJsonObject();
                    ConvoyMissionRecord c = new ConvoyMissionRecord(o.get("convoyId").getAsString());
                    c.targetOutpostId = o.get("targetOutpostId").getAsString();
                    c.state = ConvoyFsmState.valueOf(o.get("state").getAsString());
                    c.resumeState = ConvoyFsmState.valueOf(o.get("resumeState").getAsString());
                    c.returnLeg = o.get("returnLeg").getAsBoolean();
                    c.virtualMode = o.get("virtualMode").getAsBoolean();
                    c.manualPaused = o.has("manualPaused") && o.get("manualPaused").getAsBoolean();
                    c.x = o.get("x").getAsDouble();
                    c.y = o.get("y").getAsDouble();
                    c.z = o.get("z").getAsDouble();
                    c.headingYaw = o.get("headingYaw").getAsDouble();
                    c.currentSpeed = o.get("currentSpeed").getAsDouble();
                    c.steerAngleDeg = o.get("steerAngleDeg").getAsDouble();
                    if (o.has("cargo") && o.get("cargo").isJsonArray()) {
                        for (JsonElement ce : o.getAsJsonArray("cargo")) {
                            c.cargo.add(decodeCargo(ce.getAsJsonObject()));
                        }
                    }
                    if (o.has("waypoints") && o.get("waypoints").isJsonArray()) {
                        for (JsonElement we : o.getAsJsonArray("waypoints")) {
                            JsonArray wa = we.getAsJsonArray();
                            double[] pt = new double[wa.size()];
                            for (int i = 0; i < wa.size(); i++) pt[i] = wa.get(i).getAsDouble();
                            c.waypoints.add(pt);
                        }
                    }
                    c.wpIdx = o.get("wpIdx").getAsInt();
                    c.splineS = o.has("splineS") ? Math.max(0.0, o.get("splineS").getAsDouble()) : 0.0;
                    c.gearShiftTicks = o.has("gearShiftTicks") ? Math.max(0, o.get("gearShiftTicks").getAsInt()) : 0;
                    if (o.has("roadEdgeKeys") && o.get("roadEdgeKeys").isJsonArray()) {
                        for (JsonElement ee : o.getAsJsonArray("roadEdgeKeys")) {
                            c.roadEdgeKeys.add(ee.getAsString());
                        }
                    }
                    c.currentEdgeIdx = o.get("currentEdgeIdx").getAsInt();
                    c.exitGateDir = o.get("exitGateDir").getAsString();
                    c.distSinceJunction = o.get("distSinceJunction").getAsDouble();
                    if (o.has("tempBlockedEdges") && o.get("tempBlockedEdges").isJsonObject()) {
                        JsonObject tb = o.getAsJsonObject("tempBlockedEdges");
                        for (String k : tb.keySet()) {
                            c.tempBlockedEdges.put(k, tb.get(k).getAsLong());
                        }
                    }
                    c.vehicleUuid = o.get("vehicleUuid").getAsString();
                    c.driverUuid = o.get("driverUuid").getAsString();
                    c.loaderUuid = o.get("loaderUuid").getAsString();
                    c.blockedReason = o.get("blockedReason").getAsString();
                    c.blockedTicks = o.get("blockedTicks").getAsInt();
                    c.gateWaitTicks = o.get("gateWaitTicks").getAsInt();
                    c.replanCount = o.get("replanCount").getAsInt();
                    c.reverseCount = o.get("reverseCount").getAsInt();
                    c.threePointCount = o.get("threePointCount").getAsInt();
                    c.turnPhase = o.get("turnPhase").getAsInt();
                    c.turnStartYaw = o.get("turnStartYaw").getAsDouble();
                    c.turnAccumDeg = o.get("turnAccumDeg").getAsDouble();
                    c.turnLegDist = o.get("turnLegDist").getAsDouble();
                    c.transferPhase = TransferPhase.valueOf(o.get("transferPhase").getAsString());
                    c.transferIsLoad = o.get("transferIsLoad").getAsBoolean();
                    c.transferAtOutpost = o.get("transferAtOutpost").getAsBoolean();
                    c.transferTicks = o.get("transferTicks").getAsInt();
                    c.transferTripsDone = o.get("transferTripsDone").getAsInt();
                    c.transferTripsTarget = o.get("transferTripsTarget").getAsInt();
                    if (o.has("inHandCrate") && o.get("inHandCrate").isJsonObject()) {
                        c.inHandCrate = decodeCargo(o.getAsJsonObject("inHandCrate"));
                    }
                    c.createdDay = o.has("createdDay") ? o.get("createdDay").getAsInt() : 1;
                    convoys.put(c.convoyId, c);
                }
            }

            if (root.has("carriedByPlayer") && root.get("carriedByPlayer").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("carriedByPlayer")) {
                    JsonObject o = el.getAsJsonObject();
                    UUID pu = UUID.fromString(o.get("playerUuid").getAsString());
                    carriedByPlayer.put(pu, new CarriedCrateRecord(
                            pu,
                            o.get("crateId").getAsString(),
                            o.get("tier").getAsInt(),
                            o.get("alloyYield").getAsInt(),
                            o.get("sourceOutpostId").getAsString(),
                            o.get("pickedUpGameTime").getAsLong()
                    ));
                }
            }

            if (root.has("playerFleet") && root.get("playerFleet").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("playerFleet")) {
                    JsonObject o = el.getAsJsonObject();
                    UUID vu = UUID.fromString(o.get("vehicleUuid").getAsString());
                    PlayerFleetVehicleRecord fv = new PlayerFleetVehicleRecord(vu);
                    fv.entityType = o.get("entityType").getAsString();
                    if (o.has("ownerUuid")) fv.ownerUuid = UUID.fromString(o.get("ownerUuid").getAsString());
                    fv.ownerName = o.get("ownerName").getAsString();
                    fv.lastX = o.get("lastX").getAsDouble();
                    fv.lastY = o.get("lastY").getAsDouble();
                    fv.lastZ = o.get("lastZ").getAsDouble();
                    fv.lastCombatGameTime = o.get("lastCombatGameTime").getAsLong();
                    fv.roadIdleTicks = o.get("roadIdleTicks").getAsInt();
                    fv.createdDay = o.get("createdDay").getAsInt();
                    fv.towedCount = o.get("towedCount").getAsInt();
                    if (o.has("bedCrates") && o.get("bedCrates").isJsonArray()) {
                        for (JsonElement be : o.getAsJsonArray("bedCrates")) {
                            fv.bedCrates.add(decodeCargo(be.getAsJsonObject()));
                        }
                    }
                    playerFleet.put(vu, fv);
                }
            }

            if (root.has("groundCrates") && root.get("groundCrates").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("groundCrates")) {
                    JsonObject o = el.getAsJsonObject();
                    int x = o.get("x").getAsInt();
                    int y = o.get("y").getAsInt();
                    int z = o.get("z").getAsInt();
                    long packed = packPos(x, y, z);
                    groundCrates.put(packed, new GroundCrateRecord(
                            packed, x, y, z,
                            o.get("crateId").getAsString(),
                            o.get("tier").getAsInt(),
                            o.get("alloyYield").getAsInt(),
                            o.get("sourceOutpostId").getAsString(),
                            o.get("createdDay").getAsInt()
                    ));
                }
            }

            if (root.has("outpostBayOwner") && root.get("outpostBayOwner").isJsonObject()) {
                JsonObject bayObj = root.getAsJsonObject("outpostBayOwner");
                for (String k : bayObj.keySet()) {
                    outpostBayOwner.put(k, bayObj.get(k).getAsString());
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed decompressing LogisticsStore", ex);
        }
    }

    private static JsonObject encodeCargo(CargoItem ci) {
        JsonObject o = new JsonObject();
        o.addProperty("crateId", ci.crateId());
        o.addProperty("tier", ci.tier());
        o.addProperty("alloyYield", ci.alloyYield());
        o.addProperty("sourceOutpostId", ci.sourceOutpostId() == null ? "" : ci.sourceOutpostId());
        return o;
    }

    private static CargoItem decodeCargo(JsonObject o) {
        return new CargoItem(
                o.get("crateId").getAsString(),
                o.get("tier").getAsInt(),
                o.get("alloyYield").getAsInt(),
                o.has("sourceOutpostId") ? o.get("sourceOutpostId").getAsString() : ""
        );
    }
}
