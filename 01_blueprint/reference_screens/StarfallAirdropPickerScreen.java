package com.starfall.bridge.client;

import com.starfall.bridge.StarfallHoloNetwork;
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
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.HashMap;
import java.util.Map;

/**
 * S21b Quick Smart-Airdrop 4-Pick Overlay (StarfallAirdropPickerScreen).
 *
 * <p>Preserves all public signatures (StarfallAirdropPickerScreen(), isPauseScreen, renderBackground,
 * render, mouseClicked, keyPressed) while upgrading every option to CHIRAL-ECHO zero-box spatial
 * field and mandatory 34x34 Chiral Gold Floating Item Shelves (StarfallCelesTheme.drawChiralItemShelf).
 */
public final class StarfallAirdropPickerScreen extends Screen {
    private record AirdropOption(
            String keyLabel,
            String supplyType,
            String itemId,
            String title,
            String summary,
            String extra,
            int accentArgb,
            String command
    ) {
    }

    private static final AirdropOption[] OPTIONS = new AirdropOption[]{
            new AirdropOption("[1]", "ammo", "minecraft:spectral_arrow", "彈藥火力空投",
                    "自動匹配主副手口徑 (9mm/5.56/7.62/12g)", "含 .308 與破片手榴彈", 0xFFFACC15, "bastion radial supply_ammo"),
            new AirdropOption("[2]", "medical", "minecraft:golden_apple", "醫療防彈空投",
                    "醫療包×4・無限耐久防彈插板", "金蘋果・強化治療／抗性藥水", 0xFF2DD4BF, "bastion radial supply_medical"),
            new AirdropOption("[3]", "materials", "minecraft:iron_ingot", "建材礦物空投",
                    "鐵/銅/紅石/煤・深板岩磚", "沙包・Lv2+ 附鉑/鎳戰略礦", 0xFF38BDF8, "bastion radial supply_materials"),
            new AirdropOption("[4]", "ordnance", "minecraft:tnt", "重裝爆破空投",
                    "HE砲彈・RPG火箭彈・迫擊砲彈", "反裝甲地雷・重裝攻堅彈藥", 0xFFFB7185, "bastion radial supply_ordnance")
    };

    private static final Map<String, ItemStack> ICON_CACHE = new HashMap<>();

    private int hoveredCard = -1;
    private boolean hoveredClose = false;

    public StarfallAirdropPickerScreen() {
        super(Component.literal("開羅爾智慧空投 4 選 1"));
    }

