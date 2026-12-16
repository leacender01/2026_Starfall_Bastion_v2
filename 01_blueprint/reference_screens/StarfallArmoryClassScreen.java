package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import com.starfall.bridge.StarfallHoloNetwork;
import com.tacz.guns.api.item.IGun;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * S04 Armory & 5-Class Tactical Rig Screen (StarfallArmoryClassScreen).
 * Preserves public KEY_FIELD_QUICK_SWAP + ModBus/GameBus hooks while upgrading UI to CHIRAL-ECHO.
 */
public final class StarfallArmoryClassScreen extends StarfallChiralBaseScreen {
    private static final String[] CLASSES = {"assault", "sapper", "medic", "heavy", "recon"};
    private static final String[] CLASS_NAMES = {
            "突擊兵 Assault",
            "工兵 Sapper",
            "醫護兵 Medic",
            "重裝兵 Heavy",
            "偵察兵 Recon"
    };
    private static final String[] SIGHTS = {"tacz:sight_sro_dot", "tacz:scope_acog_ta31", ""};
    private static final String[] SIGHT_NAMES = {"紅點 SRO", "ACOG 4x", "卸下瞄具"};
    private static final String[] MUZZLES = {"tacz:muzzle_silence_mirage", "tacz:muzzle_compensator_trident", ""};
    private static final String[] MUZZLE_NAMES = {"幻影消音", "制退補償", "卸下槍口"};

    public static final KeyMapping KEY_FIELD_QUICK_SWAP = new KeyMapping(
            "key.starfall.quick_swap_attachment",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_Z,
            "key.categories.starfall_bastion"
    );

    private String currentClass = "assault";
    private int armoryLv = 1;

    public StarfallArmoryClassScreen(BlockPos pos, String snapshotJson) {
        this(pos, -1, snapshotJson);
    }

    public StarfallArmoryClassScreen(BlockPos pos, int outpostIdx, String snapshotJson) {
        super("S04", "armory", Component.literal("戰術軍械大樓 — 五大兵種背架 & 免費配件快換"), pos, outpostIdx, snapshotJson);
        parseSnapshot(snapshotJson);
    }

