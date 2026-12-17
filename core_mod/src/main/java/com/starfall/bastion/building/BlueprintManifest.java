package com.starfall.bastion.building;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java dual-track blueprint manifest + parametric .json blueprint catalog.
 * Supports atomic hot-reload via /starfall reload (preserves previous snapshot on any parse error).
 */
public final class BlueprintManifest {
    public record SlotDef(
            String slotId,
            String label,
            int startTier,
            int maxTier,
            int maxFootprintX,
            int maxFootprintZ,
            String roadFace,
            Map<Integer, String> templatesByTier
    ) {
        public String resolveTemplateForTier(int tier) {
            if (templatesByTier.containsKey(tier)) {
                return templatesByTier.get(tier);
            }
            int best = -1;
            for (Integer t : templatesByTier.keySet()) {
                if (t <= tier && t > best) {
                    best = t;
                }
            }
            if (best >= 0) return templatesByTier.get(best);
            return templatesByTier.values().stream().findFirst().orElse(null);
        }
    }

    public record TileRef(String file, int offsetX, int offsetY, int offsetZ, int sizeX, int sizeY, int sizeZ) {}

    public record SocketDef(String name, String face, int posX, int posY, int posZ, int width, int height, String socketType) {}

    public record TemplateDef(
            String id,
            String format,
            String category,
            int sizeX,
            int sizeY,
            int sizeZ,
            int groundY,
            String slotId,
            int tier,
            List<TileRef> tiles,
            List<SocketDef> sockets
    ) {}

    public record JsonVoxel(int x, int y, int z, String blockSpec) {}

    public record JsonBlueprint(
            String id,
            int sizeX,
            int sizeY,
            int sizeZ,
            int groundY,
            List<JsonVoxel> voxels
    ) {}

    public record Catalog(
            int schemaVersion,
            Map<String, SlotDef> innerSlots,
            Map<String, SlotDef> outerSlots,
            Map<String, TemplateDef> templates,
            Map<String, JsonBlueprint> jsonBlueprints,
            Path blueprintsRoot
    ) {
        public SlotDef findSlot(String slotId) {
            if (slotId == null) return null;
            SlotDef s = innerSlots.get(slotId);
            return s != null ? s : outerSlots.get(slotId);
        }
    }

    public record ReloadResult(boolean ok, int templateCount, int jsonCount, List<String> errors) {}

    private static volatile Catalog CURRENT = minimalDefaults();

    private BlueprintManifest() {}

    public static Catalog get() {
        return CURRENT;
    }

    public static void setForTest(Catalog catalog) {
        if (catalog != null) {
            CURRENT = catalog;
        }
    }

