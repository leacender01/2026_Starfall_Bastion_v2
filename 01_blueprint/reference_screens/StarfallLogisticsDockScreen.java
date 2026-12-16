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
 * S08 B1 AE2 Central Logistics & South 9x5 Cargo Unload Dock (StarfallLogisticsDockScreen).
 *
 * <p>Enforces Ground Convoy Law (Charter Row 7):
 * Zero quantum remote ore teleportation from mining outposts; players or NPC armed convoys
 * deliver physical Refined Alloy Crates to this dock for 1-click unloading & settlement.
 */
public final class StarfallLogisticsDockScreen extends StarfallChiralBaseScreen {
    private int ae2Lv = 1;
    private int alloyStock = 0;
    private int techCoreStock = 0;
    private int hqCratesDeposited = 0;
    private int miningCratesReady = 0;

    public StarfallLogisticsDockScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallLogisticsDockScreen(BlockPos pos, int outpostIdx, String json) {
        super("S08", "logistics_dock", Component.literal("B1 中樞倉儲 & 南向 9×5 陸運卸貨月台"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.hqCratesDeposited = Math.max(0, tel.hqCratesDeposited());
            this.miningCratesReady = Math.max(0, tel.miningCratesReady());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("ae2Lv")) ae2Lv = Math.max(1, Math.min(5, obj.get("ae2Lv").getAsInt()));
            if (obj.has("alloyStock")) alloyStock = Math.max(0, obj.get("alloyStock").getAsInt());
            if (obj.has("techCoreStock")) techCoreStock = Math.max(0, obj.get("techCoreStock").getAsInt());
            if (obj.has("hqCratesDeposited")) hqCratesDeposited = Math.max(0, obj.get("hqCratesDeposited").getAsInt());
            if (obj.has("miningCratesReady")) miningCratesReady = Math.max(0, obj.get("miningCratesReady").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.FORTRESS;
    }

    @Override
    protected int echoModelTier() {
        return ae2Lv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // B1 AE2 倉儲核心 Lv" + ae2Lv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_ae2_logistics";
    }

    @Override
    protected String echoHoverHint() {
        return ae2Lv >= 5
                ? "B1 AE2 自動扣料中樞已達 Lv5 最高階"
                : ("直點模型：現場升階 B1 AE2 中樞倉儲 Lv" + ae2Lv + "→Lv" + (ae2Lv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            hqCratesDeposited = Math.max(hqCratesDeposited, tel.hqCratesDeposited());
            miningCratesReady = tel.miningCratesReady();
        }
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(4);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "倉儲階級",
                "Lv" + ae2Lv + "/5",
                Math.max(0.2F, ae2Lv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_ae2_logistics",
                "{\"targetLv\":" + Math.min(5, ae2Lv + 1) + "}",
                "直點光柱：升階 B1 AE2 自動扣料倉儲容量與卸貨倍率"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "科技核心",
                techCoreStock + "顆",
                Math.max(0.14F, Math.min(1.0F, techCoreStock / 16.0F)),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "upgrade_ae2_logistics",
                "{\"focus\":\"tech_core_vault\"}",
                "直點光柱：檢視／擴充突變科技核心保險庫 (" + techCoreStock + " 顆)"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "精煉合金",
                alloyStock + "個",
                Math.max(0.16F, Math.min(1.0F, alloyStock / 64.0F)),
                StarfallCelesTheme.ACCENT_2,
                "+",
                "pack_alloy_crate",
                "{}",
                "直點光柱：將庫存礦材壓鑄合成精煉合金錠（供外環巨型科技與半價升哨自動扣料）"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "累計入庫",
                hqCratesDeposited + "箱",
                Math.max(0.16F, Math.min(1.0F, hqCratesDeposited / 40.0F)),
                StarfallCelesTheme.GREEN,
                "▶",
                "unload_cargo_crate",
                "{\"source\":\"dock_9x5\"}",
                "直點光柱：立即結算南向 9×5 月台卡車與雙手肩扛的精煉合金貨箱"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean carrying = StarfallCarryRenderer.hasLocalCarry(Minecraft.getInstance());
        int y = ry + 62;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        addStrandButton(rx, y, rw, 26,
                carrying ? "📦 立即卸下肩扛精煉合金貨箱並結算入庫！" : "📦 一鍵卸下 9×5 月台卡車／肩扛貨箱入庫結算",
                carrying ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("unload_cargo_crate", "{\"source\":\"truck_and_carry\"}"),
                "自動掃描南向 9×5 卸貨月台停靠卡車後斗與玩家雙手搬運貨箱，匯入統一金庫與 AE2 合金池");
        y += 31;

        String upgText = ae2Lv >= 5
                ? "B1 AE2 中樞倉儲已滿階 (Lv5)"
                : ("▲ 現場升階 B1 AE2 自動扣料倉儲 (Lv" + ae2Lv + "→Lv" + (ae2Lv + 1) + ")");
        addStrandButton(rx, y, rw, 22, upgText, StarfallCelesTheme.ACCENT, ae2Lv < 5,
                () -> sendTerminalAction("upgrade_ae2_logistics", "{\"targetLv\":" + Math.min(5, ae2Lv + 1) + "}"),
                "基地內所有採購與建築升階皆直接從此 AE2 公共池自動扣料，免背滿石材跑腿");
        y += 27;

        addStrandButton(rx, y, halfW, 22, "冶煉壓鑄精煉合金", StarfallCelesTheme.ACCENT_2, true,
                () -> sendTerminalAction("pack_alloy_crate", "{}"),
                "將戰略原礦精煉為高階設施與雙軌前哨所需的精煉合金");
        addStrandButton(rx + halfW + gap, y, halfW, 22, "盤點公共資源明細", StarfallCelesTheme.CYAN_INFO, true,
                () -> sendTerminalAction("audit_ae2_stock", "{}"),
                "將 AE2 公共建材、精煉合金與突變核心庫存推送至戰情條");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        boolean carrying = StarfallCarryRenderer.hasLocalCarry(Minecraft.getInstance());
        gg.fill(rx, ry, rx + rw, ry + 56, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 56, 7,
                carrying ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN);

        String l1 = "精煉合金庫存: " + alloyStock + "  |  突變科技核心: " + techCoreStock + "  |  累計卸貨: " + hqCratesDeposited + " 箱";
        String l2 = "前線綠標 ■礦哨待運貨箱: " + miningCratesReady + " 箱（零野外量子傳礦，須經地面公路陸運返航）";
        String l3 = carrying ? "● 偵測到雙手正搬運戰略貨箱 — 點擊下方月台卸貨即可完成入庫！" : "● 將押運卡車駛入南向 9×5 黃黑月台區即可一鍵整車卸貨";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l1, rw - 12), rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l2, rw - 12), rx + 6, ry + 21, StarfallCelesTheme.CYAN_INFO, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l3, rw - 12), rx + 6, ry + 37,
                carrying ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, false);
    }
}
