package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S19 Green-Marked Mining Outpost Deep-Drill & Alloy Crate Loading Dock (StarfallMineOutpostDockScreen).
 *
 * <p>Implements Physical Ground Convoy Logistics:
 * Encapsulates strategic ores into physical Refined Alloy Crates to load onto player trucks/shoulders
 * or dispatch via armed NPC escort convoys along the warfront highway (with SOS rescue tracking).
 */
public final class StarfallMineOutpostDockScreen extends StarfallChiralBaseScreen {
    private String mineName = "綠標 ■礦點哨站";
    private int drillTier = 1;
    private int crateStock = 1;
    private int activeConvoys = 0;
    private int haltedConvoys = 0;
    private int roadTier = 1;

    public StarfallMineOutpostDockScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallMineOutpostDockScreen(BlockPos pos, int outpostIdx, String json) {
        super("S19", "mine_dock", Component.literal("綠標 ■礦點哨站 — 深鑽產能 & 精煉合金裝車月台"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.crateStock = Math.max(0, tel.miningCratesReady());
            this.activeConvoys = Math.max(0, tel.activeConvoys());
            this.haltedConvoys = Math.max(0, tel.haltedConvoys());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("outpostName") && !obj.get("outpostName").isJsonNull()) {
                mineName = obj.get("outpostName").getAsString();
            }
            if (obj.has("drillTier")) drillTier = Math.max(1, Math.min(5, obj.get("drillTier").getAsInt()));
            else if (obj.has("outpostLv")) drillTier = Math.max(1, Math.min(5, obj.get("outpostLv").getAsInt()));
            if (obj.has("miningCratesReady")) crateStock = Math.max(0, obj.get("miningCratesReady").getAsInt());
            if (obj.has("roadTier")) roadTier = Math.max(1, Math.min(3, obj.get("roadTier").getAsInt()));
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected boolean isAlertMode() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) haltedConvoys = tel.haltedConvoys();
        return haltedConvoys > 0;
    }

    @Override
    protected int fieldAccentColor() {
        return isAlertMode() ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.OUTPOST;
    }

    @Override
    protected int echoModelTier() {
        return drillTier;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // ■礦哨深層鑽機 T" + drillTier + "/5";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_mine_drill_tier";
    }

    @Override
    protected String echoHoverHint() {
        return drillTier >= 5
                ? "深層戰略礦脈鑽機已達 T5 最高產能"
                : ("直點 3D 礦機模型：升階深鑽產能 T" + drillTier + "→T" + (drillTier + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            crateStock = tel.miningCratesReady();
            activeConvoys = tel.activeConvoys();
            haltedConvoys = tel.haltedConvoys();
        }
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "深鑽階級",
                "T" + drillTier + "/5",
                Math.max(0.2F, drillTier / 5.0F),
                StarfallCelesTheme.GREEN,
                "▲",
                "upgrade_mine_drill_tier",
                "{\"targetTier\":" + Math.min(5, drillTier + 1) + "}",
                "直點光柱：升階礦脈深鑽機組，提高精煉合金貨箱產出速率與稀有礦純度"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "待運貨箱",
                crateStock + "箱",
                Math.max(0.16F, Math.min(1.0F, crateStock / 10.0F)),
                StarfallCelesTheme.ACCENT,
                "+",
                "produce_alloy_crate",
                "{}",
                "直點光柱：立即封裝出倉一箱實體『精煉合金貨箱』至裝車月台"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                haltedConvoys > 0 ? "SOS受阻" : "護衛車隊",
                haltedConvoys > 0 ? (haltedConvoys + "隊SOS") : (activeConvoys + "隊在途"),
                haltedConvoys > 0 ? 1.0F : Math.max(0.18F, Math.min(1.0F, activeConvoys / 4.0F)),
                haltedConvoys > 0 ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO,
                "▶",
                "dispatch_armed_convoy",
                "{\"mode\":\"armed_escort\"}",
                "直點光柱：派遣 NPC 武裝護衛車隊沿戰備公路自動押運貨箱回主基地 B1 月台"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean carrying = StarfallCarryRenderer.hasLocalCarry(Minecraft.getInstance());
        int y = ry + 54;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        String upgText = drillTier >= 5
                ? "■礦哨深層鑽機已滿階 (T5 星核精煉)"
                : ("▲ 現場升階深層礦脈鑽機 (T" + drillTier + " → T" + (drillTier + 1) + ")");
        addStrandButton(rx, y, rw, 22, upgText, StarfallCelesTheme.GREEN, drillTier < 5,
                () -> sendTerminalAction("upgrade_mine_drill_tier", "{\"targetTier\":" + Math.min(5, drillTier + 1) + "}"),
                "解鎖高階鉑／鎳／星核戰略礦產出並縮短精煉合金封箱週期");
        y += 27;

        addStrandButton(rx, y, halfW, 24, "🚚 裝載貨箱上身旁卡車", StarfallCelesTheme.ACCENT, crateStock > 0,
                () -> sendTerminalAction("load_crate_onto_truck", "{}"),
                "直接將月台待運精煉合金貨箱吊掛上停靠在旁的玩家皮卡／重卡貨斗");

        addStrandButton(rx + halfW + gap, y, halfW, 24,
                carrying ? "🙌 已雙手抱箱 (右鍵上車)" : "🙌 雙手抱起精煉合金貨箱",
                StarfallCelesTheme.ACCENT_2, !carrying,
                () -> sendTerminalAction("produce_alloy_crate", "{\"pickupToHands\":true}"),
                "出倉並以雙手抱起實體精煉合金貨箱（抱箱期間禁止使用 S03 傳送折躍！）");
        y += 29;

        addStrandButton(rx, y, rw, 24, "⚑ 派遣 NPC 武裝護衛車隊自動押運返航 (" + crateStock + " 箱待運)",
                StarfallCelesTheme.CYAN_INFO, true,
                () -> sendTerminalAction("dispatch_armed_convoy", "{\"mode\":\"armed_escort\"}"),
                "由 AI 護衛卡車沿戰備公路押運回 B1 卸貨月台；拓寬公路 Lv1→Lv3 可大幅提升車速與存活率");
        y += 29;

        addStrandButton(rx, y, rw, 21,
                haltedConvoys > 0
                        ? ("⚠ 投射受阻 SOS 車隊 (" + haltedConvoys + " 輛) 3D 救援光束！")
                        : "⌖ 同步本礦哨與返航車隊路線至戰術雷達",
                haltedConvoys > 0 ? StarfallCelesTheme.RED : StarfallCelesTheme.GRAY, true,
                () -> sendTerminalAction("ping_convoy_sos_route", "{}"),
                "若護衛車隊遭屍潮或斷橋攔截，需在 120 秒內前往馳援清怪或修路");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        boolean sos = haltedConvoys > 0;
        gg.fill(rx, ry, rx + rw, ry + 48, sos ? 0x662B0B13 : 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 48, 6, sos ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN);

        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                mineName + " (#" + Math.max(0, outpostIdx) + ")  |  聯外公路: Lv" + roadTier + "  |  待運貨箱: " + crateStock + " 箱", rw - 12),
                rx + 6, ry + 7, StarfallCelesTheme.TEXT_BRIGHT, false);

        String l2 = sos
                ? ("⚠ SOS 警報：" + haltedConvoys + " 支運礦車隊在公路遇襲停擺，請立即馳援護航！")
                : "陸運鐵律 (Row 7)：無遠端量子傳礦，貨箱須由玩家卡車或 NPC 武裝車隊運回主基地 B1 月台";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l2, rw - 12),
                rx + 6, ry + 24, sos ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN, false);
    }
}
