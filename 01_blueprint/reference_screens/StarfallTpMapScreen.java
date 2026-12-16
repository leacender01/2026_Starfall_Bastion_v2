package com.starfall.bridge.client;

import com.starfall.bridge.StarfallHoloNetwork;
import com.starfall.bridge.client.StarfallWaypointPrefs.MapWaypoint;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * S03 Holographic Warzone Sky-Beam Teleport Map (StarfallTpMapScreen).
 *
 * <p>Preserves StarfallTpMapScreen(), openScreen(), mouseScrolled(), mouseClicked(),
 * adds StarfallTpMapScreen(BlockPos pos, String json), upgrades visuals to CHIRAL-ECHO
 * sky-beams (Current Yellow, Friendly Blue, ■Mining Green, Enemy Locked Red), and strictly
 * enforces Charter Row 7 Cargo Crate Teleport Embargo!
 */
public final class StarfallTpMapScreen extends Screen {
    private final BlockPos anchorPos;
    private boolean showAllNodes = false;
    private int hoveredMapIndex = -1;
    private int hoveredListIndex = -1;
    private boolean hoveredScopeBtn = false;
    private boolean hoveredCloseBtn = false;
    private int scrollOffset = 0;

    private final List<MapWaypoint> renderedPins = new ArrayList<>();
    private final List<int[]> pinScreenCoords = new ArrayList<>();
    private final List<MapWaypoint> teleportList = new ArrayList<>();

    public StarfallTpMapScreen() {
        this(BlockPos.ZERO, "{}");
    }

    public StarfallTpMapScreen(BlockPos pos, String json) {
        super(Component.literal("全息戰區立體光束折躍地圖"));
        this.anchorPos = pos == null ? BlockPos.ZERO : pos;
    }