    private void parseSnapshot(String snapshotJson) {
        try {
            if (snapshotJson != null && !snapshotJson.isEmpty()) {
                JsonObject obj = JsonParser.parseString(snapshotJson).getAsJsonObject();
                if (obj.has("playerClass") && !obj.get("playerClass").isJsonNull()) {
                    currentClass = obj.get("playerClass").getAsString();
                }
                if (obj.has("armoryLv")) {
                    armoryLv = Math.max(0, Math.min(5, obj.get("armoryLv").getAsInt()));
                } else if (obj.has("hqLevel")) {
                    armoryLv = Math.max(1, Math.min(5, obj.get("hqLevel").getAsInt()));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @EventBusSubscriber(modid = "starfall_structurize_bridge", value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
    public static final class ModBus {
        @SubscribeEvent
        public static void onRegisterKeys(RegisterKeyMappingsEvent event) {
            event.register(KEY_FIELD_QUICK_SWAP);
        }
    }

    @EventBusSubscriber(modid = "starfall_structurize_bridge", value = Dist.CLIENT)
    public static final class GameBus {
        @SubscribeEvent
        public static void onKeyInput(InputEvent.Key event) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.screen != null) return;
            if (KEY_FIELD_QUICK_SWAP.consumeClick()) {
                if (IGun.mainhandHoldGun(mc.player)) {
                    String mode = Screen.hasShiftDown() ? "muzzle" : "scope";
                    PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                            "armory", "field_quick_swap", mc.player.blockPosition(), -1,
                            "{\"mode\":\"" + mode + "\"}"
                    ));
                }
            }
        }
    }

    @Override
    protected int fieldAccentColor() {
        return StarfallCelesTheme.GREEN;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.FORTRESS;
    }

    @Override
    protected int echoModelTier() {
        return Math.max(1, armoryLv);
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 軍械大樓 T" + armoryLv + " 點雲直觸";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_arms_logistics";
    }

    @Override
    protected String echoHoverHint() {
        return armoryLv >= 5
                ? "軍械大樓已達 T5 最高階"
                : ("直點模型：現場升階軍械大樓 T" + armoryLv + "→T" + (armoryLv + 1));
    }

    private int queryAmmoCount(String key) {
        Map<String, Integer> ammo = StarfallHudClient.getCachedAmmo();
        if (ammo == null || ammo.isEmpty()) return 0;
        return ammo.getOrDefault("tacz:" + key, ammo.getOrDefault(key, 0));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        int a556 = queryAmmoCount("556x45");
        int a9mm = queryAmmoCount("9mm");
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "軍械大樓",
                "T" + armoryLv + "/5",
                Math.max(0.18F, armoryLv / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "upgrade_arms_logistics",
                "{\"targetTier\":" + Math.min(5, armoryLv + 1) + "}",
                "直點光柱：現場升階軍械大樓 T" + armoryLv + "→T" + Math.min(5, armoryLv + 1)
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "5.56彈池",
                a556 + "發",
                Math.max(0.12F, Math.min(1.0F, a556 / 1200.0F)),
                StarfallCelesTheme.GREEN,
                "+",
                "resupply_556_pool",
                "{\"caliber\":\"tacz:556x45\"}",
                "直點光柱：補滿 5.56x45mm 虛擬彈藥庫儲備"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "9mm彈池",
                a9mm + "發",
                Math.max(0.12F, Math.min(1.0F, a9mm / 1200.0F)),
                StarfallCelesTheme.CYAN_INFO,
                "+",
                "resupply_9mm_pool",
                "{\"caliber\":\"tacz:9mm\"}",
                "直點光柱：補滿 9mm 虛擬彈藥庫儲備"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 16;
        int gap = 4;
        int col3W = (rw - gap * 2) / 3;
        int col2W = (rw - gap) / 2;

        // Row 1 & 2: 5 Tactical Classes (3 on row 1, 2 on row 2)
        for (int i = 0; i < 3; i++) {
            final String clsId = CLASSES[i];
            boolean sel = clsId.equalsIgnoreCase(currentClass);
            String lbl = (sel ? "[★ " : "[ ") + CLASS_NAMES[i] + " ]";
            addStrandButton(rx + i * (col3W + gap), y, col3W, 20, lbl,
                    sel ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, true,
                    () -> {
                        this.currentClass = clsId;
                        sendTerminalAction("switch_class", "{\"classId\":\"" + clsId + "\"}");
                    },
                    "切換戰術背架為 " + CLASS_NAMES[i]);
        }
        y += 23;
        for (int i = 3; i < 5; i++) {
            final String clsId = CLASSES[i];
            boolean sel = clsId.equalsIgnoreCase(currentClass);
            int col = i - 3;
            String lbl = (sel ? "[★ " : "[ ") + CLASS_NAMES[i] + " ]";
            addStrandButton(rx + col * (col2W + gap), y, col2W, 20, lbl,
                    sel ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN, true,
                    () -> {
                        this.currentClass = clsId;
                        sendTerminalAction("switch_class", "{\"classId\":\"" + clsId + "\"}");
                    },
                    "切換戰術背架為 " + CLASS_NAMES[i]);
        }
        y += 26;

        // 1-Click Smart Ammo + Armor Plate Refill & Onsite Armory Upgrade
        addStrandButton(rx, y, rw, 22,
                StarfallUiContent.text("shops_and_terminals.armory_resupply_btn", "⚡ 一鍵智能匹配口徑補彈 ＋ 無限耐久插板補滿"),
                StarfallCelesTheme.ACCENT, true,
                () -> sendTerminalAction("refill_smart", "{}"),
                "自動偵測主副手槍枝口徑補滿虛擬彈藥與防彈插板");
        y += 25;

        String upgText = armoryLv >= 5 ? "軍械大樓已滿階 (T5)" : ("▲ 現場升階軍械大樓 (T" + armoryLv + "→T" + (armoryLv + 1) + ")");
        addStrandButton(rx, y, rw, 19, upgText, StarfallCelesTheme.ACCENT_2, armoryLv < 5,
                () -> sendTerminalAction("upgrade_arms_logistics", "{\"targetTier\":" + Math.min(5, armoryLv + 1) + "}"),
                "解鎖更高階軍械改裝與重火力配給線");
        y += 33;

        // Free Scopes & Muzzles (3 columns each)
        String[] sightLabels = StarfallUiContent.stringList("shops_and_terminals.armory_sights", SIGHT_NAMES);
        String[] muzzleLabels = StarfallUiContent.stringList("shops_and_terminals.armory_muzzles", MUZZLE_NAMES);
        for (int i = 0; i < SIGHTS.length; i++) {
            final String att = SIGHTS[i];
            String lbl = "[" + (i < sightLabels.length ? sightLabels[i] : SIGHT_NAMES[i]) + "]";
            addStrandButton(rx + i * (col3W + gap), y, col3W, 20, lbl, StarfallCelesTheme.CYAN_INFO, true,
                    () -> sendTerminalAction("toggle_attachment", "{\"slot\":\"SCOPE\",\"attachmentId\":\"" + att + "\"}"),
                    "免費裝卸主手 TaCZ 槍械瞄具（野外可按 [Z] 速切）");
        }
        y += 23;
        for (int i = 0; i < MUZZLES.length; i++) {
            final String att = MUZZLES[i];
            String lbl = "[" + (i < muzzleLabels.length ? muzzleLabels[i] : MUZZLE_NAMES[i]) + "]";
            addStrandButton(rx + i * (col3W + gap), y, col3W, 20, lbl, StarfallCelesTheme.CYAN_INFO, true,
                    () -> sendTerminalAction("toggle_attachment", "{\"slot\":\"MUZZLE\",\"attachmentId\":\"" + att + "\"}"),
                    "免費裝卸主手 TaCZ 槍口配件（野外可按 [Shift+Z] 速切）");
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        String header = "當前兵種: " + currentClass.toUpperCase() + "  |  五大戰術背架切換：";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, header, rw - 4),
                rx, ry + 3, StarfallCelesTheme.TEXT_BRIGHT, false);

        int modLabelY = ry + 16 + 23 + 26 + 25 + 22;
        String modHint = StarfallUiContent.text("shops_and_terminals.armory_mod_hint",
                "免費戰術改槍絲線（野外按 [Z] 速切瞄具 / [Shift+Z] 速切槍口）：");
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, modHint, rw - 4),
                rx, modLabelY, StarfallCelesTheme.CYAN_INFO, false);
    }
}
