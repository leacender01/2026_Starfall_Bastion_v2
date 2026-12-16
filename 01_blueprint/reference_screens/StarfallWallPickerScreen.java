package com.starfall.bridge.client;

import com.starfall.bridge.StarfallWallPresets;
import com.starfall.bridge.StarfallWallPresets.WallPreset;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import org.lwjgl.glfw.GLFW;

import java.util.List;

/**
 * S22b 30-Blueprint Holographic Wall & Road-Defense Matrix (StarfallWallPickerScreen).
 *
 * <p>Preserves all public signatures (StarfallWallPickerScreen(), isPauseScreen, renderBackground,
 * render, mouseClicked, keyPressed) while upgrading visuals to CHIRAL-ECHO with a live left-column
 * ECHO 3D exploded wall point-cloud preview and 6 frameless Bridges Strand tier tabs (30 presets).
 */
public final class StarfallWallPickerScreen extends Screen {
    private static final String[] TIER_NAMES = {
            "1.沙包Lv1",
            "2.防爆Lv2",
            "3.深岩Lv3",
            "4.裝甲Lv4",
            "5.星核Lv5",
            "6.路防藍圖"
    };

    private static final int[] TIER_COLORS = {
            0xFF94AEBF,
            0xFF38BDF8,
            0xFF2DD4BF,
            0xFFFACC15,
            0xFFFB923C,
            0xFF38BDF8
    };

    private static int selectedTier = 1;

    private int hoveredTab = -1;
    private int hoveredCard = -1;
    private boolean hoveredClose = false;
    private boolean hoveredExitHolo = false;

