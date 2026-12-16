package com.starfall.bridge.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * S13 Outer 21x21 Orbital Freight Rocket Shipyard (StarfallOrbitalShipyardScreen).
 * Launches surplus strategic ores into orbit in exchange for unified treasury copper,
 * rocket components, and 3 global interstellar researches.
 */
public final class StarfallOrbitalShipyardScreen extends StarfallChiralBaseScreen {
    private static final String[] RES_IDS = {"orbital_drop_pod", "orbital_sat_recon", "orbital_ion_overwatch"};
    private static final String[] RES_NAMES = {
            "I. 重裝空投艙雙倍載重協議",
            "II. 同步軌道全天候特感透視標定",
            "III. 天基離子護航火力網解鎖"
    };

    private int shipyardLv = 1;
    private int orbitalExports = 0;
    private int fuelPct = 100;
    private int alloyStock = 0;
    private final Set<String> unlockedRes = new HashSet<>();

    public StarfallOrbitalShipyardScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallOrbitalShipyardScreen(BlockPos pos, int outpostIdx, String json) {
        super("S13", "orbital_shipyard", Component.literal("外環太空船塢 — 貨運火箭三節推進 & 星際科研"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.orbitalExports = Math.max(0, tel.orbitalExports());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("shipyardLv")) shipyardLv = Math.max(1, Math.min(3, obj.get("shipyardLv").getAsInt()));
            if (obj.has("orbitalExports")) orbitalExports = Math.max(0, obj.get("orbitalExports").getAsInt());
            if (obj.has("fuelPct")) fuelPct = Math.max(0, Math.min(100, obj.get("fuelPct").getAsInt()));
            if (obj.has("alloyStock")) alloyStock = Math.max(0, obj.get("alloyStock").getAsInt());
            if (obj.has("unlockedTechs") && obj.get("unlockedTechs").isJsonArray()) {
                JsonArray arr = obj.getAsJsonArray("unlockedTechs");
                for (JsonElement el : arr) {
                    if (el != null && !el.isJsonNull()) unlockedRes.add(el.getAsString());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.ROCKET;
    }

    @Override
    protected int echoModelTier() {
        return shipyardLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 貨運火箭三節推進分解 T" + shipyardLv;
    }

    @Override
    protected String echoPrimaryActionId() {
        return "launch_orbital_export";
    }

    @Override
    protected String echoPrimaryPayloadJson() {
        return "{\"cargo\":\"surplus_ore\"}";
    }

    @Override
    protected String echoHoverHint() {
        return "直點三節火箭：發射盈餘礦石換取金庫巨額軍費與星際遙測晶片";
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) orbitalExports = Math.max(orbitalExports, tel.orbitalExports());

        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "軌道貿易",
                orbitalExports + "次",
                Math.max(0.22F, Math.min(1.0F, 0.22F + orbitalExports * 0.1F)),
                StarfallCelesTheme.ACCENT,
                "▶",
                "launch_orbital_export",
                "{\"cargo\":\"surplus_ore\"}",
                "直點光柱：發射貨運火箭出口盈餘戰略礦，換取統一金庫銅幣與火箭組件"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "推進燃料",
                fuelPct + "%",
                Math.max(0.18F, fuelPct / 100.0F),
                StarfallCelesTheme.CYAN_INFO,
                "▶",
                "launch_orbital_export",
                "{\"cargo\":\"alloy_high_yield\"}",
                "直點光柱：發射高純度精煉合金貨艙換取雙倍軌道科研晶片"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 48;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        addStrandButton(rx, y, halfW, 24, "🚀 發射盈餘礦石貿易艙", StarfallCelesTheme.ACCENT, true,
                () -> sendTerminalAction("launch_orbital_export", "{\"cargo\":\"surplus_ore\"}"),
                "出口 AE2 倉儲盈餘原礦換取大量基地統一金庫軍費與遙測晶片");
        addStrandButton(rx + halfW + gap, y, halfW, 24, "🚀 發射精煉合金高價艙", StarfallCelesTheme.ACCENT_2, true,
                () -> sendTerminalAction("launch_orbital_export", "{\"cargo\":\"refined_alloy\"}"),
                "出口精煉合金批次換取高階火箭推進組件與巨額賞金");
        y += 29;

        String upgLbl = shipyardLv >= 3
                ? "軌道船塢發射架已滿階 (T3)"
                : ("▲ 升階軌道船塢整流罩與燃料塔 (T" + shipyardLv + "→T" + (shipyardLv + 1) + ")");
        addStrandButton(rx, y, rw, 20, upgLbl, StarfallCelesTheme.CYAN_INFO, shipyardLv < 3,
                () -> sendTerminalAction("upgrade_shipyard_t1_t3", "{\"targetTier\":" + Math.min(3, shipyardLv + 1) + "}"),
                "縮短火箭整備冷卻並提高每次軌道出口收益倍率");
        y += 34;

        // 3 Global Interstellar Researches
        for (int i = 0; i < RES_IDS.length; i++) {
            final String rid = RES_IDS[i];
            boolean done = unlockedRes.contains(rid);
            String lbl = (done ? "✔ [已生效] " : "▶ 星際科研: ") + RES_NAMES[i];
            addStrandButton(rx, y + i * 24, rw, 20, lbl,
                    done ? StarfallCelesTheme.GREEN : StarfallCelesTheme.CYAN_INFO, !done,
                    () -> {
                        unlockedRes.add(rid);
                        sendTerminalAction("unlock_orbital_research", "{\"researchId\":\"" + rid + "\"}");
                    },
                    "消耗軌道發射取得的星際遙測晶片解鎖全域戰術增益");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.fill(rx, ry, rx + rw, ry + 42, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 42, 6, StarfallCelesTheme.ACCENT);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "外環 S1 太空貨運船塢  |  累計軌道發射: " + orbitalExports + " 次  |  合金儲備: " + alloyStock, rw - 12),
                rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "將綠標 ■礦哨陸運入庫的盈餘礦材發射升空，轉化為全隊軍費與天基科技優勢", rw - 12),
                rx + 6, ry + 22, StarfallCelesTheme.GRAY, false);

        gg.drawString(this.font, "三項星際全域科研矩陣：", rx, ry + 48 + 29 + 22, StarfallCelesTheme.ACCENT, false);
    }
}