    public static synchronized ReloadResult reload(Path starfallConfigDir) {
        List<String> errors = new ArrayList<>();
        try {
            Catalog next = loadFromDir(starfallConfigDir);
            CURRENT = next;
            return new ReloadResult(true, next.templates().size(), next.jsonBlueprints().size(), List.of());
        } catch (Exception ex) {
            errors.add(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            return new ReloadResult(false, 0, 0, List.copyOf(errors));
        }
    }

    public static Catalog loadFromDir(Path starfallConfigDir) throws IOException {
        Path bpRoot = starfallConfigDir.resolve("blueprints");
        Path manifestPath = bpRoot.resolve("manifest.json");
        if (!Files.exists(manifestPath)) {
            throw new IOException("Missing blueprint manifest: " + manifestPath);
        }
        String raw = Files.readString(manifestPath, StandardCharsets.UTF_8);
        JsonElement rootEl = JsonParser.parseString(raw);
        if (rootEl == null || !rootEl.isJsonObject()) {
            throw new IllegalArgumentException("manifest.json must be a JSON object");
        }
        JsonObject root = rootEl.getAsJsonObject();
        int schemaVersion = root.has("schemaVersion") ? root.get("schemaVersion").getAsInt() : 2;

        Map<String, SlotDef> inner = new LinkedHashMap<>();
        Map<String, SlotDef> outer = new LinkedHashMap<>();
        if (root.has("slotDefinitions")) {
            JsonObject sd = root.getAsJsonObject("slotDefinitions");
            if (sd.has("innerSlots")) {
                parseSlotMap(sd.getAsJsonObject("innerSlots"), inner);
            }
            if (sd.has("outerSlots")) {
                parseSlotMap(sd.getAsJsonObject("outerSlots"), outer);
            }
        }

        if (!root.has("templates") || !root.get("templates").isJsonObject()) {
            throw new IllegalArgumentException("manifest.json missing 'templates' object");
        }
        JsonObject tObj = root.getAsJsonObject("templates");
        Map<String, TemplateDef> templates = new LinkedHashMap<>();
        Map<String, JsonBlueprint> jsonBps = new LinkedHashMap<>();

        for (String id : tObj.keySet()) {
            JsonObject to = tObj.getAsJsonObject(id);
            String format = getStr(to, "format", "nbt");
            String category = getStr(to, "category", id.contains("/") ? id.substring(0, id.indexOf('/')) : "misc");
            int[] sz = readInt3(to, "size", new int[]{16, 12, 16});
            int groundY = getInt(to, "groundY", 0);
            String slotId = getStr(to, "slotId", "");
            int tier = getInt(to, "tier", 0);

            List<TileRef> tiles = new ArrayList<>();
            if (to.has("tiles") && to.get("tiles").isJsonArray()) {
                for (JsonElement te : to.getAsJsonArray("tiles")) {
                    JsonObject tio = te.getAsJsonObject();
                    String file = getStr(tio, "file", "");
                    if (file.isBlank()) {
                        throw new IllegalArgumentException("Template '" + id + "' tile missing 'file'");
                    }
                    int[] off = readInt3(tio, "offset", new int[]{0, 0, 0});
                    int[] tsz = readInt3(tio, "size", sz);
                    tiles.add(new TileRef(file, off[0], off[1], off[2], tsz[0], tsz[1], tsz[2]));
                }
            }

            List<SocketDef> sockets = new ArrayList<>();
            if (to.has("sockets") && to.get("sockets").isJsonArray()) {
                for (JsonElement se : to.getAsJsonArray("sockets")) {
                    JsonObject so = se.getAsJsonObject();
                    int[] pos = readInt3(so, "pos", new int[]{0, 0, 0});
                    int[] ssz = readInt2(so, "size", new int[]{3, 3});
                    sockets.add(new SocketDef(
                            getStr(so, "name", "socket"),
                            getStr(so, "face", "south"),
                            pos[0], pos[1], pos[2],
                            ssz[0], ssz[1],
                            getStr(so, "socketType", "road")
                    ));
                }
            }

            templates.put(id, new TemplateDef(
                    id, format, category, sz[0], sz[1], sz[2], groundY, slotId, tier,
                    List.copyOf(tiles), List.copyOf(sockets)
            ));

            if ("json".equalsIgnoreCase(format)) {
                if (tiles.isEmpty()) {
                    throw new IllegalArgumentException("JSON blueprint '" + id + "' has no tile file");
                }
                Path jPath = bpRoot.resolve(tiles.get(0).file());
                jsonBps.put(id, parseJsonBlueprint(id, jPath));
            }
        }

        // Also scan blueprints/json/*.json for standalone hot-dropped JSON blueprints
        Path jsonDir = bpRoot.resolve("json");
        if (Files.isDirectory(jsonDir)) {
            try (var stream = Files.list(jsonDir)) {
                for (Path p : stream.toList()) {
                    if (!p.getFileName().toString().endsWith(".json")) continue;
                    String fn = p.getFileName().toString();
                    String stem = fn.substring(0, fn.length() - 5);
                    String autoId = "json/" + stem;
                    if (!jsonBps.containsKey(autoId)) {
                        JsonBlueprint jbp = parseJsonBlueprint(autoId, p);
                        jsonBps.put(autoId, jbp);
                        if (!templates.containsKey(autoId)) {
                            templates.put(autoId, new TemplateDef(
                                    autoId, "json", "custom",
                                    jbp.sizeX(), jbp.sizeY(), jbp.sizeZ(), jbp.groundY(),
                                    "", 1,
                                    List.of(new TileRef("json/" + fn, 0, 0, 0, jbp.sizeX(), jbp.sizeY(), jbp.sizeZ())),
                                    List.of()
                            ));
                        }
                    }
                }
            }
        }

        return new Catalog(
                schemaVersion,
                Collections.unmodifiableMap(inner),
                Collections.unmodifiableMap(outer),
                Collections.unmodifiableMap(templates),
                Collections.unmodifiableMap(jsonBps),
                bpRoot
        );
    }

    public static JsonBlueprint parseJsonBlueprint(String defaultId, Path path) throws IOException {
        if (!Files.exists(path)) {
            throw new IOException("Missing JSON blueprint: " + path);
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("JSON blueprint must be an object: " + path.getFileName());
        }
        JsonObject o = el.getAsJsonObject();
        String id = getStr(o, "id", defaultId);
        int[] sz = readInt3(o, "size", null);
        if (sz == null || sz[0] <= 0 || sz[1] <= 0 || sz[2] <= 0) {
            throw new IllegalArgumentException("JSON blueprint missing valid 'size': " + id);
        }
        int groundY = getInt(o, "groundY", 0);

        Map<String, String> palette = new LinkedHashMap<>();
        if (o.has("palette") && o.get("palette").isJsonObject()) {
            JsonObject po = o.getAsJsonObject("palette");
            for (String k : po.keySet()) {
                palette.put(k, po.get(k).getAsString());
            }
        }

        List<JsonVoxel> voxels = new ArrayList<>();
        if (o.has("boxes") && o.get("boxes").isJsonArray()) {
            for (JsonElement be : o.getAsJsonArray("boxes")) {
                JsonObject bo = be.getAsJsonObject();
                int[] mn = readInt3(bo, "min", null);
                int[] mx = readInt3(bo, "max", null);
                String key = getStr(bo, "block", "");
                if (mn == null || mx == null || key.isBlank()) {
                    throw new IllegalArgumentException("Invalid box in JSON blueprint: " + id);
                }
                String blockSpec = palette.getOrDefault(key, key);
                int x0 = Math.min(mn[0], mx[0]);
                int x1 = Math.max(mn[0], mx[0]);
                int y0 = Math.min(mn[1], mx[1]);
                int y1 = Math.max(mn[1], mx[1]);
                int z0 = Math.min(mn[2], mx[2]);
                int z1 = Math.max(mn[2], mx[2]);
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        for (int x = x0; x <= x1; x++) {
                            voxels.add(new JsonVoxel(x, y, z, blockSpec));
                        }
                    }
                }
            }
        }
        if (o.has("voxels") && o.get("voxels").isJsonArray()) {
            for (JsonElement ve : o.getAsJsonArray("voxels")) {
                JsonObject vo = ve.getAsJsonObject();
                int vx = getInt(vo, "x", 0);
                int vy = getInt(vo, "y", 0);
                int vz = getInt(vo, "z", 0);
                String key = getStr(vo, "block", "");
                if (!key.isBlank()) {
                    voxels.add(new JsonVoxel(vx, vy, vz, palette.getOrDefault(key, key)));
                }
            }
        }
        return new JsonBlueprint(id, sz[0], sz[1], sz[2], groundY, List.copyOf(voxels));
    }

    private static void parseSlotMap(JsonObject obj, Map<String, SlotDef> out) {
        for (String slotId : obj.keySet()) {
            JsonObject so = obj.getAsJsonObject(slotId);
            String label = getStr(so, "label", slotId);
            int startTier = getInt(so, "startTier", 0);
            int maxTier = getInt(so, "maxTier", 5);
            int[] fp = readInt2(so, "maxFootprintXZ", new int[]{24, 24});
            String roadFace = getStr(so, "roadFace", "south");
            Map<Integer, String> byTier = new LinkedHashMap<>();
            if (so.has("templatesByTier") && so.get("templatesByTier").isJsonObject()) {
                JsonObject tbo = so.getAsJsonObject("templatesByTier");
                for (String tk : tbo.keySet()) {
                    byTier.put(Integer.parseInt(tk), tbo.get(tk).getAsString());
                }
            }
            out.put(slotId, new SlotDef(slotId, label, startTier, maxTier, fp[0], fp[1], roadFace, Collections.unmodifiableMap(byTier)));
        }
    }

    public static Catalog minimalDefaults() {
        Map<String, SlotDef> inner = new LinkedHashMap<>();
        inner.put("command_hub", new SlotDef("command_hub", "指揮中樞", 0, 5, 45, 39, "south", Map.of(0, "base/command_hub_t0", 1, "base/command_hub_t1", 5, "base/command_hub_t5")));
        inner.put("arms_logistics", new SlotDef("arms_logistics", "軍械軍需作坊", 0, 5, 37, 24, "north", Map.of(0, "base/arms_logistics_t0", 1, "base/arms_logistics_t1")));
        inner.put("reactor_plant", new SlotDef("reactor_plant", "能源反應爐電廠", 0, 5, 61, 34, "south", Map.of(0, "base/reactor_plant_t0", 1, "base/reactor_plant_t1")));
        inner.put("ae2_logistics_center", new SlotDef("ae2_logistics_center", "AE2 物流科技中心", 0, 5, 59, 43, "south", Map.of(0, "base/ae2_logistics_center_t0", 1, "base/ae2_logistics_center_t1")));
        inner.put("airpad_radar", new SlotDef("airpad_radar", "載具機庫停機坪", 0, 5, 58, 35, "north", Map.of(0, "base/airpad_radar_t0", 1, "base/airpad_radar_t1")));
        inner.put("field_hospital", new SlotDef("field_hospital", "戰地醫院義體中心", 0, 5, 57, 41, "north", Map.of(0, "base/field_hospital_t0", 1, "base/field_hospital_t1")));
        inner.put("barracks_quarters", new SlotDef("barracks_quarters", "兵營守備隊駐地", 0, 5, 57, 47, "north", Map.of(0, "base/barracks_quarters_t0", 1, "base/barracks_quarters_t1")));

        Map<String, SlotDef> outer = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            String sid = "S" + i;
            outer.put(sid, new SlotDef(sid, sid, 1, 5, 23, 23, i < 4 ? "south" : "north", Map.of(1, "pads/decor_fuel_tank_farm_t1")));
        }

        Map<String, TemplateDef> templates = new LinkedHashMap<>();
        templates.put("base/command_hub_t0", new TemplateDef("base/command_hub_t0", "nbt", "base", 11, 6, 11, 0, "command_hub", 0, List.of(), List.of()));
        templates.put("base/command_hub_t1", new TemplateDef("base/command_hub_t1", "nbt", "base", 21, 27, 22, 14, "command_hub", 1, List.of(), List.of()));
        templates.put("base/command_hub_t5", new TemplateDef("base/command_hub_t5", "nbt", "base", 45, 50, 39, 14, "command_hub", 5, List.of(), List.of()));
        templates.put("base/corner_bastion_t1", new TemplateDef("base/corner_bastion_t1", "nbt", "base", 21, 11, 21, 0, "", 1, List.of(), List.of()));
        templates.put("base/gate_north_t1", new TemplateDef("base/gate_north_t1", "nbt", "base", 27, 12, 17, 0, "", 1, List.of(), List.of()));
        templates.put("base/gate_south_t1", new TemplateDef("base/gate_south_t1", "nbt", "base", 27, 12, 17, 0, "", 1, List.of(), List.of()));
        templates.put("base/gate_east_t1", new TemplateDef("base/gate_east_t1", "nbt", "base", 17, 12, 27, 0, "", 1, List.of(), List.of()));
        templates.put("base/gate_west_t1", new TemplateDef("base/gate_west_t1", "nbt", "base", 17, 12, 27, 0, "", 1, List.of(), List.of()));
        templates.put("outposts/friendly_universal_t1", new TemplateDef("outposts/friendly_universal_t1", "nbt", "outposts", 49, 14, 49, 0, "", 1, List.of(), List.of()));
        templates.put("outposts/enemy_universal_t1", new TemplateDef("outposts/enemy_universal_t1", "nbt", "outposts", 49, 14, 49, 0, "", 1, List.of(), List.of()));
        templates.put("citadel/enemy_citadel_v2", new TemplateDef("citadel/enemy_citadel_v2", "nbt", "citadel", 79, 48, 79, 0, "", 5, List.of(), List.of()));
        templates.put("parts/hq_sea_carrier", new TemplateDef("parts/hq_sea_carrier", "nbt", "parts", 29, 14, 29, 0, "", 1, List.of(), List.of()));
        templates.put("pads/decor_fuel_tank_farm_t1", new TemplateDef("pads/decor_fuel_tank_farm_t1", "nbt", "pads", 23, 14, 23, 0, "", 1, List.of(), List.of()));
        templates.put("json/sea_pier_dock", new TemplateDef("json/sea_pier_dock", "json", "parts", 15, 7, 15, 1, "", 1, List.of(), List.of()));

        return new Catalog(2, Collections.unmodifiableMap(inner), Collections.unmodifiableMap(outer), Collections.unmodifiableMap(templates), Map.of(), null);
    }

    private static String getStr(JsonObject o, String k, String fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string for key '" + k + "'");
        }
        return el.getAsString();
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected int for key '" + k + "'");
        }
        return el.getAsInt();
    }

    private static int[] readInt3(JsonObject o, String k, int[] fb) {
        if (!o.has(k)) return fb;
        JsonArray arr = o.getAsJsonArray(k);
        if (arr.size() < 3) throw new IllegalArgumentException("Expected 3 ints for '" + k + "'");
        return new int[]{arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt()};
    }

    private static int[] readInt2(JsonObject o, String k, int[] fb) {
        if (!o.has(k)) return fb;
        JsonArray arr = o.getAsJsonArray(k);
        if (arr.size() < 2) throw new IllegalArgumentException("Expected 2 ints for '" + k + "'");
        return new int[]{arr.get(0).getAsInt(), arr.get(1).getAsInt()};
    }
}
