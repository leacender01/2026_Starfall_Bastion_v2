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
 * S01 Command Hub Onsite Terminal (StarfallCommandHubScreen).
 *
 * <p>Physical Decoupling Law:
 * Upgrades ONLY the Command Hub core itself and toggles daytime prep lock.
 * Clicking any other bastion facility on the Chiral Sky-Beam Compass ONLY emits a 3D guiding
 * sky-beam ping (zero remote cross-building upgrades).
 */
public final class StarfallCommandHubScreen extends StarfallChiralBaseScreen {
    private record FacilityBeacon(String id, String code, String label, int relDx, int relDz, int beamArgb) {
    }

    private static final FacilityBeacon[] FACILITY_BEACONS = new FacilityBeacon[]{
            new FacilityBeacon("sand_table", "S02", "戰略沙盤", -8, -6, 0xFFFACC15),
            new FacilityBeacon("tp_map", "S03", "折躍星門", 10, -6, 0xFF38BDF8),
            new FacilityBeacon("armory", "S04", "軍械大樓", -18, 4, 0xFF2DD4BF),
            new FacilityBeacon("garage", "S06", "重裝機庫", 18, 14, 0xFFFB923C),
            new FacilityBeacon("power_grid", "S07", "彭羅斯電網", -16, -16, 0xFF38BDF8),
            new FacilityBeacon("logistics_dock", "S08", "B1卸貨月台", 0, 20, 0xFFFACC15),
            new FacilityBeacon("cybernetics", "S09", "義體醫療艙", 16, -16, 0xFF2DD4BF),
            new FacilityBeacon("barracks", "S10", "駐軍兵營", -18, 16, 0xFF38BDF8),
            new FacilityBeacon("cardinal_defense", "S11", "四向防爆門", 0, -24, 0xFFFB923C),
            new FacilityBeacon("outer_ring", "S12+", "外環科技塔", 24, 0, 0xFFFACC15)
    };

    private int coreLv = 1;
    private int coreHp = 5000;
    private int coreMaxHp = 5000;
    private int powerLv = 1;
    private boolean dayLocked = false;
    private int dayCount = 1;
    private String lastPingBanner = "";

