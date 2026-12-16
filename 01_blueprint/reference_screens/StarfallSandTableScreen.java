package com.starfall.bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import com.starfall.bridge.StarfallHoloNetwork.SandTableActionPayload;
import com.starfall.bridge.StarfallHoloNetwork.SyncContourGridPayload;
import com.starfall.bridge.StarfallHoloNetwork.SyncSandTableStatePayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.neoforged.neoforge.network.PacketDistributor;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * S02 3x3 Chiral Sky-Beam Strategic Sand Table (StarfallSandTableScreen).
 *
 * <p>Preserves all public network hooks (applyContourGrid, applySandTableState, clearClientCaches)
 * and constructor (BlockPos pos, String snapshotJson), while upgrading visuals to CHIRAL-ECHO:
 * zero closed outer box (<= 604 x 322), zero menu blur, vertical Chiral sky-beams over the 80x80
 * contour terrain (HQ Gold, Friendly Holo-Blue, Green-Marked ■Mining Teal-Green, Enemy Citadel Tar-Red),
 * 3D highway Lv1->Lv3 widening, Phase 0 free rerolls, and 4 global strategic technologies.
 */
public final class StarfallSandTableScreen extends Screen {
    private static final String[] DIFFS = {"relaxed", "standard", "nightmare", "apocalypse"};
    private static final String[] DIFF_LABELS = {"休閒", "標準", "噩夢", "天啟"};
    private static final int[] CREW_PRESETS = {0, 4, 8, 12};

    private static volatile SyncContourGridPayload cachedContour = null;
    private static volatile int cachedContourEpoch = -1;
    private static volatile int[] decodedHeights = null;
    private static volatile byte[] decodedKinds = null;
    private static volatile SyncSandTableStatePayload cachedSandTable = null;

    private record HitButton(int x, int y, int w, int h, String label, int accent, boolean enabled, Runnable action) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    private final BlockPos terminalPos;
    private final List<HitButton> strandButtons = new ArrayList<>();
    private final List<HitButton> tabButtons = new ArrayList<>();

    private int phase = 0;
    private String scale = "standard";
    private String difficulty = "standard";
    private String hqMode = "plains";
    private int hqX = 0;
    private int hqY = 64;
    private int hqZ = 0;
    private int citX = 900;
    private int citZ = 0;
    private String lockHolderName = "";
    private int cooldownTicksLeft = 0;
    private long lastSyncMs = 0L;

    private boolean victoryAchieved = false;
    private int hqLevel = 1;
    private int outpostCount = 0;
    private int citadelShields = 4;
    private boolean citadelBarrierDown = false;
    private String convoyMode = "armed_escort";
    private int ambientCrewCap = 8;
    private boolean pvpFf = false;
    private long copper = 0L;
    private int mffsLv = 0;
    private int powerLv = 1;
    private int turretLv = 1;
    private int ae2Lv = 0;
    private int icbmCooldownSec = 0;
    private final Set<String> unlockedTechs = new HashSet<>();

    private final List<RadarNode> radarNodes = new ArrayList<>();
    private final List<RadarEdge> radarEdges = new ArrayList<>();
    private final List<RadarRoundabout> radarRoundabouts = new ArrayList<>();
    private final List<RadarPoi> radarPois = new ArrayList<>();
    private final List<int[]> damagedCoords = new ArrayList<>();
    private final List<String> damagedSites = new ArrayList<>();
    private final List<RadarSpur> radarSpurs = new ArrayList<>();
    private final List<RadarConvoy> radarConvoys = new ArrayList<>();

    private int activeTab = 0; // 0=Radar & Highway Widen, 1=Global Techs (4), 2=Convoy & Campaign Ops
    private String selectedEdgeKey = "";
    private String selectedEdgeLane = "";
    private int selectedEdgeLv = 1;
    private int selectedEdgeHp = 100;
    private boolean selectedEdgeSevered = false;
    private String selectedNodeCode = "";
    private String inspectedCoordsText = "";

    private static final class RadarNode {
        final String code, name, lane, owner, terrainMode;
        final boolean isMining, ruinLv0;
        final int idx, x, y, z, tier, mainLv, crateTier;

        RadarNode(int idx, String code, String name, String lane, boolean isMining, int crateTier,
                  int x, int y, int z, String terrainMode, String owner, int tier, int mainLv, boolean ruinLv0) {
            this.idx = idx;
            this.code = code;
            this.name = name;
            this.lane = lane;
            this.isMining = isMining;
            this.crateTier = crateTier;
            this.x = x;
            this.y = y;
            this.z = z;
            this.terrainMode = terrainMode;
            this.owner = owner;
            this.tier = tier;
            this.mainLv = mainLv;
            this.ruinLv0 = ruinLv0;
        }
    }

    private static final class RadarEdge {
        final String key, a, b, lane;
        final int lv, hp;
        final boolean severed, hasBridge, hasTunnel;
        final List<int[]> pts;

        RadarEdge(String key, String a, String b, String lane, int lv, int hp, boolean severed,
                  boolean hasBridge, boolean hasTunnel, List<int[]> pts) {
            this.key = key;
            this.a = a;
            this.b = b;
            this.lane = lane;
            this.lv = lv;
            this.hp = hp;
            this.severed = severed;
            this.hasBridge = hasBridge;
            this.hasTunnel = hasTunnel;
            this.pts = pts;
        }
    }

    private record RadarRoundabout(String id, int x, int z, int radius) {
    }

    private record RadarPoi(String id, String kind, int x, int z, boolean cleared) {
    }

    private record RadarSpur(String id, String owner, int progress, List<int[]> pts) {
    }

    private record RadarConvoy(String id, String state, int x, int z) {
    }

    public StarfallSandTableScreen(BlockPos pos, String snapshotJson) {
        super(Component.literal("3×3 開羅爾立體光束戰略沙盤"));
        this.terminalPos = pos == null ? BlockPos.ZERO : pos;
        parseSnapshot(snapshotJson);
        applyCachedSandTableFields();
        if (activeTab == 0 && "highway_widen".equalsIgnoreCase(extractTabHint(snapshotJson)) && selectedEdgeKey.isEmpty() && !radarEdges.isEmpty()) {
            RadarEdge first = radarEdges.get(0);
            selectedEdgeKey = first.key;
            selectedEdgeLane = first.lane;
            selectedEdgeLv = first.lv;
            selectedEdgeHp = first.hp;
            selectedEdgeSevered = first.severed;
        }
    }

