package com.starfall.bastion.building;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-Java configuration for Starfall Bastion v2 building, grading, walling, and road generation.
 * Backed by config/starfall/buildings.json with strict thin-crust safety bounds.
 */
public record BuildingConfig(
        int minWritableY,
        int minCutY,
        int seaDeckY,
        int seaPillarSpacing,
        double maxMillisPerTick,
        int maxBlocksPerTick,
        HqScatterConfig hqScatter,
        PerimeterWallConfig perimeterWall,
        RoadConfig roads,
        WorldStructureConfig worldStructures
) {
    public record HqScatterConfig(
            int coreRadiusMin,
            int coreRadiusMax,
            int outerRadiusMin,
            int outerRadiusMax,
            int slotMargin,
            int maxPlainsSlotDeltaY,
            int maxMountainSlotDeltaY,
            int plainsMaxRelief,
            double seaMinWaterRatio
    ) {}

    public record PerimeterWallConfig(
            int wallClearance,
            int minNodeSpacing,
            int maxNodeSpacing,
            double minInteriorAngleDeg,
            double minCurveRadius,
            int gateTangentWidth,
            int gateOpeningWidth,
            int gateOpeningHeight,
            int wallThickness,
            int wallHeightT1,
            int wallHeightT2,
            int fillDepressionThreshold
    ) {}

    public record RoadConfig(
            int internalMainWidth,
            int internalSpurWidth,
            int spurSkipDistance,
            int internalRoadSlotClearance,
            int externalT1Width,
            int externalT2Width,
            int roadClearanceHeight,
            int maxLateralContourOffset,
            int bridgeValleyThreshold,
            int tunnelMountainThreshold,
            int maxSlopeRisePer10Blocks,
            int roadMergeMaxHorizontalDist,
            int roadMergeMaxDeltaY,
            int overpassMinDeltaY,
            int initialOutboundMeters,
            int bridgeClearanceAboveWater,
            int streamRadiusChunks
    ) {}

    public record WorldStructureConfig(
            int friendlyOutpostCount,
            int enemyOutpostCount,
            int poiCount
    ) {}

    public static BuildingConfig defaults() {
        return new BuildingConfig(
                49, 50, 67, 12, 1.8, 1200,
                new HqScatterConfig(46, 106, 118, 176, 28, 4, 10, 10, 0.65),
                new PerimeterWallConfig(28, 44, 84, 110.0, 24.0, 27, 9, 6, 5, 7, 11, 2),
                new RoadConfig(7, 5, 4, 8, 9, 7, 7, 48, 6, 12, 2, 14, 2, 8, 150, 3, 10),
                new WorldStructureConfig(3, 12, 4)
        );
    }

    public static BuildingConfig loadOrCreate(Path filePath) throws IOException {
        BuildingConfig def = defaults();
        if (!Files.exists(filePath)) {
            if (filePath.getParent() != null) {
                Files.createDirectories(filePath.getParent());
            }
            Files.writeString(filePath, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(filePath, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in buildings.json");
        }
        return parse(el.getAsJsonObject(), def);
    }

    public static BuildingConfig parse(JsonObject o, BuildingConfig fb) {
        // Hard thin-crust floor invariant: never lower minWritableY below 49 or minCutY below 50
        int minWritableY = Math.max(49, getInt(o, "minWritableY", fb.minWritableY()));
        int minCutY = Math.max(50, Math.max(minWritableY + 1, getInt(o, "minCutY", fb.minCutY())));
        int seaDeckY = Math.max(64, Math.min(100, getInt(o, "seaDeckY", fb.seaDeckY())));
        int seaPillarSpacing = Math.max(6, Math.min(32, getInt(o, "seaPillarSpacing", fb.seaPillarSpacing())));
        double maxMillis = Math.max(0.5, Math.min(2.9, getDouble(o, "maxMillisPerTick", fb.maxMillisPerTick())));
        int maxBlocks = Math.max(64, Math.min(4000, getInt(o, "maxBlocksPerTick", fb.maxBlocksPerTick())));

        JsonObject hqo = getObj(o, "hqScatter");
        HqScatterConfig hqf = fb.hqScatter();
        HqScatterConfig hq = hqo == null ? hqf : new HqScatterConfig(
                Math.max(16, getInt(hqo, "coreRadiusMin", hqf.coreRadiusMin())),
                Math.max(32, getInt(hqo, "coreRadiusMax", hqf.coreRadiusMax())),
                Math.max(48, getInt(hqo, "outerRadiusMin", hqf.outerRadiusMin())),
                Math.max(64, getInt(hqo, "outerRadiusMax", hqf.outerRadiusMax())),
                Math.max(4, getInt(hqo, "slotMargin", hqf.slotMargin())),
                Math.max(1, getInt(hqo, "maxPlainsSlotDeltaY", hqf.maxPlainsSlotDeltaY())),
                Math.max(2, getInt(hqo, "maxMountainSlotDeltaY", hqf.maxMountainSlotDeltaY())),
                Math.max(4, getInt(hqo, "plainsMaxRelief", hqf.plainsMaxRelief())),
                Math.max(0.2, Math.min(1.0, getDouble(hqo, "seaMinWaterRatio", hqf.seaMinWaterRatio())))
        );

        JsonObject pwo = getObj(o, "perimeterWall");
        PerimeterWallConfig pwf = fb.perimeterWall();
        PerimeterWallConfig pw = pwo == null ? pwf : new PerimeterWallConfig(
                Math.max(8, getInt(pwo, "wallClearance", pwf.wallClearance())),
                Math.max(24, getInt(pwo, "minNodeSpacing", pwf.minNodeSpacing())),
                Math.max(40, getInt(pwo, "maxNodeSpacing", pwf.maxNodeSpacing())),
                Math.max(90.0, Math.min(170.0, getDouble(pwo, "minInteriorAngleDeg", pwf.minInteriorAngleDeg()))),
                Math.max(12.0, getDouble(pwo, "minCurveRadius", pwf.minCurveRadius())),
                Math.max(15, getInt(pwo, "gateTangentWidth", pwf.gateTangentWidth())),
                Math.max(5, getInt(pwo, "gateOpeningWidth", pwf.gateOpeningWidth())),
                Math.max(4, getInt(pwo, "gateOpeningHeight", pwf.gateOpeningHeight())),
                Math.max(3, getInt(pwo, "wallThickness", pwf.wallThickness())),
                Math.max(5, getInt(pwo, "wallHeightT1", pwf.wallHeightT1())),
                Math.max(7, getInt(pwo, "wallHeightT2", pwf.wallHeightT2())),
                Math.max(1, getInt(pwo, "fillDepressionThreshold", pwf.fillDepressionThreshold()))
        );

        JsonObject rdo = getObj(o, "roads");
        RoadConfig rdf = fb.roads();
        RoadConfig rd = rdo == null ? rdf : new RoadConfig(
                Math.max(3, getInt(rdo, "internalMainWidth", rdf.internalMainWidth())),
                Math.max(3, getInt(rdo, "internalSpurWidth", rdf.internalSpurWidth())),
                Math.max(1, getInt(rdo, "spurSkipDistance", rdf.spurSkipDistance())),
                Math.max(1, getInt(rdo, "internalRoadSlotClearance", rdf.internalRoadSlotClearance())),
                Math.max(5, getInt(rdo, "externalT1Width", rdf.externalT1Width())),
                Math.max(5, getInt(rdo, "externalT2Width", rdf.externalT2Width())),
                Math.max(5, getInt(rdo, "roadClearanceHeight", rdf.roadClearanceHeight())),
                Math.max(8, Math.min(80, getInt(rdo, "maxLateralContourOffset", rdf.maxLateralContourOffset()))),
                Math.max(3, getInt(rdo, "bridgeValleyThreshold", rdf.bridgeValleyThreshold())),
                Math.max(8, getInt(rdo, "tunnelMountainThreshold", rdf.tunnelMountainThreshold())),
                Math.max(1, Math.min(3, getInt(rdo, "maxSlopeRisePer10Blocks", rdf.maxSlopeRisePer10Blocks()))),
                Math.max(6, getInt(rdo, "roadMergeMaxHorizontalDist", rdf.roadMergeMaxHorizontalDist())),
                Math.max(1, getInt(rdo, "roadMergeMaxDeltaY", rdf.roadMergeMaxDeltaY())),
                Math.max(6, getInt(rdo, "overpassMinDeltaY", rdf.overpassMinDeltaY())),
                Math.max(48, getInt(rdo, "initialOutboundMeters", rdf.initialOutboundMeters())),
                Math.max(2, getInt(rdo, "bridgeClearanceAboveWater", rdf.bridgeClearanceAboveWater())),
                Math.max(4, Math.min(32, getInt(rdo, "streamRadiusChunks", rdf.streamRadiusChunks())))
        );

        JsonObject wso = getObj(o, "worldStructures");
        WorldStructureConfig wsf = fb.worldStructures();
        WorldStructureConfig ws = wso == null ? wsf : new WorldStructureConfig(
                Math.max(1, Math.min(12, getInt(wso, "friendlyOutpostCount", wsf.friendlyOutpostCount()))),
                Math.max(1, Math.min(24, getInt(wso, "enemyOutpostCount", wsf.enemyOutpostCount()))),
                Math.max(1, Math.min(12, getInt(wso, "poiCount", wsf.poiCount())))
        );

        return new BuildingConfig(minWritableY, minCutY, seaDeckY, seaPillarSpacing, maxMillis, maxBlocks, hq, pw, rd, ws);
    }

    public static String toPrettyJson(BuildingConfig cfg) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("minWritableY", cfg.minWritableY());
        root.put("minCutY", cfg.minCutY());
        root.put("seaDeckY", cfg.seaDeckY());
        root.put("seaPillarSpacing", cfg.seaPillarSpacing());
        root.put("maxMillisPerTick", cfg.maxMillisPerTick());
        root.put("maxBlocksPerTick", cfg.maxBlocksPerTick());

        Map<String, Object> hq = new LinkedHashMap<>();
        hq.put("coreRadiusMin", cfg.hqScatter().coreRadiusMin());
        hq.put("coreRadiusMax", cfg.hqScatter().coreRadiusMax());
        hq.put("outerRadiusMin", cfg.hqScatter().outerRadiusMin());
        hq.put("outerRadiusMax", cfg.hqScatter().outerRadiusMax());
        hq.put("slotMargin", cfg.hqScatter().slotMargin());
        hq.put("maxPlainsSlotDeltaY", cfg.hqScatter().maxPlainsSlotDeltaY());
        hq.put("maxMountainSlotDeltaY", cfg.hqScatter().maxMountainSlotDeltaY());
        hq.put("plainsMaxRelief", cfg.hqScatter().plainsMaxRelief());
        hq.put("seaMinWaterRatio", cfg.hqScatter().seaMinWaterRatio());
        root.put("hqScatter", hq);

        Map<String, Object> pw = new LinkedHashMap<>();
        pw.put("wallClearance", cfg.perimeterWall().wallClearance());
        pw.put("minNodeSpacing", cfg.perimeterWall().minNodeSpacing());
        pw.put("maxNodeSpacing", cfg.perimeterWall().maxNodeSpacing());
        pw.put("minInteriorAngleDeg", cfg.perimeterWall().minInteriorAngleDeg());
        pw.put("minCurveRadius", cfg.perimeterWall().minCurveRadius());
        pw.put("gateTangentWidth", cfg.perimeterWall().gateTangentWidth());
        pw.put("gateOpeningWidth", cfg.perimeterWall().gateOpeningWidth());
        pw.put("gateOpeningHeight", cfg.perimeterWall().gateOpeningHeight());
        pw.put("wallThickness", cfg.perimeterWall().wallThickness());
        pw.put("wallHeightT1", cfg.perimeterWall().wallHeightT1());
        pw.put("wallHeightT2", cfg.perimeterWall().wallHeightT2());
        pw.put("fillDepressionThreshold", cfg.perimeterWall().fillDepressionThreshold());
        root.put("perimeterWall", pw);

        Map<String, Object> rd = new LinkedHashMap<>();
        rd.put("internalMainWidth", cfg.roads().internalMainWidth());
        rd.put("internalSpurWidth", cfg.roads().internalSpurWidth());
        rd.put("spurSkipDistance", cfg.roads().spurSkipDistance());
        rd.put("internalRoadSlotClearance", cfg.roads().internalRoadSlotClearance());
        rd.put("externalT1Width", cfg.roads().externalT1Width());
        rd.put("externalT2Width", cfg.roads().externalT2Width());
        rd.put("roadClearanceHeight", cfg.roads().roadClearanceHeight());
        rd.put("maxLateralContourOffset", cfg.roads().maxLateralContourOffset());
        rd.put("bridgeValleyThreshold", cfg.roads().bridgeValleyThreshold());
        rd.put("tunnelMountainThreshold", cfg.roads().tunnelMountainThreshold());
        rd.put("maxSlopeRisePer10Blocks", cfg.roads().maxSlopeRisePer10Blocks());
        rd.put("roadMergeMaxHorizontalDist", cfg.roads().roadMergeMaxHorizontalDist());
        rd.put("roadMergeMaxDeltaY", cfg.roads().roadMergeMaxDeltaY());
        rd.put("overpassMinDeltaY", cfg.roads().overpassMinDeltaY());
        rd.put("initialOutboundMeters", cfg.roads().initialOutboundMeters());
        rd.put("bridgeClearanceAboveWater", cfg.roads().bridgeClearanceAboveWater());
        rd.put("streamRadiusChunks", cfg.roads().streamRadiusChunks());
        root.put("roads", rd);

        Map<String, Object> ws = new LinkedHashMap<>();
        ws.put("friendlyOutpostCount", cfg.worldStructures().friendlyOutpostCount());
        ws.put("enemyOutpostCount", cfg.worldStructures().enemyOutpostCount());
        ws.put("poiCount", cfg.worldStructures().poiCount());
        root.put("worldStructures", ws);

        return new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(root);
    }

    private static JsonObject getObj(JsonObject o, String key) {
        if (!o.has(key)) return null;
        JsonElement el = o.get(key);
        if (!el.isJsonObject()) {
            throw new IllegalArgumentException("Expected object for key '" + key + "'");
        }
        return el.getAsJsonObject();
    }

    private static int getInt(JsonObject o, String key, int fb) {
        if (!o.has(key)) return fb;
        JsonElement el = o.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for key '" + key + "'");
        }
        double d = el.getAsNumber().doubleValue();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected integer for key '" + key + "'");
        }
        return (int) d;
    }

    private static double getDouble(JsonObject o, String key, double fb) {
        if (!o.has(key)) return fb;
        JsonElement el = o.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected finite number for key '" + key + "'");
        }
        double d = el.getAsNumber().doubleValue();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Expected finite number for key '" + key + "'");
        }
        return d;
    }
}