    public StarfallCommandHubScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallCommandHubScreen(BlockPos pos, int outpostIdx, String json) {
        super("S01", "command_hub", Component.literal("指揮中樞與開羅爾立體光束導覽盤"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.dayCount = Math.max(1, tel.day());
            this.dayLocked = tel.isPaused();
            this.powerLv = Math.max(1, tel.powerLv());
            if (tel.coreMaxHp() > 0) {
                this.coreHp = Math.max(0, tel.coreHp());
                this.coreMaxHp = Math.max(1, tel.coreMaxHp());
            }
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("coreLv")) coreLv = Math.max(1, Math.min(5, obj.get("coreLv").getAsInt()));
            else if (obj.has("hqLevel")) coreLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
            if (obj.has("coreHp")) coreHp = Math.max(0, obj.get("coreHp").getAsInt());
            if (obj.has("coreMaxHp")) coreMaxHp = Math.max(1, obj.get("coreMaxHp").getAsInt());
            if (obj.has("powerLv")) powerLv = Math.max(1, obj.get("powerLv").getAsInt());
            if (obj.has("afkPaused")) dayLocked = obj.get("afkPaused").getAsBoolean();
            if (obj.has("dayLocked")) dayLocked = obj.get("dayLocked").getAsBoolean();
            if (obj.has("dayCount")) dayCount = Math.max(1, obj.get("dayCount").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.FORTRESS;
    }

    @Override
    protected int echoModelTier() {
        return coreLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 指揮中樞 T" + coreLv + " 立體結構";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_command_hub";
    }

    @Override
    protected String echoHoverHint() {
        return coreLv >= 5
                ? "指揮中樞已達 T5 最高階（點擊同步核心狀態）"
                : ("直點 3D 模型升階指揮中樞 (T" + coreLv + "→T" + (coreLv + 1) + ")");
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null && tel.coreMaxHp() > 0) {
            coreHp = tel.coreHp();
            coreMaxHp = tel.coreMaxHp();
            powerLv = Math.max(1, tel.powerLv());
            dayLocked = tel.isPaused();
            dayCount = Math.max(1, tel.day());
        }
        float hpRatio = Math.max(0.05F, Math.min(1.0F, (float) coreHp / Math.max(1, coreMaxHp)));
        int hpPct = Math.round(hpRatio * 100.0F);

        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "中樞階級",
                "T" + coreLv + "/5",
                Math.max(0.2F, coreLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_command_hub",
                "{\"targetTier\":" + Math.min(5, coreLv + 1) + "}",
                "直點光柱：現場升階指揮中樞本體 T" + coreLv + "→T" + Math.min(5, coreLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "核心耐久",
                hpPct + "%",
                hpRatio,
                hpRatio < 0.45F ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN,
                "+",
                "repair_core_hp",
                "{}",
                "直點光柱：消耗統一金庫緊急修復指揮核心信標耐久 (" + coreHp + "/" + coreMaxHp + ")"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "電網導引",
                "Lv" + powerLv,
                Math.max(0.2F, Math.min(1.0F, powerLv / 5.0F)),
                StarfallCelesTheme.CYAN_INFO,
                "▶",
                "goto_S07_grid",
                "{\"target\":\"power_grid\"}",
                "直點光柱：投射 S07 彭羅斯電網立體指引光束（須親自前往現場升階）"
        ));
        return list;
    }

    @Override
    protected void onPillarDirectClick(int index, ChiralPillarRenderer.PillarSpec pillar) {
        if ("goto_S07_grid".equals(pillar.actionId())) {
            projectFacilitySkyBeam(FACILITY_BEACONS[4]);
            sendTerminalAction("goto_S07_grid", pillar.payloadJson());
            return;
        }
        super.onPillarDirectClick(index, pillar);
    }

    private void projectFacilitySkyBeam(FacilityBeacon fb) {
        playUiClick(1.3F);
        double tx = terminalPos.getX() + fb.relDx() + 0.5;
        double ty = terminalPos.getY() + 2.0;
        double tz = terminalPos.getZ() + fb.relDz() + 0.5;
        PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                "", tx, ty, tz, "objective", 260
        ));
        sendTerminalAction("ping_building",
                "{\"facility\":\"" + fb.id() + "\",\"code\":\"" + fb.code() + "\",\"dx\":" + fb.relDx() + ",\"dz\":" + fb.relDz() + "}");
        this.lastPingBanner = "已向 [" + fb.code() + " " + fb.label() + "] 射出 3D 開羅爾導引光束，請親自走近現場操作";
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int mapH = 74;
        int curY = ry + mapH + 6;
        int gap = 4;
        int halfW = (rw - gap) / 2;

        // Core onsite actions (Command Hub ONLY + Daytime Prep Lock)
        String upgLbl = coreLv >= 5 ? "中樞本體已滿階 (T5)" : ("升階指揮中樞 T" + coreLv + "→T" + (coreLv + 1));
        addStrandButton(rx, curY, halfW, 19, upgLbl, StarfallCelesTheme.ACCENT, coreLv < 5,
                () -> sendTerminalAction("upgrade_command_hub", "{\"targetTier\":" + Math.min(5, coreLv + 1) + "}"),
                "僅升級腳下這棟指揮中樞核心（不遠端升級其他分區建築）");

        String lockLbl = dayLocked ? "白晝鎖時整備 : 已鎖定" : "白晝鎖時整備 : 運行中";
        addStrandButton(rx + halfW + gap, curY, halfW, 19, lockLbl,
                dayLocked ? StarfallCelesTheme.ACCENT_2 : StarfallCelesTheme.GREEN, true,
                () -> {
                    dayLocked = !dayLocked;
                    sendTerminalAction("toggle_day_lock", "{\"locked\":" + dayLocked + "}");
                },
                "白晝非交戰期鎖定時間供全隊整備配裝，就緒後解除進入夜戰");
        curY += 23;