    public static void openScreen() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(() -> mc.setScreen(new StarfallTpMapScreen()));
        }
    }

    /**
     * Charter Row 7 Embargo Check:
     * Returns true if the local player is two-arm carrying a crate/wounded via StarfallCarryRenderer
     * OR holding a refined_alloy_crate / strategic_crate in mainhand/offhand/inventory.
     */
    private static boolean isCrateEmbargoActive(Minecraft mc) {
        if (mc == null || mc.player == null) return false;
        if (StarfallCarryRenderer.hasLocalCarry(mc)) {
            return true;
        }
        if (isStrategicCrateStack(mc.player.getMainHandItem()) || isStrategicCrateStack(mc.player.getOffhandItem())) {
            return true;
        }
        for (int i = 0; i < mc.player.getInventory().getContainerSize(); i++) {
            if (isStrategicCrateStack(mc.player.getInventory().getItem(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isStrategicCrateStack(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
        if (key == null) return false;
        String path = key.getPath().toLowerCase();
        return path.contains("refined_alloy_crate")
                || path.contains("alloy_crate")
                || path.contains("strategic_crate");
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 Gaussian menu blur
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        StarfallCelesTheme.applyFromUiContent();
        Minecraft mc = this.minecraft;
        boolean embargo = isCrateEmbargoActive(mc);

        int fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, 548);
        int fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, 308);
        int left = (this.width - fieldW) / 2;
        int top = (this.height - fieldH) / 2;

        gg.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gg, this.font,
                left, top, fieldW, fieldH,
                "S03",
                embargo ? "戰區折躍地圖 — [Row 7 戰略貨箱陸運禁運鎖定中]" : "全息戰區立體光束折躍地圖",
                embargo ? "禁運攔截" : ("統一金庫 " + StarfallHudClient.formatCoins(StarfallHudClient.getTeamCopper())),
                embargo ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO,
                embargo
        );

        int closeX = left + fieldW - 22;
        int closeY = top + 3;
        hoveredCloseBtn = mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, closeX, closeY, 18, 16, "✕", StarfallCelesTheme.RED, hoveredCloseBtn, true);

        int embargoOffset = embargo ? 18 : 0;
        if (embargo) {
            gg.fill(left + 8, top + 25, left + fieldW - 8, top + 41, 0x99350B14);
            gg.drawCenteredString(this.font,
                    StarfallCelesTheme.trimToFit(this.font,
                            "⚠ [陸運鐵律 Charter Row 7] 攜帶精煉合金／戰略貨箱期間嚴禁全息折躍！請裝上卡車沿戰備公路押運返航",
                            fieldW - 20),
                    left + fieldW / 2, top + 29, StarfallCelesTheme.RED);
        }

        int mapY = top + 27 + embargoOffset;
        int footY = top + fieldH - 22;
        int mapSize = Math.min(236, Math.max(136, footY - 4 - mapY));
        int mapX = left + 8;
        int listX = mapX + mapSize + 10;
        int listW = Math.max(120, (left + fieldW - 8) - listX);
        int listH = mapSize;

        gg.fill(mapX, mapY, mapX + mapSize, mapY + mapSize, 0xCC05101A);
        StarfallCelesTheme.drawCornerBrackets(gg, mapX, mapY, mapSize, mapSize, 8,
                embargo ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO);

        List<MapWaypoint> all = StarfallWaypointPrefs.getWaypoints();
        renderedPins.clear();
        pinScreenCoords.clear();
        teleportList.clear();

        int centerX = anchorPos.getX();
        int centerZ = anchorPos.getZ();
        boolean foundCore = false;
        for (MapWaypoint w : all) {
            if ("base".equals(w.origin) && ("base_core".equals(w.id) || !foundCore)) {
                centerX = w.x;
                centerZ = w.z;
                foundCore = true;
            }
        }
        if (!foundCore && mc != null && mc.player != null) {
            centerX = (int) Math.round(mc.player.getX());
            centerZ = (int) Math.round(mc.player.getZ());
        }

        double maxRadius = 220.0;
        for (MapWaypoint w : all) {
            boolean isTp = w.tpCmd != null && !w.tpCmd.isEmpty() && w.active;
            boolean isStrategic = "base".equals(w.origin) || "citadel".equals(w.origin) || "warfront".equals(w.origin)
                    || (w.origin != null && w.origin.startsWith("ore_") && w.active);
            if (!showAllNodes && !isTp && !"citadel".equals(w.origin) && !"warfront".equals(w.origin)) continue;
            if (!isStrategic && !isTp) continue;
            renderedPins.add(w);
            if (isTp) teleportList.add(w);
            double dist = Math.max(Math.abs(w.x - centerX), Math.abs(w.z - centerZ));
            if (dist > maxRadius) maxRadius = dist;
        }
        teleportList.sort(Comparator.comparingInt((MapWaypoint w) -> {
            if ("base".equals(w.origin)) return 0;
            if (isMiningPin(w)) return 1;
            if ("warfront".equals(w.origin)) return 2;
            return 3;
        }).thenComparing(w -> w.name == null ? "" : w.name));

        double span = maxRadius * 1.16;
        int midX = mapX + mapSize / 2;
        int midY = mapY + mapSize / 2;

        // Chiral radar grid lines (0% circles)
        for (int g = -2; g <= 2; g++) {
            int gx = midX + (g * mapSize) / 6;
            int gy = midY + (g * mapSize) / 6;
            int gcol = (g == 0) ? 0x4438BDF8 : 0x2220364A;
            gg.fill(gx, mapY + 2, gx + 1, mapY + mapSize - 2, gcol);
            gg.fill(mapX + 2, gy, mapX + mapSize - 2, gy + 1, gcol);
        }
        gg.drawCenteredString(this.font, "N", midX, mapY + 4, StarfallCelesTheme.GRAY);
        gg.drawCenteredString(this.font, "S", midX, mapY + mapSize - 11, StarfallCelesTheme.GRAY);
        gg.drawString(this.font, "W", mapX + 4, midY - 4, StarfallCelesTheme.GRAY, false);
        gg.drawString(this.font, "E", mapX + mapSize - 10, midY - 4, StarfallCelesTheme.GRAY, false);

        hoveredMapIndex = -1;
        double bestHoverDist = 11.5;
        for (int i = 0; i < renderedPins.size(); i++) {
            MapWaypoint w = renderedPins.get(i);
            int px = midX + (int) Math.round(((w.x - centerX) / span) * (mapSize * 0.44));
            int py = midY + (int) Math.round(((w.z - centerZ) / span) * (mapSize * 0.44));
            px = Math.max(mapX + 8, Math.min(mapX + mapSize - 8, px));
            py = Math.max(mapY + 18, Math.min(mapY + mapSize - 8, py));
            pinScreenCoords.add(new int[]{px, py});

            if (w.tpCmd != null && !w.tpCmd.isEmpty()) {
                double md = Math.hypot(mouseX - px, mouseY - py);
                if (md < bestHoverDist) {
                    bestHoverDist = md;
                    hoveredMapIndex = i;
                }
            }
        }

        // Render vertical Chiral Sky-Beams for every pin
        for (int i = 0; i < renderedPins.size(); i++) {
            MapWaypoint w = renderedPins.get(i);
            int[] sc = pinScreenCoords.get(i);
            int px = sc[0];
            int py = sc[1];
            boolean canTp = w.tpCmd != null && !w.tpCmd.isEmpty();
            boolean hov = (i == hoveredMapIndex);
            int col = pinBeamColor(w);
            float beamH = hov ? 20.0F : (canTp ? 15.0F : 10.0F);
            StarfallCelesTheme.drawLine(gg, px, py, px, Math.max(mapY + 4, py - beamH), hov ? 1.8F : 1.15F,
                    StarfallCelesTheme.withAlpha(col, hov ? 245 : 190));
            StarfallCelesTheme.drawVertexDot(gg, px, py, hov ? 4.4F : 3.4F, col);
            if (!canTp && ("citadel".equals(w.origin) || "warfront".equals(w.origin))) {
                // Enemy locked zone cross
                StarfallCelesTheme.drawLine(gg, px - 3, py - 3, px + 3, py + 3, 0.9F, StarfallCelesTheme.RED);
                StarfallCelesTheme.drawLine(gg, px - 3, py + 3, px + 3, py - 3, 0.9F, StarfallCelesTheme.RED);
            }
        }

        // Current Player Yellow/Gold Sky-Beam ("當前所在黃光柱")
        if (mc != null && mc.player != null) {
            int plx = midX + (int) Math.round(((mc.player.getX() - centerX) / span) * (mapSize * 0.44));
            int ply = midY + (int) Math.round(((mc.player.getZ() - centerZ) / span) * (mapSize * 0.44));
            plx = Math.max(mapX + 6, Math.min(mapX + mapSize - 6, plx));
            ply = Math.max(mapY + 20, Math.min(mapY + mapSize - 6, ply));
            StarfallCelesTheme.drawLine(gg, plx, ply, plx, Math.max(mapY + 3, ply - 22), 2.0F, StarfallCelesTheme.ACCENT);
            StarfallCelesTheme.drawVertexDot(gg, plx, ply, 4.2F, 0xFFFFFFFF);
            gg.drawString(this.font, "當前", plx + 4, ply - 5, StarfallCelesTheme.ACCENT, false);
        }

        // Right-hand Frameless Bridges Strand Teleport Destinations
        gg.drawString(this.font,
                embargo ? ("禁運鎖定目標 (" + teleportList.size() + ")") : ("可折躍光束信標 (" + teleportList.size() + ")："),
                listX, mapY + 2, embargo ? StarfallCelesTheme.RED : StarfallCelesTheme.ACCENT, false);

        hoveredListIndex = -1;
        int rowStep = 21;
        int maxRows = Math.max(1, (listH - 16) / rowStep);
        scrollOffset = Math.max(0, Math.min(scrollOffset, Math.max(0, teleportList.size() - maxRows)));
        for (int rIdx = 0; rIdx < maxRows && (scrollOffset + rIdx) < teleportList.size(); rIdx++) {
            int idx = scrollOffset + rIdx;
            MapWaypoint w = teleportList.get(idx);
            int ry = mapY + 15 + rIdx * rowStep;
            boolean hov = (mouseX >= listX && mouseX <= listX + listW && mouseY >= ry && mouseY <= ry + 18);
            if (hov) hoveredListIndex = idx;
            String prefix = isMiningPin(w) ? "■礦哨 " : ("base".equals(w.origin) ? "★主堡 " : "●友哨 ");
            String label = prefix + (w.name == null ? "" : w.name) + " (" + w.x + "," + w.z + ")";
            StarfallCelesTheme.drawStrandButton(
                    gg, this.font, listX, ry, listW, 18,
                    label, pinBeamColor(w), hov, !embargo
            );
        }
        if (teleportList.isEmpty()) {
            gg.drawString(this.font, "暫無已啟用的折躍光束信標", listX + 2, mapY + 22, StarfallCelesTheme.GRAY, false);
        }

        // Bottom scope toggle & legend
        int scopeW = 114;
        int scopeX = left + fieldW - scopeW - 8;
        hoveredScopeBtn = mouseX >= scopeX && mouseX <= scopeX + scopeW && mouseY >= footY && mouseY <= footY + 17;
        StarfallCelesTheme.drawStrandButton(gg, this.font, scopeX, footY, scopeW, 17,
                showAllNodes ? "[顯示:全戰區節點]" : "[顯示:折躍+戰線]",
                StarfallCelesTheme.CYAN_INFO, hoveredScopeBtn, true);

        String hint = "◆ 黃柱:當前  藍柱:友哨  ■綠柱:礦哨  ✕紅區:敵佔禁區";
        if (embargo) {
            hint = "◆ 陸運禁運生效中：請先將精煉合金貨箱卸於卡車或 B1 月台才可折躍";
        } else if (hoveredMapIndex >= 0 && hoveredMapIndex < renderedPins.size()) {
            MapWaypoint hw = renderedPins.get(hoveredMapIndex);
            hint = "◆ 點擊折躍至：" + hw.name + " (" + hw.x + ", " + hw.y + ", " + hw.z + ")";
        } else if (hoveredListIndex >= 0 && hoveredListIndex < teleportList.size()) {
            MapWaypoint hw = teleportList.get(hoveredListIndex);
            hint = "◆ 點擊折躍至：" + hw.name + " (" + hw.x + ", " + hw.y + ", " + hw.z + ")";
        }
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, hint, Math.max(60, scopeX - left - 16)),
                left + 8, footY + 4, embargo ? StarfallCelesTheme.RED : StarfallCelesTheme.TEXT, false);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY < 0) scrollOffset++;
        else if (scrollY > 0) scrollOffset = Math.max(0, scrollOffset - 1);
        return true;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        Minecraft mc = this.minecraft;
        if (button == 1) {
            playClick(mc);
            this.onClose();
            return true;
        }
        if (button != 0) return super.mouseClicked(mouseX, mouseY, button);

        if (hoveredCloseBtn) {
            playClick(mc);
            this.onClose();
            return true;
        }
        if (hoveredScopeBtn) {
            showAllNodes = !showAllNodes;
            playClick(mc);
            return true;
        }

        boolean embargo = isCrateEmbargoActive(mc);
        if (hoveredMapIndex >= 0 && hoveredMapIndex < renderedPins.size()) {
            MapWaypoint w = renderedPins.get(hoveredMapIndex);
            if (w.tpCmd != null && !w.tpCmd.isEmpty()) {
                if (embargo) {
                    playEmbargoDenied(mc);
                    return true;
                }
                playClick(mc);
                this.onClose();
                dispatchTpAction(w);
                return true;
            }
        }
        if (hoveredListIndex >= 0 && hoveredListIndex < teleportList.size()) {
            MapWaypoint w = teleportList.get(hoveredListIndex);
            if (w.tpCmd != null && !w.tpCmd.isEmpty()) {
                if (embargo) {
                    playEmbargoDenied(mc);
                    return true;
                }
                playClick(mc);
                this.onClose();
                dispatchTpAction(w);
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private static void dispatchTpAction(MapWaypoint w) {
        if (w == null) return;
        String escapedCmd = w.tpCmd == null ? "" : w.tpCmd.replace("\\", "\\\\").replace("\"", "\\\"");
        String escapedName = w.name == null ? "" : w.name.replace("\\", "\\\\").replace("\"", "\\\"");
        String json = "{\"x\":" + w.x + ",\"y\":" + w.y + ",\"z\":" + w.z
                + ",\"name\":\"" + escapedName + "\",\"command\":\"" + escapedCmd + "\"}";
        PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                "tp_map", "teleport_node", new BlockPos(w.x, w.y, w.z), -1, json
        ));
    }

    private static boolean isMiningPin(MapWaypoint w) {
        if (w == null) return false;
        if (w.origin != null && w.origin.startsWith("ore_")) return true;
        return w.name != null && (w.name.contains("礦") || w.name.contains("Mine"));
    }

    private static int pinBeamColor(MapWaypoint w) {
        if (isMiningPin(w)) return 0xFF4ADE80; // Green = ■Mining Outpost
        if ("base".equals(w.origin)) return StarfallCelesTheme.CYAN_INFO;
        if ("citadel".equals(w.origin)) return StarfallCelesTheme.RED;
        if ("warfront".equals(w.origin)) {
            return "GREEN".equalsIgnoreCase(w.color) ? StarfallCelesTheme.CYAN_INFO : StarfallCelesTheme.RED;
        }
        return StarfallCelesTheme.GRAY;
    }

    private static void playClick(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.1F));
        }
    }

    private static void playEmbargoDenied(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.VILLAGER_NO, 1.0F));
        }
    }
}
