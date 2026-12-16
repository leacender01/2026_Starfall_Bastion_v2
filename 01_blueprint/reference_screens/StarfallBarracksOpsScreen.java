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
 * S10 Garrison Barracks, Personal Squad Guards & Daytime Contracts (StarfallBarracksOpsScreen).
 */
public final class StarfallBarracksOpsScreen extends StarfallChiralBaseScreen {
    private static final String[] STANCE_IDS = {"hold", "follow", "outpost", "recall"};
    private static final String[] STANCE_LABELS = {"固守城門", "跟隨護衛", "協防前哨", "緊急召回"};

    private int barracksLv = 1;
    private int guardCount = 0;
    private int guardCap = 6;
    private String squadOrder = "hold";
    private boolean contractActive = false;
    private String contractType = "nest_clearout";
    private int contractProgress = 0;
    private int contractGoal = 1;

    public StarfallBarracksOpsScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallBarracksOpsScreen(BlockPos pos, int outpostIdx, String json) {
        super("S10", "barracks", Component.literal("駐軍兵營 — 個人隨從衛隊 & 白晝戰術契約"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.guardCount = Math.max(0, tel.guardCount());
            if (tel.squadOrder() != null && !tel.squadOrder().isEmpty()) {
                this.squadOrder = tel.squadOrder();
            }
            this.contractActive = tel.contractActive();
            if (tel.contractType() != null) this.contractType = tel.contractType();
            this.contractProgress = tel.contractProgress();
            this.contractGoal = Math.max(1, tel.contractGoal());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("barracksLv")) barracksLv = Math.max(1, Math.min(5, obj.get("barracksLv").getAsInt()));
            else if (obj.has("hqLevel")) barracksLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
            if (obj.has("guardCount")) guardCount = Math.max(0, obj.get("guardCount").getAsInt());
            if (obj.has("guardCap")) guardCap = Math.max(2, obj.get("guardCap").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.FORTRESS;
    }

    @Override
    protected int echoModelTier() {
        return barracksLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 駐軍兵營 T" + barracksLv + " 衛隊編制";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_barracks";
    }

    @Override
    protected String echoHoverHint() {
        return barracksLv >= 5
                ? "駐軍兵營已達 T5 最高階"
                : ("直點模型：現場升階駐軍兵營 T" + barracksLv + "→T" + (barracksLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            guardCount = tel.guardCount();
            if (tel.squadOrder() != null && !tel.squadOrder().isEmpty()) squadOrder = tel.squadOrder();
            contractActive = tel.contractActive();
            contractProgress = tel.contractProgress();
            contractGoal = Math.max(1, tel.contractGoal());
        }
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "兵營階級",
                "T" + barracksLv + "/5",
                Math.max(0.2F, barracksLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_barracks",
                "{\"targetTier\":" + Math.min(5, barracksLv + 1) + "}",
                "直點光柱：現場升階駐軍兵營 T" + barracksLv + "→T" + Math.min(5, barracksLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "個人衛隊",
                guardCount + "/" + guardCap,
                Math.max(0.15F, Math.min(1.0F, (float) guardCount / Math.max(1, guardCap))),
                StarfallCelesTheme.CYAN_INFO,
                "+",
                "hire_shield_guard",
                "{\"unit\":\"shield_guard\"}",
                "直點光柱：立即招募重盾防暴衛兵加入個人護衛編制"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "白晝契約",
                contractActive ? (contractProgress + "/" + contractGoal) : "可接取",
                contractActive ? Math.max(0.2F, Math.min(1.0F, (float) contractProgress / contractGoal)) : 0.28F,
                StarfallCelesTheme.GREEN,
                "▶",
                "accept_or_finish_contract",
                contractActive ? "{\"op\":\"claim_or_status\"}" : "{\"op\":\"accept\",\"type\":\"nest_clearout\"}",
                "直點光柱：接取或結算當前白晝賞金戰術契約"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 30;
        int gap = 4;
        int col2W = (rw - gap) / 2;
        int col3W = (rw - gap * 2) / 3;
        int col4W = (rw - gap * 3) / 4;

        String upgText = barracksLv >= 5
                ? "駐軍兵營已滿階 (T5)"
                : ("▲ 現場升階駐軍兵營 (T" + barracksLv + "→T" + (barracksLv + 1) + ")");
        addStrandButton(rx, y, rw, 20, upgText, StarfallCelesTheme.ACCENT, barracksLv < 5,
                () -> sendTerminalAction("upgrade_barracks", "{\"targetTier\":" + Math.min(5, barracksLv + 1) + "}"),
                "提升隨從護衛防具武器階級與駐軍編制上限");
        y += 24;

        // 3 Guard Archetypes Recruitment
        addStrandButton(rx, y, col3W, 21, "[+ 重盾衛兵]", StarfallCelesTheme.CYAN_INFO, guardCount < guardCap,
                () -> sendTerminalAction("hire_shield_guard", "{\"unit\":\"shield_guard\"}"),
                "招募前排防爆盾衛吸引屍潮仇恨");
        addStrandButton(rx + col3W + gap, y, col3W, 21, "[+ 連弩射手]", StarfallCelesTheme.GREEN, guardCount < guardCap,
                () -> sendTerminalAction("hire_crossbow_guard", "{\"unit\":\"crossbow_guard\"}"),
                "招募中距離壓制連弩衛兵");
        addStrandButton(rx + (col3W + gap) * 2, y, col3W, 21, "[+ 精銳步槍]", StarfallCelesTheme.ACCENT_2, barracksLv >= 2 && guardCount < guardCap,
                () -> sendTerminalAction("hire_rifle_guard", "{\"unit\":\"rifle_guard\"}"),
                "招募配備制式步槍的高火力隨從 (T2+)");
        y += 37;

        // 4 Squad Stances
        for (int i = 0; i < STANCE_IDS.length; i++) {
            final String st = STANCE_IDS[i];
            boolean cur = st.equalsIgnoreCase(squadOrder);
            String lbl = "[" + (cur ? "●" : "") + STANCE_LABELS[i] + "]";
            addStrandButton(rx + i * (col4W + gap), y, col4W, 20, lbl,
                    cur ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.CYAN_INFO, true,
                    () -> {
                        this.squadOrder = st;
                        sendTerminalAction("set_squad_stance", "{\"stance\":\"" + st + "\"}");
                    },
                    "切換個人護衛小隊戰術姿態：" + STANCE_LABELS[i]);
        }
        y += 37;

        // Daytime Tactical Contracts
        addStrandButton(rx, y, col2W, 22, "接取：異變巢穴清剿", StarfallCelesTheme.ACCENT_2, !contractActive,
                () -> sendTerminalAction("accept_or_finish_contract", "{\"op\":\"accept\",\"type\":\"nest_clearout\"}"),
                "白晝掃蕩周邊異變巢穴賺取高額統一金庫賞金與科技核心");
        addStrandButton(rx + col2W + gap, y, col2W, 22, "接取：武裝車隊護航", StarfallCelesTheme.GREEN, !contractActive,
                () -> sendTerminalAction("accept_or_finish_contract", "{\"op\":\"accept\",\"type\":\"convoy_escort\"}"),
                "護送礦點哨站精煉合金貨箱車隊安全返抵 B1 月台");
        y += 26;

        addStrandButton(rx, y, rw, 20,
                contractActive ? "結算 / 放棄當前進行中契約 (" + contractProgress + "/" + contractGoal + ")" : "同步契約情報至戰情跑馬燈",
                contractActive ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, true,
                () -> sendTerminalAction("accept_or_finish_contract",
                        contractActive ? "{\"op\":\"finish_or_abandon\"}" : "{\"op\":\"status\"}"),
                "完成目標可領取統一金庫獎勵，或放棄當前契約重新接取");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        String top = "個人隨從編制: " + guardCount + "/" + guardCap + " 名  |  當前姿態: " + squadOrder.toUpperCase();
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, top, rw - 4),
                rx, ry + 4, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, "招募隨從衛隊（盾衛／連弩／步槍）：", rx, ry + 16, StarfallCelesTheme.GRAY, false);

        int stanceHeaderY = ry + 30 + 24 + 24;
        gg.drawString(this.font, "四姿態戰術指令切換：", rx, stanceHeaderY, StarfallCelesTheme.CYAN_INFO, false);

        int contractHeaderY = stanceHeaderY + 37;
        String cLine = contractActive
                ? ("進行中戰術契約 [" + contractType + "] 進度 " + contractProgress + "/" + contractGoal)
                : "白晝戰術賞金契約（完成直入基地統一金庫）：";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, cLine, rw - 4),
                rx, contractHeaderY, contractActive ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, false);
    }
}