        addStrandButton(rx, curY, rw, 18, "緊急灌注修復核心信標 HP (" + coreHp + "/" + coreMaxHp + ")",
                StarfallCelesTheme.GREEN, coreHp < coreMaxHp,
                () -> sendTerminalAction("repair_core_hp", "{}"),
                "從基地統一金庫扣款修復主基地信標生命值");
        curY += 24;

        // 10 Facility 3D Sky-Beam Guide Buttons (2 columns x 5 rows, STRICTLY zero cross-building upgrade!)
        int rowH = Math.max(16, Math.min(20, (ry + rh - 14 - curY - gap * 4) / 5));
        for (int i = 0; i < FACILITY_BEACONS.length; i++) {
            final FacilityBeacon fb = FACILITY_BEACONS[i];
            int col = i % 2;
            int row = i / 2;
            int bx = rx + col * (halfW + gap);
            int by = curY + row * (rowH + 3);
            String btnText = "[⌖ " + fb.code() + " 光束] " + fb.label();
            addStrandButton(bx, by, halfW, rowH, btnText, fb.beamArgb(), true,
                    () -> projectFacilitySkyBeam(fb),
                    "投射 3D 開羅爾衝天光束標出 " + fb.label() + " 方位（物理解耦：嚴禁跨棟遠端升級）");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        int mapH = 74;
        gg.fill(rx, ry, rx + rw, ry + mapH, 0x5506131E);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, mapH, 7, StarfallCelesTheme.CYAN_INFO);

        // Isometric Bastion Sky-Beam Compass Plane
        float cx = rx + rw * 0.5F;
        float cy = ry + mapH * 0.62F;
        float rxSpan = rw * 0.43F;
        float rySpan = mapH * 0.30F;
        float[][] ring = {
                {cx, cy - rySpan},
                {cx + rxSpan, cy},
                {cx, cy + rySpan},
                {cx - rxSpan, cy}
        };
        StarfallCelesTheme.drawPolyOutline(gg, ring, 0.9F, StarfallCelesTheme.withAlpha(StarfallCelesTheme.CYAN_INFO, 110));
        StarfallCelesTheme.drawLine(gg, cx - rxSpan, cy, cx + rxSpan, cy, 0.7F, 0x3338BDF8);
        StarfallCelesTheme.drawLine(gg, cx, cy - rySpan, cx, cy + rySpan, 0.7F, 0x3338BDF8);

        // Center HQ Gold Sky-Beam
        StarfallCelesTheme.drawLine(gg, cx, cy, cx, cy - 26.0F, 1.8F, StarfallCelesTheme.ACCENT);
        StarfallCelesTheme.drawVertexDot(gg, cx, cy, 3.2F, 0xFFFFFFFF);

        for (FacilityBeacon fb : FACILITY_BEACONS) {
            float px = cx + (fb.relDx() / 28.0F) * (rxSpan * 0.86F);
            float py = cy + (fb.relDz() / 28.0F) * (rySpan * 0.86F);
            StarfallCelesTheme.drawLine(gg, px, py, px, py - 15.0F, 1.0F, StarfallCelesTheme.withAlpha(fb.beamArgb(), 185));
            StarfallCelesTheme.drawVertexDot(gg, px, py, 2.2F, fb.beamArgb());
        }

        String topInfo = "Day " + dayCount + " 要塞立體光束方位盤  |  點下方分區射出 3D 指引光束";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, topInfo, rw - 12),
                rx + 6, ry + 4, StarfallCelesTheme.TEXT_BRIGHT, false);

        if (!lastPingBanner.isEmpty()) {
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, lastPingBanner, rw - 12),
                    rx + 6, ry + mapH - 12, StarfallCelesTheme.ACCENT, false);
        } else {
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "物理解耦鐵律：各棟建築須走近 12m 內現場操作，中樞不提供遠端跨棟升級", rw - 12),
                    rx + 6, ry + mapH - 12, StarfallCelesTheme.GRAY, false);
        }
    }
}
