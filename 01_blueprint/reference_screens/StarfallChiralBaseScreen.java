package com.starfall.bridge.client;

import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.gui.components.AbstractWidget;

/**
 * Shared CHIRAL-ECHO Open-Field Base Screen for the 23 Physical Onsite Terminals (S01-S23).
 *
 * <p>Enforces all global CHIRAL-ECHO UI laws:
 * <ul>
 *   <li>{@code isPauseScreen() -> false} (live multiplayer world continues running)</li>
 *   <li>Blank {@code renderBackground()} (disables MC 1.21.1 menu Gaussian blur shader)</li>
 *   <li>Zero closed outer window box, strictly clamped within {@code 604 x 322 px} for GUI Scale 3 (640 x 360)</li>
 *   <li>Top-left ECHO 3-layer Y-exploded point-cloud model with direct-click primary upgrade hitbox</li>
 *   <li>Bottom-left 45° isometric Chiral 3D data pillars with >=40px single-pillar direct-click hitboxes</li>
 *   <li>Right-column Bridges frameless dual-hairline strand stream and 34x34 Chiral item shelves</li>
 * </ul>
 */
public abstract class StarfallChiralBaseScreen extends Screen {
    public record StrandTabSpec(String id, String label, int accentArgb) {
    }

    public record StrandButtonSpec(
            int x, int y, int w, int h,
            String label, int accentArgb, boolean enabled,
            Runnable onClick, String tooltip
    ) {
        public boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    public record ShelfItemSpec(
            int x, int y, int w, int h,
            ItemStack stack, String countText, String title, String subtitle,
            boolean selected, boolean enabled,
            Runnable onClick, String tooltip
    ) {
        public boolean contains(double mx, double my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    protected final String screenCode;
    protected final String terminalType;
    protected final BlockPos terminalPos;
    protected final int outpostIdx;
    protected String rawPayloadJson;

    protected int fieldX;
    protected int fieldY;
    protected int fieldW;
    protected int fieldH;
    protected int activeTabIndex = 0;

    private final List<StrandTabSpec> tabs = new ArrayList<>();
    private final List<StrandButtonSpec> strandButtons = new ArrayList<>();
    private final List<ShelfItemSpec> shelfItems = new ArrayList<>();
    private List<ChiralPillarRenderer.PillarSpec> activePillars = Collections.emptyList();

    protected StarfallChiralBaseScreen(
            String screenCode,
            String terminalType,
            Component title,
            BlockPos pos,
            int outpostIdx,
            String payloadJson
    ) {
        super(title);
        this.screenCode = screenCode == null ? "" : screenCode;
        this.terminalType = terminalType == null ? "" : terminalType;
        this.terminalPos = pos == null ? BlockPos.ZERO : pos;
        this.outpostIdx = outpostIdx;
        this.rawPayloadJson = payloadJson == null ? "{}" : payloadJson;
    }

    protected int desiredFieldWidth() {
        return 576;
    }

    protected int desiredFieldHeight() {
        return 312;
    }

    protected int fieldAccentColor() {
        return StarfallCelesTheme.ACCENT;
    }

    protected boolean isAlertMode() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        return tel != null && tel.powerBlackout()
                && ("S07".equals(screenCode) || "S14".equals(screenCode) || "S16".equals(screenCode) || "S20".equals(screenCode));
    }

    protected String rightHeaderTelemetry() {
        return "統一金庫 " + StarfallHudClient.formatCoins(StarfallHudClient.getTeamCopper());
    }

    protected abstract EchoPointCloudRenderer.ModelKind echoModelKind();

    protected int echoModelTier() {
        return 1;
    }

    protected String echoTopCaption() {
        return "ECHO // 3D 點雲與光柱直觸";
    }

    protected String echoPrimaryActionId() {
        return "";
    }

    protected String echoPrimaryPayloadJson() {
        return "{}";
    }

    protected String echoHoverHint() {
        return "點擊 3D 模型主升階";
    }

    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        return Collections.emptyList();
    }

    protected List<StrandTabSpec> buildTabs() {
        return Collections.emptyList();
    }

    protected abstract void buildRightStrandControls(int rx, int ry, int rw, int rh);

    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
    }