    public StarfallWallPickerScreen() {
        super(Component.literal("30 款全息城牆與公路路防 3D 點雲藍圖庫"));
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
        int fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, 560);
        int fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, 304);
        int left = (this.width - fieldW) / 2;
        int top = (this.height - fieldH) / 2;

        int accent = TIER_COLORS[Math.max(0, Math.min(TIER_COLORS.length - 1, selectedTier - 1))];
        gg.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gg, this.font,
                left, top, fieldW, fieldH,
                "S22",
                StarfallUiContent.text("wall_picker.header", "全息戰術防線與路防 3D 點雲藍圖庫 (共 30 款・準星即時鋪設)"),
                "統一金庫 " + StarfallHudClient.formatCoins(StarfallHudClient.getTeamCopper()),
                accent,
                false
        );

        int closeX = left + fieldW - 22;
        int closeY = top + 3;
        hoveredClose = mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, closeX, closeY, 18, 16, "✕", StarfallCelesTheme.RED, hoveredClose, true);

        // 6 Frameless Strand Tier Tabs
        hoveredTab = -1;
        int tabGap = 4;
        int tabW = (fieldW - 16 - tabGap * 5) / 6;
        int tabY = top + 25;
        for (int t = 1; t <= 6; t++) {
            int tx = left + 8 + (t - 1) * (tabW + tabGap);
            boolean active = (t == selectedTier);
            boolean hov = (mouseX >= tx && mouseX < tx + tabW && mouseY >= tabY && mouseY < tabY + 16);
            if (hov) hoveredTab = t;
            StarfallCelesTheme.drawStrandTab(gg, this.font, tx, tabY, tabW, 16,
                    TIER_NAMES[t - 1], TIER_COLORS[t - 1], active, hov);
        }

        // Left Column: ECHO 3D Exploded Fortification Preview + Active HoloBuilder Exit Strand
        int lx = left + 8;
        int lw = Math.max(156, Math.round(fieldW * 0.34F));
        int bodyY = tabY + 21;
        int footY = top + fieldH - 18;
        int echoH = Math.max(110, (footY - bodyY) - 46);
        EchoPointCloudRenderer.render(
                gg, this.font,
                lx, bodyY, lw, echoH,
                selectedTier == 6 ? EchoPointCloudRenderer.ModelKind.TURRET : EchoPointCloudRenderer.ModelKind.GATE,
                Math.min(5, selectedTier),
                false, false, false,
                "ECHO // " + TIER_NAMES[selectedTier - 1] + " 結構",
                ""
        );

        hoveredExitHolo = false;
        if (StarfallHoloBuilderClient.isActive()) {
            int exitY = bodyY + echoH + 6;
            hoveredExitHolo = mouseX >= lx && mouseX <= lx + lw && mouseY >= exitY && mouseY <= exitY + 22;
            StarfallCelesTheme.drawStrandButton(gg, this.font, lx, exitY, lw, 22,
                    StarfallUiContent.text("wall_picker.exit_wall", "✕ 退出全息建牆預覽"),
                    StarfallCelesTheme.RED, hoveredExitHolo, true);
        } else {
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "數字鍵 [1]~[6] 快切分頁", lw),
                    lx + 2, bodyY + echoH + 8, StarfallCelesTheme.CYAN_INFO, false);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "建造中按 [Tab] 隨時換款", lw),
                    lx + 2, bodyY + echoH + 21, StarfallCelesTheme.GRAY, false);
        }

        // Right Column: 5 Frameless Chiral Blueprint Strand Cards
        List<WallPreset> presets = StarfallWallPresets.getByTier(selectedTier);
        hoveredCard = -1;
        int cardX = lx + lw + 10;
        int cardW = (left + fieldW - 8) - cardX;
        int availH = Math.max(120, footY - 4 - bodyY);
        int cardGap = 4;
        int cardH = Math.max(24, Math.min(36, (availH - cardGap * 4) / 5));

        for (int i = 0; i < presets.size(); i++) {
            WallPreset p = presets.get(i);
            int cy = bodyY + i * (cardH + cardGap);
            boolean hov = (mouseX >= cardX && mouseX < cardX + cardW && mouseY >= cy && mouseY < cy + cardH);
            if (hov) hoveredCard = i;

            int bg = hov ? 0x6410263A : 0x36071420;
            int lineCol = hov ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.withAlpha(accent, 145);
            gg.fill(cardX, cy, cardX + cardW, cy + cardH, bg);
            gg.fill(cardX, cy, cardX + cardW, cy + 1, lineCol);
            gg.fill(cardX, cy + cardH - 1, cardX + cardW, cy + cardH, lineCol);
            if (hov) {
                StarfallCelesTheme.drawCornerBrackets(gg, cardX, cy, cardW, cardH, 5, StarfallCelesTheme.ACCENT);
            }

            String costTxt = StarfallUiContent.text("wall_picker.cost_prefix", "造價 ")
                    + StarfallWallPresets.formatCoins(p.copperCost);
            int cw = this.font.width(costTxt);
            int maxLeftW = Math.max(60, cardW - cw - 20);

            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, p.title, maxLeftW),
                    cardX + 8, cy + 4, hov ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.TEXT_BRIGHT, false);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                    p.subtitle + " | " + p.dimsLabel + " (" + p.blocks.size() + "格)", maxLeftW + 24),
                    cardX + 8, cy + cardH - 11, StarfallCelesTheme.GRAY, false);
            gg.drawString(this.font, costTxt, cardX + cardW - cw - 8, cy + 4, StarfallCelesTheme.ACCENT_2, false);
        }

        String hintTxt = StarfallUiContent.text("wall_picker.footer_hint",
                "◆ 準星水平定位・右鍵扣統一金庫秒建・R 旋轉 90°・Shift+滾輪調高低・Ctrl+滾輪調遠近");
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, hintTxt, fieldW - 16),
                left + 8, footY + 3, StarfallCelesTheme.TEXT, false);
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
        if (hoveredClose) {
            playClick(mc);
            this.onClose();
            return true;
        }
        if (hoveredTab >= 1 && hoveredTab <= 6) {
            selectedTier = hoveredTab;
            playClick(mc);
            return true;
        }
        if (hoveredCard >= 0) {
            List<WallPreset> presets = StarfallWallPresets.getByTier(selectedTier);
            if (hoveredCard < presets.size()) {
                WallPreset chosen = presets.get(hoveredCard);
                playClick(mc);
                this.onClose();
                StarfallHoloBuilderClient.activate(chosen);
                return true;
            }
        }
        if (hoveredExitHolo) {
            StarfallHoloBuilderClient.deactivate();
            playClick(mc);
            this.onClose();
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_6) {
            selectedTier = (keyCode - GLFW.GLFW_KEY_1) + 1;
            playClick(this.minecraft);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private static void playClick(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.1F));
        }
    }
}
