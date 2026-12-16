package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import com.starfall.bridge.StarfallVehicleFleetHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * S23a ESC Campaign Settings & Direct-Click Chiral Volume Pillars Screen (StarfallEscSettingsScreen).
 *
 * <p>Preserves @EventBusSubscriber, onPauseScreenInit(ScreenEvent.Init.Post), and
 * StarfallEscSettingsScreen(Screen parent, String json).
 * Bottom-left renders 2 direct-click 45° isometric 3D Chiral Data Pillars (語音音量 & 戰鬥音量)
 * that step +20% on click and immediately invoke StarfallHudClient.applyLayeredAudioSettings.
 */
@EventBusSubscriber(modid = "starfall_structurize_bridge", value = Dist.CLIENT)
public final class StarfallEscSettingsScreen extends Screen {
    private static volatile int audioVoicePct = StarfallHudClient.getVoiceVolumePct();
    private static volatile int audioCombatPct = StarfallHudClient.getCombatVolumePct();
    private static volatile int audioUiPct = StarfallHudClient.getUiVolumePct();
    private static volatile boolean dhLodEnabled = true;

    private record HitStrand(int x, int y, int w, int h, String label, int accent, Runnable onClick, String tip) {
        boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    private final Screen parent;
    private boolean afkPaused = false;
    private boolean pvpFf = StarfallVehicleFleetHelper.isServerPvpFriendlyFire();
    private EditBox feedbackBox;
    private String statusToast = "";

    private int fieldX, fieldY, fieldW, fieldH;
    private final List<HitStrand> strands = new ArrayList<>();
    private List<ChiralPillarRenderer.PillarSpec> volumePillars = List.of();

    public StarfallEscSettingsScreen(Screen parent, String json) {
        super(Component.literal("ESC 星殞戰役設定 & 開羅爾系統絲線"));
        this.parent = parent;
        audioVoicePct = StarfallHudClient.getVoiceVolumePct();
        audioCombatPct = StarfallHudClient.getCombatVolumePct();
        audioUiPct = StarfallHudClient.getUiVolumePct();
        try {
            if (json != null && !json.isEmpty()) {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                if (obj.has("afkPaused")) afkPaused = obj.get("afkPaused").getAsBoolean();
                if (obj.has("pvpFf")) pvpFf = obj.get("pvpFf").getAsBoolean();
            }
        } catch (Throwable ignored) {
        }
    }

