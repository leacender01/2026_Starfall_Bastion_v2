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
 * S07 Penrose Reactor & Dual-Track Disaster Recovery Screen (StarfallPowerGridScreen).
 *
 * <p>Implements Grid Disaster Law:
 * Pure disaster (0 extra mobs spawned) shutting down MFFS shields & auto-turrets;
 * pillars switch to tar-red (#FFFB7185) falling strands.
 * Track A: Hold out for auto-recovery timer (shortened by upgrading reactor tier).
 * Track B: Rush onsite to S07 and click manual emergency reboot for instant power restoration!
 */
public final class StarfallPowerGridScreen extends StarfallChiralBaseScreen {
    private int powerLv = 1;
    private int powerUsed = 80;
    private int powerCap = 250;
    private boolean powerBlackout = false;
    private int blackoutRemainSec = 0;

    public StarfallPowerGridScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallPowerGridScreen(BlockPos pos, int outpostIdx, String json) {
        super("S07", "power_grid", Component.literal("彭羅斯反應爐電網 & 天災雙軌復電終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.powerLv = Math.max(1, tel.powerLv());
            this.powerUsed = Math.max(0, tel.powerKw());
            this.powerCap = Math.max(250, this.powerLv * 250);
            this.powerBlackout = tel.powerBlackout();
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("powerLv")) powerLv = Math.max(1, Math.min(5, obj.get("powerLv").getAsInt()));
            if (obj.has("powerUsed")) powerUsed = Math.max(0, obj.get("powerUsed").getAsInt());
            if (obj.has("powerCap")) powerCap = Math.max(100, obj.get("powerCap").getAsInt());
            if (obj.has("powerBlackout")) powerBlackout = obj.get("powerBlackout").getAsBoolean();
            if (obj.has("blackoutRemainSec")) blackoutRemainSec = Math.max(0, obj.get("blackoutRemainSec").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    private int computeAutoRecoverySec() {
        return Math.max(25, 85 - powerLv * 12);
    }

    @Override
    protected boolean isAlertMode() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            powerBlackout = tel.powerBlackout();
            powerLv = Math.max(1, tel.powerLv());
            powerUsed = Math.max(0, tel.powerKw());
            powerCap = Math.max(250, powerLv * 250);
        }
        return powerBlackout;
    }

    @Override
    protected int fieldAccentColor() {
        return isAlertMode() ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.REACTOR;
    }

    @Override
    protected int echoModelTier() {
        return powerLv;
    }

    @Override
    protected String echoTopCaption() {
        return isAlertMode() ? "ECHO // 電網天災過載斷路!" : ("ECHO // 彭羅斯電網 Lv" + powerLv);
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_or_emergency_reboot";
    }

    @Override
    protected String echoPrimaryPayloadJson() {
        return isAlertMode() ? "{\"mode\":\"emergency_reboot\"}" : ("{\"mode\":\"upgrade\",\"targetLv\":" + Math.min(5, powerLv + 1) + "}");
    }

    @Override
    protected String echoHoverHint() {
        return isAlertMode()
                ? "⚡ 直點反應爐核心：現場手動緊急重啟電網（立即恢復護盾與砲塔！）"
                : ("直點反應爐核心：升階電網 Lv" + powerLv + "→Lv" + Math.min(5, powerLv + 1) + "（縮短天災復電秒數）");
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        boolean alert = isAlertMode();
        float loadRatio = Math.max(0.1F, Math.min(1.0F, (float) powerUsed / Math.max(1, powerCap)));
        int autoSec = blackoutRemainSec > 0 ? blackoutRemainSec : computeAutoRecoverySec();

        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(4);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "反應爐階",
                "Lv" + powerLv + "/5",
                Math.max(0.2F, powerLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_or_emergency_reboot",
                "{\"mode\":\"upgrade\",\"targetLv\":" + Math.min(5, powerLv + 1) + "}",
                "直點光柱：升階彭羅斯反應爐 Lv" + powerLv + "→Lv" + Math.min(5, powerLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "電網負載",
                powerUsed + "kW",
                loadRatio,
                StarfallCelesTheme.GREEN,
                "▲",
                "upgrade_or_emergency_reboot",
                "{\"mode\":\"expand_capacitor\"}",
                "直點光柱：擴充基地高壓儲能電容上限 (" + powerUsed + "/" + powerCap + " kW)"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                alert ? "緊急復電" : "自動復電",
                autoSec + "s",
                Math.max(0.2F, (90.0F - autoSec) / 75.0F),
                StarfallCelesTheme.ACCENT_2,
                "▶",
                "sim_or_reboot_grid",
                alert ? "{\"mode\":\"manual_emergency_reboot\"}" : "{\"mode\":\"calibrate_breaker\"}",
                alert ? "直點光柱：執行軌道 B 現場手動緊急重啟，立即解除停電！" : ("軌道 A 天災自動復電基準：" + autoSec + " 秒")
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "力場饋線",
                alert ? "停擺" : "供電中",
                alert ? 0.16F : 0.92F,
                StarfallCelesTheme.CYAN_INFO,
                "▶",
                "goto_S14_shield",
                "{\"target\":\"mffs_shield\"}",
                "直點光柱：投射外環 S14 MFFS 力場護盾塔 3D 導引光束"
        ));
        return list;
    }

    @Override
    protected void onPillarDirectClick(int index, ChiralPillarRenderer.PillarSpec pillar) {
        if ("goto_S14_shield".equals(pillar.actionId())) {
            PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                    "", terminalPos.getX() + 26.0, terminalPos.getY() + 3.0, terminalPos.getZ() - 18.0, "objective", 240
            ));
        }
        super.onPillarDirectClick(index, pillar);
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean alert = isAlertMode();
        int y = ry + 66;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        // Track B Manual Emergency Reboot CTA
        addStrandButton(rx, y, rw, 26,
                alert ? "⚡ [軌道 B] 現場手動合閘緊急重啟（立即復電！）" : "⚡ 手動緊急重啟測試 / 穩壓校準",
                alert ? StarfallCelesTheme.RED : StarfallCelesTheme.ACCENT, true,
                () -> {
                    powerBlackout = false;
                    sendTerminalAction("sim_or_reboot_grid", "{\"mode\":\"manual_emergency_reboot\"}");
                },
                "電網天災期間親自衝回 S07 點擊此處可立即恢復全基地 MFFS 護盾與自動砲塔電力");
        y += 31;

        // Track A Reactor Upgrade (shortens Track A auto-recovery countdown)
        String upgLbl = powerLv >= 5
                ? "反應爐已滿階 Lv5 (自動復電 25s)"
                : ("▲ [軌道 A] 升階反應爐 Lv" + powerLv + "→Lv" + (powerLv + 1) + " (縮短自動復電至 " + Math.max(25, 85 - (powerLv + 1) * 12) + "s)");
        addStrandButton(rx, y, rw, 22, upgLbl, StarfallCelesTheme.GREEN, powerLv < 5,
                () -> sendTerminalAction("upgrade_or_emergency_reboot", "{\"mode\":\"upgrade\",\"targetLv\":" + Math.min(5, powerLv + 1) + "}"),
                "提高基地總發電量 kW 上限，並大幅縮短電網天災軌道 A 自動復電等待秒數");
        y += 27;

        addStrandButton(rx, y, halfW, 21, "電容超載護盾充能", StarfallCelesTheme.CYAN_INFO, !alert,
                () -> sendTerminalAction("upgrade_or_emergency_reboot", "{\"mode\":\"capacitor_boost\"}"),
                "將盈餘電力灌注至外環 MFFS 護盾與防空雷達網");
        addStrandButton(rx + halfW + gap, y, halfW, 21, "⌖ 光束導引 S14 護盾塔", StarfallCelesTheme.ACCENT_2, true,
                () -> {
                    PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                            "", terminalPos.getX() + 26.0, terminalPos.getY() + 3.0, terminalPos.getZ() - 18.0, "objective", 240
                    ));
                    sendTerminalAction("goto_S14_shield", "{\"target\":\"mffs_shield\"}");
                },
                "在外環 S2 地塊投射 S14 MFFS 力場護盾尖塔指引光束");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        boolean alert = isAlertMode();
        gg.fill(rx, ry, rx + rw, ry + 60, alert ? 0x662B0B13 : 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 60, 7, alert ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO);

        String status = alert
                ? "⚠ 電網天災發作中（純天災不額外刷怪・MFFS 護盾與自動砲塔暫時停擺）"
                : ("● 彭羅斯電網穩定供電中  |  負載 " + powerUsed + " / " + powerCap + " kW");
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, status, rw - 12),
                rx + 6, ry + 6, alert ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN, false);

        String trackA = "軌道 A（堅守自動復電）：撐過 " + computeAutoRecoverySec() + " 秒自動恢復供電（升階電廠可縮短秒數）";
        String trackB = "軌道 B（現場手動重啟）：派員衝至本電網終端點擊下方合閘，0 秒立即復電！";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, trackA, rw - 12),
                rx + 6, ry + 23, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, trackB, rw - 12),
                rx + 6, ry + 39, StarfallCelesTheme.ACCENT, false);
    }
}
