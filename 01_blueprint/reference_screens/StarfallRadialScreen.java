package com.starfall.bridge.client;

import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

/**
 * S22 Finalized Radial Matrix: V8-D Wide-Aperture Open-Sightline Dual Z-Exploded Point-Cloud Octagon.
 *
 * <p>Geometry & Interaction Contract (05_CHIRAL_ECHO_23_SCREENS_SPEC.json):
 * <ul>
 *   <li>0% circular / arc primitives — pure straight-edge QUADS & line segments</li>
 *   <li>Center 100% unobstructed combat sightline: ±16x±15 px 5px gold L-brackets + ±3.5 px teal micro-crosshair</li>
 *   <li>8 dual-layer Z-exploded trapezoid blades: rInner=48, rOuter=92, yScale=0.72, start=-90°, step=45°, halfSpan=19.5° (6° mechanical gap)</li>
 *   <li>Idle: zLift=5.0px, radialPush=0px, 2.5px gold vertex cubes, orange top frame (#FFFB923C)</li>
 *   <li>Locked: zLift=15.5px, radialPush=5.8px along sector normal, Chiral gold top frame (#FFFACC15), 3.2px pure white vertex cubes, dark high-contrast text backing</li>
 *   <li>Zero UiCommandPayload("bastion ...") strings: 100% direct local Starfall*Screen or strongly-typed TerminalActionPayload / Ping3DPayload</li>
 * </ul>
 */
public final class StarfallRadialScreen extends Screen {
    public enum TriggerMode {
        HOLD_R,
        HOLD_USE,
        TAP_TOGGLE
    }

    public enum WheelMode {
        COMMUNICATOR,
        HAMMER
    }

    private enum RouteKind {
        OPEN_TACTICAL_PHONE_TELEMETRY,
        OPEN_TACTICAL_PHONE_AIRDROP,
        OPEN_SAND_TABLE_RADAR,
        OPEN_SAND_TABLE_WIDEN,
        OPEN_TP_MAP,
        OPEN_ESC_SETTINGS,
        OPEN_WALL_PICKER_30,
        PING_3D_CROSSHAIR,
        TOGGLE_HOLO_SPUR,
        TERMINAL_PACKET
    }

    private record SectorSpec(
            String dirCode,
            String dirArrow,
            String uiKey,
            String defaultLabel,
            String defaultDesc,
            RouteKind routeKind,
            String packetTerm,
            String packetAction
    ) {
    }

    private static final float START_ANGLE_DEG = -90.0F;
    private static final float STEP_ANGLE_DEG = 45.0F;
    private static final float HALF_SPAN_DEG = 19.5F;
    private static final float Y_PERSPECTIVE_SCALE = 0.72F;
    private static final float Z_LIFT_IDLE = 5.0F;
    private static final float Z_LIFT_LOCKED = 15.5F;
    private static final float RADIAL_PUSH_LOCKED = 5.8F;
    private static final float VERTEX_DOT_IDLE = 2.5F;
    private static final float VERTEX_DOT_LOCKED = 3.2F;

    private static final int COL_BASE_FILL = 0x6B061420;
    private static final int COL_BASE_STROKE = 0x6138BDF8;
    private static final int COL_TOP_IDLE_FILL = 0xBD0A1826;
    private static final int COL_TOP_IDLE_STROKE = 0xFFFB923C;
    private static final int COL_TOP_LOCKED_FILL = 0x47FACC15;
    private static final int COL_TOP_LOCKED_STROKE = 0xFFFACC15;
    private static final int COL_VERTEX_IDLE = 0xFFFACC15;
    private static final int COL_VERTEX_LOCKED = 0xFFFFFFFF;
    private static final int COL_RETICLE_BRACKET = 0xFFFACC15;
    private static final int COL_RETICLE_CROSS = 0xFF2DD4BF;