    private static String extractTabHint(String json) {
        try {
            if (json != null && !json.isEmpty()) {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("tab") && !obj.get("tab").isJsonNull()) return obj.get("tab").getAsString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static void applyContourGrid(SyncContourGridPayload payload) {
        if (payload == null) return;
        cachedContour = payload;
        if (payload.campaignEpoch() != cachedContourEpoch || decodedHeights == null) {
            cachedContourEpoch = payload.campaignEpoch();
            decodeContourPayload(payload);
        }
    }

    public static void applySandTableState(SyncSandTableStatePayload payload) {
        if (payload == null) return;
        cachedSandTable = payload;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.screen instanceof StarfallSandTableScreen screen) {
            mc.execute(screen::applyCachedSandTableFields);
        }
    }

    public static void clearClientCaches() {
        cachedContour = null;
        cachedContourEpoch = -1;
        decodedHeights = null;
        decodedKinds = null;
        cachedSandTable = null;
    }

    private static void decodeContourPayload(SyncContourGridPayload p) {
        byte[] gz = p.gzipPayload();
        if (gz == null || gz.length == 0) return;
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            byte[] raw = gis.readAllBytes();
            int gw = Math.max(1, p.width());
            int gh = Math.max(1, p.height());
            int n = gw * gh;
            if (raw.length < 3) return;

            int flags = raw[0] & 0xFF;
            int strideShift = (flags >>> 4) & 0x03;
            int mode = flags & 0x0F;
            int stride = 1 << strideShift;
            int qStep = Math.max(1, raw[1] & 0xFF);
            int sw = (gw + stride - 1) / stride;
            int sh = (gh + stride - 1) / stride;
            int sCount = sw * sh;

            int[] sHeights = new int[sCount];
            byte[] sKinds = new byte[sCount];
            if (mode == 1) {
                if (raw.length < 2 + sCount) return;
                for (int i = 0; i < sCount; i++) {
                    int b = raw[2 + i] & 0xFF;
                    sHeights[i] = p.yMin() + ((b >>> 4) & 0x0F) * qStep;
                    sKinds[i] = (byte) (b & 0x0F);
                }
            } else {
                if (raw.length < 2 + sCount) return;
                for (int i = 0; i < sCount; i++) {
                    sHeights[i] = p.yMin() + (raw[2 + i] & 0xFF) * qStep;
                }
                int nibbleStart = 2 + sCount;
                for (int i = 0; i < sCount; i += 2) {
                    int byteIdx = nibbleStart + (i >> 1);
                    if (byteIdx >= raw.length) break;
                    int packed = raw[byteIdx] & 0xFF;
                    sKinds[i] = (byte) (packed & 0x0F);
                    if (i + 1 < sCount) {
                        sKinds[i + 1] = (byte) ((packed >>> 4) & 0x0F);
                    }
                }
            }

            if (stride == 1 && sw == gw && sh == gh) {
                decodedHeights = sHeights;
                decodedKinds = sKinds;
                return;
            }

            int[] heights = new int[n];
            byte[] kinds = new byte[n];
            for (int gzIdx = 0; gzIdx < gh; gzIdx++) {
                double fz = (double) gzIdx / (double) stride;
                int sz0 = Math.min(sh - 1, (int) Math.floor(fz));
                int sz1 = Math.min(sh - 1, sz0 + 1);
                double tz = fz - sz0;
                int szNear = Math.min(sh - 1, (int) Math.round(fz));
                for (int gxIdx = 0; gxIdx < gw; gxIdx++) {
                    double fx = (double) gxIdx / (double) stride;
                    int sx0 = Math.min(sw - 1, (int) Math.floor(fx));
                    int sx1 = Math.min(sw - 1, sx0 + 1);
                    double tx = fx - sx0;
                    int sxNear = Math.min(sw - 1, (int) Math.round(fx));

                    double h00 = sHeights[sz0 * sw + sx0];
                    double h10 = sHeights[sz0 * sw + sx1];
                    double h01 = sHeights[sz1 * sw + sx0];
                    double h11 = sHeights[sz1 * sw + sx1];
                    double hTop = h00 + (h10 - h00) * tx;
                    double hBot = h01 + (h11 - h01) * tx;
                    heights[gzIdx * gw + gxIdx] = (int) Math.round(hTop + (hBot - hTop) * tz);
                    kinds[gzIdx * gw + sxIdx(gxIdx, gw)] = sKinds[szNear * sw + sxNear];
                }
            }
            decodedHeights = heights;
            decodedKinds = kinds;
        } catch (Throwable ignored) {
        }
    }

    private static int sxIdx(int gx, int gw) {
        return Math.max(0, Math.min(gw - 1, gx));
    }

