package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S17 Outer 21x21 Modular Tactical Support Pad (StarfallOuterSupportPadScreen).
 * Supports Lv1 -> Lv3 pad upgrade and onsite hot-swap retrofit across 5 specialized support arrays.
 */
public final class StarfallOuterSupportPadScreen extends StarfallChiralBaseScreen {
    private static final String[] ARRAY_IDS = {
            "fuel_refinery",
            "ammo_container",
            "emp_substation",
            "bio_quarantine",
            "fire_control"
    };
    private static final String[] ARRAY_TITLES = {
            "1. 燃油精煉陣列 (車隊移速與載具冷卻加速)",
            "2. 彈藥貨櫃陣列 (全基地虛擬彈藥合成減免)",
            "3. EMP 變電陣列 (周界緩速電網與電容備援)",
            "4. 生醫防疫陣列 (基地範圍自動緩癒與抗感染)",
            "5. 遠程火控陣列 (全基地哨戒砲塔射程與精準加成)"
    };

    private int padLv = 1;
    private String slotCode = "S6";
    private String activeArray = "fuel_refinery";

    public StarfallOuterSupportPadScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallOuterSupportPadScreen(BlockPos pos, int outpostIdx, String json) {
        super("S17", "outer_support", Component.literal("外環 21×21 戰術支援地塊 — 五大陣列熱插拔終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("padLv")) padLv = Math.max(1, Math.min(3, obj.get("padLv").getAsInt()));
            if (obj.has("slotCode") && !obj.get("slotCode").isJsonNull()) slotCode = obj.get("slotCode").getAsString();
            if (obj.has("activeArray") && !obj.get("activeArray").isJsonNull()) activeArray = obj.get("activeArray").getAsString();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.OUTPOST;
    }

    @Override
    protected int echoModelTier() {
        return padLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 21×21 支援陣列 [" + slotCode + "] Lv" + padLv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_support_pad_lv1_3";
    }

    @Override
    protected String echoHoverHint() {
        return padLv >= 3
                ? ("外環支援地塊 [" + slotCode + "] 已達 Lv3 最高階")
                : ("直點 3D 陣列：現場升階支援地塊 Lv" + padLv + "→Lv" + (padLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(1);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "支援陣列",
                "Lv" + padLv + "/3",
                Math.max(0.28F, padLv / 3.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_support_pad_lv1_3",
                "{\"slot\":\"" + slotCode + "\",\"targetLv\":" + Math.min(3, padLv + 1) + "}",
                "直點光柱：現場升階 21×21 支援陣列地塊 Lv" + padLv + "→Lv" + Math.min(3, padLv + 1)
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 34;

        String upgText = padLv >= 3
                ? ("支援地塊 [" + slotCode + "] 已滿階 (Lv3 改建免折舊)")
                : ("▲ 現場升階 21×21 支援地塊 [" + slotCode + "] (Lv" + padLv + " → Lv" + (padLv + 1) + ")");
        addStrandButton(rx, y, rw, 22, upgText, StarfallCelesTheme.ACCENT, padLv < 3,
                () -> sendTerminalAction("upgrade_support_pad_lv1_3",
                        "{\"slot\":\"" + slotCode + "\",\"targetLv\":" + Math.min(3, padLv + 1) + "}"),
                "強化此 21×21 支援地塊的增益幅度，原地熱插拔切換陣列時完整保留地塊階級！");
        y += 30;

        int rowStep = Math.max(22, Math.min(27, (ry + rh - 10 - y) / 5));
        for (int i = 0; i < ARRAY_IDS.length; i++) {
            final String aid = ARRAY_IDS[i];
            boolean cur = aid.equalsIgnoreCase(activeArray);
            String lbl = (cur ? "● [運行中] " : "↻ 改建為：") + ARRAY_TITLES[i];
            addStrandButton(rx, y + i * rowStep, rw, rowStep - 3, lbl,
                    cur ? StarfallCelesTheme.GREEN : StarfallCelesTheme.CYAN_INFO, !cur,
                    () -> {
                        this.activeArray = aid;
                        sendTerminalAction("hotswap_support_array",
                                "{\"slot\":\"" + slotCode + "\",\"arrayType\":\"" + aid + "\"}");
                    },
                    "於 21×21 地塊原地熱插拔重構 Structurize 支援模組：" + ARRAY_TITLES[i]);
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "外環 21×21 模組化支援地塊 [" + slotCode + "]  |  當前階級: Lv" + padLv + "/3", rw - 4),
                rx, ry + 4, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "支援五大後勤／火控陣列原地熱插拔改建（保留地塊等級）：", rw - 4),
                rx, ry + 17, StarfallCelesTheme.GRAY, false);
    }
}