    private static final SectorSpec[] COMMS_SECTORS = new SectorSpec[]{
            new SectorSpec("N",  "↑", "phone",    "戰術手機", "屍潮倍率・空投・教學", RouteKind.OPEN_TACTICAL_PHONE_TELEMETRY, "", ""),
            new SectorSpec("NE", "↗", "sand",     "戰略沙盤", "等高線光柱・戰區總覽", RouteKind.OPEN_SAND_TABLE_RADAR, "", ""),
            new SectorSpec("E",  "→", "airdrop",  "緊急空投", "智慧空投 4 選 1 補給", RouteKind.OPEN_TACTICAL_PHONE_AIRDROP, "", ""),
            new SectorSpec("SE", "↘", "strike",   "精準空襲", "呼叫座標精準火力支援", RouteKind.TERMINAL_PACKET, "radial_holo", "call_precision_strike"),
            new SectorSpec("S",  "↓", "ping",     "3D 標記",  "準星投射全隊戰術光標", RouteKind.PING_3D_CROSSHAIR, "", ""),
            new SectorSpec("SW", "↙", "tp",       "傳送地圖", "友哨與礦哨全息折躍盤", RouteKind.OPEN_TP_MAP, "", ""),
            new SectorSpec("W",  "←", "guard",    "隨從集結", "個人護衛集結與姿態切換", RouteKind.TERMINAL_PACKET, "radial_holo", "open_or_recall_guards"),
            new SectorSpec("NW", "↖", "settings", "星殞設定", "立體調音・光影・熱搬遷", RouteKind.OPEN_ESC_SETTINGS, "", "")
    };

    private static final SectorSpec[] HAMMER_SECTORS = new SectorSpec[]{
            new SectorSpec("N",  "↑", "wall",    "城牆路防", "30款 Lv1-5 點雲藍圖 [Tab]", RouteKind.OPEN_WALL_PICKER_30, "", ""),
            new SectorSpec("NE", "↗", "inspect", "現場檢修", "檢視並搶修身旁受損工事",   RouteKind.TERMINAL_PACKET, "radial_holo", "onsite_quick_inspect"),
            new SectorSpec("E",  "→", "scan",    "周界掃描", "開啟無人機雷達破損投影",   RouteKind.TERMINAL_PACKET, "radial_holo", "open_drone_radar_scan"),
            new SectorSpec("SE", "↘", "widen",   "道路拓寬", "3D 戰備公路 Lv1→Lv3 拓寬", RouteKind.OPEN_SAND_TABLE_WIDEN, "", ""),
            new SectorSpec("S",  "↓", "turret",  "部署機槍", "現場部署或調校防衛砲塔",   RouteKind.TERMINAL_PACKET, "radial_holo", "deploy_or_open_turret"),
            new SectorSpec("SW", "↙", "reclaim", "回收機槍", "0 銅安全拆卸回收身邊砲塔", RouteKind.TERMINAL_PACKET, "radial_holo", "reclaim_turret"),
            new SectorSpec("W",  "←", "repair",  "無人機修", "統一金庫一鍵搶修周界虛影", RouteKind.TERMINAL_PACKET, "drone_radar", "repair_all_ghosts"),
            new SectorSpec("NW", "↖", "spur",    "全息支線", "拖曳鋪設戰術切線支線道路", RouteKind.TOGGLE_HOLO_SPUR, "", "")
    };

    private final TriggerMode mode;
    private final WheelMode wheelMode;
    private int hoveredIndex = -1;
    private int lastSoundSector = -1;
    private boolean executed = false;

    public StarfallRadialScreen(TriggerMode mode) {
        this(mode, WheelMode.COMMUNICATOR);
    }

    public StarfallRadialScreen(TriggerMode mode, WheelMode wheelMode) {
        super(Component.literal(wheelMode == WheelMode.HAMMER ? "V8-D 工程八角環" : "V8-D 戰術八角環"));
        this.mode = mode == null ? TriggerMode.HOLD_R : mode;
        this.wheelMode = wheelMode == null ? WheelMode.COMMUNICATOR : wheelMode;
    }

