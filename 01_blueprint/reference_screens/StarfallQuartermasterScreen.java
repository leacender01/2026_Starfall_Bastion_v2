package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * CHIRAL-ECHO Upgraded Quartermaster & Field Medbay Terminal (StarfallQuartermasterScreen).
 * Preserves public constructor (BlockPos pos, int outpostIdx, String json) for StarfallHudClient compatibility.
 */
public final class StarfallQuartermasterScreen extends StarfallChiralBaseScreen {
    private int alloyStock = 0;
    private int techCoreStock = 0;
    private int ammoPoolTotal = 0;
    private int resupplyCooldownSec = 0;

    public StarfallQuartermasterScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallQuartermasterScreen(BlockPos pos, int outpostIdx, String json) {
        super("S09B", "quartermaster", Component.literal("戰地後勤軍需 & 醫療補給站"), pos, outpostIdx, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("alloyStock")) alloyStock = Math.max(0, obj.get("alloyStock").getAsInt());
            if (obj.has("techCoreStock")) techCoreStock = Math.max(0, obj.get("techCoreStock").getAsInt());
            if (obj.has("ammoPoolTotal")) ammoPoolTotal = Math.max(0, obj.get("ammoPoolTotal").getAsInt());
            if (obj.has("resupplyCooldownSec")) resupplyCooldownSec = Math.max(0, obj.get("resupplyCooldownSec").getAsInt());
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected int fieldAccentColor() {
        return StarfallCelesTheme.GREEN;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.CYBER;
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 戰地醫療與軍需補給";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "medbay_heal";
    }

    @Override
    protected String echoHoverHint() {
        return "直點 3D 醫療點雲：立即執行全員滿血治療與止血";
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "精煉合金",
                alloyStock + "個",
                Math.max(0.15F, Math.min(1.0F, alloyStock / 64.0F)),
                StarfallCelesTheme.ACCENT,
                "+",
                "claim_daily_ration",
                "{}",
                "直點光柱：領取每日戰備補給物資"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "科技核心",
                techCoreStock + "顆",
                Math.max(0.15F, Math.min(1.0F, techCoreStock / 16.0F)),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "medbay_heal",
                "{}",
                "直點光柱：醫療艙全員滿血／止血"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "虛擬彈藥",
                ammoPoolTotal + "發",
                Math.max(0.15F, Math.min(1.0F, ammoPoolTotal / 2400.0F)),
                StarfallCelesTheme.GREEN,
                "+",
                "refill_ammo_smart",
                "{}",
                "直點光柱：依主副手槍枝自動配發口徑彈匣"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 42;
        addStrandButton(rx, y, rw, 24,
                StarfallUiContent.text("shops_and_terminals.quartermaster_heal", "✚ 醫療艙全員滿血／止血淨化"),
                StarfallCelesTheme.GREEN, true,
                () -> sendTerminalAction("medbay_heal", "{}"),
                "恢復全滿生命值並解除重傷流血");
        y += 29;

        addStrandButton(rx, y, rw, 24,
                StarfallUiContent.text("shops_and_terminals.quartermaster_ammo", "⚡ 智能領取主副手口徑彈匣"),
                StarfallCelesTheme.ACCENT, true,
                () -> sendTerminalAction("refill_ammo_smart", "{}"),
                "自動偵測手中 TaCZ 槍枝並補充對應口徑彈藥");
        y += 29;

        addStrandButton(rx, y, rw, 24,
                StarfallUiContent.text("shops_and_terminals.quartermaster_ord", "☄ 領取 C4 攻堅爆破包與戰術煙霧彈"),
                StarfallCelesTheme.ACCENT_2, true,
                () -> sendTerminalAction("req_c4_breach", "{}"),
                "配發破障 C4 與掩護煙霧彈");
        y += 29;

        String rationLbl = resupplyCooldownSec > 0
                ? StarfallUiContent.fmt("shops_and_terminals.quartermaster_cooldown_fmt", "⌛ 戰備補給冷卻 ({0}s)", resupplyCooldownSec)
                : StarfallUiContent.text("shops_and_terminals.quartermaster_resupply", "📦 領取每日戰備口糧與急救物資");
        addStrandButton(rx, y, rw, 24, rationLbl, StarfallCelesTheme.CYAN_INFO, resupplyCooldownSec <= 0,
                () -> sendTerminalAction("claim_daily_ration", "{}"),
                "領取每日免費戰備醫療與口糧補給");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        gg.fill(rx, ry, rx + rw, ry + 34, 0x4A071521);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, 34, 6, StarfallCelesTheme.GREEN);
        String line = "精煉合金: " + alloyStock + " 個  |  突變科技核心: " + techCoreStock + " 顆  |  虛擬彈藥: " + ammoPoolTotal + " 發";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, line, rw - 12),
                rx + 6, ry + 12, StarfallCelesTheme.TEXT_BRIGHT, false);
    }
}