    protected void clearDynamicControls() {
        strandButtons.clear();
        shelfItems.clear();
    }

    protected void addStrandButton(int x, int y, int w, int h, String label, int accentArgb, boolean enabled, Runnable onClick, String tooltip) {
        strandButtons.add(new StrandButtonSpec(x, y, w, h, label, accentArgb, enabled, onClick, tooltip));
    }

    protected void addShelfItem(
            int x, int y, int w, int h,
            ItemStack stack, String countText, String title, String subtitle,
            boolean selected, boolean enabled, Runnable onClick, String tooltip
    ) {
        shelfItems.add(new ShelfItemSpec(x, y, w, h, stack, countText, title, subtitle, selected, enabled, onClick, tooltip));
    }

    protected void sendTerminalAction(String actionId, String payloadJson) {
        if (actionId == null || actionId.isEmpty()) return;
        playUiClick(1.15F);
        PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                terminalType,
                actionId,
                terminalPos,
                outpostIdx,
                payloadJson == null || payloadJson.isEmpty() ? "{}" : payloadJson
        ));
    }

    protected void playUiClick(float pitch) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch));
        }
    }

    @Override
    public final boolean isPauseScreen() {
        return false;
    }

    @Override
    public final void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 Gaussian menu blur for crystal-clear onsite hologram sightline
    }

    protected int leftStageX() {
        return fieldX + 8;
    }

    protected int leftStageW() {
        return Math.max(176, Math.min(228, Math.round(fieldW * 0.39F)));
    }

    protected int echoStageY() {
        return fieldY + 26;
    }

    protected int echoStageH() {
        return Math.max(96, Math.round((fieldH - 36) * 0.54F));
    }

    protected int pillarStageY() {
        return echoStageY() + echoStageH() + 4;
    }

    protected int pillarStageH() {
        return Math.max(82, (fieldY + fieldH - 8) - pillarStageY());
    }

    protected int rightStreamX() {
        return leftStageX() + leftStageW() + 10;
    }

    protected int rightStreamW() {
        return Math.max(140, (fieldX + fieldW - 8) - rightStreamX());
    }

    protected int rightContentY() {
        return fieldY + 26 + (tabs.isEmpty() ? 0 : 20);
    }

    protected int rightContentH() {
        return Math.max(120, (fieldY + fieldH - 8) - rightContentY());
    }

    @Override
    protected void init() {
        super.init();
        StarfallCelesTheme.applyFromUiContent();
        this.fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, desiredFieldWidth());
        this.fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, desiredFieldHeight());
        this.fieldX = (this.width - this.fieldW) / 2;
        this.fieldY = (this.height - this.fieldH) / 2;
        rebuildLayout();
    }

    protected void rebuildLayout() {
        this.tabs.clear();
        this.tabs.addAll(buildTabs());
        if (activeTabIndex >= this.tabs.size()) {
            activeTabIndex = 0;
        }
        this.activePillars = buildPillars();
        clearDynamicControls();
        buildRightStrandControls(rightStreamX(), rightContentY(), rightStreamW(), rightContentH());
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        this.activePillars = buildPillars();
        clearDynamicControls();
        buildRightStrandControls(rightStreamX(), rightContentY(), rightStreamW(), rightContentH());

        boolean alert = isAlertMode();
        gg.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gg, this.font,
                fieldX, fieldY, fieldW, fieldH,
                screenCode, this.title.getString(), rightHeaderTelemetry(),
                fieldAccentColor(), alert
        );

        // Top-right frameless ESC close strand
        int closeX = fieldX + fieldW - 22;
        int closeY = fieldY + 3;
        boolean closeHov = mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, closeX, closeY, 18, 16, "✕", StarfallCelesTheme.RED, closeHov, true);

        // Left Top: ECHO 3-Layer Y-Exploded Wireframe + Point-Cloud Direct-Click Stage
        int lx = leftStageX();
        int lw = leftStageW();
        int ey = echoStageY();
        int eh = echoStageH();
        boolean echoClickable = !echoPrimaryActionId().isEmpty();
        boolean echoHov = EchoPointCloudRenderer.isHovered(lx, ey, lw, eh, mouseX, mouseY);
        EchoPointCloudRenderer.render(
                gg, this.font,
                lx, ey, lw, eh,
                echoModelKind(), echoModelTier(),
                alert, echoHov, echoClickable,
                echoTopCaption(), echoHoverHint()
        );

        // Left Bottom: 45-Degree Isometric 3D Chiral Data Pillars (Single-Pillar Direct-Click!)
        int py = pillarStageY();
        int ph = pillarStageH();
        int hovPillar = ChiralPillarRenderer.findHoveredPillar(lx, py, lw, ph, activePillars, mouseX, mouseY);
        ChiralPillarRenderer.render(gg, this.font, lx, py, lw, ph, activePillars, alert, hovPillar);

        // Subtle vertical divider strand
        StarfallCelesTheme.drawDashedLine(
                gg, lx + lw + 4.0F, fieldY + 26.0F, lx + lw + 4.0F, fieldY + fieldH - 8.0F,
                3.0F, 3.0F, 0.85F, StarfallCelesTheme.withAlpha(StarfallCelesTheme.STEEL_BRIGHT, 72)
        );

        // Right Top: Optional Frameless Strand Tabs
        int rx = rightStreamX();
        int rw = rightStreamW();
        if (!tabs.isEmpty()) {
            int tabGap = 4;
            int tabW = Math.max(40, (rw - tabGap * (tabs.size() - 1)) / tabs.size());
            int tabY = fieldY + 25;
            for (int i = 0; i < tabs.size(); i++) {
                StrandTabSpec t = tabs.get(i);
                int tx = rx + i * (tabW + tabGap);
                boolean thov = mouseX >= tx && mouseX <= tx + tabW && mouseY >= tabY && mouseY <= tabY + 16;
                StarfallCelesTheme.drawStrandTab(gg, this.font, tx, tabY, tabW, 16, t.label(), t.accentArgb(), i == activeTabIndex, thov);
            }
        }

        // Right Custom Content + 34x34 Chiral Item Shelves + Bridges Strand Buttons
        String hoverTip = null;
        if (hovPillar >= 0 && hovPillar < activePillars.size()) {
            hoverTip = activePillars.get(hovPillar).tooltip();
        } else if (echoHov && echoClickable) {
            hoverTip = echoHoverHint();
        }

        renderCustomRightContent(gg, rx, rightContentY(), rw, rightContentH(), mouseX, mouseY, partialTick);

        for (ShelfItemSpec s : shelfItems) {
            boolean shov = s.contains(mouseX, mouseY);
            if (shov && s.tooltip() != null && !s.tooltip().isEmpty()) hoverTip = s.tooltip();
            int cardBg = s.selected() ? 0x5817261A : (shov ? 0x520E2234 : 0x2E07131E);
            int lineCol = s.selected() ? StarfallCelesTheme.ACCENT : (shov ? StarfallCelesTheme.CYAN_INFO : StarfallCelesTheme.STEEL_BORDER);
            gg.fill(s.x(), s.y(), s.x() + s.w(), s.y() + s.h(), cardBg);
            gg.fill(s.x(), s.y(), s.x() + s.w(), s.y() + 1, lineCol);
            gg.fill(s.x(), s.y() + s.h() - 1, s.x() + s.w(), s.y() + s.h(), lineCol);
            StarfallCelesTheme.drawChiralItemShelf(gg, this.font, s.x() + 3, s.y() + Math.max(1, (s.h() - 34) / 2), s.stack(), s.countText(), shov, s.selected());
            int textX = s.x() + 41;
            int textW = Math.max(28, s.w() - 45);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, s.title(), textW), textX, s.y() + 5,
                    s.enabled() ? StarfallCelesTheme.TEXT_BRIGHT : StarfallCelesTheme.GRAY, false);
            if (s.subtitle() != null && !s.subtitle().isEmpty()) {
                gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, s.subtitle(), textW), textX, s.y() + 17,
                        s.selected() ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, false);
            }
        }

        for (StrandButtonSpec b : strandButtons) {
            boolean bhov = b.contains(mouseX, mouseY);
            if (bhov && b.tooltip() != null && !b.tooltip().isEmpty()) hoverTip = b.tooltip();
            StarfallCelesTheme.drawStrandButton(gg, this.font, b.x(), b.y(), b.w(), b.h(), b.label(), b.accentArgb(), bhov, b.enabled());
        }

        if (hoverTip != null && !hoverTip.isEmpty()) {
            String tipFit = StarfallCelesTheme.trimToFit(this.font, "◆ " + hoverTip, fieldW - 16);
            gg.drawString(this.font, tipFit, fieldX + 8, fieldY + fieldH - 11, StarfallCelesTheme.ACCENT, false);
        }

        super.render(gg, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int closeX = fieldX + fieldW - 22;
            int closeY = fieldY + 3;
            if (mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16) {
                playUiClick(0.95F);
                this.onClose();
                return true;
            }

            if (!tabs.isEmpty()) {
                int rx = rightStreamX();
                int rw = rightStreamW();
                int tabGap = 4;
                int tabW = Math.max(40, (rw - tabGap * (tabs.size() - 1)) / tabs.size());
                int tabY = fieldY + 25;
                for (int i = 0; i < tabs.size(); i++) {
                    int tx = rx + i * (tabW + tabGap);
                    if (mouseX >= tx && mouseX <= tx + tabW && mouseY >= tabY && mouseY <= tabY + 16) {
                        activeTabIndex = i;
                        playUiClick(1.25F);
                        rebuildLayout();
                        return true;
                    }
                }
            }

            // 1. Direct-click on Left-Bottom Chiral 3D Data Pillar
            int lx = leftStageX();
            int lw = leftStageW();
            int hovPillar = ChiralPillarRenderer.findHoveredPillar(lx, pillarStageY(), lw, pillarStageH(), activePillars, mouseX, mouseY);
            if (hovPillar >= 0 && hovPillar < activePillars.size()) {
                ChiralPillarRenderer.PillarSpec p = activePillars.get(hovPillar);
                if (p.isInteractive()) {
                    onPillarDirectClick(hovPillar, p);
                    return true;
                }
            }

            // 2. Direct-click on Left-Top ECHO 3D Exploded Wireframe Model
            if (!echoPrimaryActionId().isEmpty()
                    && EchoPointCloudRenderer.isHovered(lx, echoStageY(), lw, echoStageH(), mouseX, mouseY)) {
                sendTerminalAction(echoPrimaryActionId(), echoPrimaryPayloadJson());
                return true;
            }

            // 3. Click on 34x34 Chiral Item Shelves
            for (ShelfItemSpec s : shelfItems) {
                if (s.contains(mouseX, mouseY)) {
                    if (s.enabled() && s.onClick() != null) {
                        playUiClick(1.15F);
                        s.onClick().run();
                    } else {
                        playUiClick(0.75F);
                    }
                    return true;
                }
            }

            // 4. Click on Right-Column Bridges Strand Buttons
            for (StrandButtonSpec b : strandButtons) {
                if (b.contains(mouseX, mouseY)) {
                    if (b.enabled() && b.onClick() != null) {
                        playUiClick(1.15F);
                        b.onClick().run();
                    } else {
                        playUiClick(0.75F);
                    }
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    protected void onPillarDirectClick(int index, ChiralPillarRenderer.PillarSpec pillar) {
        sendTerminalAction(pillar.actionId(), pillar.payloadJson());
    }

    private record AuditBox(String name, int x, int y, int w, int h) {
    }

    /**
     * Live E2E GUI geometry audit across all 27 concrete CHIRAL-ECHO screens (S01-S23 + V8-D Radial)
     * at 1080p GUI Scale 2 (960x540) & GUI Scale 3 (640x360).
     * Returns empty string "" when clean, or semicolon-joined defect codes.
     */
    public static String auditScreenBounds(Screen scr, int sw, int sh) {
        if (scr == null) return "null_screen";
        List<String> errs = new ArrayList<>();
        if (scr.isPauseScreen()) {
            errs.add("pause_screen_true");
        }
        List<AuditBox> boxes = new ArrayList<>();

        // Collect standard AbstractWidget children (e.g. EditBox)
        for (var r : scr.children()) {
            if (r instanceof AbstractWidget aw && aw.visible && aw.getWidth() > 0 && aw.getHeight() > 0) {
                boxes.add(new AuditBox("widget:" + aw.getClass().getSimpleName(), aw.getX(), aw.getY(), aw.getWidth(), aw.getHeight()));
            }
        }

        if (scr instanceof StarfallChiralBaseScreen c) {
            if (c.fieldW <= 0 || c.fieldH <= 0) {
                errs.add("uninitialized_field");
            } else {
                if (c.fieldW > StarfallCelesTheme.MAX_OPEN_FIELD_W || c.fieldH > StarfallCelesTheme.MAX_OPEN_FIELD_H) {
                    errs.add("field_exceeds_604x322(" + c.fieldW + "x" + c.fieldH + ")");
                }
                if (c.fieldX < 0 || c.fieldY < 0 || (c.fieldX + c.fieldW) > sw || (c.fieldY + c.fieldH) > sh) {
                    errs.add("field_oob(" + c.fieldX + "," + c.fieldY + "," + c.fieldW + "x" + c.fieldH + " in " + sw + "x" + sh + ")");
                }
            }
            if (!c.tabs.isEmpty()) {
                int rx = c.rightStreamX();
                int rw = c.rightStreamW();
                int tabGap = 4;
                int tabW = Math.max(40, (rw - tabGap * (c.tabs.size() - 1)) / c.tabs.size());
                int tabY = c.fieldY + 25;
                for (int i = 0; i < c.tabs.size(); i++) {
                    int tx = rx + i * (tabW + tabGap);
                    boxes.add(new AuditBox("tab#" + i, tx, tabY, tabW, 16));
                }
            }
            for (int i = 0; i < c.shelfItems.size(); i++) {
                ShelfItemSpec s = c.shelfItems.get(i);
                if (s.w() > 0 && s.h() > 0) {
                    boxes.add(new AuditBox("shelf#" + i, s.x(), s.y(), s.w(), s.h()));
                }
            }
            for (int i = 0; i < c.strandButtons.size(); i++) {
                StrandButtonSpec b = c.strandButtons.get(i);
                if (b.w() > 0 && b.h() > 0) {
                    boxes.add(new AuditBox("strand#" + i, b.x(), b.y(), b.w(), b.h()));
                }
            }
            int pCount = c.activePillars == null ? 0 : c.activePillars.size();
            for (int i = 0; i < pCount; i++) {
                int[] hb = ChiralPillarRenderer.computePillarHitBox(
                        c.leftStageX(), c.pillarStageY(), c.leftStageW(), c.pillarStageH(), pCount, i
                );
                if (hb[2] < 40) {
                    errs.add("pillar_hitbox_narrow#" + i + "(" + hb[2] + "px)");
                }
                if (hb[0] < 0 || hb[1] < 0 || (hb[0] + hb[2]) > sw || (hb[1] + hb[3]) > sh) {
                    errs.add("pillar_oob#" + i + "(" + hb[0] + "," + hb[1] + "," + hb[2] + "x" + hb[3] + ")");
                }
            }
        } else {
            // Standalone CHIRAL-ECHO screens (SandTable, TpMap, BuyShop, Pickers, Radial V8-D, EscSettings, VictoryMvp)
            try {
                Class<?> cls = scr.getClass();
                Integer fx = getIntFieldIfPresent(cls, scr, "fieldX");
                Integer fy = getIntFieldIfPresent(cls, scr, "fieldY");
                Integer fw = getIntFieldIfPresent(cls, scr, "fieldW");
                Integer fh = getIntFieldIfPresent(cls, scr, "fieldH");
                if (fw != null && fh != null && fw > 0 && fh > 0) {
                    if (fw > StarfallCelesTheme.MAX_OPEN_FIELD_W || fh > StarfallCelesTheme.MAX_OPEN_FIELD_H) {
                        errs.add("field_exceeds_604x322(" + fw + "x" + fh + ")");
                    }
                    if (fx != null && fy != null && (fx < 0 || fy < 0 || fx + fw > sw || fy + fh > sh)) {
                        errs.add("field_oob(" + fx + "," + fy + "," + fw + "x" + fh + " in " + sw + "x" + sh + ")");
                    }
                }
                for (Field f : cls.getDeclaredFields()) {
                    if (!List.class.isAssignableFrom(f.getType())) continue;
                    f.setAccessible(true);
                    Object val = f.get(scr);
                    if (!(val instanceof List<?> list) || list.isEmpty()) continue;
                    String fname = f.getName();
                    if ("volumePillars".equals(fname) && fx != null && fy != null && fw != null && fh != null) {
                        int lx = fx + 8;
                        int lw = Math.max(176, Math.min(220, Math.round(fw * 0.38F)));
                        int ey = fy + 26;
                        int eh = Math.max(96, Math.round((fh - 38) * 0.53F));
                        int py = ey + eh + 4;
                        int ph = Math.max(82, (fy + fh - 14) - py);
                        int n = list.size();
                        for (int i = 0; i < n; i++) {
                            int[] hb = ChiralPillarRenderer.computePillarHitBox(lx, py, lw, ph, n, i);
                            if (hb[2] < 40) errs.add("vol_pillar_narrow#" + i + "(" + hb[2] + "px)");
                            if (hb[0] < 0 || hb[1] < 0 || hb[0] + hb[2] > sw || hb[1] + hb[3] > sh) {
                                errs.add("vol_pillar_oob#" + i);
                            }
                        }
                        continue;
                    }
                    for (int idx = 0; idx < list.size(); idx++) {
                        Object elem = list.get(idx);
                        if (elem == null) continue;
                        Class<?> ec = elem.getClass();
                        Integer bx = getIntFieldIfPresent(ec, elem, "x");
                        Integer by = getIntFieldIfPresent(ec, elem, "y");
                        Integer bw = getIntFieldIfPresent(ec, elem, "w");
                        Integer bh = getIntFieldIfPresent(ec, elem, "h");
                        if (bx != null && by != null && bw != null && bh != null && bw > 0 && bh > 0) {
                            boxes.add(new AuditBox(fname + "#" + idx, bx, by, bw, bh));
                        }
                    }
                }
            } catch (Throwable t) {
                errs.add("reflect_err:" + t.getClass().getSimpleName());
            }
            if (scr instanceof StarfallRadialScreen) {
                // V8-D locked outer trapezoid span: rOuter(92)+push(5.8)=97.8px, yScale(0.72)+zLift(15.5)=86px + labels
                int cx = sw / 2;
                int cy = sh / 2;
                if (cx - 148 < 0 || cx + 148 > sw || cy - 118 < 0 || cy + 118 > sh) {
                    errs.add("v8d_radial_oob(" + sw + "x" + sh + ")");
                }
            }
        }

        for (int i = 0; i < boxes.size(); i++) {
            AuditBox a = boxes.get(i);
            if (a.x() < 0 || a.y() < 0 || (a.x() + a.w()) > sw || (a.y() + a.h()) > sh) {
                errs.add("oob(" + a.name() + ":" + a.x() + "," + a.y() + "," + a.w() + "x" + a.h() + " in " + sw + "x" + sh + ")");
            }
            for (int j = i + 1; j < boxes.size(); j++) {
                AuditBox b = boxes.get(j);
                int ix = Math.max(0, Math.min(a.x() + a.w(), b.x() + b.w()) - Math.max(a.x(), b.x()));
                int iy = Math.max(0, Math.min(a.y() + a.h(), b.y() + b.h()) - Math.max(a.y(), b.y()));
                if (ix * iy > 0) {
                    errs.add("overlap(" + a.name() + " vs " + b.name() + " " + ix + "x" + iy + ")");
                }
            }
        }
        return String.join(";", errs);
    }

    private static Integer getIntFieldIfPresent(Class<?> cls, Object target, String fieldName) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            if (f.getType() != int.class) return null;
            f.setAccessible(true);
            return f.getInt(target);
        } catch (NoSuchFieldException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
