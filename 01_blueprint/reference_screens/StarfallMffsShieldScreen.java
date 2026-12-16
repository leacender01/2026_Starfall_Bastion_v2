package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;

/**
 * S14 Outer 21x21 MFFS Forcefield Spire & Apocalypse Weather Dome Terminal (StarfallMffsShieldScreen).
 * Intercepts raw MFFS slot GUIs and links directly to S07 Penrose Power-Grid Disaster state.
 */
public final class StarfallMffsShieldScreen extends StarfallChiralBaseScreen {
    private static final int[] LEVEL_MAX_HP = {0, 2000, 4500, 7500, 11000, 15000};

    private int mffsLv = 1;
    private int shieldHp = 2000;
    private int shieldMaxHp = 2000;
    private boolean weatherDomeActive = true;
    private boolean domeProjectorOn = true;

    public StarfallMffsShieldScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallMffsShieldScreen(BlockPos pos, int outpostIdx, String json) {
        super("S14", "mffs_shield", Component.literal("外環 MFFS 力場護盾尖塔 & 末世氣象穹頂終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("mffsLv")) mffsLv = Math.max(1, Math.min(5, obj.get("mffsLv").getAsInt()));
            shieldMaxHp = LEVEL_MAX_HP[Math.max(1, Math.min(5, mffsLv))];
            shieldHp = shieldMaxHp;
            if (obj.has("shieldMaxHp")) shieldMaxHp = Math.max(1000, obj.get("shieldMaxHp").getAsInt());
            if (obj.has("shieldHp")) shieldHp = Math.max(0, Math.min(shieldMaxHp, obj.get("shieldHp").getAsInt()));
            if (obj.has("weatherDomeActive")) weatherDomeActive = obj.get("weatherDomeActive").getAsBoolean();
            if (obj.has("domeProjectorOn")) domeProjectorOn = obj.get("domeProjectorOn").getAsBoolean();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        return isAlertMode() ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.SHIELD;
    }

    @Override
    protected int echoModelTier() {
        return mffsLv;
    }

    @Override
    protected String echoTopCaption() {
        return isAlertMode() ? "ECHO // 電網斷電・力場停擺!" : ("ECHO // MFFS 力場尖塔 Lv" + mffsLv);
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_shield_lv1_5";
    }

    @Override
    protected String echoHoverHint() {
        return mffsLv >= 5
                ? "MFFS 力場尖塔已達 Lv5 (15,000 HP 穹頂上限)"
                : ("直點力場核心：升階護盾尖塔 Lv" + mffsLv + "→Lv" + (mffsLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        boolean blackout = isAlertMode();
        float hpRatio = blackout ? 0.08F : Math.max(0.12F, Math.min(1.0F, (float) shieldHp / Math.max(1, shieldMaxHp)));
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "力場階級",
                "Lv" + mffsLv + "/5",
                Math.max(0.2F, mffsLv / 5.0F),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "upgrade_shield_lv1_5",
                "{\"targetLv\":" + Math.min(5, mffsLv + 1) + "}",
                "直點光柱：擴容力場能量上限 (2,000 → 15,000 HP)"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "穹頂能量",
                blackout ? "斷電0%" : (shieldHp + "HP"),
                hpRatio,
                StarfallCelesTheme.GREEN,
                "+",
                "emergency_recharge_shield",
                "{}",
                blackout ? "電網天災斷電中！請前往 S07 彭羅斯電網手動重啟復電" : "直點光柱：緊急灌注電力補滿力場護盾 HP"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean blackout = isAlertMode();
        int y = ry + 56;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        int nextHp = LEVEL_MAX_HP[Math.min(5, mffsLv + 1)];
        String upgText = mffsLv >= 5
                ? "力場護盾尖塔已達最高階 Lv5 (15,000 HP)"
                : ("▲ 現場升階 MFFS 力場尖塔 Lv" + mffsLv + "→Lv" + (mffsLv + 1) + " (上限 " + nextHp + " HP)");
        addStrandButton(rx, y, rw, 23, upgText, StarfallCelesTheme.CYAN_INFO, mffsLv < 5,
                () -> sendTerminalAction("upgrade_shield_lv1_5", "{\"targetLv\":" + Math.min(5, mffsLv + 1) + "}"),
                "提升天基力場對敵軍重砲、自爆特感與遠程投射物的吸收上限");
        y += 28;

        addStrandButton(rx, y, rw, 23, "⚡ 緊急電容灌注補滿力場穹頂 (" + shieldHp + " / " + shieldMaxHp + " HP)",
                StarfallCelesTheme.GREEN, !blackout,
                () -> {
                    shieldHp = shieldMaxHp;
                    sendTerminalAction("emergency_recharge_shield", "{}");
                },
                "消耗統一金庫與電容儲能，立即將受損力場護盾充能至 100%");
        y += 28;

        addStrandButton(rx, y, halfW, 22,
                weatherDomeActive ? "末世氣象護盾 : 開啟" : "末世氣象護盾 : 關閉",
                weatherDomeActive ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, !blackout,
                () -> {
                    weatherDomeActive = !weatherDomeActive;
                    sendTerminalAction("toggle_weather_chip", "{\"enabled\":" + weatherDomeActive + "}");
                },
                "隔絕夜間酸雨腐蝕、雷暴落雷與旋風吹飛災害");

        addStrandButton(rx + halfW + gap, y, halfW, 22,
                domeProjectorOn ? "主穹頂投射器 : 運轉" : "主穹頂投射器 : 待機",
                domeProjectorOn ? StarfallCelesTheme.CYAN_INFO : StarfallCelesTheme.GRAY, !blackout,
                () -> {
                    domeProjectorOn = !domeProjectorOn;
                    sendTerminalAction("toggle_dome_projector", "{\"enabled\":" + domeProjectorOn + "}");
                },
                "白晝非交戰期可切為待機節省彭羅斯電網 kW 負載");
        y += 28;

        if (blackout) {
            addStrandButton(rx, y, rw, 22, "⌖ 電網天災停擺中 — 投射 S07 彭羅斯電網緊急復電光束",
                    StarfallCelesTheme.RED, true,
                    () -> PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                            "", terminalPos.getX() - 24.0, terminalPos.getY() + 2.0, terminalPos.getZ() + 16.0, "danger", 260
                    )),
                    "前往 S07 彭羅斯電網執行軌道 B 手動合閘即可立即恢復護盾運作");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        boolean blackout = isAlertMode();
        gg.fill(rx, ry, rx + rw, ry + 50, blackout ? 0x662B0B13 : 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 50, 6, blackout ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO);

        String l1 = blackout
                ? "⚠ 電網天災斷電連動：MFFS 力場穹頂暫時失效！請立即復電或依賴城牆防禦"
                : ("● MFFS 開羅爾力場穹頂運作中 (已取代原生 MFFS 插槽框)  |  " + shieldHp + "/" + shieldMaxHp + " HP");
        String l2 = "氣象濾波晶片: " + (weatherDomeActive ? "已啟用 (免疫酸雨/雷擊/旋風)" : "未啟用")
                + "  |  等級跨度 2,000 ~ 15,000 HP";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l1, rw - 12),
                rx + 6, ry + 7, blackout ? StarfallCelesTheme.RED : StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l2, rw - 12),
                rx + 6, ry + 25, StarfallCelesTheme.CYAN_INFO, false);
    }
}
