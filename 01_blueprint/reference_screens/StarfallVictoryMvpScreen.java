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

import java.util.ArrayList;
import java.util.List;

/**
 * S23b Endgame Citadel Destroyed Chiral Victory Report & Honor Scoreboard (StarfallVictoryMvpScreen).
 *
 * <p>Preserves StarfallVictoryMvpScreen(String json), isPauseScreen, renderBackground, and render.
 * Offers Endless Bloodmoon Defense (lv5_endgame / endless_bloodmoon) or Chunky Live Zone Relocation
 * (next_zone_3600 / relocate_next_zone).
 */
public final class StarfallVictoryMvpScreen extends Screen {
    private record HitBtn(int x, int y, int w, int h, String label, int accent, Runnable onClick) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    private String victoryPath = "Path B — 洲際彈道核飛彈夷平異變母巢";
    private String titleKiller = "主戰突擊手 (142 擊殺)";
    private String titleLogistics = "後勤車長 (64 箱精煉合金陸運)";
    private String titleEngineer = "首席工兵 (38 條戰術公路)";
    private String titleConqueror = "前線尖兵 (4 座前哨解放)";
    private String titleMedic = "戰地醫神 (12 次重傷救援)";

    private final List<HitBtn> buttons = new ArrayList<>();

    public StarfallVictoryMvpScreen(String json) {
        super(Component.literal("終局摧毀母巢開羅爾勝利戰報 — 榮譽勳章榜"));
        try {
            if (json != null && !json.isEmpty()) {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("victoryPath")) victoryPath = obj.get("victoryPath").getAsString();
                if (obj.has("killer")) titleKiller = obj.get("killer").getAsString();
                if (obj.has("logistics")) titleLogistics = obj.get("logistics").getAsString();
                if (obj.has("engineer")) titleEngineer = obj.get("engineer").getAsString();
                if (obj.has("conqueror")) titleConqueror = obj.get("conqueror").getAsString();
                if (obj.has("medic")) titleMedic = obj.get("medic").getAsString();
            }
        } catch (Throwable ignored) {
        }
    }

    private int fieldW() {
        return StarfallCelesTheme.clampOpenFieldWidth(this.width, 572);
    }

    private int fieldH() {
        return StarfallCelesTheme.clampOpenFieldHeight(this.height, 304);
    }

    private void rebuildButtons(int fx, int fy, int fw, int fh) {
        buttons.clear();
        buttons.add(new HitBtn(fx + fw - 22, fy + 3, 18, 16, "✕", StarfallCelesTheme.RED, this::onClose));

        int lw = Math.max(176, Math.round(fw * 0.36F));
        int rx = fx + 8 + lw + 10;
        int rw = (fx + fw - 8) - rx;
        int footY = fy + fh - 34;
        int gap = 5;
        int w1 = (rw - gap * 2) * 38 / 100;
        int w2 = (rw - gap * 2) * 42 / 100;
        int w3 = rw - gap * 2 - w1 - w2;

        buttons.add(new HitBtn(rx, footY, w1, 24,
                StarfallUiContent.text("shops_and_terminals.mvp_endgame_btn", "無盡血月防衛 (Lv5)"),
                StarfallCelesTheme.RED, () -> {
            sendEndgameAction("lv5_endgame", "endless_bloodmoon");
            this.onClose();
        }));
        buttons.add(new HitBtn(rx + w1 + gap, footY, w2, 24,
                StarfallUiContent.text("shops_and_terminals.mvp_next_sector_btn", "異地熱搬遷 +3600m"),
                StarfallCelesTheme.ACCENT, () -> {
            sendEndgameAction("next_zone_3600", "relocate_next_zone");
            this.onClose();
        }));
        buttons.add(new HitBtn(rx + w1 + w2 + gap * 2, footY, w3, 24,
                StarfallUiContent.text("shops_and_terminals.mvp_close_btn", "關閉"),
                StarfallCelesTheme.CYAN_INFO, this::onClose));
    }

    private void sendEndgameAction(String primaryAction, String modeTag) {
        playUiClick();
        BlockPos p = minecraft != null && minecraft.player != null ? minecraft.player.blockPosition() : BlockPos.ZERO;
        PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                "sand_table", primaryAction, p, -1, "{\"endgameMode\":\"" + modeTag + "\"}"
        ));
    }

    private void playUiClick() {
        if (this.minecraft != null && this.minecraft.getSoundManager() != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.15F));
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 Gaussian menu blur
    }

    @Override
    public void render(GuiGraphics gfx, int mouseX, int mouseY, float partialTick) {
        StarfallCelesTheme.applyFromUiContent();
        int fw = fieldW();
        int fh = fieldH();
        int fx = (this.width - fw) / 2;
        int fy = (this.height - fh) / 2;
        rebuildButtons(fx, fy, fw, fh);

        gfx.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gfx, this.font,
                fx, fy, fw, fh,
                "S23",
                StarfallUiContent.text("shops_and_terminals.mvp_banner", "★ 星殞戰役勝利 — 敵方異變母巢已徹底摧毀 ★"),
                "VICTORY",
                StarfallCelesTheme.ACCENT,
                false
        );

        int lx = fx + 8;
        int lw = Math.max(176, Math.round(fw * 0.36F));
        int ey = fy + 26;
        int eh = Math.round((fh - 36) * 0.52F);
        EchoPointCloudRenderer.render(
                gfx, this.font,
                lx, ey, lw, eh,
                EchoPointCloudRenderer.ModelKind.ROCKET, 5,
                false, false, false,
                "ECHO // 開羅爾終局紀念碑", ""
        );

        List<ChiralPillarRenderer.PillarSpec> honorPillars = List.of(
                new ChiralPillarRenderer.PillarSpec("戰神", "MVP", 0.95F, StarfallCelesTheme.RED, "★", "", "{}", ""),
                new ChiralPillarRenderer.PillarSpec("車神", "MVP", 0.88F, StarfallCelesTheme.ACCENT, "★", "", "{}", ""),
                new ChiralPillarRenderer.PillarSpec("工兵", "MVP", 0.84F, StarfallCelesTheme.CYAN_INFO, "★", "", "{}", ""),
                new ChiralPillarRenderer.PillarSpec("醫神", "MVP", 0.90F, StarfallCelesTheme.GREEN, "★", "", "{}", "")
        );
        int py = ey + eh + 4;
        int ph = (fy + fh - 10) - py;
        ChiralPillarRenderer.render(gfx, this.font, lx, py, lw, ph, honorPillars, false, -1);

        int rx = lx + lw + 10;
        int rw = (fx + fw - 8) - rx;
        gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "勝利途徑：" + victoryPath, rw),
                rx, fy + 30, StarfallCelesTheme.ACCENT, false);

        String[] titles = {"殲敵戰神", "運箱車神", "修路工兵", "奪哨尖兵", "戰地醫神"};
        String[] winners = {titleKiller, titleLogistics, titleEngineer, titleConqueror, titleMedic};
        int[] cols = {
                StarfallCelesTheme.RED,
                StarfallCelesTheme.ACCENT,
                StarfallCelesTheme.CYAN_INFO,
                StarfallCelesTheme.ACCENT_2,
                StarfallCelesTheme.GREEN
        };

        int listTop = fy + 48;
        int availH = Math.max(120, (fy + fh - 42) - listTop);
        int rowStep = availH / 5;
        int rowH = Math.max(20, rowStep - 4);
        int labelColW = Math.min(82, rw / 3);
        for (int i = 0; i < 5; i++) {
            int ry = listTop + i * rowStep;
            gfx.fill(rx, ry, rx + rw, ry + rowH, 0x3A071420);
            gfx.fill(rx, ry, rx + rw, ry + 1, cols[i]);
            gfx.fill(rx, ry + rowH - 1, rx + rw, ry + rowH, StarfallCelesTheme.withAlpha(cols[i], 130));
            gfx.drawString(this.font, "【" + titles[i] + "】", rx + 6, ry + (rowH - 8) / 2, cols[i], false);
            gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, winners[i], rw - labelColW - 14),
                    rx + 6 + labelColW, ry + (rowH - 8) / 2, StarfallCelesTheme.TEXT_BRIGHT, false);
        }

        for (HitBtn b : buttons) {
            StarfallCelesTheme.drawStrandButton(gfx, this.font, b.x(), b.y(), b.w(), b.h(),
                    b.label(), b.accent(), b.contains(mouseX, mouseY), true);
        }

        super.render(gfx, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int fw = fieldW();
            int fh = fieldH();
            rebuildButtons((this.width - fw) / 2, (this.height - fh) / 2, fw, fh);
            for (HitBtn b : buttons) {
                if (b.contains(mouseX, mouseY)) {
                    playUiClick();
                    b.onClick().run();
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }
}