    private SectorSpec[] activeSectors() {
        return this.wheelMode == WheelMode.HAMMER ? HAMMER_SECTORS : COMMS_SECTORS;
    }

    private String resolveLabel(SectorSpec s) {
        String prefix = (this.wheelMode == WheelMode.HAMMER) ? "radial.hammer." : "radial.comms.";
        return StarfallUiContent.text(prefix + s.uiKey() + "_title", s.defaultLabel());
    }

    private String resolveDesc(SectorSpec s) {
        String prefix = (this.wheelMode == WheelMode.HAMMER) ? "radial.hammer." : "radial.comms.";
        return StarfallUiContent.text(prefix + s.uiKey() + "_desc", s.defaultDesc());
    }

    private float innerRadius() {
        return Math.max(36.0F, Math.min(64.0F, StarfallUiContent.layoutInt("overlays.radial_inner_r", 48)));
    }

    private float outerRadius() {
        float rIn = innerRadius();
        float cfgOut = StarfallUiContent.layoutInt("overlays.radial_outer_r", 92);
        float maxFit = Math.max(rIn + 28.0F, Math.min((this.width * 0.5F) - 28.0F, ((this.height * 0.5F) - 28.0F) / Y_PERSPECTIVE_SCALE));
        return Math.min(maxFit, Math.max(rIn + 28.0F, cfgOut));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        // Intentional no-op: disables MC 1.21.1 Gaussian menu blur for unobstructed combat aiming
    }

