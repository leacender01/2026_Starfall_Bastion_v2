package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S15 Outer 21x21 VTOL Drone CIWS Hangar & Perimeter ECHO Ghost Repair Radar (StarfallDroneRadarScreen).
 */
public final class StarfallDroneRadarScreen extends StarfallChiralBaseScreen {
    private static final String[] PATROL_MODES = {"perimeter_orbit", "ciws_air_defense", "roof_standby"};
    private static final String[] PATROL_LABELS = {"周界巡航獵殺", "CIWS 防空攔截", "天台待命節能"};

    private static final String[] PRIORITY_MODES = {"balanced", "special_infected", "heavy_breacher"};
    private static final String[] PRIORITY_LABELS = {"均衡索敵", "特感/突變優先", "破障重甲優先"};

    private int droneLv = 1;
    private int activeDrones = 2;
    private int damagedCount = 0;
    private long damagedCost = 0L;
    private String patrolMode = "perimeter_orbit";
    private String targetPriority = "special_infected";

    public StarfallDroneRadarScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallDroneRadarScreen(BlockPos pos, int outpostIdx, String json) {
        super("S15", "drone_radar", Component.literal("外環防空無人機雷達塔 & 周界破損點雲搶修終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.damagedCount = Math.max(0, tel.damagedCount());
            this.damagedCost = Math.max(0L, tel.damagedCost());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("droneLv")) droneLv = Math.max(1, Math.min(5, obj.get("droneLv").getAsInt()));
            activeDrones = Math.max(2, droneLv * 2);
            if (obj.has("activeDrones")) activeDrones = Math.max(0, obj.get("activeDrones").getAsInt());
            if (obj.has("damagedCount")) damagedCount = Math.max(0, obj.get("damagedCount").getAsInt());
            if (obj.has("damagedCost")) damagedCost = Math.max(0L, obj.get("damagedCost").getAsLong());
            if (obj.has("patrolMode") && !obj.get("patrolMode").isJsonNull()) patrolMode = obj.get("patrolMode").getAsString();
            if (obj.has("targetPriority") && !obj.get("targetPriority").isJsonNull()) targetPriority = obj.get("targetPriority").getAsString();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.DRONE;
    }

    @Override
    protected int echoModelTier() {
        return droneLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // VTOL 四旋翼無人機群 Lv" + droneLv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_drone_lv1_5";
    }

    @Override
    protected String echoHoverHint() {
        return droneLv >= 5
                ? "防空無人機雷達塔已達 Lv5 滿編制"
                : ("直點無人機點雲：升階無人機機庫 Lv" + droneLv + "→Lv" + (droneLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            damagedCount = tel.damagedCount();
            damagedCost = tel.damagedCost();
        }
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "機庫階級",
                "Lv" + droneLv + "/5",
                Math.max(0.2F, droneLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_drone_lv1_5",
                "{\"targetLv\":" + Math.min(5, droneLv + 1) + "}",
                "直點光柱：升階防空無人機塔 Lv" + droneLv + "→Lv" + Math.min(5, droneLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "在空編隊",
                activeDrones + "架",
                Math.max(0.2F, Math.min(1.0F, activeDrones / 10.0F)),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "upgrade_drone_lv1_5",
                "{\"focus\":\"squadron_boost\"}",
                "直點光柱：增派／重整 18~22m 滯空探照燈戰鬥無人機編隊"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "破損虛影",
                damagedCount + "處",
                damagedCount == 0 ? 1.0F : Math.max(0.22F, Math.min(1.0F, damagedCount / 40.0F)),
                damagedCount > 0 ? StarfallCelesTheme.ACCENT_2 : StarfallCelesTheme.GREEN,
                "+",
                "drone_repair_all_ghosts",
                "{}",
                damagedCount > 0
                        ? ("直點光柱：派遣工程無人機一鍵重建全部 " + damagedCount + " 處破損虛影")
                        : "目前全基地周界防線 100% 完好無損"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 30;
        int gap = 4;
        int col3W = (rw - gap * 2) / 3;

        String repairText = damagedCount > 0
                ? ("⚒ 工程無人機一鍵搶修周界破損虛影 (" + damagedCount + " 處 / " + StarfallHudClient.formatCoins(damagedCost) + ")")
                : "✔ 周界防線完好 — 重新掃描全基地 ECHO 破損投影";
        addStrandButton(rx, y, rw, 23, repairText,
                damagedCount > 0 ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("drone_repair_all_ghosts", "{}"),
                "自動從基地統一金庫扣款，批次復原被特感或爆破摧毀的城牆與路防方塊");
        y += 28;

        String upgText = droneLv >= 5
                ? "防空無人機雷達塔已滿階 (Lv5)"
                : ("▲ 現場升階防空無人機雷達塔 (Lv" + droneLv + " → Lv" + (droneLv + 1) + ")");
        addStrandButton(rx, y, rw, 20, upgText, StarfallCelesTheme.CYAN_INFO, droneLv < 5,
                () -> sendTerminalAction("upgrade_drone_lv1_5", "{\"targetLv\":" + Math.min(5, droneLv + 1) + "}"),
                "擴充滯空 VTOL 戰鬥無人機架數、探照燈索敵半徑與工程搶修速率");
        y += 35;

        for (int i = 0; i < PATROL_MODES.length; i++) {
            final String pm = PATROL_MODES[i];
            boolean act = pm.equals(patrolMode);
            addStrandButton(rx + i * (col3W + gap), y, col3W, 21,
                    "[" + (act ? "●" : "") + PATROL_LABELS[i] + "]",
                    act ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true,
                    () -> {
                        this.patrolMode = pm;
                        sendTerminalAction("set_drone_patrol_mode", "{\"mode\":\"" + pm + "\"}");
                    },
                    "切換 VTOL 四旋翼無人機編隊飛行戰術模式");
        }
        y += 36;

        for (int i = 0; i < PRIORITY_MODES.length; i++) {
            final String tm = PRIORITY_MODES[i];
            boolean act = tm.equals(targetPriority);
            addStrandButton(rx + i * (col3W + gap), y, col3W, 21,
                    "[" + (act ? "★" : "") + PRIORITY_LABELS[i] + "]",
                    act ? StarfallCelesTheme.ACCENT_2 : StarfallCelesTheme.GREEN, true,
                    () -> {
                        this.targetPriority = tm;
                        sendTerminalAction("set_global_turret_priority", "{\"priority\":\"" + tm + "\"}");
                    },
                    "同步設定全基地防空雷達與哨戒砲塔火控索敵優先級");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "外環 S3 防空無人機雷達塔  |  在空編隊: " + activeDrones + " 架  |  待修虛影: " + damagedCount + " 處", rw - 4),
                rx, ry + 4, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, "支援全基地損毀方塊 ECHO 點雲投影與一鍵自動重建：", rx, ry + 16, StarfallCelesTheme.GRAY, false);

        int patrolHdrY = ry + 30 + 28 + 23;
        gg.drawString(this.font, "VTOL 無人機巡航編隊模式：", rx, patrolHdrY, StarfallCelesTheme.CYAN_INFO, false);
        gg.drawString(this.font, "全基地哨戒火控索敵優先級：", rx, patrolHdrY + 36, StarfallCelesTheme.ACCENT_2, false);
    }
}
