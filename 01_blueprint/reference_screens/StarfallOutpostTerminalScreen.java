package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S18 Friendly Outpost Dual-Track Upgrade & 4-Specialization Terminal (StarfallOutpostTerminalScreen).
 *
 * <p>Preserves public constructor (BlockPos pos, int outpostIdx, String json).
 * Supports Pure-Copper vs Half-Copper+Steel dual-track T1->T5 upgrades and the 4 finalized
 * outpost specializations: bunker (防禦砲座) / medbay (野戰醫療) / mining (礦物開採 ■礦哨) / motor_depot (載具整備).
 */
public final class StarfallOutpostTerminalScreen extends StarfallChiralBaseScreen {
    private static final String[] SPEC_IDS = {"bunker", "medbay", "mining", "motor_depot"};
    private static final String[] SPEC_LABELS = {"防禦砲座", "野戰醫療", "■礦物開採", "載具整備"};

    private String outpostName = "";
    private String outpostOwner = "friendly";
    private int outpostLv = 1;
    private int upkeepPct = 100;
    private String specBranch = "none";
    private int garrisonCount = 0;
    private int garrisonCap = 4;
    private int nextUpgradeCost = 300;

    public StarfallOutpostTerminalScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallOutpostTerminalScreen(BlockPos pos, int outpostIdx, String json) {
        super("S18", "outpost", Component.literal("前線友軍前哨 — 雙軌升階 & 四大專精終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("outpostName") && !obj.get("outpostName").isJsonNull()) {
                outpostName = obj.get("outpostName").getAsString();
            }
            if (obj.has("outpostOwner") && !obj.get("outpostOwner").isJsonNull()) {
                outpostOwner = obj.get("outpostOwner").getAsString();
            }
            if (obj.has("outpostLv")) {
                outpostLv = Math.max(0, Math.min(5, obj.get("outpostLv").getAsInt()));
            } else if (obj.has("hqLevel")) {
                outpostLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
            }
            if (obj.has("upkeepPct")) upkeepPct = Math.max(0, Math.min(100, obj.get("upkeepPct").getAsInt()));
            if (obj.has("specBranch") && !obj.get("specBranch").isJsonNull()) {
                specBranch = obj.get("specBranch").getAsString();
            }
            if (obj.has("garrisonCount")) garrisonCount = Math.max(0, obj.get("garrisonCount").getAsInt());
            if (obj.has("garrisonCap")) garrisonCap = Math.max(1, obj.get("garrisonCap").getAsInt());
            if (obj.has("nextUpgradeCost")) nextUpgradeCost = Math.max(100, obj.get("nextUpgradeCost").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        if ("enemy".equalsIgnoreCase(outpostOwner)) return StarfallCelesTheme.RED;
        if ("mining".equalsIgnoreCase(specBranch)) return StarfallCelesTheme.GREEN;
        return StarfallCelesTheme.CYAN_INFO;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.OUTPOST;
    }

    @Override
    protected int echoModelTier() {
        return Math.max(1, outpostLv);
    }

    @Override
    protected String echoTopCaption() {
        String name = (outpostName == null || outpostName.isEmpty()) ? ("前哨 #" + Math.max(0, outpostIdx)) : outpostName;
        return "ECHO // " + name + " T" + outpostLv + "/5";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_outpost_t1_t5";
    }

    @Override
    protected String echoPrimaryPayloadJson() {
        return "{\"track\":\"pure_copper\",\"targetTier\":" + Math.min(5, outpostLv + 1) + "}";
    }

    @Override
    protected String echoHoverHint() {
        return outpostLv >= 5
                ? "此友軍前哨已達 T5 最高防禦規格"
                : ("直點 3D 前哨模型：純幣升階前哨 T" + outpostLv + "→T" + (outpostLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "前哨階級",
                "T" + outpostLv + "/5",
                Math.max(0.18F, outpostLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_outpost_t1_t5",
                "{\"track\":\"pure_copper\",\"targetTier\":" + Math.min(5, outpostLv + 1) + "}",
                "直點光柱：現場升階友軍前哨防線 T" + outpostLv + "→T" + Math.min(5, outpostLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "補給維持",
                upkeepPct + "%",
                Math.max(0.12F, upkeepPct / 100.0F),
                upkeepPct < 35 ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN,
                "+",
                "resupply_outpost_100",
                "{}",
                "直點光柱：一鍵補滿前哨補給維持度至 100% 並修復受損駐軍設施"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean friendly = !"enemy".equalsIgnoreCase(outpostOwner);
        int y = ry + 48;
        int gap = 4;
        int halfW = (rw - gap) / 2;
        int col4W = (rw - gap * 3) / 4;

        // Dual-Track T1 -> T5 Upgrade Buttons (Pure Copper vs Half Copper + Steel/Alloy)
        int halfCost = Math.max(50, nextUpgradeCost / 2);
        addStrandButton(rx, y, halfW, 23,
                outpostLv >= 5 ? "前哨已滿階 (T5)" : ("▲ 純幣升階 (" + StarfallHudClient.formatCoins(nextUpgradeCost) + ")"),
                StarfallCelesTheme.ACCENT, friendly && outpostLv < 5,
                () -> sendTerminalAction("upgrade_outpost_t1_t5",
                        "{\"track\":\"pure_copper\",\"targetTier\":" + Math.min(5, outpostLv + 1) + "}"),
                "軌道 1：全額由基地統一金庫支付銅幣立即升階前哨");

        addStrandButton(rx + halfW + gap, y, halfW, 23,
                outpostLv >= 5 ? "雙軌已滿階 (T5)" : ("▲ 半價幣+鋼 (" + StarfallHudClient.formatCoins(halfCost) + "+合金)"),
                StarfallCelesTheme.GREEN, friendly && outpostLv < 5,
                () -> sendTerminalAction("upgrade_outpost_t1_t5",
                        "{\"track\":\"half_copper_steel\",\"targetTier\":" + Math.min(5, outpostLv + 1) + "}"),
                "軌道 2：省下 50% 軍費，自動搭配 AE2 倉儲精煉鋼／合金升階前哨");
        y += 38;

        // 4 Finalized Outpost Specializations (bunker / medbay / mining / motor_depot)
        boolean canSpec = friendly && outpostLv >= 2;
        for (int i = 0; i < SPEC_IDS.length; i++) {
            final String spId = SPEC_IDS[i];
            boolean cur = spId.equalsIgnoreCase(specBranch);
            int col = "mining".equals(spId) ? StarfallCelesTheme.GREEN : StarfallCelesTheme.CYAN_INFO;
            addStrandButton(rx + i * (col4W + gap), y, col4W, 21,
                    "[" + (cur ? "★" : "") + SPEC_LABELS[i] + "]",
                    cur ? StarfallCelesTheme.ACCENT : col, canSpec && !cur,
                    () -> {
                        this.specBranch = spId;
                        sendTerminalAction("select_spec", "{\"spec\":\"" + spId + "\"}");
                    },
                    canSpec ? ("特化前哨為：" + SPEC_LABELS[i]) : "前哨達 T2 以上即可選定四大專精分支");
        }
        y += 28;

        // Maintenance, Armed Convoy & Mine Dock / Teleport Links
        addStrandButton(rx, y, halfW, 22, "+ 補滿維持度 & 修復駐軍", StarfallCelesTheme.GREEN, friendly,
                () -> {
                    upkeepPct = 100;
                    sendTerminalAction("resupply_outpost_100", "{}");
                },
                "修復前哨工事並將補給維持度拉滿至 100%");

        addStrandButton(rx + halfW + gap, y, halfW, 22, "⚑ 派遣前哨武裝車隊", StarfallCelesTheme.ACCENT_2, friendly,
                () -> sendTerminalAction("dispatch_convoy", "{}"),
                "派遣 NPC 武裝護衛車隊往返戰備公路運補");
        y += 27;

        boolean isMining = "mining".equalsIgnoreCase(specBranch);
        addStrandButton(rx, y, halfW, 21, "■ 開啟 S19 礦哨裝車月台", StarfallCelesTheme.GREEN, friendly && isMining,
                () -> {
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new StarfallMineOutpostDockScreen(terminalPos, outpostIdx, rawPayloadJson));
                    }
                },
                isMining ? "開啟綠標 ■礦哨深鑽產能與精煉合金貨箱裝車介面" : "特化為「■礦物開採」或於綠標礦哨月台即可操作");

        addStrandButton(rx + halfW + gap, y, halfW, 21, "⌖ 開啟 S03 戰區折躍地圖", StarfallCelesTheme.CYAN_INFO, true,
                () -> {
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new StarfallTpMapScreen(terminalPos, rawPayloadJson));
                    }
                },
                "開啟全息立體光束折躍地圖（攜帶合金貨箱期間禁止折躍）");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        String specZh = switch (specBranch.toLowerCase()) {
            case "bunker" -> "防禦砲座";
            case "medbay" -> "野戰醫療";
            case "mining" -> "■礦物開採 (綠標礦哨)";
            case "motor_depot" -> "載具整備";
            default -> "標準綜合型 (T2 解鎖四大專精)";
        };
        gg.fill(rx, ry, rx + rw, ry + 42, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 42, 6, fieldAccentColor());

        String title = (outpostName == null || outpostName.isEmpty())
                ? ("前哨陣地 #" + Math.max(0, outpostIdx)) : outpostName;
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                title + " (" + terminalPos.toShortString() + ")  |  駐軍 " + garrisonCount + "/" + garrisonCap + " 名", rw - 12),
                rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "當前專精: " + specZh + "  |  補給維持度: " + upkeepPct + "%", rw - 12),
                rx + 6, ry + 22, "mining".equalsIgnoreCase(specBranch) ? StarfallCelesTheme.GREEN : StarfallCelesTheme.CYAN_INFO, false);

        gg.drawString(this.font, "四大前哨專精定案（防禦砲座／野戰醫療／■礦物開採／載具整備）：",
                rx, ry + 48 + 25, StarfallCelesTheme.ACCENT, false);
    }
}
