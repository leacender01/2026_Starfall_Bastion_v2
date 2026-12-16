package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * CHIRAL-ECHO Minimal Frameless Downed Emergency HUD Screen (StarfallDownedScreen).
 * Preserves all whitelisted public methods (StarfallDownedScreen(String), mouseClicked,
 * mouseReleased, tick, isPauseScreen, shouldCloseOnEsc, renderBackground, render).
 */
public final class StarfallDownedScreen extends Screen {
    private static final int HOLD_REQUIRED_TICKS = 30;
    private boolean holdingGiveUp = false;
    private int holdTicks = 0;
    private boolean medicCalled = false;
    private int timeLeftSec = 75;

    public StarfallDownedScreen(String json) {
        super(Component.literal("重傷倒地 — 等待救援"));
        try {
            if (json != null && !json.isEmpty()) {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("timeLeft")) timeLeftSec = Math.max(0, obj.get("timeLeft").getAsInt());
            }
        } catch (Throwable ignored) {
        }
    }

    private int boxW() {
        return Math.min(312, Math.max(240, this.width - 24));
    }

    private int boxX() {
        return (this.width - boxW()) / 2;
    }

    private int boxY() {
        return Math.max(16, this.height - 106);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int px = boxX();
            int py = boxY();
            int bw = (boxW() - 22) / 2;
            int btnY = py + 48;
            if (mouseX >= px + 8 && mouseX <= px + 8 + bw && mouseY >= btnY && mouseY <= btnY + 24) {
                this.medicCalled = true;
                playUiClick(1.2F);
                BlockPos p = minecraft != null && minecraft.player != null ? minecraft.player.blockPosition() : BlockPos.ZERO;
                PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                        "downed", "call_medic", p, -1, "{}"
                ));
                return true;
            }
            int gx = px + 14 + bw;
            if (mouseX >= gx && mouseX <= gx + bw && mouseY >= btnY && mouseY <= btnY + 24) {
                this.holdingGiveUp = true;
                playUiClick(0.85F);
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        this.holdingGiveUp = false;
        this.holdTicks = 0;
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public void tick() {
        super.tick();
        if (holdingGiveUp) {
            holdTicks++;
            if (holdTicks >= HOLD_REQUIRED_TICKS) {
                holdingGiveUp = false;
                holdTicks = 0;
                BlockPos p = minecraft != null && minecraft.player != null ? minecraft.player.blockPosition() : BlockPos.ZERO;
                PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                        "downed", "give_up", p, -1, "{}"
                ));
                this.onClose();
            }
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 menu blur so crawling player sees cover clearly
    }

    @Override
    public void render(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        StarfallCelesTheme.applyFromUiContent();
        int pw = boxW();
        int ph = 82;
        int px = boxX();
        int py = boxY();

        StarfallCelesTheme.drawChiralSpatialField(
                gfx, this.font,
                px, py, pw, ph,
                "SOS",
                StarfallUiContent.text("shops_and_terminals.downed_sub", "重傷倒地 — WASD 爬行尋掩護"),
                timeLeftSec + "s",
                StarfallCelesTheme.RED,
                true
        );

        if (holdingGiveUp) {
            float prog = Math.min(1.0F, (float) holdTicks / HOLD_REQUIRED_TICKS);
            StarfallCelesTheme.drawSegmentedBar(gfx, px + 10, py + 31, pw - 20, 6, 14, prog, StarfallCelesTheme.ACCENT, 0xFF281216);
        } else {
            gfx.drawCenteredString(this.font,
                    StarfallCelesTheme.trimToFit(this.font,
                            StarfallUiContent.text("shops_and_terminals.downed_hold_hint", "長按右側按鈕 1.5 秒可放棄救援返回最近友哨"),
                            pw - 16),
                    px + pw / 2, py + 30, StarfallCelesTheme.TEXT);
        }

        int bw = (pw - 22) / 2;
        int btnY = py + 48;
        boolean hovMedic = mouseX >= px + 8 && mouseX <= px + 8 + bw && mouseY >= btnY && mouseY <= btnY + 24;
        String medicText = medicCalled
                ? StarfallUiContent.text("shops_and_terminals.downed_called_btn", "✔ 已呼叫醫護兵")
                : StarfallUiContent.text("shops_and_terminals.downed_call_btn", "✚ 呼叫醫護兵救援");
        StarfallCelesTheme.drawStrandButton(gfx, this.font, px + 8, btnY, bw, 24, medicText,
                StarfallCelesTheme.GREEN, hovMedic, true);

        int gx = px + 14 + bw;
        boolean hovGiveUp = mouseX >= gx && mouseX <= gx + bw && mouseY >= btnY && mouseY <= btnY + 24;
        String giveUpText = StarfallUiContent.text("shops_and_terminals.downed_giveup_btn", "☠ 長按放棄回前哨");
        StarfallCelesTheme.drawStrandButton(gfx, this.font, gx, btnY, bw, 24, giveUpText,
                StarfallCelesTheme.RED, hovGiveUp || holdingGiveUp, true);

        super.render(gfx, mouseX, mouseY, partialTick);
    }

    private void playUiClick(float pitch) {
        if (this.minecraft != null && this.minecraft.getSoundManager() != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch));
        }
    }
}