    private static ItemStack resolveIcon(String itemId) {
        return ICON_CACHE.computeIfAbsent(itemId, id -> {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)) {
                return new ItemStack(BuiltInRegistries.ITEM.get(rl), 1);
            }
            return new ItemStack(Items.CHEST, 1);
        });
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
        int prefW = Math.max(360, StarfallUiContent.layoutInt("pickers.airdrop_panel_w", 480));
        int prefH = Math.max(220, StarfallUiContent.layoutInt("pickers.airdrop_panel_h", 246));
        int fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, prefW);
        int fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, prefH);
        int left = (this.width - fieldW) / 2;
        int top = (this.height - fieldH) / 2;

        gg.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gg, this.font,
                left, top, fieldW, fieldH,
                "S21",
                StarfallUiContent.text("airdrop_picker.header", "緊急智慧空投 4 選 1（1 鐵幣・自動匹配口徑・零雷擊）"),
                "統一金庫 " + StarfallHudClient.formatCoins(StarfallHudClient.getTeamCopper()),
                StarfallCelesTheme.ACCENT,
                false
        );

        int closeX = left + fieldW - 22;
        int closeY = top + 3;
        hoveredClose = mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, closeX, closeY, 18, 16, "✕", StarfallCelesTheme.RED, hoveredClose, true);

        hoveredCard = -1;
        int gapX = 8;
        int gapY = 8;
        int cardW = (fieldW - 16 - gapX) / 2;
        int startX = left + 8;
        int startY = top + 30;
        int footY = top + fieldH - 22;
        int cardH = Math.max(64, Math.min(86, (footY - 6 - startY - gapY) / 2));

        for (int i = 0; i < OPTIONS.length; i++) {
            int colIdx = i % 2;
            int rowIdx = i / 2;
            int cx0 = startX + colIdx * (cardW + gapX);
            int cy0 = startY + rowIdx * (cardH + gapY);
            boolean hov = (mouseX >= cx0 && mouseX < cx0 + cardW && mouseY >= cy0 && mouseY < cy0 + cardH);
            if (hov) hoveredCard = i;

            AirdropOption opt = OPTIONS[i];
            String pfx = "airdrop_picker.opt" + (i + 1) + "_";
            String oTitle = StarfallUiContent.text(pfx + "title", opt.title());
            String oL1 = StarfallUiContent.text(pfx + "l1", opt.summary());
            String oL2 = StarfallUiContent.text(pfx + "l2", opt.extra());

            int bg = hov ? 0x6610263A : 0x3A071420;
            int lineCol = hov ? StarfallCelesTheme.ACCENT : opt.accentArgb();
            gg.fill(cx0, cy0, cx0 + cardW, cy0 + cardH, bg);
            gg.fill(cx0, cy0, cx0 + cardW, cy0 + 1, lineCol);
            gg.fill(cx0, cy0 + cardH - 1, cx0 + cardW, cy0 + cardH, lineCol);
            if (hov) {
                StarfallCelesTheme.drawCornerBrackets(gg, cx0, cy0, cardW, cardH, 6, StarfallCelesTheme.ACCENT);
            }

            // Mandatory 34x34 Chiral Gold Floating Item Shelf
            StarfallCelesTheme.drawChiralItemShelf(
                    gg, this.font,
                    cx0 + 5, cy0 + Math.max(4, (cardH - 34) / 2),
                    resolveIcon(opt.itemId()), "1幣", hov, false
            );

            int tx = cx0 + 44;
            int maxTW = Math.max(40, cardW - 50);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, opt.keyLabel() + " " + oTitle, maxTW),
                    tx, cy0 + 6, StarfallCelesTheme.TEXT_BRIGHT, false);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, oL1, maxTW),
                    tx, cy0 + 20, opt.accentArgb(), false);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, oL2, maxTW),
                    tx, cy0 + 33, StarfallCelesTheme.TEXT, false);
            String cta = hov
                    ? StarfallUiContent.text("airdrop_picker.hover_cta", "▶ 點擊立即投遞空投艙")
                    : StarfallUiContent.text("airdrop_picker.idle_cost", "按數字鍵 1~4 快速呼叫");
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, cta, maxTW),
                    tx, cy0 + cardH - 13, hov ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, false);
        }

        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                StarfallUiContent.text("airdrop_picker.footer_hint", "◆ 數字鍵 1~4 快速選取・遠征 300m/600m 自動加碼・右鍵或 ESC 取消"),
                fieldW - 16), left + 8, footY + 4, StarfallCelesTheme.GRAY, false);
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
        if (hoveredCard >= 0 && hoveredCard < OPTIONS.length) {
            dispatchOption(OPTIONS[hoveredCard]);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_4) {
            int idx = keyCode - GLFW.GLFW_KEY_1;
            if (idx >= 0 && idx < OPTIONS.length) {
                dispatchOption(OPTIONS[idx]);
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private void dispatchOption(AirdropOption opt) {
        Minecraft mc = this.minecraft;
        playClick(mc);
        this.onClose();
        if (mc != null && mc.player != null && opt != null && opt.command() != null && !opt.command().isEmpty()) {
            String escaped = opt.command().replace("\\", "\\\\").replace("\"", "\\\"");
            BlockPos p = mc.player.blockPosition();
            PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                    "airdrop_picker", "dispatch", p, -1,
                    "{\"supplyType\":\"" + opt.supplyType() + "\",\"command\":\"" + escaped + "\"}"
            ));
        }
    }

    private static void playClick(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.05F));
        }
    }
}
