package com.starfall.bridge.client;

import com.starfall.bridge.StarfallHoloNetwork;
import com.starfall.bridge.StarfallHoloNetwork.ShopOfferEntry;
import com.starfall.bridge.StarfallHoloNetwork.ShopTabEntry;
import com.starfall.bridge.StarfallHoloNetwork.SyncShopCatalogPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S05 8-Officer Chiral Floating Print Procurement Shelf (StarfallBuyShopScreen).
 *
 * <p>Preserves all public hooks (StarfallBuyShopScreen(SyncShopCatalogPayload), registerClient,
 * openOrUpdate, updateCatalog, isPauseScreen, renderBackground, render, mouseScrolled, mouseClicked,
 * keyPressed) while clamping strictly within <= 604 x 322 for GUI Scale 3 and rendering EVERY
 * catalog item inside a mandatory 34x34 Chiral Gold Floating Item Shelf (drawChiralItemShelf).
 */
public final class StarfallBuyShopScreen extends Screen {
    private static final int COLS = 2;
    private static final int VISIBLE_ROWS = 4;
    private static final Map<String, String> AMMO_SHORT = new LinkedHashMap<>();

    static {
        AMMO_SHORT.put("9mm", "9mm");
        AMMO_SHORT.put("45acp", ".45");
        AMMO_SHORT.put("556x45", "5.56");
        AMMO_SHORT.put("762x39", "7.62");
        AMMO_SHORT.put("762x54", "54R");
        AMMO_SHORT.put("308", ".308");
        AMMO_SHORT.put("12g", "12G");
        AMMO_SHORT.put("rpg_rocket", "RPG");
        AMMO_SHORT.put("40mm", "40mm");
    }

    private SyncShopCatalogPayload catalog;
    private int scrollRows = 0;
    private int hoveredOfferIdx = -1;
    private int hoveredTabIdx = -1;
    private boolean hoveredAutoBuy = false;
    private boolean hoveredClose = false;
    private ItemStack hoveredIconStack = ItemStack.EMPTY;
    private long lastClickSentMs = 0L;

    public StarfallBuyShopScreen(SyncShopCatalogPayload initial) {
        super(Component.literal("開羅爾懸浮列印軍需採購架"));
        this.catalog = initial;
    }

