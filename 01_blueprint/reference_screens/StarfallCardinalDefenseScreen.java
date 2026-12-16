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
 * S11 Cardinal Perimeter Wall & Blast-Gate Onsite Terminal (StarfallCardinalDefenseScreen).
 *
 * <p>Physical Decoupling Law ("走到哪門升哪門"):
 * Operates strictly on the single cardinal gatehouse (North / East / South / West) where the
 * player is physically standing. Top-left ECHO explodes the gatehouse into 3 vertical layers:
 * Battlement Wall (Lv1-5) / Blast-Door Core (Lv1-4) / Electromagnetic Bolt.
 */
public final class StarfallCardinalDefenseScreen extends StarfallChiralBaseScreen {
    private String sector = "north";
    private int wallLv = 1;
    private int gateLv = 1;
    private int gateHpPct = 100;
    private boolean gateLocked = false;
    private int hqX = 0;
    private int hqZ = 0;

    public StarfallCardinalDefenseScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallCardinalDefenseScreen(BlockPos pos, int outpostIdx, String json) {
        super("S11", "cardinal_defense", Component.literal("方位城牆垛口 & 電磁防爆門樓現場終端"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        int wN = 1, wE = 1, wS = 1, wW = 1;
        int gN = 1, gE = 1, gS = 1, gW = 1;
        int hN = 100, hE = 100, hS = 100, hW = 100;
        boolean explicitSector = false;

        try {
            if (json != null && !json.isEmpty()) {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("hqX")) hqX = obj.get("hqX").getAsInt();
                if (obj.has("hqZ")) hqZ = obj.get("hqZ").getAsInt();
                if (obj.has("sector") && !obj.get("sector").isJsonNull()) {
                    sector = normalizeSector(obj.get("sector").getAsString());
                    explicitSector = true;
                }
                if (obj.has("wallNorth")) wN = Math.max(1, obj.get("wallNorth").getAsInt());
                if (obj.has("wallEast")) wE = Math.max(1, obj.get("wallEast").getAsInt());
                if (obj.has("wallSouth")) wS = Math.max(1, obj.get("wallSouth").getAsInt());
                if (obj.has("wallWest")) wW = Math.max(1, obj.get("wallWest").getAsInt());
                if (obj.has("gateNorth")) gN = Math.max(1, obj.get("gateNorth").getAsInt());
                if (obj.has("gateEast")) gE = Math.max(1, obj.get("gateEast").getAsInt());
                if (obj.has("gateSouth")) gS = Math.max(1, obj.get("gateSouth").getAsInt());
                if (obj.has("gateWest")) gW = Math.max(1, obj.get("gateWest").getAsInt());
                if (obj.has("gateHpNorth") && obj.get("gateHpNorth").getAsInt() > 0) hN = Math.min(100, obj.get("gateHpNorth").getAsInt());
                if (obj.has("gateHpEast") && obj.get("gateHpEast").getAsInt() > 0) hE = Math.min(100, obj.get("gateHpEast").getAsInt());
                if (obj.has("gateHpSouth") && obj.get("gateHpSouth").getAsInt() > 0) hS = Math.min(100, obj.get("gateHpSouth").getAsInt());
                if (obj.has("gateHpWest") && obj.get("gateHpWest").getAsInt() > 0) hW = Math.min(100, obj.get("gateHpWest").getAsInt());
                if (obj.has("gateLocked")) gateLocked = obj.get("gateLocked").getAsBoolean();
                if (obj.has("sectorWallLv")) wallLv = Math.max(1, Math.min(5, obj.get("sectorWallLv").getAsInt()));
                if (obj.has("sectorGateLv")) gateLv = Math.max(1, Math.min(4, obj.get("sectorGateLv").getAsInt()));
                if (obj.has("sectorGateHpPct")) gateHpPct = Math.max(0, Math.min(100, obj.get("sectorGateHpPct").getAsInt()));
            }
        } catch (Throwable ignored) {
        }

        if (!explicitSector && !BlockPos.ZERO.equals(terminalPos)) {
            int dx = terminalPos.getX() - hqX;
            int dz = terminalPos.getZ() - hqZ;
            if (Math.abs(dx) > Math.abs(dz)) {
                sector = dx >= 0 ? "east" : "west";
            } else {
                sector = dz >= 0 ? "south" : "north";
            }
        }

        switch (sector) {
            case "east" -> {
                wallLv = Math.max(1, Math.min(5, wE));
                gateLv = Math.max(1, Math.min(4, gE));
                gateHpPct = hE;
            }
            case "south" -> {
                wallLv = Math.max(1, Math.min(5, wS));
                gateLv = Math.max(1, Math.min(4, gS));
                gateHpPct = hS;
            }
            case "west" -> {
                wallLv = Math.max(1, Math.min(5, wW));
                gateLv = Math.max(1, Math.min(4, gW));
                gateHpPct = hW;
            }
            default -> {
                wallLv = Math.max(1, Math.min(5, wN));
                gateLv = Math.max(1, Math.min(4, gN));
                gateHpPct = hN;
            }
        }
    }

    private static String normalizeSector(String raw) {
        if (raw == null) return "north";
        return switch (raw.trim().toLowerCase()) {
            case "e", "east" -> "east";
            case "s", "south" -> "south";
            case "w", "west" -> "west";
            default -> "north";
        };
    }

    private String sectorLabelZh() {
        return switch (sector) {
            case "east" -> "東門防線 (EAST)";
            case "south" -> "南門車道防線 (SOUTH)";
            case "west" -> "西門防線 (WEST)";
            default -> "北門防線 (NORTH)";
        };
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.GATE;
    }

    @Override
    protected int echoModelTier() {
        return wallLv;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // " + sectorLabelZh() + " 三層拆解";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_sector_wall_lv1_5";
    }

    @Override
    protected String echoPrimaryPayloadJson() {
        return "{\"sector\":\"" + sector + "\",\"targetLv\":" + Math.min(5, wallLv + 1) + "}";
    }

    @Override
    protected String echoHoverHint() {
        return wallLv >= 5
                ? (sectorLabelZh() + " 垛口城牆已達 Lv5 滿階")
                : ("直點 3D 門樓：升階本側垛口城牆 Lv" + wallLv + "→Lv" + (wallLv + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "垛口城牆",
                "Lv" + wallLv + "/5",
                Math.max(0.2F, wallLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_sector_wall_lv1_5",
                "{\"sector\":\"" + sector + "\",\"targetLv\":" + Math.min(5, wallLv + 1) + "}",
                "直點光柱：強化本方位垛口城牆結構 Lv" + wallLv + "→Lv" + Math.min(5, wallLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "防爆門芯",
                "Lv" + gateLv + "/4",
                Math.max(0.25F, gateLv / 4.0F),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "upgrade_sector_gate_lv1_4",
                "{\"sector\":\"" + sector + "\",\"targetLv\":" + Math.min(4, gateLv + 1) + "}",
                "直點光柱：升階本方位防爆裝甲大門 Lv" + gateLv + "→Lv" + Math.min(4, gateLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "電磁門栓",
                gateHpPct + "%",
                Math.max(0.15F, gateHpPct / 100.0F),
                gateHpPct < 45 ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN,
                "+",
                "repair_sector_gate_full",
                "{\"sector\":\"" + sector + "\"}",
                "直點光柱：一鍵滿血搶修本方位受損城門與電磁門栓"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 56;
        int gap = 5;
        int halfW = (rw - gap) / 2;

        String wallBtn = wallLv >= 5
                ? "本側垛口城牆已滿階 (Lv5 星核裝甲)"
                : ("▲ 強化本側垛口城牆 (Lv" + wallLv + " → Lv" + (wallLv + 1) + ")");
        addStrandButton(rx, y, rw, 23, wallBtn, StarfallCelesTheme.ACCENT, wallLv < 5,
                () -> sendTerminalAction("upgrade_sector_wall_lv1_5",
                        "{\"sector\":\"" + sector + "\",\"targetLv\":" + Math.min(5, wallLv + 1) + "}"),
                "僅升級腳下這一側城牆區段，抵抗破障特感與重型爆破");
        y += 28;

        String gateBtn = gateLv >= 4
                ? "本側防爆門芯已滿階 (Lv4 重裝閘門)"
                : ("▲ 升階本側防爆門芯 (Lv" + gateLv + " → Lv" + (gateLv + 1) + ")");
        addStrandButton(rx, y, rw, 23, gateBtn, StarfallCelesTheme.CYAN_INFO, gateLv < 4,
                () -> sendTerminalAction("upgrade_sector_gate_lv1_4",
                        "{\"sector\":\"" + sector + "\",\"targetLv\":" + Math.min(4, gateLv + 1) + "}"),
                "提升本門防爆抗性與自動感應友軍載具通行速度");
        y += 28;

        addStrandButton(rx, y, halfW, 22, "⚒ 一鍵搶修本門滿耐久", StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("repair_sector_gate_full", "{\"sector\":\"" + sector + "\"}"),
                "從統一金庫扣款修復本側城門與門框破損投影");

        String boltLbl = gateLocked ? "電磁死鎖 : 已封門" : "電磁死鎖 : 自動感應";
        addStrandButton(rx + halfW + gap, y, halfW, 22, boltLbl,
                gateLocked ? StarfallCelesTheme.RED : StarfallCelesTheme.ACCENT_2, true,
                () -> {
                    gateLocked = !gateLocked;
                    sendTerminalAction("toggle_gate_lockdown", "{\"sector\":\"" + sector + "\",\"locked\":" + gateLocked + "}");
                },
                "血月攻城期間可強制落栓死鎖防爆門，或維持友軍車隊自動感應開門");
        y += 30;

        // Guide beams to the other 3 cardinal gates (zero remote upgrade!)
        String[] others = {"north", "east", "south", "west"};
        String[] otherNames = {"北門光束", "東門光束", "南門光束", "西門光束"};
        int[][] offsets = {{0, -28}, {28, 0}, {0, 28}, {-28, 0}};
        int col4W = (rw - 4 * 3) / 4;
        for (int i = 0; i < 4; i++) {
            final String os = others[i];
            final int ox = offsets[i][0];
            final int oz = offsets[i][1];
            boolean isSelf = os.equals(sector);
            addStrandButton(rx + i * (col4W + 4), y, col4W, 19,
                    isSelf ? ("[●" + otherNames[i].substring(0, 2) + "]") : ("[⌖" + otherNames[i] + "]"),
                    isSelf ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, !isSelf,
                    () -> PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                            "", hqX + ox + 0.5, terminalPos.getY() + 3.0, hqZ + oz + 0.5, "objective", 220
                    )),
                    "投射該方位城門 3D 指引光束（走到哪門升哪門，禁止遠端跨門升級）");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        String threatDirs = (tel != null && tel.attackDirs() != null && !tel.attackDirs().isEmpty())
                ? tel.attackDirs() : "全向巡防";

        gg.fill(rx, ry, rx + rw, ry + 50, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 50, 6, StarfallCelesTheme.ACCENT);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "當前駐守門樓：" + sectorLabelZh() + "  |  屍潮主攻預警：" + threatDirs, rw - 12),
                rx + 6, ry + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "垂直拆解：上層垛口城牆 Lv" + wallLv + "/5 ・ 中層防爆門芯 Lv" + gateLv + "/4 ・ 下層電磁門栓 " + gateHpPct + "%", rw - 12),
                rx + 6, ry + 21, StarfallCelesTheme.CYAN_INFO, false);
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                "現場解耦規則：此終端僅強化本側門樓；點擊底部方位鈕可射出光束導引至其他三門", rw - 12),
                rx + 6, ry + 35, StarfallCelesTheme.GRAY, false);
    }
}
