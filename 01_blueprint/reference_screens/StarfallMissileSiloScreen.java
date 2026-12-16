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
 * S12 Outer 21x21 Multi-Cell Underground Missile Silo Terminal (StarfallMissileSiloScreen).
 * Intercepts and replaces raw English Ballistix launcher control panel GUIs.
 */
public final class StarfallMissileSiloScreen extends StarfallChiralBaseScreen {
    private static final String[] WARHEAD_IDS = {"he_cluster", "emp_pulse", "thermobaric"};
    private static final String[] WARHEAD_LABELS = {"高爆破片彈", "EMP 癱瘓彈", "溫壓燃燒彈"};

    private int siloTier = 1;
    private int warheadsLoaded = 1;
    private int warheadCap = 3;
    private String selectedWarhead = "he_cluster";
    private boolean citadelBarrierDown = false;
    private int citadelShields = 4;
    private int icbmCooldownSec = 0;

    public StarfallMissileSiloScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallMissileSiloScreen(BlockPos pos, int outpostIdx, String json) {
        super("S12", "missile_silo", Component.literal("外環地下多聯裝戰術導彈井 & 洲際核打擊終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("siloTier")) siloTier = Math.max(1, Math.min(3, obj.get("siloTier").getAsInt()));
            if (obj.has("warheadsLoaded")) warheadsLoaded = Math.max(0, obj.get("warheadsLoaded").getAsInt());
            if (obj.has("warheadCap")) warheadCap = Math.max(1, obj.get("warheadCap").getAsInt());
            else warheadCap = siloTier * 2;
            if (obj.has("citadelBarrierDown")) citadelBarrierDown = obj.get("citadelBarrierDown").getAsBoolean();
            if (obj.has("citadelShields")) citadelShields = Math.max(0, obj.get("citadelShields").getAsInt());
            if (obj.has("icbmCooldownSec")) icbmCooldownSec = Math.max(0, obj.get("icbmCooldownSec").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        return StarfallCelesTheme.ACCENT_2;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.SILO;
    }

    @Override
    protected int echoModelTier() {
        return siloTier;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 地下導彈發射井 T" + siloTier + "/3";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_silo_t1_t3";
    }

    @Override
    protected String echoHoverHint() {
        return siloTier >= 3
                ? "地下洲際導彈發射井已達 T3 終局規格"
                : ("直點發射井模型：現場擴建導彈井 T" + siloTier + "→T" + (siloTier + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "發射井階",
                "T" + siloTier + "/3",
                Math.max(0.25F, siloTier / 3.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_silo_t1_t3",
                "{\"targetTier\":" + Math.min(3, siloTier + 1) + "}",
                "直點光柱：現場升階 Ballistix 多聯裝導彈發射井 T" + siloTier + "→T" + Math.min(3, siloTier + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "實彈儲艙",
                warheadsLoaded + "/" + warheadCap,
                Math.max(0.15F, Math.min(1.0F, (float) warheadsLoaded / Math.max(1, warheadCap))),
                StarfallCelesTheme.ACCENT_2,
                "+",
                "load_warhead",
                "{\"warhead\":\"" + selectedWarhead + "\"}",
                "直點光柱：從 AE2 軍火池自動扣料裝填一枚戰術彈頭"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 54;
        int gap = 4;
        int col3W = (rw - gap * 2) / 3;
        int halfW = (rw - gap) / 2;

        String upgLbl = siloTier >= 3
                ? "地下導彈井已達 T3 洲際核打擊井規格"
                : ("▲ 現場升階地下導彈發射井 (T" + siloTier + " → T" + (siloTier + 1) + ")");
        addStrandButton(rx, y, rw, 21, upgLbl, StarfallCelesTheme.ACCENT, siloTier < 3,
                () -> sendTerminalAction("upgrade_silo_t1_t3", "{\"targetTier\":" + Math.min(3, siloTier + 1) + "}"),
                "T1 戰術支援井 → T2 重型攻堅井 → T3 終局洲際核彈發射井");
        y += 26;

        for (int i = 0; i < WARHEAD_IDS.length; i++) {
            final String wid = WARHEAD_IDS[i];
            boolean sel = wid.equals(selectedWarhead);
            addStrandButton(rx + i * (col3W + gap), y, col3W, 20,
                    "[" + (sel ? "★" : "") + WARHEAD_LABELS[i] + "]",
                    sel ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true,
                    () -> this.selectedWarhead = wid,
                    "切換裝填與戰術轟炸彈種：" + WARHEAD_LABELS[i]);
        }
        y += 25;

        addStrandButton(rx, y, halfW, 23, "+ 裝填實彈入井 (" + warheadsLoaded + "/" + warheadCap + ")",
                StarfallCelesTheme.GREEN, warheadsLoaded < warheadCap,
                () -> sendTerminalAction("load_warhead", "{\"warhead\":\"" + selectedWarhead + "\"}"),
                "消耗統一金庫與精煉合金組裝彈頭並吊掛入垂直發射管");
        addStrandButton(rx + halfW + gap, y, halfW, 23, "☄ 戰術轟炸最近敵據點",
                StarfallCelesTheme.ACCENT_2, warheadsLoaded > 0,
                () -> sendTerminalAction("fire_tactical_strike", "{\"warhead\":\"" + selectedWarhead + "\"}"),
                "對戰術走廊前線敵軍據點或重型屍潮群發射精準導彈打擊");
        y += 29;

        boolean icbmReady = siloTier >= 3 && citadelBarrierDown && citadelShields <= 0 && icbmCooldownSec <= 0;
        String icbmText = icbmCooldownSec > 0
                ? ("☢ Path B 洲際核飛彈冷卻中 (" + icbmCooldownSec + "s)")
                : (icbmReady ? "☢ 發射 Path B 洲際核飛彈夷平敵方母巢！" : "☢ Path B 洲際核打擊 (需 T3 井 + 擊破敵內外護盾)");
        addStrandButton(rx, y, rw, 25, icbmText, StarfallCelesTheme.RED, icbmReady || (siloTier >= 3 && citadelBarrierDown),
                () -> {
                    sendTerminalAction("launch_icbm", "{\"path\":\"B\"}");
                    PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                            "citadel_icbm", "launch_icbm", terminalPos, outpostIdx, "{\"from\":\"missile_silo\"}"
                    ));
                },
                "終局勝利途徑 B：打通敵堡前哨鏈路並摧毀 4 座內城護盾塔後，可直接核平異變母巢！");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.fill(rx, ry, rx + rw, ry + 48, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 48, 6, StarfallCelesTheme.ACCENT_2);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "外環 21×21 導彈發射井 (已攔截原生英文 Ballistix 介面)  |  備彈 " + warheadsLoaded + "/" + warheadCap, rw - 12),
                rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
        String shieldInfo = "敵主堡外層鏈路: " + (citadelBarrierDown ? "已解除" : "封鎖中")
                + "  |  內城護盾雷射塔剩餘: " + citadelShields + " 座";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, shieldInfo, rw - 12),
                rx + 6, ry + 20, citadelBarrierDown && citadelShields == 0 ? StarfallCelesTheme.GREEN : StarfallCelesTheme.ACCENT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "提示：可配合 S16 軌道要塞巨砲遠距轟毀敵內城護盾塔，再發動洲際核平終局", rw - 12),
                rx + 6, ry + 34, StarfallCelesTheme.GRAY, false);
    }
}
