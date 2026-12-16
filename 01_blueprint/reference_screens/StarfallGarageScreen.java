package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S06 Heavy Vehicle Hangar & Convoy Garage Terminal (StarfallGarageScreen).
 * Preserves public constructor (BlockPos pos, int outpostIdx, String json) while upgrading to CHIRAL-ECHO.
 */
public final class StarfallGarageScreen extends StarfallChiralBaseScreen {
    private int hangarLv = 1;
    private int fleetUsed = 0;
    private int fleetCap = 3;
    private int activeTrucks = 0;
    private int activeTanks = 0;
    private int activeHelis = 0;
    private int garageSpawnCooldownSec = 0;
    private int convoyHaltedCount = 0;

    public StarfallGarageScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallGarageScreen(BlockPos pos, int outpostIdx, String json) {
        super("S06", "garage", Component.literal("重裝載具機庫與陸運車隊整備終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("hangarLv")) hangarLv = Math.max(0, Math.min(5, obj.get("hangarLv").getAsInt()));
            else if (obj.has("hqLevel")) hangarLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
            if (obj.has("fleetUsed")) fleetUsed = Math.max(0, obj.get("fleetUsed").getAsInt());
            if (obj.has("fleetCap")) fleetCap = Math.max(1, obj.get("fleetCap").getAsInt());
            if (obj.has("activeTrucks")) activeTrucks = Math.max(0, obj.get("activeTrucks").getAsInt());
            if (obj.has("activeTanks")) activeTanks = Math.max(0, obj.get("activeTanks").getAsInt());
            if (obj.has("activeHelis")) activeHelis = Math.max(0, obj.get("activeHelis").getAsInt());
            if (obj.has("garageSpawnCooldownSec")) garageSpawnCooldownSec = Math.max(0, obj.get("garageSpawnCooldownSec").getAsInt());
            if (obj.has("convoyHaltedCount")) convoyHaltedCount = Math.max(0, obj.get("convoyHaltedCount").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected boolean isAlertMode() {
        return convoyHaltedCount > 0 || super.isAlertMode();
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.FORTRESS;
    }

    @Override
    protected int echoModelTier() {
        return Math.max(1, hangarLv);
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 重裝機庫 T" + hangarLv + " 整備坪";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_airpad_radar";
    }

    @Override
    protected String echoHoverHint() {
        return hangarLv >= 5
                ? "重裝機庫與旋翼坪已達 T5 最高階"
                : ("直點模型：現場升階重裝機庫 T" + hangarLv + "→T" + (hangarLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "機庫階級",
                "T" + hangarLv + "/5",
                Math.max(0.18F, hangarLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_airpad_radar",
                "{\"targetTier\":" + Math.min(5, hangarLv + 1) + "}",
                "直點光柱：現場升階重裝機庫與旋翼停機坪 T" + hangarLv + "→T" + Math.min(5, hangarLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "現役車隊",
                fleetUsed + "/" + fleetCap,
                Math.max(0.15F, Math.min(1.0F, (float) fleetUsed / Math.max(1, fleetCap))),
                fleetUsed >= fleetCap ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO,
                "+",
                "spawn_pickup_vehicle",
                "{\"vehicle\":\"pickup\"}",
                "直點光柱：立即出庫部署武裝偵察皮卡"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 48;
        int gap = 5;
        int halfW = (rw - gap) / 2;
        String cdTag = garageSpawnCooldownSec > 0 ? (" (" + garageSpawnCooldownSec + "s)") : "";

        String upgText = hangarLv >= 5 ? "重裝機庫已滿階 (T5)" : ("▲ 現場升階重裝機庫 (T" + hangarLv + "→T" + (hangarLv + 1) + ")");
        addStrandButton(rx, y, rw, 21, upgText, StarfallCelesTheme.ACCENT, hangarLv < 5,
                () -> sendTerminalAction("upgrade_airpad_radar", "{\"targetTier\":" + Math.min(5, hangarLv + 1) + "}"),
                "擴充全隊載具編制上限並解鎖裝甲戰車／旋翼直升機");
        y += 26;

        addStrandButton(rx, y, halfW, 24, "部署武裝皮卡" + cdTag, StarfallCelesTheme.CYAN_INFO, fleetUsed < fleetCap,
                () -> sendTerminalAction("spawn_pickup_vehicle", "{\"vehicle\":\"pickup\"}"),
                "快速機動偵察與單箱精煉合金押運皮卡");
        addStrandButton(rx + halfW + gap, y, halfW, 24, "部署押運重卡" + cdTag, StarfallCelesTheme.ACCENT, fleetUsed < fleetCap,
                () -> sendTerminalAction("garage_spawn", "{\"vehicle\":\"heavy_truck\"}"),
                "高載重礦哨精煉合金貨箱陸運專用重卡");
        y += 29;

        addStrandButton(rx, y, halfW, 24, "部署裝甲戰車 (T2+)" + cdTag, StarfallCelesTheme.ACCENT_2, hangarLv >= 2 && fleetUsed < fleetCap,
                () -> sendTerminalAction("spawn_armored_apc", "{\"vehicle\":\"armored_apc\"}"),
                "配備重機砲與防爆裝甲的戰線突擊載具");
        addStrandButton(rx + halfW + gap, y, halfW, 24, "部署武裝直升機 (T4+)" + cdTag, StarfallCelesTheme.GREEN, hangarLv >= 4 && fleetUsed < fleetCap,
                () -> sendTerminalAction("garage_spawn", "{\"vehicle\":\"attack_heli\"}"),
                "旋翼空中火力護航（空域封印禁定翼噴射機，開放旋翼機）");
        y += 29;

        addStrandButton(rx, y, halfW, 22, "遠端拖吊空載具 (Tow)", StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("tow_empty_vehicles", "{\"mode\":\"garage_tow\"}"),
                "將野外受困或無人駕駛的空載具無損拖吊回庫並釋放編制名額");
        addStrandButton(rx + halfW + gap, y, halfW, 22, "切換機庫防爆捲門", StarfallCelesTheme.CYAN_INFO, true,
                () -> sendTerminalAction("toggle_hangar_door", "{}"),
                "開啟或封閉機庫車道裝甲閘門");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.fill(rx, ry, rx + rw, ry + 42, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 42, 6,
                convoyHaltedCount > 0 ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO);

        String line1 = "現役載具編制: " + fleetUsed + " / " + fleetCap + " 台  |  輪式 " + activeTrucks
                + " ・ 裝甲 " + activeTanks + " ・ 旋翼 " + activeHelis;
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, line1, rw - 12),
                rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);

        String line2 = convoyHaltedCount > 0
                ? ("⚠ SOS 警報：目前有 " + convoyHaltedCount + " 支護衛運礦車隊遇襲受阻，請立即出車馳援！")
                : "空載具永不自爆；礦哨精煉合金貨箱請裝載上卡車經戰備公路運回 B1 月台";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, line2, rw - 12),
                rx + 6, ry + 22, convoyHaltedCount > 0 ? StarfallCelesTheme.RED : StarfallCelesTheme.GRAY, false);
    }
}
