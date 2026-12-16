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
 * S16 Outer 21x21 Twin-Barrel CBC Orbital Stellar Fortress Super-Cannon (StarfallStellarCannonScreen).
 * Provides long-range Chiral beam lock-on bombardment against the Enemy Citadel's 4 Inner Shield Laser Towers.
 */
public final class StarfallStellarCannonScreen extends StarfallChiralBaseScreen {
    private boolean cannonBuilt = true;
    private int cannonLv = 1;
    private int shellsReady = 2;
    private int citadelShieldsAlive = 4;
    private boolean citadelBarrierDown = false;
    private int fireCooldownSec = 0;

    public StarfallStellarCannonScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallStellarCannonScreen(BlockPos pos, int outpostIdx, String json) {
        super("S16", "stellar_cannon", Component.literal("外環雙連裝 CBC 軌道要塞巨砲 & 敵護盾塔遠距狙擊"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.citadelShieldsAlive = Math.max(0, tel.enemyBatteriesAlive());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("cannonBuilt")) cannonBuilt = obj.get("cannonBuilt").getAsBoolean();
            if (obj.has("cannonLv")) cannonLv = Math.max(1, Math.min(3, obj.get("cannonLv").getAsInt()));
            if (obj.has("shellsReady")) shellsReady = Math.max(0, obj.get("shellsReady").getAsInt());
            if (obj.has("citadelShields")) citadelShieldsAlive = Math.max(0, obj.get("citadelShields").getAsInt());
            if (obj.has("citadelBarrierDown")) citadelBarrierDown = obj.get("citadelBarrierDown").getAsBoolean();
            if (obj.has("overdriveCooldownSec")) fireCooldownSec = Math.max(0, obj.get("overdriveCooldownSec").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        return isAlertMode() ? StarfallCelesTheme.RED : StarfallCelesTheme.ACCENT;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.TURRET;
    }

    @Override
    protected int echoModelTier() {
        return cannonLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 雙連裝超長管軌道巨砲 T" + cannonLv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "build_or_fire_cannon";
    }

    @Override
    protected String echoHoverHint() {
        return !cannonBuilt
                ? "直點 3D 砲塔模型：現場建置雙連裝 CBC 軌道要塞巨砲"
                : ("直點 3D 砲塔模型：升階軌道巨砲電磁加速軌 T" + cannonLv + "→T" + Math.min(3, cannonLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "巨砲階級",
                cannonBuilt ? ("T" + cannonLv + "/3") : "待建置",
                cannonBuilt ? Math.max(0.3F, cannonLv / 3.0F) : 0.15F,
                StarfallCelesTheme.ACCENT,
                "▲",
                "build_or_fire_cannon",
                cannonBuilt ? ("{\"op\":\"upgrade\",\"targetTier\":" + Math.min(3, cannonLv + 1) + "}") : "{\"op\":\"build\"}",
                "直點光柱：現場建置或升階雙連裝 CBC 軌道要塞巨砲"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "敵護盾塔",
                citadelShieldsAlive + "/4座",
                Math.max(0.15F, citadelShieldsAlive / 4.0F),
                StarfallCelesTheme.RED,
                "▶",
                "fire_enemy_shield_tower",
                "{\"towerIndex\":0}",
                "直點光柱：發射超視距重型穿甲彈轟擊敵主堡內城護盾雷射塔"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        boolean blackout = isAlertMode();
        int y = ry + 54;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        String buildText = !cannonBuilt
                ? "▲ 現場建置雙連裝超長管 CBC 軌道要塞巨砲"
                : (cannonLv >= 3 ? "軌道要塞巨砲已達 T3 終局規格" : ("▲ 升階巨砲電磁加速炮身 (T" + cannonLv + " → T" + (cannonLv + 1) + ")"));
        addStrandButton(rx, y, rw, 22, buildText, StarfallCelesTheme.ACCENT, !cannonBuilt || cannonLv < 3,
                () -> sendTerminalAction("build_or_fire_cannon",
                        cannonBuilt ? ("{\"op\":\"upgrade\",\"targetTier\":" + Math.min(3, cannonLv + 1) + "}") : "{\"op\":\"build\"}"),
                "外環 S4 巨型火砲陣地，可跨戰區直接狙擊敵主堡內城護盾塔");
        y += 27;

        addStrandButton(rx, y, halfW, 22, "+ 裝填鎢芯重型軌道砲彈 (" + shellsReady + "發)",
                StarfallCelesTheme.GREEN, cannonBuilt,
                () -> {
                    shellsReady++;
                    sendTerminalAction("load_stellar_shell", "{}");
                },
                "從 AE2 倉儲扣取精煉合金與火藥壓裝超長程軌道穿甲彈");
        addStrandButton(rx + halfW + gap, y, halfW, 22, "☄ 齊射轟擊前線重裝屍潮",
                StarfallCelesTheme.ACCENT_2, cannonBuilt && !blackout && shellsReady > 0,
                () -> sendTerminalAction("build_or_fire_cannon", "{\"op\":\"fire_barrage\"}"),
                "對戰術走廊敵軍集結區發動雙連裝超視距重砲齊射");
        y += 32;

        // 4 Enemy Citadel Inner Shield Laser Towers Lock-On Buttons (2x2)
        String[] quads = {"東北護盾塔 #1", "東南護盾塔 #2", "西南護盾塔 #3", "西北護盾塔 #4"};
        for (int i = 0; i < 4; i++) {
            final int towerIdx = i + 1;
            int col = i % 2;
            int row = i / 2;
            boolean canFire = cannonBuilt && !blackout && citadelBarrierDown && fireCooldownSec <= 0;
            addStrandButton(
                    rx + col * (halfW + gap),
                    y + row * 24,
                    halfW,
                    21,
                    "⌖ 狙擊" + quads[i],
                    StarfallCelesTheme.RED,
                    canFire,
                    () -> sendTerminalAction("fire_enemy_shield_tower", "{\"towerIndex\":" + towerIdx + "}"),
                    citadelBarrierDown
                            ? ("開羅爾光束鎖定轟炸敵主堡內城 " + quads[i])
                            : "需先沿戰備公路奪取前哨連通敵主堡，解除外層護盾鎖定後才可砲擊內城護盾塔"
            );
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        boolean blackout = isAlertMode();
        gg.fill(rx, ry, rx + rw, ry + 48, blackout ? 0x662B0B13 : 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 48, 6, blackout ? StarfallCelesTheme.RED : StarfallCelesTheme.ACCENT);

        String l1 = blackout
                ? "⚠ 電網天災斷電中：軌道巨砲電磁推進線圈暫停充能！"
                : ("外環 S4 軌道要塞巨砲  |  備彈: " + shellsReady + " 發  |  敵內城護盾塔剩餘: " + citadelShieldsAlive + " / 4 座");
        String l2 = citadelBarrierDown
                ? "● 敵主堡外層戰線鏈路已打通！可於下方直接鎖定轟毀 4 座內城護盾雷射塔："
                : "● 外層力場鎖定中：請先沿公路佔領連往敵主堡的前哨鏈路，即可解鎖遠距狙擊";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l1, rw - 12),
                rx + 6, ry + 7, blackout ? StarfallCelesTheme.RED : StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, l2, rw - 12),
                rx + 6, ry + 24, citadelBarrierDown ? StarfallCelesTheme.GREEN : StarfallCelesTheme.CYAN_INFO, false);

        gg.drawString(this.font, "敵主堡內城 4 座護盾雷射塔遠距開羅爾鎖定：", rx, ry + 54 + 27 + 22, StarfallCelesTheme.RED, false);
    }
}