    private void applyCachedSandTableFields() {
        SyncSandTableStatePayload st = cachedSandTable;
        if (st == null) return;
        this.phase = st.phase();
        this.scale = (st.scale() == null || st.scale().isEmpty()) ? "standard" : st.scale();
        this.difficulty = (st.difficulty() == null || st.difficulty().isEmpty()) ? "standard" : st.difficulty();
        this.hqMode = (st.hqMode() == null || st.hqMode().isEmpty()) ? "plains" : st.hqMode();
        this.hqX = st.hqX();
        this.hqY = st.hqY();
        this.hqZ = st.hqZ();
        this.citX = st.citX();
        this.citZ = st.citZ();
        this.lockHolderName = st.lockHolderName() == null ? "" : st.lockHolderName();
        this.cooldownTicksLeft = Math.max(0, st.cooldownTicksLeft());
        this.lastSyncMs = System.currentTimeMillis();
        parseRadarJson(st.radarJson());
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("campaignStarted")) {
                this.phase = obj.get("campaignStarted").getAsBoolean() ? 1 : 0;
            }
            if (obj.has("victoryAchieved")) victoryAchieved = obj.get("victoryAchieved").getAsBoolean();
            if (obj.has("difficulty") && !obj.get("difficulty").isJsonNull()) difficulty = obj.get("difficulty").getAsString();
            if (obj.has("hqLevel")) hqLevel = Math.max(1, obj.get("hqLevel").getAsInt());
            if (obj.has("outpostCount")) outpostCount = Math.max(0, obj.get("outpostCount").getAsInt());
            if (obj.has("citadelShields")) citadelShields = Math.max(0, obj.get("citadelShields").getAsInt());
            if (obj.has("citadelBarrierDown")) citadelBarrierDown = obj.get("citadelBarrierDown").getAsBoolean();
            if (obj.has("convoyMode") && !obj.get("convoyMode").isJsonNull()) convoyMode = obj.get("convoyMode").getAsString();
            if (obj.has("ambientCrewCap")) ambientCrewCap = obj.get("ambientCrewCap").getAsInt();
            if (obj.has("pvpFf")) pvpFf = obj.get("pvpFf").getAsBoolean();
            if (obj.has("copper")) copper = obj.get("copper").getAsLong();
            if (obj.has("mffsLv")) mffsLv = Math.max(0, obj.get("mffsLv").getAsInt());
            if (obj.has("powerLv")) powerLv = Math.max(1, obj.get("powerLv").getAsInt());
            if (obj.has("turretLv")) turretLv = Math.max(0, obj.get("turretLv").getAsInt());
            if (obj.has("ae2Lv")) ae2Lv = Math.max(0, obj.get("ae2Lv").getAsInt());
            if (obj.has("icbmCooldownSec")) icbmCooldownSec = Math.max(0, obj.get("icbmCooldownSec").getAsInt());
            unlockedTechs.clear();
            if (obj.has("unlockedTechs") && obj.get("unlockedTechs").isJsonArray()) {
                for (JsonElement el : obj.getAsJsonArray("unlockedTechs")) {
                    if (el != null && !el.isJsonNull()) unlockedTechs.add(el.getAsString());
                }
            }
            if (cachedSandTable == null && (obj.has("warfrontNodes") || obj.has("warfrontEdges"))) {
                JsonObject fallbackRadar = new JsonObject();
                if (obj.has("warfrontNodes")) fallbackRadar.add("nodes", obj.get("warfrontNodes"));
                if (obj.has("warfrontEdges")) fallbackRadar.add("edges", obj.get("warfrontEdges"));
                if (obj.has("activeConvoys")) fallbackRadar.add("convoys", obj.get("activeConvoys"));
                parseRadarJson(fallbackRadar.toString());
            }
        } catch (Throwable ignored) {
        }
    }

    private void parseRadarJson(String radarJson) {
        radarNodes.clear();
        radarEdges.clear();
        radarRoundabouts.clear();
        radarPois.clear();
        damagedCoords.clear();
        damagedSites.clear();
        radarSpurs.clear();
        radarConvoys.clear();
        if (radarJson == null || radarJson.isEmpty()) return;
        try {
            JsonObject r = JsonParser.parseString(radarJson).getAsJsonObject();
            if (r.has("nodes") && r.get("nodes").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("nodes")) {
                    if (el == null || !el.isJsonObject()) continue;
                    JsonObject nd = el.getAsJsonObject();
                    radarNodes.add(new RadarNode(
                            getInt(nd, "idx", 0),
                            getStr(nd, "code", "OP"),
                            getStr(nd, "name", "前哨"),
                            getStr(nd, "lane", "center"),
                            nd.has("is_mining") && nd.get("is_mining").getAsBoolean(),
                            getInt(nd, "crate_tier", 1),
                            getInt(nd, "x", 0),
                            getInt(nd, "y", 64),
                            getInt(nd, "z", 0),
                            getStr(nd, "terrain_mode", "plains"),
                            getStr(nd, "owner", "neutral"),
                            getInt(nd, "tier", 1),
                            getInt(nd, "main_lv", 0),
                            nd.has("ruin_lv0") && nd.get("ruin_lv0").getAsBoolean()
                    ));
                }
            }
            if (r.has("edges") && r.get("edges").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("edges")) {
                    if (el == null || !el.isJsonObject()) continue;
                    JsonObject ed = el.getAsJsonObject();
                    List<int[]> pts = new ArrayList<>();
                    if (ed.has("pts") && ed.get("pts").isJsonArray()) {
                        for (JsonElement pel : ed.getAsJsonArray("pts")) {
                            if (pel != null && pel.isJsonArray()) {
                                JsonArray pa = pel.getAsJsonArray();
                                if (pa.size() >= 2) {
                                    pts.add(new int[]{
                                            pa.get(0).getAsInt(),
                                            pa.get(1).getAsInt(),
                                            pa.size() >= 3 ? pa.get(2).getAsInt() : 0
                                    });
                                }
                            }
                        }
                    }
                    String eKey = getStr(ed, "key", "");
                    RadarEdge edgeObj = new RadarEdge(
                            eKey,
                            getStr(ed, "a", ""),
                            getStr(ed, "b", ""),
                            getStr(ed, "lane", "center"),
                            getInt(ed, "lv", 1),
                            getInt(ed, "hp", 100),
                            ed.has("severed") && ed.get("severed").getAsBoolean(),
                            ed.has("has_bridge") && ed.get("has_bridge").getAsBoolean(),
                            ed.has("has_tunnel") && ed.get("has_tunnel").getAsBoolean(),
                            pts
                    );
                    radarEdges.add(edgeObj);
                    if (eKey.equals(selectedEdgeKey)) {
                        selectedEdgeLv = edgeObj.lv;
                        selectedEdgeHp = edgeObj.hp;
                        selectedEdgeSevered = edgeObj.severed;
                        selectedEdgeLane = edgeObj.lane;
                    }
                }
            }
            if (r.has("roundabouts") && r.get("roundabouts").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("roundabouts")) {
                    if (el != null && el.isJsonObject()) {
                        JsonObject rb = el.getAsJsonObject();
                        radarRoundabouts.add(new RadarRoundabout(getStr(rb, "id", "rb"), getInt(rb, "x", 0), getInt(rb, "z", 0), getInt(rb, "radius", 12)));
                    }
                }
            }
            if (r.has("pois") && r.get("pois").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("pois")) {
                    if (el != null && el.isJsonObject()) {
                        JsonObject po = el.getAsJsonObject();
                        radarPois.add(new RadarPoi(getStr(po, "id", "POI"), getStr(po, "kind", "flank_poi"),
                                getInt(po, "x", 0), getInt(po, "z", 0), po.has("cleared") && po.get("cleared").getAsBoolean()));
                    }
                }
            }
            if (r.has("damagedCoords") && r.get("damagedCoords").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("damagedCoords")) {
                    if (el != null && el.isJsonArray() && el.getAsJsonArray().size() >= 3) {
                        JsonArray pa = el.getAsJsonArray();
                        damagedCoords.add(new int[]{pa.get(0).getAsInt(), pa.get(1).getAsInt(), pa.get(2).getAsInt()});
                        damagedSites.add(pa.size() >= 4 ? pa.get(3).getAsString() : "");
                    }
                }
            }
            if (r.has("spurs") && r.get("spurs").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("spurs")) {
                    if (el == null || !el.isJsonObject()) continue;
                    JsonObject sp = el.getAsJsonObject();
                    List<int[]> pts = new ArrayList<>();
                    JsonElement srcPts = (sp.has("samples") && sp.get("samples").isJsonArray() && !sp.getAsJsonArray("samples").isEmpty())
                            ? sp.get("samples") : sp.get("control_pts");
                    if (srcPts != null && srcPts.isJsonArray()) {
                        for (JsonElement pel : srcPts.getAsJsonArray()) {
                            if (pel == null) continue;
                            if (pel.isJsonArray() && pel.getAsJsonArray().size() >= 3) {
                                JsonArray pa = pel.getAsJsonArray();
                                pts.add(new int[]{pa.get(0).getAsInt(), pa.get(2).getAsInt()});
                            } else if (pel.isJsonArray() && pel.getAsJsonArray().size() >= 2) {
                                JsonArray pa = pel.getAsJsonArray();
                                pts.add(new int[]{pa.get(0).getAsInt(), pa.get(1).getAsInt()});
                            } else if (pel.isJsonObject()) {
                                JsonObject po = pel.getAsJsonObject();
                                pts.add(new int[]{getInt(po, "x", 0), getInt(po, "z", 0)});
                            }
                        }
                    }
                    radarSpurs.add(new RadarSpur(getStr(sp, "id", ""), getStr(sp, "owner", ""), getInt(sp, "progress", 0), pts));
                }
            }
            if (r.has("convoys") && r.get("convoys").isJsonArray()) {
                for (JsonElement el : r.getAsJsonArray("convoys")) {
                    if (el != null && el.isJsonObject()) {
                        JsonObject cv = el.getAsJsonObject();
                        radarConvoys.add(new RadarConvoy(getStr(cv, "id", "C"), getStr(cv, "state", "TRANSIT"), getInt(cv, "x", 0), getInt(cv, "z", 0)));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private int fieldW() {
        return StarfallCelesTheme.clampOpenFieldWidth(this.width, 596);
    }

    private int fieldH() {
        return StarfallCelesTheme.clampOpenFieldHeight(this.height, 318);
    }

    private int mapSize(int fh) {
        return Math.min(252, Math.max(156, fh - 52));
    }

    private int liveCooldownTicks() {
        if (cooldownTicksLeft <= 0) return 0;
        long elapsedTicks = Math.max(0L, (System.currentTimeMillis() - lastSyncMs) / 50L);
        return (int) Math.max(0L, cooldownTicksLeft - elapsedTicks);
    }

    private void sendSandTableAction(String action, String arg0, String arg1) {
        playUiClick(1.15F);
        PacketDistributor.sendToServer(new SandTableActionPayload(action, arg0, arg1));
    }

    private void sendTerminalAction(String actionId, String json) {
        playUiClick(1.15F);
        PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                "sand_table", actionId, this.terminalPos, -1, json
        ));
    }

    private void playUiClick(float pitch) {
        if (this.minecraft != null && this.minecraft.getSoundManager() != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch));
        }
    }

    private void rebuildDynamicControls(int fx, int fy, int fw, int fh) {
        strandButtons.clear();
        tabButtons.clear();

        // Top-right ESC close strand
        strandButtons.add(new HitButton(fx + fw - 22, fy + 3, 18, 16, "✕", StarfallCelesTheme.RED, true, this::onClose));

        int ms = mapSize(fh);
        int ctrlX = fx + 8 + ms + 10;
        int ctrlW = Math.max(124, (fx + fw - 8) - ctrlX);
        int gap = 4;
        int halfW = (ctrlW - gap) / 2;

        if (phase == 0) {
            int y = fy + 50;
            strandButtons.add(new HitButton(ctrlX, y, halfW, 19,
                    ("standard".equals(scale) ? "[★標準14-18]" : "[標準14-18]"),
                    "standard".equals(scale) ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true,
                    () -> sendSandTableAction("set_scale", "standard", "")));
            strandButtons.add(new HitButton(ctrlX + halfW + gap, y, halfW, 19,
                    ("full".equals(scale) ? "[★全圖20-26]" : "[全圖20-26]"),
                    "full".equals(scale) ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true,
                    () -> sendSandTableAction("set_scale", "full", "")));
            y += 30;

            for (int i = 0; i < DIFFS.length; i++) {
                final String dId = DIFFS[i];
                boolean cur = dId.equals(difficulty);
                int bx = ctrlX + (i % 2) * (halfW + gap);
                int by = y + (i / 2) * 21;
                strandButtons.add(new HitButton(bx, by, halfW, 18,
                        "[" + (cur ? "★" : "") + DIFF_LABELS[i] + "]",
                        cur ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, true,
                        () -> sendSandTableAction("set_diff", dId, "")));
            }
            y += 50;

            strandButtons.add(new HitButton(ctrlX, y, ctrlW, 19,
                    StarfallUiContent.text("sand_table.btn_reroll_t1", "↻ T1 換敵主堡方向 (免費)"),
                    StarfallCelesTheme.CYAN_INFO, true, () -> sendSandTableAction("reroll_t1", "", "")));
            y += 22;
            strandButtons.add(new HitButton(ctrlX, y, ctrlW, 19,
                    StarfallUiContent.text("sand_table.btn_reroll_t2", "↻ T2 重刷哨站點與路線 (免費)"),
                    StarfallCelesTheme.CYAN_INFO, true, () -> sendSandTableAction("reroll_t2", "", "")));
            y += 22;
            strandButtons.add(new HitButton(ctrlX, y, ctrlW, 19,
                    StarfallUiContent.text("sand_table.btn_reroll_t3", "↻ T3 刷新地圖 (Chunky熱搬遷)"),
                    StarfallCelesTheme.ACCENT_2, true, () -> sendSandTableAction("reroll_t3", "", "")));

            strandButtons.add(new HitButton(ctrlX, fy + fh - 32, ctrlW, 22,
                    StarfallUiContent.text("sand_table.btn_confirm_phase1", "▶ 確認開戰 (啟動 Phase 1)"),
                    StarfallCelesTheme.ACCENT, true, () -> {
                sendSandTableAction("confirm_phase1", "", "");
                this.onClose();
            }));
            return;
        }

        // Phase 1 Right-Column Strand Tabs (keeps 80x80 Sky-Beam Contour Map visible at ALL times!)
        String[] tLabels = {"1. 公路拓寬", "2. 戰略科技", "3. 車隊運維"};
        int tabW = (ctrlW - gap * 2) / 3;
        for (int i = 0; i < 3; i++) {
            final int ti = i;
            tabButtons.add(new HitButton(ctrlX + i * (tabW + gap), fy + 25, tabW, 16,
                    tLabels[i], StarfallCelesTheme.ACCENT, true, () -> {
                playUiClick(1.25F);
                this.activeTab = ti;
            }));
        }

        if (activeTab == 0) {
            int btnY = fy + 124;
            boolean hasEdge = !selectedEdgeKey.isEmpty();
            String widenLbl = !hasEdge ? "請先點擊左側沙盤道路線段"
                    : (selectedEdgeLv >= 3 ? "路段已滿階 (Lv3 雙向高速路)" : ("▲ 3D 拓寬路段 Lv" + selectedEdgeLv + "→Lv" + (selectedEdgeLv + 1)));
            strandButtons.add(new HitButton(ctrlX, btnY, ctrlW, 21, widenLbl,
                    StarfallCelesTheme.ACCENT, hasEdge && selectedEdgeLv < 3,
                    () -> sendSandTableAction("widen_edge", selectedEdgeKey, "")));
            btnY += 25;

            strandButtons.add(new HitButton(ctrlX, btnY, ctrlW, 21,
                    hasEdge ? ("▲ 整條戰線批次拓寬 (" + selectedEdgeLane + ")") : "整條戰線批次拓寬",
                    StarfallCelesTheme.GREEN, hasEdge,
                    () -> sendSandTableAction("widen_lane", selectedEdgeLane, "")));
            btnY += 25;

            strandButtons.add(new HitButton(ctrlX, btnY, ctrlW, 20, "檢視路段破損報修座標",
                    StarfallCelesTheme.ACCENT_2, hasEdge, () -> {
                updateInspectedCoordsText();
                sendSandTableAction("inspect_damaged", selectedEdgeKey, "");
            }));
            btnY += 24;

            strandButtons.add(new HitButton(ctrlX, btnY, ctrlW, 20,
                    selectedNodeCode.isEmpty() ? "點擊沙盤據點可投射 3D 光束" : ("⌖ 投射據點 3D 光束 (" + selectedNodeCode + ")"),
                    StarfallCelesTheme.CYAN_INFO, !selectedNodeCode.isEmpty(),
                    () -> sendSandTableAction("ping_node", selectedNodeCode, "")));
        } else if (activeTab == 1) {
            String[] techIds = {"tech_corridor", "tech_mech_bay", "tech_armor_plate", "tech_icbm_link"};
            String[] techNames = {
                    "I. 180m 戰術走廊擴展",
                    "II. 強化裝甲城門結構",
                    "III. 無限耐久插板工藝",
                    "IV. 終極要塞彈道鏈路"
            };
            int y = fy + 58;
            for (int i = 0; i < techIds.length; i++) {
                final String tid = techIds[i];
                boolean done = unlockedTechs.contains(tid);
                strandButtons.add(new HitButton(ctrlX, y + i * 28, ctrlW, 23,
                        (done ? "✔ " : "▶ ") + techNames[i],
                        done ? StarfallCelesTheme.GREEN : StarfallCelesTheme.ACCENT, !done,
                        () -> sendTerminalAction("unlock_tech", "{\"techId\":\"" + tid + "\"}")));
            }
        } else {
            int y = fy + 58;
            String convoyLbl = "AI車隊: " + ("armed_escort".equals(convoyMode) ? "武裝護衛押運" : "背景直達模式");
            strandButtons.add(new HitButton(ctrlX, y, ctrlW, 22, convoyLbl, StarfallCelesTheme.GREEN, true, () -> {
                this.convoyMode = "armed_escort".equals(this.convoyMode) ? "background_direct" : "armed_escort";
                sendTerminalAction("set_convoy_mode", "{\"mode\":\"" + this.convoyMode + "\"}");
            }));
            y += 27;

            int cBtnW = (ctrlW - 3 * 3) / 4;
            for (int i = 0; i < CREW_PRESETS.length; i++) {
                final int cnt = CREW_PRESETS[i];
                boolean cur = ambientCrewCap == cnt;
                strandButtons.add(new HitButton(ctrlX + i * (cBtnW + 3), y, cBtnW, 20,
                        "[" + (cur ? "●" : "") + cnt + "人]",
                        cur ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true, () -> {
                    this.ambientCrewCap = cnt;
                    sendTerminalAction("set_ambient_crew", "{\"count\":" + cnt + "}");
                }));
            }
            y += 26;

            strandButtons.add(new HitButton(ctrlX, y, ctrlW, 21,
                    "PvP 友軍誤傷: " + (pvpFf ? "開啟" : "禁止 (FF OFF)"),
                    pvpFf ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO, true, () -> {
                this.pvpFf = !this.pvpFf;
                sendTerminalAction("toggle_pvp_ff", "{\"enabled\":" + this.pvpFf + "}");
            }));
            y += 27;

            if (victoryAchieved) {
                strandButtons.add(new HitButton(ctrlX, y, halfW, 22, "無盡血月防衛", StarfallCelesTheme.RED, true, () -> {
                    sendTerminalAction("lv5_endgame", "{}");
                    this.onClose();
                }));
                strandButtons.add(new HitButton(ctrlX + halfW + gap, y, halfW, 22, "熱搬遷+3600m", StarfallCelesTheme.ACCENT, true, () -> {
                    sendTerminalAction("next_zone_3600", "{}");
                    this.onClose();
                }));
            } else {
                boolean canIcbm = hqLevel >= 5 && citadelBarrierDown && citadelShields <= 0 && icbmCooldownSec <= 0;
                String icbmText = icbmCooldownSec > 0 ? ("Path B 核彈冷卻 " + icbmCooldownSec + "s") : "☢ Path B 洲際核彈鏈路";
                strandButtons.add(new HitButton(ctrlX, y, ctrlW, 22, icbmText, StarfallCelesTheme.RED, canIcbm, () -> {
                    PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                            "citadel_icbm", "launch_icbm", this.terminalPos, -1, "{}"
                    ));
                    this.onClose();
                }));
            }
        }
    }

    private void updateInspectedCoordsText() {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < damagedCoords.size() && shown < 3; i++) {
            String site = i < damagedSites.size() ? damagedSites.get(i) : "";
            if (selectedEdgeKey.isEmpty() || site.isEmpty() || site.equals(selectedEdgeKey) || site.equals("edge:" + selectedEdgeKey)) {
                int[] c = damagedCoords.get(i);
                if (sb.length() > 0) sb.append(" ");
                sb.append("(").append(c[0]).append(",").append(c[1]).append(",").append(c[2]).append(")");
                shown++;
            }
        }
        inspectedCoordsText = sb.length() > 0 ? sb.toString() : "此路段完好無損";
    }

    private double[] computeWorldBounds() {
        SyncContourGridPayload c = cachedContour;
        if (c != null && c.step() > 0) {
            double x0 = c.x0();
            double z0 = c.z0();
            return new double[]{x0, z0, x0 + c.width() * c.step(), z0 + c.height() * c.step()};
        }
        double minX = Math.min(hqX, citX) - 220;
        double maxX = Math.max(hqX, citX) + 220;
        double minZ = Math.min(hqZ, citZ) - 220;
        double maxZ = Math.max(hqZ, citZ) + 220;
        for (RadarNode nd : radarNodes) {
            minX = Math.min(minX, nd.x - 120);
            maxX = Math.max(maxX, nd.x + 120);
            minZ = Math.min(minZ, nd.z - 120);
            maxZ = Math.max(maxZ, nd.z + 120);
        }
        double span = Math.max(400.0, Math.max(maxX - minX, maxZ - minZ));
        double cx = (minX + maxX) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        return new double[]{cx - span * 0.5, cz - span * 0.5, cx + span * 0.5, cz + span * 0.5};
    }

    private int[] worldToMap(double wx, double wz, int mapX, int mapY, int mapSize, double[] bounds) {
        double rx = (wx - bounds[0]) / Math.max(1.0, bounds[2] - bounds[0]);
        double rz = (wz - bounds[1]) / Math.max(1.0, bounds[3] - bounds[1]);
        int mx = mapX + (int) Math.round(Math.max(0.03, Math.min(0.97, rx)) * mapSize);
        int my = mapY + (int) Math.round(Math.max(0.05, Math.min(0.96, rz)) * mapSize);
        return new int[]{mx, my};
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 1) {
            playUiClick(0.95F);
            this.onClose();
            return true;
        }
        if (button == 0) {
            int fw = fieldW();
            int fh = fieldH();
            int fx = (this.width - fw) / 2;
            int fy = (this.height - fh) / 2;
            rebuildDynamicControls(fx, fy, fw, fh);

            for (HitButton tb : tabButtons) {
                if (tb.contains(mouseX, mouseY) && tb.enabled()) {
                    tb.action().run();
                    return true;
                }
            }
            for (HitButton sb : strandButtons) {
                if (sb.contains(mouseX, mouseY)) {
                    if (sb.enabled() && sb.action() != null) {
                        sb.action().run();
                    } else {
                        playUiClick(0.75F);
                    }
                    return true;
                }
            }

            int mapX = fx + 8;
            int mapY = fy + 28;
            int ms = mapSize(fh);
            if (mouseX >= mapX && mouseX <= mapX + ms && mouseY >= mapY && mouseY <= mapY + ms) {
                double[] bounds = computeWorldBounds();
                RadarNode hitNode = null;
                double bestNodeD = 81.0;
                for (RadarNode nd : radarNodes) {
                    int[] mp = worldToMap(nd.x, nd.z, mapX, mapY, ms, bounds);
                    double d2 = (mouseX - mp[0]) * (mouseX - mp[0]) + (mouseY - mp[1]) * (mouseY - mp[1]);
                    if (d2 < bestNodeD) {
                        bestNodeD = d2;
                        hitNode = nd;
                    }
                }
                if (hitNode != null) {
                    selectedNodeCode = hitNode.code;
                }

                RadarEdge hitEdge = null;
                double bestEdgeD = 121.0;
                for (RadarEdge ed : radarEdges) {
                    for (int i = 0; i + 1 < ed.pts.size(); i++) {
                        int[] p0 = worldToMap(ed.pts.get(i)[0], ed.pts.get(i)[1], mapX, mapY, ms, bounds);
                        int[] p1 = worldToMap(ed.pts.get(i + 1)[0], ed.pts.get(i + 1)[1], mapX, mapY, ms, bounds);
                        double d2 = pointToSegDistSq(mouseX, mouseY, p0[0], p0[1], p1[0], p1[1]);
                        if (d2 < bestEdgeD) {
                            bestEdgeD = d2;
                            hitEdge = ed;
                        }
                    }
                }
                if (hitEdge != null) {
                    selectedEdgeKey = hitEdge.key;
                    selectedEdgeLane = hitEdge.lane;
                    selectedEdgeLv = hitEdge.lv;
                    selectedEdgeHp = hitEdge.hp;
                    selectedEdgeSevered = hitEdge.severed;
                    inspectedCoordsText = "";
                }
                if (hitNode != null || hitEdge != null) {
                    playUiClick(1.2F);
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private static double pointToSegDistSq(double px, double py, double x1, double y1, double x2, double y2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double lenSq = dx * dx + dy * dy;
        if (lenSq < 0.001) return (px - x1) * (px - x1) + (py - y1) * (py - y1);
        double t = Math.max(0.0, Math.min(1.0, ((px - x1) * dx + (py - y1) * dy) / lenSq));
        double projX = x1 + t * dx;
        double projY = y1 + t * dy;
        return (px - projX) * (px - projX) + (py - projY) * (py - projY);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 Gaussian menu blur
    }

    @Override
    public void render(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        StarfallCelesTheme.applyFromUiContent();
        int fw = fieldW();
        int fh = fieldH();
        int fx = (this.width - fw) / 2;
        int fy = (this.height - fh) / 2;
        rebuildDynamicControls(fx, fy, fw, fh);

        gfx.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        String hdr = (phase == 0)
                ? StarfallUiContent.text("sand_table.header_phase0", "3×3 開羅爾光束沙盤 — Phase 0 地形偵察與開戰部署")
                : StarfallUiContent.text("sand_table.header_phase1", "3×3 開羅爾光束沙盤 — 等高線光柱・3D公路拓寬・戰略科技");
        long vault = copper > 0 ? copper : StarfallHudClient.getTeamCopper();
        StarfallCelesTheme.drawChiralSpatialField(
                gfx, this.font,
                fx, fy, fw, fh,
                "S02", hdr,
                "統一金庫 " + StarfallHudClient.formatCoins(vault),
                StarfallCelesTheme.ACCENT, false
        );

        int mapX = fx + 8;
        int mapY = fy + 28;
        int ms = mapSize(fh);
        renderContourAndSkyBeams(gfx, mapX, mapY, ms);
        renderRightStreamInfo(gfx, fx, fy, fw, fh, mapX + ms + 10);

        for (int i = 0; i < tabButtons.size(); i++) {
            HitButton tb = tabButtons.get(i);
            StarfallCelesTheme.drawStrandTab(gfx, this.font, tb.x(), tb.y(), tb.w(), tb.h(),
                    tb.label(), tb.accent(), i == activeTab, tb.contains(mouseX, mouseY));
        }
        for (HitButton sb : strandButtons) {
            StarfallCelesTheme.drawStrandButton(gfx, this.font, sb.x(), sb.y(), sb.w(), sb.h(),
                    sb.label(), sb.accent(), sb.contains(mouseX, mouseY), sb.enabled());
        }

        super.render(gfx, mouseX, mouseY, partialTick);
    }

    private void renderContourAndSkyBeams(GuiGraphics gfx, int mapX, int mapY, int mapSize) {
        gfx.fill(mapX, mapY, mapX + mapSize, mapY + mapSize, 0xD805101A);

        SyncContourGridPayload c = cachedContour;
        int[] hGrid = decodedHeights;
        byte[] kGrid = decodedKinds;
        if (c != null && hGrid != null && kGrid != null && c.width() == 80 && c.height() == 80) {
            int gw = 80;
            int gh = 80;
            int ySpan = Math.max(16, c.yMax() - c.yMin());
            for (int gz = 0; gz < gh; gz++) {
                int py0 = mapY + (gz * mapSize) / gh;
                int py1 = mapY + ((gz + 1) * mapSize) / gh;
                for (int gx = 0; gx < gw; gx++) {
                    int px0 = mapX + (gx * mapSize) / gw;
                    int px1 = mapX + ((gx + 1) * mapSize) / gw;
                    int idx = gz * gw + gx;
                    int kind = kGrid[idx] & 0xFF;
                    int hy = hGrid[idx];
                    int col;
                    if (kind == 1) {
                        col = 0xFF0E375C;
                    } else if (kind == 2) {
                        col = 0xFF5FA8C7;
                    } else if (kind == 3) {
                        col = 0xFFC7411A;
                    } else {
                        float t = Math.max(0.0F, Math.min(1.0F, (float) (hy - c.yMin()) / (float) ySpan));
                        int r = 8 + Math.round(t * 28);
                        int g = 22 + Math.round(t * 54);
                        int b = 34 + Math.round(t * 62);
                        int band = hy >> 3;
                        boolean isoline = (gx + 1 < gw && (hGrid[idx + 1] >> 3) != band)
                                || (gz + 1 < gh && (hGrid[idx + gw] >> 3) != band);
                        if (isoline) {
                            r = Math.min(255, r + 26);
                            g = Math.min(255, g + 56);
                            b = Math.min(255, b + 68);
                        }
                        col = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                    gfx.fill(px0, py0, Math.max(px0 + 1, px1), Math.max(py0 + 1, py1), col);
                }
            }
        } else {
            // Holographic tactical contour grid fallback before contour packet arrives
            for (int g = 1; g < 6; g++) {
                int gx = mapX + (mapSize * g) / 6;
                int gy = mapY + (mapSize * g) / 6;
                gfx.fill(gx, mapY + 2, gx + 1, mapY + mapSize - 2, 0x2238BDF8);
                gfx.fill(mapX + 2, gy, mapX + mapSize - 2, gy + 1, 0x2238BDF8);
            }
        }

        double[] bounds = computeWorldBounds();
        boolean flashOn = ((System.currentTimeMillis() / 350L) & 1L) == 0L;

        // 3D Highways (Lv1 -> Lv3 visual width & Chiral glow)
        for (RadarEdge ed : radarEdges) {
            boolean isSel = ed.key.equals(selectedEdgeKey);
            int baseCol = ed.severed ? (flashOn ? 0xFFFACC15 : 0xFFFB7185)
                    : switch (ed.lv) {
                case 0 -> 0xFF64748B;
                case 1 -> 0xFFBAE6FD;
                case 2 -> 0xFFFACC15;
                default -> 0xFFFB923C;
            };
            if (isSel) baseCol = 0xFFFFFFFF;
            float thick = isSel ? 2.6F : (ed.lv >= 3 ? 2.2F : (ed.lv == 2 ? 1.6F : 1.0F));
            for (int i = 0; i + 1 < ed.pts.size(); i++) {
                int[] p0 = worldToMap(ed.pts.get(i)[0], ed.pts.get(i)[1], mapX, mapY, mapSize, bounds);
                int[] p1 = worldToMap(ed.pts.get(i + 1)[0], ed.pts.get(i + 1)[1], mapX, mapY, mapSize, bounds);
                if ((ed.pts.get(i)[2] == 2) || ed.hasTunnel) {
                    StarfallCelesTheme.drawDashedLine(gfx, p0[0], p0[1], p1[0], p1[1], 3.0F, 2.0F, thick, baseCol);
                } else {
                    StarfallCelesTheme.drawLine(gfx, p0[0], p0[1], p1[0], p1[1], thick, baseCol);
                }
            }
        }

        for (RadarSpur sp : radarSpurs) {
            int col = sp.progress() >= 100 ? StarfallCelesTheme.GREEN : StarfallCelesTheme.ACCENT;
            for (int i = 0; i + 1 < sp.pts().size(); i++) {
                int[] p0 = worldToMap(sp.pts().get(i)[0], sp.pts().get(i)[1], mapX, mapY, mapSize, bounds);
                int[] p1 = worldToMap(sp.pts().get(i + 1)[0], sp.pts().get(i + 1)[1], mapX, mapY, mapSize, bounds);
                StarfallCelesTheme.drawDashedLine(gfx, p0[0], p0[1], p1[0], p1[1], 2.5F, 2.0F, 1.0F, col);
            }
        }

        // Outpost & Green-Marked ■Mining Outpost Vertical Chiral Sky-Beams!
        for (RadarNode nd : radarNodes) {
            int[] mp = worldToMap(nd.x, nd.z, mapX, mapY, mapSize, bounds);
            boolean friendly = "friendly".equalsIgnoreCase(nd.owner) || "player".equalsIgnoreCase(nd.owner);
            int beamCol = nd.isMining ? 0xFF4ADE80 : (friendly ? StarfallCelesTheme.CYAN_INFO : StarfallCelesTheme.RED);
            float beamH = nd.isMining ? 18.0F : (friendly ? 14.0F : 11.0F);
            float topY = Math.max(mapY + 3, mp[1] - beamH);

            StarfallCelesTheme.drawLine(gfx, mp[0], mp[1], mp[0], topY, nd.isMining ? 1.5F : 1.1F,
                    StarfallCelesTheme.withAlpha(beamCol, 200));
            StarfallCelesTheme.drawVertexDot(gfx, mp[0], topY, 2.0F, 0xFFFFFFFF);
            StarfallCelesTheme.drawVertexDot(gfx, mp[0], mp[1], nd.isMining ? 4.2F : 3.4F, beamCol);
            if (nd.code.equals(selectedNodeCode)) {
                StarfallCelesTheme.drawCornerBrackets(gfx, mp[0] - 5, mp[1] - 5, 10, 10, 3, 0xFFFFFFFF);
            }
        }

        // HQ Gold Sky-Beam & Enemy Citadel Tar-Red Sky-Beam
        int[] hqMp = worldToMap(hqX, hqZ, mapX, mapY, mapSize, bounds);
        StarfallCelesTheme.drawLine(gfx, hqMp[0], hqMp[1], hqMp[0], Math.max(mapY + 3, hqMp[1] - 24), 2.2F, StarfallCelesTheme.ACCENT);
        StarfallCelesTheme.drawVertexDot(gfx, hqMp[0], hqMp[1], 4.8F, StarfallCelesTheme.ACCENT);

        int[] citMp = worldToMap(citX, citZ, mapX, mapY, mapSize, bounds);
        StarfallCelesTheme.drawLine(gfx, citMp[0], citMp[1], citMp[0], Math.max(mapY + 3, citMp[1] - 24), 2.2F, StarfallCelesTheme.RED);
        StarfallCelesTheme.drawVertexDot(gfx, citMp[0], citMp[1], 4.8F, StarfallCelesTheme.RED);

        if (flashOn) {
            for (int[] dc : damagedCoords) {
                int[] mp = worldToMap(dc[0], dc[2], mapX, mapY, mapSize, bounds);
                StarfallCelesTheme.drawVertexDot(gfx, mp[0], mp[1], 3.0F, StarfallCelesTheme.ACCENT);
            }
        }
        for (RadarConvoy cv : radarConvoys) {
            int[] mp = worldToMap(cv.x(), cv.z(), mapX, mapY, mapSize, bounds);
            int cCol = "HALTED_SOS".equals(cv.state()) ? StarfallCelesTheme.RED : 0xFFFFFFFF;
            StarfallCelesTheme.drawVertexDot(gfx, mp[0], mp[1], 3.2F, cCol);
        }

        StarfallCelesTheme.drawCornerBrackets(gfx, mapX, mapY, mapSize, mapSize, 8, StarfallCelesTheme.ACCENT);
        String legend = "■金柱:HQ  ■藍柱:友哨  ■綠柱:礦哨  ■紅柱:敵主堡  [點道路拓寬 Lv1→3]";
        gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, legend, mapSize + 6),
                mapX, mapY + mapSize + 5, StarfallCelesTheme.TEXT, false);
    }

    private void renderRightStreamInfo(GuiGraphics gfx, int fx, int fy, int fw, int fh, int ctrlX) {
        int ctrlW = Math.max(124, (fx + fw - 8) - ctrlX);
        int liveCd = liveCooldownTicks();

        if (phase == 0) {
            String lockLine = liveCd > 0
                    ? String.format("協作鎖冷卻 %.1fs (%s)", liveCd / 20.0, lockHolderName.isEmpty() ? "隊友" : lockHolderName)
                    : "Phase 0 沙盤就緒（10s 協作鎖・免費重骰）";
            gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, lockLine, ctrlW),
                    ctrlX, fy + 28, StarfallCelesTheme.ACCENT, false);
            gfx.drawString(this.font, "戰區規模 (" + radarNodes.size() + " 哨站)：", ctrlX, fy + 39, StarfallCelesTheme.GRAY, false);
            gfx.drawString(this.font, "戰役難度：", ctrlX, fy + 70, StarfallCelesTheme.GRAY, false);
            gfx.drawString(this.font, "三階地形與路線重骰：", ctrlX, fy + 120, StarfallCelesTheme.GRAY, false);
            return;
        }

        if (activeTab == 0) {
            int cardY = fy + 46;
            int cardH = 72;
            gfx.fill(ctrlX, cardY, ctrlX + ctrlW, cardY + cardH, 0x4A071521);
            StarfallCelesTheme.drawCornerBrackets(gfx, ctrlX, cardY, ctrlW, cardH, 6, StarfallCelesTheme.CYAN_INFO);

            gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                    "總破損點: " + damagedCoords.size() + " 處  |  綠標礦哨與車隊路網", ctrlW - 10),
                    ctrlX + 5, cardY + 6, StarfallCelesTheme.TEXT_BRIGHT, false);

            if (selectedEdgeKey.isEmpty()) {
                gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "點擊左側沙盤公路線段", ctrlW - 10),
                        ctrlX + 5, cardY + 22, StarfallCelesTheme.ACCENT, false);
                gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "可執行 3D 公路 Lv1→Lv3 拓寬", ctrlW - 10),
                        ctrlX + 5, cardY + 35, StarfallCelesTheme.GRAY, false);
            } else {
                String st = selectedEdgeSevered ? "斷裂待修" : "暢通";
                gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                        "路段 " + selectedEdgeKey + " [Lv" + selectedEdgeLv + "/3] (" + st + ")", ctrlW - 10),
                        ctrlX + 5, cardY + 21, StarfallCelesTheme.CYAN_INFO, false);
                gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                        "路面耐久 " + selectedEdgeHp + "%  |  戰線 " + selectedEdgeLane, ctrlW - 10),
                        ctrlX + 5, cardY + 34, StarfallCelesTheme.TEXT, false);
                if (!inspectedCoordsText.isEmpty()) {
                    gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                            "座標: " + inspectedCoordsText, ctrlW - 10),
                            ctrlX + 5, cardY + 48, StarfallCelesTheme.ACCENT, false);
                }
            }
            if (!selectedNodeCode.isEmpty()) {
                gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                        "鎖定光柱節點: " + selectedNodeCode, ctrlW - 10),
                        ctrlX + 5, cardY + 59, StarfallCelesTheme.GREEN, false);
            }
        } else if (activeTab == 1) {
            gfx.drawString(this.font, "四項全域戰略科技矩陣 (" + unlockedTechs.size() + "/4)：",
                    ctrlX, fy + 45, StarfallCelesTheme.ACCENT, false);
        } else {
            gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                    "敵堡外盾: " + (citadelBarrierDown ? "已解除" : "封鎖") + " | 內盾塔: " + citadelShields + " 座", ctrlW),
                    ctrlX, fy + 45, StarfallCelesTheme.CYAN_INFO, false);
        }
    }

    private static String getStr(JsonObject o, String k, String def) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull()) return def;
        try {
            return o.get(k).getAsString();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int getInt(JsonObject o, String k, int def) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull()) return def;
        try {
            return o.get(k).getAsInt();
        } catch (Throwable ignored) {
            return def;
        }
    }
}