    @Override
    public void tick() {
        super.tick();
        if (executed || this.minecraft == null || mode == TriggerMode.TAP_TOGGLE) return;
        long win = this.minecraft.getWindow().getWindow();
        boolean held = (mode == TriggerMode.HOLD_R)
                ? (GLFW.glfwGetKey(win, GLFW.GLFW_KEY_R) == GLFW.GLFW_PRESS)
                : (GLFW.glfwGetMouseButton(win, GLFW.GLFW_MOUSE_BUTTON_RIGHT) == GLFW.GLFW_PRESS);
        if (!held) {
            triggerAndClose();
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_TAB && this.minecraft != null) {
            executed = true;
            playClick(1.25F);
            this.onClose();
            this.minecraft.setScreen(new StarfallWallPickerScreen());
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        StarfallCelesTheme.applyFromUiContent();
        float cx = this.width * 0.5F;
        float cy = this.height * 0.5F + 4.0F;
        float rIn = innerRadius();
        float rOut = outerRadius();

        SectorSpec[] sectors = activeSectors();
        hoveredIndex = computeHoveredSector(mouseX - cx, mouseY - cy, rIn, rOut, sectors.length);
        if (hoveredIndex != lastSoundSector) {
            lastSoundSector = hoveredIndex;
            if (hoveredIndex >= 0) {
                playClick(1.45F);
            }
        }

        // Ultra-light edge backdrop leaving center combat sightline crystal clear
        gg.fill(0, 0, this.width, this.height, 0x2603080D);

        // Pass 1: Render standby (unlocked) dual-layer trapezoid blades
        for (int i = 0; i < sectors.length; i++) {
            if (i != hoveredIndex) {
                renderV8DSectorBlade(gg, cx, cy, rIn, rOut, sectors[i], i, false);
            }
        }
        // Pass 2: Render Z-lifted locked blade on top so its 15.5px elevation never clips under neighbors
        if (hoveredIndex >= 0 && hoveredIndex < sectors.length) {
            renderV8DSectorBlade(gg, cx, cy, rIn, rOut, sectors[hoveredIndex], hoveredIndex, true);
        }

        // Center 100% Unobstructed Open-Sightline Combat Reticle (0% polygons, 0% circles!)
        renderOpenSightlineReticle(gg, cx, cy);

        // Non-obstructing bottom tactical telemetry strip below the octagon ring
        int bottomY = Math.min(this.height - 24, Math.round(cy + rOut * Y_PERSPECTIVE_SCALE + 14.0F));
        if (hoveredIndex >= 0 && hoveredIndex < sectors.length) {
            SectorSpec sel = sectors[hoveredIndex];
            String line1 = "[" + sel.dirCode() + " " + sel.dirArrow() + "] " + resolveLabel(sel) + "  —  " + resolveDesc(sel);
            gg.drawCenteredString(this.font, StarfallCelesTheme.trimToFit(this.font, line1, this.width - 24),
                    Math.round(cx), bottomY, StarfallCelesTheme.ACCENT);
        } else {
            String idleHint = (this.wheelMode == WheelMode.HAMMER)
                    ? "[V8-D 工程八角環] 移動準星鎖定扇區・放開 R 執行・按 Tab 直開 30 款全息城牆藍圖"
                    : "[V8-D 戰術八角環] 移動準星鎖定扇區・放開 R 執行・中心瞄準視野 100% 淨空";
            gg.drawCenteredString(this.font, StarfallCelesTheme.trimToFit(this.font, idleHint, this.width - 24),
                    Math.round(cx), bottomY, StarfallCelesTheme.TEXT);
        }
    }

    private void renderV8DSectorBlade(
            GuiGraphics gg,
            float cx, float cy,
            float rIn, float rOut,
            SectorSpec spec, int idx, boolean locked
    ) {
        float midDeg = START_ANGLE_DEG + idx * STEP_ANGLE_DEG;
        float a1 = (float) Math.toRadians(midDeg - HALF_SPAN_DEG);
        float a2 = (float) Math.toRadians(midDeg + HALF_SPAN_DEG);
        float am = (float) Math.toRadians(midDeg);

        float push = locked ? RADIAL_PUSH_LOCKED : 0.0F;
        float ox = (float) Math.cos(am) * push;
        float oy = (float) Math.sin(am) * push * Y_PERSPECTIVE_SCALE;
        float zLift = locked ? Z_LIFT_LOCKED : Z_LIFT_IDLE;

        float[][] basePts = new float[][]{
                {cx + ox + (float) Math.cos(a1) * rIn,  cy + oy + (float) Math.sin(a1) * rIn * Y_PERSPECTIVE_SCALE},
                {cx + ox + (float) Math.cos(a1) * rOut, cy + oy + (float) Math.sin(a1) * rOut * Y_PERSPECTIVE_SCALE},
                {cx + ox + (float) Math.cos(a2) * rOut, cy + oy + (float) Math.sin(a2) * rOut * Y_PERSPECTIVE_SCALE},
                {cx + ox + (float) Math.cos(a2) * rIn,  cy + oy + (float) Math.sin(a2) * rIn * Y_PERSPECTIVE_SCALE}
        };
        float[][] topPts = new float[][]{
                {basePts[0][0], basePts[0][1] - zLift},
                {basePts[1][0], basePts[1][1] - zLift},
                {basePts[2][0], basePts[2][1] - zLift},
                {basePts[3][0], basePts[3][1] - zLift}
        };

        // 1. Lower cyan-blue reference trapezoid frame
        StarfallCelesTheme.drawQuad(
                gg,
                basePts[0][0], basePts[0][1],
                basePts[1][0], basePts[1][1],
                basePts[2][0], basePts[2][1],
                basePts[3][0], basePts[3][1],
                COL_BASE_FILL
        );
        StarfallCelesTheme.drawPolyOutline(gg, basePts, 0.9F, COL_BASE_STROKE);

        // 2. Four vertical dashed explosion pins connecting lower & upper trapezoids
        int topStroke = locked ? COL_TOP_LOCKED_STROKE : COL_TOP_IDLE_STROKE;
        int pinCol = StarfallCelesTheme.withAlpha(topStroke, locked ? 216 : 132);
        float pinW = locked ? 1.1F : 0.9F;
        for (int k = 0; k < 4; k++) {
            StarfallCelesTheme.drawDashedLine(
                    gg,
                    basePts[k][0], basePts[k][1],
                    topPts[k][0], topPts[k][1],
                    2.0F, 2.0F, pinW, pinCol
            );
        }

        // 3. Upper Z-lifted point-cloud trapezoid slab + 4 vertex cubes
        StarfallCelesTheme.drawQuad(
                gg,
                topPts[0][0], topPts[0][1],
                topPts[1][0], topPts[1][1],
                topPts[2][0], topPts[2][1],
                topPts[3][0], topPts[3][1],
                locked ? COL_TOP_LOCKED_FILL : COL_TOP_IDLE_FILL
        );
        StarfallCelesTheme.drawPolyOutline(gg, topPts, locked ? 1.75F : 1.05F, topStroke);

        float dotSize = locked ? VERTEX_DOT_LOCKED : VERTEX_DOT_IDLE;
        int dotCol = locked ? COL_VERTEX_LOCKED : COL_VERTEX_IDLE;
        for (int k = 0; k < 4; k++) {
            StarfallCelesTheme.drawVertexDot(gg, topPts[k][0], topPts[k][1], dotSize, dotCol);
        }

        // 4. Crisp sector label centered on the lifted upper trapezoid
        float rMid = (rIn + rOut) * 0.5F;
        float lx = cx + ox + (float) Math.cos(am) * rMid;
        float ly = cy + oy + (float) Math.sin(am) * rMid * Y_PERSPECTIVE_SCALE - zLift;
        String label = (locked ? (spec.dirArrow() + " ") : "") + resolveLabel(spec);

        gg.pose().pushPose();
        float ts = locked ? 0.86F : 0.80F;
        gg.pose().scale(ts, ts, 1.0F);
        int slx = Math.round(lx / ts);
        int sly = Math.round((ly - 3.5F) / ts);
        if (locked) {
            int tw = this.font.width(label);
            int padX = 4;
            gg.fill(slx - tw / 2 - padX, sly - 2, slx + tw / 2 + padX, sly + 9, 0xDC050E16);
        }
        gg.drawCenteredString(this.font, label, slx, sly, locked ? 0xFFFEF08A : 0xFFF1F5F9);
        gg.pose().popPose();
    }

    private static void renderOpenSightlineReticle(GuiGraphics gg, float cx, float cy) {
        float bx = 16.0F;
        float by = 15.0F;
        float arm = 5.0F;
        // Top-left L
        StarfallCelesTheme.drawLine(gg, cx - bx, cy - by, cx - bx + arm, cy - by, 1.2F, COL_RETICLE_BRACKET);
        StarfallCelesTheme.drawLine(gg, cx - bx, cy - by, cx - bx, cy - by + arm, 1.2F, COL_RETICLE_BRACKET);
        // Top-right L
        StarfallCelesTheme.drawLine(gg, cx + bx - arm, cy - by, cx + bx, cy - by, 1.2F, COL_RETICLE_BRACKET);
        StarfallCelesTheme.drawLine(gg, cx + bx, cy - by, cx + bx, cy - by + arm, 1.2F, COL_RETICLE_BRACKET);
        // Bottom-left L
        StarfallCelesTheme.drawLine(gg, cx - bx, cy + by - arm, cx - bx, cy + by, 1.2F, COL_RETICLE_BRACKET);
        StarfallCelesTheme.drawLine(gg, cx - bx, cy + by, cx - bx + arm, cy + by, 1.2F, COL_RETICLE_BRACKET);
        // Bottom-right L
        StarfallCelesTheme.drawLine(gg, cx + bx, cy + by - arm, cx + bx, cy + by, 1.2F, COL_RETICLE_BRACKET);
        StarfallCelesTheme.drawLine(gg, cx + bx - arm, cy + by, cx + bx, cy + by, 1.2F, COL_RETICLE_BRACKET);

        // Center ±3.5px Chiral teal micro-crosshair
        StarfallCelesTheme.drawLine(gg, cx - 3.5F, cy, cx + 3.5F, cy, 1.0F, COL_RETICLE_CROSS);
        StarfallCelesTheme.drawLine(gg, cx, cy - 3.5F, cx, cy + 3.5F, 1.0F, COL_RETICLE_CROSS);
    }

    private static int computeHoveredSector(float dx, float dy, float rIn, float rOut, int sectorCount) {
        if (sectorCount <= 0) return -1;
        float normY = dy / Y_PERSPECTIVE_SCALE;
        float radialDist = (float) Math.hypot(dx, normY);
        // Keep ±22px center deadzone so tiny mouse jitter inside the open sightline reticle cancels cleanly
        if (radialDist < 22.0F || radialDist > rOut + 64.0F) {
            return -1;
        }
        double deg = Math.toDegrees(Math.atan2(normY, dx));
        double rel = deg - START_ANGLE_DEG;
        while (rel < 0.0) rel += 360.0;
        double step = 360.0 / sectorCount;
        int idx = (int) Math.floor(((rel + step * 0.5) % 360.0) / step);
        return (idx >= 0 && idx < sectorCount) ? idx : -1;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        float cx = this.width * 0.5F;
        float cy = this.height * 0.5F + 4.0F;
        if (button == 0) {
            hoveredIndex = computeHoveredSector(
                    (float) mouseX - cx,
                    (float) mouseY - cy,
                    innerRadius(),
                    outerRadius(),
                    activeSectors().length
            );
            triggerAndClose();
            return true;
        }
        if (button == 1) {
            hoveredIndex = -1;
            executed = true;
            this.onClose();
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private void playClick(float pitch) {
        if (this.minecraft != null && this.minecraft.getSoundManager() != null) {
            this.minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, pitch));
        }
    }

    private void triggerAndClose() {
        if (executed) return;
        executed = true;
        int idx = hoveredIndex;
        Minecraft mc = this.minecraft;
        this.onClose();
        SectorSpec[] sectors = activeSectors();
        if (idx < 0 || idx >= sectors.length || mc == null || mc.player == null) return;

        playClick(1.15F);
        SectorSpec s = sectors[idx];
        BlockPos p = mc.player.blockPosition();

        switch (s.routeKind()) {
            case OPEN_TACTICAL_PHONE_TELEMETRY -> mc.setScreen(new StarfallTacticalPhoneScreen(p, "{\"tab\":\"telemetry\"}"));
            case OPEN_TACTICAL_PHONE_AIRDROP -> mc.setScreen(new StarfallAirdropPickerScreen());
            case OPEN_SAND_TABLE_RADAR -> mc.setScreen(new StarfallSandTableScreen(p, "{\"tab\":\"radar\"}"));
            case OPEN_SAND_TABLE_WIDEN -> mc.setScreen(new StarfallSandTableScreen(p, "{\"tab\":\"highway_widen\"}"));
            case OPEN_TP_MAP -> mc.setScreen(new StarfallTpMapScreen());
            case OPEN_ESC_SETTINGS -> mc.setScreen(new StarfallEscSettingsScreen(null, "{}"));
            case OPEN_WALL_PICKER_30 -> mc.setScreen(new StarfallWallPickerScreen());
            case TOGGLE_HOLO_SPUR -> StarfallHoloBuilderClient.toggleHoloSpurMode();
            case PING_3D_CROSSHAIR -> emitCrosshairPing3D(mc);
            case TERMINAL_PACKET -> PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                    s.packetTerm(),
                    s.packetAction(),
                    p,
                    -1,
                    "{\"sector\":" + idx + ",\"dir\":\"" + s.dirCode() + "\",\"geometry\":\"V8-D\"}"
            ));
        }
    }

    private static void emitCrosshairPing3D(Minecraft mc) {
        if (mc == null || mc.player == null) return;
        HitResult hit = mc.player.pick(96.0D, 0.0F, false);
        Vec3 target = (hit != null && hit.getType() != HitResult.Type.MISS)
                ? hit.getLocation()
                : mc.player.getEyePosition().add(mc.player.getViewVector(1.0F).scale(14.0D));
        String kind = mc.player.isShiftKeyDown() ? "danger" : "objective";
        PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                "", target.x, target.y, target.z, kind, 200
        ));
    }
}