    @SubscribeEvent
    public static void onPauseScreenInit(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof PauseScreen pause)) return;
        int w = pause.width;
        int bw = Math.min(204, Math.max(120, w - 16));
        event.addListener(Button.builder(Component.literal(StarfallUiContent.text("esc_settings.esc_button", "★ 星殞設定")), b ->
                Minecraft.getInstance().setScreen(new StarfallEscSettingsScreen(pause, "{}"))
        ).bounds(w / 2 - bw / 2, 16, bw, 20).build());
    }

    private int leftStageX() {
        return fieldX + 8;
    }

    private int leftStageW() {
        return Math.max(176, Math.min(220, Math.round(fieldW * 0.38F)));
    }

    private int echoStageY() {
        return fieldY + 26;
    }

    private int echoStageH() {
        return Math.max(96, Math.round((fieldH - 38) * 0.53F));
    }

    private int pillarStageY() {
        return echoStageY() + echoStageH() + 4;
    }

    private int pillarStageH() {
        return Math.max(82, (fieldY + fieldH - 14) - pillarStageY());
    }

    private int rightStreamX() {
        return leftStageX() + leftStageW() + 10;
    }

    private int rightStreamW() {
        return Math.max(150, (fieldX + fieldW - 8) - rightStreamX());
    }

    private static int stepPct20(int current) {
        int snapped = Math.round(current / 20.0F) * 20;
        int next = snapped + 20;
        return next > 100 ? 0 : next;
    }

    private void stepVoiceVolume() {
        audioVoicePct = stepPct20(audioVoicePct);
        StarfallHudClient.applyLayeredAudioSettings(audioVoicePct, audioCombatPct, audioUiPct);
        this.statusToast = "已調校語音音量至 " + audioVoicePct + "%";
        playUiClick(1.25F);
    }

    private void stepCombatVolume() {
        audioCombatPct = stepPct20(audioCombatPct);
        StarfallHudClient.applyLayeredAudioSettings(audioVoicePct, audioCombatPct, audioUiPct);
        this.statusToast = "已調校戰鬥音量至 " + audioCombatPct + "%";
        playUiClick(1.25F);
    }

    private void stepUiVolume() {
        audioUiPct = stepPct20(audioUiPct);
        StarfallHudClient.applyLayeredAudioSettings(audioVoicePct, audioCombatPct, audioUiPct);
        this.statusToast = "已調校電台/UI 音量至 " + audioUiPct + "%";
        playUiClick(1.25F);
    }

    @Override
    protected void init() {
        this.clearWidgets();
        StarfallCelesTheme.applyFromUiContent();
        this.fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, 576);
        this.fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, 308);
        this.fieldX = (this.width - this.fieldW) / 2;
        this.fieldY = (this.height - this.fieldH) / 2;

        int rx = rightStreamX();
        int rw = rightStreamW();
        int sendW = 78;
        int boxW = Math.max(96, rw - sendW - 6);
        int fbY = fieldY + 178;
        String hintStr = StarfallUiContent.text("esc_settings.feedback_hint", "輸入回饋或 Bug...");
        this.feedbackBox = new EditBox(this.font, rx, fbY, boxW, 22, Component.literal(hintStr));
        this.feedbackBox.setMaxLength(180);
        this.feedbackBox.setHint(Component.literal(hintStr));
        this.addRenderableWidget(this.feedbackBox);
    }

    private List<ChiralPillarRenderer.PillarSpec> buildVolumePillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(2);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "語音音量",
                audioVoicePct + "%",
                Math.max(0.08F, audioVoicePct / 100.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "step_voice_volume_20",
                "{\"step\":20}",
                "直點語音立體光柱：循環步進 +20% 調整小隊語音音量 (" + audioVoicePct + "%)"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "戰鬥音量",
                audioCombatPct + "%",
                Math.max(0.08F, audioCombatPct / 100.0F),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "step_combat_volume_20",
                "{\"step\":20}",
                "直點戰鬥立體光柱：循環步進 +20% 調整槍砲與屍潮戰鬥音量 (" + audioCombatPct + "%)"
        ));
        return list;
    }

    private void rebuildRightStrands() {
        strands.clear();
        int rx = rightStreamX();
        int rw = rightStreamW();
        int gap = 5;
        int col3W = (rw - gap * 2) / 3;
        int col2W = (rw - gap) / 2;
        int y = fieldY + 34;

        // Top-right close/back strand
        strands.add(new HitStrand(fieldX + fieldW - 22, fieldY + 3, 18, 16, "✕", StarfallCelesTheme.RED, () -> {
            playUiClick(0.95F);
            if (this.minecraft != null) this.minecraft.setScreen(parent);
        }, "返回上一層畫面"));

        // Row 1: AFK Pause, Friendly Fire, Iris Shaders
        boolean irisOn = queryIrisShadersEnabled();
        strands.add(new HitStrand(rx, y, col3W, 22,
                "[ 掛機暫停 : " + (afkPaused ? "開" : "關") + " ]",
                afkPaused ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, () -> {
            afkPaused = !afkPaused;
            send("toggle_afk_pause", "{}");
            this.statusToast = afkPaused ? "已開啟小隊掛機暫停保護" : "已恢復戰局運行";
            playUiClick(1.15F);
        }, "小隊全體暫離時鎖定戰局保護基地"));

        strands.add(new HitStrand(rx + col3W + gap, y, col3W, 22,
                "[ 友軍誤傷 : " + (pvpFf ? "開" : "禁") + " ]",
                pvpFf ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO, () -> {
            pvpFf = !pvpFf;
            send("toggle_pvp_ff", "{}");
            this.statusToast = "PvP 友軍誤傷已設為：" + (pvpFf ? "開啟" : "禁止");
            playUiClick(1.15F);
        }, "切換小隊成員與護衛間的友軍火力保護"));

        strands.add(new HitStrand(rx + (col3W + gap) * 2, y, col3W, 22,
                "[ Iris光影 : " + (irisOn ? "開" : "關") + " ]",
                irisOn ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, () -> {
            toggleIrisShaders(!queryIrisShadersEnabled());
            this.statusToast = StarfallUiContent.text("esc_settings.iris_toast", "已即時切換 Iris 光影狀態");
            playUiClick(1.15F);
        }, "一鍵熱切換 Iris 光影渲染器"));
        y += 27;

        // Row 2: DH LOD, Minimap North, Cold-Update Vote
        strands.add(new HitStrand(rx, y, col3W, 22,
                "[ 遠景LOD : " + (dhLodEnabled ? "開" : "關") + " ]",
                dhLodEnabled ? StarfallCelesTheme.GREEN : StarfallCelesTheme.GRAY, () -> {
            dhLodEnabled = !dhLodEnabled;
            applyDistantHorizonsLod(dhLodEnabled);
            this.statusToast = StarfallUiContent.text("esc_settings.dh_toast", "已切換 Distant Horizons 遠景 LOD");
            playUiClick(1.15F);
        }, "切換 Distant Horizons 超遠視距地形渲染"));

        strands.add(new HitStrand(rx + col3W + gap, y, col3W, 22,
                "[ 小地圖 : " + (StarfallClientPrefs.lockNorth ? "鎖北" : "旋轉") + " ]",
                StarfallCelesTheme.CYAN_INFO, () -> {
            StarfallClientPrefs.lockNorth = !StarfallClientPrefs.lockNorth;
            this.statusToast = StarfallClientPrefs.lockNorth ? "小地圖已鎖定正北" : "小地圖已設為隨視角旋轉";
            playUiClick(1.15F);
        }, "切換左上角戰術小地圖鎖定正北或跟隨準星旋轉"));

        strands.add(new HitStrand(rx + (col3W + gap) * 2, y, col3W, 22,
                "[ 冷更新投票 ]",
                StarfallCelesTheme.ACCENT_2, () -> {
            send("vote_cold_update", "{}");
            this.statusToast = StarfallUiContent.text("esc_settings.cold_update_toast", "已送出冷更新就緒確認票");
            playUiClick(1.15F);
        }, "確認套用伺服器新版熱重載／冷更新投票"));
        y += 27;

        // Row 3: Layered Audio Strand Buttons (+20% synced with bottom-left 3D Chiral Pillars!)
        strands.add(new HitStrand(rx, y, col3W, 22,
                "[ 語音 " + audioVoicePct + "% +20 ]",
                StarfallCelesTheme.ACCENT, this::stepVoiceVolume,
                "與左下金色光柱同步：步進 +20% 調整語音音量"));
        strands.add(new HitStrand(rx + col3W + gap, y, col3W, 22,
                "[ 戰鬥 " + audioCombatPct + "% +20 ]",
                StarfallCelesTheme.CYAN_INFO, this::stepCombatVolume,
                "與左下藍色光柱同步：步進 +20% 調整戰鬥槍砲音量"));
        strands.add(new HitStrand(rx + (col3W + gap) * 2, y, col3W, 22,
                "[ 電台 " + audioUiPct + "% +20 ]",
                StarfallCelesTheme.GREEN, this::stepUiVolume,
                "步進 +20% 調整戰術電台與介面提示音量"));

        // Row 4: Feedback Submit Button next to EditBox
        int sendW = 78;
        int fbY = fieldY + 178;
        strands.add(new HitStrand(rx + rw - sendW, fbY, sendW, 22, "[ 傳送回報 ]", StarfallCelesTheme.ACCENT, () -> {
            if (this.feedbackBox != null) {
                String msg = this.feedbackBox.getValue().trim();
                if (!msg.isEmpty()) {
                    String escaped = msg.replace("\\", "\\\\").replace("\"", "\\\"");
                    send("submit_feedback", "{\"category\":\"player_ui\",\"message\":\"" + escaped + "\"}");
                    this.feedbackBox.setValue("");
                    this.statusToast = StarfallUiContent.text("esc_settings.feedback_sent_toast", "已成功寫入回饋收件匣！");
                    playUiClick(1.25F);
                }
            }
        }, "直接將 Bug 或建議送入伺服器回饋收件匣"));

        // Row 5: Bottom Quick Links (Victory Report Preview & Return to Game)
        int botY = fieldY + fieldH - 42;
        strands.add(new HitStrand(rx, botY, col2W, 21, "檢視終局開羅爾結算榜", StarfallCelesTheme.ACCENT_2, () -> {
            playUiClick(1.15F);
            if (this.minecraft != null) {
                this.minecraft.setScreen(new StarfallVictoryMvpScreen("{}"));
            }
        }, "預覽終局五項榮譽勳章榜、無盡血月防衛與異地熱搬遷面板"));

        strands.add(new HitStrand(rx + col2W + gap, botY, col2W, 21,
                StarfallUiContent.text("common.back", "返回戰局 / 暫停選單"), StarfallCelesTheme.CYAN_INFO, () -> {
            playUiClick(1.0F);
            if (this.minecraft != null) this.minecraft.setScreen(parent);
        }, "返回戰場（所有設定已即時生效）"));
    }

    private void send(String actionId, String json) {
        BlockPos pos = this.minecraft != null && this.minecraft.player != null
                ? this.minecraft.player.blockPosition() : BlockPos.ZERO;
        PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                "esc_settings", actionId, pos, -1, json
        ));
    }

    private void playUiClick(float pitch) {
        if (this.minecraft != null && this.minecraft.getSoundManager() != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch));
        }
    }

    private static boolean queryIrisShadersEnabled() {
        try {
            Class<?> apiCls = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Object api = apiCls.getMethod("getInstance").invoke(null);
            Object cfg = apiCls.getMethod("getConfig").invoke(api);
            return (Boolean) cfg.getClass().getMethod("areShadersEnabled").invoke(cfg);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void toggleIrisShaders(boolean enable) {
        try {
            Class<?> apiCls = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Object api = apiCls.getMethod("getInstance").invoke(null);
            Object cfg = apiCls.getMethod("getConfig").invoke(api);
            cfg.getClass().getMethod("setShadersEnabledAndApply", boolean.class).invoke(cfg, enable);
        } catch (Throwable ignored) {
        }
    }

    private static void applyDistantHorizonsLod(boolean enable) {
        try {
            Class<?> cfgCls = Class.forName("com.seibel.distanthorizons.core.config.Config");
            Object clientObj = cfgCls.getField("Client").get(null);
            Object advObj = clientObj.getClass().getField("Advanced").get(clientObj);
            Object graphicsObj = advObj.getClass().getField("Graphics").get(advObj);
            Object qualityObj = graphicsObj.getClass().getField("Quality").get(graphicsObj);
            Object drawDist = qualityObj.getClass().getField("lodChunkRenderDistanceRadius").get(qualityObj);
            Method setM = drawDist.getClass().getMethod("set", Object.class);
            setM.invoke(drawDist, enable ? 128 : 16);
        } catch (Throwable ignored) {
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
        this.volumePillars = buildVolumePillars();
        rebuildRightStrands();

        gfx.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gfx, this.font,
                fieldX, fieldY, fieldW, fieldH,
                "S23",
                "ESC 星殞戰役設定 & 開羅爾系統絲線",
                "統一金庫 " + StarfallHudClient.formatCoins(StarfallHudClient.getTeamCopper()),
                StarfallCelesTheme.ACCENT,
                false
        );

        int lx = leftStageX();
        int lw = leftStageW();
        int ey = echoStageY();
        int eh = echoStageH();
        boolean echoHov = EchoPointCloudRenderer.isHovered(lx, ey, lw, eh, mouseX, mouseY);
        EchoPointCloudRenderer.render(
                gfx, this.font,
                lx, ey, lw, eh,
                EchoPointCloudRenderer.ModelKind.FORTRESS, 3,
                false, echoHov, true,
                "ECHO // 系統熱重載核心",
                "直點重載 UI 色票文案 (F3+T)"
        );

        int py = pillarStageY();
        int ph = pillarStageH();
        int hovPillar = ChiralPillarRenderer.findHoveredPillar(lx, py, lw, ph, volumePillars, mouseX, mouseY);
        ChiralPillarRenderer.render(gfx, this.font, lx, py, lw, ph, volumePillars, false, hovPillar);

        StarfallCelesTheme.drawDashedLine(
                gfx, lx + lw + 4.0F, fieldY + 26.0F, lx + lw + 4.0F, fieldY + fieldH - 12.0F,
                3.0F, 3.0F, 0.85F, StarfallCelesTheme.withAlpha(StarfallCelesTheme.STEEL_BRIGHT, 72)
        );

        int rx = rightStreamX();
        int rw = rightStreamW();
        gfx.drawString(this.font, "開發團隊回饋 / Bug 即時收件匣：", rx, fieldY + 163, StarfallCelesTheme.TEXT, false);

        String hoverTip = null;
        if (hovPillar >= 0 && hovPillar < volumePillars.size()) {
            hoverTip = volumePillars.get(hovPillar).tooltip();
        } else if (echoHov) {
            hoverTip = "直點 3D 點雲核心：立即從硬碟熱重載最新 UI JSON 文案與色票";
        }

        for (HitStrand hs : strands) {
            boolean hov = hs.contains(mouseX, mouseY);
            if (hov && hs.tip() != null && !hs.tip().isEmpty()) hoverTip = hs.tip();
            StarfallCelesTheme.drawStrandButton(gfx, this.font, hs.x(), hs.y(), hs.w(), hs.h(),
                    hs.label(), hs.accent(), hov, true);
        }

        if (!statusToast.isEmpty()) {
            gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, "✔ " + statusToast, rw),
                    rx, fieldY + 210, StarfallCelesTheme.GREEN, false);
        }

        String foot = (hoverTip != null && !hoverTip.isEmpty())
                ? ("◆ " + hoverTip)
                : "◆ 點擊左下立體光柱可直接步進調整語音／戰鬥音量 (+20%)・零外框全透場域（不暫停戰局）";
        gfx.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, foot, fieldW - 16),
                fieldX + 8, fieldY + fieldH - 11, StarfallCelesTheme.ACCENT, false);

        super.render(gfx, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int lx = leftStageX();
            int lw = leftStageW();
            int hovPillar = ChiralPillarRenderer.findHoveredPillar(lx, pillarStageY(), lw, pillarStageH(), volumePillars, mouseX, mouseY);
            if (hovPillar == 0) {
                stepVoiceVolume();
                return true;
            } else if (hovPillar == 1) {
                stepCombatVolume();
                return true;
            }

            if (EchoPointCloudRenderer.isHovered(lx, echoStageY(), lw, echoStageH(), mouseX, mouseY)) {
                StarfallUiContent.loadFromDiskFallback();
                StarfallCelesTheme.applyFromUiContent();
                this.statusToast = "已熱重載 UI 色票與文案設定檔 (F3+T)";
                playUiClick(1.3F);
                return true;
            }

            for (HitStrand hs : strands) {
                if (hs.contains(mouseX, mouseY)) {
                    hs.onClick().run();
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }
}
