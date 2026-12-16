package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S09 Field Hospital & Neural Cybernetics Surgery Terminal (StarfallCyberneticsScreen).
 * Top-left ECHO renders 3D Humanoid Point-Cloud Anatomy (ModelKind.CYBER).
 */
public final class StarfallCyberneticsScreen extends StarfallChiralBaseScreen {
    private static final String[] IMPLANT_IDS = {
            "gun_dmg", "max_hp", "move_speed", "reload_haste", "coag_regen", "recoil_armor"
    };
    private static final String[] IMPLANT_LABELS = {
            "視覺彈道晶片 (槍傷+)",
            "皮下鈦金骨架 (血量+)",
            "跟腱伺服肌群 (移速+)",
            "神經換彈迴路 (換彈+)",
            "奈米凝血幫浦 (自癒+)",
            "抗震外骨骼臂 (穩槍+)"
    };

    private int hospitalLv = 1;
    private int impGunLv = 0;
    private int impHpLv = 0;
    private int impSpdLv = 0;

    public StarfallCyberneticsScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallCyberneticsScreen(BlockPos pos, int outpostIdx, String json) {
        super("S09", "cybernetics", Component.literal("野戰醫療艙 & 六大部位神經義體強化終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("hospitalLv")) hospitalLv = Math.max(1, Math.min(5, obj.get("hospitalLv").getAsInt()));
            else if (obj.has("hqLevel")) hospitalLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
            if (obj.has("impGunLv")) impGunLv = Math.max(0, Math.min(5, obj.get("impGunLv").getAsInt()));
            if (obj.has("impHpLv")) impHpLv = Math.max(0, Math.min(5, obj.get("impHpLv").getAsInt()));
            if (obj.has("impSpdLv")) impSpdLv = Math.max(0, Math.min(5, obj.get("impSpdLv").getAsInt()));
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        return StarfallCelesTheme.GREEN;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.CYBER;
    }

    @Override
    protected int echoModelTier() {
        return hospitalLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 人體神經義體點雲解剖 T" + hospitalLv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_field_hospital";
    }

    @Override
    protected String echoHoverHint() {
        return hospitalLv >= 5
                ? "野戰義體醫療艙已達 T5 最高階"
                : ("直點人體點雲艙：現場升階醫療艙 T" + hospitalLv + "→T" + (hospitalLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(4);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "醫療艙階",
                "T" + hospitalLv + "/5",
                Math.max(0.2F, hospitalLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_field_hospital",
                "{\"targetTier\":" + Math.min(5, hospitalLv + 1) + "}",
                "直點光柱：現場升階野戰醫療艙 T" + hospitalLv + "→T" + Math.min(5, hospitalLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "槍械增傷",
                "Lv" + impGunLv,
                Math.max(0.16F, impGunLv / 5.0F),
                StarfallCelesTheme.ACCENT_2,
                "+",
                "upgrade_implant_gun_dmg",
                "{\"slot\":\"gun_dmg\"}",
                "直點光柱：植入／升階視覺彈道增傷義體"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "生命上限",
                "Lv" + impHpLv,
                Math.max(0.16F, impHpLv / 5.0F),
                StarfallCelesTheme.RED,
                "+",
                "upgrade_implant_hp",
                "{\"slot\":\"max_hp\"}",
                "直點光柱：植入／升階皮下鈦合金骨架生命上限"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "機動移速",
                "Lv" + impSpdLv,
                Math.max(0.16F, impSpdLv / 5.0F),
                StarfallCelesTheme.GREEN,
                "+",
                "upgrade_implant_speed",
                "{\"slot\":\"move_speed\"}",
                "直點光柱：植入／升階跟腱伺服肌群移動速度"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 30;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        addStrandButton(rx, y, rw, 23, "✚ 醫療艙全員滿血淨化 & 解除重傷流血負面狀態", StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("medbay_purify_all", "{}"),
                "立即恢復周圍小隊成員滿生命值並清除感染／流血減益");
        y += 28;

        String upgText = hospitalLv >= 5
                ? "野戰義體醫療艙已滿階 (T5)"
                : ("▲ 現場升階義體醫療艙 (T" + hospitalLv + "→T" + (hospitalLv + 1) + ")");
        addStrandButton(rx, y, rw, 20, upgText, StarfallCelesTheme.ACCENT, hospitalLv < 5,
                () -> sendTerminalAction("upgrade_field_hospital", "{\"targetTier\":" + Math.min(5, hospitalLv + 1) + "}"),
                "提高可植入義體階級上限與基地重生恢復效率");
        y += 27;

        // 6 Anatomical Implant Slots (2 columns x 3 rows)
        for (int i = 0; i < IMPLANT_IDS.length; i++) {
            final String slotId = IMPLANT_IDS[i];
            final String actionId = switch (slotId) {
                case "gun_dmg" -> "upgrade_implant_gun_dmg";
                case "max_hp" -> "upgrade_implant_hp";
                case "move_speed" -> "upgrade_implant_speed";
                default -> "upgrade_implant_slot";
            };
            int col = i % 2;
            int row = i / 2;
            addStrandButton(
                    rx + col * (halfW + gap),
                    y + row * 25,
                    halfW,
                    21,
                    IMPLANT_LABELS[i],
                    i < 3 ? StarfallCelesTheme.CYAN_INFO : StarfallCelesTheme.ACCENT_2,
                    true,
                    () -> sendTerminalAction(actionId, "{\"slot\":\"" + slotId + "\"}"),
                    "消耗統一金庫與科技核心強化部位：" + IMPLANT_LABELS[i]
            );
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "CelesTech 神經義體手術台 (醫療艙 T" + hospitalLv + ") — 死亡重生永久保留義體強化：", rw - 4),
                rx, ry + 4, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "可點擊左下立體光柱或下方六大解剖部位絲線直接強化：", rw - 4),
                rx, ry + 16, StarfallCelesTheme.GRAY, false);
    }
}