    public StarfallBuyShopScreen(BlockPos pos, String json) {
        super(Component.literal("開羅爾懸浮列印軍需採購架"));
        this.catalog = null;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            sendShopAction(mc, "open_tab", "{\"catId\":\"qm_ammo\"}");
        }
    }

    public static void registerClient() {
        StarfallHoloNetwork.setClientShopConsumer(StarfallBuyShopScreen::openOrUpdate);
    }

    public static void openOrUpdate(SyncShopCatalogPayload payload) {
        if (payload == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        if (mc.screen instanceof StarfallBuyShopScreen existing) {
            existing.updateCatalog(payload);
        } else {
            mc.setScreen(new StarfallBuyShopScreen(payload));
        }
        String fb = payload.feedbackMsg();
        if (fb != null && !fb.isEmpty()) {
            if (payload.feedbackError()) {
                playError(mc);
            } else {
                playPurchaseSuccess(mc);
            }
        }
    }

    public void updateCatalog(SyncShopCatalogPayload next) {
        if (next == null) return;
        boolean sameCat = this.catalog != null && next.activeCat().equals(this.catalog.activeCat());
        this.catalog = next;
        if (!sameCat) {
            this.scrollRows = 0;
        }
        int totalRows = Math.max(0, (offerList().size() + COLS - 1) / COLS);
        int maxScroll = Math.max(0, totalRows - VISIBLE_ROWS);
        if (this.scrollRows > maxScroll) this.scrollRows = maxScroll;
    }

    private List<ShopTabEntry> tabList() {
        return (catalog != null && catalog.tabs() != null) ? catalog.tabs() : List.of();
    }

    private List<ShopOfferEntry> offerList() {
        return (catalog != null && catalog.offers() != null) ? catalog.offers() : List.of();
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
        int fieldW = StarfallCelesTheme.clampOpenFieldWidth(this.width, 592);
        int fieldH = StarfallCelesTheme.clampOpenFieldHeight(this.height, 318);
        int left = (this.width - fieldW) / 2;
        int top = (this.height - fieldH) / 2;

        hoveredOfferIdx = -1;
        hoveredTabIdx = -1;
        hoveredAutoBuy = false;
        hoveredClose = false;
        hoveredIconStack = ItemStack.EMPTY;

        long tCoins = catalog != null ? catalog.teamCopper() : StarfallHudClient.getTeamCopper();
        int freeSlots = catalog != null ? catalog.freeSlots() : 36;
        String rawTitle = (catalog != null && !catalog.title().isEmpty())
                ? catalog.title() : "開羅爾列印採購架 (統一金庫 + AE2 自動扣料)";

        gg.fill(0, 0, this.width, this.height, StarfallCelesTheme.BG_BACKDROP);
        StarfallCelesTheme.drawChiralSpatialField(
                gg, this.font,
                left, top, fieldW, fieldH,
                "S05", rawTitle,
                "統一金庫 " + StarfallHudClient.formatCoins(tCoins) + " | 空位:" + freeSlots,
                StarfallCelesTheme.ACCENT, false
        );

        int closeX = left + fieldW - 22;
        int closeY = top + 3;
        hoveredClose = mouseX >= closeX && mouseX <= closeX + 18 && mouseY >= closeY && mouseY <= closeY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, closeX, closeY, 18, 16, "✕", StarfallCelesTheme.RED, hoveredClose, true);

        // Top action & frameless Strand Tabs bar
        int tabY = top + 25;
        int autoW = 104;
        int autoX = left + fieldW - autoW - 8;
        hoveredAutoBuy = mouseX >= autoX && mouseX <= autoX + autoW && mouseY >= tabY && mouseY <= tabY + 16;
        StarfallCelesTheme.drawStrandButton(gg, this.font, autoX, tabY, autoW, 16,
                "[F1] 智能補彈+板", StarfallCelesTheme.ACCENT_2, hoveredAutoBuy, true);

        String activeCat = catalog != null ? catalog.activeCat() : "";
        List<ShopTabEntry> tabs = tabList();
        if (!tabs.isEmpty()) {
            int gap = 4;
            int tabAreaW = Math.max(120, autoX - (left + 8) - 6);
            int tabW = (tabAreaW - gap * Math.max(0, tabs.size() - 1)) / tabs.size();
            for (int i = 0; i < tabs.size(); i++) {
                ShopTabEntry tab = tabs.get(i);
                int tx0 = left + 8 + i * (tabW + gap);
                boolean active = tab.catId().equalsIgnoreCase(activeCat);
                boolean hov = (mouseX >= tx0 && mouseX < tx0 + tabW && mouseY >= tabY && mouseY < tabY + 16);
                if (hov) hoveredTabIdx = i;
                StarfallCelesTheme.drawStrandTab(gg, this.font, tx0, tabY, tabW, 16,
                        "[" + (i + 1) + "] " + tab.label(), StarfallCelesTheme.ACCENT, active, hov);
            }
        }

        List<ShopOfferEntry> offers = offerList();
        int totalRows = (offers.size() + COLS - 1) / COLS;
        int maxScroll = Math.max(0, totalRows - VISIBLE_ROWS);
        if (scrollRows > maxScroll) scrollRows = maxScroll;

        int gridTop = tabY + 20;
        int footBarY = top + fieldH - 16;
        int ammoY = footBarY - 16;
        int gridBottom = ammoY - 4;
        int gridH = Math.max(168, gridBottom - gridTop);

        int gapX = 8;
        int gapY = 4;
        int cardW = (fieldW - 16 - gapX) / COLS;
        int cardH = Math.max(40, (gridH - gapY * (VISIBLE_ROWS - 1)) / VISIBLE_ROWS);

        int startIdx = scrollRows * COLS;
        int endIdx = Math.min(offers.size(), startIdx + COLS * VISIBLE_ROWS);
        ShopOfferEntry hoveredOffer = null;

        if (offers.isEmpty()) {
            int ecX = left + 12;
            int ecY = gridTop + 8;
            int ecW = fieldW - 24;
            int ecH = Math.max(96, gridH - 16);
            gg.fill(ecX, ecY, ecX + ecW, ecY + ecH, 0x4A071521);
            StarfallCelesTheme.drawCornerBrackets(gg, ecX, ecY, ecW, ecH, 8, StarfallCelesTheme.ACCENT);
            gg.drawCenteredString(this.font, "此軍官列印分頁目前尚無可採購項目", ecX + ecW / 2, ecY + 14, StarfallCelesTheme.ACCENT);

            String rawHint = (catalog != null && catalog.emptyHint() != null && !catalog.emptyHint().isEmpty())
                    ? catalog.emptyHint()
                    : "請先於現場升階對應設施大樓，或按數字鍵 [1]~[4] 切換軍需分頁。";
            List<FormattedCharSequence> wrapped = this.font.split(Component.literal(rawHint), Math.max(120, ecW - 24));
            for (int li = 0; li < Math.min(3, wrapped.size()); li++) {
                gg.drawString(this.font, wrapped.get(li), ecX + 12, ecY + 34 + li * 12, StarfallCelesTheme.TEXT, false);
            }
        }

        for (int idx = startIdx; idx < endIdx; idx++) {
            int rel = idx - startIdx;
            int col = rel % COLS;
            int row = rel / COLS;
            int cx0 = left + 8 + col * (cardW + gapX);
            int cy0 = gridTop + row * (cardH + gapY);

            ShopOfferEntry o = offers.get(idx);
            boolean hov = (mouseX >= cx0 && mouseX < cx0 + cardW && mouseY >= cy0 && mouseY < cy0 + cardH);
            if (hov) {
                hoveredOfferIdx = idx;
                hoveredOffer = o;
            }

            boolean enoughCoins = (tCoins >= o.copperCost());
            boolean needM1 = o.buyMat1() != null && !o.buyMat1().isEmpty();
            boolean needM2 = o.buyMat2() != null && !o.buyMat2().isEmpty();
            boolean enoughM1 = !needM1 || (o.ownedMat1() >= o.buyMat1().getCount());
            boolean enoughM2 = !needM2 || (o.ownedMat2() >= o.buyMat2().getCount());
            boolean spaceOk = o.isVirtualAmmo() || o.isInstantUpgrade() || o.canFitBag();
            boolean buyable = enoughCoins && enoughM1 && enoughM2 && spaceOk;

            int accent = !spaceOk || !enoughCoins ? StarfallCelesTheme.RED
                    : (!enoughM1 || !enoughM2 ? StarfallCelesTheme.ACCENT
                    : (o.isVirtualAmmo() ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN));
            String badgeTxt = !spaceOk ? "滿格"
                    : (!enoughCoins ? "缺幣"
                    : (!enoughM1 || !enoughM2 ? "缺料"
                    : (o.isVirtualAmmo() ? "免格彈池" : (Screen.hasShiftDown() && !o.isInstantUpgrade() ? "列印×5" : "可列印"))));

            int bg = hov ? (buyable ? 0x6410263A : 0x55261117) : (buyable ? 0x38081724 : 0x26050E17);
            int lineCol = hov ? accent : StarfallCelesTheme.withAlpha(accent, 115);
            gg.fill(cx0, cy0, cx0 + cardW, cy0 + cardH, bg);
            gg.fill(cx0, cy0, cx0 + cardW, cy0 + 1, lineCol);
            gg.fill(cx0, cy0 + cardH - 1, cx0 + cardW, cy0 + cardH, lineCol);

            // Mandatory 34x34 Chiral Gold Floating Item Shelf (gg.renderItem + gg.renderItemDecorations inside)
            int shelfX = cx0 + 4;
            int shelfY = cy0 + Math.max(2, (cardH - 34) / 2);
            int stackCnt = (o.sellStack() != null) ? o.sellStack().getCount() : 1;
            String countOverride = stackCnt > 1 ? String.valueOf(stackCnt) : "";
            StarfallCelesTheme.drawChiralItemShelf(gg, this.font, shelfX, shelfY, o.sellStack(), countOverride, hov, false);
            if (o.sellStack() != null && !o.sellStack().isEmpty()
                    && mouseX >= shelfX && mouseX <= shelfX + 34 && mouseY >= shelfY && mouseY <= shelfY + 34) {
                hoveredIconStack = o.sellStack();
            }

            int tx = cx0 + 43;
            int maxTW = Math.max(40, cardW - 48);
            int badgeW = StarfallCelesTheme.drawPillBadge(gg, this.font, badgeTxt, cx0 + cardW - 4, cy0 + 3, accent, accent);
            String nameStr = o.displayName();
            if (stackCnt > 1 && !nameStr.contains("×")) {
                nameStr = nameStr + " ×" + stackCnt;
            }
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, nameStr, Math.max(36, maxTW - badgeW - 6)),
                    tx, cy0 + 4, buyable ? StarfallCelesTheme.TEXT_BRIGHT : StarfallCelesTheme.GRAY, false);

            StringBuilder priceSb = new StringBuilder();
            if (o.copperCost() > 0L) {
                priceSb.append(enoughCoins ? "§a" : "§c").append(StarfallHudClient.formatCoins(o.copperCost())).append(" C");
            }
            if (needM1) {
                if (priceSb.length() > 0) priceSb.append(" §7+ ");
                priceSb.append(enoughM1 ? "§a" : "§c")
                        .append(o.buyMat1().getHoverName().getString())
                        .append("×").append(o.buyMat1().getCount())
                        .append("§7(").append(o.ownedMat1()).append(")");
            }
            if (needM2) {
                if (priceSb.length() > 0) priceSb.append(" §7+ ");
                priceSb.append(enoughM2 ? "§a" : "§c")
                        .append(o.buyMat2().getHoverName().getString())
                        .append("×").append(o.buyMat2().getCount())
                        .append("§7(").append(o.ownedMat2()).append(")");
            }
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, priceSb.toString(), maxTW),
                    tx, cy0 + 16, StarfallCelesTheme.TEXT, false);

            String prereq = (o.prereqHint() != null) ? o.prereqHint().trim() : "";
            String desc = (o.description() != null) ? o.description().trim() : "";
            String cue = !prereq.isEmpty() ? prereq : desc;
            if (!cue.isEmpty()) {
                gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, cue, maxTW),
                        tx, cy0 + 28, !prereq.isEmpty() ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GRAY, false);
            }
        }

        // Bottom Virtual Ammo / AE2 Public Resource Strip + Feedback Line
        boolean showAmmoStrip = "qm_ammo".equalsIgnoreCase(activeCat) || "ha_ammo".equalsIgnoreCase(activeCat);
        String stripLine = showAmmoStrip
                ? buildCompactAmmoLine()
                : ("AE2 公共自動扣料池：" + StarfallHudClient.formatCompactPublicResources() + "  |  [左鍵] 列印×1  [Shift+左鍵] 批次×5");
        if (maxScroll > 0) {
            String pg = "▲▼ 頁 " + (scrollRows + 1) + "/" + (maxScroll + 1);
            gg.drawString(this.font, pg, left + fieldW - this.font.width(pg) - 8, ammoY + 2, StarfallCelesTheme.ACCENT, false);
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, stripLine, fieldW - this.font.width(pg) - 24),
                    left + 8, ammoY + 2, StarfallCelesTheme.CYAN_INFO, false);
        } else {
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, stripLine, fieldW - 16),
                    left + 8, ammoY + 2, StarfallCelesTheme.CYAN_INFO, false);
        }

        String fb = (catalog != null && catalog.feedbackMsg() != null && !catalog.feedbackMsg().isEmpty())
                ? catalog.feedbackMsg()
                : "◆ 8 大採購軍官僅負責純物資列印（建築升階請至對應設施現場點擊 3D 點雲或立體光柱）";
        int fbColor = (catalog != null && catalog.feedbackError()) ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN;
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, fb, fieldW - 16), left + 8, footBarY + 2, fbColor, false);

        if (!hoveredIconStack.isEmpty()) {
            gg.renderTooltip(this.font, hoveredIconStack, mouseX, mouseY);
        } else if (hoveredOffer != null) {
            String dStr = hoveredOffer.description() != null ? hoveredOffer.description().trim() : "";
            String pStr = hoveredOffer.prereqHint() != null ? hoveredOffer.prereqHint().trim() : "";
            if (!dStr.isEmpty() || !pStr.isEmpty()) {
                List<Component> tip = new ArrayList<>();
                tip.add(Component.literal("§f§l" + hoveredOffer.displayName()));
                if (!dStr.isEmpty()) tip.add(Component.literal("§7" + dStr));
                if (!pStr.isEmpty()) tip.add(Component.literal("§e前置/說明：§f" + pStr));
                tip.add(Component.literal("§6[左鍵] 列印 1 組  |  [Shift+左鍵] 批次列印 5 組"));
                gg.renderComponentTooltip(this.font, tip, mouseX, mouseY);
            }
        }
    }

    private String buildCompactAmmoLine() {
        Map<String, Integer> map = StarfallHudClient.getCachedAmmo();
        StringBuilder sb = new StringBuilder("虛擬彈藥庫(免格): ");
        int count = 0;
        for (Map.Entry<String, String> e : AMMO_SHORT.entrySet()) {
            String full = "tacz:" + e.getKey();
            int val = map.getOrDefault(full, map.getOrDefault(e.getKey(), 0));
            if (count > 0) sb.append(" | ");
            sb.append(e.getValue()).append(":").append(val);
            count++;
        }
        return sb.toString();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int totalRows = (offerList().size() + COLS - 1) / COLS;
        int maxScroll = Math.max(0, totalRows - VISIBLE_ROWS);
        if (maxScroll > 0) {
            if (scrollY < 0) scrollRows = Math.min(maxScroll, scrollRows + 1);
            else if (scrollY > 0) scrollRows = Math.max(0, scrollRows - 1);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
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
        if (hoveredAutoBuy) {
            playClick(mc);
            String cat = (catalog != null && !catalog.activeCat().isEmpty()) ? catalog.activeCat() : "qm_ammo";
            sendShopAction(mc, "autobuy", "{\"catId\":\"" + escapeJson(cat) + "\"}");
            return true;
        }
        if (hoveredTabIdx >= 0 && hoveredTabIdx < tabList().size()) {
            playClick(mc);
            String nextCat = tabList().get(hoveredTabIdx).catId();
            sendShopAction(mc, "open_tab", "{\"catId\":\"" + escapeJson(nextCat) + "\"}");
            return true;
        }
        if (hoveredOfferIdx >= 0 && hoveredOfferIdx < offerList().size() && catalog != null) {
            long nowMs = System.currentTimeMillis();
            if ((nowMs - lastClickSentMs) < 60L) {
                return true;
            }
            lastClickSentMs = nowMs;
            playClick(mc);
            ShopOfferEntry o = offerList().get(hoveredOfferIdx);
            int qty = (!o.isInstantUpgrade() && Screen.hasShiftDown()) ? 5 : 1;
            sendShopAction(mc, "buy_offer",
                    "{\"catId\":\"" + escapeJson(catalog.activeCat()) + "\",\"offerIndex\":" + o.index() + ",\"qty\":" + qty + "}");
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_F1) {
            playClick(this.minecraft);
            String cat = (catalog != null && !catalog.activeCat().isEmpty()) ? catalog.activeCat() : "qm_ammo";
            sendShopAction(this.minecraft, "autobuy", "{\"catId\":\"" + escapeJson(cat) + "\"}");
            return true;
        }
        if (keyCode >= GLFW.GLFW_KEY_1 && keyCode <= GLFW.GLFW_KEY_4) {
            int tIdx = keyCode - GLFW.GLFW_KEY_1;
            if (tIdx >= 0 && tIdx < tabList().size()) {
                playClick(this.minecraft);
                String nextCat = tabList().get(tIdx).catId();
                sendShopAction(this.minecraft, "open_tab", "{\"catId\":\"" + escapeJson(nextCat) + "\"}");
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private static String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void sendShopAction(Minecraft mc, String actionId, String payloadJson) {
        if (mc != null && mc.player != null && actionId != null && !actionId.isEmpty()) {
            PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                    "shop_catalog", actionId, mc.player.blockPosition(), -1, payloadJson
            ));
        }
    }

    private static void playClick(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.05F));
        }
    }

    private static void playPurchaseSuccess(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.25F));
        }
    }

    private static void playError(Minecraft mc) {
        if (mc != null && mc.getSoundManager() != null) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.VILLAGER_NO, 1.0F));
        }
    }
}
